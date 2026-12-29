"""Which Claude Code runs the agent, and which model answered last.

The native install in $HOME (on the data volume) updates itself, so the model
aliases keep pointing at current models. If it is missing or will not run, the
SDK's bundled CLI takes over.
"""
from __future__ import annotations

import logging
import subprocess
from pathlib import Path

log = logging.getLogger("coach.cli")

last_model: str | None = None
_versions: dict[tuple, str | None] = {}


def native_path() -> Path:
    return Path.home() / ".local" / "bin" / "claude"


def _bundled_path() -> Path | None:
    try:
        import claude_agent_sdk
    except ImportError:
        return None
    if not claude_agent_sdk.__file__:
        return None
    return Path(claude_agent_sdk.__file__).parent / "_bundled" / "claude"


def _version(path: Path) -> str | None:
    """`claude --version`, or None if it cannot run. Cached until the file changes."""
    try:
        real = path.resolve(strict=True)
        stat = real.stat()
    except OSError:
        return None
    key = (str(real), stat.st_mtime_ns, stat.st_size)
    if key not in _versions:
        try:
            out = subprocess.run([str(real), "--version"], capture_output=True,
                                 text=True, timeout=30, check=True).stdout.split()
            _versions[key] = out[0] if out else None
        except (OSError, subprocess.SubprocessError) as e:
            log.warning("%s does not run: %s", path, e)
            if isinstance(e, subprocess.TimeoutExpired):
                return None     # maybe just a busy host: try again next time
            _versions[key] = None
    return _versions[key]


def cli_path() -> str | None:
    """For ClaudeAgentOptions.cli_path; None means the bundled CLI. Blocking."""
    path = native_path()
    return str(path) if _version(path) else None


def version() -> str | None:
    """Version of the CLI that the next call would use. Blocking."""
    native = _version(native_path())
    if native:
        return native
    bundled = _bundled_path()
    return _version(bundled) if bundled else None


def saw_model(message: object) -> None:
    global last_model
    model = getattr(message, "model", None)
    if isinstance(model, str) and model != "<synthetic>":
        last_model = model
