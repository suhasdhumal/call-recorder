"""Google Drive copy of each call's transcript and summary (owner's own Drive, OAuth on the server).

Scope is `drive.file`: the app sees only files and folders it created itself, nothing else in the Drive.
Layout (fixed folders, no date levels; the recording and its transcript sit side by side):
         <DRIVE_ROOT>/Voice Calls/<yyyy-MM-dd HH-mm App · Contact>                  (Google Doc: summary + transcript)
         <DRIVE_ROOT>/Voice Calls/<yyyy-MM-dd HH-mm App · Contact>.m4a              (the call audio, DRIVE_UPLOAD_AUDIO=1)
         <DRIVE_ROOT>/WhatsApp Calls/Voice calls/...   <DRIVE_ROOT>/WhatsApp Calls/Video calls/... (.mp4 for video)
         The folder comes from the recording's vault folder ("WhatsApp Calls / Video calls" -> two levels).
The Drive copy is NOT deleted by the 7-day retention: that applies to the VM and the phone only.

The Google OAuth client (ID + secret) comes from deploy/.env, or is pasted once on the web page by the signed-in
owner (stored encrypted in SQLite), so no VM editing is needed.

The refresh token is stored in SQLite encrypted with RECORDING_MASTER_KEY (same envelope as recordings).
OAuth uses PKCE plus a one-time state kept server-side, because the session cookie is SameSite=Strict and is
not sent on Google's cross-site redirect back to /drive/callback.
"""
from __future__ import annotations

import base64
import hashlib
import json
import logging
import os
import re
import secrets
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime

from . import crypto
from .store import Store

log = logging.getLogger("drive")

AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
TOKEN_URL = "https://oauth2.googleapis.com/token"  # nosec B105
REVOKE_URL = "https://oauth2.googleapis.com/revoke"
FILES_URL = "https://www.googleapis.com/drive/v3/files"
UPLOAD_URL = "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,webViewLink"
SCOPE = "https://www.googleapis.com/auth/drive.file"
FOLDER_MIME = "application/vnd.google-apps.folder"
DOC_MIME = "application/vnd.google-apps.document"
TOKEN_KEY, TOKEN_AAD = "drive.token", "drive-token"
CLIENT_KEY, CLIENT_AAD = "drive.client", "drive-client"
AUDIO_EXT = {"audio/mp4": ".m4a", "audio/x-m4a": ".m4a", "audio/aac": ".aac", "audio/webm": ".webm",
             "audio/ogg": ".ogg", "audio/mpeg": ".mp3", "audio/wav": ".wav", "audio/x-wav": ".wav",
             "audio/amr": ".amr", "audio/3gpp": ".3gp", "video/mp4": ".mp4"}
APP_NAMES = {"whatsapp": "WhatsApp", "phone": "Phone", "meet": "Meet", "other": "Other", "": "Other"}
LANG_NAMES = {"en": "English", "hi": "Hindi", "mr": "Marathi", "hinglish": "Hinglish"}


class DriveError(RuntimeError):
    pass


class NeedsReconnect(DriveError):
    """Refresh token revoked or expired (Google expires them after 7 days while the OAuth app is in Testing)."""


def config(store: Store | None = None, master_key: bytes = b"") -> dict:
    cid, secret = os.environ.get("GOOGLE_CLIENT_ID", ""), os.environ.get("GOOGLE_CLIENT_SECRET", "")
    if not (cid and secret) and store is not None and master_key:
        blob = store.kv_get(CLIENT_KEY)
        if blob:
            saved = json.loads(crypto.decrypt(master_key, CLIENT_AAD, blob))
            cid, secret = saved["client_id"], saved["client_secret"]
    return {"client_id": cid, "client_secret": secret,
            "client_from_env": bool(os.environ.get("GOOGLE_CLIENT_ID")),
            "public_url": os.environ.get("PUBLIC_URL", "https://callrecorder.work.gd").rstrip("/"),
            "root": os.environ.get("DRIVE_ROOT_FOLDER", "Call Recorder"),
            "audio": os.environ.get("DRIVE_UPLOAD_AUDIO", "1") == "1"}


def configured(store: Store | None = None, master_key: bytes = b"") -> bool:
    c = config(store, master_key)
    return bool(c["client_id"] and c["client_secret"])


CLIENT_ID_RE = re.compile(r"^[0-9]{6,20}-[a-z0-9]{20,40}\.apps\.googleusercontent\.com$")


def save_client(store: Store, master_key: bytes, client_id: str, client_secret: str) -> None:
    """Owner pastes the OAuth client from Google Cloud on the web page; kept encrypted like the token."""
    client_id, client_secret = client_id.strip(), client_secret.strip()
    if not CLIENT_ID_RE.match(client_id):
        raise DriveError("that doesn't look like an OAuth client ID (…apps.googleusercontent.com)")
    if not (10 <= len(client_secret) <= 100) or any(c.isspace() for c in client_secret):
        raise DriveError("that doesn't look like an OAuth client secret")
    store.kv_put(CLIENT_KEY, crypto.encrypt(master_key, CLIENT_AAD, json.dumps(
        {"client_id": client_id, "client_secret": client_secret}).encode()))


def redirect_uri() -> str:
    return config()["public_url"] + "/drive/callback"


def _http_location(url: str, data: bytes, headers: dict, timeout: int = 60) -> str:
    """Start a resumable upload; Google answers with the upload URL in the Location header."""
    if not url.startswith("https://"):
        raise ValueError("Google endpoints are https only")
    req = urllib.request.Request(url, data=data, method="POST", headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:  # nosec B310 (fixed Google endpoint)
            loc = r.headers.get("Location", "")
    except urllib.error.HTTPError as e:
        raise DriveError(f"{e.code} {e.read()[:300].decode(errors='replace')}") from e
    if not loc.startswith("https://www.googleapis.com/"):
        raise DriveError("Google returned no upload URL")
    return loc


def _http(method: str, url: str, *, data: bytes | None = None, headers: dict | None = None,
          timeout: int = 60) -> dict:
    if not url.startswith("https://"):
        raise ValueError("Google endpoints are https only")
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        # Fixed https Google endpoints defined above, never user input.
        with urllib.request.urlopen(req, timeout=timeout) as r:  # nosec B310
            body = r.read()
    except urllib.error.HTTPError as e:
        detail = e.read()[:500].decode(errors="replace")
        if e.code in (400, 401) and "invalid_grant" in detail:
            raise NeedsReconnect("Google refused the saved sign-in; reconnect Drive") from e
        if e.code in (400, 401) and "invalid_client" in detail:
            raise DriveError("Google rejected the client ID or secret: use Change Google client and paste them again") from e
        raise DriveError(f"{e.code} {detail}") from e
    return json.loads(body) if body else {}


# ---------- OAuth ----------
def start_auth(store: Store, master_key: bytes) -> str:
    """URL to send the owner's browser to. State + PKCE verifier live server-side for 10 minutes, single use."""
    state, verifier = secrets.token_urlsafe(32), secrets.token_urlsafe(64)
    store.kv_put(f"oauth:{state}", verifier.encode(), ttl_s=600)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    q = {"client_id": config(store, master_key)["client_id"], "redirect_uri": redirect_uri(), "response_type": "code",
         "scope": SCOPE, "access_type": "offline", "prompt": "consent", "include_granted_scopes": "true",
         "state": state, "code_challenge": challenge, "code_challenge_method": "S256"}
    return AUTH_URL + "?" + urllib.parse.urlencode(q)


def finish_auth(store: Store, master_key: bytes, state: str, code: str) -> None:
    verifier = store.kv_pop(f"oauth:{state}") if state else None
    if not verifier:
        raise DriveError("sign-in link expired or already used; start again from the app")
    c = config(store, master_key)
    tok = _http("POST", TOKEN_URL, data=urllib.parse.urlencode({
        "code": code, "client_id": c["client_id"], "client_secret": c["client_secret"],
        "redirect_uri": redirect_uri(), "grant_type": "authorization_code",
        "code_verifier": verifier.decode()}).encode(),
        headers={"Content-Type": "application/x-www-form-urlencoded"})
    if "refresh_token" not in tok:
        raise DriveError("Google sent no refresh token; remove the app's access in your Google Account and retry")
    _save_token(store, master_key, {"refresh_token": tok["refresh_token"], "connected_at": int(time.time())})
    store.kv_pop("drive.folders")
    store.drive_requeue_all()


def _save_token(store: Store, master_key: bytes, tok: dict) -> None:
    store.kv_put(TOKEN_KEY, crypto.encrypt(master_key, TOKEN_AAD, json.dumps(tok).encode()))


def _load_token(store: Store, master_key: bytes) -> dict | None:
    blob = store.kv_get(TOKEN_KEY)
    return json.loads(crypto.decrypt(master_key, TOKEN_AAD, blob)) if blob else None


def status(store: Store, master_key: bytes) -> dict:
    c = config(store, master_key)
    ok = bool(c["client_id"] and c["client_secret"])
    tok = _load_token(store, master_key) if ok else None
    return {"configured": ok, "client_from_env": c["client_from_env"],
            "connected": bool(tok and not tok.get("broken")),
            "needs_reconnect": bool(tok and tok.get("broken")), "connected_at": (tok or {}).get("connected_at"),
            "root": c["root"], "audio": c["audio"], "redirect_uri": redirect_uri(), "queue": store.drive_stats()}


def disconnect(store: Store, master_key: bytes) -> None:
    tok = _load_token(store, master_key)
    store.kv_pop(TOKEN_KEY)
    store.kv_pop("drive.folders")
    if tok:
        try:
            _http("POST", REVOKE_URL, data=urllib.parse.urlencode({"token": tok["refresh_token"]}).encode(),
                  headers={"Content-Type": "application/x-www-form-urlencoded"}, timeout=15)
        except DriveError as e:   # already revoked: nothing to undo
            log.info("revoke: %s", e)


# ---------- Drive client ----------
class Drive:
    def __init__(self, store: Store, master_key: bytes, http=None, http_location=None):
        self.store, self.key = store, master_key
        self.http, self.http_location = http or _http, http_location or _http_location
        self._access: tuple[str, float] | None = None
        self._folders: dict[str, str] = json.loads(store.kv_get("drive.folders") or b"{}")

    def _token(self) -> str:
        if self._access and self._access[1] > time.time() + 60:
            return self._access[0]
        tok = _load_token(self.store, self.key)
        if not tok or tok.get("broken"):
            raise NeedsReconnect("Drive is not connected")
        c = config(self.store, self.key)
        try:
            r = self.http("POST", TOKEN_URL, data=urllib.parse.urlencode({
                "client_id": c["client_id"], "client_secret": c["client_secret"],
                "refresh_token": tok["refresh_token"], "grant_type": "refresh_token"}).encode(),
                headers={"Content-Type": "application/x-www-form-urlencoded"})
        except NeedsReconnect:
            _save_token(self.store, self.key, {**tok, "broken": True})   # UI shows "Reconnect"; queue is kept
            raise
        self._access = (r["access_token"], time.time() + int(r.get("expires_in", 3600)))
        return self._access[0]

    def _auth(self, extra: dict | None = None) -> dict:
        return {"Authorization": f"Bearer {self._token()}", **(extra or {})}

    def folder(self, path: list[str]) -> str:
        """Find-or-create a nested folder path under My Drive; ids are cached in the kv table."""
        parent, key = "root", ""
        for name in path:
            key = f"{key}/{name}"
            if key in self._folders:
                parent = self._folders[key]
                continue
            esc = name.replace("\\", "\\\\").replace("'", "\\'")
            q = f"name = '{esc}' and mimeType = '{FOLDER_MIME}' and '{parent}' in parents and trashed = false"
            found = self.http("GET", FILES_URL + "?" + urllib.parse.urlencode(
                {"q": q, "fields": "files(id)", "spaces": "drive"}), headers=self._auth()).get("files", [])
            if found:
                parent = found[0]["id"]
            else:
                parent = self.http("POST", FILES_URL + "?fields=id", headers=self._auth(
                    {"Content-Type": "application/json"}), data=json.dumps(
                    {"name": name, "mimeType": FOLDER_MIME, "parents": [parent]}).encode())["id"]
            self._folders[key] = parent
            self.store.kv_put("drive.folders", json.dumps(self._folders).encode())
        return parent

    def upload_doc(self, folder_id: str, name: str, text: str, existing_id: str = "") -> str:
        """Plain text -> Google Doc (Drive converts it). Re-sync updates the same file instead of duplicating."""
        boundary = "cr" + secrets.token_hex(12)
        meta = {"name": name, "mimeType": DOC_MIME}
        if not existing_id:
            meta["parents"] = [folder_id]
        body = (f"--{boundary}\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n{json.dumps(meta)}\r\n"
                f"--{boundary}\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n").encode() + text.encode() + \
            f"\r\n--{boundary}--\r\n".encode()
        url = UPLOAD_URL if not existing_id else (
            f"https://www.googleapis.com/upload/drive/v3/files/{urllib.parse.quote(existing_id)}"
            "?uploadType=multipart&fields=id")
        r = self.http("PATCH" if existing_id else "POST", url, data=body,
                      headers=self._auth({"Content-Type": f"multipart/related; boundary={boundary}"}))
        return r["id"]


    def upload_file(self, folder_id: str, name: str, mime: str, data: bytes) -> str:
        """Resumable upload (works for long calls well past the 5 MB multipart limit)."""
        loc = self.http_location("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id",
                                 json.dumps({"name": name, "parents": [folder_id]}).encode(),
                                 self._auth({"Content-Type": "application/json; charset=UTF-8",
                                             "X-Upload-Content-Type": mime,
                                             "X-Upload-Content-Length": str(len(data))}))
        return self.http("PUT", loc, data=data, headers={"Content-Type": mime}, timeout=600)["id"]


DATE_PART = re.compile(r"^\d{4}(-\d{2}){0,2}$")
DEFAULT_FOLDER = {"phone": "Voice Calls", "whatsapp": "WhatsApp Calls"}


def call_folder(row: dict) -> list[str]:
    """Folder levels for a call: its vault folder minus any date level (older phone builds sent "App / yyyy-MM")."""
    parts = [p.strip() for p in (row.get("folder") or "").split("/") if p.strip() and not DATE_PART.match(p.strip())]
    if not parts or parts == ["Unsorted"]:
        parts = [DEFAULT_FOLDER.get(row.get("call_app", ""), "Other Calls")]
    return parts


def doc_path(row: dict) -> tuple[list[str], str]:
    c = config()
    started = _parse_time(row.get("started_at", ""))
    app = APP_NAMES.get(row.get("call_app", ""), row.get("call_app", "").title() or "Other")
    who = (row.get("contact") or "Unknown").replace("/", "-")[:60]
    name = f"{started.strftime('%Y-%m-%d %H-%M')} {app} · {who}"
    return [c["root"], *call_folder(row)], name


def _parse_time(s: str) -> datetime:
    try:
        return datetime.fromisoformat(s.replace("Z", "+00:00")).astimezone()
    except ValueError:
        return datetime.now().astimezone()


def render(row: dict, ins: dict) -> str:
    """Readable call note. English summary first, then the call's own language, then the transcript."""
    lang = LANG_NAMES.get(ins.get("language", ""), ins.get("language", "") or "?")
    mins, secs = divmod(int(row.get("duration_s") or 0), 60)
    lines = [row.get("title") or "Call",
             f"When: {_parse_time(row.get('started_at', '')).strftime('%d %b %Y, %H:%M')}   Length: {mins}m {secs:02d}s",
             f"Contact: {row.get('contact') or 'Unknown'}   App: {row.get('call_app') or '?'}   Language: {lang}"]
    if ins.get("spam_score", 0) >= 0.5:
        lines.append(f"Spam score: {ins['spam_score']:.2f} ({'; '.join(ins.get('spam_reasons', []))})")
    if ins.get("intent"):
        lines.append(f"Caller intent: {ins['intent']}")
    lines += ["", "SUMMARY", ins.get("summary") or "(no speech detected)"]
    if ins.get("summary_local"):
        lines += ["", f"SUMMARY ({lang})", ins["summary_local"]]
    if ins.get("actions"):
        lines += ["", "ACTION ITEMS", *[f"• {a}" for a in ins["actions"]]]
    lines += ["", "TRANSCRIPT"]
    for s in ins.get("segments", []):
        m, sec = divmod(int(s.get("start", 0)), 60)
        lines.append(f"[{m:02d}:{sec:02d}] {s.get('text', '')}")
    lines += ["", f"Generated by Call Recorder ({ins.get('engine', '')}). The audio is deleted from the vault after "
                  "its retention period; this note stays in your Drive."]
    return "\n".join(lines)


def sync_pending(store: Store, master_key: bytes, drive: Drive | None = None) -> int:
    """Copy finished calls (notes + audio) to Drive. Safe to call often; no-op until Drive is connected."""
    if not configured(store, master_key):
        return 0
    tok = _load_token(store, master_key)
    if not tok or tok.get("broken"):
        return 0
    drive = drive or Drive(store, master_key)
    with_audio = config()["audio"]
    done = 0
    for rid in store.drive_pending():
        row, ins = store.get(rid), store.insights(rid)
        if not row or not ins:
            continue
        try:
            path, name = doc_path(row)
            folder = drive.folder(path)
            prev, prev_audio = store.drive_file_ids(rid)
            text = render(row, ins)
            try:
                fid = drive.upload_doc(folder, name, text, existing_id=prev)
            except DriveError as e:
                if not (prev and str(e).startswith("404")):
                    raise
                fid = drive.upload_doc(folder, name, text)     # the old doc was deleted in Drive
            audio_id = prev_audio
            if with_audio and not prev_audio:                  # audio never changes: upload once
                audio_id = drive.upload_file(folder, name + AUDIO_EXT.get(row["mime"], ".m4a"), row["mime"],
                                             store.audio(rid))
            store.drive_mark(rid, ok=True, file_id=fid, audio_file_id=audio_id)
            done += 1
        except NeedsReconnect as e:
            log.warning("drive: %s", e)
            return done
        except Exception as e:   # one bad item must not block the queue
            log.warning("drive sync %s failed: %s", rid, e)
            store.drive_mark(rid, ok=False, error=f"{type(e).__name__}: {e}")
    return done
