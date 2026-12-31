#!/usr/bin/env bash
# End-to-end smoke test against the real Docker image.
#
#   scripts/smoke_test.sh [image]     # default: builds `coach-smoke` from .
#
# Phase 1 runs the image with NO credentials and proves every fault path
# (unconfigured Strava/Wahoo, bad request bodies, upstream 403s surfacing as
# clean 5xx JSON) leaves the server healthy.
# It also saves and reads back planned sessions and workouts.
# Phase 2 gives the real coach a bad token and an unreachable API and proves the
# chat turn fails as an error and a cue is a 204.
# Phase 3 mounts scripts/fake_coach.py over app/coach.py to get a slow,
# deterministic reply, and proves the server-side chat survives client
# disconnects (resume at offset), rejects concurrent sends with 409, and keeps
# history across a container restart. Cues answer, or 204 when the model is slow.
#
# No phase downloads Claude Code (COACH_CLAUDE_UPDATE=0): the bundled CLI runs.
set -euo pipefail

IMAGE="${1:-coach-smoke}"
PORT="${SMOKE_PORT:-18080}"
BASE="http://127.0.0.1:$PORT"
HERE="$(cd "$(dirname "$0")" && pwd)"
NAME=coach-smoke-run

if [ "${1:-}" = "" ]; then
  echo "== building image =="
  docker build -t "$IMAGE" "$HERE/.."
fi

pass=0; fail=0
ok()  { echo "  PASS $1"; pass=$((pass+1)); }
bad() { echo "  FAIL $1"; fail=$((fail+1)); }
check() { # desc expected actual
  if [ "$2" = "$3" ]; then ok "$1 -> $3"; else bad "$1 -> got $3, want $2"; fi
}
code() { curl -s -o /dev/null -w "%{http_code}" "$@"; }
# cumulative text and last server offset out of an SSE capture
sse_parse() { # field: text | offset
  python3 -c '
import json, sys
field = sys.argv[1]
text, offset = "", 0
for line in sys.stdin:
    if not line.startswith("data: "):
        continue
    try:
        e = json.loads(line[6:])
    except Exception:
        continue
    if isinstance(e, dict) and e.get("type") == "text":
        text += e["text"]
        offset = e.get("offset", offset)
print(text if field == "text" else offset, end="" if field == "text" else "\n")
' "$1"
}
sse_text()   { sse_parse text; }
sse_offset() { sse_parse offset; }

TMP="$(mktemp -d)"
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap 'cleanup; rm -rf "$TMP"' EXIT

start() { # extra docker run args...
  cleanup
  docker run -d --name "$NAME" -p "$PORT:8080" -e COACH_CLAUDE_UPDATE=0 "$@" "$IMAGE" >/dev/null
  wait_up
}
json() { # method path body
  curl -s -X "$1" -H 'Content-Type: application/json' --data "$3" "$BASE$2"
}
json_code() { code -X "$1" -H 'Content-Type: application/json' --data "$3" "$BASE$2"; }
has() { # desc json python-expression over `d`
  if printf '%s' "$2" | python3 -c "import json,sys; d=json.load(sys.stdin); assert $3, d" 2>/dev/null; then
    ok "$1"; else bad "$1: $2"; fi
}
start_fake_strava() {
  docker exec -d "$NAME" python /srv/fake_strava.py
  docker exec "$NAME" python -c '
import socket, time
for _ in range(100):
    try: socket.create_connection(("127.0.0.1", 9999), 1).close(); break
    except OSError: time.sleep(0.2)
'
}
send_and_wait() { # message -> final history JSON
  local tid
  tid=$(json POST /api/chat/send "{\"message\":\"$1\"}" \
        | python3 -c 'import json,sys;print(json.load(sys.stdin)["turn"]["id"])')
  STREAM=$(curl -fsS --max-time 90 "$BASE/api/chat/stream?turn_id=$tid&offset=0" || true)
  sleep 1
  HISTORY=$(curl -fsS "$BASE/api/chat/history")
}
cue() { # workout-id reason
  printf '{"workout_id":"%s","sport":"run","language":"en","verdict":"ease","reason":"%s","lap":{"index":1,"distance_m":1000,"moving_s":300,"stopped_s":0,"pace_s_km":300}}' "$1" "$2"
}

wait_up() {
  for _ in $(seq 1 60); do
    curl -fsS "$BASE/api/health" >/dev/null 2>&1 && return 0
    sleep 1
  done
  echo "server never came up"; docker logs "$NAME" 2>&1 | tail -50; exit 1
}

echo "== phase 1: real image, no credentials — fault paths =="
start
check "GET /api/health" 200 "$(code "$BASE/api/health")"
curl -fsS "$BASE/api/health" | grep -q '"ok": *true' && ok "health ok:true" || bad "health ok:true"
check "GET / (dashboard)" 200 "$(code "$BASE/")"
curl -fsS "$BASE/" | grep "Cycling Coach" >/dev/null && ok "dashboard renders" || bad "dashboard renders"
check "GET /api/snapshot before any sync" 404 "$(code "$BASE/api/snapshot")"
check "POST /api/sync without Strava app keys" 200 "$(code -X POST "$BASE/api/sync")"
check "GET /api/strava/activities -> clean 502" 502 "$(code "$BASE/api/strava/activities")"
# date bounds are validated before any Strava call, so a bad one is a 400 even
# with no credentials, while a well-formed window falls through to the 502
check "GET /api/strava/activities?after=yesterday -> 400" 400 "$(code "$BASE/api/strava/activities?after=yesterday")"
check "GET /api/strava/activities inverted range -> 400" 400 "$(code "$BASE/api/strava/activities?after=2026-08-01&before=2026-07-01")"
check "GET /api/strava/activities windowed -> clean 502" 502 "$(code "$BASE/api/strava/activities?after=2025-02-01&before=2025-03-15&limit=100")"
check "GET /api/strava/activity/1/streams -> clean 502" 502 "$(code "$BASE/api/strava/activity/1/streams")"
check "GET /api/wahoo/workouts -> clean 503" 503 "$(code "$BASE/api/wahoo/workouts")"
check "POST /api/chat/send malformed body -> 400" 400 "$(code -X POST -H 'Content-Type: application/json' --data 'not json' "$BASE/api/chat/send")"
check "POST /api/chat/send empty message -> 400" 400 "$(code -X POST -H 'Content-Type: application/json' --data '{}' "$BASE/api/chat/send")"
check "POST /api/route missing fields -> 400" 400 "$(code -X POST -H 'Content-Type: application/json' --data '{}' "$BASE/api/route")"

# a real turn: without a token it fails, and the failure says how to set one up
send_and_wait hello
echo "$STREAM" | grep -q '"type": *"error".*setup-token' && ok "stream reports the error" || bad "error event: $STREAM"
echo "$STREAM" | grep -q '"type": *"done"' && ok "stream completes with done" || bad "stream done event"
has "failed turn is marked error, no fake reply" "$HISTORY" \
  '[m["role"] for m in d["messages"]] == ["user"] and d["turn"]["status"] == "error"'
check "POST /api/chat/clear" 200 "$(code -X POST "$BASE/api/chat/clear")"
check "server healthy after fault-path barrage" 200 "$(code "$BASE/api/health")"

health=$(curl -fsS "$BASE/api/health")
has "health reports the Claude Code version and model" "$health" 'd["claude_code_version"] and "model" in d'

# planned sessions
S='{"id":"smoke-1","date":"2026-03-10","sport":"classic_ski","title":"Intervals","steps":[{"name":"Rep","end":{"type":"distance","value":1000},"hr":{"min":140,"max":155},"gear":"double_poling","rest":false,"cue":"Go"}]}'
check "POST /api/sessions" 200 "$(json_code POST /api/sessions "$S")"
json POST /api/sessions "${S/Intervals/Changed}" >/dev/null
has "same id replaces the session" "$(curl -fsS "$BASE/api/sessions?from=2026-03-10&to=2026-03-10")" \
  'len(d["sessions"]) == 1 and d["sessions"][0]["title"] == "Changed" and d["sessions"][0]["steps"][0]["gear"] == "double_poling"'
has "whole numbers stay whole (the app reads them as integers)" "$(curl -fsS "$BASE/api/sessions")" \
  'type(d["sessions"][0]["steps"][0]["hr"]["min"]) is int and type(d["sessions"][0]["steps"][0]["end"]["value"]) is int'
has "date window excludes it" "$(curl -fsS "$BASE/api/sessions?from=2026-03-11")" 'd["sessions"] == []'
has "a session without id gets one" "$(json POST /api/sessions '{"date":"2026-04-01","sport":"run","title":"Easy","steps":[]}')" 'd["id"]'
check "unknown sport -> 422" 422 "$(json_code POST /api/sessions "${S/classic_ski/swim}")"

# uploaded workouts
W=9B2C7E4A-1F3D-4C8B-9A6E-2D5F8C1B0A47
B='{"sport":"run","started_at":"2026-03-10T17:00:00Z","ended_at":"2026-03-10T18:00:00Z","distance_m":10000,"moving_s":3500,"laps":[{"index":0,"distance_m":1000,"moving_s":350,"stopped_s":0}],"cues":[]}'
check "PUT /api/workouts/{id}" 200 "$(json_code PUT "/api/workouts/$W" "$B")"
check "PUT the same workout again" 200 "$(json_code PUT "/api/workouts/$W" "$B")"
has "stored once" "$(curl -fsS "$BASE/api/workouts?limit=10")" 'len(d["workouts"]) == 1'
has "GET /api/workouts/{id}" "$(curl -fsS "$BASE/api/workouts/$W")" 'd["distance_m"] == 10000 and len(d["laps"]) == 1'
check "bad workout id -> 400" 400 "$(json_code PUT /api/workouts/not-a-uuid "$B")"
echo "recording" | gzip >"$TMP/rec.gz"
check "PUT recording" 200 "$(code -X PUT --data-binary "@$TMP/rec.gz" "$BASE/api/workouts/$W/recording")"
docker exec "$NAME" cat "/data/workouts/$(echo "$W" | tr 'A-F' 'a-f').gz" | cmp -s - "$TMP/rec.gz" \
  && ok "recording stored byte for byte" || bad "stored recording differs"
check "recording that is not gzip -> 400" 400 "$(code -X PUT --data-binary plain "$BASE/api/workouts/$W/recording")"
check "recording with a path as id -> 400" 400 "$(code -X PUT --data-binary "@$TMP/rec.gz" "$BASE/api/workouts/..%5C..%5Cx/recording")"
check "cue without Claude -> 204" 204 "$(json_code POST /api/live/cue "$(cue w1 'hr high')")"

# a failing `claude update` must not stop `claude setup-token`
printf '#!/bin/sh\n[ "$1" = update ] && exit 1\necho "ran $*"\n' >"$TMP/claude"
chmod 755 "$TMP" "$TMP/claude"
OUT=$(docker run --rm --network none -v "$TMP/claude:/data/claude-home/.local/bin/claude:ro" \
      "$IMAGE" claude setup-token 2>/dev/null || true)
echo "$OUT" | grep "ran setup-token" >/dev/null && ok "claude command runs when the update fails" || bad "claude command after failed update: $OUT"

echo "== phase 2: real coach, Claude unreachable =="
start -e CLAUDE_CODE_OAUTH_TOKEN=smoke-invalid -e ANTHROPIC_BASE_URL=http://127.0.0.1:9 \
      -e CLAUDE_CODE_MAX_RETRIES=0
send_and_wait hello
has "Claude down -> failed turn" "$HISTORY" 'd["turn"]["status"] == "error" and d["turn"]["error"]'
check "cue with Claude down -> 204" 204 "$(json_code POST /api/live/cue "$(cue w1 'hr high')")"
check "server healthy after Claude failures" 200 "$(code "$BASE/api/health")"

echo "== phase 3: slow fake coach — cues, resume / busy / restart paths =="
start -v "$HERE/fake_coach.py:/srv/app/coach.py:ro"
has "cue" "$(json POST /api/live/cue "$(cue w1 'hr high')")" 'd["text"] == "ease at 5:00/km"'
check "slow model -> 204" 204 "$(json_code POST /api/live/cue "$(cue w1 slow)")"
sleep 3
has "cue session still works after a slow answer" "$(json POST /api/live/cue "$(cue w1 'hr high')")" 'd["text"] == "ease at 5:00/km"'
has "health reports the model last used" "$(curl -fsS "$BASE/api/health")" 'd["model"] == "fake-haiku"'
json POST /api/sessions "$S" >/dev/null
SEND=$(curl -fsS -X POST -H 'Content-Type: application/json' --data '{"message":"stream test"}' "$BASE/api/chat/send")
TID=$(echo "$SEND" | python3 -c 'import json,sys;print(json.load(sys.stdin)["turn"]["id"])')

check "second send while a turn runs -> 409" 409 \
  "$(code -X POST -H 'Content-Type: application/json' --data '{"message":"interrupt"}' "$BASE/api/chat/send")"

# read ~2s of the stream then drop the connection (flaky client)
PART=$(curl -s --max-time 2 "$BASE/api/chat/stream?turn_id=$TID&offset=0" || true)
OFFSET=$(echo "$PART" | sse_offset)
[ "$OFFSET" -gt 0 ] && ok "partial stream before disconnect (offset=$OFFSET)" || bad "partial stream offset=$OFFSET"

# reconnect at the server-reported offset and follow the same turn to the end
REST=$(curl -fsS --max-time 60 "$BASE/api/chat/stream?turn_id=$TID&offset=$OFFSET" || true)
echo "$REST" | grep -q '"type": *"done"' && ok "resumed stream completes" || bad "resumed stream done event"

STITCHED="$(echo "$PART" | sse_text)$(echo "$REST" | sse_text)"
sleep 1
SAVED=$(curl -fsS "$BASE/api/chat/history" | python3 -c 'import json,sys;print(json.load(sys.stdin)["messages"][-1]["content"],end="")')
[ "$STITCHED" = "$SAVED" ] && ok "stitched stream == persisted reply (${#SAVED} chars)" \
  || bad "stitched (${#STITCHED}) != persisted (${#SAVED})"

docker restart "$NAME" >/dev/null
wait_up
GONE=$(curl -fsS --max-time 10 "$BASE/api/chat/stream?turn_id=$TID&offset=0" || true)
echo "$GONE" | grep -q '"type": *"gone"' && ok "stale turn after restart -> gone event" || bad "gone event: $GONE"
curl -fsS "$BASE/api/chat/history" | grep -q "stream test" && ok "history survives restart" || bad "history survives restart"

has "sessions survive restart" "$(curl -fsS "$BASE/api/sessions")" 'len(d["sessions"]) == 1'

echo "== phase 4: Strava MCP against a fake Strava =="
start -v "$HERE/fake_strava.py:/srv/fake_strava.py:ro" \
      -e STRAVA_MCP_URL=http://127.0.0.1:9999/mcp -e STRAVA_MCP_OAUTH_URL=http://127.0.0.1:9999 \
      -e STRAVA_API_URL=http://127.0.0.1:9999/api/v3 \
      -e STRAVA_CLIENT_ID=fake -e STRAVA_CLIENT_SECRET=fake
start_fake_strava
docker exec "$NAME" sh -c 'echo "{\"access_token\":\"a\",\"refresh_token\":\"r\",\"expires_at\":9999999999}" >/data/strava_tokens.json'
check "source mcp before sign-in -> 409" 409 "$(json_code PUT /api/debug/strava/source '{"source":"mcp"}')"
check "compare before sign-in -> 503" 503 "$(code "$BASE/api/debug/strava/compare")"
LOCATION=$(curl -s -o /dev/null -w '%{redirect_url}' "$BASE/api/strava/mcp/connect")
QUERY=$(printf '%s' "$LOCATION" | python3 -c 'import sys,urllib.parse as u; q=dict(u.parse_qsl(u.urlsplit(sys.stdin.read()).query)); print("code="+q["code_challenge"]+"&state="+q["state"])')
check "callback with a foreign state is refused" 502 "$(code "$BASE/api/strava/mcp/callback?code=x&state=nope")"
REFUSED=$(curl -s "$BASE/api/strava/mcp/callback?code=wrong&${QUERY#*&}")
LOGS=$(docker logs "$NAME" 2>&1)
case "$REFUSED$LOGS" in
  *echoed-request*) bad "Strava's reply body is passed on: $REFUSED" ;;
  *) ok "a refused sign-in does not pass on Strava's reply body" ;;
esac
case "$LOGS" in *invalid_grant*) ok "the log names the OAuth error" ;; *) bad "OAuth error missing from the log" ;; esac
LOCATION=$(curl -s -o /dev/null -w '%{redirect_url}' "$BASE/api/strava/mcp/connect")
QUERY=$(printf '%s' "$LOCATION" | python3 -c 'import sys,urllib.parse as u; q=dict(u.parse_qsl(u.urlsplit(sys.stdin.read()).query)); print("code="+q["code_challenge"]+"&state="+q["state"])')
check "sign-in with registration and PKCE" 307 "$(code "$BASE/api/strava/mcp/callback?$QUERY")"
has "compare reports fields, laps and streams" "$(curl -s "$BASE/api/debug/strava/compare?limit=2")" \
  'd["only_in_rest"] == ["2"] and d["activities"][0]["missing_in_mcp"] == ["max_heartrate"] and list(d["activities"][0]["differs"]) == ["elevation_gain"] and d["activities"][0]["laps"] == {"rest": 2, "mcp": 1} and d["activities"][0]["streams"]["mcp"] == ["heartrate", "time"] and d["timing_ms"]["mcp"]'
has "signing in makes MCP the source" "$(curl -fsS "$BASE/api/health")" 'd["strava_source"] == "mcp" and d["strava_mcp_connected"]'
has "sync reads through MCP" "$(curl -fsS -X POST "$BASE/api/sync")" 'd["synced"] and d["source"] == "mcp"'
has "snapshot has MCP data" "$(curl -fsS "$BASE/api/snapshot")" 'd["source"] == "mcp" and d["rides"][0]["avg_hr"] == 150 and d["rides"][0]["moving_s"] == 3000'
check "REST activities closed in MCP mode" 409 "$(code "$BASE/api/strava/activities")"
check "REST streams closed in MCP mode" 409 "$(code "$BASE/api/strava/activity/1/streams")"
curl -fsS "$BASE/" | grep 'id="m-source"' >/dev/null && ok "page has the source switch" || bad "source switch missing"
has "switch source to rest" "$(json PUT /api/debug/strava/source '{"source":"rest"}')" 'd["source"] == "rest"'
has "health shows rest" "$(curl -fsS "$BASE/api/health")" 'd["strava_source"] == "rest"'
check "REST activities open again" 200 "$(code "$BASE/api/strava/activities")"
has "switch source to mcp" "$(json PUT /api/debug/strava/source '{"source":"mcp"}')" 'd["source"] == "mcp"'
check "unknown source -> 422" 422 "$(json_code PUT /api/debug/strava/source '{"source":"x"}')"

echo "== phase 5: Strava MCP sign-in made elsewhere, handed over in STRAVA_MCP_SIGNIN =="
docker cp "$HERE/strava_mcp_signin.py" "$NAME:/tmp/strava_mcp_signin.py"
docker exec -d -e PYTHONPATH=/srv "$NAME" sh -c \
  'python -u /tmp/strava_mcp_signin.py --no-browser --port 8765 --out /tmp/signin.env >/tmp/signin.log 2>&1'
sleep 2
docker exec "$NAME" python -c '
import re, urllib.parse as u, urllib.request
url = re.search(r"https?://\S+/authorize\?\S+", open("/tmp/signin.log").read()).group(0)
q = dict(u.parse_qsl(u.urlsplit(url).query))
assert q["redirect_uri"] == "http://localhost:8765/api/strava/mcp/callback", q
urllib.request.urlopen("http://127.0.0.1:8765/api/strava/mcp/callback?" + u.urlencode({"code": q["code_challenge"], "state": q["state"]}), timeout=10)
' >/dev/null 2>&1 || true
sleep 1
SIGNIN=$(docker exec "$NAME" cat /tmp/signin.env 2>/dev/null | sed -n 's/^STRAVA_MCP_SIGNIN=//p' || true)
[ -n "$SIGNIN" ] && ok "sign-in script writes the env value" || bad "sign-in script wrote no value"
case "$(docker exec "$NAME" cat /tmp/signin.log 2>/dev/null || true)" in
  *"${SIGNIN:-no-value}"*) bad "sign-in script prints the secret value" ;;
  *) ok "sign-in script does not print the secret value" ;;
esac
start -v "$HERE/fake_strava.py:/srv/fake_strava.py:ro" \
      -e STRAVA_MCP_URL=http://127.0.0.1:9999/mcp -e STRAVA_MCP_OAUTH_URL=http://127.0.0.1:9999 \
      -e STRAVA_MCP_SIGNIN="$SIGNIN"
start_fake_strava
has "env sign-in connects a fresh server" "$(curl -fsS "$BASE/api/health")" 'd["strava_source"] == "mcp" and d["strava_mcp_connected"]'
check "authorize button still redirects" 307 "$(code "$BASE/api/strava/mcp/connect")"
has "an unfinished authorize keeps the sign-in" "$(curl -fsS "$BASE/api/health")" 'd["strava_mcp_connected"]'

echo
echo "== $pass passed, $fail failed =="
[ "$fail" -eq 0 ]
