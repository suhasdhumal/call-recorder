"""Recording metadata in SQLite; audio as encrypted files under DATA_DIR/rec."""
from __future__ import annotations

import sqlite3
import uuid
from contextlib import closing
from datetime import datetime, timedelta, timezone
from pathlib import Path

from . import crypto

SCHEMA = """
CREATE TABLE IF NOT EXISTS recordings (
  id TEXT PRIMARY KEY,
  title TEXT NOT NULL,
  contact TEXT NOT NULL DEFAULT '',
  source TEXT NOT NULL DEFAULT 'mic',          -- mic | speaker | import
  call_app TEXT NOT NULL DEFAULT '',            -- whatsapp | phone | meet | other
  mime TEXT NOT NULL,
  bytes INTEGER NOT NULL,
  duration_s REAL NOT NULL DEFAULT 0,
  consent INTEGER NOT NULL DEFAULT 0,           -- other party was told it is recorded
  device TEXT NOT NULL DEFAULT '',
  folder TEXT NOT NULL DEFAULT 'Unsorted',
  started_at TEXT NOT NULL,
  created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_rec_started ON recordings(started_at DESC);
"""
FIELDS = ("id", "title", "contact", "source", "call_app", "mime", "bytes", "duration_s", "consent", "device",
          "folder", "started_at", "created_at")


class Store:
    def __init__(self, data_dir: Path, master_key: bytes):
        self.dir = data_dir / "rec"
        self.dir.mkdir(parents=True, exist_ok=True)
        self.db_path = data_dir / "recorder.db"
        self.key = master_key
        with closing(self._db()) as db:
            db.executescript(SCHEMA)
            cols = {r[1] for r in db.execute("PRAGMA table_info(recordings)")}
            if "folder" not in cols:                      # upgrade a pre-folder database in place
                db.execute("ALTER TABLE recordings ADD COLUMN folder TEXT NOT NULL DEFAULT 'Unsorted'")
            db.execute("CREATE INDEX IF NOT EXISTS idx_rec_folder ON recordings(folder)")
            db.commit()

    def _db(self) -> sqlite3.Connection:
        db = sqlite3.connect(self.db_path)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA journal_mode=WAL")
        return db

    def add(self, audio: bytes, *, mime: str, title: str, contact: str, source: str, call_app: str,
            duration_s: float, consent: bool, device: str, started_at: str,
            folder: str = "Unsorted") -> dict:
        rid = uuid.uuid4().hex
        tmp = self.dir / f"{rid}.part"
        tmp.write_bytes(crypto.encrypt(self.key, rid, audio))
        tmp.replace(self.dir / f"{rid}.bin")          # atomic: no half-written recordings
        now = datetime.now(timezone.utc).isoformat(timespec="seconds")
        row = dict(id=rid, title=title, contact=contact, source=source, call_app=call_app, mime=mime,
                   bytes=len(audio), duration_s=duration_s, consent=int(consent), device=device, folder=folder or "Unsorted",
                   started_at=started_at or now, created_at=now)
        with closing(self._db()) as db, db:
            db.execute("INSERT INTO recordings (id, title, contact, source, call_app, mime, bytes, duration_s, consent, "
                       "device, folder, started_at, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                       [row[f] for f in FIELDS])
        return row

    def list(self, q: str = "", folder: str = "", limit: int = 500) -> list[dict]:
        # One static statement; empty filters match everything. All values are bound parameters.
        sql = ("SELECT * FROM recordings WHERE (:q = '' OR title LIKE :like OR contact LIKE :like) "
               "AND (:folder = '' OR folder = :folder) ORDER BY started_at DESC LIMIT :limit")
        with closing(self._db()) as db:
            return [dict(r) for r in db.execute(sql, {"q": q, "like": f"%{q}%", "folder": folder, "limit": limit})]

    def folders(self) -> list[dict]:
        with closing(self._db()) as db:
            return [dict(r) for r in db.execute(
                "SELECT folder, COUNT(*) AS n FROM recordings GROUP BY folder ORDER BY folder")]

    def move(self, rid: str, folder: str) -> None:
        with closing(self._db()) as db, db:
            db.execute("UPDATE recordings SET folder=? WHERE id=?", (folder, rid))

    def get(self, rid: str) -> dict | None:
        with closing(self._db()) as db:
            r = db.execute("SELECT * FROM recordings WHERE id=?", (rid,)).fetchone()
        return dict(r) if r else None

    def audio(self, rid: str) -> bytes:
        return crypto.decrypt(self.key, rid, (self.dir / f"{rid}.bin").read_bytes())

    def delete(self, rid: str) -> bool:
        with closing(self._db()) as db, db:
            n = db.execute("DELETE FROM recordings WHERE id=?", (rid,)).rowcount
        (self.dir / f"{rid}.bin").unlink(missing_ok=True)
        return n > 0

    def purge_older_than(self, days: int) -> int:
        if days <= 0:
            return 0
        cutoff = (datetime.now(timezone.utc) - timedelta(days=days)).isoformat()
        with closing(self._db()) as db:
            ids = [r["id"] for r in db.execute("SELECT id FROM recordings WHERE created_at < ?", (cutoff,))]
        for rid in ids:
            self.delete(rid)
        return len(ids)
