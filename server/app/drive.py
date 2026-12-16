"""Google Drive copy of each call's transcript and summary (owner's own Drive, OAuth on the server).

Scope is `drive.file`: the app sees only files and folders it created itself, nothing else in the Drive.
Layout:  <DRIVE_ROOT>/<yyyy-MM>/<App>/<yyyy-MM-dd HH-mm  In/Out App · Contact>   (Google Doc)
         DRIVE_LAYOUT=app_month swaps the two levels.
The Drive copy is NOT deleted by the 7-day retention: that applies to the VM and the phone only.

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
APP_NAMES = {"whatsapp": "WhatsApp", "phone": "Phone", "meet": "Meet", "other": "Other", "": "Other"}
LANG_NAMES = {"en": "English", "hi": "Hindi", "mr": "Marathi", "hinglish": "Hinglish"}


class DriveError(RuntimeError):
    pass


class NeedsReconnect(DriveError):
    """Refresh token revoked or expired (Google expires them after 7 days while the OAuth app is in Testing)."""


def config() -> dict:
    return {"client_id": os.environ.get("GOOGLE_CLIENT_ID", ""),
            "client_secret": os.environ.get("GOOGLE_CLIENT_SECRET", ""),
            "public_url": os.environ.get("PUBLIC_URL", "https://callrecorder.work.gd").rstrip("/"),
            "root": os.environ.get("DRIVE_ROOT_FOLDER", "Call Recorder"),
            "layout": os.environ.get("DRIVE_LAYOUT", "month_app")}


def configured() -> bool:
    c = config()
    return bool(c["client_id"] and c["client_secret"])


def redirect_uri() -> str:
    return config()["public_url"] + "/drive/callback"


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
        raise DriveError(f"{e.code} {detail}") from e
    return json.loads(body) if body else {}


# ---------- OAuth ----------
def start_auth(store: Store) -> str:
    """URL to send the owner's browser to. State + PKCE verifier live server-side for 10 minutes, single use."""
    state, verifier = secrets.token_urlsafe(32), secrets.token_urlsafe(64)
    store.kv_put(f"oauth:{state}", verifier.encode(), ttl_s=600)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    q = {"client_id": config()["client_id"], "redirect_uri": redirect_uri(), "response_type": "code",
         "scope": SCOPE, "access_type": "offline", "prompt": "consent", "include_granted_scopes": "true",
         "state": state, "code_challenge": challenge, "code_challenge_method": "S256"}
    return AUTH_URL + "?" + urllib.parse.urlencode(q)


def finish_auth(store: Store, master_key: bytes, state: str, code: str) -> None:
    verifier = store.kv_pop(f"oauth:{state}") if state else None
    if not verifier:
        raise DriveError("sign-in link expired or already used; start again from the app")
    c = config()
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
    tok = _load_token(store, master_key) if configured() else None
    return {"configured": configured(), "connected": bool(tok and not tok.get("broken")),
            "needs_reconnect": bool(tok and tok.get("broken")), "connected_at": (tok or {}).get("connected_at"),
            "root": config()["root"], "queue": store.drive_stats()}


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
    def __init__(self, store: Store, master_key: bytes, http=None):
        self.store, self.key, self.http = store, master_key, http or _http
        self._access: tuple[str, float] | None = None
        self._folders: dict[str, str] = json.loads(store.kv_get("drive.folders") or b"{}")

    def _token(self) -> str:
        if self._access and self._access[1] > time.time() + 60:
            return self._access[0]
        tok = _load_token(self.store, self.key)
        if not tok or tok.get("broken"):
            raise NeedsReconnect("Drive is not connected")
        c = config()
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


def doc_path(row: dict) -> tuple[list[str], str]:
    c = config()
    started = _parse_time(row.get("started_at", ""))
    month = started.strftime("%Y-%m")
    app = APP_NAMES.get(row.get("call_app", ""), row.get("call_app", "").title() or "Other")
    levels = [app, month] if c["layout"] == "app_month" else [month, app]
    who = (row.get("contact") or "Unknown").replace("/", "-")[:60]
    name = f"{started.strftime('%Y-%m-%d %H-%M')} {app} · {who}"
    return [c["root"], *levels], name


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
    """Copy finished calls to Drive. Safe to call often; does nothing when Drive isn't connected."""
    if not configured():
        return 0
    tok = _load_token(store, master_key)
    if not tok or tok.get("broken"):
        return 0
    drive = drive or Drive(store, master_key)
    done = 0
    for rid in store.drive_pending():
        row, ins = store.get(rid), store.insights(rid)
        if not row or not ins:
            continue
        try:
            path, name = doc_path(row)
            prev, text = store.drive_file_id(rid), render(row, ins)
            try:
                fid = drive.upload_doc(drive.folder(path), name, text, existing_id=prev)
            except DriveError as e:
                if not (prev and str(e).startswith("404")):
                    raise
                fid = drive.upload_doc(drive.folder(path), name, text)     # the old doc was deleted in Drive
            store.drive_mark(rid, ok=True, file_id=fid)
            done += 1
        except NeedsReconnect as e:
            log.warning("drive: %s", e)
            return done
        except Exception as e:   # one bad item must not block the queue
            log.warning("drive sync %s failed: %s", rid, e)
            store.drive_mark(rid, ok=False, error=f"{type(e).__name__}: {e}")
    return done
