"""Steps: the short progress labels the phone's status toast shows instead of tool logs."""
import unittest

from server import pocket_ade
from server.views import Conversation, activity_list, first_sentence, prompt_usage


class StepTests(unittest.TestCase):
    def setUp(self):
        self.view = Conversation()
        self.clock = 1000.0

    def add(self, event, /, seconds=1.0, **payload):
        self.clock += seconds
        self.view.apply({"id": self.view.cursor + 1, "kind": event, "payload": payload, "created": self.clock})

    def turn(self):
        return self.view.page()["turns"][-1]

    def steps(self):
        return self.view.steps(self.turn()["id"])["steps"]

    def test_narration_labels_steps_and_tools_are_only_counted(self):
        self.add("submitted", text="고쳐 줘")
        self.add("agent_thought_chunk", content={"text": "hmm"})
        self.add("agent_message_chunk", content={"text": "먼저 **화면 코드**를 살펴보겠습니다. 그 다음"})
        self.add("agent_message_chunk", content={"text": " 고칩니다."})
        self.add("tool_call", toolCallId="r1", kind="read", title="Read a.kt", locations=[{"path": "/p/a.kt"}])
        self.add("tool_call", toolCallId="r2", kind="read", title="Read b.kt", rawInput={"file_path": "/p/b.kt"})
        self.add("agent_message_chunk", content={"text": "수정하고 테스트합니다."})
        self.add("tool_call", toolCallId="e1", kind="edit", title="Edit", rawInput={})
        self.add("tool_call_update", toolCallId="e1", rawInput={"file_path": "/p/a.kt", "old": "SECRET_OLD"}, status="completed")
        self.add("tool_call", toolCallId="x1", kind="execute", title="./gradlew test --secret-flag")
        self.add("tool_call_update", toolCallId="x1", status="failed", rawOutput="BUILD FAILED")
        self.add("agent_message_chunk", content={"text": "## 정리\n\n테스트 하나가 실패했습니다."})
        self.add("turn_complete", seconds=2.5, stopReason="end_turn")

        steps = self.steps()
        self.assertEqual(["먼저 화면 코드를 살펴보겠습니다.", "수정하고 테스트합니다.", "정리"], [s["label"] for s in steps])
        self.assertEqual(["읽기 2", "수정 1 · 명령 1 · 실패 1", ""], [s["detail"] for s in steps])
        self.assertEqual(["done", "done", "done"], [s["state"] for s in steps])
        self.assertEqual("r1", steps[0]["at"])
        # Commands, inputs and outputs never reach the toast.
        self.assertNotIn("gradlew", repr(steps))
        self.assertNotIn("SECRET_OLD", repr(steps))

        turn = self.turn()
        self.assertEqual(3, turn["stepCount"])
        self.assertEqual("정리", turn["step"]["label"])
        self.assertEqual({"seconds": 13.5, "edited": 1, "commands": 1, "tools": 4, "failed": 1, "stop": "end_turn"}, turn["report"])
        self.assertIsNone(turn["tokens"])  # The agent reported no usage.

    def test_context_updates_are_not_prompt_usage(self):
        self.add("submitted", text="고쳐 줘")
        for used in (1000, 1100, 1100):
            self.add("usage_update", used=used, size=1000000, _meta={"_claude/model": "m"})
        self.add("agent_message_chunk", content={"text": "원인을 찾았습니다."})
        self.add("tool_call", toolCallId="r1", kind="read")
        self.add("tool_call_update", toolCallId="r1", status="completed")
        self.add("usage_update", used=27000, size=1000000)
        self.add("agent_message_chunk", content={"text": "고칩니다."})
        self.assertIsNone(self.turn()["tokens"])
        self.assertEqual(27000, self.view.usage["used"])
        for step in self.turn()["palette"] + self.steps():
            self.assertNotIn("tokens", step)

        self.add("turn_complete", usage={"totalTokens": 27759, "inputTokens": 240,
            "outputTokens": 255, "cachedReadTokens": 27264, "cachedWriteTokens": 0})
        expected = {"total": 27759, "input": 240, "output": 255, "cachedRead": 27264,
                    "cachedWrite": 0, "exact": True}
        self.assertEqual(expected, self.turn()["tokens"])
        self.add("usage_update", used=90000, size=1000000)
        self.assertEqual(expected, self.turn()["tokens"])
        self.assertEqual(90000, self.view.usage["used"])
        for step in self.turn()["palette"] + self.steps():
            self.assertNotIn("tokens", step)

    def test_missing_usage_stays_unknown_on_completion_or_error(self):
        self.add("submitted", text="first")
        self.add("turn_complete", usage={"totalTokens": 100, "outputTokens": 10})
        for ending in ("turn_complete", "error"):
            self.add("submitted", text="next")
            self.add("usage_update", used=30000, size=400000)
            self.add("agent_message_chunk", content={"text": "살펴봅니다."})
            self.add(ending, message="agent crashed")
            self.assertIsNone(self.turn()["tokens"])
            self.assertNotIn("tokens", self.steps()[0])

    def test_prompt_usage_keeps_only_valid_token_counts(self):
        self.assertIsNone(prompt_usage({"stopReason": "end_turn"}))
        for total in ("12", -1, True, 1.5, None):
            self.assertIsNone(prompt_usage({"usage": {"totalTokens": total}}))
        self.assertEqual({"totalTokens": 12, "cachedReadTokens": 0}, prompt_usage({"usage": {
            "totalTokens": 12, "outputTokens": -1, "inputTokens": True, "cachedReadTokens": 0,
            "cachedWriteTokens": "5", "note": "private", "cost": 99}}))

    def test_zero_and_partial_reported_usage_are_preserved(self):
        self.add("submitted", text="go")
        self.add("turn_complete", usage={"totalTokens": 0, "outputTokens": 0})
        self.assertEqual({"total": 0, "output": 0, "exact": True}, self.turn()["tokens"])
        self.add("submitted", text="go again")
        self.add("turn_complete", usage={"totalTokens": 42})
        self.assertEqual({"total": 42, "output": None, "exact": True}, self.turn()["tokens"])

    def test_bare_tools_group_by_kind_and_name_their_files(self):
        self.add("submitted", text="go")
        self.add("tool_call", toolCallId="a", kind="read", locations=[{"path": "/p/one.py"}])
        self.add("tool_call", toolCallId="b", kind="execute", title="ls")
        self.add("tool_call", toolCallId="c", kind="execute", title="pwd")
        self.add("tool_call", toolCallId="d", kind="edit", locations=[{"path": "/p/a.py"}])
        self.add("tool_call", toolCallId="e", kind="edit", locations=[{"path": "/p/b.py"}])
        self.add("tool_call", toolCallId="f", title="mcp__x__y")
        self.assertEqual(["읽기 · one.py", "명령 실행 2회", "파일 2개 수정", "도구 실행"], [s["label"] for s in self.steps()])
        self.assertEqual(["done", "done", "done", "running"], [s["state"] for s in self.steps()])
        self.assertIsNone(self.turn()["report"])

    def test_plan_entry_in_progress_starts_a_step_and_gives_progress(self):
        self.add("submitted", text="go")
        plan = lambda *states: [{"content": f"단계 {i + 1}", "status": s} for i, s in enumerate(states)]
        self.add("plan", entries=plan("in_progress", "pending", "pending"))
        self.add("tool_call", toolCallId="a", kind="search")
        self.add("plan", entries=plan("in_progress", "pending", "pending"))
        self.add("plan", entries=plan("completed", "in_progress", "pending"))
        self.assertEqual(["단계 1", "단계 2"], [s["label"] for s in self.steps()])
        self.assertEqual("검색 1", self.steps()[0]["detail"])
        self.assertEqual({"done": 1, "total": 3}, self.turn()["plan"])

    def test_error_marks_the_last_step_failed_and_reports(self):
        self.add("submitted", text="go")
        self.add("agent_message_chunk", content={"text": "시작합니다"})
        self.add("error", message="agent crashed")
        self.assertEqual("failed", self.turn()["step"]["state"])
        self.assertEqual("error", self.turn()["report"]["stop"])

    def test_first_sentence_strips_markdown_and_shortens(self):
        self.assertEqual("요약", first_sentence("\n## **요약**\n본문"))
        self.assertEqual("목록 첫 줄", first_sentence("- `목록` 첫 줄"))
        self.assertEqual("파일을 읽습니다.", first_sentence("1. 파일을 읽습니다. 그리고"))
        self.assertEqual("v0.3.2로 올립니다.", first_sentence("v0.3.2로 올립니다."))
        long = first_sentence("가" * 80)
        self.assertEqual(48, len(long))
        self.assertTrue(long.endswith("…"))
        self.assertEqual("", first_sentence("   \n  "))

    def test_steps_rpc_is_registered(self):
        self.assertIn("sessions.steps", pocket_ade.HANDLERS)

    def test_lazy_thread_sends_lengths_and_items_are_fetched_one_by_one(self):
        self.add("submitted", text="go")
        for i in range(600):
            self.add("tool_call", toolCallId=f"t{i}", kind="execute", title=f"run {i}", rawOutput="x" * 50_000)
        self.add("turn_complete", stopReason="end_turn")
        items = self.view.activity(self.turn()["id"])["activity"]
        # Older phones ask for the whole text.
        self.assertEqual(len(activity_list(items[:1])[0]["text"]), activity_list(items[:1], lazy=True)[0]["textLength"])
        rows = activity_list(items, lazy=True)
        self.assertEqual(600, len(rows))
        self.assertTrue(all("text" not in r and r["textLength"] > 50_000 for r in rows))
        self.assertIn("sessions.activityItem", pocket_ade.HANDLERS)


if __name__ == "__main__":
    unittest.main()
