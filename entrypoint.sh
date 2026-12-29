#!/usr/bin/env bash
# Ensure the writable subdirs exist on the mounted volume, keep Claude Code
# installed and current, then start the server. Runs as the non-root `coach`
# user. If /data is a host bind-mount, it must be writable by uid 10001 (see
# README — one-time `chown` on the host).
set -euo pipefail

for d in /data /data/claude-home /data/memory /data/routes /data/workouts; do
  if ! mkdir -p "$d" 2>/dev/null; then
    echo "FATAL: cannot create $d — the mounted ./data is not writable by the" >&2
    echo "       container user (uid 10001). On the host run:" >&2
    echo "         sudo chown -R 10001:10001 ./data" >&2
    exit 1
  fi
done

claude_bin="$HOME/.local/bin/claude"

# Update a working install; install (or repair) otherwise.
update_claude() {
  if "$claude_bin" --version >/dev/null 2>&1; then
    timeout --foreground 900 "$claude_bin" update
  else
    curl -fsSL --max-time 60 https://claude.ai/install.sh | timeout 900 bash
  fi
}

# At start and then daily. In the background: the server never waits for it, and
# being offline only means the SDK's bundled CLI is used until a later try.
keep_claude_current() {
  while true; do
    if update_claude; then
      sleep 86400
    else
      echo "claude code install/update failed; trying again in an hour" >&2
      sleep 3600
    fi
  done
}

if [ "${COACH_CLAUDE_UPDATE:-1}" != "0" ]; then
  if [ "${1:-}" = "claude" ]; then
    # e.g. `claude setup-token` needs it before it can run; a failed update of
    # a working install must not stop the command
    update_claude || echo "claude code install/update failed" >&2
  else
    keep_claude_current &
  fi
fi

exec "$@"
