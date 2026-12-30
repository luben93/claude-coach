#!/usr/bin/env bash
# Run the server on this machine with real credentials, and test it.
#
#   scripts/local.sh start   # build and run on http://localhost:8080
#   scripts/local.sh check   # real Claude: chat turn, cue latency, Strava compare
#   scripts/local.sh logs
#   scripts/local.sh stop    # the data volume stays
#
# Credentials come from .env (or $COACH_ENV_FILE). Only the keys below reach the
# container, straight from the file: nothing is printed or copied.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ENV_FILE="${COACH_ENV_FILE:-$HERE/../.env}"
PORT="${COACH_LOCAL_PORT:-8080}"
BASE="http://localhost:$PORT"
NAME=coach-local
KEYS='CLAUDE_CODE_OAUTH_TOKEN|STRAVA_CLIENT_ID|STRAVA_CLIENT_SECRET|WAHOO_CLIENT_ID|WAHOO_CLIENT_SECRET|COACH_MODEL'

start() {
  [ -f "$ENV_FILE" ] || { echo "no $ENV_FILE" >&2; exit 1; }
  docker build -q -t "$NAME" "$HERE/.." >/dev/null
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  docker run -d --name "$NAME" -p "127.0.0.1:$PORT:8080" -v "$NAME-data:/data" \
    --env-file <(grep -E "^($KEYS)=" "$ENV_FILE") \
    -e "COACH_PUBLIC_URL=$BASE" "$NAME" >/dev/null
  for _ in $(seq 60); do
    if curl -fs "$BASE/api/health" >/dev/null 2>&1; then
      echo "up: $BASE"
      echo "Strava sign-in (REST): $BASE/api/strava/connect"
      echo "Strava sign-in (MCP):  $BASE/api/strava/mcp/connect"
      return 0
    fi
    sleep 1
  done
  docker logs "$NAME" 2>&1 | tail -30
  exit 1
}

post() { curl -s -H 'Content-Type: application/json' --data "$2" "$BASE$1" "${@:3}"; }

check() {
  echo "== health";  curl -fsS "$BASE/api/health"; echo

  echo "== chat turn (the sonnet alias, or COACH_MODEL)"
  local turn
  turn=$(post /api/chat/send '{"message":"This is a connection test. Reply with the single word ok and write nothing to memory."}' \
         | python3 -c 'import json,sys;print(json.load(sys.stdin)["turn"]["id"])')
  curl -fsS --max-time 300 "$BASE/api/chat/stream?turn_id=$turn&offset=0" >/dev/null
  curl -fsS "$BASE/api/chat/history" | python3 -c '
import json, sys
t = json.load(sys.stdin)["turn"]
print(t["status"], (t["error"] or t["text"])[:200])'

  echo "== cues (haiku): first is a cold start, then warm; 204 means over 5 s"
  local body wid i
  wid=local-check-$$
  body='{"workout_id":"'$wid'","sport":"run","language":"sv","verdict":"ease","reason":"heart rate above the range","step":{"name":"Threshold","end":{"type":"time","value":600},"hr":{"min":150,"max":160},"rest":false,"cue":"Hold it"},"lap":{"index":2,"distance_m":1000,"moving_s":290,"stopped_s":0,"avg_hr":168,"pace_s_km":290}}'
  for i in 1 2 3; do
    post /api/live/cue "$body" -w ' -> HTTP %{http_code} in %{time_total}s\n'
    sleep 3
  done
  curl -fsS "$BASE/api/health"; echo

  echo "== Strava REST vs MCP (503 until both sign-ins are done)"
  curl -s -w '\nHTTP %{http_code}\n' "$BASE/api/debug/strava/compare?limit=3"
}

case "${1:-}" in
  start) start ;;
  check) check ;;
  logs)  docker logs -f "$NAME" ;;
  stop)  docker rm -f "$NAME" >/dev/null && echo stopped ;;
  *) echo "usage: $0 start|check|logs|stop" >&2; exit 2 ;;
esac
