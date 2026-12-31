"""The API shapes shared with the iPhone app. Field names are fixed by the app.

Times are ISO 8601, distances metres, durations seconds, pace seconds per km,
heart rate bpm.
"""
from __future__ import annotations

from datetime import date, datetime
from typing import Any, Literal

from pydantic import BaseModel, Field, field_validator

Sport = Literal["run", "classic_ski", "ride"]
Gear = Literal["double_poling", "kick_double_poling", "diagonal", "herringbone", "glide"]
MeasureType = Literal["distance", "time", "lap"]
# int stays int in the JSON (140, not 140.0): the app decodes some as integers.
Number = int | float
ID_PATTERN = r"^[A-Za-z0-9_-]{1,64}$"


def _iso(v: str) -> str:
    datetime.fromisoformat(v.replace("Z", "+00:00"))  # ValueError -> 422
    return v


class Measure(BaseModel):
    type: MeasureType
    value: Number | None = None


class Range(BaseModel):
    min: Number | None = None
    max: Number | None = None


class Step(BaseModel):
    name: str
    end: Measure
    hr: Range | None = None
    pace: Range | None = None
    gear: Gear | None = None
    rest: bool = False
    cue: str = ""


class Session(BaseModel):
    id: str | None = Field(None, pattern=ID_PATTERN)
    date: str
    sport: Sport
    title: str
    notes: str | None = None
    steps: list[Step]

    @field_validator("date")
    @classmethod
    def _date(cls, v: str) -> str:
        date.fromisoformat(v[:10])
        return _iso(v)


class Lap(BaseModel):
    index: int
    distance_m: Number
    moving_s: Number
    stopped_s: Number
    avg_hr: Number | None = None
    max_hr: Number | None = None
    pace_s_km: Number | None = None
    ascent_m: Number | None = None
    gears: dict[str, Number] | None = None


class CueRequest(BaseModel):
    workout_id: str = Field(pattern=ID_PATTERN)
    session_id: str | None = None
    sport: Sport
    language: str
    verdict: Literal["keep", "ease", "push", "next", "rest"]
    reason: str
    step: Step | None = None
    next_step: Step | None = None
    remaining: Measure | None = None
    lap: Lap


class Workout(BaseModel):
    session_id: str | None = None
    sport: Sport
    started_at: str
    ended_at: str
    distance_m: Number
    moving_s: Number
    laps: list[Lap]
    cues: list[Any]
    gears: dict[str, Number] | None = None
    effort: int | None = Field(None, ge=1, le=10)
    note: str | None = None

    _times = field_validator("started_at", "ended_at")(_iso)
