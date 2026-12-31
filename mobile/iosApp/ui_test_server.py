#!/usr/bin/env python3
"""A made-up coach server for CoachUITests, on http://localhost:18091 or the port given."""
import datetime
import gzip
import json
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PLAN = "**Focus:** base\n\n| Day | Session | Target |\n|---|---|---|\n| Mon | Easy ski, relaxed technique in rolling terrain | 60 min |\n"
STEPS = [
    {"name": "Warm up", "end": {"type": "distance", "value": 300}, "hr": {"max": 140}, "cue": "Relaxed."},
    {"name": "Threshold", "end": {"type": "distance", "value": 4000}, "hr": {"min": 150, "max": 160}, "gear": "double_poling"},
    {"name": "Easy", "end": {"type": "time", "value": 120}},
]


ANALYSIS = {"workout_id": "w1", "status": "ready", "to_plan": "partly", "headline": "Steady, but the climbs got too hard",
            "spoken": "Mostly to plan. You kept the easy parts easy, but went over the limit on two climbs. Next time, start them slower. "
                      "Your next session is an easy hour tomorrow.",
            "text": "## To plan\n\nThe warm-up was **on target**.\n\n## Progress\n\nSame pace at a lower heart rate.",
            "techniques": [{"gear": "double_poling", "moving_s": 900, "distance_m": 2600}, {"gear": "diagonal", "moving_s": 700, "distance_m": 1100}],
            "technique_covers": 0.45}
WORKOUT = {"id": "w1", "sport": "classic_ski", "distance_m": 7500, "moving_s": 3900, "cues": [], "has_recording": True,
           "laps": [{"index": 1, "distance_m": 1000, "moving_s": 420, "stopped_s": 0, "avg_hr": 151, "pace_s_km": 420}]}


class State:
    def reset(self):
        self.analysed = 0.0  # when the running analysis is ready
        self.session_id = str(time.time())  # one that's done isn't offered again
        self.messages, self.turn, self.uploads, self.cues, self.fail, self.recordings, self.planned, self.days = [], None, {}, [], False, {}, True, 0


state = State()
state.reset()


def reply(turn):
    for word in ("## Easy day\n\nKeep it **calm** 🎿. " * 12).split(" "):
        time.sleep(0.03)
        turn["text"] += word + " "
        turn["length"] = len(turn["text"])
    state.messages.append({"role": "assistant", "content": turn["text"]})
    state.planned = True  # the coach saves the session it was asked for
    turn["status"] = "done"


class Handler(BaseHTTPRequestHandler):
    def answer(self, body, code=200):
        data = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def body(self):
        return json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")

    def do_GET(self):
        path, _, query = self.path.partition("?")
        if path == "/test/state":
            return self.answer({"uploads": len(state.uploads), "cues": len(state.cues), "messages": len(state.messages),
                                "effort": [u.get("effort") for u in state.uploads.values()][-1:],
                                "events": [line.split(",")[0] for r in list(state.recordings.values())[-1:] for line in r.splitlines()]})
        if state.fail:
            return self.answer({"error": "broken"}, 500)
        if path == "/api/health":
            return self.answer({"authenticated": True, "onboarded": True, "strava_configured": True, "strava_connected": True,
                                "strava_source": "rest", "strava_mcp_connected": True})
        if path == "/api/snapshot":
            return self.answer({"synced_at": datetime.datetime.now(datetime.timezone.utc).isoformat(), "km_this_week": 43.2,
                                "ride_count_14d": 7, "climb_14d": 1240, "rides": [
                                    {"id": str(i), "name": "A very long activity name that has to wrap " * 2, "sport": "NordicSki",
                                     "date": "Mon Dec 28", "distance_km": 7.0, "avg_hr": 150} for i in range(12)]})
        analysis = {**ANALYSIS, "status": "running"} if time.time() < state.analysed else ANALYSIS
        if path == "/api/workouts/w1/analysis":
            return self.answer(analysis)
        if path == "/api/workouts":
            started = (datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(hours=3)).isoformat()
            return self.answer({"workouts": [{**WORKOUT, "started_at": started, "analysis": {k: analysis[k] for k in ("status", "headline", "to_plan")}}]})
        if path == "/api/week-plan":
            return self.answer({"text": PLAN})
        if path == "/api/sessions":
            if not state.planned:
                return self.answer({"sessions": []})
            today = (datetime.date.today() + datetime.timedelta(days=state.days)).isoformat()
            return self.answer({"sessions": [{"id": state.session_id, "date": today, "sport": "classic_ski", "title": "Threshold", "steps": STEPS}]})
        if path == "/api/chat/history":
            return self.answer({"messages": state.messages, "turn": state.turn, "onboarded": True})
        if path == "/api/chat/stream":
            sent = int(dict(p.split("=") for p in query.split("&"))["offset"])
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            turn = state.turn
            while True:
                finished, text = turn["status"] == "done", turn["text"]
                if len(text) > sent:
                    self.event({"type": "text", "text": text[sent:], "offset": len(text)})
                    sent = len(text)
                if finished:
                    return self.event({"type": "done"})
                time.sleep(0.05)
        self.answer({}, 404)

    def event(self, body):
        self.wfile.write(f"data: {json.dumps(body)}\n\n".encode())
        self.wfile.flush()

    def do_PUT(self):
        if self.path.endswith("/recording") and not state.fail:
            state.recordings[self.path] = gzip.decompress(self.rfile.read(int(self.headers["Content-Length"]))).decode()
            return self.answer({"ok": True})
        body = self.body()
        if state.fail:
            return self.answer({"error": "broken"}, 500)
        if self.path.startswith("/api/workouts/"):
            state.uploads[self.path] = body
        self.answer({"source": body.get("source", "")})

    def do_POST(self):
        body = self.body()
        if self.path == "/test/reset":
            state.reset()
            state.fail = body.get("fail", False)
            state.planned = body.get("planned", True)
            state.days = 0 if state.planned else 1  # the coach plans for tomorrow
            return self.answer({})
        if self.path == "/test/fail":
            state.fail = body["on"]
            return self.answer({})
        if state.fail:
            return self.answer({"error": "broken"}, 500)
        if self.path == "/api/chat/send":
            state.messages.append({"role": "user", "content": body["message"]})
            state.turn = {"id": str(time.time()), "status": "running", "text": "", "length": 0}
            threading.Thread(target=reply, args=(state.turn,), daemon=True).start()
            return self.answer({"ok": True, "turn": dict(state.turn)})
        if self.path == "/api/workouts/w1/analysis":
            state.analysed = time.time() + 4
            return self.answer({"status": "running"})
        if self.path == "/api/chat/clear":
            state.messages, state.turn = [], None
        if self.path == "/api/live/cue":
            state.cues.append(body)
            return self.answer({"text": "Ease off a touch and stay smooth."})
        if self.path == "/api/sync":
            return self.answer({"synced": True, "rides": 12})
        self.answer({"ok": True})

    def log_message(self, *args):
        pass


ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1]) if len(sys.argv) > 1 else 18091), Handler).serve_forever()
