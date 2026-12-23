import asyncio
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from server.common import parse_jsonc
from server.pocket_ade import ACP, App, Files, RpcError, Store


class FileTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "projects"
        self.root.mkdir()
        self.files = Files([self.root])

    def tearDown(self):
        self.temp.cleanup()

    def test_parent_and_symlink_escape_are_rejected(self):
        outside = self.base / "private.txt"
        outside.write_text("private")
        (self.root / "link").symlink_to(outside)
        for path in [str(self.root / "../private.txt"), str(self.root / "link")]:
            with self.assertRaises(RpcError):
                self.files.read(path)
        self.assertEqual([], self.files.list(str(self.root))["entries"])

    def test_conflict_keeps_new_pc_content(self):
        path = self.root / "a.py"
        path.write_text("before\n")
        opened = self.files.read(str(path))
        path.write_text("PC changed this\n")
        with self.assertRaises(RpcError) as ctx:
            self.files.write(str(path), "phone content", opened["sha256"])
        self.assertEqual(-32009, ctx.exception.code)
        self.assertEqual("PC changed this\n", path.read_text())

    def test_successful_save_preserves_permissions(self):
        path = self.root / "script.py"
        path.write_text("a\n")
        path.chmod(0o755)
        opened = self.files.read(str(path))
        result = self.files.write(str(path), "안녕\r\n", opened["sha256"])
        self.assertEqual(hashlib.sha256("안녕\r\n".encode()).hexdigest(), result["sha256"])
        self.assertEqual(0o755, path.stat().st_mode & 0o777)

    def test_binary_and_large_files_are_not_edited(self):
        path = self.root / "data"
        for content in [b"\x00binary", b"x" * (2 * 1024 * 1024 + 1)]:
            path.write_bytes(content)
            with self.assertRaises(RpcError):
                self.files.read(str(path))

    def test_jsonc_does_not_mangle_strings(self):
        path = self.base / "settings.json"
        path.write_text('''{ // comment
            "url": "https://example.test/a,}", /* comment */
            "env": {"value": "a//b/*c*/",},
        }''')
        self.assertEqual({"url": "https://example.test/a,}", "env": {"value": "a//b/*c*/"}}, parse_jsonc(path))


class BackendTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "project with spaces"
        self.root.mkdir()
        self.state = self.base / "state"
        self.app = App(self.state, [self.root],
            agent_command=[sys.executable, str(Path(__file__).with_name("fake_acp.py"))],
            agent_env={**os.environ, "POCKET_TEST_ROOT": str(self.root)})
        self.sock = self.base / "rpc.sock"
        self.server = await asyncio.start_unix_server(self.app.handle, path=str(self.sock))

    async def asyncTearDown(self):
        self.server.close()
        await self.server.wait_closed()
        await self.app.close()
        self.temp.cleanup()

    async def until(self, predicate):
        for _ in range(200):
            if predicate():
                return
            await asyncio.sleep(.01)
        self.fail("timed out waiting for async state")

    async def test_saved_zed_sessions_load_and_replay(self):
        listed = await self.app.dispatch("sessions.list", {"cwd": str(self.root)})
        self.assertEqual(["saved-zed-session"], [s["id"] for s in listed["sessions"]])
        opened = await self.app.dispatch("sessions.open", {"id": "saved-zed-session", "cwd": str(self.root)})
        self.assertTrue(self.app.agent.ready)
        runtime_pid = self.app.agent.process.pid
        self.assertEqual(["user_message_chunk", "agent_message_chunk"], [e["kind"] for e in opened["events"]])
        # Opening twice while a runtime exists must not replay duplicate history.
        again = await self.app.dispatch("sessions.open", {"id": "saved-zed-session", "cwd": str(self.root)})
        self.assertEqual(2, len(again["events"]))
        self.assertEqual(runtime_pid, self.app.agent.process.pid)

    async def test_failed_history_load_restores_previous_projection(self):
        self.app.store.add("broken", "submitted", {"text": "keep me"})
        errors = []
        loop = asyncio.get_running_loop()
        previous = loop.get_exception_handler()
        loop.set_exception_handler(lambda _, context: errors.append(context))
        try:
            with self.assertRaises(RpcError):
                await self.app.dispatch("sessions.open", {"id": "broken", "cwd": str(self.root)})
            await asyncio.sleep(.1)  # A partial replay's queued notification outlives rollback.
            self.assertEqual([], errors)
        finally:
            loop.set_exception_handler(previous)
        self.assertEqual("keep me", self.app.store.events("broken")[0]["payload"]["text"])

    async def test_removed_agent_is_replaced_before_new_session(self):
        old = self.base / "old-agent.py"
        new = self.base / "new-agent.py"
        for script in (old, new):
            shutil.copyfile(Path(__file__).with_name("fake_acp.py"), script)
        self.app.agent.command = None
        with patch("server.acp_runtime.discover_agent", return_value=([sys.executable, str(old)], self.app.agent.env)) as discover:
            first = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
            pid = self.app.agent.process.pid
            old.unlink()  # Zed removes the previous installation after an update.
            discover.return_value = ([sys.executable, str(new)], self.app.agent.env)
            reopened = await self.app.dispatch("sessions.open", {"id": first["id"], "cwd": str(self.root)})
            self.assertNotEqual(pid, self.app.agent.process.pid)
            self.assertEqual("idle", reopened["status"])
            self.assertEqual(2, len(reopened["events"]))
            second = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
            self.assertNotEqual(first["id"], second["id"])

    async def test_agent_update_waits_for_permission_and_running_turn(self):
        script = self.base / "agent.py"
        shutil.copyfile(Path(__file__).with_name("fake_acp.py"), script)
        self.app.agent.command = [sys.executable, str(script)]
        opened = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        sid = opened["id"]
        pid = self.app.agent.process.pid
        await self.app.dispatch("sessions.prompt", {"id": sid, "text": "keep running"})
        await self.until(lambda: bool(self.app.permissions))
        replacement = script.with_suffix(".new")
        replacement.write_text(script.read_text() + "\n# updated installation\n")
        replacement.replace(script)
        await self.app.agent.start()
        self.assertEqual(pid, self.app.agent.process.pid)
        self.assertFalse(next(iter(self.app.permissions.values()))["future"].done())
        await self.app.dispatch("permissions.resolve", {"id": next(iter(self.app.permissions)), "option": "allow-once"})
        await self.until(lambda: self.app.sessions[sid].task.done() and not self.app.agent.incoming)
        await self.app.dispatch("sessions.prompt", {"id": sid, "text": "continue after update"})
        self.assertNotEqual(pid, self.app.agent.process.pid)
        await self.until(lambda: bool(self.app.permissions))
        await self.app.dispatch("permissions.resolve", {"id": next(iter(self.app.permissions)), "option": "allow-once"})
        await self.until(lambda: self.app.sessions[sid].task.done())
        reopened = await self.app.dispatch("sessions.open", {"id": sid, "cwd": str(self.root)})
        self.assertEqual("idle", reopened["status"])

    async def test_agent_process_restart_reloads_saved_history(self):
        args = {"id": "saved-zed-session", "cwd": str(self.root)}
        await self.app.dispatch("sessions.open", args)
        await self.app.agent.close()
        self.assertEqual("disconnected", self.app.sessions["saved-zed-session"].status)
        reopened = await self.app.dispatch("sessions.open", args)
        self.assertEqual("idle", reopened["status"])
        self.assertEqual(2, len(reopened["events"]))

    async def test_provider_sessions_are_listed_separately(self):
        self.app.agents["codex"] = ACP(self.app,
            [sys.executable, str(Path(__file__).with_name("fake_acp.py"))],
            {**os.environ, "POCKET_TEST_ROOT": str(self.root)}, provider="codex")
        claude = await self.app.dispatch("sessions.new", {"cwd": str(self.root), "agent": "claude"})
        codex = await self.app.dispatch("sessions.new", {"cwd": str(self.root), "agent": "codex"})
        listed = await self.app.dispatch("sessions.list", {"cwd": str(self.root), "agent": "codex"})
        ids = {s["id"] for s in listed["sessions"]}
        self.assertIn(codex["id"], ids)
        self.assertNotIn(claude["id"], ids)

    async def test_permission_stays_pending_after_phone_disconnect(self):
        opened = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        sid = opened["id"]
        reader, writer = await asyncio.open_unix_connection(str(self.sock))
        writer.write((json.dumps({"jsonrpc": "2.0", "id": 1, "method": "sessions.prompt", "params": {"id": sid, "text": "Do work"}}) + "\n").encode())
        await writer.drain()
        await self.until(lambda: bool(self.app.permissions))
        writer.close()
        await writer.wait_closed()
        await asyncio.sleep(.05)
        self.assertFalse(self.app.sessions[sid].task.done())
        state = await self.app.dispatch("sessions.get", {"id": sid})
        self.assertEqual("permission", state["status"])
        permission = state["permissions"][0]
        with self.assertRaises(RpcError):
            await self.app.dispatch("permissions.resolve", {"id": permission["id"], "optionId": "invented"})
        await self.app.dispatch("permissions.resolve", {"id": permission["id"], "optionId": "allow-once"})
        await self.until(lambda: self.app.sessions[sid].task.done())
        self.assertEqual("idle", self.app.sessions[sid].status)
        self.assertIn("continued after approval", str(self.app.store.events(sid)))
        done = [e["payload"] for e in self.app.store.events(sid) if e["kind"] == "turn_complete"][-1]
        self.assertEqual({"totalTokens": 900, "inputTokens": 850, "outputTokens": 50}, done["usage"])
        self.assertEqual({"total": 900, "input": 850, "output": 50, "exact": True}, self.app.projection(sid).page()["turns"][-1]["tokens"])

    async def test_finished_turn_is_stamped_for_the_sidebar(self):
        sid = (await self.app.dispatch("sessions.new", {"cwd": str(self.root)}))["id"]
        events = []
        broadcast = self.app.broadcast
        self.app.broadcast = lambda kind, payload: (events.append((kind, payload)), broadcast(kind, payload))
        await self.app.dispatch("sessions.prompt", {"id": sid, "text": "Do work"})
        await self.until(lambda: bool(self.app.permissions))
        row = lambda: next(r for r in self.app.store.sessions() if r["id"] == sid)
        self.assertEqual(0, row()["finished"])  # Waiting for approval is not a result.
        await self.app.dispatch("permissions.resolve", {"id": next(iter(self.app.permissions)), "optionId": "allow-once"})
        await self.until(lambda: self.app.sessions[sid].task.done())
        statuses = [p for kind, p in events if kind == "status" and p["sessionId"] == sid]
        self.assertEqual(["permission", "running", "idle"], [p["status"] for p in statuses][-3:])
        self.assertEqual("permission", statuses[-3]["waiting"]["kind"])  # Worded in the phone's notification.
        self.assertTrue(statuses[-3]["waiting"]["title"])
        self.assertEqual("end_turn", statuses[-1]["stop"])
        self.assertIn("continued after approval", statuses[-1]["answer"])
        self.assertNotIn("finished", statuses[-2])
        self.assertEqual(row()["finished"], statuses[-1]["finished"])
        self.assertGreater(row()["finished"], 0)

    async def test_busy_session_rejects_second_prompt_and_can_cancel(self):
        session = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        await self.app.dispatch("sessions.prompt", {"id": session["id"], "text": "one"})
        with self.assertRaises(RpcError):
            await self.app.dispatch("sessions.prompt", {"id": session["id"], "text": "two"})
        await self.until(lambda: bool(self.app.permissions))
        await self.app.dispatch("sessions.cancel", {"id": session["id"]})
        await self.until(lambda: self.app.sessions[session["id"]].task.done())

    async def test_terminal_survives_client_disconnect_and_accepts_input(self):
        terminal = await self.app.dispatch("terminals.create", {"cwd": str(self.root)})
        tid = terminal["id"]
        r, w = await asyncio.open_unix_connection(str(self.sock))
        w.close()
        await w.wait_closed()
        await self.app.dispatch("terminals.write", {"id": tid, "data": "printf 'POCKET_TERMINAL_OK\\n'\n"})
        import base64
        await self.until(lambda: b"POCKET_TERMINAL_OK" in base64.b64decode(self.app.terminals.output(tid)["data"]))
        self.assertIsNone(self.app.terminals.get(tid)["process"].returncode)
        await self.app.dispatch("terminals.resize", {"id": tid, "cols": 45, "rows": 18})

    async def test_git_diff_reports_pc_changes_with_spaces_in_path(self):
        subprocess.run(["git", "init", "-q", str(self.root)], check=True)
        subprocess.run(["git", "-C", str(self.root), "config", "user.email", "test@example.test"], check=True)
        subprocess.run(["git", "-C", str(self.root), "config", "user.name", "Test"], check=True)
        path = self.root / "file with spaces.py"
        path.write_text("old\n")
        subprocess.run(["git", "-C", str(self.root), "add", "."], check=True)
        subprocess.run(["git", "-C", str(self.root), "commit", "-qm", "initial"], check=True)
        path.write_text("new\n")
        result = await self.app.dispatch("git.file", {"cwd": str(self.root), "path": str(path)})
        self.assertEqual("diff", result["kind"])
        self.assertIn("+new", result["content"])
        self.assertIn("-old", result["content"])


class PersistenceTests(unittest.TestCase):
    def test_history_survives_restart_without_claiming_task_is_still_running(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "state.sqlite3"
            store = Store(path)
            store.session("id", tmp, "work", "running")
            event = store.add("id", "submitted", {"text": "saved"})
            store.db.close()
            restarted = Store(path)
            self.assertEqual("disconnected", restarted.sessions()[0]["status"])
            self.assertEqual("saved", restarted.events("id")[0]["payload"]["text"])
            self.assertEqual([], restarted.events("id", event["id"]))
            restarted.db.close()

    def test_events_commit_without_waiting_for_fsync(self):
        # Reopening a conversation records its replayed history one commit per event; FULL took ~6 ms each.
        with tempfile.TemporaryDirectory() as tmp:
            store = Store(Path(tmp) / "state.sqlite3")
            self.assertEqual("wal", store.db.execute("PRAGMA journal_mode").fetchone()[0])
            self.assertEqual(1, store.db.execute("PRAGMA synchronous").fetchone()[0])  # NORMAL
            store.db.close()


if __name__ == "__main__":
    unittest.main()
