"""Turns that other programs on the PC run (Zed's own agents, a terminal CLI, the Codex app) reach the phone."""
import asyncio
import fcntl
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

from server import elsewhere
from server.pocket_ade import App, RpcError

FAKE = [sys.executable, str(Path(__file__).with_name("fake_acp.py"))]


def event(kind, **payload):
    return json.dumps({"timestamp": "2026-11-17T00:00:00Z", "type": "event_msg", "payload": {"type": kind, **payload}},
                      separators=(",", ":")) + "\n"


class CodexRolloutTests(unittest.TestCase):
    def test_newest_turn_event_wins_and_quoted_text_does_not_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "rollout.jsonl"
            path.write_text(json.dumps({"type": "session_meta", "payload": {"cwd": "/x"}}) + "\n" + event("task_started"))
            size, state, _ = elsewhere.codex_turn(path)
            self.assertEqual("running", state)
            # The agent talking about the marker is escaped text, not a turn event.
            with path.open("a") as f:
                f.write(json.dumps({"type": "response_item", "payload": {"text": '{"type":"task_complete"}' + "x" * 3_000_000}},
                                   separators=(",", ":")) + "\n")
            self.assertEqual("running", elsewhere.codex_turn(path)[1])
            with path.open("a") as f:
                f.write(event("task_complete", last_agent_message="고쳤어요. 테스트도 통과했어요."))
            self.assertEqual(("end_turn", "고쳤어요. 테스트도 통과했어요."), elsewhere.codex_turn(path)[1:])
            # Reading only the appended part finds nothing new.
            self.assertIsNone(elsewhere.codex_turn(path, path.stat().st_size)[1])
            self.assertEqual("end_turn", elsewhere.codex_turn(path, size)[1])


class ScanTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.env = patch.dict(os.environ, {"CLAUDE_CONFIG_DIR": str(self.base / "claude"), "CODEX_HOME": str(self.base / "codex")})
        self.env.start()
        self.holder = patch("server.elsewhere.describe_process", return_value="Zed")
        self.holder.start()
        self.scanner = elsewhere.Elsewhere()

    def tearDown(self):
        self.holder.stop()
        self.env.stop()
        self.temp.cleanup()

    def register(self, name, **data):
        folder = self.base / "claude/sessions"
        folder.mkdir(parents=True, exist_ok=True)
        (folder / f"{name}.json").write_text(json.dumps(data))

    def test_busy_claude_processes_are_found_once_alive(self):
        me, started = os.getpid(), elsewhere.process_start(os.getpid())
        self.register("busy", pid=me, procStart=started, sessionId="a", cwd="/w", status="busy")
        self.register("idle", pid=me, procStart=started, sessionId="b", cwd="/w", status="idle")
        self.register("reused", pid=me, procStart="1", sessionId="c", cwd="/w", status="busy")
        self.register("waiting", pid=me, procStart=started, sessionId="d", cwd="/w", status="waiting", waitingFor="approve Bash")
        self.register("broken", pid="x")
        found = self.scanner.scan()
        self.assertEqual({"a", "d"}, set(found))
        self.assertEqual(("running", "Zed", "/w"), (found["a"]["status"], found["a"]["holder"], found["a"]["cwd"]))
        self.assertEqual(("permission", "approve Bash"), (found["d"]["status"], found["d"]["waiting"]))
        # Pocket's own agents are not "elsewhere".
        self.scanner.holders.clear()
        with patch("server.elsewhere.describe_process", return_value=None):
            self.assertEqual({}, self.scanner.scan())

    def test_claude_turn_that_ends_reports_its_answer(self):
        me, started = os.getpid(), elsewhere.process_start(os.getpid())
        transcript = self.base / "claude/projects/-w/a.jsonl"
        transcript.parent.mkdir(parents=True)
        transcript.write_text(json.dumps({"type": "assistant", "message": {"content": [{"type": "text", "text": "끝났어요."}]}}) + "\n"
                              + json.dumps({"type": "assistant", "message": {"content": [{"type": "tool_use", "name": "Bash"}]}}) + "\n")
        activity = {"engine": "claude", "pid": me, "started": started}
        self.assertEqual((True, "end_turn", "끝났어요."), self.scanner.ended("a", activity))
        self.assertEqual((False, "", ""), self.scanner.ended("a", {**activity, "started": "1"}), "the program quit mid-turn")

    def test_codex_thread_loaded_elsewhere_runs_until_its_turn_completes(self):
        locks = self.base / "codex/thread-writer-locks"
        locks.mkdir(parents=True)
        rollout = self.base / "codex/sessions/2026/11/17/rollout-2026-11-17T01-00-00-t1.jsonl"
        rollout.parent.mkdir(parents=True)
        rollout.write_text(json.dumps({"type": "session_meta", "payload": {"cwd": "/w"}}) + "\n" + event("task_started"))
        (locks / ".coordination.lock").touch()
        lock = locks / "t1.lock"
        lock.touch()
        with lock.open("r") as f:
            self.assertEqual({}, self.scanner.scan(), "not loaded by anyone")
            fcntl.flock(f, fcntl.LOCK_EX)
            found = self.scanner.scan()
            self.assertEqual({"t1"}, set(found))
            self.assertEqual(("codex", "running", "/w", "Zed"), tuple(found["t1"][k] for k in ("engine", "status", "cwd", "holder")))
            with rollout.open("a") as out:
                out.write(event("turn_aborted"))
            self.assertEqual({}, self.scanner.scan())
            self.assertEqual((True, "cancelled", ""), self.scanner.ended("t1", found["t1"]))


class OutsideActivityTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "project"
        self.root.mkdir()
        self.env = patch.dict(os.environ, {"POCKET_TEST_ROOT": str(self.root)})
        self.env.start()
        self.app = App(self.base / "state", [self.root], agent_command=FAKE, agent_env=dict(os.environ))
        self.app.agents = {"claude": self.app.agent}
        self.events = []
        self.app.broadcast = lambda kind, payload: self.events.append((kind, payload))
        self.running = {}
        self.app.elsewhere.scan = lambda: dict(self.running)
        self.app.elsewhere.ended = lambda sid, activity: (True, "end_turn", "다 고쳤어요. 이제 휴대폰에도 떠요.")

    async def asyncTearDown(self):
        await self.app.close()
        self.env.stop()
        self.temp.cleanup()

    def statuses(self):
        return [(p["sessionId"], p["status"], p.get("elsewhere"), "finished" in p) for kind, p in self.events if kind == "status"]

    async def listed(self, sid):
        return next(x for x in (await self.app.dispatch("sessions.all", {}))["sessions"] if x["id"] == sid)

    async def test_turn_in_zed_shows_as_running_then_as_an_unread_result(self):
        self.running["saved-zed-session"] = {"engine": "claude", "status": "running", "cwd": str(self.root), "holder": "Zed"}
        await self.app.watch_outside()
        await self.app.watch_outside()  # No change, no second event.
        self.assertEqual([("saved-zed-session", "running", "Zed", False)], self.statuses())
        row = await self.listed("saved-zed-session")
        self.assertEqual(("running", "Zed", "Saved Zed conversation"), (row["status"], row["elsewhere"], row["title"]))
        with self.assertRaises(RpcError) as ctx:
            await self.app.dispatch("sessions.open", {"id": "saved-zed-session", "cwd": str(self.root)})
        self.assertIn("Zed에서 작업 중", str(ctx.exception))

        self.running.clear()
        await self.app.watch_outside()
        self.assertEqual(("saved-zed-session", "saved", "Zed", True), self.statuses()[-1])
        self.assertEqual("다 고쳤어요.", self.events[-1][1]["answer"])
        row = await self.listed("saved-zed-session")
        self.assertEqual("saved", row["status"], "the cached agent list must not keep the overlay")
        self.assertEqual(self.events[-1][1]["finished"], row["finished"])

    async def test_new_conversation_is_listed_before_the_agent_lists_it(self):
        await self.app.dispatch("sessions.all", {})
        self.running["brand-new"] = {"engine": "claude", "status": "permission", "cwd": str(self.root), "holder": "터미널의 Claude Code",
                                     "waiting": "approve Bash"}
        await self.app.watch_outside()
        self.assertNotIn("claude", self.app.list_cache, "a conversation the cached list lacks refreshes it")
        self.assertEqual({"kind": "permission", "title": "approve Bash"}, self.events[-1][1]["waiting"])
        row = await self.listed("brand-new")
        self.assertEqual(("permission", "project", "claude"), (row["status"], row["title"], row["agent"]))

    async def test_pocket_own_turns_and_folders_outside_the_roots_are_ignored(self):
        session = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        self.app.sessions[session["id"]].status = "running"
        self.running[session["id"]] = {"engine": "claude", "status": "running", "cwd": str(self.root), "holder": "Zed"}
        self.running["private"] = {"engine": "claude", "status": "running", "cwd": str(self.base), "holder": "Zed"}
        self.events.clear()
        await self.app.watch_outside()
        self.assertEqual({}, self.app.outside)
        self.assertEqual([], self.statuses())

    async def test_program_that_quits_mid_turn_reports_no_result(self):
        self.running["saved-zed-session"] = {"engine": "claude", "status": "running", "cwd": str(self.root), "holder": "Zed"}
        await self.app.watch_outside()
        self.running.clear()
        self.app.elsewhere.ended = lambda sid, activity: (False, "", "")
        await self.app.watch_outside()
        self.assertEqual(("saved-zed-session", "saved", "Zed", False), self.statuses()[-1])
        self.assertNotIn("saved-zed-session", self.app.outside_finished)

    async def test_daemon_polls_while_running(self):
        self.running["saved-zed-session"] = {"engine": "claude", "status": "running", "cwd": str(self.root), "holder": "Zed"}
        self.app.start()
        for _ in range(200):
            if self.app.outside:
                break
            await asyncio.sleep(.01)
        self.assertIn("saved-zed-session", self.app.outside)


if __name__ == "__main__":
    unittest.main()
