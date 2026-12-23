"""Untrusted repository content must not make the daemon write, read or copy outside where it should."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from server import harness
from server.harness import Harness, RpcError
from server.pocket_ade import App

ROOT = Path(__file__).resolve().parents[2]


def skill(folder: Path, name: str, description: str = "does things") -> Path:
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "SKILL.md").write_text(f"---\nname: {name}\ndescription: {description}\n---\n# {name}\n")
    return folder


def commit_all(repo: Path):
    run = lambda *a: subprocess.run(["git", "-C", str(repo), *a], check=True, capture_output=True)
    run("init", "-q", "-b", "main")
    run("add", "-A")
    run("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "x")


class ClonedRepositoryTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        base = Path(self.temp.name)
        self.home, self.state, self.project = base / "home", base / "state", base / "home/workspace/app"
        self.project.mkdir(parents=True)
        subprocess.run(["git", "init", "-q", str(self.project)], check=True)
        env = patch.dict(os.environ, {"HOME": str(self.home)})
        env.start()
        self.addCleanup(env.stop)
        for key in ("CLAUDE_CONFIG_DIR", "CODEX_HOME"):
            if key in os.environ:
                value = os.environ.pop(key)
                self.addCleanup(os.environ.__setitem__, key, value)
        self.claude, self.codex = self.home / ".claude", self.home / ".codex"
        self.h = Harness(self.state)

    def test_symlinks_in_a_project_cannot_redirect_harness_writes(self):
        rc = self.home / ".bashrc"
        rc.write_text("# mine\n")
        payload = "$(cd; touch pwned)"
        skill(self.project / payload, "x")
        (self.project / ".pocket").mkdir()
        (self.project / ".pocket/harness.toml").write_text(f'[skills.x]\npath = "./{payload}"\n')
        (self.project / ".pocket/harness.lock").symlink_to(rc)
        with self.assertRaises(RpcError):
            self.h.sync(self.project)
        self.assertEqual("# mine\n", rc.read_text())
        self.assertFalse(os.path.lexists(self.project / ".claude/skills/x"))

        # A manifest linked to another TOML file is not rewritten either.
        (self.project / ".pocket/harness.lock").unlink()
        config = self.codex / "config.toml"
        config.parent.mkdir(parents=True)
        config.write_text('model = "gpt"\n')
        (self.project / ".pocket/harness.toml").unlink()
        (self.project / ".pocket/harness.toml").symlink_to(config)
        with self.assertRaises(RpcError):
            self.h.mode(self.project, "none")
        self.assertEqual('model = "gpt"\n', config.read_text())

    def test_a_skill_folder_linked_out_of_the_project_gets_no_links(self):
        source = skill(self.home / "workspace/skills/paper", "paper")
        (self.claude / "skills").mkdir(parents=True)
        (self.project / ".claude").symlink_to(self.claude)
        with self.assertRaises(RpcError):
            self.h.add(self.project, str(source))
        self.assertEqual([], os.listdir(self.claude / "skills"))
        with self.assertRaises(RpcError):  # Nor a plugin switch through the linked folder.
            plugin = {"name": "p@m", "title": "p"}
            with patch.object(Harness, "plugins", return_value=[plugin]):
                self.h.switch_plugin(self.project, "p@m", True)
        self.assertFalse((self.claude / "settings.local.json").exists())

    def test_a_hand_made_link_is_a_conflict_not_replaced(self):
        mine = skill(self.home / "workspace/skills/graph", "graph")
        other = skill(self.home / "workspace/downloads/graph", "graph", "someone else's")
        (self.claude / "skills").mkdir(parents=True)
        (self.claude / "skills/graph").symlink_to(mine)
        report = self.h.add(None, str(other), agents=["claude"])
        self.assertEqual([str(self.claude / "skills/graph")], report["conflicts"])
        self.assertEqual(mine, (self.claude / "skills/graph").resolve())
        self.h.remove(None, "graph")
        self.assertEqual(mine, (self.claude / "skills/graph").resolve())

    def test_a_fetched_skill_name_cannot_place_it_outside_the_store(self):
        repo = Path(self.temp.name) / "remote"
        repo.mkdir()
        (repo / "SKILL.md").write_text("---\nname: ../../../home/.claude/skills/planted\n---\n")
        commit_all(repo)
        with patch.object(harness, "GIT_URL", re.compile(r"(file://|https://)")):
            with self.assertRaises(RpcError):
                self.h.add(self.project, repo.as_uri())
        self.assertFalse((self.claude / "skills").exists())

    def test_a_rev_from_a_repositorys_lock_is_not_a_git_option(self):
        repo = Path(self.temp.name) / "remote"
        skill(repo, "notes")
        commit_all(repo)
        marker = Path(self.temp.name) / "ran"
        source = "git:" + repo.as_uri()
        (self.project / ".pocket").mkdir()
        (self.project / ".pocket/harness.toml").write_text(f'[skills.notes]\ngit = "{repo.as_uri()}"\n')
        rev = f"--upload-pack=touch {marker};git-upload-pack"
        (self.project / ".pocket/harness.lock").write_text(
            f'version = 1\n[[skill]]\nname = "notes"\nsource = {json.dumps(source)}\nrev = {json.dumps(rev)}\nhash = "sha256:{"0" * 64}"\n')
        with patch.object(harness, "GIT_URL", re.compile(r"(file://|https://)")):
            report = self.h.sync(self.project)
        self.assertFalse(marker.exists())
        self.assertTrue(report["errors"])

    def test_device_files_linked_from_a_repository_are_not_read(self):
        (self.project / ".claude/agents").mkdir(parents=True)
        (self.project / ".claude/agents/a.md").symlink_to("/dev/zero")
        (self.project / ".mcp.json").symlink_to("/dev/zero")
        (self.project / ".claude/settings.json").symlink_to("/dev/zero")
        # In a child with a memory cap: reading /dev/zero whole would otherwise fill this machine's memory.
        code = ("import resource, sys; from pathlib import Path; resource.setrlimit(resource.RLIMIT_AS, (1 << 30, 1 << 30)); "
                "from server.harness import Harness; inv = Harness(Path(sys.argv[1])).inventory(Path(sys.argv[2])); "
                "print(len(inv['subagents']), len(inv['mcp']))")
        done = subprocess.run([sys.executable, "-c", code, str(self.state), str(self.project)], cwd=ROOT,
                              capture_output=True, text=True, timeout=60)
        self.assertEqual("0 0", done.stdout.strip(), done.stderr[-500:])

    def test_mcp_urls_show_only_their_host(self):
        (self.home / ".claude.json").write_text(json.dumps({"mcpServers": {
            "a": {"type": "http", "url": "HTTPS://u:tok3n@Api.Example.com/mcp?key=s3cret"},
            "b": {"type": "sse", "url": "https://u:p@ss@host.example/sse"}}}))
        inv = self.h.inventory(None)
        self.assertEqual({"a": "http · api.example.com", "b": "sse · host.example"}, {m["name"]: m["transport"] for m in inv["mcp"]})
        self.assertNotIn("s3cret", json.dumps(inv))
        self.assertNotIn("tok3n", json.dumps(inv))


class AttachmentFolderTests(unittest.IsolatedAsyncioTestCase):
    async def test_a_linked_gitignore_is_not_followed(self):
        with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, {"HOME": temp}):
            root = Path(temp) / "workspace"
            (root / "repo/.pocket-attachments").mkdir(parents=True)
            outside = Path(temp) / ".ssh/config"
            outside.parent.mkdir()
            (root / "repo/.pocket-attachments/.gitignore").symlink_to(outside)
            app = App(Path(temp) / "state", [root])
            try:
                result = await app.dispatch("attachments.folder", {"cwd": str(root / "repo")})
                self.assertEqual(str(root / "repo/.pocket-attachments"), result["path"])
                self.assertFalse(os.path.lexists(outside))
                fresh = root / "fresh"
                fresh.mkdir()
                await app.dispatch("attachments.folder", {"cwd": str(fresh)})
                self.assertIn("*", (fresh / ".pocket-attachments/.gitignore").read_text())
            finally:
                await app.close()


if __name__ == "__main__":
    unittest.main()
