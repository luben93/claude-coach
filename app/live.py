"""Live cues: put the phone's verdict into words, fast.

The phone decides by rules what the athlete should do; the model only words it.
Each workout gets one warm Haiku session, separate from the chat. A session is
owned by one task from connect to disconnect (the SDK requires that), so cues
reach it through a queue.
"""
from __future__ import annotations

import asyncio
import json
import logging
from typing import Any

from . import claude_cli, coach
from .models import CueRequest

log = logging.getLogger("coach.live")

ANSWER_TIMEOUT = 5.0        # the app waits this long, then gets a 204
MODEL_TIMEOUT = 30.0        # a session that takes longer than this is dropped
IDLE_TIMEOUT = 20 * 60      # close a workout's session after this much silence
MAX_SESSIONS = 3
MAX_CUE_CHARS = 300

SYSTEM_PROMPT = """You are the voice in an athlete's headphones during a workout (running, classic cross-country skiing or cycling). Each message is one JSON event. The phone has ALREADY decided what the athlete should do (`verdict`); you only put that decision into words.

Answer with one short spoken sentence, at most about 20 words, in the language given by `language`. Plain text only: no markdown, emoji, quotes or preamble.

Verdicts:
- keep: carry on exactly as now.
- ease: back off a little, towards the step's targets.
- push: pick it up, only as far as the step's targets.
- next: the next section starts; say what it is, from `next_step`.
- rest: recover.

Hard rules:
- Never change the verdict, and never ask for more than the step's targets ask.
- Never add or invent distance, time, repetitions, intervals or a harder effort.
- Never suggest stopping or standing still to bring the heart rate down.
- Only mention numbers that are in the event. Pace is already written as min:sec per km."""


class _Warm:
    def __init__(self, workout_id: str) -> None:
        self.queue: asyncio.Queue = asyncio.Queue()
        self.task = asyncio.create_task(_serve(workout_id, self))


_sessions: dict[str, _Warm] = {}


def _clock(seconds: float) -> str:
    total = round(seconds)
    return f"{total // 60}:{total % 60:02d}/km"


def _prompt(req: CueRequest) -> str:
    """The event as the model sees it, with paces already formatted."""
    event = req.model_dump(exclude_none=True, exclude={"workout_id", "session_id"})
    lap = event["lap"]
    if "pace_s_km" in lap:
        lap["pace"] = _clock(lap.pop("pace_s_km"))
    for key in ("step", "next_step"):
        pace = event.get(key, {}).get("pace")
        if pace:
            event[key]["pace"] = {k: _clock(v) for k, v in pace.items()}
    return json.dumps(event, ensure_ascii=False)


async def _ask(client: Any, prompt: str) -> str | None:
    await client.query(prompt)
    parts: list[str] = []
    failed = None
    async for msg in client.receive_response():
        claude_cli.saw_model(msg)
        if getattr(msg, "is_error", False) or getattr(msg, "error", None):
            failed = getattr(msg, "result", None) or getattr(msg, "error", None) or "error"
        content = getattr(msg, "content", None)
        if isinstance(content, list):
            parts += [b.text for b in content if getattr(b, "text", None)]
    if failed:
        raise coach.CoachError(str(failed))
    text = " ".join("".join(parts).split())
    return text if 0 < len(text) <= MAX_CUE_CHARS else None


async def _serve(workout_id: str, warm: _Warm) -> None:
    loop = asyncio.get_running_loop()
    answer: asyncio.Future | None = None
    try:
        cli = await asyncio.to_thread(claude_cli.cli_path)
        client = coach.cue_client(SYSTEM_PROMPT, cli)
        await asyncio.wait_for(client.connect(), MODEL_TIMEOUT)
        try:
            while True:
                item = await asyncio.wait_for(warm.queue.get(), IDLE_TIMEOUT)
                if item is None:
                    break
                prompt, answer = item
                if answer.done():       # the app already gave up on this one
                    continue
                text = await asyncio.wait_for(_ask(client, prompt), MODEL_TIMEOUT)
                if not answer.done():
                    answer.set_result(text)
        finally:
            await client.disconnect()
    except asyncio.TimeoutError:
        log.info("cue session %s closed (idle or model too slow)", workout_id)
    except Exception:
        log.exception("cue session %s failed", workout_id)
    finally:
        if _sessions.get(workout_id) is warm:
            del _sessions[workout_id]
        pending = [answer] if answer else []
        while not warm.queue.empty():
            item = warm.queue.get_nowait()
            if item:
                pending.append(item[1])
        for fut in pending:
            if not fut.done():
                fut.set_result(None)


async def cue(req: CueRequest) -> str | None:
    """The spoken line, or None if there is none within ANSWER_TIMEOUT."""
    key = req.workout_id.lower()
    warm = _sessions.get(key)
    if warm is None:
        while len(_sessions) >= MAX_SESSIONS:
            close(next(iter(_sessions)))
        warm = _sessions[key] = _Warm(key)
    answer: asyncio.Future = asyncio.get_running_loop().create_future()
    warm.queue.put_nowait((_prompt(req), answer))
    try:
        return await asyncio.wait_for(answer, ANSWER_TIMEOUT)
    except asyncio.TimeoutError:
        return None         # the session stays warm and finishes on its own


def close(workout_id: str) -> None:
    warm = _sessions.pop(workout_id.lower(), None)
    if warm:
        warm.queue.put_nowait(None)


async def shutdown() -> None:
    warms = list(_sessions.values())
    for workout_id in list(_sessions):
        close(workout_id)
    if warms:
        await asyncio.wait([w.task for w in warms], timeout=5)
