import asyncio
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

from server import pocket_ade
from server.pocket_ade import App, RpcError, refresh_zed
from server.views import Conversation, answer_summary, question_answer, question_fields
from server.zed_bridge import ZedProxy


SCHEMA = {"type": "object", "required": ["pick"], "properties": {
    "pick": {"type": "string", "title": "Pick", "oneOf": [{"const": "a", "title": "Option A", "description": "first"}, {"const": "b", "title": "B"}]},
    "many": {"type": "array", "title": "Many", "minItems": 1, "items": {"enum": ["x", "y"], "enumNames": ["X", "Y"]}},
    "note": {"type": "string", "title": "Note", "maxLength": 5},
    "flag": {"type": "boolean", "title": "Flag", "default": True},
    "count": {"type": "integer", "title": "Count", "minimum": 1, "maximum": 3},
    "secret": {"type": "string", "title": "Key", "_meta": {"codex": {"isSecret": True}}},
    "blob": {"type": "object", "title": "Not editable on a phone"}}}


class QuestionSchemaTests(unittest.TestCase):
    def test_schema_is_flattened_for_the_phone(self):
        fields = {f["id"]: f for f in question_fields(SCHEMA)}
        self.assertNotIn("blob", fields)
        self.assertEqual("choice", fields["pick"]["type"])
        self.assertTrue(fields["pick"]["required"])
        self.assertEqual({"value": "a", "label": "Option A", "description": "first"}, fields["pick"]["options"][0])
        self.assertEqual(["X", "Y"], [o["label"] for o in fields["many"]["options"]])
        self.assertEqual(("multi", "text", "boolean", "integer"), tuple(fields[k]["type"] for k in ("many", "note", "flag", "count")))
        self.assertTrue(fields["flag"]["default"])
        self.assertTrue(fields["secret"]["secret"])

    def test_answers_are_validated_and_summarized_without_secrets(self):
        fields = question_fields(SCHEMA)
        answer = question_answer(fields, {"pick": "a", "many": ["y", "y"], "note": "", "count": "2", "secret": "hunter2"})
        self.assertEqual({"pick": "a", "many": ["y"], "count": 2, "secret": "hunter2"}, answer)
        summary = answer_summary(fields, answer)
        self.assertIn("Pick: Option A", summary)
        self.assertIn("Many: Y", summary)
        self.assertNotIn("hunter2", summary)
        for wrong in ({}, {"pick": "z"}, {"pick": "a", "many": ["q"]}, {"pick": "a", "note": "too long"},
                      {"pick": "a", "count": 9}, {"pick": "a", "count": 1.5}, {"pick": "a", "flag": "yes"}, {"pick": "a", "other": 1}):
            with self.assertRaises(ValueError, msg=wrong):
                question_answer(fields, wrong)

    def test_question_and_its_answer_appear_in_the_turn_thread(self):
        view = Conversation()
        def add(kind, **payload):
            view.apply({"id": view.cursor + 1, "kind": kind, "payload": payload})
        add("submitted", text="go")
        add("question", id="q", message="Which one?")
        add("question_resolved", id="q", summary="Pick: A")
        add("permission", id="p", toolCall={"title": "Run"})
        add("permission_resolved", id="p", withdrawn=True, summary="에이전트가 요청을 거둬들였습니다.")
        items = view.activity(view.page()["turns"][0]["id"])["activity"]
        self.assertEqual(("question", "completed", "Pick: A"), (items[0]["kind"], items[0]["status"], items[0]["text"]))
        self.assertEqual("failed", items[1]["status"])


class QuestionBackendTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "project"
        self.root.mkdir()
        command = [sys.executable, str(Path(__file__).with_name("fake_acp.py"))]
        self.app = App(self.base / "state", [self.root], agent_command=command, agent_env={**os.environ, "POCKET_TEST_ROOT": str(self.root)})
        self.app.agents = {"claude": self.app.agent}
        self.socket = self.base / "rpc.sock"
        self.server = await asyncio.start_unix_server(self.app.handle, path=str(self.socket))
        self.proxy = self.pump = None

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

    async def ask(self, text="ask"):
        session = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        await self.app.dispatch("sessions.prompt", {"id": session["id"], "text": text})
        return session["id"]

    def answer_text(self, sid):
        return next(e["payload"]["content"]["text"] for e in self.app.store.events(sid) if e["kind"] == "agent_message_chunk")

    async def test_agent_question_is_shown_and_answered_from_the_phone(self):
        events = []
        broadcast = self.app.broadcast
        self.app.broadcast = lambda kind, payload: (events.append((kind, payload)), broadcast(kind, payload))
        sid = await self.ask()
        self.assertEqual({}, self.app.agent.initialization["_meta"]["clientCapabilities"]["elicitation"]["form"])
        await self.until(lambda: bool(self.app.permissions))
        view = await self.app.dispatch("sessions.get", {"id": sid, "view": "turns"})
        self.assertEqual("permission", view["status"])
        question = view["permissions"][0]
        self.assertEqual(("question", "Which direction?"), (question["type"], question["message"]))
        waiting = next(p["waiting"] for kind, p in events if kind == "status" and p["status"] == "permission")
        self.assertEqual({"kind": "question", "title": "Which direction?"}, waiting)  # The phone's notification text.
        self.assertNotIn("request", question)
        self.assertEqual(["question_0", "question_0_custom", "token"], [f["id"] for f in question["fields"]])
        with self.assertRaises(RpcError):  # The multi-select is required.
            await self.app.dispatch("questions.answer", {"id": question["id"], "content": {"question_0_custom": "x"}})
        await self.app.dispatch("questions.answer", {"id": question["id"], "content": {
            "question_0": ["New UX"], "question_0_custom": "and docs", "token": "s3cret"}})
        await self.until(lambda: self.app.sessions[sid].task.done())
        self.assertEqual("idle", self.app.sessions[sid].status)
        self.assertEqual('answer={"action": "accept", "content": {"question_0": ["New UX"], "question_0_custom": "and docs", "token": "s3cret"}}',
                         self.answer_text(sid))
        resolved = next(e["payload"] for e in self.app.store.events(sid) if e["kind"] == "question_resolved")
        self.assertIn("Direction: New UX", resolved["summary"])
        # The daemon's own records never hold a secret answer (the fake agent echoes it on purpose).
        self.assertNotIn("s3cret", json.dumps([e for e in self.app.store.events(sid) if e["kind"].startswith("question")]))
        with self.assertRaises(RpcError):
            await self.app.dispatch("questions.answer", {"id": question["id"], "action": "decline"})

    async def test_decline_and_old_app_button(self):
        for how in ("decline", "old-app"):
            with self.subTest(how):
                sid = await self.ask()
                await self.until(lambda: bool(self.app.permissions))
                pid = next(iter(self.app.permissions))
                if how == "decline":
                    await self.app.dispatch("questions.answer", {"id": pid, "action": "decline"})
                else:  # 0.3.1 shows a question like an approval with only a decline button.
                    with self.assertRaises(RpcError):
                        await self.app.dispatch("permissions.resolve", {"id": pid, "optionId": "allow-once"})
                    await self.app.dispatch("permissions.resolve", {"id": pid, "optionId": None})
                await self.until(lambda: self.app.sessions[sid].task.done())
                self.assertEqual('answer={"action": "decline"}', self.answer_text(sid))
                self.assertFalse(self.app.permissions)

    async def test_stopping_the_turn_clears_the_question(self):
        sid = await self.ask()
        await self.until(lambda: bool(self.app.permissions))
        await self.app.dispatch("sessions.cancel", {"id": sid})
        await self.until(lambda: self.app.sessions[sid].task.done())
        self.assertFalse(self.app.permissions)
        self.assertEqual("idle", self.app.sessions[sid].status)
        resolved = next(e["payload"] for e in self.app.store.events(sid) if e["kind"] == "question_resolved")
        self.assertEqual("취소됨", resolved["summary"])

    async def test_question_withdrawn_by_the_agent_disappears(self):
        sid = await self.ask("ask-withdraw")
        await self.until(lambda: self.app.sessions[sid].task.done())
        self.assertEqual('answer={"errorCode": -32800}', self.answer_text(sid))
        self.assertFalse(self.app.permissions)
        self.assertEqual("idle", self.app.sessions[sid].status)

    async def test_zed_started_turn_forwards_the_question_and_phone_answer_closes_it(self):
        reader, writer = await asyncio.open_unix_connection(str(self.socket))
        self.output = io.BytesIO()
        self.proxy = ZedProxy(reader, writer, "claude", self.output)
        self.pump = asyncio.create_task(self.proxy.pump())
        await self.proxy.request({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
            "protocolVersion": 1, "clientCapabilities": {"elicitation": {"form": {}}}}})
        await self.proxy.request({"jsonrpc": "2.0", "id": 2, "method": "session/new", "params": {"cwd": str(self.root), "mcpServers": []}})
        messages = lambda: [json.loads(x) for x in self.output.getvalue().splitlines()]
        sid = next(x["result"]["sessionId"] for x in messages() if x.get("id") == 2)
        prompt = asyncio.create_task(self.proxy.request({"jsonrpc": "2.0", "id": 3, "method": "session/prompt", "params": {
            "sessionId": sid, "prompt": [{"type": "text", "text": "ask"}]}}))
        await self.until(lambda: any(x.get("method") == "elicitation/create" for x in messages()))
        forwarded = next(x for x in messages() if x.get("method") == "elicitation/create")
        self.assertEqual("Which direction?", forwarded["params"]["message"])
        await self.app.dispatch("questions.answer", {"id": next(iter(self.app.permissions)), "action": "decline"})
        await asyncio.wait_for(prompt, 5)
        await self.until(lambda: any(x.get("method") == "$/cancel_request" for x in messages()))
        self.assertEqual(forwarded["id"], next(x for x in messages() if x.get("method") == "$/cancel_request")["params"]["requestId"])

    async def test_zed_answer_reaches_the_agent(self):
        reader, writer = await asyncio.open_unix_connection(str(self.socket))
        self.output = io.BytesIO()
        self.proxy = ZedProxy(reader, writer, "claude", self.output)
        self.pump = asyncio.create_task(self.proxy.pump())
        await self.proxy.request({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
            "protocolVersion": 1, "clientCapabilities": {"elicitation": {"form": {}}}}})
        await self.proxy.request({"jsonrpc": "2.0", "id": 2, "method": "session/new", "params": {"cwd": str(self.root), "mcpServers": []}})
        messages = lambda: [json.loads(x) for x in self.output.getvalue().splitlines()]
        sid = next(x["result"]["sessionId"] for x in messages() if x.get("id") == 2)
        prompt = asyncio.create_task(self.proxy.request({"jsonrpc": "2.0", "id": 3, "method": "session/prompt", "params": {
            "sessionId": sid, "prompt": [{"type": "text", "text": "ask"}]}}))
        await self.until(lambda: bool(self.proxy.permissions))
        await self.proxy.request({"jsonrpc": "2.0", "id": next(iter(self.proxy.permissions)), "result": {
            "action": "accept", "content": {"question_0": ["Fix bugs"]}}})
        await asyncio.wait_for(prompt, 5)
        self.assertEqual('answer={"action": "accept", "content": {"question_0": ["Fix bugs"]}}', self.answer_text(sid))


class UpdateTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "project"
        self.root.mkdir()
        self.app = App(self.base / "state", [self.root], agent_command=["true"], agent_env={})
        self.app.agents = {}

    async def asyncTearDown(self):
        await self.app.close()
        self.temp.cleanup()

    async def test_status_offers_newest_release_and_phone_downloads_it_outside_roots(self):
        releases = self.base / "artifacts"
        releases.mkdir()
        for name in ("pocket-ade-0.3.10.apk", "pocket-ade-0.3.9.apk", "pocket-ade-debug.apk"):
            (releases / name).write_bytes(name.encode())
        with patch.object(pocket_ade, "RELEASES", releases):
            status = await self.app.dispatch("status", {})
            self.assertEqual({"version": "0.3.10", "size": len("pocket-ade-0.3.10.apk")}, status["release"])
            self.assertEqual(pocket_ade.API_VERSION, status["apiVersion"])
            opened = await self.app.dispatch("app.release.open", {})
        self.assertEqual("0.3.10", opened["version"])
        chunk = await self.app.dispatch("files.download.read", {"token": opened["token"], "offset": 0})
        import base64
        self.assertEqual(b"pocket-ade-0.3.10.apk", base64.b64decode(chunk["data"]))
        self.assertTrue(chunk["done"])

    async def test_service_update_needs_newer_code_and_no_running_work(self):
        with patch.object(pocket_ade, "disk_version", return_value=pocket_ade.VERSION):
            with self.assertRaisesRegex(RpcError, "최신"):
                await self.app.dispatch("service.update", {})
        busy = pocket_ade.AgentSession("s", str(self.root), "t", status="permission")
        self.app.sessions["s"] = busy
        with patch.object(pocket_ade, "disk_version", return_value="99.0.0"):
            with self.assertRaisesRegex(RpcError, "진행 중"):
                await self.app.dispatch("service.update", {})
            busy.status = "idle"
            (self.app.state_dir / "upgrade-error.txt").write_text("old failure")
            with patch.object(pocket_ade, "start_upgrade") as start:
                result = await self.app.dispatch("service.update", {})
        self.assertEqual({"accepted": True, "version": "99.0.0"}, result)
        start.assert_called_once_with(self.app.state_dir)
        self.assertFalse((self.app.state_dir / "upgrade-error.txt").exists())

    def test_upgrade_refreshes_zed_only_when_pocket_agents_exist(self):
        settings = self.base / "settings.json"
        settings.write_text('{"theme": "One Dark"}\n')
        self.assertEqual([], refresh_zed(self.base / "state", settings))
        self.assertEqual('{"theme": "One Dark"}\n', settings.read_text())
        settings.write_text('{"agent_servers": {"Pocket · Codex": {"type": "custom", "command": "old"}}}\n')
        with patch.object(pocket_ade, "available_agents", return_value=["codex"]):
            self.assertEqual(["Pocket · Codex"], refresh_zed(self.base / "state", settings))
        self.assertIn(str(pocket_ade.SERVER_FILE), settings.read_text())


if __name__ == "__main__":
    unittest.main()
