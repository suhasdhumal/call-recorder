"""Call Recorder: owner-only vault for call recordings made on phone/tablet (PWA) or imported from the dialer."""
import asyncio
import logging
import re
import secrets
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI, File, Form, HTTPException, Request, UploadFile
from fastapi.responses import FileResponse, JSONResponse, RedirectResponse, Response
from fastapi.staticfiles import StaticFiles
from starlette.middleware.sessions import SessionMiddleware

from .auth import Lockout, token_ok, verify_password
from .config import settings
from .store import Store

log = logging.getLogger("recorder")
HERE = Path(__file__).parent
STATIC = HERE / "static"
ALLOWED_MIME = {"audio/webm", "audio/ogg", "audio/mp4", "audio/x-m4a", "audio/aac", "audio/mpeg", "audio/wav",
                "audio/x-wav", "audio/amr", "audio/3gpp"}
UNSAFE = {"POST", "PUT", "PATCH", "DELETE"}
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
    open_paths = ("/login", "/healthz", "/static/", "/manifest.webmanifest", "/sw.js")
    # The phone app authenticates with a bearer token (no cookie, so CSRF doesn't apply); only the API.
    device = path.startswith("/api/") and token_ok(request.headers.get("authorization", ""),
                                                    settings.device_token_hashes)
    if not path.startswith(open_paths) and not device and not request.session.get("owner"):
        if path.startswith("/api/"):
            return JSONResponse({"detail": "sign in first"}, status_code=401)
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
    request.session.clear()
    request.session["owner"] = True
    return RedirectResponse("/", status_code=303)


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

