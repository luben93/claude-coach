"""Heart rate for a phone workout from the same activity in Strava (the watch's).

Uses whichever source the athlete has chosen. Only the calculated results are
kept, never the stream.
"""
from __future__ import annotations

import asyncio
import logging
from datetime import timedelta, datetime, timezone
from typing import Any

from . import strava, strava_mcp
from .metrics import epoch

log = logging.getLogger("coach.strava_hr")

POINTS = 2000                  # samples asked for: a few seconds apart at most
START_SLACK = 300              # seconds between the phone's and the watch's start
TIMEOUT = 30


SPORTS = {"run": ("run",), "classic_ski": ("nordicski", "rollerski"), "ride": ("ride",)}
ANY_SPORT = ("workout",)


def _same_sport(activity: dict[str, Any], sport: str) -> bool:
    theirs = (activity.get("sport_type") or "").lower()
    return not theirs or theirs in ANY_SPORT or any(x in theirs for x in SPORTS.get(sport, ()))


def _off(theirs: float | None, ours: float) -> float | None:
    return abs(theirs - ours) / ours if theirs and ours else None


def match(activities: list[dict[str, Any]], workout: dict[str, Any],
          longitude: float | None = None) -> tuple[dict[str, Any], float] | None:
    """(activity, its start in epoch seconds) for the same outing, or None.

    With a UTC start the two must begin within minutes. With only a local start
    the difference is a time zone, a whole quarter hour: it has to fit the
    workout's place (`longitude`), or else both distance and time must agree well.
    """
    started = epoch(workout["started_at"])
    best = None
    for a in activities:
        summary = a.get("summary") or a
        differs = _off(summary.get("distance"), workout["distance_m"])
        time_differs = _off(summary.get("moving_time"), workout["moving_s"])
        if differs is None or differs > 0.25 or (time_differs or 0) > 0.25:
            continue
        if not _same_sport(a, workout["sport"]):
            continue
        if a.get("start_utc"):
            start = epoch(a["start_utc"])
            slack = abs(start - started)
        elif a.get("start_local"):
            local = epoch(a["start_local"][:19])
            offset = round((local - started) / 900) * 900
            slack = abs(local - offset - started)
            start = local - offset
            if abs(offset) > 14 * 3600:
                continue
            if longitude is not None:           # summer time and wide zones: 2.5 h
                if abs(offset - longitude * 240) > 2.5 * 3600:
                    continue
            elif differs > 0.1 or time_differs is None or time_differs > 0.1:
                continue
        else:
            continue
        if slack <= START_SLACK:
            score = slack / START_SLACK + differs + (time_differs or 0)
            if best is None or score < best[0]:
                best = (score, a, start)
    return (best[1], best[2]) if best else None


def _samples(start: float, times: list, bpm: list) -> list[tuple[float, float]]:
    return [(start + t, float(v)) for t, v in zip(times or [], bpm or []) if v]


async def heart_rate(workout: dict[str, Any], longitude: float | None = None
                     ) -> tuple[list[tuple[float, float]], str | None]:
    """(samples, where they came from); ([], None) when Strava has none.

    Never fails the caller: the analysis does without."""
    try:
        async with asyncio.timeout(TIMEOUT):
            return await _fetch(workout, longitude)
    except Exception as e:  # the type only: replies may echo what was sent
        log.warning("no heart rate from Strava: %s", type(e).__name__)
        return [], None


async def _fetch(workout: dict[str, Any], longitude: float | None
                 ) -> tuple[list[tuple[float, float]], str | None]:
    day = datetime.fromtimestamp(epoch(workout["started_at"]), timezone.utc).date()
    first, last = str(day - timedelta(days=1)), str(day + timedelta(days=1))
    if strava_mcp.source() == "mcp":
        if not strava_mcp.is_connected():
            return [], None
        async with strava_mcp._tools() as tool:
            listed = (await tool("list_activities", first=10,
                                 range_start=f"{first}T00:00:00",
                                 range_end=f"{last}T23:59:59")).get("activities", [])
            found = match(listed, workout, longitude)
            if not found:
                return [], None
            s = await tool("get_activity_streams", activity_id=str(found[0]["id"]),
                           streams=["time", "heart_rate"], resolution=POINTS)
            samples = _samples(found[1], s.get("time"), s.get("heart_rate"))
    else:
        if not strava.is_connected():
            return [], None
        listed = await asyncio.to_thread(strava.list_activities, 10,
                                         after=first, before=last)
        found = match(listed, workout, longitude)
        if not found:
            return [], None
        s = await asyncio.to_thread(strava.get_activity_streams, found[0]["id"],
                                    "time,heartrate", POINTS)
        samples = _samples(found[1], (s.get("time") or {}).get("data"),
                           (s.get("heartrate") or {}).get("data"))
    return samples, "the watch, through Strava" if samples else None
