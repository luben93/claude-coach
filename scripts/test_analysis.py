"""Unit tests for the workout calculations, on made-up data. Run in the image:

    docker run --rm -v "$PWD/scripts:/srv/scripts:ro" -w /srv coach-smoke \
        python -m unittest discover -s scripts -p 'test_*.py'
"""
from __future__ import annotations

import asyncio
import gzip
import json
import math
import tempfile
import unittest
from datetime import date, timedelta
from pathlib import Path

from app import analysis, config, db, geo, metrics, recording, strava, strava_hr, strava_mcp, technique

T0 = 1_800_000_000.0          # start of every made-up workout, epoch seconds
M_PER_DEG = 111_195.0         # metres per degree of latitude


def motion(kind: str, start: float, seconds: int) -> list[str]:
    """50 Hz motion lines. Gravity along y; `bend` rotates around x, twist around y."""
    bend, period, twist = {"double": (2.4, 1.06, 0.1), "diagonal": (0.6, 1.3, 0.2),
                           "glide": (0.0, 1.0, 0.0), "pocket": (1.4, 1.35, 1.2)}[kind]
    lines = []
    for i in range(seconds * 50):
        t = start + i / 50
        s = math.sin(2 * math.pi * t / period)
        noise = 0.05 * math.sin(i * 2.13) * math.sin(i * 0.77)
        lines.append(f"{t * 1000:.1f},0,0,0,{bend * s + noise:.4f},{twist * s:.4f},0,0,1,0")
    return lines


def record(parts: list[tuple[str, int, float]], events: list[str] = (), hr=()) -> bytes:
    """parts: (kind, seconds, speed m/s), one after the other, heading north."""
    gps, mot, t, north = [], [], T0, 0.0
    for kind, seconds, speed in parts:
        for i in range(seconds):
            north += speed
            gps.append(f"gps,{(t + i) * 1000:.0f},{60 + north / M_PER_DEG:.7f},10,100,{speed},5")
        mot += motion(kind, t, seconds)
        t += seconds
    lines = gps + [f"hr,{(T0 + s) * 1000:.0f},{bpm}" for s, bpm in hr] + list(events)
    text = "\n".join(lines + ["ms,ax,ay,az,rx,ry,rz,gx,gy,gz"] + mot) + "\n"
    return gzip.compress(text.encode())


def read(data: bytes) -> recording.Recording:
    with tempfile.NamedTemporaryFile(suffix=".gz") as f:
        f.write(data)
        f.flush()
        return recording.read(Path(f.name))


def gears(result: dict) -> dict[str, int]:
    return {g["gear"]: g["moving_s"] for g in result["techniques"]}


class Technique(unittest.TestCase):
    def test_tells_double_poling_diagonal_and_glide_apart(self):
        r = technique.judge(read(record(
            [("double", 100, 2.7), ("diagonal", 100, 1.5), ("glide", 60, 4.5)])))
        got = gears(r)
        self.assertAlmostEqual(got["double_poling"], 100, delta=12)
        self.assertAlmostEqual(got["diagonal"], 100, delta=12)
        self.assertAlmostEqual(got["glide"], 60, delta=12)
        self.assertGreater(r["technique_covers"], 0.9)
        metres = {g["gear"]: g["distance_m"] for g in r["techniques"]}
        self.assertAlmostEqual(metres["double_poling"], 270, delta=40)

    def test_a_phone_in_a_pocket_is_not_judged(self):
        r = technique.judge(read(record([("pocket", 500, 2.0), ("double", 400, 2.7)])))
        self.assertEqual(set(gears(r)), {"double_poling"})
        metres = 500 * 2.0 + 400 * 2.7
        self.assertAlmostEqual(r["technique_covers"], 400 * 2.7 / metres, delta=0.08)

    def test_no_motion_means_no_verdict(self):
        data = gzip.compress(f"gps,{T0 * 1000:.0f},60,10,100,2,5\n".encode())
        self.assertIsNone(technique.judge(read(data)))


class Reading(unittest.TestCase):
    def test_parses_events_and_skips_broken_lines(self):
        data = gzip.compress((
            f"gps,{T0 * 1000},60,10,100,2,5,1,1,1,1\nhr,{T0 * 1000 + 500},133\n"
            f"step,{T0 * 1000},1,double_poling,Rep, one\ngps,garbage\nhr,\n"
            f"pause,{T0 * 1000 + 1000}\nresume,{T0 * 1000 + 2000}\n"
            "ms,ax,ay,az,rx,ry,rz,gx,gy,gz\n1,2,3\n").encode())
        rec = read(data)
        self.assertEqual(rec.hr, [(T0 + 0.5, 133.0)])
        self.assertEqual(len(rec.gps), 1)
        self.assertEqual(rec.steps, [(T0, 1, "Rep, one")])
        self.assertEqual(rec.pauses, [(T0 + 1, T0 + 2)])
        self.assertEqual(len(rec.motion), 0)


def workout(**extra) -> dict:
    return {"id": "w1", "sport": "run", "started_at": "2027-01-15T08:00:00Z",
            "ended_at": "2027-01-15T08:10:00Z", "distance_m": 1800, "moving_s": 600,
            "laps": [{"index": 0, "distance_m": 900, "moving_s": 300, "stopped_s": 0},
                     {"index": 1, "distance_m": 900, "moving_s": 300, "stopped_s": 0}],
            "cues": [], **extra}


SESSION = {"id": "s1", "date": "2027-01-15", "sport": "run", "title": "Two blocks", "steps": [
    {"name": "Easy", "end": {"type": "time", "value": 300}, "hr": {"min": 120, "max": 140},
     "rest": False, "cue": ""},
    {"name": "Hard", "end": {"type": "distance", "value": 1000}, "hr": {"min": 150, "max": 165},
     "rest": False, "cue": ""}]}


class Facts(unittest.TestCase):
    def test_planned_against_done_per_step(self):
        hr = [(s, 130 if s < 300 else 170) for s in range(600)]
        rec = read(record([("glide", 600, 3.0)],
                          events=[f"step,{T0 * 1000:.0f},1,,Easy",
                                  f"step,{(T0 + 300) * 1000:.0f},2,,Hard"], hr=hr))
        f = metrics.facts(workout(), SESSION, rec, rec.hr, "phone")
        easy, hard = f["steps"]
        self.assertEqual(easy["done"]["time_s"], 300)
        self.assertAlmostEqual(easy["done"]["distance_m"], 900, delta=10)
        self.assertEqual((easy["done"]["hr_in_s"], easy["done"]["hr_above_s"]), (300, 0))
        self.assertEqual((hard["done"]["hr_in_s"], hard["done"]["hr_above_s"]), (0, 300))
        self.assertEqual(hard["planned"]["end"]["value"], 1000)
        self.assertEqual(f["total"]["avg_hr"], 150)
        self.assertEqual(f["laps"][1]["avg_hr"], 170)
        self.assertEqual(f["missing"], [])

    def test_says_what_is_missing_and_invents_nothing(self):
        f = metrics.facts(workout(), SESSION, None, [], None)
        self.assertNotIn("steps", f)
        self.assertIsNone(f["total"].get("avg_hr"))
        self.assertIn("no heart rate", " ".join(f["missing"]))
        self.assertIn("no recording", " ".join(f["missing"]))

    def test_heart_rate_known_per_lap_is_not_called_missing(self):
        w = workout()
        w["laps"][0]["avg_hr"], w["laps"][1]["avg_hr"] = 130, 170
        f = metrics.facts(w, None, None, [], None)
        self.assertEqual(f["total"]["avg_hr"], 150)
        self.assertEqual(f["hr_source"], "the phone, per lap")
        self.assertNotIn("no heart rate", " ".join(f["missing"]))


class StravaMatch(unittest.TestCase):
    """The workout started 08:00 UTC; Strava gives local time."""

    def activity(self, start_local: str, distance: float) -> dict:
        return {"id": 1, "start_local": start_local, "summary": {"distance": distance}}

    def test_allows_for_the_time_zone(self):
        found = strava_hr.match([self.activity("2027-01-15T09:01:30", 1750)], workout(),
                                longitude=18.0)
        self.assertEqual(found[1], metrics.epoch("2027-01-15T08:01:30Z"))

    def test_another_outing_is_not_the_same(self):
        for a in (self.activity("2027-01-15T09:08:00", 1800),
                  self.activity("2027-01-15T09:00:00", 9000)):
            self.assertIsNone(strava_hr.match([a], workout(), longitude=18.0))


def reply(**changes) -> str:
    day = (date.today() + timedelta(days=2)).isoformat()
    body = {"to_plan": "partly", "headline": "Too hard in the second block",
            "spoken": "You ran both blocks. " * 8, "text": "## Plan\nPartly.",
            "training_state": "Tired legs.",
            "next_session": {"date": day, "sport": "run", "title": "Easy", "steps": [
                {"name": "Easy", "end": {"type": "time", "value": 1800},
                 "hr": {"min": 120, "max": 140}, "rest": False, "cue": "Easy"}]}}
    body.update(changes)
    return "```json\n" + json.dumps(body) + "\n```"


class Pauses(unittest.TestCase):
    def test_a_pause_ended_by_finish_is_still_a_pause(self):
        data = gzip.compress((f"pause,{(T0 + 600) * 1000:.0f}\n"
                              f"finish,{(T0 + 1800) * 1000:.0f}\n").encode())
        self.assertEqual(read(data).pauses, [(T0 + 600, T0 + 1800)])

    def test_laps_after_a_pause_get_their_own_heart_rate(self):
        # lap times don't count the pause: 5 min at 130, 5 min paused, 5 min at 170
        hr = [(s, 130 if s < 300 else 90 if s < 600 else 170) for s in range(900)]
        rec = read(record([("glide", 900, 3.0)], hr=hr, events=[
            f"pause,{(T0 + 300) * 1000:.0f}", f"resume,{(T0 + 600) * 1000:.0f}"]))
        w = workout(ended_at="2027-01-15T08:15:00Z")
        f = metrics.facts(w, None, rec, rec.hr, "phone")
        self.assertEqual([lap["avg_hr"] for lap in f["laps"]], [130, 170])

    def test_without_the_recording_unexplained_time_means_no_lap_heart_rate(self):
        samples = [(T0 + s, 150.0) for s in range(900)]
        f = metrics.facts(workout(ended_at="2027-01-15T08:15:00Z"), None, None, samples, "watch")
        self.assertNotIn("avg_hr", f["laps"][1])

    def test_walking_during_a_pause_is_not_distance(self):
        rec = read(record([("glide", 900, 3.0)], events=[
            f"pause,{(T0 + 300) * 1000:.0f}", f"resume,{(T0 + 600) * 1000:.0f}"]))
        self.assertAlmostEqual(geo.track(rec)[-1][1], 1800, delta=20)


class SameOuting(unittest.TestCase):
    def activity(self, n, start_local, sport="Run", distance=1800, **more):
        return {"id": n, "start_local": start_local, "sport_type": sport,
                "summary": {"distance": distance, "moving_time": 600}, **more}

    def test_a_known_utc_start_beats_any_time_zone_guess(self):
        morning = self.activity(1, "2027-01-15T01:00:00", start_utc="2027-01-15T00:00:00Z")
        self.assertIsNone(strava_hr.match([morning], workout()))

    def test_the_place_rules_out_another_time_of_day(self):
        morning = self.activity(1, "2027-01-15T01:00:00")     # 8 h before, local
        evening = self.activity(2, "2027-01-15T09:02:00")
        found = strava_hr.match([morning, evening], workout(), longitude=18.0)
        self.assertEqual(found[0]["id"], 2)
        self.assertIsNone(strava_hr.match([morning], workout(), longitude=18.0))

    def test_another_sport_is_another_outing(self):
        ride = self.activity(1, "2027-01-15T09:00:00", sport="Ride")
        self.assertIsNone(strava_hr.match([ride], workout(), longitude=18.0))

    def test_a_timeout_only_costs_the_heart_rate(self):
        def slow(*a, **k):
            raise TimeoutError("read timed out")
        saved = strava.is_connected, strava.list_activities, strava_mcp.source
        strava.is_connected, strava.list_activities = (lambda: True), slow
        strava_mcp.source = lambda: "rest"
        try:
            self.assertEqual(asyncio.run(strava_hr.heart_rate(workout())), ([], None))
        finally:
            strava.is_connected, strava.list_activities, strava_mcp.source = saved


class Plan(unittest.TestCase):
    """What a new analysis may overwrite."""

    def setUp(self):
        config.DATA_DIR.mkdir(parents=True, exist_ok=True)
        db.init()
        db._run("DELETE FROM sessions")          # a throwaway database in the container
        db._run("DELETE FROM workouts")

    def apply(self, meta, newest=True, **next_session):
        result = analysis.parse_reply(reply())
        result.next_session = result.next_session.model_copy(update=next_session)
        keep = {"workout": db.get_workout("w1"), "public": {}, "totals": {}}
        analysis._apply(result, meta, keep)
        return keep["public"].get("next_session_id")

    def save_workout(self, wid, started, session_id=None):
        db.save_workout(wid, {"sport": "run", "started_at": started, "ended_at": started,
                              "distance_m": 1, "moving_s": 1, "laps": [], "cues": [],
                              "session_id": session_id})

    def test_a_session_already_done_is_left_alone(self):
        day = (date.today() + timedelta(days=2)).isoformat()
        db.save_session({"id": "done", "date": day, "sport": "run", "title": "Done", "steps": []})
        self.save_workout("w1", "2027-01-15T08:00:00Z", session_id="done")
        for meta, given in (({"next_session_id": "done"}, None), ({}, "done")):
            got = self.apply(meta, id=given)
            self.assertNotEqual(got, "done")
            self.assertEqual(db.get_session("done")["title"], "Done")

    def test_an_old_workout_does_not_change_the_plan(self):
        self.save_workout("w1", "2027-01-15T08:00:00Z")
        self.save_workout("w2", "2027-01-16T08:00:00Z")
        self.assertIsNone(self.apply({}))
        self.assertEqual(db.list_sessions(), [])


class Rhythm(unittest.TestCase):
    def test_slow_swaying_is_not_a_rhythm(self):
        import numpy as np
        t = np.arange(400) / 50
        self.assertLess(technique._rhythm(np.sin(2 * np.pi * t / 6)), 0.45)
        self.assertGreater(technique._rhythm(np.sin(2 * np.pi * t / 1.3)), 0.8)


class Reply(unittest.TestCase):
    def test_accepts_a_fenced_answer(self):
        r = analysis.parse_reply(reply())
        self.assertEqual(r.to_plan, "partly")
        self.assertEqual(r.next_session.sport, "run")

    def test_the_next_session_must_be_usable_by_the_live_coach(self):
        for bad in ({"date": date.today().isoformat()}, {"steps": []},
                    {"steps": [{"name": "Easy", "end": {"type": "lap"}, "rest": False}]}):
            good = json.loads(reply().strip("`json\n"))["next_session"]
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                analysis.parse_reply(reply(next_session={**good, **bad}))


if __name__ == "__main__":
    unittest.main()
