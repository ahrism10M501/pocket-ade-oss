"""Named CLI sign-ins. Credentials stay in each CLI's private directory on the PC."""
from __future__ import annotations

import asyncio
import contextlib
import hashlib
import json
import math
from pathlib import Path
import re
import time
import urllib.request
import uuid

try:
    from .common import RpcError, json_line, write_private_json
except ImportError:
    from common import RpcError, json_line, write_private_json


# A named subscription must never inherit a gateway, API key, or another login.
AUTH_ENV = {
    "ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL", "CLAUDE_CODE_OAUTH_TOKEN",
    "CLAUDE_CODE_OAUTH_TOKEN_FILE_DESCRIPTOR", "ANTHROPIC_CUSTOM_HEADERS", "CLAUDE_CODE_API_KEY_HELPER_TTL_MS",
    "CODEX_API_KEY", "OPENAI_API_KEY", "OPENAI_BASE_URL", "OPENAI_ORG_ID", "OPENAI_ORGANIZATION",
}
# Nor an API profile's model choice.
MODEL_ENV = {"ANTHROPIC_MODEL", "ANTHROPIC_CUSTOM_MODEL_OPTION", "ANTHROPIC_CUSTOM_MODEL_OPTION_NAME", "CLAUDE_CODE_SUBAGENT_MODEL"}


class Accounts:
    def __init__(self, state: Path):
        self.path = state / "accounts.json"
        self.root = state / "accounts"
        self.items = []
        if self.path.exists():
            # Do not silently discard a broken registry and fall back to a shared account.
            self.items = json.loads(self.path.read_text())["accounts"]
            for p in self.items:
                if not re.fullmatch(r"account-[a-f0-9]{20}", p["id"]) or p["engine"] not in {"claude", "codex"}:
                    raise RpcError("계정 프로필 설정이 올바르지 않습니다.")

    def directory(self, p: dict) -> Path:
        path = self.root / p["id"]
        # Never let a replaced directory redirect a login into someone else's credentials.
        if self.root.is_symlink() or path.is_symlink() or path.resolve().parent != self.root.resolve():
            raise RpcError("계정 프로필 경로를 사용할 수 없습니다.")
        path.mkdir(parents=True, exist_ok=True, mode=0o700)
        path.chmod(0o700)
        return path

    def environment(self, p: dict, env: dict) -> dict:
        result = {k: v for k, v in env.items() if k not in AUTH_ENV and k not in MODEL_ENV and not k.startswith("ANTHROPIC_DEFAULT_")}
        result["CLAUDE_CONFIG_DIR" if p["engine"] == "claude" else "CODEX_HOME"] = str(self.directory(p))
        return result

    def save(self, data: dict) -> dict:
        name = str(data.get("name") or "").strip()
        if not name or len(name) > 40 or any(ord(c) < 32 for c in name):
            raise RpcError("프로필 이름을 1~40자로 입력해 주세요.")
        if data.get("id"):
            p = self.get(data["id"])
            if data.get("engine", p["engine"]) != p["engine"]:
                raise RpcError("프로필의 에이전트는 바꿀 수 없습니다.")
            p["name"] = name
        else:
            engine = data.get("engine")
            if engine not in {"claude", "codex"}:
                raise RpcError("Claude 또는 Codex를 선택해 주세요.")
            p = {"id": "account-" + uuid.uuid4().hex[:20], "name": name, "engine": engine}
            self.directory(p)
            self.items.append(p)
        self.write()
        return p

    def get(self, pid: str) -> dict:
        for p in self.items:
            if p["id"] == pid:
                return p
        raise RpcError("계정 프로필을 찾을 수 없습니다. 사용할 계정을 직접 선택해 주세요.")

    def delete(self, pid: str):
        self.get(pid)
        self.items = [p for p in self.items if p["id"] != pid]
        self.write()  # Keep CLI files, credentials, skills, and original transcripts intact.

    def write(self):
        write_private_json(self.path, {"accounts": self.items})


def percent(value) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value) and 0 <= value <= 100


def usage_windows(data: dict) -> list[dict]:
    """Only finite provider percentages; context tokens are never subscription quota."""
    result = []
    for key, label in (("five_hour", "5시간"), ("seven_day", "주간"), ("seven_day_sonnet", "Sonnet 주간")):
        value = data.get(key)
        if not isinstance(value, dict):
            continue
        used = value.get("utilization")
        if not percent(used):
            continue
        result.append({"label": label, "remaining": round(100 - used, 2), "resetsAt": str(value.get("resets_at") or "")[:100]})
    return result


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class ClaudeUsage:
    """Read Claude's own quota endpoint; never send a token or raw response to clients."""
    def __init__(self):
        self.cache = {}

    def read(self, env: dict) -> dict:
        unknown = {"state": "unavailable", "windows": [], "message": "사용량을 조회할 수 없어요."}
        # API/gateway billing cannot be interpreted as subscription remaining quota.
        if any(env.get(k) for k in ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL")):
            return {**unknown, "message": "API 연결은 구독 사용량을 제공하지 않아요."}
        token = env.get("CLAUDE_CODE_OAUTH_TOKEN")
        if not token:
            try:
                path = Path(env.get("CLAUDE_CONFIG_DIR") or Path.home() / ".claude") / ".credentials.json"
                token = json.loads(path.read_text()).get("claudeAiOauth", {}).get("accessToken")
            except (OSError, ValueError, AttributeError):
                return unknown
        if not isinstance(token, str) or not token or any(c in token for c in "\r\n"):
            return unknown
        fingerprint = hashlib.sha256(token.encode()).hexdigest()
        now = time.time()
        cached = self.cache.get(fingerprint)
        if cached and now - cached[0] < 60:
            return cached[1]
        try:
            request = urllib.request.Request("https://api.anthropic.com/api/oauth/usage", headers={
                "Authorization": "Bearer " + token, "anthropic-beta": "oauth-2025-04-20", "Accept": "application/json"})
            with urllib.request.build_opener(NoRedirect()).open(request, timeout=8) as response:
                raw = response.read(256 * 1024 + 1)
            if len(raw) > 256 * 1024:
                raise ValueError("oversized quota response")
            windows = usage_windows(json.loads(raw))
            result = {"state": "available", "windows": windows, "checkedAt": now} if windows else unknown
        except Exception:
            # Responses and network errors can contain credentials: expose fixed text only.
            result = unknown
        if len(self.cache) >= 32:
            self.cache.clear()
        self.cache[fingerprint] = (now, result)
        return result


async def codex_account(command: list[str], env: dict) -> dict:
    """Ask the installed CLI, without opening a conversation or reading tokens on the phone."""
    process = await asyncio.create_subprocess_exec(*command, "app-server", env=env,
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.DEVNULL, limit=256 * 1024)

    async def call(rid, method, params):
        process.stdin.write(json_line({"id": rid, "method": method, "params": params}))
        await process.stdin.drain()
        for _ in range(100):
            line = await process.stdout.readline()
            if not line:
                raise ValueError("closed app-server")
            value = json.loads(line)
            if value.get("id") == rid:
                if "error" in value:
                    raise ValueError("unsupported account request")
                return value.get("result") or {}
        raise ValueError("too many notifications")

    async def read():
        await call(1, "initialize", {"clientInfo": {"name": "pocket-ade-account", "version": "1"}})
        process.stdin.write(b'{"method":"initialized"}\n')
        await process.stdin.drain()
        data = await call(2, "account/read", {"refreshToken": False})
        account = data.get("account")
        info = {"state": "authenticated" if account else "unauthenticated", "accounts": []}
        if isinstance(account, dict):
            info["accounts"] = [{"label": "ChatGPT" if account.get("type") == "chatgpt" else "API 키",
                "email": str(account.get("email") or ""), "plan": str(account.get("planType") or ""), "organization": ""}]
            with contextlib.suppress(ValueError):
                quota = await call(3, "account/rateLimits/read", {})
                limits = quota.get("rateLimits") or {}
                windows = []
                for key, default in (("primary", "단기"), ("secondary", "주간")):
                    window = limits.get(key) or {}
                    used = window.get("usedPercent")
                    if percent(used):
                        minutes = window.get("windowDurationMins")
                        label = "5시간" if minutes == 300 else "주간" if minutes == 10080 else default
                        windows.append({"label": label, "remaining": round(100 - used, 2), "resetsAt": window.get("resetsAt")})
                if windows:
                    info["usage"] = {"state": "available", "windows": windows, "checkedAt": time.time()}
        return info

    try:
        return await asyncio.wait_for(read(), 12)
    finally:
        if process.returncode is None:
            with contextlib.suppress(ProcessLookupError):
                process.terminate()
        try:
            await asyncio.wait_for(process.wait(), 2)
        except asyncio.TimeoutError:
            with contextlib.suppress(ProcessLookupError):
                process.kill()
            await process.wait()
