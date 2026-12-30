"""Fault-injection stand-in for app/coach.py, used by scripts/smoke_test.sh.

Mounted over /srv/app/coach.py in the last smoke-test phase. Streams a slow,
deterministic reply so the test can drop the connection mid-turn and prove the
server keeps the turn alive and the stream resumes at the right offset. Also
stands in for the Haiku cue session: a cue whose reason contains "slow" answers
too late, so the server must send 204.
"""
import asyncio
import json
from types import SimpleNamespace

SDK_AVAILABLE = True


class CoachError(Exception):
    pass


async def stream_reply(message, history):
    for i in range(40):
        await asyncio.sleep(0.25)   # ~10s total
        yield f"chunk-{i:02d} "


class _CueClient:
    async def connect(self):
        pass

    async def disconnect(self):
        pass

    async def query(self, prompt):
        self.event = json.loads(prompt)

    async def receive_response(self):
        if "slow" in self.event["reason"]:
            await asyncio.sleep(7)
        text = f"{self.event['verdict']} at {self.event['lap'].get('pace', 'this pace')}"
        yield SimpleNamespace(content=[SimpleNamespace(text=text)], model="fake-haiku")


def cue_client(system_prompt, cli):
    return _CueClient()
