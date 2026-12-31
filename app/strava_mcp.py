"""Strava's official MCP server, the source for AI use once the athlete signs in.

Strava's API Policy (3.5, 5.3) allows AI applications to use Strava data through
this server, not through the REST API. After a one-time sign-in at
/api/strava/mcp/connect (this server registers itself as an OAuth client, PKCE)
the source is "mcp": the sync, the coach's context and the chat tools all use it,
and the REST activity endpoints are closed. REST (strava.py) stays available for
who switches back at /api/debug/strava/source, and /api/debug/strava/compare
shows both next to each other.
"""
from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import logging
import os
import secrets
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from contextlib import asynccontextmanager
from typing import Any, AsyncIterator, Awaitable, Callable

from . import config, strava

log = logging.getLogger("coach.strava_mcp")

MCP_URL = os.environ.get("STRAVA_MCP_URL", "https://mcp.strava.com/mcp")
OAUTH_BASE = os.environ.get("STRAVA_MCP_OAUTH_URL", "https://www.strava.com/oauth/mcp")
SCOPE = "read activity:read_all profile:read_all"
STATE_PATH = config.DATA_DIR / "strava_mcp.json"      # client registration + tokens
SOURCE_PATH = config.DATA_DIR / "strava_source.json"

_refreshing = threading.Lock()      # the refresh token may rotate: one at a time
# Only these words from an error reply are ever logged: the body may echo what we sent.
_OAUTH_ERRORS = ("invalid_grant", "invalid_client_metadata", "invalid_client",
                 "invalid_redirect_uri", "invalid_request", "invalid_scope")
_pending: dict[str, tuple[str, dict[str, Any], str]] = {}  # state -> verifier, client, redirect


class StravaMCPError(strava.StravaError):
    pass


# --- storage ----------------------------------------------------------------
def _seed() -> None:
    """Take over a sign-in made on another computer (scripts/strava_mcp_signin.py).

    Imported once per value: refreshed tokens on the volume then win over it."""
    value = os.environ.get("STRAVA_MCP_SIGNIN", "").strip()
    if not value:
        return
    mark = hashlib.sha256(value.encode()).hexdigest()
    try:
        if json.loads(STATE_PATH.read_text()).get("seed") == mark:
            return
    except (OSError, ValueError):
        pass
    try:
        state = json.loads(base64.b64decode(value, validate=True))
        state["client"]["client_id"], state["redirect_uri"], state["tokens"]["access_token"]
    except (ValueError, KeyError, TypeError):
        log.error("STRAVA_MCP_SIGNIN is not a value from scripts/strava_mcp_signin.py")
        return
    _save({**state, "seed": mark})


def _load() -> dict[str, Any]:
    _seed()
    try:
        return json.loads(STATE_PATH.read_text())
    except (OSError, json.JSONDecodeError):
        return {}


def _save(state: dict[str, Any]) -> None:
    tmp = STATE_PATH.with_suffix(".tmp")
    tmp.touch(mode=0o600)
    tmp.write_text(json.dumps(state))
    tmp.replace(STATE_PATH)


def is_connected() -> bool:
    return bool(_load().get("tokens"))


def source() -> str:
    """The athlete's explicit choice; without one, MCP as soon as it is signed in."""
    try:
        return "mcp" if json.loads(SOURCE_PATH.read_text())["source"] == "mcp" else "rest"
    except (OSError, ValueError, KeyError, TypeError):
        return "mcp" if is_connected() else "rest"


def set_source(value: str) -> None:
    SOURCE_PATH.write_text(json.dumps({"source": value}))


# --- OAuth -------------------------------------------------------------------
def _post(url: str, data: bytes, content_type: str) -> dict[str, Any]:
    req = urllib.request.Request(url, data=data, method="POST",
                                 headers={"Content-Type": content_type})
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            return json.loads(resp.read().decode())
    except urllib.error.HTTPError as e:
        reply = e.read().decode(errors="replace")
        reason = next((word for word in _OAUTH_ERRORS if word in reply), "no known error code")
        log.error("Strava OAuth request refused: HTTP %s (%s)", e.code, reason)
        raise StravaMCPError(f"Strava refused (HTTP {e.code}, {reason})") from e
    except (urllib.error.URLError, ValueError) as e:
        raise StravaMCPError(f"Strava unreachable or unreadable: {e}") from e


def _register(redirect_uri: str) -> dict[str, Any]:
    """Dynamic client registration, once per redirect URI."""
    body = {"client_name": "claude-coach", "redirect_uris": [redirect_uri],
            "grant_types": ["authorization_code", "refresh_token"],
            "response_types": ["code"], "token_endpoint_auth_method": "none",
            "scope": SCOPE}
    client = _post(f"{OAUTH_BASE}/register_client", json.dumps(body).encode(),
                   "application/json")
    if not client.get("client_id"):
        raise StravaMCPError("registration returned no client_id")
    return client


def authorize_url(redirect_uri: str) -> str:
    state = _load()
    if state.get("redirect_uri") == redirect_uri and state.get("client"):
        client = state["client"]
    else:
        client = _register(redirect_uri)
    verifier = secrets.token_urlsafe(48)
    nonce = secrets.token_urlsafe(16)
    _pending.clear()
    _pending[nonce] = (verifier, client, redirect_uri)
    challenge = base64.urlsafe_b64encode(
        hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
    return f"{OAUTH_BASE}/authorize?" + urllib.parse.urlencode({
        "client_id": client["client_id"], "response_type": "code",
        "redirect_uri": redirect_uri, "scope": SCOPE, "state": nonce,
        "code_challenge": challenge, "code_challenge_method": "S256",
        "resource": MCP_URL,
    })


def _token_request(state: dict[str, Any], fields: dict[str, str]) -> None:
    client = state["client"]
    fields = {**fields, "client_id": client["client_id"], "resource": MCP_URL}
    if client.get("client_secret"):
        fields["client_secret"] = client["client_secret"]
    tok = _post(f"{OAUTH_BASE}/token", urllib.parse.urlencode(fields).encode(),
                "application/x-www-form-urlencoded")
    if not tok.get("access_token"):
        raise StravaMCPError("token endpoint returned no access_token")
    old = state.get("tokens") or {}
    expires = tok.get("expires_at") or time.time() + int(tok.get("expires_in") or 3600)
    state["tokens"] = {**old, **tok, "expires_at": int(expires)}
    _save(state)


def exchange_code(code: str, nonce: str) -> None:
    attempt = _pending.pop(nonce, None)
    if not attempt:
        raise StravaMCPError("unknown sign-in attempt — start again")
    verifier, client, redirect_uri = attempt
    # A new state, saved only on success: an unfinished sign-in keeps the old one.
    state = {"client": client, "redirect_uri": redirect_uri}
    if seed := _load().get("seed"):
        state["seed"] = seed
    _token_request(state, {"grant_type": "authorization_code", "code": code,
                           "redirect_uri": redirect_uri,
                           "code_verifier": verifier})
    log.info("strava MCP connected")


def access_token() -> str:
    with _refreshing:
        return _access_token()


def _access_token() -> str:
    state = _load()
    tokens = state.get("tokens")
    if not tokens:
        raise StravaMCPError("Strava MCP not connected — visit /api/strava/mcp/connect")
    if tokens["expires_at"] <= time.time() + 60:
        _token_request(state, {"grant_type": "refresh_token",
                               "refresh_token": tokens.get("refresh_token", "")})
    return state["tokens"]["access_token"]


# --- comparison ----------------------------------------------------------------
def _decode(result: Any, name: str) -> dict[str, Any]:
    text = "".join(getattr(c, "text", "") or "" for c in result.content)
    if result.is_error:
        raise StravaMCPError(f"{name} failed: {text[:300]}")
    try:
        return json.loads(text)
    except ValueError:
        if result.structured_content:
            return result.structured_content
        raise StravaMCPError(f"{name} returned no JSON: {text[:200]}") from None


def _ms(start: float) -> int:
    return round((time.monotonic() - start) * 1000)


# Canonical name -> key in the REST detail object; MCP values come from the list
# summary and the performance call, which use the canonical names mostly as is.
_REST_KEYS = {
    "sport_type": "sport_type", "start_local": "start_date_local",
    "distance": "distance", "moving_time": "moving_time",
    "elapsed_time": "elapsed_time", "elevation_gain": "total_elevation_gain",
    "average_heartrate": "average_heartrate", "max_heartrate": "max_heartrate",
    "average_watts": "average_watts", "average_cadence": "average_cadence",
    "calories": "calories",
}
_STREAM_NAMES = {"heart_rate": "heartrate"}      # MCP name -> REST name
_MCP_STREAMS = ["time", "distance", "altitude", "heart_rate", "watts", "cadence",
                "velocity_smooth", "temp", "moving"]


def _same(a: Any, b: Any) -> bool:
    if isinstance(a, (int, float)) and isinstance(b, (int, float)):
        return abs(a - b) <= 0.005 * max(abs(a), abs(b), 1)
    if isinstance(a, str) and isinstance(b, str):
        return a[:19] == b[:19]      # REST marks local times with a Z
    return a == b


def _diff(rest: dict[str, Any], mcp: dict[str, Any]) -> dict[str, Any]:
    out: dict[str, Any] = {"missing_in_mcp": [], "missing_in_rest": [], "differs": {}}
    for key, rest_key in _REST_KEYS.items():
        a, b = rest.get(rest_key), mcp.get(key)
        if a is None and b is None:
            continue
        if b is None:
            out["missing_in_mcp"].append(key)
        elif a is None:
            out["missing_in_rest"].append(key)
        elif not _same(a, b):
            out["differs"][key] = {"rest": a, "mcp": b}
    return out


@asynccontextmanager
async def _tools() -> AsyncIterator[Callable[..., Awaitable[dict[str, Any]]]]:
    """One MCP session; yields `tool(name, **args)` returning the decoded result."""
    from mcp import ClientSession
    from mcp.client.streamable_http import create_mcp_http_client, streamable_http_client

    token = await asyncio.to_thread(access_token)
    try:
        async with create_mcp_http_client(
                headers={"Authorization": f"Bearer {token}"}) as http:
            async with streamable_http_client(MCP_URL, http_client=http) as streams:
                async with ClientSession(streams[0], streams[1]) as session:
                    await session.initialize()

                    async def tool(name: str, **args: Any) -> dict[str, Any]:
                        return _decode(await session.call_tool(name, args), name)

                    yield tool
    except strava.StravaError:
        raise
    except Exception as e:  # transport errors arrive as exception groups
        log.warning("strava MCP failed", exc_info=True)
        while isinstance(e, BaseExceptionGroup):
            e = e.exceptions[0]
        if isinstance(e, strava.StravaError):
            raise e
        raise StravaMCPError(f"Strava MCP call failed: {e}") from e


async def activities(limit: int = 20, detailed: int = 12) -> list[dict[str, Any]]:
    """Recent activities in strava.list_activities' shape, for the snapshot.

    The MCP list carries no heart rate or power, so the newest `detailed` ones
    (what the dashboard shows) get one extra call each.
    """
    async with _tools() as tool:
        listed = (await tool("list_activities", first=limit, include_tags=True)
                  ).get("activities", [])
        out = []
        for n, a in enumerate(listed):
            summary = a.get("summary") or {}
            perf = (await tool("get_activity_performance", activity_id=str(a["id"]))
                    if n < detailed else {})
            out.append({
                "id": a["id"], "name": a.get("name"), "sport_type": a.get("sport_type"),
                "start_local": a.get("start_local"),
                "is_commute": a.get("is_commute", False),
                "activity_tags": a.get("activity_tags") or [],
                "summary": {
                    "distance": summary.get("distance"),
                    "elevation_gain": summary.get("elevation_gain"),
                    "moving_time": summary.get("moving_time"),
                    "average_heartrate": perf.get("average_heartrate"),
                    "average_watts": (perf.get("average_watts")
                                      if perf.get("has_device_watts") else None),
                },
            })
    return out


async def compare(limit: int) -> dict[str, Any]:
    """The same recent activities from both sources: fields, laps, streams, time."""
    timing: dict[str, dict[str, int]] = {"rest": {}, "mcp": {}}

    async def timed(side: str, step: str, call: Any) -> Any:
        start = time.monotonic()
        value = await call
        timing[side][step] = timing[side].get(step, 0) + _ms(start)
        return value

    rest_list = await timed("rest", "list", asyncio.to_thread(strava.list_activities, limit))
    async with _tools() as tool:
        listed = (await timed("mcp", "list", tool("list_activities", first=limit))
                  ).get("activities", [])
        mcp_list = {str(a["id"]): a for a in listed}
        rows = []
        for ride in rest_list:
            aid = str(ride["id"])
            summary = mcp_list.get(aid)
            if summary is None:
                continue
            detail = await timed("rest", "detail", asyncio.to_thread(
                strava.get_activity, aid))
            rest_streams = await timed("rest", "streams", asyncio.to_thread(
                strava.get_activity_streams, aid, None, 100))
            perf = await timed("mcp", "detail", tool(
                "get_activity_performance", activity_id=aid))
            mcp_streams = await timed("mcp", "streams", tool(
                "get_activity_streams", activity_id=aid, streams=_MCP_STREAMS,
                resolution=100))
            merged = {**summary, **(summary.get("summary") or {}), **perf}
            rows.append({
                "id": aid, "sport": ride.get("sport_type"),
                **_diff(detail, merged),
                "laps": {"rest": len(detail.get("laps") or []),
                         "mcp": len(perf.get("laps") or [])},
                "streams": {
                    "rest": sorted(rest_streams),
                    "mcp": sorted(_STREAM_NAMES.get(k, k)
                                  for k, v in mcp_streams.items()
                                  if isinstance(v, list)),
                },
            })
    rest_ids = [str(a["id"]) for a in rest_list]
    return {"activities": rows,
            "only_in_rest": [i for i in rest_ids if i not in mcp_list],
            "only_in_mcp": [i for i in mcp_list if i not in rest_ids],
            "timing_ms": timing}
