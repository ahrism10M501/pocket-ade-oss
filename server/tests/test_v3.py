"""0.3: folder completion, phone transfers, per-session settings, modes and API profiles."""
import asyncio
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from server.pocket_ade import App, RpcError
from server.fileops import Files, Transfers

FAKE = [sys.executable, str(Path(__file__).with_name("fake_acp.py"))]


class CompletionTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "workspace"
        for folder in ["pocket-ade/app/src", "pocket-ade/server", "ppt-gener", "docs_review", ".secret", "node_modules/pocket-x"]:
            (self.root / folder).mkdir(parents=True)
        (self.root / "pocket-ade/notes.txt").write_text("file, not a folder")
        (self.root / "escape").symlink_to(self.base)
        self.files = Files([self.root])

    def tearDown(self):
        self.temp.cleanup()

    def names(self, result):
        return [x["name"] for x in result["entries"]]

    def test_typed_path_lists_matching_child_folders(self):
        result = self.files.complete(str(self.root) + "/p")
        self.assertEqual(["pocket-ade", "ppt-gener"], self.names(result))
        self.assertEqual(["app", "server"], self.names(self.files.complete(str(self.root / "pocket-ade") + "/")))

    def test_contains_match_ranks_after_prefix_and_relative_path_uses_base(self):
        result = self.files.complete("pocket-ade/s", base=str(self.root))
        self.assertEqual(["server"], self.names(result))
        self.assertEqual(["docs_review"], self.names(self.files.complete(str(self.root) + "/rev")))
        deeper = self.files.complete(str(self.root) + "/src")
        self.assertEqual([str(self.root / "pocket-ade/app/src")], [x["path"] for x in deeper["entries"]])

    def test_bare_name_searches_below_roots_but_skips_hidden_and_ignored(self):
        result = self.files.complete("src", base=str(self.root))
        self.assertEqual([str(self.root / "pocket-ade/app/src")], [x["path"] for x in result["entries"]])
        self.assertEqual([], self.names(self.files.complete("pocket-x", base=str(self.root))))
        self.assertEqual([".secret"], self.names(self.files.complete(str(self.root) + "/.s")))

    def test_paths_above_roots_suggest_roots_and_symlink_escape_is_hidden(self):
        result = self.files.complete(str(self.base)[:-2] if len(str(self.base)) > 3 else "/")
        self.assertIn(str(self.root), [x["path"] for x in result["entries"]])
        self.assertNotIn("escape", self.names(self.files.complete(str(self.root) + "/e")))


class TransferTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "project"
        self.root.mkdir()
        self.transfers = Transfers(Files([self.root]), self.base / "state")

    def tearDown(self):
        self.transfers.close()
        self.temp.cleanup()

    def upload(self, name, data, chunk=5):
        token = self.transfers.begin_upload(str(self.root), name, len(data))["token"]
        for offset in range(0, len(data), chunk):
            self.transfers.write_upload(token, offset, data[offset:offset + chunk])
        return self.transfers.finish_upload(token, hashlib.sha256(data).hexdigest())

    def download(self, path):
        opened = self.transfers.open_download(path)
        data, offset = b"", 0
        while True:
            chunk = self.transfers.read(opened["token"], offset, 7)
            data += chunk["data"]
            offset += len(chunk["data"])
            if chunk["done"]:
                break
        self.transfers.release(opened["token"])
        return opened, data

    def test_upload_in_chunks_never_replaces_existing_file(self):
        (self.root / "photo.png").write_bytes(b"original")
        first = self.upload("photo.png", b"phone image bytes")
        self.assertEqual("photo (1).png", first["name"])
        self.assertEqual(b"original", (self.root / "photo.png").read_bytes())
        self.assertEqual(b"phone image bytes", Path(first["path"]).read_bytes())
        self.assertEqual(["photo (1).png", "photo.png"], sorted(p.name for p in self.root.iterdir()))

    def test_corrupt_or_out_of_order_upload_leaves_no_file(self):
        token = self.transfers.begin_upload(str(self.root), "a.txt", 4)["token"]
        with self.assertRaises(RpcError):
            self.transfers.write_upload(token, 2, b"zz")
        self.transfers.write_upload(token, 0, b"abcd")
        with self.assertRaises(RpcError):
            self.transfers.finish_upload(token, "0" * 64)
        self.assertEqual([], list(self.root.iterdir()))
        for name in ["..", ".", "", "dir/.."]:
            with self.assertRaises(RpcError):
                self.transfers.begin_upload(str(self.root), name, 1)
        with self.assertRaises(RpcError):
            self.transfers.begin_upload(str(self.base), "outside.txt", 1)

    def test_file_download_roundtrips_and_detects_pc_change(self):
        data = os.urandom(100)
        (self.root / "blob.bin").write_bytes(data)
        opened, received = self.download(str(self.root / "blob.bin"))
        self.assertEqual((data, "blob.bin", 100), (received, opened["name"], opened["size"]))
        self.assertEqual((self.root / "blob.bin").stat().st_mtime_ns, opened["mtime"])
        token = self.transfers.open_download(str(self.root / "blob.bin"))["token"]
        (self.root / "blob.bin").write_bytes(b"changed")
        with self.assertRaises(RpcError):
            self.transfers.read(token, 0)

    def test_folder_download_is_zip_without_ignored_directories(self):
        (self.root / "src").mkdir()
        (self.root / "src/main.py").write_text("print(1)\n")
        (self.root / ".git").mkdir()
        (self.root / ".git/config").write_text("secret-ish")
        (self.root / "link").symlink_to(self.base / "state")
        opened, data = self.download(str(self.root))
        self.assertEqual("project.zip", opened["name"])
        names = zipfile.ZipFile(io.BytesIO(data)).namelist()
        self.assertEqual(["project/src/main.py"], names)
        self.assertEqual([], list((self.base / "state/transfers").iterdir()))


class TerminalSignalTests(unittest.IsolatedAsyncioTestCase):
    async def test_ctrl_c_interrupts_foreground_command(self):
        from server.terminals import Terminals
        terminals = Terminals(lambda *a: None)
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {"SHELL": "/bin/sh"}):
            shell = await terminals.create(tmp)
            terminals.write(shell["id"], "sleep 20; echo SLEPT\n")
            await asyncio.sleep(.4)
            terminals.write(shell["id"], "\x03")
            terminals.write(shell["id"], "echo AFTER_$((6*7))\n")
            for _ in range(300):
                if b"AFTER_42" in base64.b64decode(terminals.output(shell["id"])["data"]): break
                await asyncio.sleep(.01)
            output = base64.b64decode(terminals.output(shell["id"])["data"])
            self.assertIn(b"AFTER_42", output)
            self.assertEqual(1, output.count(b"SLEPT"))  # Only the echoed command line, never its output.
            await terminals.close()


class SettingsAndProfileTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "project"
        self.root.mkdir()
        self.env = patch.dict(os.environ, {"POCKET_TEST_ROOT": str(self.root), "POCKET_ADE_AGENT_CLAUDE": " ".join(FAKE)})
        self.env.start()
        self.app = App(self.base / "state", [self.root], agent_command=FAKE, agent_env=dict(os.environ))
        self.app.agents = {"claude": self.app.agent}

    async def asyncTearDown(self):
        await self.app.close()
        self.env.stop()
        self.temp.cleanup()

    def option(self, view, config_id):
        return next(o for o in view["configOptions"] if o["id"] == config_id)

    async def test_reopened_session_restores_its_own_model_and_mode(self):
        session = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        sid = session["id"]
        self.assertEqual("ask", self.option(session, "__mode")["currentValue"])
        await self.app.dispatch("sessions.configure", {"id": sid, "configId": "test-model", "value": "deep"})
        await self.app.dispatch("sessions.configure", {"id": sid, "configId": "__mode", "value": "plan"})
        other = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        self.assertEqual("fast", self.option(other, "test-model")["currentValue"])
        await self.app.agent.close()  # The agent forgets; the next open reloads from its defaults.
        reopened = await self.app.dispatch("sessions.open", {"id": sid, "cwd": str(self.root), "view": "turns"})
        self.assertEqual("deep", self.option(reopened, "test-model")["currentValue"])
        self.assertEqual("plan", self.option(reopened, "__mode")["currentValue"])
        self.assertEqual("Deep model", reopened["model"])

    async def test_saved_value_no_longer_offered_is_skipped(self):
        session = await self.app.dispatch("sessions.new", {"cwd": str(self.root)})
        self.app.store.save_config(session["id"], "test-model", "retired-model")
        await self.app.agent.close()
        reopened = await self.app.dispatch("sessions.open", {"id": session["id"], "cwd": str(self.root), "view": "turns"})
        self.assertEqual("fast", self.option(reopened, "test-model")["currentValue"])

    async def test_reopen_switches_back_to_the_model_codex_says_it_ran_on(self):
        # Opened outside Pocket (no saved choice), and saved on a model that is no longer offered.
        self.app.store.save_config("ran-on-deep-retired", "test-model", "retired-model")
        for sid in ("ran-on-deep", "ran-on-deep-retired"):
            reopened = await self.app.dispatch("sessions.open", {"id": sid, "cwd": str(self.root)})
            self.assertEqual("deep", self.option(reopened, "test-model")["currentValue"])
            self.assertEqual("Deep model", reopened["model"])
            texts = [e["payload"]["content"]["text"] for e in self.app.store.events(sid) if e["kind"] == "agent_message_chunk"]
            self.assertEqual(["previous answer"], texts)  # The warning is not kept in the conversation.
        # A choice the user saved in Pocket still wins over what Codex reports.
        self.app.store.save_config("ran-on-deep-chosen", "test-model", "fast")
        reopened = await self.app.dispatch("sessions.open", {"id": "ran-on-deep-chosen", "cwd": str(self.root)})
        self.assertEqual("fast", self.option(reopened, "test-model")["currentValue"])
        # A released conversation reloads quietly; it still goes back to the recorded model.
        session = self.app.sessions["ran-on-deep"]
        await self.app.agent.close()
        await self.app.ensure_loaded(session)
        self.assertEqual("deep", self.option(self.app.session_view(session), "test-model")["currentValue"])

    async def test_api_profile_runs_engine_with_its_key_and_hides_key(self):
        saved = await self.app.dispatch("profiles.save", {"name": "GLM", "engine": "claude", "baseUrl": "https://gateway.example/api/",
                                                           "model": "glm-test", "key": "sk-secret-123456"})
        self.assertNotIn("sk-secret-123456", json.dumps(saved))
        self.assertEqual("…3456", saved["keyHint"])
        self.assertEqual(0o600, (self.base / "state/profiles.json").stat().st_mode & 0o777)
        status = await self.app.dispatch("status", {})
        info = next(a for a in status["agentInfo"] if a["id"] == saved["id"])
        self.assertEqual(("GLM", "claude", True), (info["name"], info["engine"], info["custom"]))
        session = await self.app.dispatch("sessions.new", {"cwd": str(self.root), "agent": saved["id"]})
        meta = self.app.sessions[session["id"]].native["_meta"]
        self.assertEqual({"envModel": "glm-test", "bearer": True}, meta)
        await self.app.dispatch("sessions.prompt", {"id": session["id"], "text": "hello"})
        for _ in range(300):
            if self.app.permissions: break
            await asyncio.sleep(.01)
        await self.app.dispatch("permissions.resolve", {"id": next(iter(self.app.permissions)), "optionId": "allow-once"})
        await asyncio.wait_for(self.app.sessions[session["id"]].task, 5)
        # The engine's own listing would show the same id again; the profile owns it.
        self.app.store.session(session["id"], str(self.root), "dup", "saved", "claude")
        self.app.store.session(session["id"], str(self.root), "hello", "idle", saved["id"])
        listed = await self.app.dispatch("sessions.all", {"refresh": True})
        owners = [x["agent"] for x in listed["sessions"] if x["id"] == session["id"]]
        self.assertEqual([saved["id"]], owners)

    async def test_profile_update_keeps_key_and_delete_returns_sessions_to_engine(self):
        saved = await self.app.dispatch("profiles.save", {"name": "Mine", "engine": "claude", "key": "k-1234567890"})
        updated = await self.app.dispatch("profiles.save", {"id": saved["id"], "name": "Renamed", "engine": "claude", "model": "m"})
        self.assertEqual(saved["id"], updated["id"])
        self.assertEqual("k-1234567890", self.app.profiles.get(saved["id"])["key"])
        self.app.store.session("kept", str(self.root), "t", "idle", saved["id"])
        await self.app.dispatch("profiles.delete", {"id": saved["id"]})
        self.assertNotIn(saved["id"], self.app.agents)
        self.assertEqual("claude", next(r for r in self.app.store.sessions() if r["id"] == "kept")["agent"])
        for bad in [{"name": "", "engine": "claude", "key": "k"}, {"name": "x", "engine": "other", "key": "k"},
                    {"name": "x", "engine": "codex", "key": "k", "baseUrl": "ftp://nope"}, {"name": "x", "engine": "codex"}]:
            with self.assertRaises(RpcError):
                await self.app.dispatch("profiles.save", bad)

    async def test_transfer_rpc_encodes_chunks(self):
        begin = await self.app.dispatch("files.upload.begin", {"directory": str(self.root), "name": "n.txt", "size": 3})
        await self.app.dispatch("files.upload.write", {"token": begin["token"], "offset": 0, "data": base64.b64encode(b"abc").decode()})
        done = await self.app.dispatch("files.upload.finish", {"token": begin["token"], "sha256": hashlib.sha256(b"abc").hexdigest()})
        opened = await self.app.dispatch("files.download.open", {"path": done["path"]})
        chunk = await self.app.dispatch("files.download.read", {"token": opened["token"], "offset": 0})
        self.assertEqual((b"abc", True), (base64.b64decode(chunk["data"]), chunk["done"]))
        result = await self.app.dispatch("folders.complete", {"input": str(self.root) + "/", "base": str(self.root)})
        self.assertEqual([], result["entries"])


if __name__ == "__main__":
    unittest.main()
