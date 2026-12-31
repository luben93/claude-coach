"""Classic ski technique from the phone's motion: an estimate, not a measurement.

8 s windows every 2 s. Rotation splits into twist (around vertical) and the rest,
whose main axis is the trunk's bend; its strength and rhythm, with the speed, tell
double poling, diagonal and glide apart. It needs the phone on the upper body: in
a leg pocket the leg's swing twists strongly, and those parts are not judged.
Herringbone and kick double poling can't be told apart yet.

Thresholds come from one recorded session; see the figures in the unit tests.
"""
from __future__ import annotations

from typing import Any

import numpy as np

from .geo import track
from .recording import Recording

RATE = 50                          # motion samples per second
WINDOW, HOP = 8 * RATE, 2 * RATE
STOPPED = 0.8                      # m/s
POCKET_TWIST = 0.55                # rad/s; upper body stays under it
GEARS = ("double_poling", "diagonal", "glide")


def _rhythm(x: np.ndarray) -> float:
    """How periodic x is at a lag of 0.4-2.6 s, 0..1."""
    x = x - x.mean()
    n = len(x)
    if x.std() < 1e-6:
        return 0.0
    def autocorrelation(v: np.ndarray) -> np.ndarray:
        return np.fft.irfft(np.abs(np.fft.rfft(v, 2 * n)) ** 2)[:n]
    w = np.hanning(n)
    r, rw = autocorrelation(x * w), autocorrelation(w)
    r = r / r[0] / (rw / rw[0] + 1e-9)
    lags = r[int(0.4 * RATE) - 1:int(2.6 * RATE) + 1]
    peaks = lags[1:-1][(lags[1:-1] > lags[:-2]) & (lags[1:-1] >= lags[2:])]
    return float(peaks.max()) if len(peaks) else 0.0


def _features(motion: np.ndarray) -> list[tuple[float, float, float, float]]:
    """(centre time, bend, twist, rhythm) per window."""
    out = []
    gravity = motion[:, 7:10] / np.maximum(
        np.linalg.norm(motion[:, 7:10], axis=1), 1e-9)[:, None]
    rotation = motion[:, 4:7]
    for start in range(0, len(motion) - WINDOW + 1, HOP):
        r, g = rotation[start:start + WINDOW], gravity[start:start + WINDOW]
        twist = (r * g).sum(axis=1)
        rest = r - twist[:, None] * g
        values, vectors = np.linalg.eigh(np.cov(rest.T))
        bend = rest @ vectors[:, 2]
        out.append((float(motion[start + WINDOW // 2, 0]),
                    float(np.sqrt(max(values[2], 0))), float(twist.std()), _rhythm(bend)))
    return out


def _classify(bend: float, rhythm: float, speed: float) -> str | None:
    if rhythm > 0.45 and (bend >= 1.0 or (bend >= 0.8 and speed > 3.0)):
        return "double_poling"          # also early poling at glide speed
    if speed > 3.5 or (speed > 2.2 and bend <= 0.22):
        return "glide"                  # too fast or too still for diagonal
    if 0.2 <= bend < 1.0 and rhythm > 0.45:
        return "diagonal"
    if speed > 3.0:
        return "glide"
    return None


def judge(rec: Recording) -> dict[str, Any] | None:
    """{techniques, technique_covers, segments} or None without motion or GPS."""
    points = track(rec)
    if len(rec.motion) < WINDOW or len(points) < 2:
        return None
    times = np.array([p[0] for p in points])
    metres = np.array([p[1] for p in points])
    speed = np.array([p[2] for p in points])
    windows = _features(rec.motion)

    labels: list[str | None] = []
    for i, (t, bend, _, rhythm) in enumerate(windows):
        near = windows[max(0, i - 75):i + 76]          # five minutes around
        pocket = np.median([w[2] for w in near]) > POCKET_TWIST
        v = float(np.interp(t, times, speed))
        labels.append("stopped" if v < STOPPED else
                      "pocket" if pocket else _classify(bend, rhythm, v))

    smooth = []
    for i, label in enumerate(labels):                  # 3 of the 5 around wins
        near = labels[max(0, i - 2):i + 3]
        common = max(set(near), key=near.count)
        smooth.append(common if near.count(common) >= 3 and label != "stopped" else label)

    total = {g: [0.0, 0.0] for g in GEARS}              # seconds, metres
    segments: list[list[Any]] = []
    for (t, *_), label in zip(windows, smooth):
        if label not in total:
            continue
        a, b = t - HOP / RATE / 2, t + HOP / RATE / 2
        total[label][0] += b - a
        total[label][1] += float(np.interp(b, times, metres) - np.interp(a, times, metres))
        if segments and segments[-1][2] == label and a - segments[-1][1] < 1:
            segments[-1][1] = b
        else:
            segments.append([a, b, label])
    distance = float(metres[-1])
    judged = sum(m for _, m in total.values())
    return {
        "techniques": [{"gear": g, "moving_s": round(s), "distance_m": round(m)}
                       for g, (s, m) in total.items() if s],
        "technique_covers": round(min(1.0, judged / distance), 2) if distance else 0,
        "segments": [(a, b, g) for a, b, g in segments if b - a >= 10],
    }
