"""Conversations Pocket hands back to the agent when idle, so other programs can open them,
and phone files attached to a message."""
import asyncio
import base64
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

from server import acp_runtime
from server import pocket_ade
from server.pocket_ade import App, RpcError

FAKE = [sys.executable, str(Path(__file__).with_name("fake_acp.py"))]
PNG = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==")


class ReleaseTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "project"
        self.root.mkdir()
        self.env = patch.dict(os.environ, {"POCKET_TEST_ROOT": str(self.root)})
        self.env.start()
        self.app = App(self.base / "state", [self.root], agent_command=FAKE, agent_env=dict(os.environ))
        self.app.agents = {"claude": self.app.agent}

    async def asyncTearDown(self):
        await self.app.close()
        self.env.stop()
        self.temp.cleanup()

    async def finish_turn(self, sid):
        for _ in range(300):
            if self.app.permissions:
                break
            await asyncio.sleep(.01)
        await self.app.dispatch("permissions.resolve", {"id": next(iter(self.app.permissions)), "optionId": "allow-once"})
        await asyncio.wait_for(self.app.sessions[sid].task, 5)

    def texts(self, sid):
        return [e["payload"].get("content", {}).get("text") or e["payload"].get("text") for e in self.app.store.all_events(sid)]

    async def test_idle_conversation_is_released_and_reloaded_without_repeating_history(self):
        opened = await self.app.dispatch("sessions.open", {"id": "saved", "cwd": str(self.root), "view": "turns"})
        self.assertEqual(1, len(opened["turns"]))
        session = self.app.sessions["saved"]
        await self.app.release_idle()
        self.assertTrue(session.loaded, "a conversation in use must not be released right away")
        await self.app.release_idle(now=session.idle_since + 3600)
        self.assertFalse(session.loaded)
        before = self.texts("saved")
        await self.app.dispatch("sessions.prompt", {"id": "saved", "text": "after release"})
        self.assertTrue(session.loaded)
        await self.finish_turn("saved")
        after = self.texts("saved")
        self.assertEqual(before, after[:len(before)])
        self.assertEqual(1, after.count("previous answer"), "the reload's replay must not be recorded again")
        self.assertIn("continued after approval", after)
        view = await self.app.dispatch("sessions.get", {"id": "saved", "view": "turns"})
        self.assertEqual(["previous question", "after release"], [t["user"] for t in view["turns"]])

    def spy_status(self):
        seen, original = [], self.app.status

        def status(session, value, finished=False, **detail):
            seen.append((value, bool(finished)))
            return original(session, value, finished, **detail)
        self.app.status = status
        return seen

    async def until(self, predicate, seconds=5):
        for _ in range(int(seconds * 100)):
            if predicate():
                return
            await asyncio.sleep(.01)
        self.fail("timed out")

    async def test_background_work_keeps_claude_until_it_reports_and_its_answer_is_a_turn(self):
        sid = (await self.app.dispatch("sessions.new", {"cwd": str(self.root)}))["id"]
        session = self.app.sessions[sid]
        await self.app.dispatch("sessions.prompt", {"id": sid, "text": "background 0.5"})
        await asyncio.wait_for(session.task, 5)
        self.assertEqual(1, session.background)
        seen = self.spy_status()
        await self.app.release_idle(now=session.idle_since + pocket_ade.CLAUDE_RELEASE_AFTER + 60)
        self.assertTrue(session.loaded, "closing would kill the background task and the turn that answers it")
        await self.until(lambda: "WOKE" in self.texts(sid) and ("idle", True) in seen)
        self.assertEqual([("running", False), ("idle", True)], seen, "the phone must see the agent's own turn run and finish")
        self.assertEqual(0, session.background)
        await self.app.release_idle(now=session.idle_since + pocket_ade.CLAUDE_RELEASE_AFTER + 1)
        self.assertFalse(session.loaded)

    async def test_idle_claude_is_kept_longer_than_codex(self):
        await self.app.dispatch("sessions.open", {"id": "saved", "cwd": str(self.root)})
        session = self.app.sessions["saved"]
        await self.app.release_idle(now=session.idle_since + pocket_ade.RELEASE_AFTER + 60)
        self.assertTrue(session.loaded)
        session.agent = "codex"  # The same runtime stands in for Codex.
        self.app.agents["codex"] = self.app.agent
        await self.app.release_idle(now=session.idle_since + pocket_ade.RELEASE_AFTER)
        self.assertFalse(session.loaded, "Codex locks a loaded conversation against Zed and the CLI")

    async def test_scheduled_wakeup_keeps_claude_loaded(self):
        await self.app.dispatch("sessions.open", {"id": "saved", "cwd": str(self.root)})
        session = self.app.sessions["saved"]
        self.app.agent_update({"sessionId": "saved", "update": {"sessionUpdate": "tool_call", "toolCallId": "w",
            "_meta": {"claudeCode": {"toolName": "ScheduleWakeup"}}, "rawInput": {"delaySeconds": 3600}}})
        await self.app.release_idle(now=session.idle_since + pocket_ade.CLAUDE_RELEASE_AFTER + 60)
        self.assertTrue(session.loaded)

    async def test_conversation_continued_elsewhere_is_reloaded_before_pocket_uses_it(self):
        await self.app.dispatch("sessions.open", {"id": "saved", "cwd": str(self.root)})
        session = self.app.sessions["saved"]
        calls, call = [], self.app.agent.call

        async def spy(method, params, *a, **k):
            calls.append(method)
            return await call(method, params, *a, **k)
        self.app.agent.call = spy
        activity = {"engine": "claude", "status": "running", "cwd": str(self.root), "holder": "Claude CLI"}
        with patch.object(self.app.elsewhere, "scan", return_value={"saved": activity}):
            await self.app.watch_outside()
        self.assertTrue(session.stale)
        await self.app.dispatch("sessions.prompt", {"id": "saved", "text": "after the terminal"})
        self.assertEqual(["session/close", "session/load"], [m for m in calls if m in {"session/close", "session/load"}])
        self.assertFalse(session.stale)
        await self.finish_turn("saved")

    async def test_running_drafts_and_waiting_conversations_are_kept(self):
        draft = await self.app.dispatch("sessions.new", {"cwd": str(self.root), "draft": True})
        unused = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})  # As Zed creates them.
        live = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        await self.app.dispatch("sessions.prompt", {"id": live["id"], "text": "hello"})
        for _ in range(300):
            if self.app.permissions:
                break
            await asyncio.sleep(.01)
        far = asyncio.get_running_loop().time() + 10 ** 6
        with patch("server.pocket_ade.time.monotonic", return_value=far):
            await self.app.release_idle()
        self.assertTrue(self.app.sessions[draft["id"]].loaded)
        self.assertTrue(self.app.sessions[unused["id"]].loaded)
        self.assertTrue(self.app.sessions[live["id"]].loaded)
        await self.finish_turn(live["id"])

    async def test_explicit_open_of_released_conversation_reloads_history_with_new_epoch(self):
        first = await self.app.dispatch("sessions.open", {"id": "saved", "cwd": str(self.root), "view": "turns"})
        await self.app.release_idle(now=self.app.sessions["saved"].idle_since + 3600)
        again = await self.app.dispatch("sessions.open", {"id": "saved", "cwd": str(self.root), "view": "turns"})
        self.assertTrue(self.app.sessions["saved"].loaded)
        self.assertEqual([t["user"] for t in first["turns"]], [t["user"] for t in again["turns"]])
        self.assertNotEqual(first["epoch"], again["epoch"])

    async def test_conversation_open_elsewhere_names_the_program(self):
        with patch("server.pocket_ade.busy_holder", return_value=(4242, "Zed")), \
             patch("server.acp_runtime.busy_holder", return_value=(4242, "Zed")):
            with self.assertRaises(RpcError) as ctx:
                await self.app.dispatch("sessions.open", {"id": "held-elsewhere", "cwd": str(self.root)})
        self.assertIn("Zed(PID 4242)", str(ctx.exception))
        self.assertIn("Pocket · Claude", str(ctx.exception))
        self.assertNotIn("held-elsewhere", self.app.sessions)

    async def test_attachments_are_linked_and_photos_inlined(self):
        folder = Path((await self.app.dispatch("attachments.folder", {"cwd": str(self.root)}))["path"])
        self.assertEqual(self.root / ".pocket-attachments", folder)
        self.assertEqual("*", (folder / ".gitignore").read_text().splitlines()[-1])
        (folder / "shot.png").write_bytes(PNG)
        (folder / "notes.txt").write_text("hi")
        session = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        await self.app.dispatch("sessions.prompt", {"id": session["id"], "text": "", "attachments": [
            {"path": str(folder / "shot.png")}, {"path": str(folder / "notes.txt")}]})
        await self.finish_turn(session["id"])
        view = await self.app.dispatch("sessions.get", {"id": session["id"], "view": "turns"})
        turn = view["turns"][-1]
        self.assertEqual("첨부한 파일을 확인해 주세요.", turn["user"])
        self.assertEqual(["shot.png", "notes.txt"], turn["attachments"])
        self.assertEqual([str(folder / "shot.png"), str(folder / "notes.txt")], turn["attachmentPaths"])
        # The agent received the text, the photo inline, and a link to each file.
        self.assertIn("blocks:text,image,resource_link,resource_link", self.texts(session["id"]))
        echoed = [e["payload"]["content"] for e in self.app.store.all_events(session["id"]) if e["kind"] == "user_message_chunk" and e["payload"].get("content", {}).get("type") == "image"]
        self.assertEqual(1, len(echoed))
        self.assertNotIn("data", echoed[0], "photo bytes must not be stored with the conversation")

    async def test_attachments_must_be_files_inside_the_roots(self):
        session = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        outside = self.base / "secret.txt"
        outside.write_text("no")
        for bad in [[{"path": str(outside)}], [{"path": str(self.root)}], [{"path": str(self.root / "missing")}],
                    [{"path": str(outside)}] * 11]:
            with self.assertRaises(RpcError):
                await self.app.dispatch("sessions.prompt", {"id": session["id"], "text": "x", "attachments": bad})
        self.assertIsNone(self.app.sessions[session["id"]].task)
        with self.assertRaises(RpcError):
            await self.app.dispatch("attachments.folder", {"cwd": str(self.base)})


class HolderTests(unittest.TestCase):
    def test_codex_lock_holder_is_found_through_proc_locks(self):
        with tempfile.TemporaryDirectory() as home:
            folder = Path(home) / "thread-writer-locks"
            folder.mkdir()
            lock = folder / "abc.lock"
            lock.touch()
            import fcntl
            with lock.open("r") as f, patch.dict(os.environ, {"CODEX_HOME": home}):
                fcntl.flock(f, fcntl.LOCK_EX)
                self.assertEqual(os.getpid(), acp_runtime.codex_lock_pid("abc"))
                fcntl.flock(f, fcntl.LOCK_UN)
                self.assertIsNone(acp_runtime.codex_lock_pid("abc"))
            self.assertIsNone(acp_runtime.codex_lock_pid("missing"))

    def test_messages_only_for_busy_errors(self):
        self.assertIsNone(acp_runtime.explain_busy("codex", "x", RuntimeError("model not found")))
        with patch("server.acp_runtime.busy_holder", return_value=(None, None)):
            text = acp_runtime.explain_busy("codex", "x", RuntimeError("thread x already has an active writer"))
        self.assertIn("다른 프로그램", text)

    def test_codex_launcher_unloads_on_close(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            script = base / "node_modules/@agentclientprotocol/codex-acp/dist/index.js"
            launcher = base / "node_modules/@openai/codex/bin/codex.js"
            for f in (script, launcher):
                f.parent.mkdir(parents=True)
                f.write_text("")
            wrapper = acp_runtime.codex_release_wrapper(["/usr/bin/node", str(script)], {}, base)
            text = Path(wrapper).read_text()
            self.assertIn(f"exec /usr/bin/node {launcher}", text)
            self.assertIn("-c thread_unload_delay_secs=0", text)
            custom = acp_runtime.codex_release_wrapper(["/usr/bin/node", str(script)], {"CODEX_PATH": "/opt/my codex"}, base)
            self.assertIn("exec '/opt/my codex' \"$@\"", Path(custom).read_text())
            self.assertIsNone(acp_runtime.codex_release_wrapper(["/usr/bin/node", "/elsewhere/index.js"], {}, base))


if __name__ == "__main__":
    unittest.main()
