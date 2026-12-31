# Cycling Coach — self-hosted, single athlete

A LAN-only server and web app: a personal coach for running, cycling and classic
cross-country skiing that **learns you**, tracks your
training journey, pulls your live **Strava** data, maintains a **standing
week-ahead plan** on the dashboard, pushes structured workouts to your **Wahoo**
ELEMNT, and plans **bike routes** with brouter. Runs on the **Claude Agent SDK**
using your **Claude subscription** (no per-token API billing). Generic and
publishable — nothing about any athlete is baked in; the coach interviews you on
first run and remembers everything after.

Strava and Wahoo both use the same one-time OAuth connect flow (authorize once,
tokens persist on the volume and auto-refresh).

Single athlete per deployment (no multi-tenant).

```
coach-app/
  app/        FastAPI server, Agent SDK coach, Strava + Wahoo OAuth, brouter routes
  web/        dashboard + chat + route builder (single static page)
  brouter/    bundled GPX routing script
  data/       (mounted) credentials, the coach's memory, snapshot, routes — persists
  Dockerfile  Python + brouter deps (Claude Code installs itself on the volume)
  docker-compose.yml
```

## How it works

- **First run** — memory is empty, so the coach doesn't know you. Open the chat
  and it interviews you: your sports, goal + target event, experience, key
  numbers (optional — it learns the rest from Strava), home location, units,
  constraints. When it has enough, it **writes its own memory** (`goal.md`,
  `profile.md`, `preferences.md`, starts `journey.md`) and starts coaching.
- **Memory is yours, curated by the coach** — Markdown files on the volume that
  ARE the coach's understanding of you. It reads them every conversation and
  updates them when you tell it something durable (a new FTP, a changed goal, a
  completed key session, a correction). Question-only chats that teach it nothing
  new leave memory untouched.
- **Dashboard** reads a cached Strava snapshot (fast). A **background sync** pulls
  recent rides on an interval and rewrites the snapshot.
- **Week ahead** — the coach maintains `week_plan.md` (a standing, athlete-facing
  training week) and the dashboard renders it. It's distinct from the chat: the
  card shows your *current plan*, updated when the plan changes — not your last
  message. Ask "plan my week" to (re)generate it.
- **Wahoo workouts** — ask the coach to build a structured session and it pushes
  the plan to your ELEMNT (appears when scheduled within 6 days).
- **Routes** — ask the coach in chat ("give me a quiet 2h ride from home"), or use
  the manual **Plan a route** panel. GPX files save to the volume and download
  from the dashboard.

## Sessions, live cues and workouts (the phone app)
The coach saves planned sessions, step by step, to `/api/sessions`. A phone app
reads them, coaches them in your headphones and uploads what you did.

| Endpoint | Purpose |
|---|---|
| `GET /api/sessions?from=&to=`, `POST /api/sessions` | planned sessions; the same `id` replaces one |
| `POST /api/live/cue` | a verdict and a lap in, one spoken line out; 204 if there is none within 5 s |
| `PUT /api/workouts/{id}`, `PUT /api/workouts/{id}/recording` | upload (the phone makes the UUID, so retrying is safe) and the raw gzip recording |
| `GET /api/workouts/{id}/recording` | the raw gzip recording back, 404 when the phone has not sent it |
| `GET /api/workouts?limit=`, `GET /api/workouts/{id}` | uploaded workouts |

Times are ISO 8601, distances metres, durations seconds, pace seconds per km,
heart rate bpm. The exact shapes are in `app/models.py`.

The phone decides by rules whether to keep going, ease off, push or move on; a
warm Haiku session per workout only words that decision. Sessions and workouts
are in `/data/coach.db`, recordings in `/data/workouts`.

## Models and Claude Code updates
The chat uses the `sonnet` alias and cues use `haiku`, never a version number;
`COACH_MODEL` overrides the chat model. An alias means what the running Claude
Code says it means, so `entrypoint.sh` installs Claude Code into
`/data/claude-home` with the native installer and runs `claude update` at start
and daily. If that install is missing or does not run (offline first start), the
CLI bundled with the Agent SDK is used. `/api/health` reports
`claude_code_version` and the `model` that answered last (null until one has).
`COACH_CLAUDE_UPDATE=0` turns installing and updating off.

## Strava: MCP (or REST)
Strava's API Policy (3.5, 5.3) allows AI applications to use Strava data through
its official MCP server (`https://mcp.strava.com/mcp`, needs a Strava
subscription), not through the REST API. Sign in once at
`/api/strava/mcp/connect` (or **Authorize Strava MCP** in the ⚙︎ menu): the
server registers itself as an OAuth client and keeps its tokens in
`/data/strava_mcp.json`. From then on the source is `mcp`: the sync, the
dashboard, the coach's context and its chat tools all use it, and the REST
activity endpoints answer 409. The page and `/api/health` (`strava_source`) show
which source is in use.

- The ⚙︎ menu, or `PUT /api/debug/strava/source` with `{"source":"rest"}` or
  `"mcp"`, switches.
- `GET /api/debug/strava/compare?limit=3` (both sign-ins needed) fetches the same
  activities from both and reports differing and missing fields, lap counts,
  streams and timing.

## Workout analysis

Every uploaded workout gets an analysis without being asked
(`GET /api/workouts/{id}/analysis`, `POST` to make it again): planned against
done, progress against earlier workouts, and a next session with heart rate
targets, saved under `/api/sessions`. It runs about a minute after the recording
arrives, or ten minutes after a workout that has none. The numbers are calculated
in code; Claude words them. Heart rate missing from the phone is taken from the
same activity in Strava; only the results are kept.

For classic skiing it estimates double poling, diagonal and glide from the
phone's motion. That needs the phone on the upper body: stretches with it in a
leg pocket aren't judged. The thresholds come from a single session.

## One-time setup

### 1. Register Strava + Wahoo apps and configure `.env`
Copy `.env.example` to `.env`. Both integrations use OAuth — create a developer
app for each and copy its client id/secret:
- Strava: https://www.strava.com/settings/api
- Wahoo: https://developers.wahooligan.com

Set the public URL the athlete's browser reaches this app at — it must match the
callback/redirect registered in **both** apps:
```
COACH_PUBLIC_URL=http://truenas.local:8080      # default; the OAuth callback host

STRAVA_CLIENT_ID=...
STRAVA_CLIENT_SECRET=...
WAHOO_CLIENT_ID=...
WAHOO_CLIENT_SECRET=...
```
Register the callbacks as:
- Strava "Authorization Callback Domain": `truenas.local` (host only)
- Wahoo "Redirect URI": `http://truenas.local:8080/api/wahoo/callback`

### 2. Create the data dir (writable by the container user)
The container runs as a non-root user (uid 10001) — required, because the Claude
CLI refuses to run headless as root. Give it ownership of the volume once:
```
mkdir -p data && sudo chown -R 10001:10001 data
```

### 3. Build
```
docker compose build
```

### 4. Authenticate (once) — uses your subscription, NOT an API key
The Agent SDK can't read `claude login` creds, so mint a long-lived
subscription token:
```
docker compose run --rm coach claude setup-token
```
Follow the prompt; it prints a token. Persist it on the volume:
```
echo '<the-token>' > ./data/claude-home/oauth_token
```
(or paste into `CLAUDE_CODE_OAUTH_TOKEN` in `.env`). Survives restarts (~1 yr).

### 5. Run + connect
```
docker compose up -d
```
Open `http://truenas.local:8080` and say hello — the coach takes it from there.
The dashboard shows **Connect Strava** / **Connect Wahoo** banners; click each
once to authorize (or visit `/api/strava/connect` and `/api/wahoo/connect`).
Tokens persist on the volume and refresh automatically.

## Verify
To run the server on your own machine with the credentials in `.env`
(`KEY=value` lines), bound to localhost with its own data volume:
```
bash scripts/local.sh start   # http://localhost:8080
bash scripts/local.sh check   # real chat turn, cue latency, Strava comparison
bash scripts/local.sh stop
```

End-to-end smoke test against the real image (also runs in CI on every push):
```
bash scripts/smoke_test.sh          # builds the image, tests fault paths,
                                    # sessions/workouts/cues and chat stream
                                    # resume/busy/restart recovery
```
Quick manual check:
```
curl http://localhost:8080/api/health
# {"ok":true,"sdk":true,"authenticated":true,
#  "strava_configured":true,"strava_connected":true,
#  "wahoo_configured":true,"wahoo_connected":true,"onboarded":false,...}
```
- `authenticated:false` → step 4 didn't land; check `./data/claude-home/oauth_token`.
- `strava_configured:false` / `wahoo_configured:false` → the app's client id/secret
  aren't set in `.env`.
- `*_connected:false` → app credentials are set but you haven't authorized yet;
  click the connect banner (or hit `/api/<svc>/connect`).
- `onboarded:false` → expected before your first chat; flips to true once the
  coach has written `goal.md`.
- `FATAL: cannot create /data...` on startup → the `./data` dir isn't writable by
  uid 10001; rerun step 2's `chown`.

## Safe to publish
This repo is safe to commit to a public host. Secrets and per-deployment state
never enter version control:
- `.gitignore` excludes `.env` and the entire `data/` volume (OAuth token, Strava
  token, the athlete's private memory, generated routes, snapshot).
- `.dockerignore` keeps the same out of the build context / image.
- `docker-compose.yml` and the Dockerfile contain **no secrets** — every credential
  is read from the environment with empty defaults.
- The image runs as a **non-root user** with `no-new-privileges`.

Before your first commit, sanity-check: `git status` should not list anything
under `data/` or a real `.env`.

## Notes
- Generic by design: no athlete, sport bias, location, or units are hard-coded —
  all learned and stored in `/data/memory`. Wipe the volume to reset to a fresh
  coach for a new athlete.
- **No UI auth** (LAN trust). Don't expose 8080 to the internet; if you must, put
  an authenticating reverse proxy in front.
- **Chat runs server-side.** A coach turn is a background task on the server;
  the browser only attaches to a resumable SSE stream. Refreshing the page,
  switching apps, or losing signal mid-reply doesn't kill the turn — the client
  reconnects and picks the stream up at the offset it left off. History is
  persisted on the volume (`/data/chat/history.json`), not in the browser.
- **Full ride data**: the coach isn't limited to activity summaries — it pulls
  complete Strava detail and time-series streams (HR/power/cadence/speed/
  altitude) through the local API (`/api/strava/activity/{id}` and
  `/api/strava/activity/{id}/streams`, both covered by the `activity:read_all`
  scope), with the athlete's Wahoo workout history (`/api/wahoo/workouts`) as a
  fallback ride source.
- **History, not just recent rides**: `/api/strava/activities` reaches any window
  in the whole Strava history. Both date bounds are optional — with neither it
  returns the most recent `limit` activities (what the sync and the week plan
  use); with them the coach can pull an old race or block:
  `?after=2025-02-01&before=2025-03-15&limit=100`. `after`/`before` are inclusive
  (`YYYY-MM-DD`, ISO-8601 or epoch seconds) and `limit` caps the result at 200;
  an unparseable or inverted range is a 400. There is deliberately no sport
  filter: Strava's public API only takes `before`/`after`/`page`/`per_page`, so
  one would mean scanning history client-side and quietly returning a partial
  answer. Each activity carries its `sport_type` for the caller to filter on.
- The **⚙︎ Actions** menu in the header exposes the manual API operations:
  sync now, (re)authorize Strava/Wahoo, health check, refresh, clear chat.
- Strava estimated power for bikes without a meter is treated as unreliable by the
  coach.
