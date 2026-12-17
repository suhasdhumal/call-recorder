"""Call Recorder: owner-only vault for call recordings made on phone/tablet (PWA) or imported from the dialer."""
import asyncio
import hashlib
import json
import logging
import re
import secrets
import time
from contextlib import asynccontextmanager
from pathlib import Path
from urllib.parse import urlsplit

from fastapi import FastAPI, File, Form, HTTPException, Request, UploadFile
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse, RedirectResponse, Response
from pydantic import BaseModel, Field
from fastapi.staticfiles import StaticFiles
from starlette.middleware.sessions import SessionMiddleware

from . import drive
from .auth import Lockout, token_ok, verify_password
from .config import settings
from .store import Store

log = logging.getLogger("recorder")
HERE = Path(__file__).parent
STATIC = HERE / "static"
ALLOWED_MIME = {"audio/webm", "audio/ogg", "audio/mp4", "audio/x-m4a", "audio/aac", "audio/mpeg", "audio/wav",
                "audio/x-wav", "audio/amr", "audio/3gpp",
                "video/mp4"}                    # WhatsApp video calls (screen + call audio); transcribed from the audio track
UNSAFE = {"POST", "PUT", "PATCH", "DELETE"}
NEXT_OK = {"/drive/connect", "/pair"}           # pages a sign-in may continue to (fixed list: no open redirect)
HEX64 = re.compile(r"^[0-9a-f]{64}$")
ID_RE = re.compile(r"^[0-9a-f]{32}$")
FOLDER_RE = re.compile(r"^[\w\u0900-\u097F .\-/()&]{1,60}$")   # letters/digits incl. Devanagari, spaces, a few separators


def clean_folder(name: str) -> str:
    name = " / ".join(p.strip() for p in (name or "").split("/") if p.strip())
    if not name:
        return "Unsorted"
    if not FOLDER_RE.match(name):
        raise HTTPException(422, "folder names: letters, digits, spaces and . - / ( ) & only, max 60")
    return name

if not settings.master_key:
    raise RuntimeError("RECORDING_MASTER_KEY is not set (see deploy/.env.example)")

store = Store(settings.data_dir, settings.master_key)


@asynccontextmanager
async def lifespan(_app):
    async def purge_loop():
        while True:          # hourly: a recording is gone at most 1 hour after its RETENTION_DAYS are up
            try:
                n = await asyncio.to_thread(store.purge_older_than, settings.retention_days)
                if n:
                    log.info("retention: deleted %d recordings older than %d days", n, settings.retention_days)
            except Exception:  # keep the loop alive; the next hour retries
                log.exception("retention purge failed")
            await asyncio.sleep(3600)

    task = asyncio.create_task(purge_loop())
    yield
    task.cancel()


def same_origin(request: Request) -> bool:
    """CSRF check for unsafe methods.

    Prefer Fetch Metadata: browsers set Sec-Fetch-Site themselves and pages can't forge it. Origin alone is
    unreliable here because the edge Caddy sends `Referrer-Policy: no-referrer`, which makes browsers send
    `Origin: null` on same-origin form posts. Fall back to Origin only for clients without Fetch Metadata;
    no Origin either means a non-browser client (the phone app uses a bearer token, not a cookie).
    """
    site = request.headers.get("sec-fetch-site")
    if site is not None:
        return site in ("same-origin", "none")      # refuse same-site (sibling subdomains) and cross-site
    origin = request.headers.get("origin")
    if origin is None:
        return True
    return origin != "null" and origin.split("://", 1)[-1] == request.headers.get("host")


app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None, lifespan=lifespan)
lockout = Lockout()


@app.middleware("http")
async def guard(request: Request, call_next):
    # CSRF: unsafe requests must come from our own origin (SameSite=Strict cookie is the second layer).
    if request.method in UNSAFE and not same_origin(request):
        return JSONResponse({"detail": "cross-origin request refused"}, status_code=403)
    path = request.url.path
    # /drive/callback: Google's redirect back is cross-site, so the SameSite=Strict cookie is absent; it is
    # authorised by the one-time server-side state created from a signed-in session instead (see drive.py).
    open_paths = ("/login", "/healthz", "/static/", "/manifest.webmanifest", "/sw.js", "/drive/callback",
                  "/api/pair/claim")                # the phone redeems an owner-approved pairing (see pair_claim)
    # The phone app authenticates with a bearer token (no cookie, so CSRF doesn't apply); only the API.
    device = path.startswith("/api/") and device_ok(request.headers.get("authorization", ""))
    if not path.startswith(open_paths) and not device and not request.session.get("owner"):
        if path.startswith("/api/"):
            return JSONResponse({"detail": "sign in first"}, status_code=401)
        if request.method == "GET" and path in NEXT_OK:
            # e.g. the phone's "Connect" button: back there after sign-in (query kept, path checked again at login)
            request.session["next"] = path + ("?" + request.url.query if request.url.query else "")
        return RedirectResponse("/login", status_code=303)
    resp = await call_next(request)
    resp.headers.setdefault("Cache-Control", "no-store")
    resp.headers["Content-Security-Policy"] = (
        "default-src 'self'; media-src 'self' blob:; img-src 'self' data:; style-src 'self'; "
        "script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
    resp.headers["Permissions-Policy"] = "microphone=(self), camera=(), geolocation=()"
    return resp


app.add_middleware(SessionMiddleware, secret_key=settings.session_secret or secrets.token_urlsafe(32),
                   session_cookie="rec_session", max_age=7 * 24 * 3600, same_site="strict",
                   https_only=settings.cookie_secure)
app.mount("/static", StaticFiles(directory=STATIC), name="static")


@app.get("/healthz")
def healthz():
    return {"ok": True}


@app.get("/")
def index():
    return FileResponse(STATIC / "index.html")


@app.get("/manifest.webmanifest")
def manifest():
    return FileResponse(STATIC / "manifest.webmanifest", media_type="application/manifest+json")


@app.get("/sw.js")
def service_worker():
    return FileResponse(STATIC / "sw.js", media_type="text/javascript", headers={"Service-Worker-Allowed": "/"})


@app.get("/login")
def login_form():
    return FileResponse(STATIC / "login.html")


@app.post("/login")
async def login(request: Request, password: str = Form(..., max_length=1024)):
    ip = request.client.host if request.client else "?"
    if lockout.blocked(ip):
        raise HTTPException(429, "too many attempts, try again in 15 minutes")
    if not settings.password_hash or not verify_password(password, settings.password_hash):
        lockout.fail(ip)
        log.warning("failed sign-in from %s", ip)
        return RedirectResponse("/login?bad=1", status_code=303)
    lockout.clear(ip)
    nxt = request.session.get("next", "/")
    request.session.clear()
    request.session["owner"] = True
    return RedirectResponse(nxt if urlsplit(nxt).path in NEXT_OK and not urlsplit(nxt).netloc else "/", status_code=303)


@app.post("/logout")
def logout(request: Request):
    request.session.clear()
    return RedirectResponse("/login", status_code=303)


@app.get("/api/config")
def config():
    return {"retention_days": settings.retention_days}


@app.get("/api/folders")
def folders():
    return store.folders()


@app.get("/api/recordings")
def list_recordings(q: str = "", folder: str = ""):
    return store.list(q=q[:100], folder=folder[:60])


@app.post("/api/recordings", status_code=201)
async def upload(audio: UploadFile = File(...), title: str = Form("", max_length=200),
                 contact: str = Form("", max_length=200), source: str = Form("mic", pattern="^(mic|speaker|import)$"),
                 call_app: str = Form("", max_length=30), duration_s: float = Form(0, ge=0, le=86400),
                 consent: bool = Form(False), device: str = Form("", max_length=100),
                 started_at: str = Form("", max_length=40), folder: str = Form("", max_length=60)):
    mime = (audio.content_type or "").split(";")[0].strip().lower()
    if mime not in ALLOWED_MIME:
        raise HTTPException(415, f"unsupported audio type {mime!r}")
    limit = settings.max_upload_mb * 1024 * 1024
    data = await audio.read(limit + 1)
    if len(data) > limit:
        raise HTTPException(413, f"recording is over {settings.max_upload_mb} MB")
    if not data:
        raise HTTPException(400, "empty recording")
    row = store.add(data, mime=mime, title=title or (audio.filename or "Recording"), contact=contact,
                    source=source, call_app=call_app, duration_s=duration_s, consent=consent, device=device,
                    started_at=started_at, folder=clean_folder(folder))
    return row


def _get(rid: str) -> dict:
    row = store.get(rid) if ID_RE.match(rid) else None
    if not row:
        raise HTTPException(404, "not found")
    return row


@app.get("/api/recordings/{rid}/audio")
def audio(rid: str):
    row = _get(rid)
    return Response(store.audio(rid), media_type=row["mime"],
                    headers={"Content-Disposition": f'inline; filename="{rid}"', "Cache-Control": "private, no-store"})


@app.get("/api/recordings/{rid}/insights")
def get_insights(rid: str):
    _get(rid)
    return store.insights(rid)


@app.get("/api/recordings/{rid}/note")
def get_note(rid: str):
    """Plain-text call note (summary + transcript), the same text as the Drive doc. The phone saves it as a .txt
    next to the recording. 409 while the worker is still on it, 410 if transcription failed (stop asking)."""
    row = _get(rid)
    ins = store.insights(rid) or {}
    if ins.get("status") == "failed":
        raise HTTPException(410, "transcription failed")
    if ins.get("status") != "done":
        raise HTTPException(409, "not transcribed yet")
    return Response(drive.render(row, ins), media_type="text/plain; charset=utf-8")


@app.post("/api/recordings/{rid}/reprocess", status_code=202)
def reprocess(rid: str):
    _get(rid)
    store.requeue(rid)
    return {"status": "pending"}


@app.get("/api/contacts")
def contacts():
    return store.contacts()


@app.post("/api/contacts")
def set_contact(display: str = Form(..., min_length=1, max_length=200), label: str = Form("", max_length=60),
                spam: bool = Form(False), note: str = Form("", max_length=500)):
    return store.set_contact(display, label.strip(), spam, note.strip())


@app.patch("/api/recordings/{rid}")
def move(rid: str, folder: str = Form(..., max_length=60)):
    _get(rid)
    store.move(rid, clean_folder(folder))
    return store.get(rid)


@app.delete("/api/recordings/{rid}", status_code=204)
def delete(rid: str):
    _get(rid)
    store.delete(rid)
    return Response(status_code=204)



# ---------- AI assistant: call screening rules for the phone, and the log of screened calls ----------
class ScreenEvent(BaseModel):
    number: str = Field(max_length=40)
    action: str = Field(pattern="^(reject|silence|allow)$")
    reason: str = Field("", max_length=120)
    sms_sent: bool = False
    at: str = Field(max_length=40)


@app.get("/api/screening/rules")
def screening_rules():
    """Downloaded by the phone's CallScreeningService every few hours."""
    return {"block": store.spam_numbers(), "allow": store.allowed_numbers(), "block_prefixes": ["+91140", "140"]}


@app.post("/api/screening/events", status_code=201)
def screening_events(events: list[ScreenEvent]):
    if len(events) > 500:
        raise HTTPException(413, "at most 500 events per upload")
    return {"saved": store.add_screened([e.model_dump() | {"sms_sent": int(e.sms_sent)} for e in events])}


@app.get("/api/screening/events")
def screened_calls():
    return store.screened()


# ---------- phone pairing ----------
# The APK is public, so it carries no secret. Instead the phone opens /pair in the browser with the SHA-256 of a
# random verifier it keeps; the signed-in owner confirms; the phone then redeems the verifier for its own device
# token (stored hashed). Nothing to type or paste, and the token never appears in a URL.
def device_ok(header: str) -> bool:
    if token_ok(header, settings.device_token_hashes):
        return True
    if not header.lower().startswith("bearer ") or len(header) > 300:
        return False
    digest = hashlib.sha256(header[7:].strip().encode()).hexdigest()
    return store.kv_get(f"device.{digest}") is not None


def _clean_name(name: str) -> str:
    return re.sub(r"[^\w .\-()]", "", name)[:40] or "Phone"


@app.get("/pair")
def pair_page(c: str = "", name: str = ""):
    from html import escape
    if not HEX64.match(c):
        return _page("Pairing link incomplete", "Start again from the Call Recorder app on your phone.")
    return HTMLResponse(
        "<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
        "<title>Connect phone</title><link rel=stylesheet href=/static/style.css><main><section class=card>"
        f"<h2>Connect {escape(_clean_name(name))}?</h2><p>This phone will upload its call recordings to your vault "
        "and get their transcripts back. Only continue if you started this from your own phone.</p>"
        f"<form method=post action=/pair><input type=hidden name=c value='{c}'>"
        f"<input type=hidden name=name value='{escape(_clean_name(name))}'>"
        "<button type=submit>Connect this phone</button></form></section></main>")


@app.post("/pair")
def pair_approve(c: str = Form(..., max_length=64), name: str = Form("", max_length=80)):
    if not HEX64.match(c):
        raise HTTPException(422, "bad pairing code")
    store.kv_put(f"pair.{c}", json.dumps({"name": _clean_name(name)}).encode(), ttl_s=900)
    if drive.configured(store, settings.master_key) and not drive.status(store, settings.master_key)["connected"]:
        return RedirectResponse("/drive/connect", status_code=303)    # one sign-in covers Google Drive too
    return _page("Phone connected", "Go back to Call Recorder: it finishes on its own.")


@app.post("/api/pair/claim")
def pair_claim(v: str = Form(..., min_length=43, max_length=128)):
    c = hashlib.sha256(v.encode()).hexdigest()
    approved = store.kv_pop(f"pair.{c}")
    if approved is None:
        raise HTTPException(404, "not approved yet")
    token = secrets.token_urlsafe(32)
    info = json.loads(approved) | {"created": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
    store.kv_put(f"device.{hashlib.sha256(token.encode()).hexdigest()}", json.dumps(info).encode())
    log.info("paired device %s", info["name"])
    return {"token": token}


# ---------- Google Drive ----------
def _page(title: str, text: str) -> HTMLResponse:
    from html import escape
    return HTMLResponse(f"<!doctype html><meta charset=utf-8><meta http-equiv=refresh content='3;url=/'>"
                        f"<title>{escape(title)}</title><link rel=stylesheet href=/static/style.css>"
                        f"<main><section class=card><h2>{escape(title)}</h2><p>{escape(text)}</p>"
                        f"<p><a href='/'>Back to Call Recorder</a></p></section></main>")


@app.get("/api/drive")
def drive_status():
    return drive.status(store, settings.master_key)


@app.get("/drive/connect")
def drive_connect():
    if not drive.configured(store, settings.master_key):
        return _page("Google Drive: one-time setup first", "Open Call Recorder › AI assistant › Google Drive and "
                     "paste the OAuth client ID and secret from Google Cloud (docs/GOOGLE-DRIVE.md).")
    return RedirectResponse(drive.start_auth(store, settings.master_key), status_code=303)


@app.post("/api/drive/client")
def drive_client(request: Request, client_id: str = Form(..., max_length=200),
                 client_secret: str = Form(..., max_length=200)):
    if not request.session.get("owner"):           # the phone's device token may not change the Google client
        raise HTTPException(403, "sign in on the web page to do this")
    try:
        drive.save_client(store, settings.master_key, client_id, client_secret)
    except drive.DriveError as e:
        raise HTTPException(422, str(e)) from e
    return drive.status(store, settings.master_key)


@app.get("/drive/callback")
def drive_callback(state: str = "", code: str = "", error: str = ""):
    if error or not code:
        return _page("Google Drive not connected", f"Google said: {error or 'no code'}")
    try:
        drive.finish_auth(store, settings.master_key, state[:200], code[:2000])
    except drive.DriveError as e:
        log.warning("drive connect failed: %s", e)
        return _page("Google Drive not connected", str(e)[:300])
    return _page("Google Drive connected", "Transcripts and summaries will appear in your Drive shortly.")


@app.delete("/api/drive/client")
def drive_client_reset(request: Request):
    """Forget a mistyped client ID/secret (and any token made with it) so the setup boxes show again."""
    if not request.session.get("owner"):
        raise HTTPException(403, "sign in on the web page to do this")
    drive.disconnect(store, settings.master_key)
    store.kv_pop(drive.CLIENT_KEY)
    return drive.status(store, settings.master_key)


@app.post("/api/drive/disconnect")
def drive_disconnect():
    drive.disconnect(store, settings.master_key)
    return drive.status(store, settings.master_key)


@app.post("/api/drive/resync", status_code=202)
def drive_resync():
    return {"queued": store.drive_requeue_all()}
