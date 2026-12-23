"""Account isolation, login routing, and honest subscription quota reporting."""
import asyncio
import base64
import json
import os
from pathlib import Path
import shlex
import sys
import tempfile
import unittest
from unittest.mock import patch

from server.accounts import Accounts, ClaudeUsage, codex_account, usage_windows
from server.pocket_ade import App, RpcError

FAKE = [sys.executable, str(Path(__file__).with_name("fake_acp.py"))]


class AccountTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "project"
        self.root.mkdir()
        self.environment = patch.dict(os.environ, {"POCKET_TEST_ROOT": str(self.root),
            "POCKET_ADE_AGENT_CLAUDE": shlex.join(FAKE), "POCKET_ADE_AGENT_CODEX": shlex.join(FAKE),
            "ANTHROPIC_API_KEY": "another-persons-api-key", "CLAUDE_CODE_OAUTH_TOKEN": "another-persons-oauth"})
        self.environment.start()
        self.app = App(self.base / "state", [self.root], agent_command=FAKE, agent_env=dict(os.environ))
        self.app.agents = {"claude": self.app.agent}

    async def asyncTearDown(self):
        await self.app.close()
        self.environment.stop()
        self.temp.cleanup()

    async def add(self, name="Mine", engine="claude"):
        return await self.app.dispatch("accounts.save", {"name": name, "engine": engine})

    async def test_named_signins_have_private_dirs_and_never_inherit_shared_credentials(self):
        first, second = await self.add(), await self.add("Other")
        envs = [self.app.agents[p["id"]].environment() for p in (first, second)]
        self.assertNotEqual(envs[0]["CLAUDE_CONFIG_DIR"], envs[1]["CLAUDE_CONFIG_DIR"])
        for env in envs:
            self.assertNotIn("ANTHROPIC_API_KEY", env)
            self.assertNotIn("CLAUDE_CODE_OAUTH_TOKEN", env)
            self.assertEqual(0o700, Path(env["CLAUDE_CONFIG_DIR"]).stat().st_mode & 0o777)
        shared = self.app.agent.environment()
        self.assertEqual("another-persons-api-key", shared["ANTHROPIC_API_KEY"])
        self.assertEqual(0o600, self.app.accounts.path.stat().st_mode & 0o777)
        self.assertEqual(first, Accounts(self.app.state_dir).get(first["id"]))
        status = await self.app.dispatch("status", {})
        info = next(x for x in status["agentInfo"] if x["id"] == first["id"])
        self.assertTrue(info["accountProfile"])
        self.assertNotIn("key", json.dumps(status))

    async def test_real_child_process_uses_its_profile_and_listing_uses_engine_discovery(self):
        profile = await self.add()
        provider = profile["id"]
        result = await self.app.dispatch("sessions.new", {"cwd": str(self.root), "agent": provider})
        agent = self.app.agents[provider]
        child_env = Path(f"/proc/{agent.process.pid}/environ").read_bytes().split(b"\0")
        self.assertIn(b"CLAUDE_CONFIG_DIR=" + str(self.app.accounts.directory(profile)).encode(), child_env)
        self.assertFalse(any(b"another-persons" in entry for entry in child_env))
        all_sessions = await self.app.dispatch("sessions.all", {"refresh": True})
        self.assertNotIn(provider, all_sessions["errors"])
        self.assertTrue(any(s["agent"] == provider and s["id"] == result["id"] for s in all_sessions["sessions"]))
        # A request cannot silently reuse the running conversation under a different identity.
        with self.assertRaisesRegex(RpcError, "계정 프로필"):
            await self.app.dispatch("sessions.open", {"id": result["id"], "cwd": str(self.root), "agent": "claude"})

    async def test_handoff_keeps_the_named_account_and_model(self):
        profile = await self.add()
        provider = profile["id"]
        source = await self.app.dispatch("sessions.open", {"id": "named-source", "agent": provider, "cwd": str(self.root), "view": "turns"})
        await self.app.dispatch("sessions.configure", {"id": source["id"], "configId": "test-model", "value": "deep"})

        async def answer(sid, option):
            for _ in range(200):
                pending = next((p for p in self.app.permissions.values() if p["sessionId"] == sid), None)
                if pending:
                    break
                await asyncio.sleep(.01)
            self.assertIsNotNone(pending, "the named agent's permission must reach the user")
            await self.app.dispatch("permissions.resolve", {"id": pending["id"], "optionId": option})
            await asyncio.wait_for(self.app.sessions[sid].task, 5)

        prepared = await self.app.dispatch("sessions.handoff.prepare", {"id": source["id"]})
        await answer(source["id"], "allow-once")
        target = await self.app.dispatch("sessions.handoff.start", {"id": source["id"], "turnId": prepared["turnId"], "text": "Continue the remaining work."})
        self.assertNotEqual(source["id"], target["id"])
        self.assertEqual(provider, target["agent"])
        self.assertEqual("Deep model", target["model"])
        self.assertEqual(str(self.root), target["cwd"])
        env = self.app.get_agent(target["agent"]).environment()
        self.assertEqual(str(self.app.accounts.directory(profile)), env["CLAUDE_CONFIG_DIR"])
        self.assertNotIn("ANTHROPIC_API_KEY", env)
        self.assertNotIn("CLAUDE_CODE_OAUTH_TOKEN", env)
        self.assertEqual(provider, self.app.sessions[source["id"]].agent)
        await answer(target["id"], "reject-once")

    async def test_login_terminal_receives_only_profile_auth_environment(self):
        profile = await self.add()
        agent = self.app.agents[profile["id"]]
        await agent.start()
        with patch.object(self.app, "login_command", return_value=[sys.executable, "-c",
                "import os; print(os.environ.get('CLAUDE_CONFIG_DIR')); print('LEAK' if os.environ.get('ANTHROPIC_API_KEY') else 'isolated')"]):
            terminal = await self.app.dispatch("auth.login", {"agent": profile["id"], "method": "test"})
        await asyncio.wait_for(self.app.terminals.items[terminal["id"]]["task"], 5)
        output = base64.b64decode(self.app.terminals.output(terminal["id"])["data"]).decode()
        self.assertIn(str(self.app.accounts.directory(profile)), output)
        self.assertIn("isolated", output)
        self.assertNotIn("LEAK", output)
        self.assertFalse(agent.ready)

    async def test_delete_never_reassigns_history_to_shared_account_or_deletes_cli_files(self):
        profile = await self.add()
        provider = profile["id"]
        directory = self.app.accounts.directory(profile)
        sentinel = directory / "user-skill"
        sentinel.mkdir()
        (sentinel / "keep.txt").write_text("mine")
        view = await self.app.dispatch("sessions.new", {"cwd": str(self.root), "agent": provider})
        with self.assertRaisesRegex(RpcError, "대화를 먼저"):
            await self.app.dispatch("accounts.delete", {"id": provider})
        self.assertEqual(provider, self.app.store.sessions()[0]["agent"])
        await self.app.dispatch("sessions.delete", {"id": view["id"]})
        await self.app.dispatch("accounts.delete", {"id": provider})
        self.assertEqual("mine", (sentinel / "keep.txt").read_text())
        self.assertNotIn(provider, self.app.agents)

    async def test_profile_rename_preserves_login_and_directory_and_rejects_engine_change(self):
        profile = await self.add()
        agent = self.app.agents[profile["id"]]
        directory = agent.environment()["CLAUDE_CONFIG_DIR"]
        await self.app.dispatch("accounts.save", {"id": profile["id"], "name": "Personal", "engine": "claude"})
        self.assertEqual("Personal", agent.name)
        self.assertEqual(directory, agent.environment()["CLAUDE_CONFIG_DIR"])
        with self.assertRaises(RpcError):
            await self.app.dispatch("accounts.save", {"id": profile["id"], "name": "Personal", "engine": "codex"})

    async def test_symlink_cannot_redirect_a_new_login(self):
        profile = await self.add()
        path = self.app.accounts.directory(profile)
        path.rmdir()
        path.symlink_to(self.root, target_is_directory=True)
        with self.assertRaises(RpcError):
            self.app.agents[profile["id"]].environment()

    async def test_busy_profile_cannot_change_login_but_other_profiles_are_independent(self):
        first, second = await self.add(), await self.add("Other")
        view = await self.app.dispatch("sessions.new", {"cwd": str(self.root), "agent": first["id"]})
        session = self.app.sessions[view["id"]]
        session.status = "permission"
        for method in ("auth.login", "auth.logout", "accounts.delete"):
            with self.assertRaises(RpcError):
                await self.app.dispatch(method, {"agent": first["id"], "id": first["id"], "method": "fake-login"})
        after = await self.app.dispatch("auth.logout", {"agent": second["id"]})
        self.assertEqual("unauthenticated", after["state"])
        self.assertTrue(self.app.agents[first["id"]].ready)

    async def test_pending_login_blocks_agent_start_and_duplicate_login(self):
        profile = await self.add()
        with patch.object(self.app, "login_command", return_value=[sys.executable, "-c", "import time; time.sleep(30)"]):
            terminal = await self.app.dispatch("auth.login", {"agent": profile["id"], "method": "test"})
        status = await self.app.dispatch("auth.status", {"agent": profile["id"]})
        self.assertEqual("signing_in", status["agents"][0]["state"])
        with self.assertRaises(RpcError):
            await self.app.dispatch("sessions.new", {"agent": profile["id"], "cwd": str(self.root)})
        with self.assertRaises(RpcError):
            await self.app.dispatch("auth.login", {"agent": profile["id"], "method": "test"})
        self.app.terminals.kill(terminal["id"])


class QuotaTests(unittest.TestCase):
    def test_only_valid_provider_limits_become_remaining_progress(self):
        self.assertEqual([{"label": "5시간", "remaining": 62.5, "resetsAt": "2026-11-17T00:00:00Z"}],
            usage_windows({"five_hour": {"utilization": 37.5, "resets_at": "2026-11-17T00:00:00Z"},
                "seven_day": {"utilization": float("nan")}, "seven_day_sonnet": {"utilization": 101}, "context": {"utilization": 50}}))
        for value in (None, True, -1, "50", float("inf")):
            self.assertEqual([], usage_windows({"five_hour": {"utilization": value}}))

    def test_quota_cache_follows_token_and_errors_never_expose_tokens(self):
        from io import BytesIO
        quota = ClaudeUsage()
        opener = unittest.mock.Mock()
        opener.open.side_effect = [BytesIO(b'{"five_hour":{"utilization":25}}'), RuntimeError("secret-token-two")]
        with patch("server.accounts.urllib.request.build_opener", return_value=opener):
            a = quota.read({"CLAUDE_CODE_OAUTH_TOKEN": "secret-token-one"})
            self.assertEqual(75, a["windows"][0]["remaining"])
            self.assertEqual(a, quota.read({"CLAUDE_CODE_OAUTH_TOKEN": "secret-token-one"}))
            b = quota.read({"CLAUDE_CODE_OAUTH_TOKEN": "secret-token-two"})
        self.assertEqual("unavailable", b["state"])
        self.assertNotIn("secret-token", json.dumps([a, b]))
        self.assertEqual(2, opener.open.call_count)

    def test_gateway_does_not_invent_subscription_quota(self):
        result = ClaudeUsage().read({"ANTHROPIC_API_KEY": "secret"})
        self.assertEqual("unavailable", result["state"])
        self.assertEqual([], result["windows"])


class CodexQuotaTests(unittest.IsolatedAsyncioTestCase):
    async def test_app_server_identity_and_limits_without_opening_a_conversation(self):
        code = '''import sys,json
for line in sys.stdin:
 m=json.loads(line); method=m["method"]
 if "id" not in m: continue
 if method=="initialize": result={}
 elif method=="account/read": result={"account":{"type":"chatgpt","email":"mine@example.test","planType":"plus"}}
 elif method=="account/rateLimits/read": result={"rateLimits":{"primary":{"usedPercent":20,"windowDurationMins":300,"resetsAt":2000000000}}}
 else: raise RuntimeError("unexpected method")
 print(json.dumps({"id":m["id"],"result":result}),flush=True)
'''
        result = await codex_account([sys.executable, "-c", code], dict(os.environ))
        self.assertEqual("mine@example.test", result["accounts"][0]["email"])
        self.assertEqual(80, result["usage"]["windows"][0]["remaining"])
