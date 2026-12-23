import asyncio
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest

from server.pocket_ade import App, HANDOFF_REQUEST, RpcError
from server.views import Conversation


class ContextProjectionTests(unittest.TestCase):
    def setUp(self):
        self.view = Conversation()

    def add(self, kind, /, **payload):
        event = {"id": self.view.cursor + 1, "kind": kind, "payload": payload, "created": 1000 + self.view.cursor}
        self.view.apply(event)
        return event

    def test_usage_and_compaction_metadata_never_create_chat_turns(self):
        events = [self.add("usage_update", used=85000, size=100000),
                  self.add("compaction_update", compactionId="c1", status="in_progress"),
                  self.add("compaction_summary_chunk", content={"text": "not a new assistant turn"}),
                  self.add("compaction_update", compactionId="c1", status="completed"),
                  self.add("usage_update", used=17000, size=100000)]
        self.assertEqual([], self.view.turns)
        self.assertEqual(17000, self.view.usage["used"])
        self.assertEqual("completed", self.view.compaction["status"])
        restored = Conversation()
        for event in events:
            restored.apply(event)
        self.assertEqual(self.view.usage, restored.usage)
        self.assertEqual(self.view.compaction, restored.compaction)

    def test_invalid_usage_does_not_replace_a_real_measurement(self):
        self.add("usage_update", used=950, size=1000)
        for used, size in [(0, 0), (-1, 10), (False, 100), (10, True), (2.5, 10), (3, "10")]:
            self.add("usage_update", used=used, size=size)
        self.assertEqual((950, 1000), (self.view.usage["used"], self.view.usage["size"]))
        self.add("usage_update", used=0, size=1000)
        self.assertEqual(0, self.view.usage["used"])

    def test_wheel_bounds_thoughts_and_narration_without_losing_originals(self):
        self.add("submitted", text="고쳐 줘")
        thought = "published thought " * 150
        self.add("agent_thought_chunk", content={"text": thought})
        for i in range(30):
            self.add("agent_message_chunk", content={"text": f"단계 {i}를 확인합니다."})
            self.add("tool_call", toolCallId=str(i), kind="execute", rawInput={"command": "DO_NOT_SHOW"})
        self.add("agent_message_chunk", content={"text": "최종 응답입니다."})
        self.add("turn_complete", stopReason="end_turn")
        turn = self.view.page()["turns"][0]
        self.assertEqual(24, len(turn["palette"]))
        self.assertEqual(30, turn["paletteCount"])
        self.assertEqual(thought[-700:], turn["thought"])
        self.assertEqual("2", turn["thoughtAt"])
        self.assertNotIn("DO_NOT_SHOW", json.dumps(turn["palette"]))
        self.assertNotIn("최종 응답입니다.", [s["text"] for s in turn["palette"]])
        activity = self.view.activity(turn["id"])["activity"]
        self.assertEqual(thought, activity[0]["text"])
        self.assertEqual(30, len(self.view.steps(turn["id"])["palette"]))


class HandoffTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "project"
        self.root.mkdir()
        self.app = App(self.base / "state", [self.root],
                       agent_command=[sys.executable, str(Path(__file__).with_name("fake_acp.py"))],
                       agent_env={**os.environ, "POCKET_TEST_ROOT": str(self.root)})
        self.app.agents = {"claude": self.app.agent}
        self.source = await self.app.dispatch("sessions.open", {"id": "saved", "cwd": str(self.root), "view": "turns"})

    async def asyncTearDown(self):
        await self.app.close()
        self.temp.cleanup()

    async def await_permission(self):
        for _ in range(200):
            if self.app.permissions:
                return
            await asyncio.sleep(.01)
        self.fail("permission request did not reach the user")

    async def prepare(self):
        result = await self.app.dispatch("sessions.handoff.prepare", {"id": "saved"})
        await self.await_permission()
        await self.app.dispatch("permissions.resolve", {"id": next(iter(self.app.permissions)), "optionId": "allow-once"})
        await asyncio.wait_for(self.app.sessions["saved"].task, 5)
        return result

    async def test_reviewed_handoff_starts_a_distinct_session_with_the_same_settings(self):
        await self.app.dispatch("sessions.configure", {"id": "saved", "configId": "test-model", "value": "deep"})
        prepared = await self.prepare()
        self.assertEqual({"saved"}, set(self.app.sessions), "preparing must not start a new session")
        view = await self.app.dispatch("sessions.get", {"id": "saved", "view": "turns"})
        self.assertEqual(HANDOFF_REQUEST, view["turns"][-1]["user"])
        self.assertEqual("continued after approval", view["turns"][-1]["answer"])
        edited = "목표: 링 개선. 완료: 레이아웃 변경. 다음: 작은 화면 검증."
        started = await self.app.dispatch("sessions.handoff.start", {"id": "saved", "turnId": prepared["turnId"], "text": edited})
        self.assertNotEqual("saved", started["id"])
        self.assertEqual(str(self.root), started["cwd"])
        self.assertEqual("claude", started["agent"])
        self.assertEqual("Deep model", started["model"])
        self.assertEqual(edited, started["turns"][0]["user"])
        self.assertEqual(2, len(self.app.projection("saved").turns))
        self.assertEqual("saved", self.app.store.marks()[started["id"]]["parent"], "a continuation files itself under its source")
        await self.await_permission()
        self.assertEqual("permission", self.app.sessions[started["id"]].status)
        await self.app.dispatch("permissions.resolve", {"id": next(iter(self.app.permissions)), "optionId": "reject-once"})
        await asyncio.wait_for(self.app.sessions[started["id"]].task, 5)

    async def test_invalid_review_and_unrelated_turn_cannot_create_sessions(self):
        prepared = await self.prepare()
        for tid, text in [(prepared["turnId"], ""), (prepared["turnId"], "x" * 200001), (self.source["turns"][0]["id"], "summary")]:
            with self.assertRaises(RpcError):
                await self.app.dispatch("sessions.handoff.start", {"id": "saved", "turnId": tid, "text": text})
            self.assertEqual({"saved"}, set(self.app.sessions))

    async def test_busy_and_cancelled_preparation_never_start_a_target(self):
        prepared = await self.app.dispatch("sessions.handoff.prepare", {"id": "saved"})
        await self.await_permission()
        with self.assertRaises(RpcError):
            await self.app.dispatch("sessions.handoff.prepare", {"id": "saved"})
        with self.assertRaises(RpcError):
            await self.app.dispatch("sessions.handoff.start", {"id": "saved", "turnId": prepared["turnId"], "text": "summary"})
        await self.app.dispatch("sessions.cancel", {"id": "saved"})
        await asyncio.wait_for(self.app.sessions["saved"].task, 5)
        with self.assertRaises(RpcError):
            await self.app.dispatch("sessions.handoff.start", {"id": "saved", "turnId": prepared["turnId"], "text": "summary"})
        self.assertEqual({"saved"}, set(self.app.sessions))

    async def test_context_replays_from_saved_events_and_new_sessions_start_unknown(self):
        self.app.agent_update({"sessionId": "saved", "update": {"sessionUpdate": "usage_update", "used": 92000, "size": 100000}})
        self.app.projections.pop("saved")
        view = await self.app.dispatch("sessions.get", {"id": "saved", "view": "turns"})
        self.assertEqual(92000, view["context"]["used"])
        target = await self.app.dispatch("sessions.new", {"cwd": str(self.root), "view": "turns"})
        self.assertIsNone(target["context"])


if __name__ == "__main__":
    unittest.main()
