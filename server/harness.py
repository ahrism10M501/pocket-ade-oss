"""Skills and the rest of each agent's harness: what is loaded where, on/off switches, uv-style manifests.

Checked against Claude Code 2.1 (claude-agent-acp 0.107) and Codex 0.166:
- Claude loads ~/.claude/skills and <project>/.claude/skills. The `skillOverrides` setting
  (on | name-only | user-invocable-only | off) is deep-merged from user, project and local settings, so
  <project>/.claude/settings.local.json can hide a global skill there, or bring back one switched off globally.
- Codex loads ~/.agents/skills, ~/.codex/skills and <project>/.agents/skills and resolves symlinks.
  It reads `[[skills.config]] enabled = false` only from ~/.codex/config.toml, so a global skill cannot be
  hidden in one project; a skill wanted in some projects only is installed in those projects instead.
- Antigravity skills are listed, not switched.

A manifest (<project>/.pocket/harness.toml, or <state>/harness/global.toml for every project) declares
skills from a local folder or a git repository. harness.lock pins git commits and content hashes. Sync links
the skills into each agent's folder and applies the project's switches, like `uv sync` for a virtualenv.
Pocket only removes links it made; it never deletes a folder someone put there by hand.
"""
from __future__ import annotations

import contextlib
import errno
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import tempfile
import tomllib
from urllib.parse import urlsplit

try:
    from .common import ENGINE_NAMES, RpcError, claude_home, codex_home
except ImportError:
    from common import ENGINE_NAMES, RpcError, claude_home, codex_home

STATES = ("on", "name-only", "user-invocable-only", "off")
INSTALLABLE = ("claude", "codex")
PROJECT_DIRS = {"claude": ".claude/skills", "codex": ".agents/skills", "antigravity": ".agents/skills"}
MANIFEST, LOCK = Path(".pocket/harness.toml"), Path(".pocket/harness.lock")
BEGIN, END = "# >>> pocket-ade (managed by Pocket ADE) >>>", "# <<< pocket-ade <<<"
BLOCK = re.compile(rf"^{re.escape(BEGIN)}\n(.*?)^{re.escape(END)}\n?", re.M | re.S)
GAP_AND_BLOCK = re.compile(rf"\n?^{re.escape(BEGIN)}\n.*?^{re.escape(END)}\n?", re.M | re.S)
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,79}")
GIT_URL = re.compile(r"(https://|ssh://|git@)")  # No file:// — a local folder is added as a path.
CODEX_PROJECT_LIMIT = ("Codex는 전역 스킬을 프로젝트마다 끌 수 없어요(스킬 켜고 끄기를 사용자 설정에서만 읽음). "
                       "일부 프로젝트에서만 쓰려면 전역에서 빼고 그 프로젝트에 추가해 주세요.")


def global_dirs(agent: str) -> list[Path]:
    home = Path.home()
    return {"claude": [claude_home() / "skills"],
            "codex": [home / ".agents/skills", codex_home() / "skills"],
            "antigravity": [home / ".gemini/config/skills", home / ".gemini/antigravity/skills"]}[agent]


# --- Reading skills ---------------------------------------------------------------------

def unquote(value: str) -> str:
    if len(value) >= 2 and value[0] == value[-1] == "'":
        return value[1:-1].replace("''", "'")
    if len(value) >= 2 and value[0] == value[-1] == '"':
        with contextlib.suppress(ValueError):
            return json.loads(value)
        return value[1:-1]
    return value


def frontmatter(text: str) -> dict[str, str]:
    """Top-level `key: value` pairs of a SKILL.md header: plain, quoted, folded or block scalars."""
    lines = text.splitlines()
    if not lines or lines[0].strip() != "---":
        return {}
    fields, key, style, parts = {}, None, "", []

    def flush():
        if key:
            kept = [p.strip() for p in parts if p.strip() or style == "|"]
            fields[key] = unquote(("\n" if style == "|" else " ").join(kept).strip())
    for line in lines[1:]:
        if line.strip() == "---":
            break
        match = re.match(r"([A-Za-z0-9_-]+):(?:\s+(.*))?$", line)
        if match and not line[:1].isspace():
            flush()
            key, rest = match[1], (match[2] or "").strip()
            style, parts = (rest[0], []) if rest[:1] in ("|", ">") else ("", [rest])
        elif key:
            parts.append(line)
    flush()
    return fields


def read_skill(folder: Path) -> dict | None:
    file = folder / "SKILL.md"
    try:
        if not file.is_file():
            return None
        with file.open(encoding="utf-8", errors="replace") as f:
            head = f.read(16384)
        real = folder.resolve()
    except OSError:
        return None
    meta = frontmatter(head)
    return {"name": meta.get("name") or folder.name, "description": " ".join(meta.get("description", "").split())[:1200],
            "path": str(folder), "real": str(real), "linked": folder.is_symlink()}


def skills_in(base: Path) -> list[dict]:
    try:
        entries = sorted(base.iterdir())
    except OSError:
        return []
    return [s for e in entries if not e.name.startswith(".") and (s := read_skill(e))]


def skill_names(agent: str, project: Path | None) -> set[str]:
    """Skill names an agent loads in a folder, to tell skills apart from commands in its slash list."""
    names = {s["name"] for base in global_dirs(agent) for s in skills_in(base)}
    return names | ({s["name"] for s in skills_in(project / PROJECT_DIRS[agent])} if project else set())


def markdown_docs(base: Path) -> list[dict]:
    """Subagent or command files: one Markdown file each, described in its header."""
    try:
        entries = sorted(base.glob("*.md"))
    except OSError:
        return []
    docs = []
    for path in entries:
        with contextlib.suppress(OSError):
            meta = frontmatter(read_text(path, errors="replace")[:16384])
            docs.append({"name": meta.get("name") or path.stem, "description": " ".join(meta.get("description", "").split())[:600], "path": str(path)})
    return docs


# --- Settings files -----------------------------------------------------------------------

def read_text(path: Path, errors: str = "strict", limit: int = 16 * 1024 * 1024) -> str:
    """A regular file's text. A cloned repository can link a settings or Markdown file to /dev/zero,
    a FIFO or a huge file; reading that whole would exhaust or hang the daemon."""
    with open(os.open(path, os.O_RDONLY | os.O_NONBLOCK | os.O_NOCTTY), "rb") as f:
        if not stat.S_ISREG(os.fstat(f.fileno()).st_mode):
            raise OSError(errno.EINVAL, "not a regular file", str(path))
        data = f.read(limit + 1)
    if len(data) > limit:
        raise OSError(errno.EFBIG, "file too large", str(path))
    return data.decode(errors=errors)


def read_json(path: Path) -> dict:
    with contextlib.suppress(OSError, ValueError):
        data = json.loads(read_text(path))
        if isinstance(data, dict):
            return data
    return {}


def read_toml(path: Path) -> dict:
    try:
        return tomllib.loads(read_text(path))
    except FileNotFoundError:
        return {}
    except (OSError, tomllib.TOMLDecodeError) as e:
        raise RpcError(f"{path}을(를) 읽을 수 없습니다: {e}") from e


def quiet_toml(path: Path) -> dict:
    with contextlib.suppress(RpcError):
        return read_toml(path)
    return {}


def atomic_write(path: Path, text: str):
    """Replace a file in one step, through a symlink (dotfile setups) and keeping its permissions."""
    path = path.resolve() if path.is_symlink() else path
    path.parent.mkdir(parents=True, exist_ok=True)
    mode = path.stat().st_mode & 0o777 if path.exists() else 0o600
    fd, temp = tempfile.mkstemp(dir=path.parent, prefix="." + path.name + ".")
    try:
        with os.fdopen(fd, "w") as f:
            f.write(text)
        os.chmod(temp, mode)
        os.replace(temp, path)
    except BaseException:
        with contextlib.suppress(OSError):
            os.unlink(temp)
        raise


def update_json(path: Path, section: str, changes: dict):
    """Set keys of one object in a JSON settings file; a None value removes the key. Other keys stay."""
    if not changes:
        return
    try:
        data = json.loads(path.read_text())
    except FileNotFoundError:
        data = {}
    except (OSError, ValueError) as e:
        raise RpcError(f"{path}을(를) 읽을 수 없어 바꾸지 않았습니다: {e}") from e
    if not isinstance(data, dict) or not isinstance(data.get(section, {}), dict):
        raise RpcError(f"{path}의 형식이 예상과 달라 바꾸지 않았습니다.")
    table = dict(data.get(section) or {})
    for key, value in changes.items():
        if value is None:
            table.pop(key, None)
        else:
            table[key] = value
    if table:
        data[section] = table
    else:
        data.pop(section, None)
    if data or path.exists():
        atomic_write(path, json.dumps(data, ensure_ascii=False, indent=2) + "\n")


def replace_block(text: str, body: str) -> str:
    """Rewrite Pocket's marked region of a hand-edited file, appending it when absent."""
    block = f"{BEGIN}\n{body}{END}\n" if body else ""
    if BLOCK.search(text):
        # Removing the block also removes the blank line put before it, so the file reads as before.
        return (BLOCK if block else GAP_AND_BLOCK).sub(lambda _: block, text, count=1)
    if not block:
        return text
    return text + ("\n" if text and not text.endswith("\n") else "") + ("\n" if text.strip() else "") + block


def claude_layers(project: Path | None) -> list[Path]:
    layers = [claude_home() / "settings.json"]
    if project:
        layers += [project / ".claude/settings.json", project / ".claude/settings.local.json"]
    return layers


def merged(layers: list[Path], section: str) -> dict:
    out = {}
    for path in layers:
        value = read_json(path).get(section)
        if isinstance(value, dict):
            out.update(value)
    return out


def state_of(value) -> str:
    return value if value in STATES else "on"


def codex_disabled() -> tuple[set[str], set[str]]:
    """Skill names and SKILL.md paths switched off in the Codex user config."""
    names, paths = set(), set()
    for entry in (quiet_toml(codex_home() / "config.toml").get("skills") or {}).get("config") or []:
        if isinstance(entry, dict) and entry.get("enabled") is False:
            if isinstance(entry.get("name"), str):
                names.add(entry["name"])
            if isinstance(entry.get("path"), str):
                with contextlib.suppress(OSError):
                    paths.add(str(Path(entry["path"]).expanduser().resolve()))
    return names, paths


def codex_switch(skill_file: str, enabled: bool):
    config = codex_home() / "config.toml"
    try:
        text = config.read_text()
    except FileNotFoundError:
        text = ""
    found = BLOCK.search(text)
    paths = [json.loads(x) for x in re.findall(r'^path = (".*")$', found[1], re.M)] if found else []
    paths = [p for p in paths if p != skill_file] + ([] if enabled else [skill_file])
    body = "".join(f"[[skills.config]]\npath = {json.dumps(p, ensure_ascii=False)}\nenabled = false\n\n" for p in paths)
    new = replace_block(text, body)
    try:
        tomllib.loads(new)
    except tomllib.TOMLDecodeError as e:
        raise RpcError(f"{config}에 스킬 설정을 넣으면 TOML 형식이 깨져서 바꾸지 않았습니다: {e}") from e
    if new != text:
        atomic_write(config, new)


# --- Manifests and the store -------------------------------------------------------------

def toml_key(key: str) -> str:
    return key if re.fullmatch(r"[A-Za-z0-9_-]+", key) else json.dumps(key, ensure_ascii=False)


def toml_value(value) -> str:
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, list):
        return "[" + ", ".join(toml_value(x) for x in value) + "]"
    return json.dumps(str(value), ensure_ascii=False)


def table(header: str, values: dict) -> list[str]:
    return [header] + [f"{toml_key(k)} = {toml_value(v)}" for k, v in values.items()] + [""]


def dump_manifest(data: dict) -> str:
    out = ["# Pocket ADE harness: the skills this scope uses. Pocket's 동기화 or",
           "# `python3 server/pocket_ade.py harness sync` applies it. Pocket rewrites this file without comments.", ""]
    if data.get("harness"):
        out += table("[harness]", data["harness"])
    for name, spec in sorted((data.get("skills") or {}).items()):
        out += table(f"[skills.{toml_key(name)}]", spec)
    if data.get("switches"):
        out += table("[switches]", dict(sorted(data["switches"].items())))
    return "\n".join(out)


def dump_lock(entries: list[dict]) -> str:
    out = ["# Generated by Pocket ADE from harness.toml. Do not edit.", "version = 1", ""]
    for entry in sorted(entries, key=lambda e: e["name"]):
        out += table("[[skill]]", {k: entry[k] for k in ("name", "source", "ref", "rev", "hash") if entry.get(k)})
    return "\n".join(out)


def check_name(name: str):
    if not isinstance(name, str) or not NAME.fullmatch(name):
        raise RpcError(f"스킬 이름이 올바르지 않습니다: {name!r}")


def parse_source(text: str, subdir: str = "", rev: str = "") -> dict:
    """A local folder, a git URL, or a GitHub folder link (…/tree/<ref>/<folder>)."""
    text, subdir, rev = text.strip(), subdir.strip().strip("/"), rev.strip()
    github = re.fullmatch(r"https://github\.com/([\w.-]+)/([\w.-]+?)(?:\.git)?/(?:tree|blob)/([^/\s]+)(?:/(\S*))?", text)
    if github:
        url = f"https://github.com/{github[1]}/{github[2]}"
        rev = rev or github[3]
        subdir = subdir or re.sub(r"/?SKILL\.md$", "", github[4] or "").strip("/")
    elif GIT_URL.match(text) or text.endswith(".git"):
        url = text
    elif text:
        return {"path": text}
    else:
        raise RpcError("스킬 폴더 경로나 Git 주소를 입력해 주세요.")
    spec = {"git": url}
    if subdir:
        spec["subdir"] = subdir
    if rev:
        spec["rev"] = rev
    check_spec(spec)
    return spec


def check_spec(spec) -> dict:
    if not isinstance(spec, dict) or ("path" in spec) == ("git" in spec):
        raise RpcError("스킬 출처는 path 또는 git 중 하나여야 합니다.")
    if "git" in spec:
        url = spec["git"]
        if not isinstance(url, str) or url.startswith("-") or re.search(r"\s", url) or not GIT_URL.match(url):
            raise RpcError("Git 주소는 https://, ssh:// 또는 git@ 형식이어야 합니다.")
        if spec.get("rev") and not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._/-]{0,199}", str(spec["rev"])):
            raise RpcError("Git 버전(rev) 형식이 올바르지 않습니다.")
        if ".." in Path(str(spec.get("subdir", ""))).parts or str(spec.get("subdir", "")).startswith("/"):
            raise RpcError("하위 폴더(subdir)는 저장소 안의 상대 경로여야 합니다.")
    agents = spec.get("agents")
    if agents is not None and (not isinstance(agents, list) or not set(agents) <= set(INSTALLABLE)):
        raise RpcError("agents에는 claude, codex만 넣을 수 있습니다.")
    return spec


def tree_hash(folder: Path, limit: int = 64 * 1024 * 1024) -> str:
    digest, total = hashlib.sha256(), 0
    for top, dirs, files in os.walk(folder):
        dirs[:] = sorted(d for d in dirs if d not in {".git", "__pycache__"})
        for name in sorted(files + [d for d in dirs if os.path.islink(os.path.join(top, d))]):
            path = Path(top) / name
            rel = path.relative_to(folder).as_posix()
            if path.is_symlink():
                digest.update(f"L {rel} {os.readlink(path)}\0".encode())
            elif path.is_file():
                data = path.read_bytes()
                total += len(data)
                if total > limit:
                    raise RpcError(f"{folder} 스킬 폴더가 64MB를 넘습니다.")
                digest.update(f"F {rel} {len(data)}\0".encode() + data)
    return "sha256:" + digest.hexdigest()


def git(*args: str, cwd: Path) -> str:
    try:
        done = subprocess.run(["git", *args], cwd=cwd, capture_output=True, text=True, timeout=180,
                              env={**os.environ, "GIT_TERMINAL_PROMPT": "0"})
    except subprocess.TimeoutExpired as e:
        raise RpcError("Git 응답 시간이 초과됐습니다.") from e
    if done.returncode:
        lines = done.stderr.strip().splitlines()
        raise RpcError("Git 저장소를 가져오지 못했습니다" + (f": {lines[-1]}" if lines else "."))
    return done.stdout


class Scope:
    """Every project (global) or one project: where its manifest lives and where its links go."""
    def __init__(self, state: Path, project: Path | None):
        self.state, self.project = state, project
        self.manifest = project / MANIFEST if project else state / "harness/global.toml"
        self.lock = project / LOCK if project else state / "harness/global.lock"
        self.key = str(project) if project else "global"

    def install_dir(self, agent: str) -> Path:
        return self.project / PROJECT_DIRS[agent] if self.project else global_dirs(agent)[0]

    def check_writable(self):
        """Run before changing a project: the files and folders Pocket writes must stay inside it."""
        if self.project:
            in_project(self.project, self.manifest, self.lock, self.project / ".claude/settings.local.json",
                       *(self.install_dir(agent) for agent in INSTALLABLE))

    def source_path(self, text: str) -> Path:
        path = Path(text).expanduser()
        return (path if path.is_absolute() else (self.project or Path.home()) / path).resolve()

    def portable(self, folder: Path) -> str:
        """Write sources so the manifest still works for the same layout on another machine."""
        if self.project and folder.is_relative_to(self.project):
            return "./" + folder.relative_to(self.project).as_posix()
        if folder.is_relative_to(Path.home()):
            return "~/" + folder.relative_to(Path.home()).as_posix()
        return str(folder)


def in_project(project: Path, *paths: Path):
    """A cloned repository can hold symlinks such as `.pocket/harness.lock -> ~/.bashrc` or
    `.claude -> ~/.claude`. Writing through them would replace files or plant skills outside the project."""
    root = project.resolve()
    for path in paths:
        try:
            inside = path.resolve().is_relative_to(root)
        except (OSError, RuntimeError):  # A symlink loop.
            inside = False
        if not inside:
            raise RpcError(f"{path}이(가) 프로젝트 밖을 가리키는 링크라 바꾸지 않았습니다.")


def find_project(path: Path, allowed) -> Path:
    """The nearest folder with a harness manifest or a git repository; otherwise the folder itself."""
    for candidate in [path, *path.parents]:
        if not allowed(candidate):
            break
        if (candidate / MANIFEST).is_file() or (candidate / ".git").exists():
            return candidate
    return path


def place(link: Path, target: Path, ours: bool = False) -> str:
    """Point `link` at `target`: linked, kept (already right) or conflict (someone's own folder or link).
    `ours`: Pocket made this link, so it may point it elsewhere."""
    if link.is_symlink():
        if link.resolve() == target:
            return "kept"
        if not ours and link.exists():
            return "conflict"
        link.unlink()
    elif link.exists():
        return "kept" if link.resolve() == target else "conflict"
    link.parent.mkdir(parents=True, exist_ok=True)
    link.symlink_to(target, target_is_directory=True)
    return "linked"


def spec_agents(spec: dict) -> list[str]:
    """Agents a manifest entry installs for; no `agents` key means all of them."""
    agents = spec.get("agents")
    return [a for a in INSTALLABLE if a in (INSTALLABLE if agents is None else agents)]


class Harness:
    def __init__(self, state: Path):
        self.state = state

    # --- Applied state: what this machine linked and switched, so only that is ever undone.

    def applied(self) -> dict:
        return read_json(self.state / "harness/applied.json")

    def save_applied(self, scope: Scope, value: dict):
        data = self.applied()
        data[scope.key] = value
        atomic_write(self.state / "harness/applied.json", json.dumps(data, ensure_ascii=False, indent=1))

    # --- Inventory

    def inventory(self, project: Path | None) -> dict:
        rows: dict[tuple[str, str], dict] = {}

        def add(scope: str, agent: str, skill: dict):
            row = rows.setdefault((scope, skill["name"]), {"name": skill["name"], "scope": scope, "description": skill["description"],
                                                           "file": skill["real"] + "/SKILL.md", "managed": None, "agents": {}})
            row["agents"].setdefault(agent, {"installed": True, "path": skill["path"], "linked": skill["linked"], "real": skill["real"]})
            row["description"] = row["description"] or skill["description"]
        for agent in ENGINE_NAMES:
            for base in global_dirs(agent):
                for skill in skills_in(base):
                    add("global", agent, skill)
        if project:
            for agent, rel in PROJECT_DIRS.items():
                for skill in skills_in(project / rel):
                    add("project", agent, skill)
        scopes = [("global", Scope(self.state, None))] + ([("project", Scope(self.state, project))] if project else [])
        for where, scope in scopes:
            manifest = quiet_toml(scope.manifest)
            locks = {e.get("name"): e for e in quiet_toml(scope.lock).get("skill", []) if isinstance(e, dict)}
            for name, spec in (manifest.get("skills") or {}).items():
                if not isinstance(spec, dict):
                    continue
                row = rows.setdefault((where, name), {"name": name, "scope": where, "description": "", "file": "", "managed": None, "agents": {}})
                lock = locks.get(name, {})
                row["managed"] = {"source": spec.get("path") or spec.get("git", "") + (f" · {spec['subdir']}" if spec.get("subdir") else ""),
                                  "git": "git" in spec, "rev": str(lock.get("rev", ""))[:10], "agents": spec_agents(spec)}
                for agent in spec_agents(spec):
                    row["agents"].setdefault(agent, {"installed": False})
        user = merged(claude_layers(None), "skillOverrides")
        here = merged(claude_layers(project), "skillOverrides") if project else user
        off_names, off_paths = codex_disabled()
        for row in rows.values():
            for agent, info in row["agents"].items():
                if agent == "claude":
                    info["state"] = state_of((user if row["scope"] == "global" else here).get(row["name"]))
                    info["here"] = state_of(here.get(row["name"]))
                elif agent == "codex":
                    on = row["name"] not in off_names and (info.get("real", "") + "/SKILL.md") not in off_paths
                    info["state"] = info["here"] = "on" if on else "off"
                else:
                    info["state"] = info["here"] = "on"
        manifest, problem = {}, ""
        if project:
            try:
                manifest = read_toml(project / MANIFEST)
            except RpcError as e:
                problem = str(e)
        result = {
            "agents": [{"id": "claude", "name": "Claude", "switches": list(STATES), "projectSwitch": True, "install": True},
                       {"id": "codex", "name": "Codex", "switches": ["on", "off"], "projectSwitch": False, "install": True,
                        "note": CODEX_PROJECT_LIMIT},
                       {"id": "antigravity", "name": "Antigravity", "switches": [], "projectSwitch": False, "install": False}],
            "project": {"path": str(project), "manifest": (project / MANIFEST).is_file(),
                        "globalSkills": (manifest.get("harness") or {}).get("global-skills", "all"), "error": problem} if project else None,
            "skills": sorted(rows.values(), key=lambda r: (r["scope"] != "project", r["name"])),
        }
        result.update(self.extras(project))
        return result

    def extras(self, project: Path | None) -> dict:
        """Read-only parts of the harness: instructions, plugins, MCP servers, hooks and subagents. Never secrets."""
        home = Path.home()
        docs = [("claude", "global", claude_home() / "CLAUDE.md"), ("codex", "global", codex_home() / "AGENTS.md"),
                ("antigravity", "global", home / ".gemini/GEMINI.md")]
        if project:
            docs += [("claude", "project", project / "CLAUDE.md"), ("claude", "project", project / ".claude/CLAUDE.md"),
                     ("claude", "project", project / "CLAUDE.local.md"), ("codex", "project", project / "AGENTS.md"),
                     ("antigravity", "project", project / "GEMINI.md")]
        instructions = []
        for agent, scope, path in docs:
            with contextlib.suppress(OSError):
                if path.is_file():
                    text = read_text(path, errors="replace")
                    instructions.append({"agent": agent, "scope": scope, "path": str(path), "lines": text.count("\n") + 1,
                                         "summary": next((x.strip("# ").strip() for x in text.splitlines() if x.strip()), "")[:160]})

        def transport(config) -> str:
            if not isinstance(config, dict):
                return ""
            if config.get("url"):
                host = ""  # Only the host: a URL can carry a password or token (`HTTPS://u:p@h`, `?key=`).
                with contextlib.suppress(ValueError):
                    host = urlsplit(str(config["url"])).hostname or ""
                return f"{config.get('type', 'http')} · {host}"
            return "stdio · " + Path(str(config.get("command", ""))).name
        mcp = []
        settings = read_json(home / ".claude.json")
        sources = [("claude", "global", settings.get("mcpServers"))]
        if project:
            sources += [("claude", "project", ((settings.get("projects") or {}).get(str(project)) or {}).get("mcpServers")),
                        ("claude", "project", read_json(project / ".mcp.json").get("mcpServers"))]
        sources.append(("codex", "global", quiet_toml(codex_home() / "config.toml").get("mcp_servers")))
        for agent, scope, servers in sources:
            for name, config in (servers or {}).items() if isinstance(servers, dict) else ():
                mcp.append({"agent": agent, "scope": scope, "name": name, "transport": transport(config)})
        hooks = []
        for i, path in enumerate(claude_layers(project)):
            for event, entries in (read_json(path).get("hooks") or {}).items():
                if isinstance(entries, list):
                    count = sum(len(e.get("hooks", [])) if isinstance(e, dict) else 1 for e in entries)
                    hooks.append({"agent": "claude", "scope": "global" if i == 0 else "project", "event": event, "count": count, "path": str(path)})
        subagents = [{**d, "agent": "claude", "scope": "global"} for d in markdown_docs(claude_home() / "agents")]
        if project:
            subagents += [{**d, "agent": "claude", "scope": "project"} for d in markdown_docs(project / ".claude/agents")]
        return {"instructions": instructions, "mcp": mcp, "hooks": hooks, "subagents": subagents, "plugins": self.plugins(project)}

    def plugins(self, project: Path | None) -> list[dict]:
        installed = read_json(claude_home() / "plugins/installed_plugins.json").get("plugins") or {}
        user = merged(claude_layers(None), "enabledPlugins")
        here = merged(claude_layers(project), "enabledPlugins") if project else user
        out = []
        for key, installs in installed.items() if isinstance(installed, dict) else ():
            install = next((i for i in installs if isinstance(i, dict)), {}) if isinstance(installs, list) else {}
            folder = Path(str(install.get("installPath", ""))) if install.get("installPath") else None
            meta = read_json(folder / ".claude-plugin/plugin.json") if folder else {}
            prefix = key.split("@")[0]
            out.append({"name": key, "title": meta.get("name") or prefix, "description": str(meta.get("description", ""))[:600],
                        "version": str(install.get("version", "")), "state": "on" if user.get(key) else "off",
                        "here": "on" if here.get(key) else "off",
                        "skills": [{"name": f"{prefix}:{s['name']}", "description": s["description"], "file": s["real"] + "/SKILL.md"}
                                   for s in (skills_in(folder / "skills") if folder else [])]})
        return out

    def readable(self, project: Path | None) -> set[str]:
        inv = self.inventory(project)
        paths = {r["file"] for r in inv["skills"] if r["file"]}
        paths |= {s["file"] for p in inv["plugins"] for s in p["skills"]}
        paths |= {d["path"] for d in inv["subagents"]} | {d["path"] for d in inv["instructions"]}
        return paths

    def read(self, path: str, project: Path | None) -> dict:
        if path not in self.readable(project):
            raise RpcError("목록에 있는 스킬·하네스 파일만 열 수 있습니다.")
        with Path(path).open(encoding="utf-8", errors="replace") as f:
            content = f.read(400_000)
        return {"path": path, "content": content}

    # --- Switches

    def switch(self, project: Path | None, name: str, agent: str, value: str) -> dict:
        """Turn a skill on or off for every project (project=None) or for one project."""
        check_name(name)
        if value not in STATES:
            raise RpcError("알 수 없는 스킬 상태입니다.")
        row = self.row(project, name)
        if agent == "claude":
            if project is None:
                update_json(claude_home() / "settings.json", "skillOverrides", {name: None if value == "on" else value})
            else:
                scope = Scope(self.state, project)
                manifest = read_toml(scope.manifest)
                switches = manifest.setdefault("switches", {})
                local = read_json(project / ".claude/settings.local.json").get("skillOverrides") or {}
                shared = read_json(project / ".claude/settings.json").get("skillOverrides") or {}
                ours = self.applied().get(scope.key, {}).get("switches", {})
                # A value someone wrote into the project's settings by hand needs an explicit switch to change.
                if value == self.baseline(project, manifest, name) and name not in shared and (name not in local or ours.get(name) == local.get(name)):
                    switches.pop(name, None)
                else:
                    switches[name] = value
                if not switches:
                    manifest.pop("switches")
                self.write_manifest(scope, manifest)
                return self.sync(project)
        elif agent == "codex":
            if value not in ("on", "off"):
                raise RpcError("Codex 스킬은 켬과 끔만 있어요.")
            info = row["agents"].get("codex") if row else None
            if project is not None and row and row["scope"] == "project" and row["managed"]:
                return self.install(project, name, "codex", value == "on")
            if project is not None and (not row or row["scope"] == "global"):
                raise RpcError(CODEX_PROJECT_LIMIT)
            if not info or not info.get("real"):
                raise RpcError("Codex에 설치되지 않은 스킬입니다.")
            codex_switch(info["real"] + "/SKILL.md", value == "on")
        else:
            raise RpcError(f"{ENGINE_NAMES.get(agent, agent)} 스킬은 아직 켜고 끌 수 없어요.")
        return {"linked": [], "removed": [], "conflicts": [], "warnings": [], "errors": []}

    def baseline(self, project: Path, manifest: dict, name: str) -> str:
        """What a skill would be in the project without its own switch."""
        if (manifest.get("harness") or {}).get("global-skills") == "none" and name in skill_names("claude", None):
            return "off"
        return state_of(merged(claude_layers(None), "skillOverrides").get(name))

    def row(self, project: Path | None, name: str) -> dict | None:
        rows = [r for r in self.inventory(project)["skills"] if r["name"] == name]
        return next((r for r in rows if r["scope"] == ("project" if project else "global")), rows[0] if rows else None)

    def switch_plugin(self, project: Path | None, name: str, enabled: bool) -> dict:
        if name not in {p["name"] for p in self.plugins(project)}:
            raise RpcError("설치된 Claude 플러그인이 아닙니다.")
        if project is None:
            update_json(claude_home() / "settings.json", "enabledPlugins", {name: enabled})
        else:
            inherited = bool(merged(claude_layers(None) + [project / ".claude/settings.json"], "enabledPlugins").get(name))
            in_project(project, project / ".claude/settings.local.json")
            update_json(project / ".claude/settings.local.json", "enabledPlugins", {name: None if enabled == inherited else enabled})
        return {}

    def mode(self, project: Path, global_skills: str) -> dict:
        """'all' keeps every global skill; 'none' hides them in this project unless switched on (Claude)."""
        if global_skills not in ("all", "none"):
            raise RpcError("global-skills는 all 또는 none이어야 합니다.")
        scope = Scope(self.state, project)
        manifest = read_toml(scope.manifest)
        harness = manifest.setdefault("harness", {})
        if global_skills == "all":
            harness.pop("global-skills", None)
        else:
            harness["global-skills"] = "none"
        if not harness:
            manifest.pop("harness")
        self.write_manifest(scope, manifest)
        return self.sync(project)

    # --- Packages

    def write_manifest(self, scope: Scope, manifest: dict):
        scope.check_writable()
        atomic_write(scope.manifest, dump_manifest(manifest))

    def add(self, project: Path | None, source: str, subdir: str = "", rev: str = "", agents=None, allowed=None) -> dict:
        scope = Scope(self.state, project)
        spec = parse_source(source, subdir, rev)
        if "path" in spec:
            folder = scope.source_path(spec["path"])
            if allowed and not allowed(folder):
                raise RpcError("허용한 프로젝트 폴더 밖의 경로입니다.", -32003)
            skill = read_skill(folder)
            if not skill:
                raise RpcError(f"{folder}에 SKILL.md가 없습니다.")
            spec["path"] = scope.portable(folder)
            fresh = None
        else:
            fresh = self.resolve(scope, "", spec, None, True)
            skill = read_skill(Path(fresh["target"]))
            fresh["name"] = skill["name"]
        name = skill["name"]
        check_name(name)
        manifest = read_toml(scope.manifest)
        skills = manifest.setdefault("skills", {})
        if name in skills and {k: v for k, v in skills[name].items() if k != "agents"} != spec:
            raise RpcError(f"이 범위에 다른 출처의 {name} 스킬이 이미 있어요. 먼저 빼 주세요.")
        if agents is not None and not set(agents) & set(INSTALLABLE):
            raise RpcError("설치할 에이전트를 하나 이상 골라 주세요.")
        if agents is not None and set(agents) != set(INSTALLABLE):
            spec["agents"] = [a for a in INSTALLABLE if a in agents]
        skills[name] = check_spec(spec)
        self.write_manifest(scope, manifest)
        return {**self.sync(project, fresh={name: fresh} if fresh else None), "name": name}

    def remove(self, project: Path | None, name: str) -> dict:
        scope = Scope(self.state, project)
        manifest = read_toml(scope.manifest)
        if name not in (manifest.get("skills") or {}):
            raise RpcError("Pocket으로 추가한 스킬만 뺄 수 있어요.")
        del manifest["skills"][name]
        self.write_manifest(scope, manifest)
        return self.sync(project)

    def install(self, project: Path | None, name: str, agent: str, installed: bool) -> dict:
        """Install a skill for one more agent, or take it away. A skill found on disk is adopted first.
        From a project, a global skill another agent lacks is installed for that agent in this project only:
        the way to give Codex a skill in some projects, since it cannot switch global skills per project."""
        if agent not in INSTALLABLE:
            raise RpcError("Claude와 Codex에만 설치할 수 있어요.")
        scope = Scope(self.state, project)
        manifest = read_toml(scope.manifest)
        skills = manifest.setdefault("skills", {})
        if name not in skills:
            row = self.row(project, name)
            here = bool(row) and row["scope"] == ("project" if project else "global")
            if not row or not (here or (project and installed and agent not in row["agents"])):
                raise RpcError("이 범위에 있는 스킬이 아닙니다.")
            present = [a for a in INSTALLABLE if row["agents"].get(a, {}).get("installed")]
            if not present:
                raise RpcError("Claude나 Codex 폴더에 있는 스킬만 옮겨 설치할 수 있어요.")
            folder = Path(row["agents"][present[0]]["real"])
            skills[name] = {"path": scope.portable(folder), "agents": present if here else []}
        agents = set(skills[name].get("agents", INSTALLABLE))
        agents = agents | {agent} if installed else agents - {agent}
        if not agents:
            del skills[name]  # No agent left: the skill leaves the manifest, its links go with the sync.
        elif agents == set(INSTALLABLE):
            skills[name].pop("agents", None)
        else:
            skills[name]["agents"] = [a for a in INSTALLABLE if a in agents]
        self.write_manifest(scope, manifest)
        return self.sync(project)

    def resolve(self, scope: Scope, name: str, spec: dict, locked: dict | None, upgrade: bool) -> dict:
        if "path" in spec:
            folder = scope.source_path(spec["path"])
            if not (folder / "SKILL.md").is_file():
                raise RpcError(f"{folder}에 SKILL.md가 없습니다.")
            return {"name": name, "source": "path:" + spec["path"], "target": str(folder)}
        source = "git:" + spec["git"] + (f"#{spec['subdir']}" if spec.get("subdir") else "")
        ref = str(spec.get("rev", ""))
        pinned = locked and locked.get("source") == source and locked.get("ref", "") == ref and not upgrade
        if pinned:
            stored = self.state / "harness/store" / f"{name}-{locked['hash'][7:19]}"
            if (stored / "SKILL.md").is_file():
                return {"name": name, "source": source, "ref": ref, "rev": locked["rev"], "hash": locked["hash"], "target": str(stored)}
        target, commit, digest = self.fetch(name, spec["git"], spec.get("subdir", ""), locked["rev"] if pinned else ref or "HEAD")
        if pinned and digest != locked.get("hash"):
            raise RpcError(f"잠금 파일의 커밋 {locked['rev'][:10]} 내용이 기록과 달라요. `harness sync --upgrade`로 다시 잠가 주세요.")
        return {"name": name, "source": source, "ref": ref, "rev": commit, "hash": digest, "target": str(target)}

    def fetch(self, name: str, url: str, subdir: str, rev: str) -> tuple[Path, str, str]:
        store = self.state / "harness/store"
        store.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=store, prefix=".fetch-") as temp:
            work = Path(temp)
            git("init", "-q", cwd=work)
            # `--`: a rev read from a repository's harness.lock must not become a git option (`--upload-pack=…`).
            git("fetch", "-q", "--depth", "1", "--", url, rev, cwd=work)
            git("checkout", "-q", "FETCH_HEAD", cwd=work)
            commit = git("rev-parse", "HEAD", cwd=work).strip()
            folder = (work / subdir).resolve()
            if not folder.is_relative_to(work.resolve()) or not (folder / "SKILL.md").is_file():
                raise RpcError(f"저장소의 {subdir or '최상위'} 폴더에 SKILL.md가 없습니다.")
            digest = tree_hash(folder)
            name = name or read_skill(folder)["name"]
            check_name(name)  # The fetched SKILL.md names the store folder; `name: ../../x` must not copy it elsewhere.
            target = store / f"{name}-{digest[7:19]}"
            if not target.exists():
                shutil.copytree(folder, target, symlinks=True, ignore=shutil.ignore_patterns(".git"))
        return target, commit, digest

    def sync(self, project: Path | None, upgrade: bool = False, fresh: dict | None = None) -> dict:
        """Make the agents' folders match the manifest: resolve, link, unlink, switch, write the lock."""
        scope = Scope(self.state, project)
        scope.check_writable()
        manifest = read_toml(scope.manifest)
        skills = manifest.get("skills") or {}
        locks = {e.get("name"): e for e in quiet_toml(scope.lock).get("skill", []) if isinstance(e, dict)}
        report = {"linked": [], "removed": [], "conflicts": [], "warnings": [], "errors": []}
        before = self.applied().get(scope.key, {})
        old_links = before.get("links", {})
        entries, failed = {}, set()
        for name, spec in sorted(skills.items()):
            try:
                check_name(name)
                entries[name] = (fresh or {}).get(name) or self.resolve(scope, name, check_spec(spec), locks.get(name), upgrade)
            except RpcError as e:
                failed.add(name)
                report["errors"].append(f"{name}: {e}")
        wanted = {str(scope.install_dir(a) / name): {"name": name, "target": e["target"]}
                  for name, e in entries.items() for a in spec_agents(skills[name])}
        # A skill that failed to resolve (offline, moved folder) keeps its current links.
        wanted.update({link: v for link, v in old_links.items() if v.get("name") in failed})
        for link, value in old_links.items():
            if link not in wanted:
                path = Path(link)
                if path.is_symlink():
                    path.unlink()
                    report["removed"].append(link)
                elif path.exists():
                    report["warnings"].append(f"직접 만든 폴더라 지우지 않았어요: {link}")
        links = {}
        for link, value in wanted.items():
            result = place(Path(link), Path(value["target"]), link in old_links)
            if result == "conflict":
                report["conflicts"].append(link)
                continue
            links[link] = value
            if result == "linked":
                report["linked"].append(link)
        report["warnings"] += self.duplicates(scope, links)
        switches = self.apply_switches(scope, manifest, before.get("switches", {}), report) if project else {}
        if project:
            self.exclude(project, links, bool(switches))
        lock_entries = list(entries.values()) + [locks[n] for n in failed if n in locks]
        if lock_entries or scope.lock.exists():
            text = dump_lock(lock_entries)
            if not scope.lock.exists() or scope.lock.read_text() != text:
                atomic_write(scope.lock, text)
        self.save_applied(scope, {"links": links, "switches": switches})
        return report

    def duplicates(self, scope: Scope, links: dict) -> list[str]:
        """Another folder of the same name elsewhere in the agent's search path shadows or doubles a link."""
        warnings = []
        for link, value in links.items():
            for agent in INSTALLABLE:
                if not link.startswith(str(scope.install_dir(agent)) + "/"):
                    continue
                dirs = [scope.project / PROJECT_DIRS[agent]] if scope.project else global_dirs(agent)
                for base in dirs:
                    other = base / value["name"]
                    if str(other) != link and other.exists() and other.resolve() != Path(value["target"]):
                        warnings.append(f"{ENGINE_NAMES[agent]}에 같은 이름의 다른 스킬 폴더가 있어요: {other}")
        return warnings

    def apply_switches(self, scope: Scope, manifest: dict, previous: dict, report: dict) -> dict:
        desired = {k: v for k, v in (manifest.get("switches") or {}).items() if v in STATES}
        if (manifest.get("harness") or {}).get("global-skills") == "none":
            for name in skill_names("claude", None) - set(manifest.get("skills") or {}):
                desired.setdefault(name, "off")
        path = scope.project / ".claude/settings.local.json"
        current = read_json(path).get("skillOverrides") or {}
        changes = {n: None for n, v in previous.items() if n not in desired and current.get(n) == v}
        changes.update({n: v for n, v in desired.items() if current.get(n) != v})
        update_json(path, "skillOverrides", changes)
        codex = skill_names("codex", None)
        hidden = sorted(n for n, v in desired.items() if v == "off" and n in codex)
        if hidden:
            shown = ", ".join(hidden[:6]) + (f" 외 {len(hidden) - 6}개" if len(hidden) > 6 else "")
            report["warnings"].append(f"Codex에서는 그대로 보여요: {shown}. {CODEX_PROJECT_LIMIT}")
        return desired

    def exclude(self, project: Path, links: dict, settings: bool):
        """Links point at this machine's folders, so keep them out of git without touching .gitignore."""
        lines = sorted("/" + Path(link).relative_to(project).as_posix() for link in links if Path(link).is_relative_to(project))
        if settings:
            lines.append("/.claude/settings.local.json")
        try:
            done = subprocess.run(["git", "-C", str(project), "rev-parse", "--git-path", "info/exclude"],
                                  capture_output=True, text=True, timeout=10)
        except (OSError, subprocess.TimeoutExpired):
            return
        if done.returncode or not done.stdout.strip():
            return
        path = Path(done.stdout.strip())
        path = path if path.is_absolute() else project / path
        try:
            text = path.read_text()
        except FileNotFoundError:
            text = ""
        new = replace_block(text, "".join(line + "\n" for line in lines))
        if new != text:
            path.parent.mkdir(parents=True, exist_ok=True)
            atomic_write(path, new)


# --- Command line: `python3 server/pocket_ade.py harness …` --------------------------------

LABELS = {"on": "켬", "off": "끔", "name-only": "이름만", "user-invocable-only": "직접 호출만"}


def print_report(report: dict):
    for key, label in (("linked", "연결"), ("removed", "해제"), ("conflicts", "충돌(직접 만든 폴더라 그대로 둠)"), ("warnings", "참고"), ("errors", "오류")):
        for item in report.get(key, []):
            print(f"  {label}: {item}")
    if not any(report.get(k) for k in ("linked", "removed", "conflicts", "warnings", "errors")):
        print("  바뀐 것 없음")


def cli(argv: list[str], default_state: Path) -> int:
    import argparse
    parser = argparse.ArgumentParser(prog="pocket_ade.py harness",
        description="Agent skills for every project (--global) or one project, managed like uv: manifest, lock, sync.")
    parser.add_argument("command", choices=["list", "add", "remove", "sync", "switch"])
    parser.add_argument("args", nargs="*", help="add: SOURCE (folder, git URL, GitHub folder link) · remove: NAME · switch: NAME STATE")
    parser.add_argument("--global", dest="everywhere", action="store_true", help="every project instead of the current one")
    parser.add_argument("--project", type=Path, help="project folder (default: nearest manifest or git repository)")
    parser.add_argument("--agent", action="append", choices=list(ENGINE_NAMES), help="add: install only for these; switch: which agent")
    parser.add_argument("--subdir", default="")
    parser.add_argument("--rev", default="")
    parser.add_argument("--upgrade", action="store_true", help="sync: fetch the newest commit of git sources")
    parser.add_argument("--state-dir", type=Path, default=default_state)
    a = parser.parse_args(argv)
    harness = Harness(a.state_dir.expanduser().resolve())
    project = None if a.everywhere else find_project((a.project or Path.cwd()).resolve(), lambda p: p != p.parent)
    try:
        if a.command == "list":
            inv = harness.inventory(project)
            for scope, title in (("global", "전역"), ("project", f"프로젝트 {project}")):
                rows = [r for r in inv["skills"] if r["scope"] == scope]
                if not rows:
                    continue
                print(title)
                for r in rows:
                    agents = " · ".join(f"{ENGINE_NAMES[x]} {LABELS[i['here' if project else 'state']] if i.get('installed', True) else '설치 대기'}"
                                        for x, i in r["agents"].items())
                    managed = f" [{r['managed']['source']}]" if r["managed"] else ""
                    print(f"  {r['name']:<28} {agents}{managed}")
                    if r["description"]:
                        print(f"  {'':<28} {r['description'][:100]}")
            return 0
        if a.command == "add":
            if len(a.args) != 1:
                parser.error("add에는 SOURCE 하나가 필요합니다.")
            report = harness.add(project, a.args[0], a.subdir, a.rev, a.agent)
            print(f"{report['name']} 추가 · {(project / MANIFEST) if project else Scope(harness.state, None).manifest}")
        elif a.command == "remove":
            if len(a.args) != 1:
                parser.error("remove에는 NAME 하나가 필요합니다.")
            report = harness.remove(project, a.args[0])
        elif a.command == "switch":
            if len(a.args) != 2 or a.args[1] not in STATES:
                parser.error("switch에는 NAME과 on|off|name-only|user-invocable-only가 필요합니다.")
            report = {"warnings": []}
            for agent in a.agent or ["claude"]:
                report = harness.switch(project, a.args[0], agent, a.args[1])
        else:
            report = harness.sync(project, a.upgrade)
        print_report(report)
        return 1 if report.get("errors") else 0
    except RpcError as e:
        print(f"오류: {e}")
        return 1
