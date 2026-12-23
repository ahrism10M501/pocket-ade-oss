from pathlib import Path
import tempfile
import unittest
from unittest import mock

from server.common import RpcError
from server.fileops import Files
from server.pocket_ade import App


class FileLinkTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name)
        self.root = self.base / "project"
        self.root.mkdir()
        self.files = Files([self.root])
        (self.root / "report 한글+.pdf").write_bytes(b"%PDF-test")

    def test_relative_and_absolute_links_resolve_on_pc(self):
        for path in ["report 한글+.pdf", str(self.root / "report 한글+.pdf")]:
            result = self.files.locate(path, str(self.root))
            self.assertEqual(str(self.root), result["path"])
            self.assertEqual(str(self.root / "report 한글+.pdf"), result["target"])
            self.assertFalse(result["directory"])
            self.assertIn(result["target"], [e["path"] for e in result["entries"]])
        with self.assertRaises(RpcError):
            self.files.locate("report 한글+.pdf")

    def test_symlink_and_parent_escapes_are_rejected(self):
        outside = self.base / "outside.pdf"
        outside.write_bytes(b"outside")
        (self.root / "escape.pdf").symlink_to(outside)
        for value in ["../outside.pdf", "escape.pdf", str(outside)]:
            with self.assertRaises(RpcError) as ctx:
                self.files.locate(value, str(self.root))
            self.assertEqual(-32003, ctx.exception.code)
        (self.root / "alias.pdf").symlink_to(self.root / "report 한글+.pdf")
        self.assertEqual(str(self.root / "report 한글+.pdf"), self.files.locate("alias.pdf", str(self.root))["target"])

    def test_root_and_excluded_directory_are_visible_without_parent_escape(self):
        (self.root / "node_modules").mkdir()
        result = self.files.locate("node_modules", str(self.root))
        self.assertTrue(result["directory"])
        self.assertIn(str(self.root / "node_modules"), [e["path"] for e in result["entries"]])
        result = self.files.locate(str(self.root))
        self.assertEqual(str(self.root), result["path"])
        self.assertEqual(str(self.root), result["target"])

    def test_target_stays_visible_when_listing_is_truncated(self):
        with mock.patch.object(self.files, "list", return_value={"path": str(self.root), "entries": [], "truncated": True}):
            result = self.files.locate("report 한글+.pdf", str(self.root))
        self.assertEqual(result["target"], result["entries"][0]["path"])

    def test_missing_invalid_and_special_targets_fail(self):
        import os
        os.mkfifo(self.root / "pipe")
        for path in [None, 10, "", "a\x00b", "missing.pdf", "pipe"]:
            with self.assertRaises(RpcError):
                self.files.locate(path, str(self.root))


class FileLinkRpcTests(unittest.IsolatedAsyncioTestCase):
    async def test_locate_is_exposed_through_rpc(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "out.pptx").write_bytes(b"PK-test")
            app = App(root / "state", [root])
            try:
                result = await app.dispatch("files.locate", {"path": "out.pptx", "base": str(root)})
                self.assertEqual(str(root / "out.pptx"), result["target"])
            finally:
                await app.close()
