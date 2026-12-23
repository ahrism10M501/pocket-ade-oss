"""Root-confined file access: browse, complete, edit, and phone transfers."""
from __future__ import annotations

from datetime import datetime
import errno
import fcntl
import hashlib
import os
from pathlib import Path
import shutil
import time
from urllib.parse import quote
import uuid
import zipfile

try:
    from .common import MAX_FILE, SKIP_DIRS, RpcError
except ImportError:
    from common import MAX_FILE, SKIP_DIRS, RpcError


class Files:
    def __init__(self, roots: list[Path]):
        self.roots = [r.expanduser().resolve(strict=True) for r in roots]

    def allowed(self, p: Path) -> bool:
        return any(p.is_relative_to(root) for root in self.roots)

    def check(self, value: str, *, exists: bool = True) -> Path:
        if not isinstance(value, str) or not value:
            raise RpcError("파일 경로가 필요합니다.")
        try:
            p = Path(value).expanduser().resolve(strict=exists)
        except (OSError, RuntimeError) as e:
            raise RpcError(f"경로를 열 수 없습니다: {e}") from e
        if not self.allowed(p):
            raise RpcError("허용한 프로젝트 폴더 밖의 경로입니다.", -32003)
        return p

    def directory(self, path: str) -> Path:
        p = self.check(path)
        if not p.is_dir():
            raise RpcError("폴더를 선택해 주세요.")
        return p

    def list(self, path: str, include_ignored=False) -> dict:
        p = self.directory(path)
        entries = []
        try:
            children = sorted(p.iterdir(), key=lambda x: (not x.is_dir(), x.name.casefold()))
            for child in children:
                if not include_ignored and child.name in SKIP_DIRS:
                    continue
                try:
                    self.check(str(child))
                    entries.append({"name": child.name, "path": str(child), "directory": child.is_dir()})
                except (RpcError, OSError):
                    continue
        except OSError as e:
            raise RpcError(f"폴더를 읽을 수 없습니다: {e}") from e
        return {"path": str(p), "entries": entries[:2000], "truncated": len(entries) > 2000}

    def locate(self, path: str, base: str | None = None) -> dict:
        """Resolve a chat link on the PC and reveal its canonical entry in a safe listing."""
        if not isinstance(path, str) or not path or "\x00" in path:
            raise RpcError("파일 경로가 필요합니다.")
        candidate = Path(path).expanduser()
        if not candidate.is_absolute():
            if not isinstance(base, str) or not base:
                raise RpcError("상대 경로를 열 프로젝트 폴더가 필요합니다.")
            candidate = self.directory(base) / candidate
        target = self.check(str(candidate))
        if not target.is_file() and not target.is_dir():
            raise RpcError("일반 파일이나 폴더만 열 수 있습니다.")
        parent = target.parent if self.allowed(target.parent) else target
        result = self.list(str(parent))
        # Listings may omit hidden system folders or be truncated. The requested entry
        # must still be visible, without exposing any neighbouring excluded content.
        if parent != target and not any(e["path"] == str(target) for e in result["entries"]):
            result["entries"].insert(0, {"name": target.name, "path": str(target), "directory": target.is_dir()})
        return {**result, "target": str(target), "directory": target.is_dir()}

    def folders(self, path: str, show_hidden=False) -> dict:
        result = self.list(path, include_ignored=True)
        result["entries"] = [x for x in result["entries"] if x["directory"] and (show_hidden or not x["name"].startswith("."))]
        parent = Path(result["path"]).parent
        result["parent"] = str(parent) if self.allowed(parent) and parent != Path(result["path"]) else None
        result["roots"] = list(map(str, self.roots))
        return result

    def complete(self, text: str, base: str | None = None, show_hidden=False, limit=30) -> dict:
        """Folder suggestions for a partly typed path, or a bounded name search under the roots."""
        text = (text or "").strip()
        if text.startswith("~"):
            text = str(Path.home()) + text[1:]
        base_dir = self.directory(base) if base else self.roots[0]
        if "/" not in text:
            entries = self._match(base_dir, text, show_hidden, limit)
            if text:
                seen = {e["path"] for e in entries}
                entries += [e for e in self._search(text, show_hidden, limit) if e["path"] not in seen]
            return {"parent": str(base_dir), "entries": entries[:limit]}
        head, _, prefix = text.rpartition("/")
        parent = Path(head or "/")
        if not parent.is_absolute():
            parent = base_dir / parent
        try:
            parent = self.directory(str(parent))
        except RpcError:
            # Above the allowed roots: offer the roots under what was typed, e.g. "/ho" -> /home/me/workspace.
            typed = text.casefold()
            roots = [{"name": r.name, "path": str(r)} for r in self.roots if str(r).casefold().startswith(typed)]
            return {"parent": None, "entries": roots}
        entries = self._match(parent, prefix, show_hidden, limit)
        if prefix and not entries:  # Nothing directly inside: look deeper, e.g. ".../workspace/tasks".
            entries = self._search(prefix, show_hidden, limit, under=[parent], depth=3)
        return {"parent": str(parent), "entries": entries[:limit]}

    def _match(self, parent: Path, prefix: str, show_hidden: bool, limit: int) -> list[dict]:
        key = prefix.casefold()
        hidden = show_hidden or prefix.startswith(".")
        found = []
        try:
            children = list(parent.iterdir())
        except OSError:
            return []
        for child in children:
            name = child.name.casefold()
            if (not hidden and child.name.startswith(".")) or (key and key not in name):
                continue
            try:
                if child.is_dir() and self.allowed(child.resolve()):
                    found.append((not name.startswith(key), name, {"name": child.name, "path": str(child)}))
            except OSError:
                continue
        return [x[2] for x in sorted(found, key=lambda x: x[:2])[:limit]]

    def _search(self, query: str, show_hidden: bool, limit: int, depth=4, under=None) -> list[dict]:
        """Breadth-first name search, bounded by depth, folder count and a quarter second."""
        key = query.casefold()
        deadline = time.monotonic() + .25
        found, seen = [], set()
        level = list(under or self.roots)
        for d in range(depth):
            following = []
            for folder in level:
                if time.monotonic() > deadline or len(seen) > 6000:
                    level = []
                    break
                try:
                    children = list(os.scandir(folder))
                except OSError:
                    continue
                for child in children:
                    if child.name in SKIP_DIRS or (not show_hidden and child.name.startswith(".")):
                        continue
                    try:
                        if not child.is_dir():
                            continue
                        real = Path(child.path).resolve()
                    except OSError:
                        continue
                    if real in seen or not self.allowed(real):
                        continue
                    seen.add(real)
                    following.append(Path(child.path))
                    name = child.name.casefold()
                    if key in name:
                        found.append((name != key, not name.startswith(key), d, name, {"name": child.name, "path": child.path}))
            level = following
            if not level:
                break
        return [x[4] for x in sorted(found, key=lambda x: x[:4])[:limit]]

    def read(self, path: str) -> dict:
        p = self.check(path)
        if not p.is_file() or p.stat().st_size > MAX_FILE:
            raise RpcError("2 MB 이하의 텍스트 파일을 열 수 있습니다.")
        raw = p.read_bytes()
        if b"\x00" in raw:
            raise RpcError("바이너리 파일은 편집할 수 없습니다.")
        try:
            content = raw.decode("utf-8")
        except UnicodeDecodeError as e:
            raise RpcError("UTF-8 텍스트 파일만 편집할 수 있습니다.") from e
        return {"path": str(p), "content": content, "sha256": hashlib.sha256(raw).hexdigest()}

    def write(self, path: str, content: str, expected: str) -> dict:
        p = self.check(path)
        raw = content.encode("utf-8")
        if len(raw) > MAX_FILE:
            raise RpcError("파일은 2 MB까지 저장할 수 있습니다.")
        # Lock the existing inode and recheck just before writing. Android never saves blindly.
        with p.open("r+b") as f:
            fcntl.flock(f, fcntl.LOCK_EX)
            current = f.read()
            if hashlib.sha256(current).hexdigest() != expected:
                raise RpcError("PC에서 파일이 변경됐습니다. 다시 열어 변경 사항을 확인해 주세요.", -32009)
            inode, target = os.fstat(f.fileno()), p.stat()
            if self.check(path) != p or (inode.st_dev, inode.st_ino) != (target.st_dev, target.st_ino):
                raise RpcError("파일 경로가 변경됐습니다. 다시 열어 주세요.", -32009)
            f.seek(0)
            f.write(raw)
            f.truncate()
            f.flush()
            os.fsync(f.fileno())
        return {"path": str(p), "sha256": hashlib.sha256(raw).hexdigest()}

    # --- Folder management from the phone. Nothing here overwrites or permanently deletes. ---

    def entry(self, path: str) -> Path:
        """A listed entry itself (a symlink stays a link, never its target). Roots are not entries."""
        if not isinstance(path, str) or not path:
            raise RpcError("파일 경로가 필요합니다.")
        p = Path(path).expanduser()
        item = self.directory(str(p.parent)) / safe_name(p.name)
        if item in self.roots:
            raise RpcError("허용한 프로젝트 폴더 자체는 바꿀 수 없습니다.", -32003)
        if not os.path.lexists(item):
            raise RpcError("파일이 없습니다. 목록을 새로 고쳐 주세요.")
        return item

    def create(self, directory: str, name: str, folder: bool) -> dict:
        target = self.directory(directory) / new_name(name)
        try:
            if folder:
                target.mkdir()
            else:
                os.close(os.open(target, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o644))
        except FileExistsError as e:
            raise RpcError("같은 이름이 이미 있습니다.", -32009) from e
        except OSError as e:
            raise RpcError(f"만들 수 없습니다: {e.strerror}") from e
        return {"path": str(target), "name": target.name, "directory": folder}

    def rename(self, path: str, name: str) -> dict:
        item = self.entry(path)
        target = item.with_name(new_name(name))
        if target != item:
            if os.path.lexists(target):
                raise RpcError("같은 이름이 이미 있습니다.", -32009)
            try:
                os.rename(item, target)
            except OSError as e:
                raise RpcError(f"이름을 바꿀 수 없습니다: {e.strerror}") from e
        return {"path": str(target), "name": target.name}

    def trash(self, path: str) -> dict:
        """Move into the desktop trash (freedesktop spec), so the PC's file manager can restore it."""
        item = self.entry(path)
        trash = Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local/share") / "Trash"
        (trash / "files").mkdir(parents=True, exist_ok=True, mode=0o700)
        (trash / "info").mkdir(parents=True, exist_ok=True, mode=0o700)
        for n in range(1000):
            name = item.name if n == 0 else f"{item.stem}.{n}{item.suffix}"
            info = trash / "info" / f"{name}.trashinfo"
            if os.path.lexists(trash / "files" / name):
                continue
            try:
                fd = os.open(info, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)  # Reserves the name.
            except FileExistsError:
                continue
            break
        else:
            raise RpcError("휴지통에 같은 이름이 너무 많습니다.")
        with os.fdopen(fd, "w") as f:
            f.write(f"[Trash Info]\nPath={quote(str(item))}\nDeletionDate={datetime.now():%Y-%m-%dT%H:%M:%S}\n")
        try:
            os.rename(item, trash / "files" / name)
        except OSError as e:
            info.unlink(missing_ok=True)
            reason = "PC 휴지통과 다른 디스크에 있습니다" if e.errno == errno.EXDEV else e.strerror
            raise RpcError(f"휴지통으로 옮길 수 없습니다: {reason}") from e
        return {"path": str(item), "trashed": str(trash / "files" / name)}


def new_name(name: str) -> str:
    """A name typed on the phone for a new or renamed entry; a path is refused, not shortened."""
    if "/" in (name or ""):
        raise RpcError("이름에 /를 넣을 수 없습니다.")
    return safe_name(name)


def safe_name(name: str) -> str:
    name = (name or "").strip().replace("\x00", "")
    name = name.rsplit("/", 1)[-1]
    if name in {"", ".", ".."} or len(name.encode()) > 255:
        raise RpcError("파일 이름이 올바르지 않습니다.")
    return name


class Transfers:
    """Chunked phone downloads and uploads. Uploads never replace an existing file."""
    CHUNK = 1024 * 1024
    MAX_SIZE = 1024 * 1024 * 1024
    MAX_ENTRIES = 50000
    EXPIRE = 3600

    def __init__(self, files: Files, state_dir: Path):
        self.files = files
        self.dir = state_dir / "transfers"
        shutil.rmtree(self.dir, ignore_errors=True)
        self.dir.mkdir(parents=True, mode=0o700)
        self.downloads: dict[str, dict] = {}
        self.uploads: dict[str, dict] = {}

    def expire(self):
        now = time.monotonic()
        for token in [t for t, d in self.downloads.items() if now - d["used"] > self.EXPIRE]:
            self.release(token)
        for token in [t for t, u in self.uploads.items() if now - u["used"] > self.EXPIRE]:
            self.cancel_upload(token)

    def open_download(self, path: str) -> dict:
        """Prepare a download; folders are zipped into the private state directory first."""
        self.expire()
        p = self.files.check(path)
        token = uuid.uuid4().hex
        if p.is_dir():
            archive = self.dir / f"{token}.zip"
            try:
                self._zip(p, archive)
            except BaseException:
                archive.unlink(missing_ok=True)
                raise
            stat = archive.stat()
            item = {"path": archive, "temp": True, "name": p.name + ".zip"}
        elif p.is_file():
            stat = p.stat()
            item = {"path": p, "temp": False, "name": p.name}
        else:
            raise RpcError("파일 또는 폴더를 선택해 주세요.")
        if stat.st_size > self.MAX_SIZE:
            if item["temp"]:
                item["path"].unlink(missing_ok=True)
            raise RpcError("1 GB 이하만 내려받을 수 있습니다.")
        item.update(size=stat.st_size, mtime=stat.st_mtime_ns, used=time.monotonic())
        self.downloads[token] = item
        # mtime lets the phone keep a viewed copy until the file changes.
        return {"token": token, "name": item["name"], "size": item["size"], "mtime": item["mtime"], "archive": item["temp"]}

    def open_trusted(self, path: Path) -> dict:
        """A file the daemon itself chose (the app's own update build); it may lie outside the roots."""
        self.expire()
        stat = path.stat()
        token = uuid.uuid4().hex
        self.downloads[token] = {"path": path, "temp": False, "trusted": True, "name": path.name,
                                 "size": stat.st_size, "mtime": stat.st_mtime_ns, "used": time.monotonic()}
        return {"token": token, "name": path.name, "size": stat.st_size, "archive": False}

    def _zip(self, folder: Path, archive: Path):
        total = count = 0
        with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED, compresslevel=5) as z:
            for current, dirs, names in os.walk(folder, followlinks=False):
                dirs[:] = sorted(d for d in dirs if d not in SKIP_DIRS and not (Path(current) / d).is_symlink())
                for name in sorted(names):
                    file = Path(current) / name
                    if file.is_symlink() or not file.is_file():
                        continue
                    count += 1
                    total += file.stat().st_size
                    if count > self.MAX_ENTRIES or total > self.MAX_SIZE:
                        raise RpcError("폴더가 너무 큽니다. 1 GB, 5만 개 파일 이하만 압축합니다.")
                    z.write(file, Path(folder.name) / file.relative_to(folder))

    def read(self, token: str, offset: int, length: int | None = None) -> dict:
        item = self.downloads.get(token)
        if not item:
            raise RpcError("다운로드가 만료됐습니다. 다시 시도해 주세요.")
        item["used"] = time.monotonic()
        path = item["path"] if item["temp"] or item.get("trusted") else self.files.check(str(item["path"]))
        stat = path.stat()
        if (stat.st_size, stat.st_mtime_ns) != (item["size"], item["mtime"]):
            self.release(token)
            raise RpcError("내려받는 동안 PC에서 파일이 변경됐습니다.", -32009)
        length = max(1, min(int(length or self.CHUNK), self.CHUNK))
        with path.open("rb") as f:
            f.seek(max(0, int(offset)))
            data = f.read(length)
        end = int(offset) + len(data)
        return {"data": data, "offset": int(offset), "size": item["size"], "done": end >= item["size"]}

    def release(self, token: str):
        item = self.downloads.pop(token, None)
        if item and item["temp"]:
            item["path"].unlink(missing_ok=True)

    def begin_upload(self, directory: str, name: str, size: int) -> dict:
        self.expire()
        folder = self.files.directory(directory)
        name = safe_name(name)
        size = int(size)
        if size < 0 or size > self.MAX_SIZE:
            raise RpcError("1 GB 이하의 파일만 올릴 수 있습니다.")
        token = uuid.uuid4().hex
        temp = folder / f".{name[:200]}.pocket-upload-{token[:8]}"
        fd = os.open(temp, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
        os.close(fd)
        self.uploads[token] = {"temp": temp, "folder": folder, "name": name, "size": size, "written": 0,
                               "hash": hashlib.sha256(), "used": time.monotonic()}
        return {"token": token, "chunk": self.CHUNK}

    def write_upload(self, token: str, offset: int, data: bytes) -> dict:
        item = self.uploads.get(token)
        if not item:
            raise RpcError("업로드가 만료됐습니다. 다시 시도해 주세요.")
        if int(offset) != item["written"]:
            raise RpcError("업로드 순서가 맞지 않습니다.")
        if item["written"] + len(data) > item["size"] or len(data) > self.CHUNK:
            raise RpcError("업로드 크기가 맞지 않습니다.")
        with item["temp"].open("ab") as f:
            f.write(data)
        item["written"] += len(data)
        item["hash"].update(data)
        item["used"] = time.monotonic()
        return {"written": item["written"]}

    def finish_upload(self, token: str, sha256: str) -> dict:
        item = self.uploads.get(token)
        if not item:
            raise RpcError("업로드가 만료됐습니다. 다시 시도해 주세요.")
        if item["written"] != item["size"] or item["hash"].hexdigest() != sha256:
            self.cancel_upload(token)
            raise RpcError("전송 중 파일이 손상됐습니다. 다시 올려 주세요.")
        self.files.directory(str(item["folder"]))
        stem, suffix = Path(item["name"]).stem, Path(item["name"]).suffix
        os.chmod(item["temp"], 0o644)
        for n in range(200):
            target = item["folder"] / (item["name"] if n == 0 else f"{stem} ({n}){suffix}")
            try:
                os.link(item["temp"], target)  # Fails instead of replacing an existing file.
            except FileExistsError:
                continue
            except OSError:
                if target.exists():
                    continue
                os.rename(item["temp"], target)
            break
        else:
            self.cancel_upload(token)
            raise RpcError("같은 이름의 파일이 너무 많습니다.")
        item["temp"].unlink(missing_ok=True)
        self.uploads.pop(token, None)
        return {"path": str(target), "name": target.name}

    def cancel_upload(self, token: str):
        item = self.uploads.pop(token, None)
        if item:
            item["temp"].unlink(missing_ok=True)

    def close(self):
        for token in list(self.uploads):
            self.cancel_upload(token)
        for token in list(self.downloads):
            self.release(token)
