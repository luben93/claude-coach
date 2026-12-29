# Cycling Coach — self-hosted, LAN-only, single athlete.
#
# Python runs the FastAPI server + Agent SDK. Claude Code itself is not baked into
# the image: entrypoint.sh installs it with the native installer into $HOME on the
# data volume, where it can update itself (so the `sonnet`/`haiku` model aliases
# stay current). The SDK's bundled CLI is the fallback. No Node needed.
FROM python:3.12-slim

# curl + bash: the Claude Code installer and the brouter script use them.
RUN apt-get update && apt-get install -y --no-install-recommends curl ca-certificates bash \
 && rm -rf /var/lib/apt/lists/*

WORKDIR /srv

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY app ./app
COPY web ./web
COPY brouter /srv/brouter
COPY entrypoint.sh /srv/entrypoint.sh
RUN chmod +x /srv/brouter/fetch_route.sh /srv/entrypoint.sh

# Memory lives ON the volume (/data/memory) — the coach reads & writes it. HOME
# points at the volume so `claude` and the SDK share credentials and everything
# survives restarts.
ENV COACH_DATA_DIR=/data \
    CLAUDE_HOME_DIR=/data/claude-home \
    HOME=/data/claude-home \
    COACH_MEMORY_DIR=/data/memory \
    BROUTER_SCRIPT=/srv/brouter/fetch_route.sh \
    COACH_HOST=0.0.0.0 \
    COACH_PORT=8080 \
    PATH=/data/claude-home/.local/bin:$PATH

# --- Run as a non-root user --------------------------------------------------
# REQUIRED, not just hygiene: the Claude CLI refuses to operate without
# interactive permission prompts when running as root. A headless server has no
# one to answer prompts, so it must run non-root. We create `coach`, give it the
# app dir and the /data mountpoint, and drop to it.
RUN useradd --create-home --uid 10001 coach \
 && mkdir -p /data \
 && chown -R coach:coach /srv /data
USER coach

VOLUME ["/data"]
EXPOSE 8080

ENTRYPOINT ["/srv/entrypoint.sh"]
CMD ["uvicorn", "app.server:app", "--host", "0.0.0.0", "--port", "8080"]
