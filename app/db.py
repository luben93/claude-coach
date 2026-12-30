"""Planned sessions and recorded workouts, in SQLite on the data volume.

Each row keeps the whole API object as JSON; only what is filtered or sorted on
gets a column. Recordings are files under <data>/workouts.
"""
from __future__ import annotations

import json
import sqlite3
import uuid
from contextlib import closing
from datetime import datetime, timezone
from typing import Any

from . import config

DB_PATH = config.DATA_DIR / "coach.db"
RECORDINGS_DIR = config.DATA_DIR / "workouts"

_SCHEMA = """
CREATE TABLE IF NOT EXISTS sessions (
    id TEXT PRIMARY KEY, day TEXT NOT NULL, body TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS workouts (
    id TEXT PRIMARY KEY COLLATE NOCASE, started REAL NOT NULL, body TEXT NOT NULL);
"""


def init() -> None:
    RECORDINGS_DIR.mkdir(parents=True, exist_ok=True)
    with closing(sqlite3.connect(DB_PATH)) as con:
        con.executescript(_SCHEMA)


def _run(sql: str, args: tuple = ()) -> list[tuple]:
    with closing(sqlite3.connect(DB_PATH, timeout=10)) as con, con:
        return con.execute(sql, args).fetchall()


def save_session(session: dict[str, Any]) -> dict[str, Any]:
    """Insert or replace by id; a missing id gets a new one."""
    session = {**session, "id": session.get("id") or str(uuid.uuid4())}
    _run("INSERT OR REPLACE INTO sessions (id, day, body) VALUES (?, ?, ?)",
         (session["id"], session["date"][:10], json.dumps(session)))
    return session


def list_sessions(first: str = "", last: str = "") -> list[dict[str, Any]]:
    """Sessions by date, oldest first. Both bounds are inclusive YYYY-MM-DD."""
    rows = _run("SELECT body FROM sessions WHERE day >= ? AND day <= ? ORDER BY day, id",
                (first[:10] or "0000-00-00", last[:10] or "9999-99-99"))
    return [json.loads(r[0]) for r in rows]


def _epoch(iso: str) -> float:
    dt = datetime.fromisoformat(iso.replace("Z", "+00:00"))
    return (dt if dt.tzinfo else dt.replace(tzinfo=timezone.utc)).timestamp()


def save_workout(workout_id: str, workout: dict[str, Any]) -> dict[str, Any]:
    workout = {"id": workout_id, **workout}
    _run("INSERT OR REPLACE INTO workouts (id, started, body) VALUES (?, ?, ?)",
         (workout_id, _epoch(workout["started_at"]), json.dumps(workout)))
    return workout


def list_workouts(limit: int) -> list[dict[str, Any]]:
    rows = _run("SELECT body FROM workouts ORDER BY started DESC LIMIT ?", (limit,))
    return [json.loads(r[0]) for r in rows]


def get_workout(workout_id: str) -> dict[str, Any] | None:
    rows = _run("SELECT body FROM workouts WHERE id = ?", (workout_id,))
    return json.loads(rows[0][0]) if rows else None
