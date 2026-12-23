"""Local, idle-only service upgrade with a private terminal scrollback checkpoint."""
from __future__ import annotations

import asyncio
import base64
import fcntl
import json
import os
from pathlib import Path
import signal
import sqlite3

try:
    from .common import MAX_LINE, json_line, spawn
except ImportError:
    from common import MAX_LINE, json_line, spawn


def disconnect_clients(state: Path, server_file: Path):
    """Disconnect only this companion's transports, leaving its owned jobs in the daemon."""
    for proc in Path("/proc").iterdir():
        if not proc.name.isdigit() or int(proc.name) == os.getpid():
            continue
        try:
            args = (proc / "cmdline").read_bytes().split(b"\x00")
            if str(server_file).encode() not in args or not any(action in args for action in (b"bridge", b"zed-proxy")):
                continue
            if b"--state-dir" not in args:
                continue
            index = args.index(b"--state-dir")
            if args[index + 1] == str(state).encode() and proc.stat().st_uid == os.getuid():
                os.kill(int(proc.name), signal.SIGTERM)
        except (OSError, IndexError):
            continue


SHELLS = {"zsh", "bash", "sh", "dash", "fish", "ksh", "nu"}


def busy_sessions(state: Path) -> str:
    """Name the AI work that blocks an upgrade, or return an empty string."""
    database = sqlite3.connect("file:" + str(state / "state.sqlite3") + "?mode=ro", uri=True)
    try:
        rows = database.execute("SELECT title, cwd, status FROM sessions WHERE status IN ('running','permission') "
                                "ORDER BY updated DESC").fetchall()
    finally:
        database.close()
    if not rows:
        return ""
    names = [f"‘{(title or '새 대화')[:40]}’({Path(cwd or '').name or cwd}{', 승인 대기' if status == 'permission' else ''})"
             for title, cwd, status in rows[:3]]
    return ", ".join(names) + (f" 외 {len(rows) - 3}개" if len(rows) > 3 else "")


def running_command(shell_pid: str) -> str:
    """The foreground job of an idle-looking shell, as the user typed it."""
    for child in (Path("/proc") / shell_pid / "task" / shell_pid / "children").read_text().split():
        try:
            args = (Path("/proc") / child / "cmdline").read_bytes().rstrip(b"\x00").split(b"\x00")
            text = " ".join(a.decode(errors="replace") for a in args).strip()
        except OSError:
            continue
        return (text[:80] + "…") if len(text) > 80 else text or child
    return ""


def daemon_pid(state: Path, server_file: Path) -> int | None:
    """The running daemon of this state folder, from its lock file; None if it is not running."""
    try:
        pid = int((state / "daemon.lock").read_text())
        command = (Path("/proc") / str(pid) / "cmdline").read_bytes().split(b"\x00")
    except (OSError, ValueError):
        return None
    return pid if str(server_file).encode() in command and b"daemon" in command else None


async def upgrade(state: Path, server_file: Path):
    pid = daemon_pid(state, server_file)
    if pid is None:
        return {"restored": 0, "moved": [], "running": False}
    if busy := busy_sessions(state):
        raise RuntimeError(f"AI 작업이 진행 중입니다: {busy}. 작업이 끝나면 다시 업데이트해 주세요.")
    config = state / "config.json"
    roots = [Path(x).expanduser().resolve() for x in json.loads(config.read_text()).get("roots", [])] if config.exists() else [Path.home() / "workspace"]
    children = (Path("/proc") / str(pid) / "task" / str(pid) / "children").read_text().split()
    shells = []
    for child in children:
        proc = Path("/proc") / child
        if (proc / "comm").read_text().strip() in SHELLS:
            shells.append((child, (proc / "cwd").resolve()))
    reader, writer = await asyncio.open_unix_connection(str(state / "daemon.sock"), limit=MAX_LINE)
    rid = 0
    async def call(method, params):
        nonlocal rid
        rid += 1
        writer.write(json_line({"jsonrpc": "2.0", "id": rid, "method": method, "params": params}))
        await writer.drain()
        while raw := await asyncio.wait_for(reader.readline(), 10):
            data = json.loads(raw)
            if data.get("id") == rid:
                if "error" in data:
                    raise RuntimeError(data["error"].get("message", "PC 서비스 오류"))
                return data.get("result", {})
        raise RuntimeError("PC 서비스 연결이 종료됐습니다.")
    try:
        terminals = (await call("terminals.list", {}))["terminals"]
        alive = [t for t in terminals if t.get("exitCode") is None]
        if len(alive) != len(shells):
            raise RuntimeError(f"열린 터미널 {len(alive)}개와 PC의 셸 프로세스 {len(shells)}개가 맞지 않아 "
                               "재시작하지 않았습니다. 쓰지 않는 터미널을 닫고 다시 업데이트해 주세요.")
        snapshots, moved = [], []
        for terminal, (shell_pid, cwd) in zip(alive, shells):
            label = terminal.get("name") or Path(terminal.get("cwd", "")).name or "터미널"
            if job := running_command(shell_pid):
                raise RuntimeError(f"터미널 ‘{label}’({cwd})에서 `{job}`이(가) 실행 중입니다. "
                                   "명령이 끝나거나 터미널을 닫은 뒤 다시 업데이트해 주세요.")
            # A shell that wandered outside the shared folders (e.g. `cd /tmp`) reopens where it started.
            if not cwd.is_dir() or not any(cwd.is_relative_to(root) for root in roots):
                start = Path(terminal.get("cwd") or roots[0])
                start = start if start.is_dir() and any(start.is_relative_to(r) for r in roots) else roots[0]
                moved.append(f"{label}: {cwd} → {start}")
                cwd = start
            output = await call("terminals.read", {"id": terminal["id"], "after": 0})
            snapshots.append({"id": terminal["id"], "cwd": str(cwd), "name": label,
                              "data": output["data"], "offset": output["offset"]})
        # Check again after taking the snapshot; never deliberately terminate an active job.
        for terminal, (shell_pid, cwd) in zip(alive, shells):
            if job := running_command(shell_pid):
                raise RuntimeError(f"업데이트 준비 중 터미널 ‘{terminal.get('name') or '터미널'}’에서 `{job}`이(가) "
                                   "시작돼 적용하지 않았습니다. 명령이 끝난 뒤 다시 업데이트해 주세요.")
        checkpoint = state / "terminal-checkpoint.json"
        checkpoint.write_text(json.dumps({"terminals": snapshots}))
        checkpoint.chmod(0o600)
        if busy := busy_sessions(state):
            checkpoint.unlink()
            raise RuntimeError(f"업데이트 준비 중 AI 작업이 시작돼 적용하지 않았습니다: {busy}.")
    finally:
        writer.close()
        await writer.wait_closed()
    disconnect_clients(state, server_file)
    os.kill(pid, signal.SIGTERM)
    # The listener path may disappear before shutdown finishes on recent Python versions.
    # Wait for ownership of the daemon lock, rather than racing a still-running daemon.
    lock = (state / "daemon.lock").open("a+")
    try:
        for _ in range(600):
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                fcntl.flock(lock, fcntl.LOCK_UN)
                break
            except BlockingIOError:
                await asyncio.sleep(.1)
        else:
            raise RuntimeError("PC 서비스 종료를 기다리고 있습니다. 강제로 종료하지 않았습니다.")
    finally:
        lock.close()
    spawn(state, str(server_file), "daemon", "--state-dir", str(state))
    for _ in range(80):
        try:
            r, w = await asyncio.open_unix_connection(str(state / "daemon.sock"))
            w.close(); await w.wait_closed()
            return {"restored": len(snapshots), "moved": moved, "running": True}
        except (FileNotFoundError, ConnectionRefusedError):
            await asyncio.sleep(.1)
    raise RuntimeError("PC 서비스 시작을 확인하지 못했습니다. daemon.log를 확인해 주세요.")


async def restore(app):
    checkpoint = app.state_dir / "terminal-checkpoint.json"
    if not checkpoint.exists():
        return
    data = json.loads(checkpoint.read_text())
    for terminal in data["terminals"]:
        # A folder deleted during the restart must not keep the new service from starting.
        try:
            cwd = str(app.files.directory(terminal["cwd"]))
        except Exception:
            cwd = str(app.files.roots[0])
        await app.terminals.create(cwd, name=terminal["name"], terminal_id=terminal["id"],
                                   history=base64.b64decode(terminal["data"], validate=True), history_offset=int(terminal["offset"]))
        app.terminals.write(terminal["id"], "")
    checkpoint.unlink()
