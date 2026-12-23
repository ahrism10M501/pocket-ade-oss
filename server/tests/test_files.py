import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock

from server.pocket_ade import App, Files, RpcError


class FolderManagementTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "projects"
        self.root.mkdir()
        self.files = Files([self.root])
        env = mock.patch.dict(os.environ, {"XDG_DATA_HOME": str(self.base / "data")})
        env.start()
        self.addCleanup(env.stop)
        self.trash = self.base / "data/Trash"

    def tearDown(self):
        self.temp.cleanup()

    def test_create_folder_and_file_never_replace(self):
        made = self.files.create(str(self.root), " src ", folder=True)
        self.assertEqual(str(self.root / "src"), made["path"])
        self.assertTrue((self.root / "src").is_dir())
        self.files.create(str(self.root / "src"), "main.py", folder=False)
        self.assertEqual("", (self.root / "src/main.py").read_text())
        (self.root / "src/main.py").write_text("keep")
        for folder in (True, False):
            with self.assertRaises(RpcError) as ctx:
                self.files.create(str(self.root / "src"), "main.py", folder=folder)
            self.assertEqual(-32009, ctx.exception.code)
        self.assertEqual("keep", (self.root / "src/main.py").read_text())

    def test_names_cannot_escape_or_be_paths(self):
        for name in ["", ".", "..", "a/b", "../x", "x" * 256]:
            with self.assertRaises(RpcError, msg=name):
                self.files.create(str(self.root), name, folder=True)
        with self.assertRaises(RpcError):
            self.files.create(str(self.base), "outside", folder=True)
        self.assertEqual(["projects"], sorted(os.listdir(self.base)))

    def test_rename_refuses_existing_target_and_roots(self):
        (self.root / "a.txt").write_text("a")
        (self.root / "b.txt").write_text("b")
        with self.assertRaises(RpcError):
            self.files.rename(str(self.root / "a.txt"), "b.txt")
        self.assertEqual("b", (self.root / "b.txt").read_text())
        moved = self.files.rename(str(self.root / "a.txt"), "c.txt")
        self.assertEqual(str(self.root / "c.txt"), moved["path"])
        self.assertEqual("a", (self.root / "c.txt").read_text())
        with self.assertRaises(RpcError):
            self.files.rename(str(self.root), "elsewhere")
        with self.assertRaises(RpcError):
            self.files.rename(str(self.root / "missing.txt"), "x.txt")

    def test_rename_and_trash_act_on_a_symlink_not_its_target(self):
        target = self.root / "real"
        target.mkdir()
        (self.root / "link").symlink_to(target)
        self.files.rename(str(self.root / "link"), "alias")
        self.assertTrue((self.root / "alias").is_symlink())
        self.assertTrue(target.is_dir())
        self.files.trash(str(self.root / "alias"))
        self.assertFalse(os.path.lexists(self.root / "alias"))
        self.assertTrue(target.is_dir())

    def test_trash_keeps_restorable_copy_with_unique_names(self):
        for content in ("first", "second"):
            folder = self.root / "notes"
            folder.mkdir()
            (folder / "a.md").write_text(content)
            self.files.trash(str(folder))
            self.assertFalse(folder.exists())
        self.assertEqual("first", (self.trash / "files/notes/a.md").read_text())
        self.assertEqual("second", (self.trash / "files/notes.1/a.md").read_text())
        info = (self.trash / "info/notes.1.trashinfo").read_text()
        self.assertIn(f"Path={self.root}/notes\n", info)
        self.assertIn("DeletionDate=", info)
        with self.assertRaises(RpcError):
            self.files.trash(str(self.root))

    def test_failed_trash_leaves_file_and_no_info(self):
        (self.root / "x.txt").write_text("x")
        with mock.patch("server.fileops.os.rename", side_effect=OSError(18, "Invalid cross-device link")):
            with self.assertRaises(RpcError):
                self.files.trash(str(self.root / "x.txt"))
        self.assertTrue((self.root / "x.txt").exists())
        self.assertEqual([], os.listdir(self.trash / "info"))


class FolderRpcTests(unittest.IsolatedAsyncioTestCase):
    async def test_rpc_methods(self):
        with tempfile.TemporaryDirectory() as temp, mock.patch.dict(os.environ, {"XDG_DATA_HOME": temp + "/data"}):
            root = Path(temp) / "projects"
            root.mkdir()
            app = App(Path(temp) / "state", [root])
            try:
                made = await app.dispatch("files.create", {"directory": str(root), "name": "docs", "kind": "folder"})
                await app.dispatch("files.create", {"directory": made["path"], "name": "a.md", "kind": "file"})
                renamed = await app.dispatch("files.rename", {"path": made["path"], "name": "notes"})
                self.assertTrue((root / "notes/a.md").is_file())
                await app.dispatch("files.trash", {"path": renamed["path"]})
                self.assertFalse((root / "notes").exists())
            finally:
                await app.close()


if __name__ == "__main__":
    unittest.main()
