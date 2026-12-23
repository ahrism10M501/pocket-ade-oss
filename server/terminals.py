"""PTY shells owned by the daemon, so they outlive phone connections."""
from __future__ import annotations

import asyncio
import base64
import contextlib
import fcntl
import os
import pty
import signal
import struct
import sys
import termios
import uuid

try:
    from .common import RpcError
except ImportError:
    from common import RpcError


CLAIM_TTY = "import fcntl,os,sys,termios;fcntl.ioctl(0,termios.TIOCSCTTY,0);os.execvp(sys.argv[1],sys.argv[1:])"


class Terminals:
    def __init__(self, emit):
        self.items: dict[str, dict] = {}
        self.emit = emit

    async def create(self, cwd: str, command: list[str] | None = None, cols=80, rows=24, owner="user", name="", terminal_id=None, history=b"", history_offset=0, env=None) -> dict:
        master, slave = pty.openpty()
        os.set_blocking(master, False)
        fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))
        # A user shell needs the PTY as its controlling terminal; otherwise Ctrl-C/Ctrl-Z reach no process
        # and job control is off. setsid() runs first (start_new_session), then the helper claims the TTY.
        argv = command or [sys.executable, "-I", "-S", "-c", CLAIM_TTY, os.environ.get("SHELL", "/bin/bash"), "-l"]
        try:
            process = await asyncio.create_subprocess_exec(
                *argv, cwd=cwd,
                stdin=slave, stdout=slave, stderr=slave, start_new_session=True,
                env={**(os.environ if env is None else env), "TERM": "xterm-256color", "COLORTERM": "truecolor"})
        except BaseException:
            os.close(master)
            raise
        finally:
            os.close(slave)
        tid = terminal_id or str(uuid.uuid4())
        if history:
            history += b"\r\n[Pocket ADE: service updated; new shell]\r\n"
        item = {"id": tid, "cwd": cwd, "process": process, "fd": master, "buffer": bytearray(history),
                "offset": history_offset, "total": history_offset + len(history), "exitCode": None, "task": None, "owner": owner,
                "name": name or ("터미널 " + str(sum(t["owner"] == "user" for t in self.items.values()) + 1))}
        self.items[tid] = item
        loop = asyncio.get_running_loop()

        def receive():
            try:
                data = os.read(master, 65536)
            except BlockingIOError:
                return
            except OSError:
                data = b""
            if not data:
                loop.remove_reader(master)
                return
            item["buffer"].extend(data)
            item["total"] += len(data)
            if len(item["buffer"]) > 1024 * 1024:
                trim = len(item["buffer"]) - 1024 * 1024
                del item["buffer"][:trim]
                item["offset"] += trim
            self.emit("terminal", {"terminalId": tid, "data": base64.b64encode(data).decode(),
                                   "offset": item["total"] - len(data)})

        loop.add_reader(master, receive)

        async def wait():
            item["exitCode"] = await process.wait()
            # PTY data may still be buffered after the process exits; let the reader drain it.
            await asyncio.sleep(.05)
            self.emit("terminal.exit", {"terminalId": tid, "exitCode": item["exitCode"]})

        item["task"] = asyncio.create_task(wait())
        return self.describe(item)

    @staticmethod
    def describe(t):
        return {k: t[k] for k in ("id", "cwd", "offset", "total", "exitCode", "owner", "name")}

    def get(self, tid: str) -> dict:
        if tid not in self.items:
            raise RpcError("터미널이 종료됐거나 PC 서비스가 재시작됐습니다.")
        return self.items[tid]

    def output(self, tid: str, after: int = 0) -> dict:
        t = self.get(tid)
        start = max(after, t["offset"])
        return {**self.describe(t), "data": base64.b64encode(t["buffer"][start - t["offset"]:]).decode(),
                "reset": after < t["offset"]}

    def write(self, tid: str, data: str):
        t = self.get(tid)
        raw = data.encode()
        if len(raw) > 65536:
            raise RpcError("한 번에 보낼 수 있는 입력을 초과했습니다.")
        try:
            os.write(t["fd"], raw)
        except OSError as e:
            raise RpcError("터미널에 입력할 수 없습니다.") from e

    def resize(self, tid: str, cols: int, rows: int):
        fcntl.ioctl(self.get(tid)["fd"], termios.TIOCSWINSZ,
                    struct.pack("HHHH", max(2, min(rows, 500)), max(10, min(cols, 500)), 0, 0))

    def kill(self, tid):
        t = self.get(tid)
        if t["process"].returncode is None:
            with contextlib.suppress(ProcessLookupError):
                os.killpg(t["process"].pid, signal.SIGTERM)

    def release(self, tid):
        t = self.get(tid)
        self.kill(tid)
        asyncio.get_running_loop().remove_reader(t["fd"])
        os.close(t["fd"])
        del self.items[tid]

    async def close(self):
        processes = [t["process"] for t in self.items.values()]
        for tid in list(self.items):
            self.release(tid)
        for process in processes:
            with contextlib.suppress(asyncio.TimeoutError):
                await asyncio.wait_for(process.wait(), 2)
