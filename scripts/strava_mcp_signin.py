#!/usr/bin/env python3
"""Sign in to Strava's MCP server on this computer, for a coach running elsewhere.

Strava takes a localhost callback, so this runs the sign-in here and copies the
value for the server's STRAVA_MCP_SIGNIN environment variable to the clipboard.
The value is a secret: it gives read access to the athlete's Strava data.

    python3 scripts/strava_mcp_signin.py
"""
from __future__ import annotations

import argparse
import base64
import os
import shutil
import subprocess
import sys
import tempfile
import urllib.parse
import webbrowser
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

NAME = "STRAVA_MCP_SIGNIN"
PATH = "/api/strava/mcp/callback"


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--port", type=int, default=8080)
    ap.add_argument("--no-browser", action="store_true", help="only print the link")
    ap.add_argument("--out", type=Path, help="write NAME=value to this file, not the clipboard")
    args = ap.parse_args()
    if not args.out and not shutil.which("pbcopy"):
        ap.error("no clipboard tool here: pass --out FILE")

    with tempfile.TemporaryDirectory() as tmp:
        os.environ["COACH_DATA_DIR"] = tmp
        os.environ.pop(NAME, None)
        sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
        from app import strava_mcp

        result: list[str] = []

        class Callback(BaseHTTPRequestHandler):
            def do_GET(self) -> None:
                url = urllib.parse.urlsplit(self.path)
                q = dict(urllib.parse.parse_qsl(url.query))
                if url.path != PATH:
                    self.send_error(404)
                    return
                try:
                    strava_mcp.exchange_code(q.get("code", ""), q.get("state", ""))
                    result.append(base64.b64encode(strava_mcp.STATE_PATH.read_bytes()).decode())
                    text = "Signed in. You can close this tab."
                except Exception as e:  # shown to the person signing in
                    text = f"Sign-in failed: {e}"
                    print(text, file=sys.stderr)
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.end_headers()
                self.wfile.write(text.encode())

            def log_message(self, *a: object) -> None:
                pass                        # the request line holds the code

        try:
            server = HTTPServer(("127.0.0.1", args.port), Callback)
        except OSError as e:
            print(f"Port {args.port} is busy ({e.strerror}). Stop the local coach "
                  "(bash scripts/local.sh stop) or pass --port.", file=sys.stderr)
            return 1
        with server:
            url = strava_mcp.authorize_url(f"http://localhost:{args.port}{PATH}")
            print(f"Open this link and approve:\n\n{url}\n", flush=True)
            if not args.no_browser:
                webbrowser.open(url)
            while not result:
                server.handle_request()

    line = f"{NAME}={result[0]}"
    if args.out:
        args.out.touch(mode=0o600)
        args.out.chmod(0o600)
        args.out.write_text(line + "\n")
        print(f"Wrote {NAME} to {args.out}. Delete the file once the server has it.")
    else:
        subprocess.run(["pbcopy"], input=result[0].encode(), check=True)
        print(f"The value is on your clipboard. Set it as {NAME} on the server and restart.")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
