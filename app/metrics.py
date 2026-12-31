"""Planned against done, in numbers. Code calculates; Claude only interprets.

Nothing is estimated to fill a gap: what can't be computed is left out and named
in `missing`.
"""
from __future__ import annotations

import bisect
from datetime import datetime, timezone
from typing import Any

from .geo import track
from .recording import Recording

MAX_HR_GAP = 10.0          # seconds one heart rate sample may stand for
Samples = list[tuple[float, float]]          # (epoch seconds, bpm)


def epoch(iso: str) -> float:
    dt = datetime.fromisoformat(iso.replace("Z", "+00:00"))
    return (dt if dt.tzinfo else dt.replace(tzinfo=timezone.utc)).timestamp()


def _paused(pauses: list[tuple[float, float]], a: float, b: float) -> float:
    return sum(max(0.0, min(b, y) - max(a, x)) for x, y in pauses)


def _hr(samples: Samples, a: float, b: float, pauses: list[tuple[float, float]] = ()) -> list[tuple[float, float]]:
    """(bpm, seconds it stands for) inside [a, b), pauses left out."""
    times = [t for t, _ in samples]
    out = []
    for i in range(bisect.bisect_left(times, a), bisect.bisect_left(times, b)):
        t, bpm = samples[i]
        end = min(times[i + 1] if i + 1 < len(times) else t + 1, b, t + MAX_HR_GAP)
        seconds = end - t - _paused(list(pauses), t, end)
        if seconds > 0:
            out.append((bpm, seconds))
    return out


def _average(weighted: list[tuple[float, float]]) -> int | None:
    total = sum(s for _, s in weighted)
    return round(sum(v * s for v, s in weighted) / total) if total else None


def _pace(metres: float, seconds: float) -> int | None:
    return round(seconds * 1000 / metres) if metres > 100 else None


def _ascent(rec: Recording) -> int | None:
    """Climbing from air pressure, ignoring ripples under a metre."""
    if len(rec.pressure) < 2:
        return None
    up, low = 0.0, rec.pressure[0][1]
    for _, height in rec.pressure:
        if height > low + 1:
            up, low = up + height - low, height
        elif height < low:
            low = height
    return round(up)


def _range_seconds(weighted: list[tuple[float, float]], hr: dict[str, Any]) -> dict[str, int]:
    low, high = hr.get("min"), hr.get("max")
    above = sum(s for v, s in weighted if high is not None and v > high)
    below = sum(s for v, s in weighted if low is not None and v < low)
    total = sum(s for _, s in weighted)
    return {"hr_in_s": round(total - above - below), "hr_above_s": round(above),
            "hr_below_s": round(below)}


def _steps(session: dict[str, Any], rec: Recording, end: float,
           samples: Samples) -> list[dict[str, Any]]:
    points = track(rec)
    times = [p[0] for p in points]

    def metres(t: float) -> float:
        i = bisect.bisect_right(times, t) - 1
        return points[max(i, 0)][1] if points else 0.0

    out = []
    for i, (start, number, name) in enumerate(rec.steps):
        if not 1 <= number <= len(session["steps"]):
            continue
        stop = rec.steps[i + 1][0] if i + 1 < len(rec.steps) else end
        planned = session["steps"][number - 1]
        seconds = stop - start - _paused(rec.pauses, start, stop)
        distance = metres(stop) - metres(start)
        done: dict[str, Any] = {"time_s": round(seconds), "distance_m": round(distance),
                                "pace_s_km": _pace(distance, seconds)}
        weighted = _hr(samples, start, stop, rec.pauses)
        if weighted:
            done["avg_hr"] = _average(weighted)
            if planned.get("hr"):
                done.update(_range_seconds(weighted, planned["hr"]))
        out.append({"n": number, "name": planned.get("name", name),
                    "planned": {k: planned[k] for k in ("end", "hr", "pace", "gear", "rest")
                                if planned.get(k) is not None},
                    "done": done})
    return out


def facts(workout: dict[str, Any], session: dict[str, Any] | None,
          rec: Recording | None, samples: Samples, hr_source: str | None) -> dict[str, Any]:
    """Everything the analysis may state about one workout."""
    missing: list[str] = []
    samples = sorted(samples or [])
    start, end = epoch(workout["started_at"]), epoch(workout["ended_at"])
    pauses = rec.pauses if rec else []

    total: dict[str, Any] = {"distance_m": round(workout["distance_m"]),
                             "moving_s": round(workout["moving_s"]),
                             "pace_s_km": _pace(workout["distance_m"], workout["moving_s"])}
    weighted = _hr(samples, start, end + 1, pauses)
    if weighted:
        total["avg_hr"] = _average(weighted)
        total["max_hr"] = round(max(v for v, _ in weighted))
        half = (start + end) / 2
        total["avg_hr_first_half"] = _average(_hr(samples, start, half, pauses))
        total["avg_hr_second_half"] = _average(_hr(samples, half, end + 1, pauses))

    raw_laps = workout.get("laps") or []
    # Lap times leave out pauses. Without the recording's pauses, lap windows are
    # only known when the laps add up to the whole workout.
    placed = rec is not None or abs(
        sum(lap["moving_s"] + lap["stopped_s"] for lap in raw_laps) - (end - start)) <= 60
    laps, at, waiting = [], start, sorted(pauses)
    for lap in raw_laps:
        stop = at + lap["moving_s"] + lap["stopped_s"]
        while waiting and waiting[0][0] < stop:     # stretch over pauses in the lap
            a, b = waiting.pop(0)
            stop += max(0.0, min(b, end) - a)
        row = {k: lap[k] for k in ("index", "distance_m", "moving_s", "stopped_s", "avg_hr",
                                   "max_hr", "pace_s_km", "ascent_m", "gears")
               if lap.get(k) is not None}
        if ("avg_hr" not in row and placed
                and (avg := _average(_hr(samples, at, stop, pauses))) is not None):
            row["avg_hr"] = avg
        row.setdefault("pace_s_km", _pace(lap["distance_m"], lap["moving_s"]))
        laps.append(row)
        at = stop

    if not weighted:
        hr_source = None
        per_lap = [(r["avg_hr"], r["moving_s"]) for r in laps if r.get("avg_hr") is not None]
        if per_lap:                         # the app measured it, no samples kept
            total["avg_hr"] = _average(per_lap)
            hr_source = "the phone, per lap"
        else:
            missing.append("no heart rate from the phone or Strava")

    out: dict[str, Any] = {"total": total, "laps": laps, "hr_source": hr_source}
    if rec is None or not rec.gps:
        missing.append("no recording: no climbing, technique or per-step comparison")
    else:
        if (up := _ascent(rec)) is not None:
            total["ascent_m"] = up
        if session and rec.steps:
            out["steps"] = _steps(session, rec, rec.finished or end, samples)
        elif session:
            missing.append("the recording has no step markers: steps can't be compared")
    if not session:
        missing.append("no planned session: nothing to compare with")
    out["missing"] = missing
    return out
