import os
from pathlib import Path
import sys
import tempfile
import unittest

from server.pocket_ade import App, RpcError


class SessionMarkTests(unittest.IsolatedAsyncioTestCase):
    """Long-press rename, archive and delete from the phone's conversation list."""

    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name) / "project"
        self.root.mkdir()
        self.app = App(Path(self.temp.name) / "state", [self.root],
            agent_command=[sys.executable, str(Path(__file__).with_name("fake_acp.py"))],
            agent_env={**os.environ, "POCKET_TEST_ROOT": str(self.root)})

    async def asyncTearDown(self):
        await self.app.close()
        self.temp.cleanup()

    async def listed(self, method="sessions.list"):
        data = await self.app.dispatch(method, {"cwd": str(self.root), "refresh": True})
        return {s["id"]: s for s in data["sessions"]}

    async def zed_listed(self):
        reply = await self.app.zed_request("claude", "session/list", {"cwd": str(self.root)})
        return {s["sessionId"]: s for s in reply["result"]["sessions"]}

    async def test_rename_overrides_agent_title_everywhere(self):
        await self.app.dispatch("sessions.rename", {"id": "saved-zed-session", "title": "  내   작업  "})
        self.assertEqual("내 작업", (await self.listed())["saved-zed-session"]["title"])
        self.assertEqual("내 작업", (await self.listed("sessions.all"))["saved-zed-session"]["title"])
        self.assertEqual("내 작업", (await self.zed_listed())["saved-zed-session"]["title"])
        with self.assertRaises(RpcError):
            await self.app.dispatch("sessions.rename", {"id": "saved-zed-session", "title": "   "})

    async def test_archive_keeps_it_for_the_phone_but_hides_it_from_zed(self):
        await self.app.dispatch("sessions.archive", {"id": "saved-zed-session", "archived": True})
        self.assertTrue((await self.listed("sessions.all"))["saved-zed-session"]["archived"])
        self.assertNotIn("saved-zed-session", await self.zed_listed())
        await self.app.dispatch("sessions.archive", {"id": "saved-zed-session", "archived": False})
        self.assertFalse((await self.listed("sessions.all"))["saved-zed-session"]["archived"])
        self.assertIn("saved-zed-session", await self.zed_listed())

    async def test_delete_hides_agent_listed_session_and_drops_pocket_copy(self):
        await self.app.dispatch("sessions.open", {"id": "saved-zed-session", "cwd": str(self.root)})
        self.assertTrue(self.app.store.events("saved-zed-session"))
        await self.app.dispatch("sessions.delete", {"id": "saved-zed-session"})
        # The fake agent still lists it; the mark keeps it out of every list.
        self.assertNotIn("saved-zed-session", await self.listed())
        self.assertNotIn("saved-zed-session", await self.listed("sessions.all"))
        self.assertNotIn("saved-zed-session", await self.zed_listed())
        self.assertNotIn("saved-zed-session", self.app.sessions)
        self.assertEqual([], self.app.store.events("saved-zed-session"))
        self.assertNotIn("saved-zed-session", {x["id"] for x in self.app.store.sessions()})

    async def test_running_session_cannot_be_deleted(self):
        opened = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        self.app.sessions[opened["id"]].status = "running"
        with self.assertRaises(RpcError):
            await self.app.dispatch("sessions.delete", {"id": opened["id"]})
        self.assertIn(opened["id"], await self.listed())

    async def test_groups_and_parents_are_listed_and_hidden_from_zed(self):
        child = (await self.app.dispatch("sessions.new", {"cwd": str(self.root)}))["id"]
        await self.app.dispatch("sessions.organize", {"id": "saved-zed-session", "group": "  사이드바   정리 "})
        await self.app.dispatch("sessions.organize", {"id": child, "group": "사이드바 정리", "parent": "saved-zed-session"})
        listed = await self.listed("sessions.all")
        self.assertEqual(("사이드바 정리", ""), (listed["saved-zed-session"]["group"], listed["saved-zed-session"]["parent"]))
        self.assertEqual("saved-zed-session", listed[child]["parent"])
        self.assertEqual({"sessionId", "cwd", "title", "updatedAt"}, set((await self.zed_listed())["saved-zed-session"]))
        # Taking it out keeps the rest of its marks.
        await self.app.dispatch("sessions.organize", {"id": child, "parent": ""})
        self.assertEqual(("사이드바 정리", ""), ((await self.listed("sessions.all"))[child]["group"], (await self.listed("sessions.all"))[child]["parent"]))

    async def test_a_conversation_cannot_go_under_itself_or_its_children(self):
        child = (await self.app.dispatch("sessions.new", {"cwd": str(self.root)}))["id"]
        await self.app.dispatch("sessions.organize", {"id": child, "parent": "saved-zed-session"})
        for parent in ("saved-zed-session", child):
            with self.assertRaises(RpcError):
                await self.app.dispatch("sessions.organize", {"id": "saved-zed-session", "parent": parent})
        self.assertEqual("", (await self.listed("sessions.all"))["saved-zed-session"].get("parent", ""))

    async def test_renaming_a_group_moves_all_its_conversations_and_empty_dissolves_it(self):
        child = (await self.app.dispatch("sessions.new", {"cwd": str(self.root)}))["id"]
        for sid in ("saved-zed-session", child):
            await self.app.dispatch("sessions.organize", {"id": sid, "group": "알림"})
        await self.app.dispatch("sessions.groups.rename", {"from": "알림", "to": "알림 · 배너"})
        self.assertEqual({"알림 · 배너"}, {s["group"] for s in (await self.listed("sessions.all")).values() if s["id"] in ("saved-zed-session", child)})
        await self.app.dispatch("sessions.groups.rename", {"from": "알림 · 배너", "to": " "})
        self.assertEqual({""}, {s["group"] for s in (await self.listed("sessions.all")).values() if s["id"] in ("saved-zed-session", child)})

    async def test_deleting_a_parent_moves_its_children_up(self):
        middle = (await self.app.dispatch("sessions.new", {"cwd": str(self.root)}))["id"]
        leaf = (await self.app.dispatch("sessions.new", {"cwd": str(self.root)}))["id"]
        await self.app.dispatch("sessions.organize", {"id": middle, "parent": "saved-zed-session"})
        await self.app.dispatch("sessions.organize", {"id": leaf, "parent": middle})
        await self.app.dispatch("sessions.delete", {"id": middle})
        self.assertEqual("saved-zed-session", (await self.listed("sessions.all"))[leaf]["parent"])


if __name__ == "__main__":
    unittest.main()
