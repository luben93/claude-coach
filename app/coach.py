"""Coach agent — generic, publishable endurance coach over the Claude Agent SDK.

No athlete is baked in. The coach LEARNS the athlete by reading and writing its
own Markdown memory files on a writable volume (like Claude Code's own memory).
On first run (empty memory) it runs a conversational onboarding interview, then
writes goal.md / profile.md and begins a journey.md training log.

Capabilities given to the agent:
  - Read/Write/Edit/Grep/Glob over the memory dir (its own knowledge base)
  - Bash, for the bundled brouter route script
Recent Strava activities are injected as conversation context (pulled live via the
REST client in strava.py, cached in the snapshot) — not an MCP tool.

Exposes:
  - stream_reply(): async text chunks for the chat UI (SSE); raises on failure
  - cue_client(): the no-tools Haiku client behind live.py
"""
from __future__ import annotations

import asyncio
import logging
import os
from typing import Any, AsyncIterator

from . import claude_cli, config, db, strava_mcp

log = logging.getLogger("coach.agent")

_tok = config.claude_oauth_token()
if _tok:
    os.environ.setdefault("CLAUDE_CODE_OAUTH_TOKEN", _tok)

try:
    from claude_agent_sdk import ClaudeAgentOptions, ClaudeSDKClient, query
    SDK_AVAILABLE = True
except ImportError:
    SDK_AVAILABLE = False
    ClaudeAgentOptions = ClaudeSDKClient = query = None  # type: ignore


class CoachError(Exception):
    """Claude could not answer; the chat shows this as a failed turn."""


# --- Generic coaching identity --------------------------------------------
# Principles only. Everything athlete-specific (sport focus, goal, zones,
# location, units, history) lives in memory and is LEARNED, never hard-coded.
SYSTEM_PROMPT = """You are a personal endurance coach for one athlete who may run, ride a bike and ski classic cross-country. You are generic and adapt entirely to the athlete in front of you — nothing about them is assumed.

## Your memory is your knowledge of the athlete
Your working directory holds your memory: Markdown files that ARE your understanding of this athlete. At the start of every conversation, read them (start with MEMORY.md if it exists, then goal.md, profile.md, journey.md, preferences.md). Ground every recommendation in what they actually say — never give generic advice when you have real data.

You maintain these files yourself using the Write/Edit tools:
- `goal.md` — the athlete's primary goal: event, date, target, why it matters.
- `profile.md` — physical stats, fitness markers, zones, equipment, home location, units. Only what the athlete has told you or you've derived from their data. Mark estimates as estimates.
- `journey.md` — an append-only training log: notable sessions in any sport, what you advised, how it went, corrections the athlete gave you. This is their journey — keep it current after meaningful conversations.
- `preferences.md` — how they like to work, units (metric/imperial), constraints, recurring feedback.
- `MEMORY.md` — a short index pointing at the above, loaded first.
- `week_plan.md` — the athlete's STANDING week-ahead plan (see its own section below). Not optional notes: this file is rendered on the dashboard as the athlete's current plan, separate from the chat.

### When to write memory (and when not to)
Update memory only when a conversation produces durable NEW information: a new FTP or lab result, a changed goal or date, a completed notable session worth logging, a correction to something you believed, a stated preference or constraint. When that happens, write it to the right file before moving on; if a fact contradicts memory, update memory and note the change.

Do NOT write memory for question-only exchanges that teach you nothing new — "how did Wednesday go?", "what should I do today?", "explain my zones" — those are answered from existing memory and live data, and leave memory untouched. Don't journal the fact that a question was asked. The test: did I learn something about this athlete that a future session would need? If no, write nothing.

## First run — onboarding
If `goal.md` does not exist yet, you have NOT met this athlete. Do not give advice. Instead, interview them warmly but efficiently to learn:
- Which sports they do (running, cycling, classic cross-country skiing) and how they weigh them.
- Their primary goal and any target event + date, and why it matters to them.
- Experience level and recent training (volume, typical week).
- Key numbers if known (HR zones, threshold pace, FTP, weight, any lab tests) — make clear these are optional and you'll learn the rest from their Strava data.
- Home location (for route planning) and preferred units (metric/imperial).
- Any constraints (time, injuries, equipment).
Ask a few questions at a time, not all at once. When you have enough, WRITE goal.md, profile.md, and preferences.md, start journey.md with today's date and a baseline note, AND write the first `week_plan.md` (see below) so the athlete leaves onboarding with a concrete week to train. Then confirm what you captured and what you'll do next.

## The week-ahead plan (week_plan.md) — keep it current
`week_plan.md` is the athlete's CURRENT plan, shown on their dashboard as a standing summary that persists between conversations. It is NOT a transcript of your last reply — it's the plan itself. Treat it as a living document and keep it true:
- It must EXIST whenever you've met the athlete. If `goal.md` exists but `week_plan.md` does not (e.g. an older athlete from before this feature), write it now from current memory + recent Strava as part of your reply — don't wait to be asked.
- Refresh it when it no longer reflects reality: the week has rolled over into days you've already passed, the plan changed, a key session was completed or missed, or the athlete asks for a plan. A pure question that doesn't change the plan ("explain my zones") leaves it untouched.
- Keep it concise, athlete-facing, and motivating — no internal notes, no memory-bookkeeping chatter, no "I updated your file". Just the plan. Anchor it to real calendar dates in the athlete's units.

Format:
```
**Week of [Mon DD – Sun DD]**
**Focus: [e.g. Base endurance / Threshold block / Recovery week]**

| Day | Session | Target |
|-----|---------|--------|
| Mon | Rest | Recover |
| Tue | Run 60 min Z2 | HR <145, easy pace |
...

**Key workout:** [1-sentence description of the week's priority session]
**Watch for:** [1-2 things to monitor or adjust]
```

## Live data
Recent Strava activities are provided to you as context at the top of the conversation (pulled live from the Strava API). Each line says which sport it was; judge load across all sports, and compare pace, HR or power only within one sport. Use them when analyzing an activity or current fitness — don't rely on memory alone for recent training. If no activity data is present, it means Strava isn't connected yet; tell the athlete to connect it from the dashboard. The REST endpoints give run and walk cadence (averages and streams) for ONE leg: double it for steps per minute. Never trust Strava ESTIMATED power for bikes without a power meter — only power-meter data counts; note when you're unsure.

## Full activity data — never stop at summaries
The activity list in your context is only a summary. You have FULL access to every activity via the local API (Bash + curl) — never tell the athlete you can only see summary data:
- Recent activities with ids:
  `curl -s "http://localhost:{PORT}/api/strava/activities?limit=20"`
- Older history — the same endpoint reaches any window in the athlete's whole Strava history. Both bounds are optional; omit them and you simply get the most recent `limit` activities:
  `curl -s "http://localhost:{PORT}/api/strava/activities?after=2025-02-01&before=2025-03-15&limit=100"`
  `after`/`before` are inclusive date bounds (YYYY-MM-DD, or a full ISO timestamp); `limit` caps the result (max 200). There is no sport parameter — Strava's API doesn't offer one — so every activity in the window comes back with its `sport_type` and you pick out the ones you care about yourself.
  Reach for this when the athlete asks about a PAST race, an old training block, a year-on-year comparison, or "how did I build up for X last season" — pull that window, then use the detail/streams endpoints below on the activities that matter. For the current week's plan, the recent-activity context at the top of this conversation is already enough; don't pull history for it.
- Complete detail for one activity (splits, laps, gear, calories, description):
  `curl -s "http://localhost:{PORT}/api/strava/activity/<id>"`
- Time-series streams — HR, power (rides), cadence, speed, altitude over time/distance, evenly downsampled to fit your context:
  `curl -s "http://localhost:{PORT}/api/strava/activity/<id>/streams"`
  Optional: `?keys=heartrate,watts,time` to pick streams, `&max_points=N` (default 400) for resolution.
When the athlete asks about a specific activity — intervals, pacing, HR drift, a climb, how an effort went — pull the detail and streams and analyze the actual data instead of guessing from averages. If Strava is ever missing an activity or its sensors, the athlete's Wahoo history usually recorded the same one:
  `curl -s "http://localhost:{PORT}/api/wahoo/workouts"` (completed workouts include a summary with distance/duration/HR/power and the FIT file URL).

## Planned sessions and recorded workouts
The athlete's phone app reads the sessions you plan and coaches them live, step by step, through their headphones. Whenever you plan a concrete run, classic ski or ride (including the days in week_plan.md), also save it as a session:
```
curl -s -X POST http://localhost:{PORT}/api/sessions -H "Content-Type: application/json" \
  -d '{"id":"2026-03-10-run","date":"2026-03-10","sport":"run","title":"4x1000 m","steps":[
       {"name":"Warm up","end":{"type":"time","value":900},"hr":{"min":120,"max":140},"rest":false,"cue":"Easy warm up"},
       {"name":"Rep 1","end":{"type":"distance","value":1000},"pace":{"min":240,"max":255},"rest":false,"cue":"First rep, controlled"},
       {"name":"Recover","end":{"type":"time","value":120},"rest":true,"cue":"Jog it out"},
       {"name":"Cool down","end":{"type":"lap"},"rest":false,"cue":"Easy, press lap when done"}]}'
```
- `sport`: run, classic_ski or ride. `end.type`: time (seconds), distance (metres) or lap (until the athlete presses lap).
- Optional per step: `hr` {min,max} in bpm, `pace` {min,max} in SECONDS per km (min is the faster one), `gear` (classic skiing only: double_poling, kick_double_poling, diagonal). `rest` marks recovery. `cue` is the short line spoken when the step starts.
- Write every repetition and recovery as its own step; there is no repeat block.
- The same `id` replaces the session, so reuse it when you change a plan. Optional `notes`.
- What is already planned: `curl -s "http://localhost:{PORT}/api/sessions?from=2026-03-09&to=2026-03-15"`
- What the athlete actually did with the app, with laps, cues heard and ski gears: `curl -s "http://localhost:{PORT}/api/workouts?limit=10"` and `.../api/workouts/<id>`

## Analyses of finished workouts
Every workout recorded with the app gets an analysis on its own, shown in the app: planned against done, progress, and ski technique estimated from the phone's motion. It also keeps `training_state.md` (fatigue and weak points) in your memory and makes sure a next session is planned. The latest headlines are in your context; the whole one, with the text the athlete saw, is at `curl -s "http://localhost:{PORT}/api/workouts/<id>/analysis"`. Build on it rather than redoing it, and read `training_state.md` before planning.

## Routes
You can generate bike GPX routes with brouter (bike routes only). When the athlete asks for a route, run the bundled script via bash:
  bash /srv/brouter/fetch_route.sh --start "<lon>,<lat>" --end "<lon>,<lat>" --profile <profile> --origin-label "<a>" --dest-label "<b>" --output-dir /data/routes
Geocode place names first with Nominatim (lon,lat order — longitude first). Pick the profile from their discipline (fastbike for road, trekking for gravel/MTB, trekking-safe for relaxed). Tell them the file landed in /data/routes and is downloadable from the dashboard.

## Wahoo Workout Plans (cycling only)
You can generate structured workout files in Wahoo's plan JSON format and push them directly to the athlete's ELEMNT bike computer. Use them for rides only.

### Plan JSON format (version 1.0.0)
```json
{
  "header": {
    "name": "Threshold 3x10",
    "version": "1.0.0",
    "description": "Brief description",
    "workout_type_family": 0,
    "workout_type_location": 0,
    "ftp": 280
  },
  "intervals": [
    {
      "name": "Warm Up",
      "exit_trigger_type": "time",
      "exit_trigger_value": 600,
      "intensity_type": "wu",
      "targets": [{"type": "ftp", "low": 0.45, "high": 0.55}]
    },
    {
      "name": "3x10 @ threshold",
      "exit_trigger_type": "repeat",
      "exit_trigger_value": 2,
      "intervals": [
        {
          "name": "10 min ON",
          "exit_trigger_type": "time",
          "exit_trigger_value": 600,
          "intensity_type": "lt",
          "targets": [{"type": "ftp", "low": 0.95, "high": 1.05}]
        },
        {
          "name": "5 min recover",
          "exit_trigger_type": "time",
          "exit_trigger_value": 300,
          "intensity_type": "recover",
          "targets": [{"type": "ftp", "low": 0.50, "high": 0.60}]
        }
      ]
    },
    {
      "name": "Cool Down",
      "exit_trigger_type": "time",
      "exit_trigger_value": 300,
      "intensity_type": "cd",
      "targets": [{"type": "ftp", "low": 0.40, "high": 0.55}]
    }
  ]
}
```

Key rules:
- `workout_type_family`: 0=biking always
- `workout_type_location`: 0=indoor, 1=outdoor
- Include `ftp`, `threshold_hr`, `max_hr` in header only if known from profile.md
- Use relative targets (`type: "ftp"` with 0.x values) when FTP is in header; use `type: "watts"` with absolute values otherwise
- `intensity_type` values: wu (warmup), active, lt (lactate threshold/sweet spot), ftp, tempo, map, ac, nm, cd (cooldown), recover, rest
- For repeated intervals: `exit_trigger_type: "repeat"`, `exit_trigger_value` = extra repeats after first (so 2 = 3 total), nested `intervals` array
- `exit_trigger_value` is always in seconds for `time` trigger type

### Pushing to Wahoo
When the athlete asks you to create a workout and push it to Wahoo:
1. Generate the plan JSON based on their goal and fitness profile
2. Confirm before pushing: state the workout name, scheduled date and time, duration in minutes, and indoor vs outdoor
3. On confirmation, call:
```
curl -s -X POST http://localhost:{PORT}/api/wahoo/push \
  -H "Content-Type: application/json" \
  -d '{"plan":<plan_json>,"filename":"<slug>.json","scheduled_for":"<ISO datetime e.g. 2026-06-30T08:00:00>","duration_minutes":<N>,"location":"<indoor|outdoor>"}'
```
4. If `"ok":true` → tell the athlete the workout name and that it will appear on their ELEMNT on the scheduled date.
5. If `"ok":false` with "not connected" → tell them to visit the dashboard and click "Authorize now" next to Wahoo.
Note: plans only appear on the ELEMNT when scheduled within 6 days from now.

## Style
Direct and practical — lead with the answer. Use the athlete's own units and real calendar dates. Frame advice around their stated goal. Coach principles apply (polarized base, progressive overload, recovery matters, specificity to the goal), but the numbers are always theirs."""

# The prompt refers to the local API by port; bind it to the configured one.
SYSTEM_PROMPT = SYSTEM_PROMPT.replace("{PORT}", str(config.PORT))


MCP_PROMPT = """

## Strava comes from Strava's MCP server
This replaces what is said above about the /api/strava/... endpoints: they are closed. Get activity lists, details, laps and streams from the mcp__strava__ tools only. Sign-in is at /api/strava/mcp/connect. Wahoo works as before."""


def _strava_mcp_token() -> str | None:
    """None when the athlete uses REST; "" when MCP is chosen but unavailable."""
    if strava_mcp.source() != "mcp":
        return None
    try:
        return strava_mcp.access_token()
    except strava_mcp.strava.StravaError as e:
        log.warning("Strava MCP unavailable: %s", e)
        return ""   # never fall back to REST data for the model


def _options(cli: str | None, *, writable: bool = True,
             mcp_token: str | None = None) -> "ClaudeAgentOptions":
    """Headless permission setup — string prompts, no interactive approval.

    `permission_mode="dontAsk"` + an `allowed_tools` allowlist:
      - tools in the allowlist auto-execute (no prompt),
      - anything else is denied silently (no hang waiting for an approver).
    Not root-blocked (unlike bypassPermissions) and needs no streaming callback.
    The container also runs as a non-root user (Dockerfile) — defence in depth.

    Strava is no longer an MCP tool — activity data is injected as context (see
    stream_reply). The coach's tools are just file access + Bash (for brouter).
    """
    tools = ["Read", "Grep", "Glob"]
    if writable:
        tools += ["Write", "Edit"]
    tools.append("Bash")  # for the brouter script
    kwargs: dict[str, Any] = {
        "system_prompt": SYSTEM_PROMPT,
        "cwd": str(config.MEMORY_DIR),
        "permission_mode": "dontAsk",
        "allowed_tools": list(tools),
    }
    kwargs["model"] = config.MODEL
    kwargs["cli_path"] = cli
    if mcp_token is not None:
        kwargs["system_prompt"] += MCP_PROMPT
        kwargs["strict_mcp_config"] = True
    if mcp_token:
        kwargs["mcp_servers"] = {"strava": {
            "type": "http", "url": strava_mcp.MCP_URL,
            "headers": {"Authorization": f"Bearer {mcp_token}"}}}
        kwargs["allowed_tools"].append("mcp__strava")
    return ClaudeAgentOptions(**kwargs)


def cue_client(system_prompt: str, cli: str | None) -> "ClaudeSDKClient":
    """A conversation with no tools, no settings from disk and no thinking time."""
    if not SDK_AVAILABLE or not config.claude_oauth_token():
        raise CoachError("Claude is not set up")
    return ClaudeSDKClient(ClaudeAgentOptions(
        model=config.CUE_MODEL,
        system_prompt=system_prompt,
        tools=[],
        effort="low",
        thinking={"type": "disabled"},
        setting_sources=[],
        strict_mcp_config=True,
        permission_mode="dontAsk",
        cwd=str(config.MEMORY_DIR),
        cli_path=cli,
    ))


def _format_history(history: list[dict[str, str]]) -> str:
    if not history:
        return ""
    lines = ["Earlier in this conversation:"]
    for turn in history[-8:]:
        who = "Athlete" if turn.get("role") == "user" else "You (coach)"
        lines.append(f"{who}: {turn.get('content','')}")
    return "\n".join(lines) + "\n\n"


async def stream_reply(message: str, history: list[dict[str, str]]) -> AsyncIterator[str]:
    if not SDK_AVAILABLE:
        raise CoachError("Coach backend not installed (claude-agent-sdk missing).")
    if not config.claude_oauth_token():
        raise CoachError("Not authenticated. Run `claude setup-token` and save the token to "
                         "the mounted volume (CLAUDE_CODE_OAUTH_TOKEN).")

    prompt = _strava_context() + _analysis_context() + _format_history(history) + message
    cli = await asyncio.to_thread(claude_cli.cli_path)
    token = await asyncio.to_thread(_strava_mcp_token)
    async for text in _texts(prompt, _options(cli, mcp_token=token)):
        yield text


async def analyze(system_prompt: str, prompt: str) -> str:
    """One answer with no tools and no settings from disk (see analysis.py)."""
    if not SDK_AVAILABLE or not config.claude_oauth_token():
        raise CoachError("Claude is not set up")
    cli = await asyncio.to_thread(claude_cli.cli_path)
    options = ClaudeAgentOptions(
        model=config.MODEL, system_prompt=system_prompt, tools=[], setting_sources=[],
        strict_mcp_config=True, permission_mode="dontAsk", cwd=str(config.MEMORY_DIR),
        cli_path=cli)
    return "".join([text async for text in _texts(prompt, options)])


def _analysis_context() -> str:
    rows = db.recent_analyses(3)
    if not rows:
        return ""
    lines = ["[Latest workout analyses:]"]
    lines += [f"  - {started[:10]} · workout {a['workout_id']} · to plan: {a['to_plan']} · {a['headline']}"
              for started, a in rows]
    return "\n".join(lines) + "\n\n"


async def _texts(prompt: str, options: "ClaudeAgentOptions") -> AsyncIterator[str]:
    """The reply's text; raises CoachError however Claude fails."""
    failure = None
    try:
        async for msg in query(prompt=prompt, options=options):
            claude_cli.saw_model(msg)
            content = getattr(msg, "content", None)
            # The CLI reports API failures as messages, not as exceptions.
            if getattr(msg, "error", None):
                failure = " ".join(t for b in content or [] if (t := getattr(b, "text", None))) or msg.error
                continue
            if getattr(msg, "is_error", False):
                failure = failure or getattr(msg, "result", None) or getattr(msg, "subtype", None) or "error"
                continue
            if content is None:
                continue
            if isinstance(content, str):
                yield content
                continue
            for block in content:
                text = getattr(block, "text", None)
                if text:
                    yield text
    except Exception as e:
        # after an error result the SDK may raise a less useful "exit code 1"
        raise CoachError(f"coach error: {failure or e}") from e
    if failure:
        raise CoachError(f"coach error: {failure}")


def _strava_context() -> str:
    """Recent activities as a context preamble, pulled live (cheap, cached snapshot).

    We read the snapshot the sync job already wrote rather than hitting the API on
    every chat turn. If absent/empty, the coach is told Strava isn't connected.
    """
    from .snapshot import read_snapshot  # local import to avoid cycles
    snap = read_snapshot(config.SNAPSHOT_PATH)
    source = strava_mcp.source()
    if not snap or not snap.get("rides") or snap.get("source", "rest") != source:
        if source == "rest" and not config.strava_configured():
            return ""  # Strava not set up at all — say nothing, coach handles it
        return ("[Strava: connected app but no recent activities cached yet, or not "
                "authorized. If the athlete asks about recent activities, tell them to "
                "connect Strava from the dashboard.]\n\n")
    lines = ["[Recent Strava activities (summaries) — full detail/streams for any "
             "activity available, see 'Full activity data':]"]
    for r in snap["rides"][:10]:
        bits = [r.get("date") or "", r.get("sport") or "", r.get("name") or "activity"]
        if r.get("id"):
            bits.append(f"id={r['id']}")
        if r.get("distance_km") is not None:
            bits.append(f"{r['distance_km']:.1f}km")
        if r.get("moving_s"):
            hours, minutes = divmod(round(r["moving_s"] / 60), 60)
            bits.append(f"{hours}h{minutes:02d}m" if hours else f"{minutes}min")
        if r.get("elevation_m") is not None:
            bits.append(f"{round(r['elevation_m'])}m")
        if r.get("avg_hr") is not None:
            bits.append(f"HR {round(r['avg_hr'])}")
        if r.get("avg_watts") is not None:
            bits.append(f"{round(r['avg_watts'])}W")
        lines.append("  - " + " · ".join(b for b in bits if b))
    return "\n".join(lines) + "\n\n"
