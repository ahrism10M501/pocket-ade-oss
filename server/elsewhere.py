"""Turns that run on this PC outside Pocket: Zed's own agents, a Claude or Codex CLI in a terminal,
the Codex app. Pocket can't steer them, but the phone shows that they run and when they end.
Read-only: nothing here writes to another program's files.

Claude registers each running CLI in <config>/sessions/<pid>.json and keeps its state there.
Codex flocks thread-writer-locks/<id>.lock while a program has the conversation loaded, and writes
each turn's start and end into the conversation's rollout file."""
from __future__ import annotations

import json
import os
from pathlib import Path

try:
    from .acp_runtime import codex_lock_pid, describe_process
except ImportError:
    from acp_runtime import codex_lock_pid, describe_process

CLAUDE_STATES = {"busy": "running", "waiting": "permission"}
# Codex writes compact JSON, so these only match structure, never escaped text inside a message.
CODEX_MARKS = {b'"type":"task_started"': "running", b'"type":"task_complete"': "end_turn",
               b'"type":"turn_aborted"': "cancelled"}
CHUNK = 1 << 20
MAX_LINE = 16 << 20


def claude_home() -> Path:
    return Path(os.environ.get("CLAUDE_CONFIG_DIR") or Path.home() / ".claude")


def codex_home() -> Path:
    return Path(os.environ.get("CODEX_HOME") or Path.home() / ".codex")


def process_start(pid: int) -> str | None:
    """Start time of a live process, which tells a reused pid apart."""
    try:
        return Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()[19]
    except (OSError, IndexError):
        return None


def codex_turn(path: Path, since: int = 0) -> tuple[int, str | None, str]:
    """(file size, state of the newest turn, its answer) from a Codex rollout, reading back from the end.
    The state is running, end_turn or cancelled; None when [since, end) holds no turn event."""
    with path.open("rb") as f:
        size = end = f.seek(0, os.SEEK_END)
        since = max(0, since - 64)
        carry = b""
        while end > since:
            start = max(since, end - CHUNK)
            f.seek(start)
            data = f.read(end - start) + carry
            pos, state = max((data.rfind(mark), state) for mark, state in CODEX_MARKS.items())
            if pos >= 0:
                answer = ""
                if state == "end_turn":
                    f.seek(start + data.rfind(b"\n", 0, pos) + 1)
                    try:
                        answer = json.loads(f.readline(MAX_LINE))["payload"].get("last_agent_message") or ""
                    except (ValueError, KeyError, TypeError, AttributeError):
                        pass
                return size, state, str(answer)
            carry = data[:64]
            end = start
    return size, None, ""


def claude_answer(sid: str) -> str:
    """The last thing a Claude conversation said, from the tail of its transcript."""
    path = next((claude_home() / "projects").glob(f"*/{sid}.jsonl"), None)
    if path is None:
        return ""
    with path.open("rb") as f:
        f.seek(max(0, f.seek(0, os.SEEK_END) - CHUNK))
        lines = f.read().splitlines()
    for line in reversed(lines):
        try:
            entry = json.loads(line)
            if entry.get("type") != "assistant":
                continue
            text = " ".join(c["text"] for c in entry["message"]["content"] if c.get("type") == "text")
        except (ValueError, KeyError, TypeError, AttributeError):
            continue
        if text.strip():
            return text
    return ""


class Elsewhere:
    """The daemon polls [scan] for {session id: activity} and asks [ended] how a turn that left it ended."""

    def __init__(self):
        self.registry: dict[Path, tuple[int, dict]] = {}  # Claude registry file -> (mtime, content)
        self.holders: dict[tuple[int, str], str | None] = {}  # (pid, start) -> program; None for Pocket's own
        self.rollouts: dict[str, tuple[Path, str]] = {}  # Codex id -> (rollout, cwd)
        self.turns: dict[Path, tuple[int, str | None, str]] = {}  # rollout -> codex_turn result

    def scan(self) -> dict[str, dict]:
        return {**self.codex(), **self.claude()}

    def holder(self, pid: int) -> str | None:
        started = process_start(pid)
        if started is None:
            return None
        if (pid, started) not in self.holders:
            if len(self.holders) > 512:
                self.holders.clear()
            self.holders[pid, started] = describe_process(pid)
        return self.holders[pid, started]

    def claude(self) -> dict[str, dict]:
        found, files = {}, set()
        for path in (claude_home() / "sessions").glob("*.json"):
            files.add(path)
            try:
                mtime = path.stat().st_mtime_ns
                if self.registry.get(path, (None,))[0] != mtime:
                    self.registry[path] = (mtime, json.loads(path.read_text()))
                data = self.registry[path][1]
                state = CLAUDE_STATES.get(data.get("status"))
                if not state:
                    continue
                pid, sid = int(data["pid"]), str(data["sessionId"])
                started = process_start(pid)
                if started is None or str(data.get("procStart", started)) != started:
                    continue  # Registry files outlive their process.
            except (OSError, ValueError, KeyError, TypeError):
                continue
            if holder := self.holder(pid):
                found[sid] = {"engine": "claude", "status": state, "cwd": str(data.get("cwd") or ""),
                              "holder": holder, "pid": pid, "started": started, "waiting": str(data.get("waitingFor") or "")}
        for gone in self.registry.keys() - files:
            del self.registry[gone]
        return found

    def rollout(self, sid: str) -> tuple[Path, str] | None:
        if sid not in self.rollouts:
            path = next((codex_home() / "sessions").glob(f"*/*/*/rollout-*-{sid}.jsonl"), None)
            if path is None:
                return None  # Not written yet; look again next time.
            cwd = ""
            try:
                with path.open("rb") as f:
                    cwd = str(json.loads(f.readline(MAX_LINE))["payload"]["cwd"])
            except (OSError, ValueError, KeyError, TypeError):
                pass
            self.rollouts[sid] = (path, cwd)
        return self.rollouts[sid]

    def turn(self, path: Path) -> tuple[str | None, str]:
        """codex_turn, reading only what was appended since the last look."""
        size, state, answer = self.turns.get(path, (0, None, ""))
        try:
            now = path.stat().st_size
            if now != size:
                grown = now > size
                size, found, text = codex_turn(path, size if grown else 0)
                if found or not grown:
                    state, answer = found, text
                self.turns[path] = (size, state, answer)
        except OSError:
            self.turns.pop(path, None)
            return None, ""
        return state, answer

    def codex(self) -> dict[str, dict]:
        found = {}
        for lock in (codex_home() / "thread-writer-locks").glob("*.lock"):
            sid = lock.stem
            pid = None if sid.startswith(".") else codex_lock_pid(sid)
            holder = self.holder(pid) if pid else None
            rollout = self.rollout(sid) if holder else None
            if rollout and self.turn(rollout[0])[0] == "running":
                found[sid] = {"engine": "codex", "status": "running", "cwd": rollout[1], "holder": holder, "pid": pid}
        return found

    def ended(self, sid: str, activity: dict) -> tuple[bool, str, str]:
        """(finished, stop reason, answer) of a turn that no longer runs. A program that quit mid-turn
        did not finish it, so the phone doesn't announce a result."""
        try:
            if activity["engine"] == "claude":
                if process_start(activity["pid"]) != activity["started"]:
                    return False, "", ""
                return True, "end_turn", claude_answer(sid)
            rollout = self.rollout(sid)
            state, answer = self.turn(rollout[0]) if rollout else (None, "")
            return state in {"end_turn", "cancelled"}, state or "", answer
        except OSError:
            return False, "", ""
