"""SQLite record of sessions, raw ACP events, and per-session settings."""
from __future__ import annotations

import json
from pathlib import Path
import sqlite3
import time


class Store:
    def __init__(self, path: Path):
        self.db = sqlite3.connect(path)
        self.db.row_factory = sqlite3.Row
        self.db.executescript("""
            PRAGMA journal_mode=WAL;
            -- Reopening a conversation records its whole replayed history one event per commit. With FULL, each
            -- commit waited for an fsync (~6 ms), so a 1,000-event history took seconds. NORMAL stays consistent
            -- in WAL mode; a power cut may lose the last few events, which the next replay records again.
            PRAGMA synchronous=NORMAL;
            CREATE TABLE IF NOT EXISTS sessions (
                id TEXT PRIMARY KEY, cwd TEXT NOT NULL, title TEXT NOT NULL,
                status TEXT NOT NULL, updated REAL NOT NULL
            );
            CREATE TABLE IF NOT EXISTS events (
                id INTEGER PRIMARY KEY AUTOINCREMENT, session TEXT NOT NULL,
                kind TEXT NOT NULL, payload TEXT NOT NULL, created REAL NOT NULL
            );
            CREATE INDEX IF NOT EXISTS events_session ON events(session, id);
            CREATE TABLE IF NOT EXISTS session_config (
                session TEXT NOT NULL, config TEXT NOT NULL, value TEXT NOT NULL, updated REAL NOT NULL,
                PRIMARY KEY(session, config)
            );
            CREATE TABLE IF NOT EXISTS session_marks (
                id TEXT PRIMARY KEY, title TEXT, archived INTEGER, deleted INTEGER
            );
        """)
        columns = {r[1] for r in self.db.execute("PRAGMA table_info(sessions)")}
        if "agent" not in columns:
            self.db.execute("ALTER TABLE sessions ADD COLUMN agent TEXT NOT NULL DEFAULT 'claude'")
        if "finished" not in columns:
            self.db.execute("ALTER TABLE sessions ADD COLUMN finished REAL NOT NULL DEFAULT 0")
        marks = {r[1] for r in self.db.execute("PRAGMA table_info(session_marks)")}
        if "grp" not in marks:
            self.db.execute("ALTER TABLE session_marks ADD COLUMN grp TEXT")
        if "parent" not in marks:
            self.db.execute("ALTER TABLE session_marks ADD COLUMN parent TEXT")
        self.db.execute("UPDATE sessions SET status='disconnected' WHERE status IN ('running','permission')")
        self.db.commit()

    def session(self, sid: str, cwd: str, title: str, status: str, agent: str = "claude"):
        self.db.execute("INSERT INTO sessions(id,cwd,title,status,updated,agent) VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET "
                        "title=excluded.title,status=excluded.status,updated=excluded.updated,agent=excluded.agent",
                        (sid, cwd, title, status, time.time(), agent))
        self.db.commit()

    def finish(self, sid: str) -> float:
        """Stamp the end of a turn. `updated` also moves on status changes; this only moves when a result lands."""
        now = time.time()
        self.db.execute("UPDATE sessions SET finished=? WHERE id=?", (now, sid))
        self.db.commit()
        return now

    def sessions(self) -> list[dict]:
        return [dict(x) for x in self.db.execute("SELECT * FROM sessions ORDER BY updated DESC")]

    def mark(self, sid: str, title: str | None = None, archived: bool | None = None, deleted: bool | None = None,
             group: str | None = None, parent: str | None = None):
        """The user's own name, archive flag, group, parent conversation, or deletion of a conversation. Agents keep
        their records; these only decide how Pocket ADE lists it. None leaves a field as it was; "" clears group or parent."""
        self.db.execute("INSERT INTO session_marks(id,title,archived,deleted,grp,parent) VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET "
                        "title=coalesce(excluded.title,title),archived=coalesce(excluded.archived,archived),"
                        "deleted=coalesce(excluded.deleted,deleted),grp=coalesce(excluded.grp,grp),parent=coalesce(excluded.parent,parent)",
                        (sid, title, archived, deleted, group, parent))
        self.db.commit()

    def rename_group(self, old: str, new: str):
        """"" dissolves the group; its conversations go back to the top level."""
        self.db.execute("UPDATE session_marks SET grp=? WHERE grp=?", (new, old))
        self.db.commit()

    def reparent(self, old: str, new: str):
        """Hand a conversation's children to another parent, or to the top level with ""."""
        self.db.execute("UPDATE session_marks SET parent=? WHERE parent=?", (new, old))
        self.db.commit()

    def marks(self) -> dict[str, dict]:
        return {x["id"]: dict(x) for x in self.db.execute("SELECT * FROM session_marks")}

    def forget(self, sid: str):
        """Drop Pocket ADE's own copy of a deleted conversation. Its mark stays so agent lists cannot bring it back."""
        self.db.execute("DELETE FROM events WHERE session=?", (sid,))
        self.db.execute("DELETE FROM session_config WHERE session=?", (sid,))
        self.db.execute("DELETE FROM sessions WHERE id=?", (sid,))
        self.db.commit()

    def reassign(self, old_agent: str, new_agent: str):
        self.db.execute("UPDATE sessions SET agent=? WHERE agent=?", (new_agent, old_agent))
        self.db.commit()

    def add(self, sid: str, kind: str, payload: dict) -> dict:
        now = time.time()
        cursor = self.db.execute("INSERT INTO events(session,kind,payload,created) VALUES(?,?,?,?)",
                                 (sid, kind, json.dumps(payload, ensure_ascii=False), now))
        self.db.commit()
        return {"id": cursor.lastrowid, "session": sid, "kind": kind, "payload": payload, "created": now}

    def events(self, sid: str, after: int = 0) -> list[dict]:
        return [{**dict(x), "payload": json.loads(x["payload"])} for x in self.db.execute(
            "SELECT * FROM events WHERE session=? AND id>? ORDER BY id LIMIT 2000", (sid, after))]

    def all_events(self, sid):
        for x in self.db.execute("SELECT * FROM events WHERE session=? ORDER BY id", (sid,)):
            yield {**dict(x), "payload": json.loads(x["payload"])}

    def latest(self, sid: str, kind: str) -> dict | None:
        row = self.db.execute("SELECT payload FROM events WHERE session=? AND kind=? ORDER BY id DESC LIMIT 1", (sid, kind)).fetchone()
        return json.loads(row["payload"]) if row else None

    def save_config(self, sid: str, config: str, value: str):
        """Agents reload saved sessions with their defaults; remember what this session actually used."""
        self.db.execute("INSERT INTO session_config(session,config,value,updated) VALUES(?,?,?,?) ON CONFLICT(session,config) "
                        "DO UPDATE SET value=excluded.value,updated=excluded.updated", (sid, config, str(value), time.time()))
        self.db.commit()

    def configs(self, sid: str) -> dict[str, str]:
        return {x["config"]: x["value"] for x in self.db.execute(
            "SELECT config,value FROM session_config WHERE session=? ORDER BY updated", (sid,))}
