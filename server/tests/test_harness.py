"""0.4: skills and harness across agents, uv-style manifests, slash command lists and account status."""
import asyncio
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import tomllib
import unittest
from unittest.mock import patch

from server import harness
from server.harness import Harness, RpcError, frontmatter, parse_source
from server.pocket_ade import App

FAKE = [sys.executable, str(Path(__file__).with_name("fake_acp.py"))]


def skill(folder: Path, name: str, description: str = "does things") -> Path:
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "SKILL.md").write_text(f"---\nname: {name}\ndescription: {description}\n---\n# {name}\n")
    return folder


class HarnessCase(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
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
        self.claude = self.home / ".claude"
        self.codex = self.home / ".codex"
        self.h = Harness(self.state)

    def tearDown(self):
        self.temp.cleanup()

    def rows(self, project=None):
        return {(r["scope"], r["name"]): r for r in self.h.inventory(project)["skills"]}

    def local_overrides(self):
        return json.loads((self.project / ".claude/settings.local.json").read_text()).get("skillOverrides", {})


class FrontmatterTests(unittest.TestCase):
    def test_quoted_folded_and_block_values(self):
        text = ("---\nname: run-workflow\ndescription: 'Write a script with ''agent'' and\n  `phase`.'\nmetadata:\n  namespace: system\n"
                "other: >-\n  folded\n  line\nblock: |\n  one\n  two\n---\nbody")
        meta = frontmatter(text)
        self.assertEqual("run-workflow", meta["name"])
        self.assertEqual("Write a script with 'agent' and `phase`.", meta["description"])
        self.assertEqual("folded line", meta["other"])
        self.assertEqual("one\ntwo", meta["block"])
        self.assertEqual({}, frontmatter("no header"))

    def test_sources_from_paths_git_urls_and_github_folder_links(self):
        self.assertEqual({"path": "~/workspace/x"}, parse_source("~/workspace/x"))
        self.assertEqual({"git": "https://github.com/o/r", "subdir": "skills/x", "rev": "main"},
                         parse_source("https://github.com/o/r/tree/main/skills/x"))
        self.assertEqual({"git": "https://github.com/o/r", "subdir": "skills/x", "rev": "v1"},
                         parse_source("https://github.com/o/r/blob/v1/skills/x/SKILL.md"))
        self.assertEqual({"git": "git@github.com:o/r.git", "rev": "abc"}, parse_source("git@github.com:o/r.git", rev="abc"))
        for bad in [("https://h/r", "../x", ""), ("https://h/r", "", "-x"), ("-https://h/r.git", "", "")]:
            with self.assertRaises(RpcError):
                parse_source(*bad)


class InventoryAndSwitchTests(HarnessCase):
    def test_one_row_per_skill_with_each_agents_copy_and_state(self):
        shared = skill(self.home / "workspace/skills/graph", "graph")
        (self.claude / "skills").mkdir(parents=True)
        (self.claude / "skills/graph").symlink_to(shared)
        (self.home / ".agents/skills").mkdir(parents=True)
        (self.home / ".agents/skills/graph").symlink_to(shared)
        skill(self.codex / "skills/only-codex", "only-codex")
        skill(self.codex / "skills/.system/hidden", "hidden")
        skill(self.project / ".claude/skills/local", "local", "project skill")
        rows = self.rows(self.project)
        self.assertEqual({"claude", "codex"}, set(rows[("global", "graph")]["agents"]))
        self.assertTrue(rows[("global", "graph")]["agents"]["claude"]["linked"])
        self.assertEqual(str(shared.resolve()), rows[("global", "graph")]["agents"]["codex"]["real"])
        self.assertIn(("global", "only-codex"), rows)
        self.assertNotIn(("global", "hidden"), rows)
        self.assertEqual("project skill", rows[("project", "local")]["description"])
        self.assertEqual("project", self.h.inventory(self.project)["skills"][0]["scope"])

    def test_global_switches_use_each_agents_own_setting_and_keep_the_rest(self):
        skill(self.claude / "skills/graph", "graph")
        target = skill(self.codex / "skills/graph", "graph")
        self.claude.mkdir(exist_ok=True)
        (self.claude / "settings.json").write_text(json.dumps({"model": "opus", "skillOverrides": {"keep": "name-only"}}))
        self.codex.mkdir(exist_ok=True)
        (self.codex / "config.toml").write_text('model = "gpt"\n\n[projects."/x"]\ntrust_level = "trusted"\n')
        self.h.switch(None, "graph", "claude", "user-invocable-only")
        self.h.switch(None, "graph", "codex", "off")
        settings = json.loads((self.claude / "settings.json").read_text())
        self.assertEqual({"keep": "name-only", "graph": "user-invocable-only"}, settings["skillOverrides"])
        self.assertEqual("opus", settings["model"])
        config = tomllib.loads((self.codex / "config.toml").read_text())
        self.assertEqual("trusted", config["projects"]["/x"]["trust_level"])
        self.assertEqual([{"path": str(target.resolve() / "SKILL.md"), "enabled": False}], config["skills"]["config"])
        agents = self.rows()[("global", "graph")]["agents"]
        self.assertEqual(("user-invocable-only", "off"), (agents["claude"]["state"], agents["codex"]["state"]))
        self.h.switch(None, "graph", "claude", "on")
        self.h.switch(None, "graph", "codex", "on")
        self.assertEqual({"keep": "name-only"}, json.loads((self.claude / "settings.json").read_text())["skillOverrides"])
        self.assertEqual('model = "gpt"\n\n[projects."/x"]\ntrust_level = "trusted"\n', (self.codex / "config.toml").read_text())

    def test_settings_symlinked_from_dotfiles_stay_symlinks(self):
        dotfiles = self.home / "dotfiles/claude-settings.json"
        dotfiles.parent.mkdir(parents=True)
        dotfiles.write_text("{}")
        self.claude.mkdir()
        (self.claude / "settings.json").symlink_to(dotfiles)
        skill(self.claude / "skills/graph", "graph")
        self.h.switch(None, "graph", "claude", "off")
        self.assertTrue((self.claude / "settings.json").is_symlink())
        self.assertEqual({"graph": "off"}, json.loads(dotfiles.read_text())["skillOverrides"])

    def test_broken_config_is_never_overwritten(self):
        skill(self.codex / "skills/graph", "graph")
        (self.codex / "config.toml").write_text("[skills]\nconfig = []\n")  # An inline array cannot take [[skills.config]].
        with self.assertRaises(RpcError):
            self.h.switch(None, "graph", "codex", "off")
        self.assertEqual("[skills]\nconfig = []\n", (self.codex / "config.toml").read_text())
        self.claude.mkdir(exist_ok=True)
        (self.claude / "settings.json").write_text("{not json")
        skill(self.claude / "skills/graph", "graph")
        with self.assertRaises(RpcError):
            self.h.switch(None, "graph", "claude", "off")
        self.assertEqual("{not json", (self.claude / "settings.json").read_text())

    def test_project_switches_go_through_the_manifest_into_local_settings(self):
        skill(self.claude / "skills/graph", "graph")
        skill(self.claude / "skills/eli5", "eli5")
        skill(self.home / ".agents/skills/graph", "graph")
        report = self.h.switch(self.project, "graph", "claude", "off")
        self.assertIn("Codex", " ".join(report["warnings"]))
        manifest = tomllib.loads((self.project / ".pocket/harness.toml").read_text())
        self.assertEqual({"graph": "off"}, manifest["switches"])
        self.assertEqual({"graph": "off"}, self.local_overrides())
        rows = self.rows(self.project)
        self.assertEqual(("on", "off"), (rows[("global", "graph")]["agents"]["claude"]["state"], rows[("global", "graph")]["agents"]["claude"]["here"]))
        # Someone's own override survives; ours goes away when switched back.
        overrides = {**self.local_overrides(), "mine": "name-only"}
        (self.project / ".claude/settings.local.json").write_text(json.dumps({"skillOverrides": overrides, "env": {"A": "1"}}))
        self.h.switch(self.project, "graph", "claude", "on")
        self.assertEqual({"mine": "name-only"}, self.local_overrides())
        self.assertNotIn("switches", tomllib.loads((self.project / ".pocket/harness.toml").read_text()))
        # A value written by hand needs an explicit switch to change.
        (self.project / ".claude/settings.local.json").write_text(json.dumps({"skillOverrides": {"eli5": "off"}}))
        self.h.switch(self.project, "eli5", "claude", "on")
        self.assertEqual("on", self.local_overrides()["eli5"])
        self.assertIn("/.claude/settings.local.json", (self.project / ".git/info/exclude").read_text())

    def test_project_brings_back_a_skill_switched_off_everywhere(self):
        skill(self.claude / "skills/graph", "graph")
        self.h.switch(None, "graph", "claude", "off")
        self.h.switch(self.project, "graph", "claude", "on")
        self.assertEqual({"graph": "on"}, self.local_overrides())
        self.assertEqual("on", self.rows(self.project)[("global", "graph")]["agents"]["claude"]["here"])

    def test_codex_cannot_hide_a_global_skill_in_one_project(self):
        skill(self.home / ".agents/skills/graph", "graph")
        with self.assertRaisesRegex(RpcError, "Codex"):
            self.h.switch(self.project, "graph", "codex", "off")
        with self.assertRaises(RpcError):
            self.h.switch(None, "graph", "antigravity", "off")

    def test_only_mode_hides_every_global_claude_skill_unless_switched_on(self):
        for name in ("a", "b", "c"):
            skill(self.claude / "skills" / name, name)
        self.h.mode(self.project, "none")
        self.assertEqual({"a": "off", "b": "off", "c": "off"}, self.local_overrides())
        self.h.switch(self.project, "b", "claude", "on")
        self.assertEqual({"a": "off", "b": "on", "c": "off"}, self.local_overrides())
        skill(self.claude / "skills/d", "d")  # Installed later; the next sync hides it too.
        self.h.sync(self.project)
        self.assertEqual("off", self.local_overrides()["d"])
        self.h.mode(self.project, "all")
        self.assertEqual({"b": "on"}, self.local_overrides())
        self.assertEqual("all", self.h.inventory(self.project)["project"]["globalSkills"])

    def test_plugins_switch_like_skills(self):
        install = self.claude / "plugins/cache/m/tool/1.0"
        skill(install / "skills/do", "do", "plugin skill")
        (install / ".claude-plugin").mkdir(parents=True)
        (install / ".claude-plugin/plugin.json").write_text(json.dumps({"name": "tool", "description": "A plugin"}))
        (self.claude / "plugins/installed_plugins.json").write_text(json.dumps({"version": 2, "plugins": {
            "tool@m": [{"scope": "user", "installPath": str(install), "version": "1.0"}]}}))
        (self.claude / "settings.json").write_text(json.dumps({"enabledPlugins": {"tool@m": True}}))
        plugin = self.h.inventory(self.project)["plugins"][0]
        self.assertEqual(("tool:do", "on", "on"), (plugin["skills"][0]["name"], plugin["state"], plugin["here"]))
        self.h.switch_plugin(self.project, "tool@m", False)
        self.assertEqual({"tool@m": False}, json.loads((self.project / ".claude/settings.local.json").read_text())["enabledPlugins"])
        self.assertEqual("off", self.h.inventory(self.project)["plugins"][0]["here"])
        self.h.switch_plugin(self.project, "tool@m", True)
        self.assertNotIn("enabledPlugins", json.loads((self.project / ".claude/settings.local.json").read_text()))
        with self.assertRaises(RpcError):
            self.h.switch_plugin(None, "unknown@m", True)

    def test_read_only_lists_harness_files_and_never_secrets(self):
        skill(self.claude / "skills/graph", "graph")
        (self.claude / "CLAUDE.md").write_text("# House rules\nbe brief\n")
        (self.claude / "agents").mkdir()
        (self.claude / "agents/reviewer.md").write_text("---\nname: reviewer\ndescription: Reviews diffs\n---\n")
        (self.claude / "settings.json").write_text(json.dumps({"hooks": {"Stop": [{"hooks": [{"type": "command", "command": "x"}]}]}}))
        (self.home / ".claude.json").write_text(json.dumps({"mcpServers": {"wiki": {"command": "/opt/wiki", "env": {"TOKEN": "s3cret"}},
                                                                            "web": {"type": "http", "url": "https://u:p@api.example.com/mcp"}}}))
        inv = self.h.inventory(self.project)
        self.assertEqual("House rules", inv["instructions"][0]["summary"])
        self.assertEqual("Reviews diffs", inv["subagents"][0]["description"])
        self.assertEqual([("Stop", 1)], [(h["event"], h["count"]) for h in inv["hooks"]])
        self.assertEqual({"wiki": "stdio · wiki", "web": "http · api.example.com"}, {m["name"]: m["transport"] for m in inv["mcp"]})
        self.assertNotIn("s3cret", json.dumps(inv))
        self.assertIn("# graph", self.h.read(str((self.claude / "skills/graph/SKILL.md").resolve()), self.project)["content"])
        with self.assertRaises(RpcError):
            self.h.read(str(self.home / ".claude.json"), self.project)


class ManifestTests(HarnessCase):
    def test_project_skill_links_for_each_agent_and_unlinks_on_remove(self):
        source = skill(self.home / "workspace/skills/paper", "paper", "reads papers")
        report = self.h.add(self.project, str(source))
        links = [self.project / ".claude/skills/paper", self.project / ".agents/skills/paper"]
        self.assertEqual(sorted(map(str, links)), sorted(report["linked"]))
        self.assertTrue(all(link.is_symlink() and link.resolve() == source for link in links))
        manifest = tomllib.loads((self.project / ".pocket/harness.toml").read_text())
        self.assertEqual({"path": "~/workspace/skills/paper"}, manifest["skills"]["paper"])
        lock = tomllib.loads((self.project / ".pocket/harness.lock").read_text())
        self.assertEqual([{"name": "paper", "source": "path:~/workspace/skills/paper"}], lock["skill"])
        exclude = (self.project / ".git/info/exclude").read_text()
        self.assertIn("/.claude/skills/paper\n", exclude)
        self.assertEqual("reads papers", self.rows(self.project)[("project", "paper")]["description"])
        self.assertEqual({"linked": [], "removed": [], "conflicts": [], "warnings": [], "errors": []}, self.h.sync(self.project))
        self.h.install(self.project, "paper", "codex", False)
        self.assertFalse(os.path.lexists(links[1]))
        self.assertEqual(["claude"], tomllib.loads((self.project / ".pocket/harness.toml").read_text())["skills"]["paper"]["agents"])
        report = self.h.remove(self.project, "paper")
        self.assertEqual([str(links[0])], report["removed"])
        self.assertTrue(source.is_dir())
        self.assertNotIn("/.claude/skills/paper", (self.project / ".git/info/exclude").read_text())

    def test_someone_elses_folder_is_a_conflict_not_overwritten(self):
        source = skill(self.home / "workspace/skills/paper", "paper")
        mine = skill(self.project / ".claude/skills/paper", "paper", "hand made")
        report = self.h.add(self.project, str(source))
        self.assertEqual([str(mine)], report["conflicts"])
        self.assertFalse(mine.is_symlink())
        self.h.remove(self.project, "paper")
        self.assertTrue((mine / "SKILL.md").is_file())

    def test_repo_relative_sources_and_paths_outside_roots(self):
        skill(self.project / "tools/skills/lint", "lint")
        self.h.add(self.project, "tools/skills/lint", agents=["claude"])
        self.assertEqual({"path": "./tools/skills/lint", "agents": ["claude"]},
                         tomllib.loads((self.project / ".pocket/harness.toml").read_text())["skills"]["lint"])
        self.assertFalse(os.path.lexists(self.project / ".agents/skills/lint"))
        outside = skill(Path(self.temp.name) / "elsewhere/x", "x")
        with self.assertRaises(RpcError):
            self.h.add(self.project, str(outside), allowed=lambda p: p.is_relative_to(self.home / "workspace"))
        with self.assertRaises(RpcError):
            self.h.add(self.project, str(self.home))  # No SKILL.md.

    def test_adopting_a_global_skill_installs_it_for_another_agent(self):
        source = skill(self.home / "workspace/skills/graph", "graph")
        (self.claude / "skills").mkdir(parents=True)
        (self.claude / "skills/graph").symlink_to(source)
        self.h.install(None, "graph", "codex", True)
        link = self.home / ".agents/skills/graph"
        self.assertTrue(link.is_symlink() and link.resolve() == source)
        global_manifest = tomllib.loads((self.state / "harness/global.toml").read_text())
        self.assertEqual({"path": "~/workspace/skills/graph"}, global_manifest["skills"]["graph"])
        self.assertEqual({"claude", "codex"}, set(self.rows()[("global", "graph")]["agents"]))
        self.h.install(None, "graph", "claude", False)  # A link Pocket did not make is still Pocket's once adopted.
        self.assertFalse(os.path.lexists(self.claude / "skills/graph"))
        self.assertTrue(source.is_dir())

    def test_a_project_can_give_codex_a_global_claude_skill_for_itself(self):
        source = skill(self.home / "workspace/skills/graph", "graph")
        (self.claude / "skills").mkdir(parents=True)
        (self.claude / "skills/graph").symlink_to(source)
        self.h.install(self.project, "graph", "codex", True)
        self.assertEqual(source, (self.project / ".agents/skills/graph").resolve())
        self.assertFalse(os.path.lexists(self.home / ".agents/skills/graph"))
        self.assertFalse(os.path.lexists(self.project / ".claude/skills/graph"))
        self.assertEqual({"path": "~/workspace/skills/graph", "agents": ["codex"]},
                         tomllib.loads((self.project / ".pocket/harness.toml").read_text())["skills"]["graph"])
        with self.assertRaises(RpcError):  # Taking a global skill away belongs to the global tab.
            Harness(self.state).install(Path(self.temp.name), "graph", "claude", False)
        self.h.install(self.project, "graph", "codex", False)  # Last agent gone: out of the manifest.
        self.assertFalse(os.path.lexists(self.project / ".agents/skills/graph"))
        self.assertNotIn("graph", tomllib.loads((self.project / ".pocket/harness.toml").read_text()).get("skills", {}))
        with self.assertRaises(RpcError):
            self.h.add(self.project, str(source), agents=[])

    def test_a_real_folder_is_kept_when_its_agent_is_removed(self):
        folder = skill(self.claude / "skills/graph", "graph")
        self.h.install(None, "graph", "codex", True)
        self.assertEqual(folder, (self.home / ".agents/skills/graph").resolve())
        report = self.h.install(None, "graph", "claude", False)
        self.assertTrue(folder.is_dir())
        self.assertIn("지우지 않았어요", " ".join(report["warnings"]))

    def test_git_sources_are_fetched_into_the_store_and_pinned_by_the_lock(self):
        repo = Path(self.temp.name) / "remote"
        skill(repo / "skills/notes", "notes", "v1")
        run = lambda *a: subprocess.run(["git", "-C", str(repo), *a], check=True, capture_output=True)
        run("init", "-q", "-b", "main")
        run("add", "-A")
        run("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "v1")
        first = subprocess.run(["git", "-C", str(repo), "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip()
        url = repo.as_uri()
        with patch.object(harness, "GIT_URL", re.compile(r"(file://|https://)")):
            report = self.h.add(self.project, url, subdir="skills/notes")
            self.assertEqual("notes", report["name"])
            lock = tomllib.loads((self.project / ".pocket/harness.lock").read_text())["skill"][0]
            self.assertEqual((first, f"git:{url}#skills/notes"), (lock["rev"], lock["source"]))
            stored = (self.project / ".claude/skills/notes").resolve()
            self.assertTrue(stored.is_relative_to(self.state / "harness/store"))
            (repo / "skills/notes/SKILL.md").write_text("---\nname: notes\ndescription: v2\n---\n")
            run("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qam", "v2")
            self.h.sync(self.project)  # Locked: still v1.
            self.assertEqual(stored, (self.project / ".claude/skills/notes").resolve())
            self.h.sync(self.project, upgrade=True)
            self.assertIn("v2", (self.project / ".claude/skills/notes/SKILL.md").read_text())
            self.assertNotEqual(first, tomllib.loads((self.project / ".pocket/harness.lock").read_text())["skill"][0]["rev"])

    def test_a_source_that_disappears_keeps_its_links_until_fixed(self):
        source = skill(self.home / "workspace/skills/paper", "paper")
        self.h.add(self.project, str(source))
        moved = source.rename(source.with_name("moved"))
        report = self.h.sync(self.project)
        self.assertTrue(report["errors"])
        self.assertTrue((self.project / ".claude/skills/paper").is_symlink())
        moved.rename(source)

    def test_cli_add_list_and_sync(self):
        source = skill(self.home / "workspace/skills/paper", "paper", "reads papers")
        out = subprocess.run([sys.executable, str(Path(harness.__file__).with_name("pocket_ade.py")), "harness", "add", str(source),
                              "--project", str(self.project), "--state-dir", str(self.state)], capture_output=True, text=True,
                             env={**os.environ, "HOME": str(self.home)})
        self.assertEqual(0, out.returncode, out.stdout + out.stderr)
        self.assertIn("paper 추가", out.stdout)
        listing = subprocess.run([sys.executable, str(Path(harness.__file__).with_name("pocket_ade.py")), "harness", "list",
                                  "--project", str(self.project), "--state-dir", str(self.state)], capture_output=True, text=True,
                                 env={**os.environ, "HOME": str(self.home)})
        self.assertIn("paper", listing.stdout)
        self.assertIn("reads papers", listing.stdout)


class CommandsAndAccountsTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        base = Path(self.temp.name)
        self.root = base / "project"
        skill(self.root / ".claude/skills/fake-skill", "fake-skill")
        self.app = App(base / "state", [self.root], agent_command=FAKE, agent_env={**os.environ, "POCKET_TEST_ROOT": str(self.root)})
        self.app.agents = {"claude": self.app.agent}

    async def asyncTearDown(self):
        await self.app.close()
        self.temp.cleanup()

    async def test_agent_commands_reach_the_phone_and_survive_a_reopen(self):
        view = await self.app.dispatch("sessions.new", {"cwd": str(self.root), "view": "turns"})
        for _ in range(100):
            if self.app.sessions[view["id"]].commands_version:
                break
            await asyncio.sleep(.02)
        data = await self.app.dispatch("sessions.commands", {"id": view["id"]})
        self.assertEqual(["usage", "review", "fake-skill"], [c["name"] for c in data["commands"]])
        self.assertEqual(("focus area", "Review the changes"), (data["commands"][1]["hint"], data["commands"][1]["description"]))
        self.assertEqual([False, False, True], [c["skill"] for c in data["commands"]])
        self.assertEqual(1, (await self.app.dispatch("sessions.get", {"id": view["id"], "view": "turns"}))["commandsVersion"])
        self.app.sessions[view["id"]].commands = []  # As after a daemon restart, before the agent repeats it.
        self.assertEqual(3, len((await self.app.dispatch("sessions.commands", {"id": view["id"]}))["commands"]))

    async def test_account_status_login_terminal_and_logout(self):
        data = await self.app.dispatch("auth.status", {})
        claude = data["agents"][0]
        self.assertEqual(("authenticated", "Claude Max", "max"), (claude["state"], claude["accounts"][0]["label"], claude["accounts"][0]["plan"]))
        self.assertEqual(["fake-login"], [m["id"] for m in claude["methods"]])
        self.assertTrue(claude["logout"])
        terminal = await self.app.dispatch("auth.login", {"agent": "claude", "method": "fake-login", "cwd": str(self.root)})
        self.assertEqual("Claude 로그인", terminal["name"])
        for _ in range(200):
            output = self.app.terminals.output(terminal["id"])
            if b"fake-login-ok" in __import__("base64").b64decode(output["data"]).replace(b"echo fake-login-ok", b""):
                break
            await asyncio.sleep(.02)
        else:
            self.fail("login command did not run in the terminal")
        with self.assertRaises(RpcError):
            await self.app.dispatch("auth.login", {"agent": "claude", "method": "nope"})
        after = await self.app.dispatch("auth.logout", {"agent": "claude"})
        self.assertEqual("unauthenticated", after["state"])
        self.app.terminals.release(terminal["id"])


if __name__ == "__main__":
    unittest.main()
