#!/usr/bin/env python3
"""Personal, SSH-only development companion. Python 3.11+, no third-party dependencies.

Modules: common (protocol helpers), fileops (files and transfers), terminals (PTYs),
store (SQLite), acp_runtime (agent processes and API profiles), views (conversation projection).
This file holds the RPC surface (`App`) and the daemon/bridge/pair command line.
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import contextlib
import dataclasses
from datetime import datetime, timezone
import fcntl
import hashlib
import inspect
import json
import mimetypes
import os
from pathlib import Path
import re
import shlex
import signal
import socket
import subprocess
import sys
import time
import uuid

try:
    from .common import (API_VERSION, DEFAULT_STATE, MAX_FILE, MAX_LINE, VERSION, RpcError,
                         connect_daemon, json_line, spawn, timestamp, zed_agent_settings)
    from .fileops import Files, Transfers
    from .terminals import Terminals, CLAIM_TTY
    from .accounts import Accounts, ClaudeUsage, codex_account
    from .store import Store
    from .elsewhere import Elsewhere
    from .acp_runtime import ACP, Profiles, available, busy_holder, codex_cli, explain_busy, is_busy
    from .harness import Harness, cli as harness_cli, find_project, skill_names
    from .maintenance import daemon_pid, restore, upgrade
    from .views import (Conversation, activity_list, activity_text, answer_summary, config_options, first_sentence, model_label,
                        option_values, question_answer, question_fields)
    from .zed_bridge import install_zed, run_proxy
except ImportError:
    from common import (API_VERSION, DEFAULT_STATE, MAX_FILE, MAX_LINE, VERSION, RpcError,
                        connect_daemon, json_line, spawn, timestamp, zed_agent_settings)
    from fileops import Files, Transfers
    from terminals import Terminals, CLAIM_TTY
    from accounts import Accounts, ClaudeUsage, codex_account
    from store import Store
    from elsewhere import Elsewhere
    from acp_runtime import ACP, Profiles, available, busy_holder, codex_cli, explain_busy, is_busy
    from harness import Harness, cli as harness_cli, find_project, skill_names
    from maintenance import daemon_pid, restore, upgrade
    from views import (Conversation, activity_list, activity_text, answer_summary, config_options, first_sentence, model_label,
                       option_values, question_answer, question_fields)
    from zed_bridge import install_zed, run_proxy


@dataclasses.dataclass
class AgentSession:
    id: str
    cwd: str
    title: str
    agent: str = "claude"
    status: str = "idle"
    task: asyncio.Task | None = None
    modes: dict = dataclasses.field(default_factory=dict)
    native: dict = dataclasses.field(default_factory=dict)
    origin: str = "mobile"
    restoring: bool = False
    commands: list = dataclasses.field(default_factory=list)  # The agent's slash commands and skills.
    commands_version: int = 0
    # False once Pocket released the agent's live copy; the next prompt or setting reloads it.
    loaded: bool = True
    # While reloading a released conversation, its replayed history is already in the record.
    quiet: bool = False
    idle_since: float = dataclasses.field(default_factory=time.monotonic)
    mcp_servers: list = dataclasses.field(default_factory=list)
    # The model Codex says the conversation ran on, read from its warning while reopening it.
    recorded_model: str | None = None
    # Claude work that outlives its turn lives in the conversation's own process: tool calls that start it,
    # how many started and have not reported back, and a scheduled wakeup. Releasing would kill all of them.
    launchers: set = dataclasses.field(default_factory=set)
    background: int = 0
    background_since: float = 0
    wake_at: float = 0
    # Continued in another program while Pocket kept its copy: reload before Pocket uses it again.
    stale: bool = False

    @property
    def busy(self) -> bool:
        """A turn is running or waits for the user."""
        return self.status in BUSY or bool(self.task and not self.task.done())


# An idle conversation is handed back to the agent after this long, so other programs
# (Zed's own agents, the Codex or Claude CLI) can open it. Codex locks a loaded conversation.
RELEASE_AFTER = 20
RELEASE_POLL = 5
# Claude does not lock, and its process carries the conversation's background work (run_in_background,
# Monitor, ScheduleWakeup) and the turn that answers its notification. Pocket keeps it much longer, longest
# while that work has not reported back, and reloads it when another program continued the conversation.
CLAUDE_RELEASE_AFTER = 30 * 60
BACKGROUND_HOLD_MAX = 12 * 3600
# Agent output that starts a turn of its own, e.g. Claude answering a finished background task.
OUTPUT_KINDS = {"agent_message_chunk", "agent_thought_chunk", "tool_call"}
# Agent questions also use "permission"; the app, store and upgrade check key on these two.
BUSY = {"running", "permission"}
# Codex reopens a conversation on ~/.codex/config.toml's model, not the one it last ran on, and says so:
# "Warning: This session was recorded with model `X` but is resuming with `Y`. Consider switching back..."
# Pocket switches back itself, so the warning would only pile up at the end of the conversation.
RESUME_MODEL_WARNING = re.compile(r"recorded with (?:the )?model `([^`]+)` but (?:is )?resuming with `([^`]+)`")
# How often to look for turns running outside Pocket (Zed's own agents, a terminal CLI, the Codex app).
OUTSIDE_POLL = 3
ATTACHMENTS_DIR = ".pocket-attachments"
MAX_ATTACHMENTS = 10
INLINE_IMAGE_TYPES = {"image/png", "image/jpeg", "image/gif", "image/webp"}
MAX_INLINE_IMAGE = 3_500_000   # Anthropic refuses images over 5 MB once base64-encoded.
MAX_INLINE_IMAGES = 12_000_000  # Per message; larger photos stay as links the agent opens itself.

HANDOFF_REQUEST = """이 대화를 새 세션에서 이어가기 위한 짧은 인계문만 작성해 주세요.
도구 실행이나 파일 수정 없이, 지금까지 확인된 내용으로만 작성하세요.
목표와 사용자의 제약, 확정한 결정과 이유, 완료한 변경과 검증, 남은 작업과 바로 다음 행동을 담으세요.
다음 에이전트가 필요한 파일 경로와 실패한 검사·미확인 사항을 구분하고,
완료한 일을 다시 시키거나 확인하지 않은 결과를 지어내지 마세요.
대화 전체·명령 출력·개인 설정을 복사하지 말고, 비밀번호·토큰·키 등 비밀은 포함하지 마세요.
필요한 정보만 1,500단어 이내로 정리하고, 첫 줄은 '이전 세션에서 이어서 진행할 작업'으로 시작하세요."""


HANDLERS: dict[str, object] = {}


def rpc(name: str):
    """Register an App method as the handler of a client RPC method."""
    def register(fn):
        HANDLERS[name] = fn
        return fn
    return register


SERVER_FILE = Path(__file__).resolve()
RELEASES = SERVER_FILE.parent.parent / "artifacts"


def version_key(text: str) -> tuple[int, ...]:
    try:
        return tuple(int(x) for x in text.split("."))
    except ValueError:
        return ()


def disk_version() -> str:
    """VERSION of the service code on disk, which can be newer than this running daemon."""
    with contextlib.suppress(OSError):
        match = re.search(r'^VERSION = "([^"]+)"', SERVER_FILE.with_name("common.py").read_text(), re.M)
        if match:
            return match[1]
    return VERSION


def latest_release() -> tuple[str, Path] | None:
    """Newest app build published as artifacts/pocket-ade-<version>.apk."""
    found = []
    for path in RELEASES.glob("pocket-ade-*.apk"):
        match = re.fullmatch(r"pocket-ade-(\d+(?:\.\d+)+)\.apk", path.name)
        if match and path.is_file():
            found.append((version_key(match[1]), match[1], path))
    return max(found)[1:] if found else None


def start_upgrade(state: Path):
    """The upgrade stops this daemon, so it runs as its own process. It refuses busy terminals,
    writes upgrade-error.txt on failure, and the phone reconnects to the new daemon on its own."""
    spawn(state, str(SERVER_FILE), "upgrade", "--state-dir", str(state))


def command_list(update: dict | None) -> list[dict]:
    return [c for c in (update or {}).get("availableCommands") or [] if isinstance(c, dict) and isinstance(c.get("name"), str) and c["name"]]


def account_view(account: dict) -> dict:
    """An ACP auth/status account, without anything beyond what the phone shows."""
    plan = ((account.get("_meta") or {}).get("claudeCode") or {}).get("plan", "")
    return {k: str(account.get(k) or "") for k in ("label", "email", "organization", "description")} | {"plan": str(plan or "")}


async def run_quick(command: list[str], timeout: float, timeout_message: str, **options) -> tuple[int, bytes, bytes]:
    """Run a short command; past `timeout` it is killed and `timeout_message` is the error."""
    process = await asyncio.create_subprocess_exec(*command, stdin=asyncio.subprocess.DEVNULL, **options)
    try:
        out, err = await asyncio.wait_for(process.communicate(), timeout)
    except asyncio.TimeoutError:
        process.kill()
        await process.wait()
        raise RpcError(timeout_message)
    return process.returncode, out, err


def public_permissions(permissions: dict, sid: str) -> list[dict]:
    return [{k: v for k, v in p.items() if k != "future"} for p in permissions.values() if p["sessionId"] == sid]


class App:
    def __init__(self, state_dir: Path, roots: list[Path], *, agent_command=None, agent_env=None):
        state_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.state_dir = state_dir
        self.files = Files(roots)
        self.transfers = Transfers(self.files, state_dir)
        self.store = Store(state_dir / "state.sqlite3")
        self.clients: set[asyncio.StreamWriter] = set()
        self.sessions: dict[str, AgentSession] = {}
        self.permissions: dict[str, dict] = {}
        self.agent = ACP(self, agent_command, agent_env)
        self.agents = {"claude": self.agent, "codex": ACP(self, provider="codex"), "antigravity": ACP(self, provider="antigravity")}
        self.profiles = Profiles(state_dir / "profiles.json")
        for profile in self.profiles.items:
            self.agents[profile["id"]] = ACP(self, provider=profile["id"], engine=profile["engine"], profile=profile)
        self.accounts = Accounts(state_dir)
        self.quota = ClaudeUsage()
        self.login_terminals = {}
        for account in self.accounts.items:
            self.agents[account["id"]] = ACP(self, provider=account["id"], engine=account["engine"], account=account)
        self.terminals = Terminals(self.broadcast)
        self.session_lock = asyncio.Lock()
        self.replaying: set[str] = set()
        self.release_task: asyncio.Task | None = None
        self.projections: dict[str, Conversation] = {}
        self.notifications: dict[str, asyncio.TimerHandle] = {}
        self.client_options = {}
        self.list_cache = {}
        self.harness = Harness(state_dir)
        self.early_commands: dict[str, dict] = {}  # Lists that arrived before session/new returned.
        self.harness_lock = asyncio.Lock()
        self.elsewhere = Elsewhere()
        self.outside: dict[str, dict] = {}  # Session id -> a turn another program on this PC runs now.
        self.outside_finished: dict[str, float] = {}  # Session id -> when such a turn last ended.
        self.outside_task: asyncio.Task | None = None

    async def dispatch(self, method: str, p: dict):
        handler = HANDLERS.get(method)
        if handler is None:
            raise RpcError(f"지원하지 않는 요청: {method}", -32601)
        result = handler(self, p)
        return await result if inspect.isawaitable(result) else result

    # --- Events -------------------------------------------------------------------------

    def broadcast(self, kind: str, payload: dict):
        raw = json_line({"jsonrpc": "2.0", "method": "event", "params": {"kind": kind, "payload": payload}})
        for writer in tuple(self.clients):
            options = self.client_options.get(writer, {})
            if options.get("compact"):
                if kind == "session":
                    continue
                if kind in {"conversation", "configuration"} and payload.get("sessionId") != options.get("sessionId"):
                    continue
                if kind.startswith("terminal") and payload.get("terminalId") != options.get("terminalId"):
                    continue
            if writer.is_closing() or writer.transport.get_write_buffer_size() > MAX_LINE:
                writer.close()
                self.clients.discard(writer)
                continue
            writer.write(raw)

    def record(self, sid: str, kind: str, payload: dict):
        event = self.store.add(sid, kind, payload)
        self.projections.setdefault(sid, Conversation()).apply(event)
        # Zed's proxy already shows a history it did not ask to reload; it skips these.
        self.broadcast("session", {**event, "replay": True} if sid in self.replaying else event)
        if sid not in self.notifications:
            def notify():
                self.notifications.pop(sid, None)
                if projection := self.projections.get(sid):
                    self.broadcast("conversation", {"sessionId": sid, "cursor": projection.cursor})
            self.notifications[sid] = asyncio.get_running_loop().call_later(.06, notify)
        return event

    def status(self, session: AgentSession, status: str, finished: bool = False, **detail):
        """`finished` marks the end of a turn, so the phone can flag results it has not looked at yet.
        `detail` (what the agent waits for, why a turn stopped) only words the phone's notification."""
        session.status = status
        session.idle_since = time.monotonic()
        self.store.session(session.id, session.cwd, session.title, status, session.agent)
        payload = {"sessionId": session.id, "agent": session.agent, "status": status, **detail}
        if finished:
            payload["finished"] = self.store.finish(session.id)
        self.broadcast("status", payload)

    async def watch_outside(self):
        """Tell the phone when a turn starts or ends in another program on this PC. Pocket can't steer it;
        the phone only shows that it runs, then flags and notifies the result like its own."""
        found = {}
        for sid, activity in (await asyncio.to_thread(self.elsewhere.scan)).items():
            mine = self.sessions.get(sid)
            if mine and (mine.status in BUSY or (mine.task and not mine.task.done())):
                continue
            try:
                found[sid] = {**activity, "cwd": str(self.files.directory(activity["cwd"]))}
            except RpcError:
                continue  # Outside the folders the phone may see.
        ended = {sid: activity for sid, activity in self.outside.items() if sid not in found}
        for sid, activity in found.items():
            if (mine := self.sessions.get(sid)) and mine.loaded:
                mine.stale = True
            old = self.outside.get(sid)
            if old and (old["status"], old["holder"]) == (activity["status"], activity["holder"]):
                continue
            cached = self.list_cache.get(activity["engine"])
            if cached and all(x["id"] != sid for x in cached[1]["sessions"]):
                self.list_cache.pop(activity["engine"])  # A new conversation: list it with its title.
            payload = {"sessionId": sid, "agent": activity["engine"], "status": activity["status"], "elsewhere": activity["holder"]}
            if activity["status"] == "permission":
                payload["waiting"] = {"kind": "permission", "title": activity.get("waiting", "")[:300]}
            self.broadcast("status", payload)
        self.outside = found
        for sid, activity in ended.items():
            finished, stop, answer = await asyncio.to_thread(self.elsewhere.ended, sid, activity)
            # Pocket may have picked the conversation up already; its own status stands.
            mine = self.sessions.get(sid)
            payload = {"sessionId": sid, "agent": activity["engine"], "status": mine.status if mine else "saved",
                       "elsewhere": activity["holder"]}
            if finished:
                payload.update(finished=time.time(), stop=stop, answer=first_sentence(answer, 160))
                self.outside_finished[sid] = payload["finished"]
            self.broadcast("status", payload)

    async def outside_loop(self):
        while True:
            with contextlib.suppress(Exception):
                await self.watch_outside()
            await asyncio.sleep(OUTSIDE_POLL)

    # --- Requests from agents -----------------------------------------------------------

    def agent_update(self, params):
        sid = params.get("sessionId")
        update = params.get("update") or {}
        kind = update.get("sessionUpdate", "unknown")
        if sid not in self.sessions:
            # Agents announce commands right after session/new answers, before the session is registered here.
            if kind == "available_commands_update" and len(self.early_commands) < 64:
                self.early_commands[sid] = update
            return
        session = self.sessions[sid]
        if kind == "available_commands_update":
            session.commands = command_list(update)
            session.commands_version += 1
        content = update.get("content")
        if kind == "agent_message_chunk" and isinstance(content, dict) and (session.quiet or session.restoring or sid in self.replaying):
            if found := RESUME_MODEL_WARNING.search(str(content.get("text", ""))):
                session.recorded_model = found.group(1)  # restore_configs switches back to it.
                return
        if session.quiet:
            return  # Reloading a released conversation: its replay is already recorded.
        if kind == "user_message_chunk" and isinstance(content, dict) and content.get("type") == "image" and "data" in content:
            # An echoed photo would put megabytes into every stored event and broadcast.
            update = {**update, "content": {k: v for k, v in content.items() if k != "data"}}
        own_turn = not (session.task and not session.task.done()) and not session.restoring and sid not in self.replaying
        if own_turn and kind in OUTPUT_KINDS and session.status not in BUSY:
            self.status(session, "running")  # The agent started a turn by itself; show it like one.
        self.track_background(session, kind, update)
        self.record(sid, kind, update)
        if own_turn and kind == "usage_update" and "cost" in update and session.status == "running":
            # A turn's closing usage report: the end of a turn the agent started by itself.
            turns = self.projection(sid).turns
            self.status(session, "idle", finished=True, stop="end_turn", answer=first_sentence(turns[-1]["answer"], 160) if turns else "")
        if kind in {"config_option_update", "config_options_update"} and "configOptions" in update:
            session.native["configOptions"] = update["configOptions"]
            self.remember(session)
        if kind == "current_mode_update":
            session.native.setdefault("modes", {})["currentModeId"] = update.get("currentModeId")
            self.remember(session)
        if kind == "session_info_update" and update.get("title"):
            session.title = update["title"]
            self.store.session(sid, session.cwd, session.title, session.status, session.agent)

    def track_background(self, session: AgentSession, kind: str, update: dict):
        """Count Claude work that outlives its turn, so release_idle keeps the process that runs it."""
        meta = update.get("_meta") if isinstance(update.get("_meta"), dict) else {}
        if kind == "usage_update":
            origin = meta.get("_claude/origin") if isinstance(meta.get("_claude/origin"), dict) else {}
            if origin.get("kind") == "task-notification" and "cost" in update and session.background:
                session.background -= 1  # One finished task answered. Several at once may share a turn.
            return
        if kind not in {"tool_call", "tool_call_update"} or not update.get("toolCallId"):
            return
        call = update["toolCallId"]
        raw = update.get("rawInput") if isinstance(update.get("rawInput"), dict) else {}
        tool = (meta.get("claudeCode") or {}).get("toolName") if isinstance(meta.get("claudeCode"), dict) else None
        if raw.get("run_in_background") is True or tool == "Monitor":
            session.launchers.add(call)
        if tool == "ScheduleWakeup" and isinstance(raw.get("delaySeconds"), (int, float)):
            session.wake_at = max(session.wake_at, time.monotonic() + min(float(raw["delaySeconds"]), 3600) + 120)
        if call in session.launchers and update.get("status") in {"completed", "failed"}:
            session.launchers.discard(call)
            if update["status"] == "completed":
                session.background += 1
                session.background_since = time.monotonic()

    def release_due(self, session: AgentSession, now: float) -> bool:
        idle = now - session.idle_since
        if session.agent != "claude":
            return idle >= RELEASE_AFTER
        if now < session.wake_at or session.launchers:
            return False
        if session.background:
            return now - session.background_since >= BACKGROUND_HOLD_MAX
        return session.stale or idle >= CLAUDE_RELEASE_AFTER

    def agent_disconnected(self, provider="claude"):
        for session in self.sessions.values():
            if session.agent == provider:
                session.loaded = False
                # The agent's process took its background work with it.
                session.launchers.clear()
                session.background = 0
                session.wake_at = 0
            # An unused draft stays a draft; otherwise it would surface in the conversation list.
            if session.agent == provider and session.status != "draft":
                self.status(session, "disconnected")
        for permission in self.permissions.values():
            if self.sessions[permission["sessionId"]].agent == provider and not permission["future"].done():
                permission["future"].set_result(None)

    async def wait_for_user(self, session: AgentSession, kind: str, request: dict, describe, record=None):
        """Show a permission or question until the user, a cancel, or the agent itself settles it."""
        future = asyncio.get_running_loop().create_future()
        self.permissions[request["id"]] = {**request, "future": future}
        title = request.get("message") or request.get("toolCall", {}).get("title") or ""
        self.status(session, "permission", waiting={"kind": kind, "title": str(title)[:300]})
        self.record(session.id, kind, record or request)
        resolved = {"id": request["id"]}
        try:
            result = await future
            resolved["summary"] = describe(result)
            return result
        except asyncio.CancelledError:
            resolved.update(withdrawn=True, summary="에이전트가 요청을 거둬들였습니다.")
            raise
        finally:
            self.permissions.pop(request["id"], None)
            with contextlib.suppress(Exception):  # The daemon may be closing its store.
                self.record(session.id, kind + "_resolved", resolved)
                if session.status == "permission" and not any(p["sessionId"] == session.id for p in self.permissions.values()):
                    self.status(session, "running")

    async def ask(self, session: AgentSession, params: dict):
        """An agent question (ACP form elicitation): Claude AskUserQuestion, Codex request_user_input."""
        if params.get("mode", "form") != "form":
            return {"action": "cancel"}  # URL elicitation is not advertised; nothing to open it with.
        message = str(params.get("message") or "")
        fields = question_fields(params.get("requestedSchema"))
        question = {"id": str(uuid.uuid4()), "sessionId": session.id, "type": "question", "message": message,
                    "fields": fields, "options": [], "origin": session.origin,
                    # Older apps show this like an approval with a single decline button.
                    "toolCall": {"toolCallId": params.get("toolCallId"), "title": message or "에이전트의 질문"}}
        def describe(response):
            if not response or response["action"] == "cancel":
                return "취소됨"
            return "답하지 않음" if response["action"] == "decline" else answer_summary(fields, response.get("content", {}))
        # The raw request goes into the history only so a Zed window can show the same form.
        response = await self.wait_for_user(session, "question", question, describe, {**question, "request": params})
        return response or {"action": "cancel"}

    async def agent_request(self, method, params):
        sid = params.get("sessionId")
        if sid not in self.sessions:
            if method == "elicitation/create":
                return {"action": "cancel"}  # Request-scoped or unknown session: nobody here can answer.
            raise RpcError("알 수 없는 AI 세션입니다.")
        session = self.sessions[sid]
        if method == "session/request_permission":
            options = params.get("options", [])
            permission = {"id": str(uuid.uuid4()), "sessionId": sid, "options": options,
                          "toolCall": params.get("toolCall", {}), "origin": session.origin}
            def describe(option):
                name = next((o.get("name") for o in options if o.get("optionId") == option), None) if option else None
                return f"선택: {name or option}" if option else "취소됨"
            option = await self.wait_for_user(session, "permission", permission, describe)
            return {"outcome": {"outcome": "selected", "optionId": option} if option else {"outcome": "cancelled"}}
        if method == "elicitation/create":
            return await self.ask(session, params)
        if method == "fs/read_text_file":
            result = self.files.read(params["path"])
            content = result["content"]
            if "line" in params or "limit" in params:
                start = max(0, int(params.get("line", 1)) - 1)
                lines = content.splitlines(keepends=True)
                end = start + int(params["limit"]) if "limit" in params else None
                content = "".join(lines[start:end])
            return {"content": content}
        if method == "fs/write_text_file":
            path = self.files.check(params["path"], exists=False)
            raw = params["content"].encode()
            if len(raw) > MAX_FILE:
                raise RpcError("AI 파일 쓰기 크기 제한을 초과했습니다.")
            path.parent.mkdir(parents=True, exist_ok=True)
            self.files.check(str(path.parent))
            path.write_bytes(raw)
            return {}
        if method == "terminal/create":
            cwd = str(self.files.directory(params.get("cwd", session.cwd)))
            command = [params["command"], *params.get("args", [])]
            terminal = await self.terminals.create(cwd, command, owner="agent")
            return {"terminalId": terminal["id"]}
        if method == "terminal/output":
            output = self.terminals.output(params["terminalId"])
            result = {"output": base64.b64decode(output["data"]).decode(errors="replace"),
                      "truncated": output["offset"] > 0}
            if output["exitCode"] is not None:
                result["exitStatus"] = {"exitCode": output["exitCode"]}
            return result
        if method == "terminal/wait_for_exit":
            code = await self.terminals.get(params["terminalId"])["process"].wait()
            return {"exitCode": code}
        if method in {"terminal/kill", "terminal/release"}:
            getattr(self.terminals, "kill" if method.endswith("kill") else "release")(params["terminalId"])
            return {}
        raise RpcError(f"지원하지 않는 ACP 요청: {method}", -32601)

    # --- Agents and sessions ------------------------------------------------------------

    def signing_in(self, provider: str) -> bool:
        """The provider's login terminal is still open."""
        login = self.terminals.items.get(self.login_terminals.get(provider))
        return bool(login and login["process"].returncode is None)

    def get_agent(self, provider):
        if provider not in self.agents:
            raise RpcError("지원하지 않는 에이전트입니다.")
        return self.agents[provider]

    def profile_owned(self, provider: str) -> set[str]:
        """Session ids created through an API profile. The base engine lists them too; show them once."""
        return {row["id"] for row in self.store.sessions()
                if row["agent"] != provider and getattr(self.agents.get(row["agent"]), "profile", None)}

    def marked(self, items: list[dict]) -> list[dict]:
        """Apply the user's names, archive flags, groups, parents, and deletions to a listing. Agents never hear of them."""
        marks = self.store.marks()
        result = []
        for item in items:
            mark = marks.get(item["id"])
            if mark and mark["deleted"]:
                continue
            if mark:
                item = {**item, "title": mark["title"] or item["title"], "archived": bool(mark["archived"]),
                        "group": mark["grp"] or "", "parent": mark["parent"] or ""}
            result.append(item)
        return result

    async def list_sessions(self, cwd: str | None, provider="claude"):
        agent = self.get_agent(provider)
        items = {}
        if not agent.profile:
            await agent.start()
            owned = self.profile_owned(provider)
            cursor = None
            # Providers paginate; stop at a reasonable personal-use bound.
            for _ in range(20):
                result = await agent.call("session/list", {"cursor": cursor} if cursor else {})
                for item in result.get("sessions", []):
                    try:
                        directory = str(self.files.directory(item.get("cwd", "")))
                    except RpcError:
                        continue
                    if (cwd and directory != cwd) or item["sessionId"] in owned:
                        continue
                    sid = item["sessionId"]
                    items[sid] = {"id": sid, "cwd": directory, "title": item.get("title") or Path(directory).name,
                                  "status": "saved", "source": "zed-acp", "agent": provider, "updated": item.get("updatedAt", "")}
                cursor = result.get("nextCursor")
                if not cursor:
                    break
        for item in self.store.sessions():
            if item["agent"] == provider and (not cwd or item["cwd"] == cwd):
                # The store's time also moves on status changes such as a daemon restart;
                # the agent's own time reflects the last conversation activity.
                native = items.get(item["id"], {}).get("updated")
                items[item["id"]] = {**item, "source": "pocket", **({"updated": native} if native else {})}
        for session in self.sessions.values():
            if session.agent == provider and session.id in items:
                items[session.id]["model"] = model_label(config_options(session.native))
        items = {key: value for key, value in items.items() if value.get("status") != "draft"}
        return {"sessions": sorted(items.values(), key=lambda x: timestamp(x.get("updated", 0)), reverse=True),
                "capabilities": agent.capabilities}

    async def open_session(self, sid: str, cwd: str, title: str = "이어가는 작업", provider="claude", mcp_servers=None):
        if outside := self.outside.get(sid):
            raise RpcError(f"{outside['holder']}에서 작업 중인 대화예요. 끝난 뒤에 열어 주세요.")
        async with self.session_lock:
            current = self.sessions.get(sid)
            stored = next((s for s in self.store.sessions() if s["id"] == sid), None)
            if (current and current.agent != provider) or (stored and stored["agent"] != provider):
                raise RpcError("이 대화의 계정 프로필이 다릅니다. 원래 프로필로 열어 주세요.")
            agent = self.get_agent(provider)
            await agent.start()
            if current and current.loaded and agent.ready:
                return self.session_view(current)
            session = AgentSession(sid, cwd, title, agent=provider, restoring=True, mcp_servers=list(mcp_servers or []))
            self.sessions[sid] = session
            self.projections.pop(sid, None)
            # History is replayed on load; replace our old projection only after backing it up in memory.
            old = list(self.store.db.execute("SELECT * FROM events WHERE session=?", (sid,)))
            self.store.db.execute("DELETE FROM events WHERE session=?", (sid,))
            self.store.db.commit()
            self.replaying.add(sid)
            try:
                result = await self.load_native(agent, sid, cwd, session.mcp_servers)
            except BaseException:
                if current:
                    self.sessions[sid] = current
                else:
                    self.sessions.pop(sid, None)
                self.projections.pop(sid, None)
                self.store.db.execute("DELETE FROM events WHERE session=?", (sid,))
                self.store.db.executemany("INSERT INTO events(id,session,kind,payload,created) VALUES(?,?,?,?,?)", old)
                self.store.db.commit()
                raise
            finally:
                self.replaying.discard(sid)
            session.modes = result.get("modes", {})
            session.native = {**session.native, **result}
            await self.restore_configs(session)
            self.status(session, "idle")
            return self.session_view(session)

    async def load_native(self, agent: ACP, sid: str, cwd: str, mcp_servers: list) -> dict:
        """session/load, explaining a refusal because another program has the conversation open."""
        params = {"sessionId": sid, "cwd": cwd, "mcpServers": mcp_servers}
        try:
            return await agent.call("session/load", params)
        except RpcError as e:
            if not is_busy(e):
                raise
            pid, holder = busy_holder(agent.engine, sid)
            if pid and holder is None and agent.supports("close"):
                # Our own runtime still has it, e.g. after a load that timed out here but finished there.
                with contextlib.suppress(RpcError, asyncio.TimeoutError):
                    await agent.call("session/close", {"sessionId": sid}, timeout=15)
                for _ in range(30):
                    if busy_holder(agent.engine, sid)[0] is None:
                        break
                    await asyncio.sleep(.1)
                with contextlib.suppress(RpcError):
                    return await agent.call("session/load", params)
            raise RpcError(explain_busy(agent.engine, sid, e) or str(e), -32010) from e

    async def ensure_loaded(self, session: AgentSession):
        """Reload a conversation Pocket released, or whose agent restarted, before using it again.
        Its history is already recorded, so the agent's replay is not recorded a second time."""
        agent = self.get_agent(session.agent)
        await agent.start()
        if session.loaded and agent.ready and not session.stale:
            return
        async with self.session_lock:
            if session.loaded and agent.ready and session.stale and agent.supports("close"):
                # Another program added turns; Pocket's copy would answer without them.
                with contextlib.suppress(RpcError, asyncio.TimeoutError):
                    await agent.call("session/close", {"sessionId": session.id}, timeout=15)
                session.loaded = False
            session.stale = False
            if session.loaded and agent.ready:
                return
            await agent.start()
            session.quiet = True
            try:
                result = await self.load_native(agent, session.id, session.cwd, session.mcp_servers)
            finally:
                session.quiet = False
            session.modes = result.get("modes", session.modes)
            session.native = {**session.native, **result}
            session.loaded = True
            session.restoring = True
            await self.restore_configs(session)
            if session.status == "disconnected":
                self.status(session, "idle")
            session.idle_since = time.monotonic()

    async def release_idle(self, now: float | None = None):
        """Close the agent's live copy of conversations idle for RELEASE_AFTER seconds.
        Codex keeps a loaded conversation locked against every other Codex program; Claude would keep
        a stale copy running beside one continued elsewhere. Pocket reloads it on the next use."""
        now = time.monotonic() if now is None else now
        for session in list(self.sessions.values()):
            agent = self.agents.get(session.agent)
            if (not session.loaded or session.busy or session.status == "draft" or session.restoring
                    or not self.release_due(session, now)
                    or agent is None or not agent.ready or not agent.supports("close")
                    or any(p["sessionId"] == session.id for p in self.permissions.values())
                    # Nothing saved yet (e.g. a new Zed thread): agents cannot load it back.
                    or not self.projection(session.id).turns):
                continue
            async with self.session_lock:
                if self.sessions.get(session.id) is not session or not session.loaded or session.status in BUSY:
                    continue
                try:
                    await agent.call("session/close", {"sessionId": session.id}, timeout=15)
                except (RpcError, asyncio.TimeoutError):
                    session.idle_since = now  # Try again later rather than every pass.
                    continue
                session.loaded = False
                session.stale = False
                session.launchers.clear()
                session.background = 0
                session.wake_at = 0

    async def release_loop(self):
        while True:
            await asyncio.sleep(RELEASE_POLL)
            with contextlib.suppress(Exception):
                await self.release_idle()

    def session_view(self, s: AgentSession, after: int = 0):
        return {"id": s.id, "cwd": s.cwd, "title": s.title, "status": s.status, "modes": s.modes, "agent": s.agent,
                "configOptions": config_options(s.native), "model": model_label(config_options(s.native)),
                "events": self.store.events(s.id, after), "permissions": public_permissions(self.permissions, s.id)}

    async def prompt(self, session: AgentSession, text: str, content=None):
        try:
            result = await self.get_agent(session.agent).call("session/prompt", {"sessionId": session.id,
                "prompt": content or [{"type": "text", "text": text}]}, timeout=None)
            stop = result.get("stopReason", "end_turn")
            # Only the agent's token counts for this prompt are kept from the response.
            usage = {k: v for k, v in result.get("usage").items() if type(v) is int} if isinstance(result.get("usage"), dict) else None
            self.record(session.id, "turn_complete", {"stopReason": stop, **({"usage": usage} if usage else {})})
            turns = self.projection(session.id).turns
            self.status(session, "idle", finished=True, stop=stop, answer=first_sentence(turns[-1]["answer"], 160) if turns else "")
            return result
        except Exception as e:
            self.record(session.id, "error", {"message": str(e)})
            self.status(session, "error", finished=True)
            return {"stopReason": "error", "_error": str(e)}

    def projection(self, sid):
        if sid not in self.projections:
            self.projections[sid] = Conversation()
            for event in self.store.all_events(sid):
                self.projections[sid].apply(event)
        return self.projections[sid]

    def conversation_view(self, session, p=None):
        p = p or {}
        projection = self.projection(session.id)
        result = projection.page(before=int(p.get("before", 0)), after=int(p.get("after", 0)))
        result.update({"id": session.id, "agent": session.agent, "cwd": session.cwd, "title": session.title,
                       "status": session.status, "configOptions": config_options(session.native),
                       "model": model_label(config_options(session.native)),
                       "permissions": public_permissions(self.permissions, session.id), "commandsVersion": session.commands_version,
                       "context": projection.usage, "compaction": projection.compaction,
                       # Changes when the history is reloaded and renumbered; the phone then starts over.
                       "epoch": self.store.db.execute("SELECT MIN(id) FROM events WHERE session=?", (session.id,)).fetchone()[0] or 0})
        return result

    def session(self, sid: str) -> AgentSession:
        if sid not in self.sessions:
            raise RpcError("대화를 다시 열어 주세요.")
        return self.sessions[sid]

    # --- Session settings (model, effort, mode) -----------------------------------------

    def remember(self, session: AgentSession):
        """Persist the session's current settings so reopening it restores them."""
        if session.restoring:
            return
        for option in config_options(session.native):
            value = option.get("currentValue")
            if value is not None and value != "":
                self.store.save_config(session.id, option["id"], value)

    async def restore_configs(self, session: AgentSession):
        """ACP agents reload saved sessions with their defaults. Reapply what the session last used."""
        try:
            saved = self.store.configs(session.id)
            # Codex reopened it on another model. Without a saved choice it still offers, use the one it ran on.
            recorded, session.recorded_model = session.recorded_model, None
            for option in config_options(session.native) if recorded else ():
                if option.get("category") == "model" and saved.get(option["id"]) not in {str(v) for v in option_values(option)}:
                    saved[option["id"]] = recorded
            def order(item):
                option = next((o for o in config_options(session.native) if o["id"] == item[0]), {})
                return 0 if option.get("category") == "model" else 1  # Model first; it may change other choices.
            for config_id, value in sorted(saved.items(), key=order):
                option = next((o for o in config_options(session.native) if o["id"] == config_id), None)
                if option is None or str(option.get("currentValue")) == value or value not in {str(v) for v in option_values(option)}:
                    continue
                if option.get("type") == "boolean":
                    value = value in {"true", "True"}
                with contextlib.suppress(RpcError, asyncio.TimeoutError):
                    await self.set_config(session, config_id, value)
        finally:
            session.restoring = False

    async def set_config(self, session, config_id, value):
        # ACP allows changes while a prompt runs, as in Zed. The agent applies them mid-turn
        # (e.g. permission mode) or from the next turn (e.g. Codex model).
        agent = self.get_agent(session.agent)
        if config_id == "__legacy_model":
            await agent.call("session/set_model", {"sessionId": session.id, "modelId": value})
            session.native.setdefault("models", {})["currentModelId"] = value
        elif config_id == "__mode":
            await agent.call("session/set_mode", {"sessionId": session.id, "modeId": value})
            session.native.setdefault("modes", {})["currentModeId"] = value
            session.modes = session.native["modes"]
        else:
            result = await agent.call("session/set_config_option", {"sessionId": session.id, "configId": config_id, "value": value})
            if result.get("configOptions") is not None:
                session.native["configOptions"] = result["configOptions"]
            else:
                for option in session.native.get("configOptions", []):
                    if option.get("id") == config_id:
                        option["currentValue"] = value
        self.remember(session)
        self.broadcast("configuration", {"sessionId": session.id})
        return {"configOptions": config_options(session.native), "model": model_label(config_options(session.native))}

    async def apply_defaults(self, session: AgentSession, agent: ACP):
        """New sessions follow the user's Zed defaults, then the API profile's model."""
        defaults = zed_agent_settings(agent.engine).get("default_config_options", {})
        wanted = dict(defaults) if isinstance(defaults, dict) else {}
        model = agent.profile.get("model") if agent.profile else None
        for option in config_options(session.native):
            if model and option.get("category") == "model":
                values = option_values(option)
                if model in values:
                    wanted[option["id"]] = model
            if option.get("id") in wanted and wanted[option["id"]] != option.get("currentValue"):
                with contextlib.suppress(RpcError, asyncio.TimeoutError):
                    await self.set_config(session, option["id"], wanted[option["id"]])

    # --- Zed shared agents --------------------------------------------------------------

    async def zed_request(self, provider, method, p):
        agent = self.get_agent(provider)
        await agent.start()
        if method == "initialize":
            return {"result": agent.initialization}
        if method == "session/new":
            view = await self.dispatch("sessions.new", {"cwd": p["cwd"], "agent": provider, "mcpServers": p.get("mcpServers", []), "nativeParams": {k: v for k, v in p.items() if k not in {"cwd", "mcpServers"}}})
            session = self.sessions[view["id"]]
            return {"result": {**session.native, "sessionId": session.id}, "sessionId": session.id}
        if method in {"session/load", "session/resume"}:
            session_id = p["sessionId"]
            await self.open_session(session_id, str(self.files.directory(p["cwd"])), provider=provider, mcp_servers=p.get("mcpServers", []))
            return {"result": self.sessions[session_id].native, "sessionId": session_id, "replay": True}
        if method == "session/list":
            # Zed lists only threads it has opened; its "Import Threads" reads this list.
            # Without updatedAt, Zed stamps every imported thread with the import time.
            data = await self.list_sessions(p.get("cwd"), provider)
            sessions = []
            for s in self.marked(data["sessions"]):
                if s.get("archived"):
                    continue
                item = {"sessionId": s["id"], "cwd": s["cwd"], "title": s["title"]}
                if seconds := timestamp(s.get("updated", 0)):
                    item["updatedAt"] = datetime.fromtimestamp(seconds, timezone.utc).isoformat()
                sessions.append(item)
            return {"result": {"sessions": sessions}}
        if method == "session/prompt":
            sid = p["sessionId"]
            session = self.sessions.get(sid)
            if not session:
                raise RpcError("먼저 공유 대화를 열어 주세요.")
            text = "\n".join(x.get("text", "") for x in p.get("prompt", []) if x.get("type") == "text")
            await self.dispatch("sessions.prompt", {"id": sid, "text": text or "첨부 내용 확인", "origin": "zed", "content": p.get("prompt")})
            result = await asyncio.shield(session.task)
            if result.get("_error"):
                raise RpcError(result["_error"])
            return {"result": result}
        if method == "session/cancel":
            await self.dispatch("sessions.cancel", {"id": p["sessionId"]})
            return {"result": {}}
        if method == "session/set_config_option":
            await self.ensure_loaded(self.sessions[p["sessionId"]])
            result = await self.set_config(self.sessions[p["sessionId"]], p["configId"], p["value"])
            return {"result": {"configOptions": result["configOptions"]}}
        if p.get("sessionId") in self.sessions:
            await self.ensure_loaded(self.sessions[p["sessionId"]])
        result = await agent.call(method, p)
        session = self.sessions.get(p.get("sessionId"))
        if session and isinstance(result, dict):
            for field in ("configOptions", "models", "modes"):
                if field in result:
                    session.native[field] = result[field]
            if method == "session/set_model":
                session.native.setdefault("models", {})["currentModelId"] = p.get("modelId")
            if method == "session/set_mode":
                session.native.setdefault("modes", {})["currentModeId"] = p.get("modeId")
            self.remember(session)
            self.broadcast("configuration", {"sessionId": session.id})
        return {"result": result}

    async def git(self, cwd, *args):
        code, out, err = await run_quick(["git", "-C", cwd, *args], 15, "Git 응답 시간이 초과됐습니다.",
                                         stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
        if code:
            raise RpcError(err.decode(errors="replace").strip() or "Git 저장소를 열 수 없습니다.")
        return out.decode(errors="replace")

    # === Client RPC methods =============================================================

    @rpc("status")
    def rpc_status(self, p):
        agents = [{"id": provider, "name": agent.name, "engine": agent.engine, "custom": bool(agent.profile or agent.account),
                   "accountProfile": bool(agent.account),
                   "model": agent.profile.get("model", "") if agent.profile else ""}
                  for provider, agent in self.agents.items() if agent.available()]
        release = latest_release()
        failure = self.state_dir / "upgrade-error.txt"
        return {"version": VERSION, "host": socket.gethostname(), "roots": list(map(str, self.files.roots)),
                "agents": [a["id"] for a in agents], "agentInfo": agents, "apiVersion": API_VERSION,
                # Updates the phone can apply: newer service code on disk and the newest app build.
                "serviceVersion": disk_version(),
                "release": {"version": release[0], "size": release[1].stat().st_size} if release else None,
                "upgradeError": failure.read_text()[:500] if failure.exists() else ""}

    # Updates: one tap on the phone applies a newer PC service, then installs the newer app.

    @rpc("app.release.open")
    def rpc_app_release_open(self, p):
        release = latest_release()
        if not release:
            raise RpcError("PC에 설치할 앱 파일이 없습니다.")
        return {**self.transfers.open_trusted(release[1]), "version": release[0]}

    @rpc("service.update")
    async def rpc_service_update(self, p):
        target = disk_version()
        if version_key(target) <= version_key(VERSION):
            raise RpcError("PC 서비스가 이미 최신입니다.")
        if any(s.status in BUSY for s in self.sessions.values()):
            raise RpcError("AI 작업 또는 승인 요청이 진행 중입니다. 끝난 뒤 업데이트해 주세요.")
        # Refuse code that does not even import: a daemon that cannot start cannot be updated from the phone.
        code, _, err = await run_quick([sys.executable, "-c", "import pocket_ade, maintenance, zed_bridge"], 60,
                                       "새 PC 서비스 코드를 확인하지 못했습니다.", cwd=str(SERVER_FILE.parent),
                                       stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.PIPE)
        if code:
            lines = err.decode(errors="replace").strip().splitlines()
            raise RpcError("새 PC 서비스 코드를 불러올 수 없어 적용하지 않았습니다." + (f" ({lines[-1]})" if lines else ""))
        (self.state_dir / "upgrade-error.txt").unlink(missing_ok=True)
        start_upgrade(self.state_dir)
        return {"accepted": True, "version": target}

    # Folders and files

    @rpc("folders.list")
    def rpc_folders_list(self, p):
        return self.files.folders(p.get("path") or str(self.files.roots[0]), bool(p.get("showHidden")))

    @rpc("folders.complete")
    async def rpc_folders_complete(self, p):
        return await asyncio.to_thread(self.files.complete, str(p.get("input", "")), p.get("base"), bool(p.get("showHidden")))

    @rpc("files.list")
    def rpc_files_list(self, p):
        return self.files.list(p["path"])

    @rpc("files.read")
    def rpc_files_read(self, p):
        return self.files.read(p["path"])

    @rpc("files.locate")
    def rpc_files_locate(self, p):
        return self.files.locate(p.get("path"), p.get("base"))

    @rpc("files.write")
    def rpc_files_write(self, p):
        return self.files.write(p["path"], p["content"], p["sha256"])

    @rpc("files.create")
    def rpc_files_create(self, p):
        return self.files.create(p["directory"], str(p.get("name", "")), p.get("kind") == "folder")

    @rpc("files.rename")
    def rpc_files_rename(self, p):
        return self.files.rename(p["path"], str(p.get("name", "")))

    @rpc("files.trash")
    def rpc_files_trash(self, p):
        return self.files.trash(p["path"])

    @rpc("files.download.open")
    async def rpc_download_open(self, p):
        return await asyncio.to_thread(self.transfers.open_download, p["path"])

    @rpc("files.download.read")
    def rpc_download_read(self, p):
        chunk = self.transfers.read(p["token"], int(p.get("offset", 0)), p.get("length"))
        return {**chunk, "data": base64.b64encode(chunk["data"]).decode()}

    @rpc("files.download.close")
    def rpc_download_close(self, p):
        self.transfers.release(p["token"])
        return {}

    @rpc("files.upload.begin")
    def rpc_upload_begin(self, p):
        return self.transfers.begin_upload(p["directory"], p["name"], p["size"])

    @rpc("files.upload.write")
    def rpc_upload_write(self, p):
        try:
            data = base64.b64decode(p["data"], validate=True)
        except ValueError as e:
            raise RpcError("업로드 데이터 형식이 올바르지 않습니다.") from e
        return self.transfers.write_upload(p["token"], int(p["offset"]), data)

    @rpc("files.upload.finish")
    def rpc_upload_finish(self, p):
        return self.transfers.finish_upload(p["token"], str(p["sha256"]))

    @rpc("files.upload.cancel")
    def rpc_upload_cancel(self, p):
        self.transfers.cancel_upload(p["token"])
        return {}

    # Sessions

    @rpc("sessions.all")
    async def rpc_sessions_all(self, p):
        result, errors = [], {}
        now = time.monotonic()
        async def load(provider):
            cached = self.list_cache.get(provider)
            if cached and not p.get("refresh") and now - cached[0] < 20:
                return cached[1]
            try:
                if not self.get_agent(provider).available():
                    raise RpcError("에이전트를 찾을 수 없습니다.")
                data = await asyncio.wait_for(self.list_sessions(None, provider), 40)
                self.list_cache[provider] = (now, data)
                return data
            except Exception as e:
                errors[provider] = str(e)
                return cached[1] if cached else {"sessions": []}
        # API profiles have no separate listing; their sessions come from the store below.
        base = [provider for provider, agent in self.agents.items() if not agent.profile]
        for data in await asyncio.gather(*(load(provider) for provider in base)):
            result.extend(data["sessions"])
        # Runtime status changes must not wait for the provider metadata cache.
        by_key = {(x["agent"], x["id"]): x for x in result}
        for row in self.store.sessions():
            agent = self.agents.get(row["agent"])
            if row["status"] == "draft" or agent is None:
                by_key.pop((row["agent"], row["id"]), None)
                continue
            try:
                self.files.directory(row["cwd"])
            except RpcError:
                continue
            if agent.profile:
                by_key.pop((agent.engine, row["id"]), None)
            old = by_key.get((row["agent"], row["id"]), {})
            by_key[(row["agent"], row["id"])] = {**old, **row, "source": "pocket"}
        # Turns other programs on this PC run, and when such a turn last ended (the phone's unread mark).
        # Rows are copied: the agents' rows belong to list_cache.
        keys = {x["id"]: key for key, x in by_key.items()}
        for sid, activity in self.outside.items():
            key = keys.setdefault(sid, (activity["engine"], sid))
            row = by_key.get(key) or {"id": sid, "cwd": activity["cwd"], "title": Path(activity["cwd"]).name,  # Too new for the agent's list.
                                      "agent": activity["engine"], "source": "elsewhere", "updated": time.time()}
            by_key[key] = {**row, "status": activity["status"], "elsewhere": activity["holder"]}
        for sid, when in self.outside_finished.items():
            if key := keys.get(sid):
                by_key[key] = {**by_key[key], "finished": max(by_key[key].get("finished") or 0, when)}
        listed = sorted(by_key.values(), key=lambda x: timestamp(x.get("updated", 0)), reverse=True)
        return {"sessions": self.marked(listed), "errors": errors}

    @rpc("sessions.list")
    async def rpc_sessions_list(self, p):
        cwd = str(self.files.directory(p["cwd"])) if p.get("cwd") else None
        data = await self.list_sessions(cwd, p.get("agent", "claude"))
        return {**data, "sessions": self.marked(data["sessions"])}

    @rpc("sessions.rename")
    def rpc_sessions_rename(self, p):
        title = " ".join(str(p.get("title", "")).split())[:120]
        if not title:
            raise RpcError("대화 이름을 입력해 주세요.")
        self.store.mark(p["id"], title=title)
        if session := self.sessions.get(p["id"]):
            session.title = title
        return {"id": p["id"], "title": title}

    @rpc("sessions.archive")
    def rpc_sessions_archive(self, p):
        archived = bool(p.get("archived", True))
        self.store.mark(p["id"], archived=archived)
        return {"id": p["id"], "archived": archived}

    @rpc("sessions.organize")
    def rpc_sessions_organize(self, p):
        """File a conversation under a named group, under another conversation, or both. Only Pocket ADE's list
        shows this. The phone decides what a move means; the daemon keeps the names tidy and the tree free of loops."""
        sid, change = p["id"], {}
        if "group" in p:
            change["group"] = " ".join(str(p["group"] or "").split())[:60]
        if "parent" in p:
            parent = str(p["parent"] or "")
            marks, x, seen = self.store.marks(), parent, set()
            while x and x not in seen:
                if x == sid:
                    raise RpcError("대화를 자기 자신이나 그 하위 대화 아래로 옮길 수 없어요.")
                seen.add(x)
                x = (marks.get(x) or {}).get("parent")
            change["parent"] = parent
        self.store.mark(sid, **change)
        return {"id": sid, **change}

    @rpc("sessions.groups.rename")
    def rpc_sessions_groups_rename(self, p):
        old, new = str(p.get("from", "")), " ".join(str(p.get("to") or "").split())[:60]
        if not old:
            raise RpcError("바꿀 그룹을 골라 주세요.")
        self.store.rename_group(old, new)
        return {"from": old, "to": new}

    @rpc("sessions.delete")
    async def rpc_sessions_delete(self, p):
        """Remove a conversation from Pocket ADE and Zed's import list. The agent's own transcript stays on disk."""
        sid = p["id"]
        async with self.session_lock:
            session = self.sessions.get(sid)
            if session and (session.busy or any(x["sessionId"] == sid for x in self.permissions.values())):
                raise RpcError("작업 중인 대화는 멈춘 뒤에 지울 수 있어요.")
            self.store.mark(sid, deleted=True)
            # Its sub-conversations move up one level instead of pointing at a conversation nobody can see.
            self.store.reparent(sid, (self.store.marks().get(sid) or {}).get("parent") or "")
            if session:
                agent = self.agents.get(session.agent)
                if session.loaded and agent and agent.ready and agent.supports("close"):
                    with contextlib.suppress(RpcError, asyncio.TimeoutError):
                        await agent.call("session/close", {"sessionId": sid}, timeout=15)
                self.sessions.pop(sid, None)
            if pending := self.notifications.pop(sid, None):
                pending.cancel()
            self.projections.pop(sid, None)
            self.store.forget(sid)
        return {"id": sid}

    @rpc("sessions.new")
    async def rpc_sessions_new(self, p):
        cwd = str(self.files.directory(p["cwd"]))
        provider = p.get("agent", "claude")
        agent = self.get_agent(provider)
        await agent.start()
        result = await agent.call("session/new", {**p.get("nativeParams", {}), "cwd": cwd, "mcpServers": p.get("mcpServers", [])})
        sid = result["sessionId"]
        session = AgentSession(sid, cwd, p.get("title") or "새 작업", agent=provider, modes=result.get("modes", {}), native=result, restoring=True)
        self.sessions[sid] = session
        if sid in self.early_commands:
            self.agent_update({"sessionId": sid, "update": self.early_commands.pop(sid)})
        await self.apply_defaults(session, agent)
        session.restoring = False
        self.remember(session)
        self.status(session, "draft" if p.get("draft") else "idle")
        self.list_cache.pop(provider, None)
        return self.conversation_view(session) if p.get("view") == "turns" else self.session_view(session)

    @rpc("sessions.open")
    async def rpc_sessions_open(self, p):
        cwd = str(self.files.directory(p["cwd"]))
        result = await self.open_session(p["id"], cwd, p.get("title") or "이어가는 작업", p.get("agent", "claude"))
        return self.conversation_view(self.sessions[p["id"]]) if p.get("view") == "turns" else result

    @rpc("sessions.get")
    def rpc_sessions_get(self, p):
        session = self.session(p["id"])
        return self.conversation_view(session, p) if p.get("view") == "turns" else self.session_view(session, int(p.get("after", 0)))

    @rpc("sessions.activity")
    def rpc_sessions_activity(self, p):
        result = self.projection(p["id"]).activity(int(p["turnId"]))
        result["activity"] = activity_list(result["activity"], bool(p.get("lazy")))
        return result

    @rpc("sessions.activityItem")
    def rpc_sessions_activity_item(self, p):
        """One thread item's text, for a phone that loaded the thread lazily and opened this item."""
        items = self.projection(p["id"]).activity(int(p["turnId"]))["activity"]
        item = next((x for x in items if x["id"] == p["itemId"] and x["kind"] == p.get("kind", x["kind"])), None)
        if item is None:
            raise RpcError("작업 기록 항목을 찾을 수 없습니다.")
        return {"id": item["id"], "kind": item["kind"], "text": activity_text(item)}

    @rpc("sessions.steps")
    def rpc_sessions_steps(self, p):
        """Step labels only, for the phone's status toast. Tool input and output stay in sessions.activity."""
        return self.projection(p["id"]).steps(int(p["turnId"]))

    @rpc("sessions.configure")
    async def rpc_sessions_configure(self, p):
        session = self.session(p["id"])
        await self.ensure_loaded(session)
        return await self.set_config(session, p["configId"], p["value"])

    @rpc("sessions.handoff.prepare")
    async def rpc_handoff_prepare(self, p):
        """Ask the current agent for a handoff as an ordinary, visible turn.

        Permissions and cancellation use the same path as every other prompt. The
        source conversation is kept; no new conversation runs until the user reviews it.
        """
        session = self.session(p["id"])
        if not self.projection(session.id).turns:
            raise RpcError("먼저 이어갈 대화가 있어야 해요.")
        return await self.rpc_sessions_prompt({"id": session.id, "text": HANDOFF_REQUEST, "origin": "handoff"})

    @rpc("sessions.handoff.start")
    async def rpc_handoff_start(self, p):
        source = self.session(p["id"])
        if source.busy:
            raise RpcError("현재 작업이 끝난 뒤에 새 세션으로 이어갈 수 있어요.", -32009)
        turn_id = int(p.get("turnId", 0))
        projection = self.projection(source.id)
        turn = next((t for t in projection.turns if t["id"] == turn_id), None)
        event = self.store.db.execute("SELECT kind,payload FROM events WHERE session=? AND id=?", (source.id, turn_id)).fetchone()
        if (not turn or not turn["complete"] or turn.get("error") or turn.get("stopReason") != "end_turn" or not turn["answer"].strip()
                or not event or event["kind"] != "submitted" or json.loads(event["payload"]).get("origin") != "handoff"):
            raise RpcError("완료된 인계문을 먼저 준비해 주세요.")
        text = p.get("text")
        if not isinstance(text, str) or not text.strip() or len(text) > 200000:
            raise RpcError("인계문은 1~200,000자로 입력해 주세요.")
        settings = [(c["id"], c["currentValue"]) for c in config_options(source.native)]
        # All inputs and the source are checked before creating a fresh native session.
        result = await self.rpc_sessions_new({"cwd": source.cwd, "agent": source.agent, "draft": True,
                                              "view": "turns", "title": source.title[:100] + " · 이어가기"})
        target = self.session(result["id"])
        # A continuation files itself next to earlier ones, under the first conversation of the chain.
        mark = self.store.marks().get(source.id) or {}
        self.store.mark(target.id, group=mark.get("grp") or "", parent=mark.get("parent") or source.id)
        for config_id, value in settings:
            available = next((c for c in config_options(target.native) if c["id"] == config_id), None)
            if available and available.get("currentValue") != value:
                await self.set_config(target, config_id, value)
        await self.rpc_sessions_prompt({"id": target.id, "text": text.strip()})
        return self.conversation_view(target)

    @rpc("sessions.prompt")
    async def rpc_sessions_prompt(self, p):
        session = self.sessions.get(p["id"])
        if not session:
            raise RpcError("먼저 대화를 열어 주세요.")
        def ensure_free():
            if session.task and not session.task.done():
                raise RpcError("AI가 작업 중입니다. 완료를 기다리거나 중지해 주세요.", -32009)
        ensure_free()
        files = self.attachment_files(p.get("attachments") or [])
        text = str(p.get("text", "")).strip() or ("첨부한 파일을 확인해 주세요." if files else "")
        if not text or len(text) > 200000:
            raise RpcError("메시지는 1~200,000자로 입력해 주세요.")
        await self.ensure_loaded(session)
        ensure_free()  # Another prompt may have started while the conversation reloaded.
        content = p.get("content") or (self.attachment_content(session, text, files) if files else None)
        if session.title in {"새 작업", "이어가는 작업"}:
            session.title = text[:60]
        # ACP usually echoes the user message. Keep one canonical local submission event.
        session.origin = p.get("origin", "mobile")
        submitted = {"text": text, "origin": session.origin}
        if files:
            submitted["attachments"] = [{"name": f["name"], "path": str(f["path"])} for f in files]
        event = self.record(session.id, "submitted", submitted)
        self.status(session, "running")
        session.task = asyncio.create_task(self.prompt(session, text, content))
        return {"accepted": True, "turnId": event["id"]}

    def attachment_files(self, items) -> list[dict]:
        if not isinstance(items, list) or len(items) > MAX_ATTACHMENTS:
            raise RpcError(f"첨부는 한 번에 {MAX_ATTACHMENTS}개까지 보낼 수 있어요.")
        files = []
        for item in items:
            path = self.files.check(item.get("path") if isinstance(item, dict) else item)
            if not path.is_file():
                raise RpcError(f"첨부 파일을 찾을 수 없습니다: {path.name}")
            mime = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
            files.append({"path": path, "name": path.name, "mime": mime, "size": path.stat().st_size})
        return files

    def attachment_content(self, session: AgentSession, text: str, files: list[dict]) -> list[dict]:
        """The message plus a link per file, so the agent can open it with its own tools. Photos the
        agent accepts are also sent inline, so the model sees them without a tool call."""
        images = self.get_agent(session.agent).accepts_images
        budget = MAX_INLINE_IMAGES
        content = [{"type": "text", "text": text}]
        for f in files:
            uri = f["path"].as_uri()
            if images and f["mime"] in INLINE_IMAGE_TYPES and f["size"] <= min(MAX_INLINE_IMAGE, budget):
                budget -= f["size"]
                content.append({"type": "image", "mimeType": f["mime"], "uri": uri,
                                "data": base64.b64encode(f["path"].read_bytes()).decode()})
            content.append({"type": "resource_link", "uri": uri, "name": f["name"], "mimeType": f["mime"], "size": f["size"]})
        return content

    @rpc("attachments.folder")
    def rpc_attachments_folder(self, p):
        """Where phone files for a conversation go: an ignored folder inside its project, which the agent may read."""
        folder = self.files.directory(p["cwd"]) / ATTACHMENTS_DIR
        if folder.is_symlink():
            raise RpcError("첨부 폴더가 링크입니다. 확인해 주세요.")
        folder.mkdir(mode=0o700, exist_ok=True)
        folder = self.files.directory(str(folder))
        # O_EXCL never follows a link: a repository's `.gitignore -> ~/.ssh/config` must not create that file.
        with contextlib.suppress(FileExistsError):
            fd = os.open(folder / ".gitignore", os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o644)
            with os.fdopen(fd, "w") as f:
                f.write("# Pocket ADE: files attached from the phone. Not part of the project.\n*\n")
        return {"path": str(folder)}

    @rpc("sessions.cancel")
    async def rpc_sessions_cancel(self, p):
        sid = p["id"]
        if sid not in self.sessions:
            raise RpcError("대화를 찾을 수 없습니다.")
        if not self.sessions[sid].loaded:
            return {"accepted": True}  # Released while idle: nothing runs.
        for permission in self.permissions.values():
            if permission["sessionId"] == sid and not permission["future"].done():
                permission["future"].set_result(None)
        await self.get_agent(self.sessions[sid].agent).send({"jsonrpc": "2.0", "method": "session/cancel", "params": {"sessionId": sid}})
        return {"accepted": True}

    @rpc("permissions.resolve")
    def rpc_permissions_resolve(self, p):
        permission = self.permissions.get(p["id"])
        if not permission or permission["future"].done():
            raise RpcError("이미 처리된 승인 요청입니다.")
        option = p.get("optionId")
        if permission.get("type") == "question":
            # An older app's single decline button on a question card.
            if option is not None:
                raise RpcError("질문에는 답변 화면에서 답해 주세요.")
            permission["future"].set_result({"action": "decline"})
            return {"accepted": True}
        if option is not None and option not in {x["optionId"] for x in permission["options"]}:
            raise RpcError("유효하지 않은 승인 선택입니다.")
        permission["future"].set_result(option)
        return {"accepted": True}

    @rpc("questions.answer")
    def rpc_questions_answer(self, p):
        question = self.permissions.get(p.get("id"))
        if not question or question.get("type") != "question" or question["future"].done():
            raise RpcError("이미 처리된 질문입니다.")
        action = p.get("action", "accept")
        if action not in {"accept", "decline", "cancel"}:
            raise RpcError("유효하지 않은 답변입니다.")
        if action != "accept":
            question["future"].set_result({"action": action})
            return {"accepted": True}
        try:
            content = question_answer(question["fields"], p.get("content") or {})
        except ValueError as e:
            raise RpcError(str(e)) from e
        question["future"].set_result({"action": "accept", "content": content})
        return {"accepted": True}

    @rpc("zed.request")
    async def rpc_zed_request(self, p):
        return await self.zed_request(p["agent"], p["method"], p.get("params", {}))

    @rpc("zed.replay")
    def rpc_zed_replay(self, p):
        rows, size = [], 0
        for event in self.store.events(p["id"], int(p.get("after", 0))):
            size += len(json.dumps(event, ensure_ascii=False))
            if rows and (size > 750000 or len(rows) >= 100):
                break
            rows.append(event)
        return {"events": rows, "cursor": rows[-1]["id"] if rows else p.get("after", 0)}

    # API model profiles

    @rpc("profiles.list")
    def rpc_profiles_list(self, p):
        return {"profiles": [Profiles.public(x) for x in self.profiles.items]}

    @rpc("profiles.save")
    async def rpc_profiles_save(self, p):
        old = self.agents.get(p.get("id") or "")
        if old and any(s.task and not s.task.done() for s in self.sessions.values() if s.agent == old.provider):
            raise RpcError("이 API 모델로 작업 중입니다. 완료된 뒤 수정해 주세요.")
        profile = self.profiles.save(p)
        if old:
            await old.close()  # Restart with the new endpoint; open sessions reload on next use.
        self.agents[profile["id"]] = ACP(self, provider=profile["id"], engine=profile["engine"], profile=profile)
        return Profiles.public(profile)

    @rpc("profiles.delete")
    async def rpc_profiles_delete(self, p):
        agent = self.get_agent(p["id"])
        if not agent.profile:
            raise RpcError("기본 에이전트는 삭제할 수 없습니다.")
        if any(s.task and not s.task.done() for s in self.sessions.values() if s.agent == agent.provider):
            raise RpcError("이 API 모델로 작업 중입니다. 완료된 뒤 삭제해 주세요.")
        await agent.close()
        self.profiles.delete(agent.provider)
        del self.agents[agent.provider]
        # Saved conversations stay reachable through the engine that stores them.
        self.store.reassign(agent.provider, agent.engine)
        for session in [s for s in self.sessions.values() if s.agent == agent.provider]:
            self.sessions.pop(session.id, None)
        self.list_cache.clear()
        return {}

    # Slash commands: what the conversation's agent offers. Pocket's own commands live in the app.

    @rpc("sessions.commands")
    def rpc_sessions_commands(self, p):
        session = self.session(p["id"])
        if not session.commands:  # Reopened before the agent sent its list again.
            session.commands = command_list(self.store.latest(session.id, "available_commands_update"))
        engine = self.get_agent(session.agent).engine
        skills = skill_names(engine, Path(session.cwd)) if engine in {"claude", "codex"} else set()
        commands = []
        for c in session.commands:
            hint = c.get("input", {}).get("hint") if isinstance(c.get("input"), dict) else ""
            commands.append({"name": c["name"], "description": " ".join(str(c.get("description") or "").split())[:500],
                             "hint": str(hint or ""), "skill": c["name"].startswith("$") or c["name"] in skills})
        return {"version": session.commands_version, "engine": engine, "commands": commands}

    # Accounts: the agent's own sign-in, shown and changed from the phone (`/auth`).

    @rpc("accounts.save")
    def rpc_accounts_save(self, p):
        account = self.accounts.save(p)
        if account["id"] not in self.agents:
            self.agents[account["id"]] = ACP(self, provider=account["id"], engine=account["engine"], account=account)
        return dict(account)

    @rpc("accounts.delete")
    async def rpc_accounts_delete(self, p):
        account = self.accounts.get(p["id"])
        provider = account["id"]
        if self.signing_in(provider):
            raise RpcError("로그인 중인 프로필은 삭제할 수 없습니다. 로그인 터미널을 먼저 닫아 주세요.")
        if any(s.agent == provider and s.busy for s in self.sessions.values()):
            raise RpcError("이 프로필로 작업 중입니다. 완료된 뒤 삭제해 주세요.")
        if any(s["agent"] == provider and s["status"] != "draft" for s in self.store.sessions()):
            raise RpcError("이 프로필의 대화를 먼저 삭제해 주세요. 대화를 다른 사람의 계정으로 넘기지 않습니다.")
        await self.get_agent(provider).close()
        for row in self.store.sessions():
            if row["agent"] == provider:
                self.store.forget(row["id"])
                self.sessions.pop(row["id"], None)
        self.accounts.delete(provider)
        del self.agents[provider]
        self.list_cache.pop(provider, None)
        return {}

    def login_methods(self, agent: ACP) -> list[dict]:
        if agent.engine == "codex":
            return [{"id": "device", "name": "ChatGPT 기기 코드", "description": "휴대폰에서 주소를 열고 코드를 입력해 로그인합니다."}] if codex_cli() else []
        return [{"id": str(m.get("id")), "name": str(m.get("name") or m.get("id")), "description": str(m.get("description") or "").strip()}
                for m in agent.initialization.get("authMethods") or []
                if isinstance(m, dict) and isinstance((m.get("_meta") or {}).get("terminal-auth"), dict)]

    def login_command(self, agent: ACP, method: str) -> list[str]:
        if agent.engine == "codex" and method == "device" and (cli := codex_cli()):
            return [*cli, "login", "--device-auth"]
        for m in agent.initialization.get("authMethods") or []:
            meta = (m.get("_meta") or {}).get("terminal-auth") if isinstance(m, dict) else None
            if m.get("id") == method and isinstance(meta, dict) and meta.get("command"):
                return [str(meta["command"]), *map(str, meta.get("args") or [])]
        raise RpcError("이 로그인 방법을 찾을 수 없습니다.")

    async def auth_info(self, provider: str, include_usage=False) -> dict:
        agent = self.get_agent(provider)
        info = {"id": provider, "name": agent.name, "engine": agent.engine, "state": "unknown", "accounts": [], "methods": [], "logout": False,
                "isolated": bool(agent.account), "usage": {"state": "unavailable", "windows": [], "message": "이 에이전트는 사용량을 제공하지 않아요."}}
        try:
            if self.signing_in(provider):
                info["state"] = "signing_in"
                return info
            await asyncio.wait_for(agent.start(), 60)
            caps = agent.capabilities.get("auth") or {}
            info["methods"] = self.login_methods(agent)
            info["logout"] = "logout" in caps or (agent.engine == "codex" and codex_cli() is not None)
            if "status" in caps:
                result = await agent.call("auth/status", {}, timeout=20)
                info["state"] = str(result.get("state") or "unknown")
                accounts = [a for a in result.get("accounts") or [] if isinstance(a, dict)]
                active = [a for a in accounts if a.get("active") is True]
                info["accounts"] = [account_view(a) for a in active or accounts]
            elif agent.engine == "codex" and (cli := codex_cli()):
                info.update(await codex_account(cli, agent.environment()))
            if include_usage and info["state"] == "authenticated" and agent.engine == "claude" and not agent.profile:
                info["usage"] = await asyncio.to_thread(self.quota.read, agent.environment())
        except Exception:
            info["error"] = "계정 상태를 확인하지 못했어요. 잠시 뒤 새로고침해 주세요."
        return info

    @rpc("auth.status")
    async def rpc_auth_status(self, p):
        providers = [x for x, a in self.agents.items() if not a.profile and a.available()]
        if p.get("agent"):
            agent = self.get_agent(p["agent"])
            if agent.profile:
                raise RpcError("API 모델은 구독 계정 상태를 제공하지 않습니다.")
            providers = [agent.provider]
        return {"agents": list(await asyncio.gather(*(self.auth_info(x, bool(p.get("includeUsage"))) for x in providers)))}

    @rpc("auth.login")
    async def rpc_auth_login(self, p):
        """Run the agent's own login in a Pocket terminal; the phone opens it to follow the URL or code."""
        agent = self.get_agent(p["agent"])
        if self.signing_in(agent.provider):
            raise RpcError("이 프로필의 로그인이 진행 중입니다. 열린 로그인 터미널에서 계속해 주세요.")
        if agent.profile:
            raise RpcError("API 모델은 키로 연결합니다. 모델 선택의 API 모델에서 바꿔 주세요.")
        if any(s.agent == agent.provider and s.busy for s in self.sessions.values()):
            raise RpcError("이 프로필로 작업 중입니다. 완료된 뒤 로그인해 주세요.")
        await agent.start()
        command = self.login_command(agent, str(p.get("method", "")))
        await agent.close()  # The next status/session must read the newly signed-in identity.
        cwd = str(self.files.directory(p["cwd"])) if p.get("cwd") else str(self.files.roots[0])
        terminal = await self.terminals.create(cwd, command=[sys.executable, "-I", "-S", "-c", CLAIM_TTY, *command],
                                               env=agent.environment(), name=f"{agent.name} 로그인")
        self.login_terminals[agent.provider] = terminal["id"]
        return terminal

    @rpc("auth.logout")
    async def rpc_auth_logout(self, p):
        agent = self.get_agent(p["agent"])
        if agent.profile:
            raise RpcError("API 모델은 모델 선택의 API 모델에서 관리해 주세요.")
        if any(s.busy for s in self.sessions.values() if s.agent == agent.provider):
            raise RpcError("이 에이전트가 작업 중입니다. 끝난 뒤 로그아웃해 주세요.")
        await agent.start()
        if "logout" in (agent.capabilities.get("auth") or {}):
            await agent.call("auth/logout", {}, timeout=30)
        elif agent.engine == "codex" and (cli := codex_cli()):
            code, out, _ = await run_quick([*cli, "logout"], 30, "응답 시간이 초과됐습니다.", env=agent.environment(),
                                           stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT)
            if code:
                raise RpcError(out.decode(errors="replace").strip() or "Codex에서 로그아웃하지 못했습니다.")
        else:
            raise RpcError("이 에이전트는 Pocket에서 로그아웃할 수 없어요.")
        return await self.auth_info(agent.provider)

    # Skills and harness: what each agent loads, switches, and uv-style manifests (server/harness.py).

    def harness_project(self, p) -> Path | None:
        if p.get("scope") == "global":
            return None
        if not p.get("cwd"):
            raise RpcError("프로젝트 폴더를 선택해 주세요.")
        return find_project(self.files.directory(p["cwd"]), self.files.allowed)

    async def harness_change(self, fn, *args):
        async with self.harness_lock:  # Sync and switches rewrite the same files; one at a time.
            return await asyncio.to_thread(fn, *args)

    @rpc("harness.inventory")
    async def rpc_harness_inventory(self, p):
        project = find_project(self.files.directory(p["cwd"]), self.files.allowed) if p.get("cwd") else None
        return await asyncio.to_thread(self.harness.inventory, project)

    @rpc("harness.read")
    async def rpc_harness_read(self, p):
        project = find_project(self.files.directory(p["cwd"]), self.files.allowed) if p.get("cwd") else None
        return await asyncio.to_thread(self.harness.read, str(p.get("path", "")), project)

    @rpc("harness.switch")
    async def rpc_harness_switch(self, p):
        project = self.harness_project(p)
        if p.get("kind") == "plugin":
            return await self.harness_change(self.harness.switch_plugin, project, str(p["name"]), p.get("value") == "on")
        return await self.harness_change(self.harness.switch, project, str(p["name"]), str(p.get("agent", "")), str(p.get("value", "")))

    @rpc("harness.add")
    async def rpc_harness_add(self, p):
        project, agents = self.harness_project(p), p.get("agents")
        return await self.harness_change(self.harness.add, project, str(p.get("source", "")), str(p.get("subdir") or ""),
                                         str(p.get("rev") or ""), agents if isinstance(agents, list) else None, self.files.allowed)

    @rpc("harness.remove")
    async def rpc_harness_remove(self, p):
        return await self.harness_change(self.harness.remove, self.harness_project(p), str(p.get("name", "")))

    @rpc("harness.install")
    async def rpc_harness_install(self, p):
        return await self.harness_change(self.harness.install, self.harness_project(p), str(p.get("name", "")), str(p.get("agent", "")), bool(p.get("installed")))

    @rpc("harness.sync")
    async def rpc_harness_sync(self, p):
        return await self.harness_change(self.harness.sync, self.harness_project(p), bool(p.get("upgrade")))

    @rpc("harness.mode")
    async def rpc_harness_mode(self, p):
        project = self.harness_project(p)
        if project is None:
            raise RpcError("프로젝트에서만 바꿀 수 있어요.")
        return await self.harness_change(self.harness.mode, project, str(p.get("globalSkills", "")))

    # Git

    @rpc("git.files")
    async def rpc_git_files(self, p):
        cwd = str(self.files.directory(p["cwd"]))
        repo_root = Path((await self.git(cwd, "rev-parse", "--show-toplevel")).strip())
        raw = await self.git(cwd, "status", "--porcelain=v1", "-z", "--untracked-files=all", "--", ".")
        branch = (await self.git(cwd, "branch", "--show-current")).strip()
        try:
            stat = await self.git(cwd, "diff", "--no-ext-diff", "--numstat", "-z", "--no-renames", "HEAD", "--", ".")
        except RpcError:
            stat = ""
        counts = {}
        for chunk in stat.split("\0"):
            values = chunk.split("\t", 2)
            if len(values) == 3:
                counts[values[2]] = values[:2]
        entries, chunks, i = [], raw.split("\0"), 0
        while i < len(chunks):
            chunk = chunks[i]
            i += 1
            if len(chunk) < 4:
                continue
            status, name = chunk[:2], chunk[3:]
            if "R" in status or "C" in status:
                i += 1  # porcelain -z puts the original name in the next field.
            path = str((repo_root / name).resolve())
            try:
                self.files.check(path, exists=False)
            except RpcError:
                continue
            values = counts.get(name, ["0", "0"])
            entries.append({"path": path, "name": name, "status": status,
                            "added": values[0], "deleted": values[1], "directory": Path(path).is_dir()})
        return {"branch": branch, "files": entries}

    @rpc("git.file")
    async def rpc_git_file(self, p):
        cwd = str(self.files.directory(p["cwd"]))
        path = self.files.check(p["path"], exists=False)
        if not path.is_relative_to(Path(cwd)):
            raise RpcError("현재 폴더의 파일을 선택해 주세요.")
        relative = str(path.relative_to(Path(cwd)))
        try:
            diff = await self.git(cwd, "--literal-pathspecs", "diff", "--no-ext-diff", "--no-color", "HEAD", "--", relative)
        except RpcError:  # An unborn branch has no HEAD yet.
            diff = await self.git(cwd, "--literal-pathspecs", "diff", "--no-ext-diff", "--no-color", "--", relative)
        if not diff and path.is_file():
            with contextlib.suppress(RpcError):
                return {"path": str(path), "kind": "content", "content": self.files.read(str(path))["content"]}
        return {"path": str(path), "kind": "diff", "content": diff[:1000000], "truncated": len(diff) > 1000000}

    # Terminals

    @rpc("terminals.list")
    def rpc_terminals_list(self, p):
        return {"terminals": [self.terminals.describe(t) for t in self.terminals.items.values()
                              if t["owner"] == "user" and (not p.get("cwd") or t["cwd"] == p["cwd"])]}

    @rpc("terminals.create")
    async def rpc_terminals_create(self, p):
        return await self.terminals.create(str(self.files.directory(p["cwd"])), cols=p.get("cols", 80), rows=p.get("rows", 24))

    @rpc("terminals.read")
    def rpc_terminals_read(self, p):
        return self.terminals.output(p["id"], int(p.get("after", 0)))

    @rpc("terminals.write")
    def rpc_terminals_write(self, p):
        self.terminals.write(p["id"], p["data"])
        return {}

    @rpc("terminals.resize")
    def rpc_terminals_resize(self, p):
        self.terminals.resize(p["id"], int(p["cols"]), int(p["rows"]))
        return {}

    @rpc("terminals.close")
    def rpc_terminals_close(self, p):
        self.terminals.release(p["id"])
        return {}

    @rpc("terminals.rename")
    def rpc_terminals_rename(self, p):
        name = str(p.get("name", "")).strip()[:80]
        if not name:
            raise RpcError("터미널 이름을 입력해 주세요.")
        self.terminals.get(p["id"])["name"] = name
        return {}

    # === Transport ======================================================================

    async def handle(self, reader, writer):
        self.clients.add(writer)
        tasks = set()

        async def request(message):
            rid = message.get("id")
            try:
                if message.get("jsonrpc") != "2.0" or not isinstance(message.get("params", {}), dict):
                    raise RpcError("잘못된 요청 형식입니다.", -32600)
                if message["method"] == "client.watch":
                    self.client_options[writer] = {**message.get("params", {}), "compact": True}
                    result = {}
                else:
                    result = await self.dispatch(message["method"], message.get("params", {}))
                response = {"jsonrpc": "2.0", "id": rid, "result": result}
            except Exception as e:
                response = {"jsonrpc": "2.0", "id": rid, "error": {
                    "code": getattr(e, "code", -32000), "message": str(e)}}
            if not writer.is_closing():
                writer.write(json_line(response))
                with contextlib.suppress(ConnectionError):
                    await writer.drain()

        try:
            while line := await reader.readline():
                try:
                    message = json.loads(line)
                    if not isinstance(message, dict):
                        raise ValueError()
                except ValueError:
                    writer.write(json_line({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "Invalid JSON"}}))
                    continue
                if len(tasks) >= 64:
                    raise RpcError("동시 요청이 너무 많습니다.")
                task = asyncio.create_task(request(message))
                tasks.add(task)
                task.add_done_callback(tasks.discard)
        except (ConnectionError, ValueError, RpcError):
            pass
        finally:
            self.clients.discard(writer)
            self.client_options.pop(writer, None)
            # A half-closed stdio bridge may still be waiting for replies to its final requests.
            if tasks:
                await asyncio.gather(*tasks, return_exceptions=True)
            writer.close()
            with contextlib.suppress(ConnectionError):
                await writer.wait_closed()

    def start(self):
        self.release_task = asyncio.create_task(self.release_loop())
        self.outside_task = asyncio.create_task(self.outside_loop())

    async def close(self):
        for task in (self.release_task, self.outside_task):
            if task:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
        for handle in self.notifications.values():
            handle.cancel()
        self.notifications.clear()
        for writer in self.clients.copy():
            writer.close()
        for agent in self.agents.values():
            await agent.close()
        tasks = [s.task for s in self.sessions.values() if s.task and not s.task.done()]
        if tasks:
            done, pending = await asyncio.wait(tasks, timeout=3)
            for task in pending:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
        await self.terminals.close()
        self.transfers.close()
        self.store.db.close()


async def run_daemon(state: Path, roots: list[Path]):
    state.mkdir(parents=True, exist_ok=True, mode=0o700)
    os.chmod(state, 0o700)
    lock = (state / "daemon.lock").open("a+")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        return
    lock.seek(0)
    lock.truncate()
    lock.write(str(os.getpid()))
    lock.flush()
    sock = state / "daemon.sock"
    sock.unlink(missing_ok=True)
    app = App(state, roots)
    try:
        await restore(app)
    except BaseException:
        await app.close()
        lock.close()
        raise
    app.start()
    server = await asyncio.start_unix_server(app.handle, path=str(sock), limit=MAX_LINE)
    os.chmod(sock, 0o600)
    stop = asyncio.Event()
    for sig in (signal.SIGTERM, signal.SIGINT):
        asyncio.get_running_loop().add_signal_handler(sig, stop.set)
    try:
        await stop.wait()
    finally:
        server.close()
        close_clients = getattr(server, "close_clients", None)
        if close_clients:
            close_clients()
        await app.close()
        await server.wait_closed()
        sock.unlink(missing_ok=True)
        lock.close()


def load_config(state: Path) -> list[Path]:
    config = state / "config.json"
    if config.exists():
        return [Path(p) for p in json.loads(config.read_text())["roots"]]
    return [Path.home() / "workspace"]


async def bridge(state: Path):
    state.mkdir(parents=True, exist_ok=True, mode=0o700)
    connection = await connect_daemon(state, SERVER_FILE, 40, {**os.environ, "PYTHONUNBUFFERED": "1"})
    if not connection:
        raise SystemExit("PC 서비스를 시작할 수 없습니다. daemon.log를 확인해 주세요.")
    reader, writer = connection
    # Use event-loop pipe transports; cancelling never leaves a blocking stdin thread behind.
    stdin = asyncio.StreamReader(limit=MAX_LINE)
    await asyncio.get_running_loop().connect_read_pipe(lambda: asyncio.StreamReaderProtocol(stdin), sys.stdin.buffer)

    async def incoming():
        while data := await stdin.read(65536):
            writer.write(data)
            await writer.drain()
        if writer.can_write_eof():
            writer.write_eof()
            await writer.drain()

    async def outgoing():
        while data := await reader.read(65536):
            sys.stdout.buffer.write(data)
            sys.stdout.buffer.flush()

    tasks = [asyncio.create_task(incoming()), asyncio.create_task(outgoing())]
    try:
        done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        if tasks[0] in done and not tasks[0].cancelled() and tasks[0].exception() is None:
            await tasks[1]
    finally:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        writer.close()
        await writer.wait_closed()


# The phone may tunnel to the PC's own localhost (dev-server previews) and nowhere else; no PTY.
# `port-forwarding` also lets the key open remote (-R) listeners. That grants nothing the bridge's terminals don't.
KEY_OPTIONS = 'restrict,port-forwarding,permitopen="localhost:*"'


def bridge_command(state: Path) -> str:
    """The forced command of the phone key."""
    return shlex.join([sys.executable, str(SERVER_FILE), "bridge", "--state-dir", str(state)])


DEVICE_NAME = re.compile(r"[a-z0-9][a-z0-9-]{0,31}")


def device_files(state: Path, device: str) -> tuple[Path, Path]:
    """The SSH identity and pairing file of one paired device. Each device has its own key, so one can be revoked
    alone; the phone keeps the names it always had."""
    if not DEVICE_NAME.fullmatch(device):
        raise SystemExit("--device는 영문 소문자·숫자·하이픈으로 된 이름이어야 합니다 (예: laptop).")
    return state / f"{device}_ed25519", state / f"{device}-pairing.json"


def authorize(sshdir: Path, public: str, command: str):
    """Add the phone key, or bring an existing entry for it up to the current options (its command stays)."""
    escaped = command.replace("\\", "\\\\").replace('"', '\\"')
    entry = f'{KEY_OPTIONS},command="{escaped}" {public}'
    sshdir.mkdir(mode=0o700, exist_ok=True)
    authorized = sshdir / "authorized_keys"
    existing = authorized.read_text() if authorized.exists() else ""
    blob = public.split()[1]
    lines = existing.splitlines()
    if any(blob in line for line in lines):
        mark = 'command="'
        updated = [(KEY_OPTIONS + "," + line[line.index(mark):] if mark in line else entry)
                   if blob in line else line for line in lines]
        if updated == lines:
            return
        authorized.write_text("\n".join(updated) + "\n")
    else:
        with authorized.open("a") as f:
            if existing and not existing.endswith("\n"):
                f.write("\n")
            f.write(entry + "\n")
    authorized.chmod(0o600)


def pair(state: Path, host: str, user: str, port: int, roots: list[Path], device: str = "phone"):
    """Generate a restricted SSH identity for [device]. The private pairing file never enters the repo."""
    import getpass
    identity, target = device_files(state, device)
    state.mkdir(parents=True, exist_ok=True, mode=0o700)
    (state / "config.json").write_text(json.dumps({"roots": [str(p.expanduser().resolve(strict=True)) for p in roots]}))
    if not identity.exists():
        subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", f"pocket-ade-{device}", "-f", str(identity)], check=True)
    command = bridge_command(state)
    public = identity.with_suffix(".pub").read_text().strip()
    authorize(Path.home() / ".ssh", public, command)
    host_keys = {}
    for path in Path("/etc/ssh").glob("ssh_host_*_key.pub"):
        parts = path.read_text().split()
        if len(parts) >= 2:
            host_keys[parts[0]] = "SHA256:" + base64.b64encode(hashlib.sha256(base64.b64decode(parts[1])).digest()).decode().rstrip("=")
    if not host_keys:
        raise SystemExit("SSH 서버 호스트 키를 찾지 못했습니다.")
    payload = {"version": 1, "name": socket.gethostname(), "host": host, "port": port,
               "username": user or getpass.getuser(), "privateKey": identity.read_text(),
               "hostFingerprints": list(host_keys.values()), "command": command}
    target.write_text(json.dumps(payload, ensure_ascii=False, indent=2))
    target.chmod(0o600)
    where = "S25" if device == "phone" else f"{device} 기기"
    print(f"연결 파일: {target}\n이 파일을 {where}로 옮겨 Pocket ADE의 ‘PC 연결 파일 가져오기’에서 선택하세요.")
    print("SSH 키가 포함된 개인 파일입니다. 가져온 뒤에는 옮길 때 쓴 사본을 삭제하세요.")
    if device != "phone":
        print(f"이 기기만 해제하려면: python3 server/pocket_ade.py revoke --device {device}")


def revoke(state: Path, device: str, sshdir: Path):
    """Remove one device's key from authorized_keys and its files. Other devices stay paired."""
    identity, pairing = device_files(state, device)
    public = identity.with_suffix(".pub")
    authorized = sshdir / "authorized_keys"
    if public.exists() and authorized.exists():
        blob = public.read_text().split()[1]
        lines = authorized.read_text().splitlines(keepends=True)
        authorized.write_text("".join(line for line in lines if blob not in line))
    for path in [identity, public, pairing]:
        path.unlink(missing_ok=True)


def available_agents() -> list[str]:
    return [provider for provider in ("codex", "claude", "antigravity") if available(provider)]


def refresh_zed(state: Path, settings: Path | None = None):
    """After an upgrade, keep Zed's existing 'Pocket · …' entries current (and add newly installed
    agents). Users who never ran setup-zed are left alone."""
    settings = settings or Path.home() / ".config/zed/settings.json"
    try:
        if '"Pocket · ' not in settings.read_text():
            return []
        names = install_zed(state, SERVER_FILE, available_agents(), settings)
    except (OSError, ValueError) as e:
        print(f"Zed 설정은 바꾸지 않았습니다: {e}")
        return []
    print("Zed 공유 에이전트 확인: " + ", ".join(names))
    return names


def main():
    if sys.argv[1:2] == ["harness"]:
        os.umask(0o077)
        raise SystemExit(harness_cli(sys.argv[2:], DEFAULT_STATE))
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["daemon", "bridge", "pair", "tunnels", "revoke", "stop", "upgrade", "zed-proxy", "setup-zed"])
    parser.add_argument("--state-dir", type=Path, default=DEFAULT_STATE)
    parser.add_argument("--root", action="append", type=Path)
    parser.add_argument("--host", default="")
    parser.add_argument("--user", default="")
    parser.add_argument("--port", type=int, default=22)
    parser.add_argument("--agent", choices=["codex", "claude", "antigravity"], default="codex")
    parser.add_argument("--device", default="phone", help="pair, revoke, tunnels: which device's key (phone, laptop, …)")
    args = parser.parse_args()
    os.umask(0o077)
    state = args.state_dir.expanduser().resolve()
    roots = args.root or load_config(state)
    if args.action == "upgrade":
        failure = state / "upgrade-error.txt"
        stamp = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
        try:
            result = asyncio.run(upgrade(state, SERVER_FILE))
        except Exception as e:
            # An upgrade started from the phone reads this to explain why nothing changed.
            failure.write_text(str(e) or type(e).__name__)
            raise SystemExit(f"[{stamp}] {disk_version()} 업데이트 중단: {e or type(e).__name__}")
        failure.unlink(missing_ok=True)
        print(f"[{stamp}] PC 서비스 {disk_version()} 갱신 완료 · 유휴 셸 {result['restored']}개의 경로와 출력 기록 복원")
        for line in result.get("moved", []):
            print(f"  작업 폴더 밖이라 시작 폴더에서 다시 연 터미널 · {line}")
        refresh_zed(state)
    elif args.action == "zed-proxy":
        asyncio.run(run_proxy(state, args.agent, SERVER_FILE))
    elif args.action == "setup-zed":
        print("Zed 공유 에이전트 등록: " + ", ".join(install_zed(state, SERVER_FILE, available_agents())))
    elif args.action == "stop":
        pid = daemon_pid(state, SERVER_FILE)
        try:
            if pid is not None:
                os.kill(pid, signal.SIGTERM)
        except OSError:
            pid = None
        print("PC 서비스를 종료했습니다. 다음 앱 연결 시 다시 시작합니다." if pid else "실행 중인 Pocket ADE PC 서비스가 없습니다.")
    elif args.action == "revoke":
        revoke(state, args.device, Path.home() / ".ssh")
        name = "휴대폰" if args.device == "phone" else args.device
        print(f"Pocket ADE의 {name} SSH 키를 해제했습니다. 이미 연결된 앱에서도 연결을 끊어 주세요.")
    elif args.action == "tunnels":
        public = device_files(state, args.device)[0].with_suffix(".pub")
        if not public.exists():
            raise SystemExit(f"{args.device} SSH 키가 없습니다. 먼저 pair를 실행해 주세요.")
        authorize(Path.home() / ".ssh", public.read_text().strip(), bridge_command(state))
        print("휴대폰 키가 이 PC의 localhost 주소로만 터널을 열 수 있게 했습니다. 셸과 다른 주소는 그대로 막혀 있습니다.")
    elif args.action == "pair":
        if not args.host:
            parser.error("pair에는 --host <Tailscale IP 또는 호스트명>이 필요합니다.")
        pair(state, args.host, args.user, args.port, roots, args.device)
    else:
        asyncio.run(run_daemon(state, roots) if args.action == "daemon" else bridge(state))


if __name__ == "__main__":
    main()
