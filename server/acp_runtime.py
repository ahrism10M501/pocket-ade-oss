"""ACP agent processes: discovery of Zed-installed agents and user API profiles."""
from __future__ import annotations

import asyncio
import contextlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import signal
import uuid

try:
    from .common import (ENGINE_NAMES, MAX_LINE, VERSION, RpcError, claude_home, codex_home, json_line,
                         write_private_json, zed_agent_settings)
except ImportError:
    from common import (ENGINE_NAMES, MAX_LINE, VERSION, RpcError, claude_home, codex_home, json_line,
                        write_private_json, zed_agent_settings)


def discover_agent(provider: str = "claude") -> tuple[list[str], dict[str, str]]:
    home = Path.home()
    override = os.environ.get("POCKET_ADE_AGENT_" + provider.upper()) or (os.environ.get("POCKET_ADE_AGENT") if provider == "claude" else None)
    if override:
        command = shlex.split(override)
    elif provider == "claude":
        binaries = list((home / ".local/share/zed/external_agents/registry/claude-acp").glob("*/claude-agent-acp"))
        if binaries:
            command = [str(max(binaries, key=lambda p: p.stat().st_mtime))]
        elif shutil.which("claude-agent-acp"):
            command = [shutil.which("claude-agent-acp")]
        else:
            raise RpcError("Claude ACP를 찾지 못했습니다. Zed에서 Claude 외부 에이전트를 설치해 주세요.")
    elif provider == "codex":
        script = home / ".local/share/zed/external_agents/registry/npx/codex-acp/node_modules/.bin/codex-acp"
        node = shutil.which("node")
        if not node:
            nodes = list((home / ".nvm/versions/node").glob("*/bin/node"))
            if nodes:
                node = str(max(nodes, key=lambda p: tuple(int(x) for x in p.parents[1].name.lstrip("v").split("."))))
        if script.exists() and node:
            command = [node, str(script.resolve())]
        elif shutil.which("codex-acp"):
            command = [shutil.which("codex-acp")]
        else:
            raise RpcError("Codex ACP를 찾지 못했습니다. Zed에서 Codex 외부 에이전트를 설치해 주세요.")
    elif provider == "antigravity":
        binaries = list((home / ".local/share/zed/external_agents/registry/antigravity-acp").glob("*/agy_acp_server.par"))
        if not binaries:
            raise RpcError("Antigravity ACP를 찾지 못했습니다. Zed에서 Antigravity를 설치해 주세요.")
        command = [str(max(binaries, key=lambda p: p.stat().st_mtime)), "--uid="]
    else:
        raise RpcError("지원하지 않는 에이전트입니다.")
    env = dict(os.environ)
    extra = zed_agent_settings(provider).get("env", {})
    if isinstance(extra, dict):
        env.update({str(k): str(v) for k, v in extra.items()})
    return command, env


def codex_cli() -> list[str] | None:
    """The Codex CLI that came with Zed's Codex agent, for `codex login --device-auth`."""
    if shutil.which("codex"):
        return [shutil.which("codex")]
    script = Path.home() / ".local/share/zed/external_agents/registry/npx/codex-acp/node_modules/.bin/codex"
    with contextlib.suppress(RpcError):
        command, _ = discover_agent("codex")
        if script.exists() and len(command) == 2:
            return [command[0], str(script.resolve())]
    return None


def available(engine: str) -> bool:
    try:
        discover_agent(provider=engine)
        return True
    except RpcError:
        return False


# --- Conversations held by another program ------------------------------------------------
# Codex lets one process write a conversation: its app-server flocks
# $CODEX_HOME/thread-writer-locks/<id>.lock for as long as it has the conversation loaded.
# Claude registers each running CLI with its session id in ~/.claude/sessions/<pid>.json.

def _ancestry(pid: int) -> list[tuple[int, list[str]]]:
    chain = []
    for _ in range(16):
        try:
            stat = Path(f"/proc/{pid}/stat").read_text()
            argv = [x.decode(errors="replace") for x in Path(f"/proc/{pid}/cmdline").read_bytes().split(b"\0") if x]
        except (OSError, ValueError):
            break
        chain.append((pid, argv))
        pid = int(stat.rsplit(")", 1)[1].split()[1])
        if pid <= 1:
            break
    return chain


def describe_process(pid: int) -> str | None:
    """A name the user recognizes for the program that owns a process; None for this daemon's own agents."""
    chain = _ancestry(pid)
    if not chain or any(p == os.getpid() for p, _ in chain[1:]):
        return None
    names = [Path(argv[0]).name if argv else "" for _, argv in chain]
    if any(any(Path(a).name == "pocket_ade.py" for a in argv) for _, argv in chain[1:]):
        return "다른 Pocket PC 서비스"  # e.g. a daemon left running from another state folder
    editors = {"code": "VS Code", "code-insiders": "VS Code", "cursor": "Cursor", "windsurf": "Windsurf"}
    for name in names:
        if name.startswith("zed"):
            return "Zed"
        if name in editors:
            return editors[name]
    if names[0] == "codex" and "app-server" not in chain[0][1]:
        return "터미널의 Codex"
    if names[0] == "claude" and len(names) > 1 and names[1] in {"bash", "zsh", "fish", "sh"}:
        return "터미널의 Claude Code"
    return names[0] or None


def codex_lock_pid(sid: str) -> int | None:
    try:
        st = (codex_home() / "thread-writer-locks" / f"{sid}.lock").stat()
        locks = Path("/proc/locks").read_text().splitlines()
    except OSError:
        return None
    key = f"{os.major(st.st_dev):02x}:{os.minor(st.st_dev):02x}:{st.st_ino}"
    for line in locks:
        parts = line.split()
        if "->" not in parts and len(parts) >= 6 and parts[5] == key and parts[4].isdigit():
            return int(parts[4])
    return None


def claude_session_pids(sid: str) -> list[int]:
    pids = []
    for entry in (claude_home() / "sessions").glob("*.json"):
        try:
            data = json.loads(entry.read_text())
            pid = int(data["pid"])
            if data.get("sessionId") != sid:
                continue
            # Registry files outlive their process; check the pid was not reused.
            started = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()[19]
            if str(data.get("procStart", started)) == started:
                pids.append(pid)
        except (OSError, ValueError, KeyError, TypeError, IndexError):
            continue
    return pids


def is_busy(error: Exception) -> bool:
    """Codex: another process has the conversation loaded. Claude: its id is taken by a running copy."""
    text = str(error)
    return "active writer" in text or "in use by another Codex client" in text or "is already in use" in text


def busy_holder(engine: str, sid: str) -> tuple[int | None, str | None]:
    """(pid, program) of whoever has the conversation open; program is None for this daemon's own agent."""
    pids = [codex_lock_pid(sid)] if engine == "codex" else claude_session_pids(sid) if engine == "claude" else []
    ours = None
    for pid in filter(None, pids):
        name = describe_process(pid)
        if name:
            return pid, name
        ours = ours or pid
    return ours, None


def explain_busy(engine: str, sid: str, error: Exception) -> str | None:
    """Explain a refusal because another program has the same conversation open, naming that program."""
    if not is_busy(error):
        return None
    pid, holder = busy_holder(engine, sid)
    name = ENGINE_NAMES.get(engine, engine)
    if holder:
        where = f"{holder}(PID {pid})"
    elif pid:
        where = "PC 서비스의 이전 연결"
    else:
        where = "다른 프로그램(Codex 앱·CLI·편집기)" if engine == "codex" else "다른 Claude 프로세스"
    advice = (f"{where}에서 대화를 닫은 뒤 다시 열어 주세요. 닫아도 계속되면 그 프로그램의 {name} 에이전트를 다시 시작해 주세요."
              if holder or not pid else "잠시 뒤 다시 열어 주세요.")
    shared = f" 같은 대화를 Zed와 폰에서 함께 쓰려면 Zed에서 ‘Pocket · {name}’ 에이전트로 여세요." if holder == "Zed" else ""
    return f"이 {name} 대화를 {where}에서 열고 있어 이어갈 수 없어요. {advice}{shared}"


def codex_release_wrapper(command: list[str], env: dict, state_dir: Path) -> str | None:
    """A `codex` launcher for codex-acp (via CODEX_PATH) that unloads a conversation as soon as it is
    closed. Codex otherwise keeps it loaded, and locked against Zed and the CLI, for a while after."""
    real = env.get("CODEX_PATH")
    if real:
        target = [real]
    else:
        # codex-acp's bundled launcher: node_modules/@openai/codex/bin/codex.js beside the ACP package.
        script = Path(command[-1]).resolve()
        launcher = next((parent / "@openai/codex/bin/codex.js" for parent in script.parents if parent.name == "node_modules"), None)
        if launcher is None or not launcher.is_file():
            return None
        target = [command[0], str(launcher)]
    wrapper = state_dir / "codex-release-on-close"
    text = "#!/bin/sh\n# Written by Pocket ADE. Codex releases a conversation's lock when Pocket closes it.\n" \
           f'exec {" ".join(shlex.quote(x) for x in target)} "$@" -c thread_unload_delay_secs=0\n'
    try:
        if not wrapper.exists() or wrapper.read_text() != text:
            temp = wrapper.with_suffix(".tmp")
            temp.write_text(text)
            temp.chmod(0o700)
            os.replace(temp, wrapper)
    except OSError:
        return None
    return str(wrapper)


# --- User API profiles --------------------------------------------------------------------
# A profile runs a Zed-installed engine with the user's own API endpoint and key. The key stays
# in the PC's private state directory and is never sent back to the phone.

PROFILE_ENGINES = ("claude", "codex")


def profile_env(profile: dict) -> dict[str, str | None]:
    """Environment overrides for an engine. None removes an inherited variable."""
    url, key, model = profile.get("baseUrl", ""), profile["key"], profile.get("model", "")
    if profile["engine"] == "claude":
        env: dict[str, str | None] = {"ANTHROPIC_BASE_URL": url or None, "CLAUDE_CODE_OAUTH_TOKEN": None}
        if url:  # Third-party Anthropic-compatible gateways use bearer tokens.
            env.update(ANTHROPIC_AUTH_TOKEN=key, ANTHROPIC_API_KEY=None)
        else:
            env.update(ANTHROPIC_API_KEY=key, ANTHROPIC_AUTH_TOKEN=None)
        if model:
            env.update(ANTHROPIC_MODEL=model, ANTHROPIC_CUSTOM_MODEL_OPTION=model,
                       ANTHROPIC_CUSTOM_MODEL_OPTION_NAME=profile["name"])
            if url:  # Gateways rarely serve Claude model ids for background and subagent work.
                for tier in ("OPUS", "SONNET", "HAIKU"):
                    env[f"ANTHROPIC_DEFAULT_{tier}_MODEL"] = model
                env["CLAUDE_CODE_SUBAGENT_MODEL"] = model
        return env
    return {"CODEX_API_KEY": key, "OPENAI_API_KEY": key, "OPENAI_BASE_URL": url or None}


class Profiles:
    def __init__(self, path: Path):
        self.path = path
        self.items: list[dict] = []
        if path.exists():
            with contextlib.suppress(OSError, ValueError, KeyError, TypeError):
                self.items = [p for p in json.loads(path.read_text())["profiles"] if p.get("engine") in PROFILE_ENGINES]

    def get(self, pid: str) -> dict:
        for item in self.items:
            if item["id"] == pid:
                return item
        raise RpcError("API 모델을 찾을 수 없습니다.")

    @staticmethod
    def public(p: dict) -> dict:
        key = p.get("key", "")
        return {"id": p["id"], "name": p["name"], "engine": p["engine"], "baseUrl": p.get("baseUrl", ""),
                "model": p.get("model", ""), "keyHint": ("…" + key[-4:]) if len(key) > 8 else "설정됨"}

    def save(self, data: dict) -> dict:
        name = str(data.get("name", "")).strip()[:40]
        engine = data.get("engine")
        url = str(data.get("baseUrl", "")).strip().rstrip("/")
        model = str(data.get("model", "")).strip()[:200]
        key = str(data.get("key") or "").strip()
        if not name:
            raise RpcError("API 모델 이름을 입력해 주세요.")
        if engine not in PROFILE_ENGINES:
            raise RpcError("실행 엔진은 Claude 또는 Codex를 선택해 주세요.")
        if url and not re.fullmatch(r"https?://[^\s/@]+(/[^\s]*)?", url):
            raise RpcError("API 주소는 http(s)://로 시작해야 합니다.")
        if any(c in key for c in "\r\n\x00") or len(key) > 1000:
            raise RpcError("API 키 형식이 올바르지 않습니다.")
        existing = self.get(data["id"]) if data.get("id") else None
        if not key and not existing:
            raise RpcError("API 키를 입력해 주세요.")
        profile = {"id": existing["id"] if existing else "api-" + uuid.uuid4().hex[:10], "name": name, "engine": engine,
                   "baseUrl": url, "model": model, "key": key or existing["key"]}
        self.items = [profile if x is existing else x for x in self.items] if existing else self.items + [profile]
        self.write()
        return profile

    def delete(self, pid: str):
        profile = self.get(pid)
        self.items = [x for x in self.items if x is not profile]
        self.write()

    def write(self):
        write_private_json(self.path, {"profiles": self.items})


class ACP:
    """One owned ACP runtime; stdout is continuously read while prompts or approvals wait."""
    def __init__(self, app, command=None, env=None, provider="claude", engine=None, profile=None, account=None):
        self.app = app
        self.command = command
        self.env = env
        self.provider = provider
        self.engine = engine or provider
        self.profile = profile
        self.account = account
        self.process = None
        self.command_stamp = None
        self.pending: dict[int, asyncio.Future] = {}
        self.incoming: dict = {}  # Agent -> client requests still being handled, by JSON-RPC id.
        self.next_id = 0
        self.reader_task = None
        self.stderr_task = None
        self.capabilities = {}
        self.initialization = {}
        self.ready = False
        self.start_lock = asyncio.Lock()
        self.write_lock = asyncio.Lock()

    @property
    def name(self) -> str:
        return (self.account or self.profile or {}).get("name") or ENGINE_NAMES.get(self.provider, self.provider)

    def environment(self) -> dict:
        env = dict(self.env if self.command and self.env is not None else discover_agent(provider=self.engine)[1])
        if self.account:
            env = self.app.accounts.environment(self.account, env)
        for name, value in (profile_env(self.profile) if self.profile else {}).items():
            if value is None:
                env.pop(name, None)
            else:
                env[name] = value
        return env

    def available(self) -> bool:
        return bool(self.command) or available(self.engine)

    def supports(self, capability: str) -> bool:
        """An ACP session capability such as `close` that this agent advertised."""
        return capability in (self.capabilities.get("sessionCapabilities") or {})

    @property
    def accepts_images(self) -> bool:
        return bool((self.capabilities.get("promptCapabilities") or {}).get("image"))

    async def start(self):
        async with self.start_lock:
            if self.app.signing_in(self.provider):
                raise RpcError("이 프로필의 로그인이 진행 중입니다. 로그인 터미널에서 먼저 완료해 주세요.")
            running = self.process and self.process.returncode is None and self.ready
            # Zed replaces installed agents while the daemon stays alive. Switch idle runtimes
            # before opening another conversation, without interrupting a turn or approval.
            if running and (self.pending or self.incoming or any(
                    s.agent == self.provider and (s.busy or s.restoring) for s in self.app.sessions.values())):
                return
            command = self.command or discover_agent(provider=self.engine)[0]
            stamp = []
            for arg in command:
                try:
                    st = Path(arg).stat()
                    stamp.append((arg, st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns))
                except OSError:
                    stamp.append((arg, None))
            if running and stamp == self.command_stamp:
                return
            if self.process:
                await self.close()
            env = self.environment()
            env["PATH"] = str(Path(command[0]).parent) + os.pathsep + env.get("PATH", "")
            if self.engine == "codex" and not self.command:
                wrapper = codex_release_wrapper(command, env, self.app.state_dir)
                if wrapper:
                    env["CODEX_PATH"] = wrapper
            self.process = await asyncio.create_subprocess_exec(*command, env=env,
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE, limit=MAX_LINE, start_new_session=True)
            self.command_stamp = stamp
            self.reader_task = asyncio.create_task(self.read_loop())
            # Drain stderr to prevent agent deadlock. Never expose credentials or raw provider diagnostics.
            async def drain():
                while await self.process.stderr.read(8192):
                    pass
            self.stderr_task = asyncio.create_task(drain())
            # Form elicitation lets agents ask questions (Claude AskUserQuestion, Codex request_user_input).
            # Without it Claude disables the tool and Codex continues with empty answers.
            result = await self.call("initialize", {"protocolVersion": 1,
                "clientCapabilities": {"fs": {"readTextFile": True, "writeTextFile": True}, "terminal": True,
                                       "elicitation": {"form": {}},
                                       # Agents then name their login command; Pocket runs it in a terminal (`/auth`).
                                       "_meta": {"terminal-auth": True}},
                "clientInfo": {"name": "pocket-ade", "version": VERSION}}, timeout=30)
            self.capabilities = result.get("agentCapabilities", {})
            self.initialization = result
            if self.profile and self.engine == "codex":
                await self.use_gateway()
            self.ready = not self.reader_task.done()

    async def use_gateway(self):
        """Codex reads its API endpoint through ACP's provider setting, not environment variables."""
        profile = self.profile
        try:
            await self.call("providers/set", {"providerId": "openai", "apiType": "openai",
                "baseUrl": profile.get("baseUrl") or "https://api.openai.com/v1",
                "headers": {"Authorization": "Bearer " + profile["key"]}}, timeout=30)
        except RpcError as e:
            await self.close()
            raise RpcError(f"{profile['name']}: API 주소를 설정하지 못했습니다. ({e})") from e

    async def send(self, message):
        async with self.write_lock:
            if not self.process or self.process.returncode is not None:
                raise RpcError("AI 연결이 종료됐습니다. 다시 연결해 주세요.")
            self.process.stdin.write(json_line(message))
            await self.process.stdin.drain()

    async def call(self, method, params, timeout=60):
        self.next_id += 1
        rid = self.next_id
        future = asyncio.get_running_loop().create_future()
        self.pending[rid] = future
        try:
            await self.send({"jsonrpc": "2.0", "id": rid, "method": method, "params": params})
            return await asyncio.wait_for(asyncio.shield(future), timeout) if timeout else await future
        finally:
            self.pending.pop(rid, None)

    async def read_loop(self):
        error = RpcError("AI 프로세스가 종료됐습니다. 대화를 다시 열어 주세요.")
        try:
            while line := await self.process.stdout.readline():
                message = json.loads(line)
                if "method" in message:
                    if "id" in message:
                        task = asyncio.create_task(self.handle_request(message))
                        self.incoming[message["id"]] = task
                        task.add_done_callback(lambda t, rid=message["id"]: self.request_done(rid, t))
                    elif message["method"] == "$/cancel_request":
                        # The agent stopped waiting (turn cancelled, Codex question timed out). Withdraw its card.
                        task = self.incoming.get(message.get("params", {}).get("requestId"))
                        if task:
                            task.cancel()
                    elif message["method"] == "session/update":
                        self.app.agent_update(message.get("params", {}))
                elif "id" in message:
                    future = self.pending.get(message["id"])
                    if future and not future.done():
                        if "error" in message:
                            # Agent error messages may contain useful auth guidance; do not include stderr/env.
                            future.set_exception(RpcError(str(message["error"].get("message", "AI 요청 실패"))))
                        else:
                            future.set_result(message.get("result", {}))
        except (OSError, ValueError, asyncio.LimitOverrunError) as e:
            error = RpcError(f"AI 연결을 읽을 수 없습니다: {type(e).__name__}")
        finally:
            self.ready = False
            for future in list(self.pending.values()):
                if not future.done():
                    future.set_exception(error)
            self.app.agent_disconnected(self.provider)

    async def handle_request(self, message):
        try:
            result = await self.app.agent_request(message["method"], message.get("params", {}))
            response = {"jsonrpc": "2.0", "id": message["id"], "result": result}
        except Exception as e:
            response = {"jsonrpc": "2.0", "id": message["id"], "error": {
                "code": getattr(e, "code", -32000), "message": str(e)}}
        await self.reply_quietly(response)

    def request_done(self, rid, task):
        if self.incoming.get(rid) is task:
            del self.incoming[rid]
        # Withdrawn by `$/cancel_request`, possibly before the handler even started: still reply, as ACP asks.
        if task.cancelled() and self.process and self.process.returncode is None:
            asyncio.ensure_future(self.reply_quietly({"jsonrpc": "2.0", "id": rid, "error": {"code": -32800, "message": "요청이 취소됐습니다."}}))

    async def reply_quietly(self, message):
        with contextlib.suppress(Exception):
            await self.send(message)

    async def close(self):
        if self.process and self.process.returncode is None:
            with contextlib.suppress(ProcessLookupError):
                os.killpg(self.process.pid, signal.SIGTERM)
            try:
                await asyncio.wait_for(self.process.wait(), 3)
            except asyncio.TimeoutError:
                with contextlib.suppress(ProcessLookupError):
                    os.killpg(self.process.pid, signal.SIGKILL)
                await self.process.wait()
        for task in [self.reader_task, self.stderr_task]:
            if task:
                task.cancel()
        await asyncio.gather(*(t for t in [self.reader_task, self.stderr_task] if t), return_exceptions=True)
        self.ready = False
