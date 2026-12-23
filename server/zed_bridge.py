"""ACP-facing client of the same daemon used by Android. No model credentials are copied."""
from __future__ import annotations

import asyncio
import contextlib
import json
import os
from pathlib import Path
import re
import sys
import time

try:
    from .common import ENGINE_NAMES, MAX_LINE, connect_daemon, json_line, loads_jsonc
except ImportError:
    from common import ENGINE_NAMES, MAX_LINE, connect_daemon, json_line, loads_jsonc


class ZedProxy:
    def __init__(self, reader, writer, provider, output=None):
        self.reader, self.writer, self.provider = reader, writer, provider
        self.output = output or sys.stdout.buffer
        self.pending = {}
        self.next_id = 0
        self.tracked = set()
        self.loading = set()
        self.buffered = {}
        self.cursor = {}
        self.echo = {}
        self.permissions = {}  # Zed request id -> (kind, daemon request id)
        self.own_prompts = set()
        self.elicitation = False  # Zed answers agent questions (ACP form elicitation).
        self.output_lock = asyncio.Lock()

    async def emit(self, message):
        raw = json_line(message)
        async with self.output_lock:
            self.output.write(raw)
            self.output.flush()

    async def call(self, method, params):
        self.next_id += 1
        rid = self.next_id
        f = asyncio.get_running_loop().create_future()
        self.pending[rid] = f
        self.writer.write(json_line({"jsonrpc": "2.0", "id": rid, "method": method, "params": params}))
        await self.writer.drain()
        try:
            return await f
        finally:
            self.pending.pop(rid, None)

    async def pump(self):
        try:
            while raw := await self.reader.readline():
                m = json.loads(raw)
                if m.get("method") == "event":
                    p = m.get("params", {})
                    if p.get("kind") == "session":
                        event = p["payload"]
                        sid = event.get("session")
                        if sid in self.loading:
                            self.buffered.setdefault(sid, []).append(event)
                        elif sid in self.tracked and not event.get("replay"):
                            # A reload started elsewhere replays history Zed already shows.
                            await self.event(event)
                elif m.get("id") in self.pending:
                    f = self.pending[m["id"]]
                    if not f.done():
                        if "error" in m:
                            f.set_exception(RuntimeError(m["error"].get("message", "PC 서비스 요청 실패")))
                        else:
                            f.set_result(m.get("result", {}))
        finally:
            for future in self.pending.values():
                if not future.done():
                    future.set_exception(ConnectionError("PC 서비스 연결이 종료됐습니다."))

    async def update(self, sid, payload):
        await self.emit({"jsonrpc": "2.0", "method": "session/update", "params": {"sessionId": sid, "update": payload}})

    async def event(self, event, replay=False):
        sid, eid, kind, p = event["session"], event["id"], event["kind"], event["payload"]
        if eid <= self.cursor.get(sid, 0):
            return
        self.cursor[sid] = eid
        if kind == "submitted":
            text = p.get("text", "")
            self.echo[sid] = [text, 0]
            if replay or p.get("origin") != "zed" or sid not in self.own_prompts:
                await self.update(sid, {"sessionUpdate": "user_message_chunk", "messageId": "pocket-user-" + str(eid), "content": {"type": "text", "text": text}})
        elif kind == "user_message_chunk":
            text = p.get("content", {}).get("text", "")
            echo = self.echo.get(sid)
            if echo and echo[0].startswith(text, echo[1]):
                echo[1] += len(text)
            else:
                await self.update(sid, p)
        elif kind == "permission":
            if not replay and p.get("origin") == "zed" and sid in self.own_prompts:
                rid = "pocket-permission-" + p["id"]
                self.permissions[rid] = ("permission", p["id"])
                await self.emit({"jsonrpc": "2.0", "id": rid, "method": "session/request_permission", "params": {
                    "sessionId": sid, "toolCall": p.get("toolCall", {}), "options": p.get("options", [])}})
        elif kind == "question":
            # Zed shows the agent's own form; the phone shows the same question and either may answer.
            if not replay and self.elicitation and p.get("origin") == "zed" and sid in self.own_prompts and p.get("request"):
                rid = "pocket-question-" + p["id"]
                self.permissions[rid] = ("question", p["id"])
                await self.emit({"jsonrpc": "2.0", "id": rid, "method": "elicitation/create", "params": p["request"]})
        elif kind in {"permission_resolved", "question_resolved"}:
            # Answered on the phone (or withdrawn by the agent): close the dialog Zed may still show.
            rid = "pocket-" + kind.removesuffix("_resolved") + "-" + p["id"]
            if self.permissions.pop(rid, None):
                await self.emit({"jsonrpc": "2.0", "method": "$/cancel_request", "params": {"requestId": rid}})
        elif p.get("sessionUpdate"):
            await self.update(sid, p)

    async def request(self, message):
        rid = message.get("id")
        method, params = message.get("method"), message.get("params", {})
        if method is None:
            kind, pending = self.permissions.pop(rid, (None, None))
            if kind == "permission":
                outcome = message.get("result", {}).get("outcome", {})
                with contextlib.suppress(Exception):
                    await self.call("permissions.resolve", {"id": pending, "optionId": outcome.get("optionId")})
            elif kind == "question" and "result" in message:
                # An error (Zed could not show the form) leaves the question to the phone.
                answer = message["result"]
                with contextlib.suppress(Exception):
                    await self.call("questions.answer", {"id": pending, "action": answer.get("action", "cancel"),
                                                         "content": answer.get("content") or {}})
            return
        if method == "initialize":
            self.elicitation = ((params.get("clientCapabilities") or {}).get("elicitation") or {}).get("form") is not None
        sid = params.get("sessionId")
        if method in {"session/load", "session/resume"} and sid:
            self.loading.add(sid)
            self.cursor[sid] = 0
            self.echo.pop(sid, None)
        if method == "session/prompt" and sid:
            self.own_prompts.add(sid)
        try:
            response = await self.call("zed.request", {"agent": self.provider, "method": method, "params": params})
            opened = response.get("sessionId")
            if opened:
                self.tracked.add(opened)
            if response.get("replay") and opened:
                after = 0
                while True:
                    page = await self.call("zed.replay", {"id": opened, "after": after})
                    for event in page["events"]:
                        await self.event(event, replay=True)
                    if not page["events"]:
                        break
                    after = page["cursor"]
                for event in self.buffered.pop(opened, []):
                    await self.event(event)
                self.loading.discard(opened)
            if rid is not None:
                await self.emit({"jsonrpc": "2.0", "id": rid, "result": response.get("result", {})})
        except Exception as e:
            if rid is not None:
                await self.emit({"jsonrpc": "2.0", "id": rid, "error": {"code": -32000, "message": str(e)}})
        finally:
            if sid:
                self.loading.discard(sid)
            if method == "session/prompt" and sid:
                self.own_prompts.discard(sid)


async def run_proxy(state: Path, provider: str, server_file: Path):
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    connection = await connect_daemon(state, server_file, 50)
    if not connection:
        raise RuntimeError("PC 서비스를 시작할 수 없습니다.")
    reader, writer = connection
    proxy = ZedProxy(reader, writer, provider)
    pump = asyncio.create_task(proxy.pump())
    stdin = asyncio.StreamReader(limit=MAX_LINE)
    transport, _ = await asyncio.get_running_loop().connect_read_pipe(lambda: asyncio.StreamReaderProtocol(stdin), sys.stdin.buffer)
    tasks = set()
    try:
        while raw := await stdin.readline():
            try:
                message = json.loads(raw)
            except ValueError:
                continue
            task = asyncio.create_task(proxy.request(message))
            tasks.add(task)
            task.add_done_callback(tasks.discard)
    finally:
        # Closing Zed must not cancel a phone's work in the daemon.
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        pump.cancel()
        await asyncio.gather(pump, return_exceptions=True)
        transport.close()
        writer.close()
        await writer.wait_closed()


def install_zed(state: Path, server_file: Path, providers, settings: Path | None = None):
    """Insert only our custom agent entries, retaining comments and unrelated settings."""
    settings = settings or Path.home() / ".config/zed/settings.json"
    settings.parent.mkdir(parents=True, exist_ok=True)
    original = settings.read_text() if settings.exists() else "{}\n"
    # Lex the document so braces and commas inside strings/comments cannot change ranges.
    tokens = list(re.finditer(r'"(?:\\.|[^"\\])*"|//[^\n]*|/\*[\s\S]*?\*/|[{}\[\]:,]', original))
    def close_brace(start):
        depth = 0
        for i in range(start, len(tokens)):
            value = tokens[i][0]
            if value == "{": depth += 1
            elif value == "}":
                depth -= 1
                if depth == 0: return i
        raise ValueError("Zed 설정의 괄호를 확인해 주세요.")
    root_start = next(i for i, t in enumerate(tokens) if t[0] == "{")
    root_end = close_brace(root_start)
    start = end = None
    depth = 0
    for i in range(root_start, root_end):
        value = tokens[i][0]
        if value == "{": depth += 1
        elif value == "}": depth -= 1
        elif depth == 1 and value == '"agent_servers"':
            j = i + 1
            while j < root_end and tokens[j][0] != "{": j += 1
            start, end = j, close_brace(j)
            break
    entries = {}
    for provider in providers:
        entries["Pocket · " + ENGINE_NAMES[provider]] = {
            "type": "custom", "command": sys.executable,
            "args": [str(server_file), "zed-proxy", "--agent", provider, "--state-dir", str(state)]}
    if start is None:
        insertion = json.dumps({"agent_servers": entries}, ensure_ascii=False, indent=2)[1:-1].strip()
        nonempty = any(t[0] not in {"{", "}"} and not t[0].startswith(("//", "/*")) for t in tokens[root_start + 1:root_end])
        updated = original[:tokens[root_start].end()] + "\n  " + insertion + ("," if nonempty else "") + "\n" + original[tokens[root_start].end():]
    else:
        # Existing Pocket entries are updated in place; unrelated agent text is untouched.
        edits, additions = [], {}
        depth = 0
        ranges = {}
        i = start + 1
        while i < end:
            value = tokens[i][0]
            if value.startswith('"') and i + 2 < end and tokens[i + 1][0] == ":" and tokens[i + 2][0] == "{":
                finish = close_brace(i + 2)
                ranges[json.loads(value)] = (tokens[i + 2].start(), tokens[finish].end())
                i = finish + 1
            else: i += 1
        for key, value in entries.items():
            encoded = json.dumps(value, ensure_ascii=False, indent=4)
            if key in ranges: edits.append((*ranges[key], encoded))
            else: additions[key] = value
        updated = original
        for left, right, value in sorted(edits, reverse=True):
            updated = updated[:left] + value + updated[right:]
        if additions:
            insertion = json.dumps(additions, ensure_ascii=False, indent=4)[1:-1].strip()
            nonempty = any(t[0] not in {"{", "}"} and not t[0].startswith(("//", "/*")) for t in tokens[start + 1:end])
            # Edits occur after this offset, so the opening brace index remains valid.
            offset = tokens[start].end()
            updated = updated[:offset] + "\n    " + insertion + ("," if nonempty else "") + "\n" + updated[offset:]
    # Validate that the only semantic changes are the explicitly added Pocket entries.
    before = loads_jsonc(original)
    if loads_jsonc(updated) != {**before, "agent_servers": {**before.get("agent_servers", {}), **entries}}:
        raise ValueError("Zed 설정 검증에 실패했습니다. 원본은 변경하지 않았습니다.")
    if updated != original:
        state.mkdir(parents=True, exist_ok=True, mode=0o700)
        backup = state / ("zed-settings-" + str(time.time_ns()) + ".jsonc")
        backup.write_text(original)
        backup.chmod(0o600)
        mode = settings.stat().st_mode & 0o777 if settings.exists() else 0o600
        temp = settings.with_name(".pocket-settings-check.json")
        temp.write_text(updated)
        temp.chmod(mode)
        os.replace(temp, settings)
    return list(entries)
