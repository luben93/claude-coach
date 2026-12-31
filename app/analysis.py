"""An analysis for every uploaded workout, and the next session that follows.

One background task, one job at a time, apart from chat and live cues. The queue
is the `analyses` table, so it survives a restart. Code calculates the numbers;
Claude, with no tools, words them and proposes the next session; code checks that
answer and writes the session and the training state itself, so a failure leaves
the plan as it was.
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import os
import threading
import time
from datetime import date, datetime, timedelta, timezone
from typing import Any, Literal

from pydantic import BaseModel, Field, model_validator

from . import coach, config, db, metrics, recording, strava_hr, strava_mcp, technique
from .models import Number, Session
from .snapshot import read_snapshot

log = logging.getLogger("coach.analysis")

# Wait for the phone to finish sending: a moment after the recording, longer for
# a recording that hasn't come yet.
DELAY = float(os.environ.get("COACH_ANALYSIS_DELAY", "60"))
MAX_WAIT = float(os.environ.get("COACH_ANALYSIS_MAX_WAIT", "600"))
TIMEOUT = 300
STATE_FILE = "training_state.md"
MEMORY_FILES = ("goal.md", "profile.md", "preferences.md", "week_plan.md", STATE_FILE, "journey.md")

SYSTEM = """You are the athlete's endurance coach (running, cycling, classic cross-country skiing), analysing one finished workout and deciding the next session. You get calculated facts as JSON. Use only those numbers: never invent or estimate one. When `facts.missing` says something is absent, say so plainly and draw no conclusion from it. `technique` is a rough estimate from the phone's motion, tuned on one session: present it as an estimate, say how much of the distance it covers, and never claim herringbone or kick double poling.

Answer with ONE JSON object and nothing else:
{"to_plan": "yes" | "partly" | "no" | "unplanned",
 "headline": "one short line for a list",
 "spoken": "40-90 words of plain text, read aloud: did it go to plan, one thing that improved or didn't against history, one thing for next time, and what the next session is",
 "text": "Markdown to read, a few short sections",
 "marks": [{"at_s": seconds from the start, "to_s": optional end, "text": "what happened there"}],
 "training_state": "your current view of the athlete's fatigue and weakest points, a few lines of Markdown, replacing the previous one",
 "next_session": {"id": optional, "date": "YYYY-MM-DD", "sport": "run"|"classic_ski"|"ride", "title": "...", "notes": "...",
   "steps": [{"name": "...", "end": {"type": "time"|"distance"|"lap", "value": seconds or metres}, "hr": {"min": bpm, "max": bpm}, "pace": {"min": s_per_km, "max": s_per_km}, "gear": "double_poling"|"kick_double_poling"|"diagonal"|"herringbone"|"glide", "rest": false, "cue": "short line, read aloud"}]}}

There is always a next session, dated after `today`, fitted to the athlete's fatigue and to what they lack most. To adapt or move one in `upcoming_sessions`, reuse its id. Every step that isn't rest has an `hr` range, because the live coaching judges by it; base it on the athlete's zones, and if you have to estimate them say so in `notes`. `pace` and `gear` are optional. Write every repetition as its own step. Write headline, spoken, text, marks, names and cues in {language}."""


class Mark(BaseModel):
    at_s: Number
    to_s: Number | None = None
    text: str


class Reply(BaseModel):
    to_plan: Literal["yes", "partly", "no", "unplanned"]
    headline: str = Field(min_length=1, max_length=160)
    spoken: str = Field(min_length=1, max_length=900)
    text: str = Field(min_length=1)
    training_state: str = Field(min_length=1, max_length=4000)
    next_session: Session
    marks: list[Mark] = []

    @model_validator(mode="after")
    def _usable(self) -> "Reply":
        s = self.next_session
        if date.fromisoformat(s.date[:10]) <= date.today():
            raise ValueError("next_session.date must be after today")
        if not s.steps:
            raise ValueError("next_session needs steps")
        for step in s.steps:
            if not step.rest and (not step.hr or step.hr.min is None or step.hr.max is None):
                raise ValueError(f"step {step.name!r} needs hr min and max")
        return self


def parse_reply(text: str) -> Reply:
    start, end = text.find("{"), text.rfind("}")
    if start < 0 or end < start:
        raise ValueError("no JSON object in the answer")
    return Reply.model_validate_json(text[start:end + 1])


# --- the queue ----------------------------------------------------------------
_rows = threading.Lock()      # held around each read-then-write of a queue row
def recording_path(workout_id: str):
    return db.RECORDINGS_DIR / f"{workout_id.lower()}.gz"


def _now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def _fingerprint(workout: dict[str, Any]) -> str:
    h = hashlib.sha256(json.dumps(workout, sort_keys=True).encode())
    path = recording_path(workout["id"])
    if path.exists():
        with path.open("rb") as f:
            while chunk := f.read(1 << 20):
                h.update(chunk)
    return h.hexdigest()


def schedule(workout_id: str, language: str | None = None, *, now: bool = False) -> None:
    """Queue an analysis when the workout or its recording changed (or `now`)."""
    workout = db.get_workout(workout_id)
    if workout is None:
        return
    fingerprint = _fingerprint(workout)             # slow: before the lock
    with _rows:
        _queue(workout, fingerprint, language, now)


def _queue(workout: dict[str, Any], fingerprint: str, language: str | None, now: bool) -> None:
    workout_id = workout["id"]
    body, meta, _ = db.get_analysis(workout_id) or ({}, {}, None)
    if language:
        meta["language"] = language
    if meta.get("fingerprint") == fingerprint and not now:
        return
    meta["fingerprint"] = fingerprint
    wait = 0 if now else DELAY if recording_path(workout_id).exists() else MAX_WAIT
    body = {"headline": "", "to_plan": "unplanned", "spoken": "", "text": "", **body,
            "workout_id": workout["id"], "status": "running", "updated_at": _now()}
    body.pop("error", None)
    db.put_analysis(workout_id, body, meta, time.time() + wait)


async def worker() -> None:
    await asyncio.to_thread(db.requeue_interrupted_analyses)
    while True:
        try:
            workout_id = await asyncio.to_thread(db.due_analysis, time.time())
            if workout_id:
                await _run(workout_id)
                continue
        except Exception:
            log.exception("analysis queue failed")
        await asyncio.sleep(1)


async def _run(workout_id: str) -> None:
    with _rows:
        body, meta, _ = db.get_analysis(workout_id)
        db.put_analysis(workout_id, body, meta, None)       # claimed
    started = meta.get("fingerprint")
    try:
        async with asyncio.timeout(TIMEOUT):
            result, keep = await _analyse(workout_id, meta)
        error = None
    except coach.CoachError as e:
        log.warning("analysis of %s: %s", workout_id, e)
        error = "Claude could not answer"
    except ValueError as e:
        log.warning("analysis of %s: unusable answer: %s", workout_id, e)
        error = "Claude's answer was unusable"
    except Exception:
        log.exception("analysis of %s failed", workout_id)
        error = "the analysis failed, see the server log"

    with _rows:
        current, meta, due = db.get_analysis(workout_id)
        if due is not None or meta.get("fingerprint") != started:
            return                      # changed meanwhile: it is queued again
        if not error:
            try:
                _apply(result, meta, keep)
                current = {"workout_id": keep["workout"]["id"], "status": "ready",
                           "updated_at": _now(), **keep["public"]}
            except Exception:
                log.exception("saving the analysis of %s failed", workout_id)
                error = "the analysis could not be saved, see the server log"
        if error:
            current.update(status="failed", error=error, updated_at=_now())
        db.put_analysis(workout_id, current, meta, None)


def _replaceable(session_id: str) -> bool:
    """Only a plan that is still ahead and that no workout has followed."""
    old = db.get_session(session_id)
    return old is None or (old["date"][:10] > str(date.today())
                           and not db.session_done(session_id))


def _apply(result: Reply, meta: dict[str, Any], keep: dict[str, Any]) -> None:
    """Write what a good answer changes: the next session and the training state."""
    meta["totals"] = keep["totals"]
    meta["techniques"] = keep["public"].get("techniques")
    if db.has_newer_workout(keep["workout"]["id"]):
        return              # an old workout again: the plan has moved past it
    session = result.next_session.model_dump(exclude_none=True)
    planned = keep["workout"].get("session_id")
    base = f"{session['date'][:10]}-{session['sport']}"
    candidates = [session.get("id"), meta.get("next_session_id"), base,
                  *(f"{base}-{n}" for n in range(2, 50))]
    session["id"] = next(c for c in candidates if c and c != planned and _replaceable(c))
    db.save_session(session)
    config.MEMORY_DIR.mkdir(parents=True, exist_ok=True)
    tmp = config.MEMORY_DIR / f"{STATE_FILE}.tmp"
    tmp.write_text(f"# Training state, {date.today()}\n\n{result.training_state.strip()}\n")
    tmp.replace(config.MEMORY_DIR / STATE_FILE)
    meta["next_session_id"] = keep["public"]["next_session_id"] = session["id"]


# --- one analysis --------------------------------------------------------------
def _memory() -> dict[str, str]:
    out = {}
    for name in MEMORY_FILES:
        try:
            out[name] = (config.MEMORY_DIR / name).read_text()[-4000:]
        except OSError:
            continue
    return out


def _recent_activities() -> list[dict[str, Any]]:
    """All sports, for judging fatigue. Only from the source now in use."""
    snap = read_snapshot(config.SNAPSHOT_PATH) or {}
    if snap.get("source", "rest") != strava_mcp.source():
        return []
    keys = ("iso_date", "sport", "distance_km", "moving_s", "elevation_m", "avg_hr")
    return [{k: r.get(k) for k in keys if r.get(k) is not None} for r in snap.get("rides", [])[:10]]


def _history(workout: dict[str, Any], session: dict[str, Any] | None) -> list[dict[str, Any]]:
    """Earlier workouts in the same sport, newest first."""
    sessions = {s["id"]: s for s in db.list_sessions()}
    out = []
    for w in db.list_workouts(200):
        if (w["sport"] != workout["sport"] or w["id"] == workout["id"]
                or metrics.epoch(w["started_at"]) >= metrics.epoch(workout["started_at"])):
            continue
        body, meta, _ = db.get_analysis(w["id"]) or ({}, {}, None)
        planned = sessions.get(w.get("session_id"))
        row = {"date": w["started_at"][:10], "title": planned and planned["title"],
               "same_kind": bool(planned and session and planned["title"] == session["title"]),
               "distance_m": w["distance_m"], "moving_s": w["moving_s"],
               "effort": w.get("effort"), "note": w.get("note"),
               "totals": meta.get("totals"), "techniques": meta.get("techniques"),
               "to_plan": body.get("to_plan") if body.get("status") == "ready" else None,
               "headline": body.get("headline") or None}
        out.append({k: v for k, v in row.items() if v not in (None, "")})
    same = [r for r in out if r.get("same_kind")][:4]
    return same + [r for r in out if not r.get("same_kind")][:8 - len(same)]


def _calculate(workout: dict[str, Any], session: dict[str, Any] | None,
               rec: recording.Recording | None, samples: list, source: str | None):
    facts = metrics.facts(workout, session, rec, samples, source)
    judged = (technique.judge(rec)
              if rec is not None and workout["sport"] == "classic_ski" else None)
    return facts, judged


async def _analyse(workout_id: str, meta: dict[str, Any]) -> tuple[Reply, dict[str, Any]]:
    workout = db.get_workout(workout_id)
    session = db.get_session(workout["session_id"]) if workout.get("session_id") else None
    path = recording_path(workout_id)
    rec = await asyncio.to_thread(recording.read, path) if path.exists() else None

    samples, source = (rec.hr if rec else []), "the phone"
    if len(samples) < workout["moving_s"] / 10:          # little or nothing
        place = rec.gps[0][2] if rec and rec.gps else None
        other, where = await strava_hr.heart_rate(workout, place)
        if len(other) > len(samples):
            samples, source = other, where
    facts, judged = await asyncio.to_thread(_calculate, workout, session, rec, samples, source)

    started = metrics.epoch(workout["started_at"])
    data = {
        "today": str(date.today()),
        "workout": {k: workout[k] for k in ("sport", "started_at", "effort", "note", "cues")
                    if workout.get(k) not in (None, "", [])},
        "planned_session": session,
        "facts": facts,
        "history": _history(workout, session),
        "upcoming_sessions": db.list_sessions(str(date.today() + timedelta(days=1)))[:10],
        "recent_activities": _recent_activities(),
        "memory": _memory(),
    }
    if judged:
        data["technique"] = {
            "techniques": judged["techniques"], "covers_share": judged["technique_covers"],
            "segments": [{"from_s": round(a - started), "to_s": round(b - started), "gear": g}
                         for a, b, g in judged["segments"]][:60]}

    system = SYSTEM.replace("{language}", "Swedish" if meta.get("language") == "sv" else "English")
    prompt = json.dumps(data, ensure_ascii=False)
    try:
        result = parse_reply(await coach.analyze(system, prompt))
    except ValueError as e:
        log.info("analysis of %s: asking again: %s", workout_id, e)
        result = parse_reply(await coach.analyze(
            system, f"{prompt}\n\nYour previous answer was rejected: {str(e)[:600]}"))

    public: dict[str, Any] = {
        "to_plan": result.to_plan if session else "unplanned",
        "headline": result.headline, "spoken": result.spoken, "text": result.text}
    if judged:
        public["techniques"] = judged["techniques"]
        public["technique_covers"] = judged["technique_covers"]
    if result.marks:
        public["marks"] = [m.model_dump(exclude_none=True) for m in result.marks]
    return result, {"workout": workout, "public": public, "totals": facts["total"]}
