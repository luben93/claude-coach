"""A stand-in Strava (OAuth, REST and MCP) for scripts/smoke_test.sh.

Runs inside the app container on 127.0.0.1:9999. All data is made up. The
authorization code it accepts is the PKCE challenge itself, so a token is only
issued for the matching verifier.
"""
import base64
import hashlib

import uvicorn
from mcp.server.mcpserver import MCPServer
from starlette.responses import JSONResponse
from starlette.routing import Route

server = MCPServer("fake-strava")


@server.tool()
def list_activities(first: int = 30, include_tags: bool = False) -> dict:
    return {"activities": [{"id": "1", "sport_type": "Run",
                            "start_local": "2026-03-10T17:00:00",
                            "summary": {"distance": 10000, "moving_time": 3000,
                                        "elevation_gain": 50}}]}


@server.tool()
def get_activity_performance(activity_id: str) -> dict:
    return {"activity_id": activity_id, "average_heartrate": 150,
            "laps": [{"lap_number": 1}]}


@server.tool()
def get_activity_streams(activity_id: str, streams: list[str],
                         resolution: int = 100) -> dict:
    return {"time": [0, 1], "heart_rate": [100, 101], "cadence_unit": "steps/min"}


async def register(request):
    return JSONResponse({"client_id": "fake-client"}, status_code=201)


async def token(request):
    form = await request.form()
    digest = hashlib.sha256(form.get("code_verifier", "").encode()).digest()
    if form.get("code") != base64.urlsafe_b64encode(digest).decode().rstrip("="):
        return JSONResponse({"error": "invalid_grant", "error_description": "echoed-request"}, status_code=400)
    return JSONResponse({"access_token": "fake-mcp-token", "refresh_token": "r",
                         "expires_in": 3600})


async def rest_list(request):
    return JSONResponse([
        {"id": 1, "sport_type": "Run", "start_date_local": "2026-03-10T17:00:00Z",
         "distance": 10000, "moving_time": 3000},
        {"id": 2, "sport_type": "Ride", "start_date_local": "2026-03-09T17:00:00Z"},
    ] if request.query_params.get("page") == "1" else [])


async def rest_detail(request):
    return JSONResponse({"id": 1, "sport_type": "Run",
                         "start_date_local": "2026-03-10T17:00:00Z",
                         "distance": 10000, "moving_time": 3000,
                         "total_elevation_gain": 80, "max_heartrate": 171,
                         "average_heartrate": 150, "laps": [{}, {}]})


async def rest_streams(request):
    return JSONResponse({"time": {"data": [0, 1]}, "heartrate": {"data": [100, 101]}})


app = server.streamable_http_app()
app.router.routes += [
    Route("/register_client", register, methods=["POST"]),
    Route("/token", token, methods=["POST"]),
    Route("/api/v3/athlete/activities", rest_list),
    Route("/api/v3/activities/{id}", rest_detail),
    Route("/api/v3/activities/{id}/streams", rest_streams),
]

if __name__ == "__main__":
    uvicorn.run(app, host="127.0.0.1", port=9999, log_level="warning")
