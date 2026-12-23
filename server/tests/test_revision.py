import asyncio
from datetime import datetime
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from server.common import parse_jsonc
from server.pocket_ade import ACP, App, RpcError
from server.views import Conversation, config_options
from server.zed_bridge import ZedProxy, install_zed
from server.maintenance import restore


class ProjectionTests(unittest.TestCase):
    def test_recent_page_is_latest_twenty_turns_after_thousands_of_chunks(self):
        view = Conversation()
        eid = 0
        for turn in range(55):
            eid += 1
            view.apply({"id": eid, "kind": "submitted", "payload": {"text": str(turn)}})
            for _ in range(50):
                eid += 1
                view.apply({"id": eid, "kind": "agent_message_chunk", "payload": {"content": {"text": "x"}}})
        recent = view.page()
        self.assertEqual(20, len(recent["turns"]))
        self.assertEqual("54", recent["turns"][-1]["user"])
        self.assertTrue(recent["hasMore"])
        older = view.page(before=recent["before"])
        self.assertEqual("34", older["turns"][-1]["user"])
        self.assertEqual([], view.page(after=eid)["turns"])

    def test_progress_and_tools_are_in_thread_and_echo_is_not_duplicated(self):
        view = Conversation()
        def add(kind, **payload):
            view.apply({"id": view.cursor + 1, "kind": kind, "payload": payload})
        add("submitted", text="question")
        add("user_message_chunk", content={"text": "ques"})
        add("user_message_chunk", content={"text": "tion"})
        add("agent_message_chunk", content={"text": "Let me search"})
        add("tool_call", toolCallId="one", title="Search", locations=[{"path": "/project/a.py"}])
        add("tool_call_update", toolCallId="one", status="completed")
        add("agent_thought_chunk", content={"text": "Thought"})
        add("agent_message_chunk", content={"text": "Final answer"})
        add("turn_complete", stopReason="end_turn")
        turn = view.page()["turns"][0]
        self.assertEqual("question", turn["user"])
        self.assertEqual("Final answer", turn["answer"])
        self.assertEqual(1, turn["toolCount"])
        self.assertEqual(["/project/a.py"], turn["files"])
        detail = view.activity(turn["id"])["activity"]
        self.assertIn("Let me search", str(detail))
        self.assertIn("Thought", str(detail))
        self.assertEqual(1, len([x for x in detail if x["kind"] == "tool"]))

    def test_legacy_model_metadata_is_exposed_without_guessing_models(self):
        options = config_options({"models": {"currentModelId": "actual-id", "availableModels": [{"modelId": "actual-id", "name": "Actual model"}]}})
        self.assertEqual("actual-id", options[0]["currentValue"])
        self.assertEqual("Actual model", options[0]["options"][0]["name"])


class RevisionBackendTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "project"
        self.root.mkdir()
        command = [sys.executable, str(Path(__file__).with_name("fake_acp.py"))]
        env = {**os.environ, "POCKET_TEST_ROOT": str(self.root)}
        self.app = App(self.base / "state", [self.root], agent_command=command, agent_env=env)
        self.app.agents = {"claude": self.app.agent}
        self.socket = self.base / "rpc.sock"
        self.server = await asyncio.start_unix_server(self.app.handle, path=str(self.socket))
        self.proxy = None
        self.pump = None

    async def asyncTearDown(self):
        if self.pump:
            self.pump.cancel()
            await asyncio.gather(self.pump, return_exceptions=True)
        if self.proxy:
            self.proxy.writer.close()
            await self.proxy.writer.wait_closed()
        self.server.close()
        await self.server.wait_closed()
        await self.app.close()
        self.temp.cleanup()

    async def until(self, check):
        for _ in range(300):
            if check(): return
            await asyncio.sleep(.01)
        self.fail("Timed out waiting for event")

    async def start_proxy(self):
        reader, writer = await asyncio.open_unix_connection(str(self.socket))
        self.output = io.BytesIO()
        self.proxy = ZedProxy(reader, writer, "claude", self.output)
        self.pump = asyncio.create_task(self.proxy.pump())
        await self.proxy.request({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1}})
        await self.proxy.request({"jsonrpc": "2.0", "id": 2, "method": "session/new", "params": {"cwd": str(self.root), "mcpServers": []}})
        messages = self.messages()
        return next(x["result"]["sessionId"] for x in messages if x.get("id") == 2)

    def messages(self):
        return [json.loads(x) for x in self.output.getvalue().splitlines()]

    async def test_phone_prompt_is_streamed_into_zed_without_duplicate_user_message(self):
        sid = await self.start_proxy()
        await self.app.dispatch("sessions.prompt", {"id": sid, "text": "phone question"})
        await self.until(lambda: bool(self.app.permissions))
        permission = next(iter(self.app.permissions))
        await self.app.dispatch("permissions.resolve", {"id": permission, "optionId": "allow-once"})
        await self.until(lambda: self.app.sessions[sid].task.done())
        await asyncio.sleep(.05)
        updates = [x["params"]["update"] for x in self.messages() if x.get("method") == "session/update"]
        users = [x["content"]["text"] for x in updates if x.get("sessionUpdate") == "user_message_chunk"]
        self.assertEqual(["phone question"], users)
        self.assertIn("continued after approval", str(updates))
        # The phone controls phone-origin permissions; Zed only observes that turn.
        self.assertFalse(any(x.get("method") == "session/request_permission" for x in self.messages()))

    async def test_zed_prompt_and_approval_are_visible_in_phone_projection(self):
        sid = await self.start_proxy()
        task = asyncio.create_task(self.proxy.request({"jsonrpc": "2.0", "id": 3, "method": "session/prompt", "params": {"sessionId": sid, "prompt": [{"type": "text", "text": "desktop question"}]}}))
        await self.until(lambda: bool(self.proxy.permissions))
        request_id = next(iter(self.proxy.permissions))
        await self.proxy.request({"jsonrpc": "2.0", "id": request_id, "result": {"outcome": {"outcome": "selected", "optionId": "allow-once"}}})
        await asyncio.wait_for(task, 5)
        view = await self.app.dispatch("sessions.get", {"id": sid, "view": "turns"})
        self.assertEqual("desktop question", view["turns"][0]["user"])
        self.assertEqual("continued after approval", view["turns"][0]["answer"])
        self.assertTrue(any(x.get("id") == 3 and "result" in x for x in self.messages()))

    async def test_zed_load_replays_an_already_open_phone_session_once(self):
        await self.app.dispatch("sessions.open", {"id": "saved-zed-session", "cwd": str(self.root)})
        await self.start_proxy()
        self.output.seek(0); self.output.truncate()
        await self.proxy.request({"jsonrpc": "2.0", "id": 4, "method": "session/load", "params": {"sessionId": "saved-zed-session", "cwd": str(self.root), "mcpServers": []}})
        updates = [x["params"]["update"] for x in self.messages() if x.get("method") == "session/update"]
        self.assertEqual(2, len(updates))

    async def test_model_change_roundtrips_and_rejected_value_does_not_change_state(self):
        opened = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        self.assertEqual("fast", opened["configOptions"][0]["currentValue"])
        changed = await self.app.dispatch("sessions.configure", {"id": opened["id"], "configId": "test-model", "value": "deep"})
        self.assertEqual("Deep model", changed["model"])
        with self.assertRaises(RpcError):
            await self.app.dispatch("sessions.configure", {"id": opened["id"], "configId": "test-model", "value": "invented"})
        self.assertEqual("deep", self.app.sessions[opened["id"]].native["configOptions"][0]["currentValue"])

    async def test_settings_change_while_a_response_is_running(self):
        opened = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        sid = opened["id"]
        await self.app.dispatch("sessions.prompt", {"id": sid, "text": "long task"})
        await self.until(lambda: bool(self.app.permissions))
        self.assertFalse(self.app.sessions[sid].task.done())
        changed = await self.app.dispatch("sessions.configure", {"id": sid, "configId": "test-model", "value": "deep"})
        self.assertEqual("Deep model", changed["model"])
        await self.app.dispatch("sessions.configure", {"id": sid, "configId": "__mode", "value": "plan"})
        self.assertEqual({"test-model": "deep", "__mode": "plan"}, self.app.store.configs(sid))
        await self.app.dispatch("permissions.resolve", {"id": next(iter(self.app.permissions)), "optionId": "allow-once"})
        await self.until(lambda: self.app.sessions[sid].task.done())
        self.assertEqual("idle", self.app.sessions[sid].status)

    async def test_zed_list_includes_phone_sessions_with_activity_time(self):
        phone = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        draft = await self.app.dispatch("sessions.new", {"cwd": str(self.root), "draft": True})
        await self.app.dispatch("sessions.open", {"id": "saved-zed-session", "cwd": str(self.root)})
        await self.start_proxy()
        self.output.seek(0); self.output.truncate()
        await self.proxy.request({"jsonrpc": "2.0", "id": 5, "method": "session/list", "params": {}})
        listed = {x["sessionId"]: x for x in next(m for m in self.messages() if m.get("id") == 5)["result"]["sessions"]}
        self.assertIn(phone["id"], listed)
        self.assertNotIn(draft["id"], listed)
        self.assertNotIn("outside", listed)
        for item in listed.values():
            self.assertEqual(str(self.root), item["cwd"])
            datetime.fromisoformat(item["updatedAt"])  # Zed parses RFC 3339
        # Reopening on the phone must not make an old conversation look recently active.
        self.assertEqual("2026-01-02T03:04:05+00:00", listed["saved-zed-session"]["updatedAt"])

    async def test_three_user_shells_are_distinct_and_agent_terminal_is_hidden(self):
        shells = [await self.app.dispatch("terminals.create", {"cwd": str(self.root)}) for _ in range(3)]
        await self.app.terminals.create(str(self.root), ["/bin/sh", "-c", "sleep 2"], owner="agent")
        listed = await self.app.dispatch("terminals.list", {})
        self.assertEqual({s["id"] for s in shells}, {s["id"] for s in listed["terminals"]})
        await self.app.dispatch("terminals.rename", {"id": shells[1]["id"], "name": "build"})
        self.assertEqual("build", self.app.terminals.get(shells[1]["id"])["name"])
        await self.app.dispatch("terminals.close", {"id": shells[0]["id"]})
        self.assertEqual(2, len((await self.app.dispatch("terminals.list", {}))["terminals"]))

    async def test_folder_browser_shows_real_folders_and_respects_roots(self):
        (self.root / "not-a-repo").mkdir()
        (self.root / ".hidden").mkdir()
        (self.root / "escape").symlink_to(self.base)
        data = await self.app.dispatch("folders.list", {"path": str(self.root)})
        self.assertEqual(["not-a-repo"], [x["name"] for x in data["entries"]])
        self.assertIsNone(data["parent"])
        hidden = await self.app.dispatch("folders.list", {"path": str(self.root), "showHidden": True})
        self.assertIn(".hidden", [x["name"] for x in hidden["entries"]])

    async def test_checkpoint_restores_shell_identity_directory_and_scrollback(self):
        import base64
        checkpoint = self.app.state_dir / "terminal-checkpoint.json"
        checkpoint.write_text(json.dumps({"terminals": [{"id": "preserved-shell", "cwd": str(self.root), "name": "build",
            "data": base64.b64encode(b"previous terminal output\r\n").decode(), "offset": 100}]}))
        await restore(self.app)
        shell = self.app.terminals.get("preserved-shell")
        self.assertEqual("build", shell["name"])
        self.assertEqual(str(self.root), shell["cwd"])
        self.assertIn(b"previous terminal output", shell["buffer"])
        self.assertEqual(100, shell["offset"])
        self.assertFalse(checkpoint.exists())

    async def test_git_list_uses_repo_root_paths_when_working_inside_subfolder(self):
        subprocess.run(["git", "init", "-q", str(self.root)], check=True)
        folder = self.root / "nested"; folder.mkdir()
        file = folder / "new file.py"; file.write_text("new\n")
        result = await self.app.dispatch("git.files", {"cwd": str(folder)})
        self.assertEqual(str(file), result["files"][0]["path"])
        view = await self.app.dispatch("git.file", {"cwd": str(folder), "path": str(file)})
        self.assertEqual("new\n", view["content"])


class ZedSettingsTests(unittest.TestCase):
    def test_setup_preserves_comments_and_other_settings_and_is_repeatable(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); settings = root / "settings.json"
            original = '''{ // keep this comment
  "theme": "Custom { theme }", "agent_servers": {"existing": {"type":"registry"}},
  "font_size": 14,
}'''
            settings.write_text(original)
            added = install_zed(root / "state", Path("/source/server.py"), ["codex", "claude", "antigravity"], settings)
            self.assertEqual(3, len(added))
            parsed = parse_jsonc(settings)
            self.assertEqual("Custom { theme }", parsed["theme"])
            self.assertIn("// keep this comment", settings.read_text())
            self.assertEqual({"type": "registry"}, parsed["agent_servers"]["existing"])
            install_zed(root / "state", Path("/updated/server.py"), ["codex"], settings)
            again = parse_jsonc(settings)
            self.assertEqual("/updated/server.py", again["agent_servers"]["Pocket · Codex"]["args"][0])
            self.assertEqual(4, len(again["agent_servers"]))

    def test_setup_creates_agent_block_when_absent(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); settings = root / "settings.json"
            settings.write_text('{"font_size":14}')
            install_zed(root / "state", Path("/source/server.py"), ["codex"], settings)
            self.assertEqual(14, parse_jsonc(settings)["font_size"])


class DaemonLifecycleTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.state = Path(self.temp.name)
        (self.state / "config.json").write_text(json.dumps({"roots": [str(self.state)]}))
        self.script = Path(__file__).parents[1] / "pocket_ade.py"
        self.command = [sys.executable, str(self.script), "daemon", "--state-dir", str(self.state)]
        self.process = await asyncio.create_subprocess_exec(*self.command, stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.PIPE)
        for _ in range(100):
            if (self.state / "daemon.sock").exists(): break
            if self.process.returncode is not None: self.fail("daemon failed to start")
            await asyncio.sleep(.02)
        else: self.fail("daemon did not become ready")

    async def asyncTearDown(self):
        if self.process.returncode is None:
            self.process.terminate()
            try: await asyncio.wait_for(self.process.wait(), 5)
            except asyncio.TimeoutError: self.process.kill(); await self.process.wait()
        self.temp.cleanup()

    async def test_daemon_stops_even_with_a_connected_client(self):
        reader, writer = await asyncio.open_unix_connection(str(self.state / "daemon.sock"))
        writer.write(b'{"jsonrpc":"2.0","id":1,"method":"status","params":{}}\n')
        await writer.drain()
        self.assertIn("result", json.loads(await reader.readline()))
        self.process.terminate()
        await asyncio.wait_for(self.process.wait(), 5)
        self.assertEqual(b"", await reader.read())
        self.assertFalse((self.state / "daemon.sock").exists())
        writer.close(); await writer.wait_closed()

    async def test_second_daemon_does_not_erase_owner_pid(self):
        before = (self.state / "daemon.lock").read_text()
        duplicate = await asyncio.create_subprocess_exec(*self.command, stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.DEVNULL)
        await asyncio.wait_for(duplicate.wait(), 5)
        self.assertEqual(before, (self.state / "daemon.lock").read_text())
        self.assertEqual(str(self.process.pid), before)
