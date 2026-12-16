"""Recording metadata in SQLite; audio as encrypted files under DATA_DIR/rec."""
from __future__ import annotations

import json
import re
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
-- AI insights, filled in by app.worker. Purged with the recording (7-day retention).
CREATE TABLE IF NOT EXISTS insights (
  id TEXT PRIMARY KEY REFERENCES recordings(id) ON DELETE CASCADE,
  status TEXT NOT NULL DEFAULT 'pending',      -- pending | working | done | failed
  language TEXT NOT NULL DEFAULT '',
  transcript TEXT NOT NULL DEFAULT '',
  segments TEXT NOT NULL DEFAULT '[]',          -- JSON [{start, end, text}]
  summary TEXT NOT NULL DEFAULT '',
  actions TEXT NOT NULL DEFAULT '[]',           -- JSON ["..."]
  spam_score REAL NOT NULL DEFAULT 0,           -- 0..1, from transcript heuristics
  spam_reasons TEXT NOT NULL DEFAULT '[]',
  engine TEXT NOT NULL DEFAULT '',
  error TEXT NOT NULL DEFAULT '',
  updated_at TEXT NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS idx_ins_status ON insights(status);
-- Your own caller book: labels and spam marks by contact name or number (normalised key).
CREATE TABLE IF NOT EXISTS contacts (
  key TEXT PRIMARY KEY,
  display TEXT NOT NULL,
  label TEXT NOT NULL DEFAULT '',
  spam INTEGER NOT NULL DEFAULT 0,
  note TEXT NOT NULL DEFAULT ''
);
-- Full-text search across calls (unicode61 tokenizer handles Devanagari).
-- Calls the phone's screening service rejected or silenced (no audio). Purged with the same retention.
CREATE TABLE IF NOT EXISTS screened_calls (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  number TEXT NOT NULL,
  action TEXT NOT NULL,                         -- reject | silence | allow
  reason TEXT NOT NULL DEFAULT '',
  sms_sent INTEGER NOT NULL DEFAULT 0,
  at TEXT NOT NULL,
  created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_screened_at ON screened_calls(at DESC);
-- Google Drive copies of transcripts/summaries. The Drive file outlives the 7-day purge on purpose.
CREATE TABLE IF NOT EXISTS drive_sync (
  id TEXT PRIMARY KEY REFERENCES recordings(id) ON DELETE CASCADE,
  status TEXT NOT NULL DEFAULT 'pending',      -- pending | done | failed
  file_id TEXT NOT NULL DEFAULT '',
  audio_file_id TEXT NOT NULL DEFAULT '',
  error TEXT NOT NULL DEFAULT '',
  attempts INTEGER NOT NULL DEFAULT 0,
  updated_at TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v BLOB NOT NULL, expires REAL NOT NULL DEFAULT 0);
CREATE VIRTUAL TABLE IF NOT EXISTS rec_fts USING fts5(
  id UNINDEXED, title, contact, transcript, summary, tokenize = 'unicode61 remove_diacritics 2'
);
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
            icols = {r[1] for r in db.execute("PRAGMA table_info(insights)")}
            for col in ("summary_local", "intent"):            # multilingual summaries (in-place upgrade)
                if col not in icols:
                    db.execute(f"ALTER TABLE insights ADD COLUMN {col} TEXT NOT NULL DEFAULT ''")
            if "audio_file_id" not in {r[1] for r in db.execute("PRAGMA table_info(drive_sync)")}:
                db.execute("ALTER TABLE drive_sync ADD COLUMN audio_file_id TEXT NOT NULL DEFAULT ''")
            db.commit()

    def _db(self) -> sqlite3.Connection:
        db = sqlite3.connect(self.db_path, timeout=30)      # the worker process writes too
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA journal_mode=WAL")
        db.execute("PRAGMA foreign_keys=ON")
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
            db.execute("INSERT INTO insights (id, updated_at) VALUES (?, ?)", (rid, now))
            db.execute("INSERT INTO rec_fts (id, title, contact, transcript, summary) VALUES (?, ?, ?, '', '')",
                       (rid, title, contact))
        return row

    def list(self, q: str = "", folder: str = "", limit: int = 500) -> list[dict]:
        # One static statement; empty filters match everything. All values are bound parameters.
        # Empty q: newest first. Otherwise full-text over title, contact, transcript and summary, best match first,
        # with a highlighted snippet. All values are bound parameters.
        if q:
            sql = ("SELECT r.*, i.status, i.summary, i.summary_local, i.intent, i.actions, i.spam_score, i.spam_reasons, i.language, "
                   "c.label AS contact_label, c.spam AS contact_spam, "
                   "snippet(rec_fts, -1, '[', ']', ' … ', 12) AS snippet "
                   "FROM rec_fts JOIN recordings r ON r.id = rec_fts.id LEFT JOIN insights i ON i.id = r.id "
                   "LEFT JOIN contacts c ON c.key = lower(trim(r.contact)) "
                   "WHERE rec_fts MATCH :q AND (:folder = '' OR r.folder = :folder) ORDER BY rank LIMIT :limit")
            params = {"q": fts_query(q), "folder": folder, "limit": limit}
        else:
            sql = ("SELECT r.*, i.status, i.summary, i.summary_local, i.intent, i.actions, i.spam_score, i.spam_reasons, i.language, "
                   "c.label AS contact_label, c.spam AS contact_spam, '' AS snippet "
                   "FROM recordings r LEFT JOIN insights i ON i.id = r.id "
                   "LEFT JOIN contacts c ON c.key = lower(trim(r.contact)) "
                   "WHERE (:folder = '' OR r.folder = :folder) ORDER BY r.started_at DESC LIMIT :limit")
            params = {"folder": folder, "limit": limit}
        with closing(self._db()) as db:
            return [_row(r) for r in db.execute(sql, params)]

    def folders(self) -> list[dict]:
        with closing(self._db()) as db:
            return [dict(r) for r in db.execute(
                "SELECT folder, COUNT(*) AS n FROM recordings GROUP BY folder ORDER BY folder")]

    def move(self, rid: str, folder: str) -> None:
        with closing(self._db()) as db, db:
            db.execute("UPDATE recordings SET folder=? WHERE id=?", (folder, rid))

    # ---------- insights (written by app.worker) ----------
    def next_pending(self) -> str | None:
        """Claim the oldest pending recording atomically (safe with more than one worker)."""
        with closing(self._db()) as db, db:
            r = db.execute("SELECT i.id FROM insights i JOIN recordings r ON r.id = i.id WHERE i.status='pending' "
                           "ORDER BY r.created_at LIMIT 1").fetchone()
            if not r:
                return None
            n = db.execute("UPDATE insights SET status='working', updated_at=? WHERE id=? AND status='pending'",
                           (_now(), r["id"])).rowcount
            return r["id"] if n else None

    def save_insights(self, rid: str, *, language: str, transcript: str, segments: list, summary: str,
                      actions: list, spam_score: float, spam_reasons: list, engine: str,
                      summary_local: str = "", intent: str = "") -> None:
        with closing(self._db()) as db, db:
            db.execute("UPDATE insights SET status='done', language=?, transcript=?, segments=?, summary=?, actions=?, "
                       "spam_score=?, spam_reasons=?, engine=?, summary_local=?, intent=?, error='', updated_at=? "
                       "WHERE id=?",
                       (language, transcript, json.dumps(segments, ensure_ascii=False), summary,
                        json.dumps(actions, ensure_ascii=False), spam_score,
                        json.dumps(spam_reasons, ensure_ascii=False), engine, summary_local, intent, _now(), rid))
            db.execute("UPDATE rec_fts SET transcript=?, summary=? WHERE id=?",
                       (transcript, f"{summary}\n{summary_local}".strip(), rid))
            db.execute("INSERT INTO drive_sync (id, updated_at) VALUES (?, ?) ON CONFLICT(id) DO UPDATE SET "
                       "status='pending', attempts=0, error='', updated_at=excluded.updated_at", (rid, _now()))

    def fail_insights(self, rid: str, error: str) -> None:
        with closing(self._db()) as db, db:
            db.execute("UPDATE insights SET status='failed', error=?, updated_at=? WHERE id=?", (error[:500], _now(), rid))

    def requeue(self, rid: str) -> None:
        with closing(self._db()) as db, db:
            db.execute("UPDATE insights SET status='pending', error='', updated_at=? WHERE id=?", (_now(), rid))

    def reset_stuck(self) -> int:
        """Worker restart: anything left 'working' goes back to the queue."""
        with closing(self._db()) as db, db:
            return db.execute("UPDATE insights SET status='pending' WHERE status='working'").rowcount

    def insights(self, rid: str) -> dict | None:
        with closing(self._db()) as db:
            r = db.execute("SELECT * FROM insights WHERE id=?", (rid,)).fetchone()
        if not r:
            return None
        d = dict(r)
        for k in ("segments", "actions", "spam_reasons"):
            d[k] = json.loads(d[k] or "[]")
        return d

    # ---------- caller book ----------
    def contacts(self) -> list[dict]:
        with closing(self._db()) as db:
            return [dict(r) for r in db.execute(
                "SELECT c.*, (SELECT COUNT(*) FROM recordings r WHERE lower(trim(r.contact)) = c.key) AS calls "
                "FROM contacts c ORDER BY c.spam DESC, c.display")]

    def set_contact(self, display: str, label: str, spam: bool, note: str) -> dict:
        key = contact_key(display)
        with closing(self._db()) as db, db:
            db.execute("INSERT INTO contacts (key, display, label, spam, note) VALUES (?,?,?,?,?) "
                       "ON CONFLICT(key) DO UPDATE SET display=excluded.display, label=excluded.label, "
                       "spam=excluded.spam, note=excluded.note", (key, display.strip(), label, int(spam), note))
        return {"key": key, "display": display.strip(), "label": label, "spam": int(spam), "note": note}

    def contact(self, display: str) -> dict | None:
        with closing(self._db()) as db:
            r = db.execute("SELECT * FROM contacts WHERE key=?", (contact_key(display),)).fetchone()
        return dict(r) if r else None

    def calls_from(self, display: str) -> int:
        with closing(self._db()) as db:
            return db.execute("SELECT COUNT(*) FROM recordings WHERE lower(trim(contact)) = ?",
                              (contact_key(display),)).fetchone()[0]

    def spam_numbers(self) -> list[str]:
        """Caller-book entries marked spam: the phone's screening service rejects these."""
        with closing(self._db()) as db:
            return [r[0] for r in db.execute("SELECT display FROM contacts WHERE spam=1 ORDER BY display")]

    def allowed_numbers(self) -> list[str]:
        """Caller-book entries with a label and no spam mark: never screened."""
        with closing(self._db()) as db:
            return [r[0] for r in db.execute("SELECT display FROM contacts WHERE spam=0 AND label<>'' ORDER BY display")]

    # ---------- screened calls (from the phone) ----------
    def add_screened(self, events: list[dict]) -> int:
        now = _now()
        with closing(self._db()) as db, db:
            db.executemany("INSERT INTO screened_calls (number, action, reason, sms_sent, at, created_at) "
                           "VALUES (:number, :action, :reason, :sms_sent, :at, :created_at)",
                           [{**e, "created_at": now} for e in events])
        return len(events)

    def screened(self, limit: int = 200) -> list[dict]:
        with closing(self._db()) as db:
            return [dict(r) for r in db.execute(
                "SELECT s.*, c.label AS contact_label FROM screened_calls s "
                "LEFT JOIN contacts c ON c.key = lower(trim(s.number)) ORDER BY s.at DESC LIMIT ?", (limit,))]

    # ---------- Google Drive sync queue ----------
    def drive_pending(self, max_attempts: int = 8, limit: int = 20) -> list[str]:
        with closing(self._db()) as db:
            return [r[0] for r in db.execute(
                "SELECT d.id FROM drive_sync d JOIN insights i ON i.id = d.id WHERE d.status='pending' "
                "AND i.status='done' AND d.attempts < ? ORDER BY d.updated_at LIMIT ?", (max_attempts, limit))]

    def drive_mark(self, rid: str, *, ok: bool, file_id: str = "", audio_file_id: str = "", error: str = "") -> None:
        with closing(self._db()) as db, db:
            if ok:
                db.execute("UPDATE drive_sync SET status='done', file_id=?, audio_file_id=?, error='', updated_at=? "
                           "WHERE id=?", (file_id, audio_file_id, _now(), rid))
            else:   # stays pending until max_attempts; the UI shows the last error
                db.execute("UPDATE drive_sync SET attempts=attempts+1, error=?, updated_at=?, "
                           "status=CASE WHEN attempts+1 >= 8 THEN 'failed' ELSE 'pending' END WHERE id=?",
                           (error[:300], _now(), rid))

    def drive_file_ids(self, rid: str) -> tuple[str, str]:
        """(Google Doc id, audio file id) from an earlier sync, '' when not uploaded yet."""
        with closing(self._db()) as db:
            r = db.execute("SELECT file_id, audio_file_id FROM drive_sync WHERE id=?", (rid,)).fetchone()
        return (r[0], r[1]) if r else ("", "")

    def drive_requeue_all(self) -> int:
        """After (re)connecting Drive: everything not yet copied goes back in the queue, failures included."""
        with closing(self._db()) as db, db:
            db.execute("INSERT OR IGNORE INTO drive_sync (id, updated_at) SELECT id, ? FROM insights "
                       "WHERE status='done'", (_now(),))
            return db.execute("UPDATE drive_sync SET status='pending', attempts=0 WHERE status<>'done'").rowcount

    def drive_stats(self) -> dict:
        with closing(self._db()) as db:
            rows = db.execute("SELECT status, COUNT(*) FROM drive_sync GROUP BY status").fetchall()
            err = db.execute("SELECT error FROM drive_sync WHERE status<>'done' AND error<>'' "
                             "ORDER BY updated_at DESC LIMIT 1").fetchone()
            last = db.execute("SELECT MAX(updated_at) FROM drive_sync WHERE status='done'").fetchone()
        return {**{r[0]: r[1] for r in rows}, "last_error": err[0] if err else "", "last_sync": last[0] or ""}

    # ---------- small key/value store (OAuth state, encrypted Drive token) ----------
    def kv_put(self, k: str, v: bytes, ttl_s: float = 0) -> None:
        import time
        with closing(self._db()) as db, db:
            db.execute("INSERT INTO kv (k, v, expires) VALUES (?,?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v, "
                       "expires=excluded.expires", (k, v, time.time() + ttl_s if ttl_s else 0))

    def kv_get(self, k: str) -> bytes | None:
        import time
        with closing(self._db()) as db:
            r = db.execute("SELECT v, expires FROM kv WHERE k=?", (k,)).fetchone()
        if not r or (r[1] and r[1] < time.time()):
            return None
        return bytes(r[0])

    def kv_pop(self, k: str) -> bytes | None:
        v = self.kv_get(k)
        with closing(self._db()) as db, db:
            db.execute("DELETE FROM kv WHERE k=?", (k,))
        return v

    def get(self, rid: str) -> dict | None:
        with closing(self._db()) as db:
            r = db.execute("SELECT * FROM recordings WHERE id=?", (rid,)).fetchone()
        return dict(r) if r else None

    def audio(self, rid: str) -> bytes:
        return crypto.decrypt(self.key, rid, (self.dir / f"{rid}.bin").read_bytes())

    def delete(self, rid: str) -> bool:
        with closing(self._db()) as db, db:
            db.execute("DELETE FROM rec_fts WHERE id=?", (rid,))
            n = db.execute("DELETE FROM recordings WHERE id=?", (rid,)).rowcount      # cascades to insights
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
        with closing(self._db()) as db, db:
            db.execute("DELETE FROM screened_calls WHERE created_at < ?", (cutoff,))
            db.execute("DELETE FROM kv WHERE expires > 0 AND expires < strftime('%s','now')")
        return len(ids)


def _now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def contact_key(display: str) -> str:
    return (display or "").strip().lower()


def fts_query(q: str) -> str:
    """User text -> safe FTS5 query: every word must appear (prefix match); FTS operators are neutralised."""
    words = re.findall(r"[\w\u0900-\u097F]+", q)[:12]
    return " ".join(f'"{w}"*' for w in words) or '""'


def _row(r: sqlite3.Row) -> dict:
    d = dict(r)
    for k in ("actions", "spam_reasons"):
        if k in d:
            d[k] = json.loads(d[k] or "[]")
    return d
