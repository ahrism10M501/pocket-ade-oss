"""Shared constants and protocol helpers. Standard library only."""
from __future__ import annotations

import asyncio
from datetime import datetime
import json
import os
from pathlib import Path
import re
import subprocess
import sys

VERSION = "0.7.3"
# Raise when the Android client needs RPC methods an older daemon does not have.
API_VERSION = 9
MAX_FILE = 2 * 1024 * 1024
MAX_LINE = 4 * 1024 * 1024
DEFAULT_STATE = Path.home() / ".local/share/pocket-ade"
SKIP_DIRS = {".git", "node_modules", ".venv", "__pycache__", ".gradle", "build", ".idea"}
ENGINE_NAMES = {"claude": "Claude", "codex": "Codex", "antigravity": "Antigravity"}


class RpcError(Exception):
    def __init__(self, message: str, code: int = -32000):
        super().__init__(message)
        self.code = code


def json_line(value: dict) -> bytes:
    return (json.dumps(value, ensure_ascii=False, separators=(",", ":")) + "\n").encode()


def parse_jsonc(path: Path) -> dict:
    return loads_jsonc(path.read_text())


def loads_jsonc(s: str) -> dict:
    """Strip comments outside strings, including trailing commas, without touching credentials."""
    s = re.sub(r'("(?:\\.|[^"\\])*"|//[^\n]*|/\*[\s\S]*?\*/)',
               lambda m: "" if m[0].startswith(("//", "/*")) else m[0], s)
    # Only remove a comma when the following non-space token is a closing bracket.
    s = re.sub(r'("(?:\\.|[^"\\])*"|,\s*(?=[}\]]))',
               lambda m: m[0] if m[0].startswith('"') else "", s)
    return json.loads(s)


def zed_agent_settings(provider: str) -> dict:
    """The user's Zed `agent_servers.<provider>-acp` block, or {} when absent or unreadable."""
    try:
        block = parse_jsonc(Path.home() / ".config/zed/settings.json").get("agent_servers", {}).get(provider + "-acp", {})
    except (OSError, ValueError, TypeError, AttributeError):
        return {}
    return block if isinstance(block, dict) else {}


def timestamp(value) -> float:
    """Providers report updates as epoch numbers or ISO strings."""
    if isinstance(value, (int, float)):
        return value
    try:
        return datetime.fromisoformat(value.replace("Z", "+00:00")).timestamp()
    except (ValueError, TypeError, AttributeError):
        return 0


def claude_home() -> Path:
    return Path(os.environ.get("CLAUDE_CONFIG_DIR") or Path.home() / ".claude")


def codex_home() -> Path:
    return Path(os.environ.get("CODEX_HOME") or Path.home() / ".codex")


def write_private_json(path: Path, data: dict):
    """Replace a JSON file readable only by this user, in one step."""
    temp = path.with_suffix(".tmp")
    fd = os.open(temp, os.O_CREAT | os.O_TRUNC | os.O_WRONLY, 0o600)
    os.fchmod(fd, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(data, f, ensure_ascii=False)
    os.replace(temp, path)


def spawn(state: Path, *args: str, env=None):
    """Run a Python command on its own, logging to daemon.log, so it outlives its caller."""
    with (state / "daemon.log").open("ab") as log:
        subprocess.Popen([sys.executable, *args], stdin=subprocess.DEVNULL, stdout=log, stderr=log,
                         start_new_session=True, env=env)


async def connect_daemon(state: Path, server_file: Path, attempts: int, env=None):
    """(reader, writer) of the daemon socket, starting the daemon if nothing listens; None if it never answers."""
    for attempt in range(attempts):
        try:
            return await asyncio.open_unix_connection(str(state / "daemon.sock"), limit=MAX_LINE)
        except (FileNotFoundError, ConnectionRefusedError):
            if attempt == 0:
                spawn(state, str(server_file), "daemon", "--state-dir", str(state), env=env)
            await asyncio.sleep(.1)
    return None
