"""The phone's raw recording: one gzip with event lines, then 50 Hz motion.

Event lines are `kind,ms,...`; a header line starting `ms,ax` opens the motion
part. Times come out in epoch seconds. A line that doesn't parse is skipped: a
recording can be cut off anywhere.
"""
from __future__ import annotations

import gzip
import zlib
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np

MOTION_COLUMNS = 10          # t, acceleration xyz, rotation xyz, gravity xyz


@dataclass
class Recording:
    gps: list[tuple[float, ...]] = field(default_factory=list)  # t, lat, lon, alt, speed, accuracy
    hr: list[tuple[float, float]] = field(default_factory=list)          # t, bpm
    pressure: list[tuple[float, float]] = field(default_factory=list)    # t, relative altitude m
    steps: list[tuple[float, int, str]] = field(default_factory=list)    # t, step number, name
    pauses: list[tuple[float, float]] = field(default_factory=list)
    finished: float | None = None
    motion: np.ndarray = field(default_factory=lambda: np.empty((0, MOTION_COLUMNS)))


def read(path: Path) -> Recording:
    rec = Recording()
    motion: list[str] = []
    in_motion = False
    paused_at = None
    try:
        with gzip.open(path, "rt", errors="replace") as lines:
            for line in lines:
                if in_motion:
                    if line.count(",") >= MOTION_COLUMNS - 1 and line[:1].isdigit():
                        motion.append(line)
                    continue
                if line.startswith("ms,ax"):
                    in_motion = True
                    continue
                kind, _, rest = line.rstrip("\n").partition(",")
                p = rest.split(",")
                try:
                    t = float(p[0]) / 1000
                    if kind == "gps":
                        rec.gps.append((t, *(float(x) for x in p[1:6])))
                        if len(rec.gps[-1]) != 6:
                            rec.gps.pop()
                    elif kind == "hr":
                        rec.hr.append((t, float(p[1])))
                    elif kind == "pressure":
                        rec.pressure.append((t, float(p[1])))
                    elif kind == "step":
                        rec.steps.append((t, int(p[1]), ",".join(p[3:])))
                    elif kind == "pause":
                        paused_at = t
                    elif kind == "resume" and paused_at is not None:
                        rec.pauses.append((paused_at, t))
                        paused_at = None
                    elif kind == "finish":
                        rec.finished = t
                except (ValueError, IndexError):
                    continue
    except (EOFError, gzip.BadGzipFile, zlib.error):
        pass                        # keep what was read
    if paused_at is not None:       # paused, then finished without resuming
        rec.pauses.append((paused_at, rec.finished or float("inf")))
    if motion:
        try:
            rec.motion = np.loadtxt(motion, delimiter=",", ndmin=2,
                                    usecols=range(MOTION_COLUMNS))
        except ValueError:          # a damaged line in the middle
            rec.motion = np.genfromtxt(motion, delimiter=",", invalid_raise=False,
                                       usecols=range(MOTION_COLUMNS), ndmin=2)
            rec.motion = rec.motion[~np.isnan(rec.motion).any(axis=1)]
        rec.motion[:, 0] /= 1000
    return rec
