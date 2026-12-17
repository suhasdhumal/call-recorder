import base64
import importlib
import os
import secrets

import pytest
from fastapi.testclient import TestClient


@pytest.fixture()
def client(tmp_path, monkeypatch):
    from app import auth
    monkeypatch.setenv("DATA_DIR", str(tmp_path))
    monkeypatch.setenv("RECORDING_MASTER_KEY", base64.urlsafe_b64encode(secrets.token_bytes(32)).decode())
    monkeypatch.setenv("APP_PASSWORD_HASH", auth.hash_password("pw-ok"))
    monkeypatch.setenv("SESSION_SECRET", "x" * 40)
    monkeypatch.setenv("COOKIE_SECURE", "0")
    import app.config, app.main
    importlib.reload(app.config); importlib.reload(app.main)
    return TestClient(app.main.app)


def login(c, pw="pw-ok"):
    return c.post("/login", data={"password": pw}, follow_redirects=False)


def test_requires_login(client):
    assert client.get("/api/recordings").status_code == 401
    assert client.get("/", follow_redirects=False).status_code == 303


def test_bad_password_and_lockout(client):
    for _ in range(5):
        assert login(client, "nope").headers["location"] == "/login?bad=1"
    assert login(client).status_code == 429


def test_upload_roundtrip_encrypted(client, tmp_path):
    login(client)
    audio = b"OggS" + os.urandom(2000)
    r = client.post("/api/recordings", files={"audio": ("a.ogg", audio, "audio/ogg")},
                    data={"title": "Broker call", "contact": "Ravi", "call_app": "whatsapp", "consent": "true"})
    assert r.status_code == 201, r.text
    rid = r.json()["id"]
    on_disk = (tmp_path / "rec" / f"{rid}.bin").read_bytes()
    assert audio not in on_disk and on_disk.startswith(b"CR1")           # encrypted at rest
    assert client.get(f"/api/recordings/{rid}/audio").content == audio
    assert [x["title"] for x in client.get("/api/recordings?q=Ravi").json()] == ["Broker call"]
    assert client.delete(f"/api/recordings/{rid}").status_code == 204
    assert not (tmp_path / "rec" / f"{rid}.bin").exists()


def test_rejects_non_audio_and_cross_origin(client):
    login(client)
    r = client.post("/api/recordings", files={"audio": ("x.html", b"<script>", "text/html")})
    assert r.status_code == 415
    r = client.post("/api/recordings", files={"audio": ("a.ogg", b"OggS", "audio/ogg")},
                    headers={"origin": "https://evil.example"})
    assert r.status_code == 403


def test_tampered_file_fails(client, tmp_path):
    from app import crypto
    key = secrets.token_bytes(32)
    blob = bytearray(crypto.encrypt(key, "a" * 32, b"hello"))
    blob[-1] ^= 1
    with pytest.raises(Exception):
        crypto.decrypt(key, "a" * 32, bytes(blob))
    with pytest.raises(Exception):                                         # id is bound as AAD
        crypto.decrypt(key, "b" * 32, crypto.encrypt(key, "a" * 32, b"hello"))


def test_folders_and_move(client):
    login(client)
    up = lambda folder: client.post("/api/recordings", files={"audio": ("a.ogg", b"OggS1", "audio/ogg")},
                                    data={"title": "t", "folder": folder})
    assert up("WhatsApp / 2026-12").json()["folder"] == "WhatsApp / 2026-12"
    assert up("").json()["folder"] == "Unsorted"
    assert up("कुटुंब").status_code == 201                                  # Marathi folder names work
    assert up("../../etc<x>").status_code == 422
    rid = up("Work").json()["id"]
    assert client.patch(f"/api/recordings/{rid}", data={"folder": "Broker/Dhan"}).json()["folder"] == "Broker / Dhan"
    assert [x["id"] for x in client.get("/api/recordings?folder=Broker / Dhan").json()] == [rid]
    assert {f["folder"] for f in client.get("/api/folders").json()} >= {"Unsorted", "Broker / Dhan"}


def test_seven_day_retention(client, tmp_path):
    import sqlite3
    from app import main
    login(client)
    assert client.get("/api/config").json() == {"retention_days": 7}
    old = client.post("/api/recordings", files={"audio": ("a.ogg", b"OggS1", "audio/ogg")}).json()["id"]
    new = client.post("/api/recordings", files={"audio": ("a.ogg", b"OggS2", "audio/ogg")}).json()["id"]
    with sqlite3.connect(tmp_path / "recorder.db") as db:
        db.execute("UPDATE recordings SET created_at='2020-01-01T00:00:00+00:00' WHERE id=?", (old,))
    assert main.store.purge_older_than(7) == 1
    assert [x["id"] for x in client.get("/api/recordings").json()] == [new]
    assert not (tmp_path / "rec" / f"{old}.bin").exists()


def test_device_token(tmp_path, monkeypatch):
    import hashlib
    from app import auth
    tok = "phone-token-123"
    monkeypatch.setenv("DATA_DIR", str(tmp_path))
    monkeypatch.setenv("RECORDING_MASTER_KEY", base64.urlsafe_b64encode(secrets.token_bytes(32)).decode())
    monkeypatch.setenv("APP_PASSWORD_HASH", auth.hash_password("pw-ok"))
    monkeypatch.setenv("DEVICE_TOKEN_SHA256", hashlib.sha256(tok.encode()).hexdigest())
    import app.config, app.main
    importlib.reload(app.config); importlib.reload(app.main)
    c = TestClient(app.main.app)
    files = {"audio": ("a.m4a", b"\x00\x00\x00 ftypM4A", "audio/mp4")}
    assert c.post("/api/recordings", files=files, headers={"authorization": "Bearer wrong"}).status_code == 401
    r = c.post("/api/recordings", files=files, data={"call_app": "whatsapp", "source": "mic"},
               headers={"authorization": f"Bearer {tok}"})
    assert r.status_code == 201
    assert c.get("/", headers={"authorization": f"Bearer {tok}"}, follow_redirects=False).status_code == 303  # pages need sign-in


def test_worker_insights_search_spam_and_retention(client, tmp_path):
    import sqlite3
    from app import main, worker
    login(client)
    rid = client.post("/api/recordings", files={"audio": ("a.ogg", b"OggS-call", "audio/ogg")},
                      data={"title": "Call", "contact": "+91 98765 43210", "duration_s": "12"}).json()["id"]
    good = client.post("/api/recordings", files={"audio": ("b.ogg", b"OggS-ravi", "audio/ogg")},
                       data={"title": "Ravi call", "contact": "Ravi"}).json()["id"]
    assert client.get(f"/api/recordings/{rid}/insights").json()["status"] == "pending"
    assert client.get(f"/api/recordings/{rid}/note").status_code == 409          # phone keeps polling

    seen = []
    def fake(path):
        seen.append(open(path, "rb").read())
        if seen[-1] == b"OggS-call":
            return "en", [{"start": 0, "end": 3, "text": "Sir your KYC is pending, account will be blocked."},
                          {"start": 3, "end": 6, "text": "Please share the OTP you received."}]
        return "mr", [{"start": 0, "end": 2, "text": "मी उद्या रिपोर्ट पाठवतो."},
                      {"start": 2, "end": 5, "text": "I will send the Nifty levels tomorrow."}]
    fake.name = "fake"
    worker.run(once=True, transcribe=fake)
    assert sorted(seen) == [b"OggS-call", b"OggS-ravi"]                  # decrypted audio reached the model

    spam = client.get(f"/api/recordings/{rid}/insights").json()
    assert spam["status"] == "done" and spam["spam_score"] >= 0.6
    assert any("OTP" in r for r in spam["spam_reasons"]) and any("KYC" in r for r in spam["spam_reasons"])
    ok = client.get(f"/api/recordings/{good}/insights").json()
    assert ok["language"] == "mr" and ok["spam_score"] == 0
    assert "I will send the Nifty levels tomorrow." in ok["actions"]
    note = client.get(f"/api/recordings/{good}/note")                          # the .txt saved beside the recording
    assert note.status_code == 200 and note.headers["content-type"].startswith("text/plain")
    assert "TRANSCRIPT" in note.text and "मी उद्या रिपोर्ट पाठवतो." in note.text
    assert ok["summary"] and ok["engine"].startswith("whisper:fake+extractive")

    # search hits transcripts (English prefix and Marathi), with a snippet
    hits = client.get("/api/recordings?q=nift").json()
    assert [h["id"] for h in hits] == [good] and "[" in hits[0]["snippet"]
    assert [h["id"] for h in client.get("/api/recordings?q=पाठवतो").json()] == [good]
    assert client.get('/api/recordings?q=") OR 1=1 --').status_code == 200   # FTS syntax is neutralised

    # caller book: label + spam mark shows on the list and forces score 1 on reprocess
    client.post("/api/contacts", data={"display": "+91 98765 43210", "label": "Fraud", "spam": "true"})
    row = [h for h in client.get("/api/recordings").json() if h["id"] == rid][0]
    assert row["contact_label"] == "Fraud" and row["contact_spam"] == 1
    assert client.post(f"/api/recordings/{rid}/reprocess").status_code == 202
    worker.run(once=True, transcribe=fake)
    assert client.get(f"/api/recordings/{rid}/insights").json()["spam_score"] == 1.0

    # retention removes transcript + search entry too
    with sqlite3.connect(tmp_path / "recorder.db") as db:
        db.execute("UPDATE recordings SET created_at='2020-01-01T00:00:00+00:00' WHERE id=?", (good,))
    main.store.purge_older_than(7)
    assert client.get("/api/recordings?q=nifty").json() == []
    with sqlite3.connect(tmp_path / "recorder.db") as db:
        assert db.execute("SELECT COUNT(*) FROM insights WHERE id=?", (good,)).fetchone()[0] == 0


def test_llm_summary_used_when_configured(monkeypatch):
    from app import insights
    monkeypatch.setenv("OLLAMA_URL", "http://ollama:11434")
    got = {"summary": "Ravi will send levels.", "summary_local": "रवी लेव्हल्स पाठवेल.", "actions": ["Send Nifty levels"],
           "intent": "business"}
    monkeypatch.setattr(insights, "llm_summary", lambda t, u, m, lang: got)
    out = insights.summarize("some text", "mr")
    assert out["summary_local"] == "रवी लेव्हल्स पाठवेल." and out["engine"] == "ollama:qwen2.5:3b"
    def boom(*a):
        raise TimeoutError("slow")
    monkeypatch.setattr(insights, "llm_summary", boom)
    assert insights.summarize("I will call back tomorrow.")["engine"] == "extractive"


def test_language_choice_en_hi_mr_hinglish():
    from app.insights import label_language, pick_language
    assert pick_language({"en": 0.9, "hi": 0.05}) == "en"
    assert pick_language({"ur": 0.6, "hi": 0.3, "en": 0.05}) == "hi"          # Urdu drift folded into Hindi
    assert pick_language({"ne": 0.5, "mr": 0.4, "hi": 0.1}) == "mr"
    assert pick_language({"en": 0.45, "hi": 0.4, "mr": 0.05}) == "hinglish"
    assert label_language("hi", "Haan main kal payment kar dunga, मीटिंग fix है") == "hinglish"
    assert label_language("en", "haan bhai kya scene hai, kal milte hain theek hai") == "hinglish"
    assert label_language("en", "Please send the report by Monday.") == "en"
    assert label_language("mr", "मी उद्या येतो") == "mr"


def test_screening_rules_and_events(client):
    login(client)
    client.post("/api/contacts", data={"display": "+91 140 1234567", "label": "", "spam": "true"})
    client.post("/api/contacts", data={"display": "Ravi", "label": "Broker", "spam": "false"})
    rules = client.get("/api/screening/rules").json()
    assert rules["block"] == ["+91 140 1234567"] and rules["allow"] == ["Ravi"] and "+91140" in rules["block_prefixes"]
    ev = [{"number": "+911401234567", "action": "reject", "reason": "140-series", "sms_sent": True,
           "at": "2026-12-16T10:00:00Z"}]
    assert client.post("/api/screening/events", json=ev).json() == {"saved": 1}
    assert client.post("/api/screening/events", json=[{**ev[0], "action": "pickup"}]).status_code == 422
    assert client.get("/api/screening/events").json()[0]["sms_sent"] == 1


def test_auto_block_and_multilingual_worker(client, monkeypatch):
    from app import main, worker
    login(client)
    rid = client.post("/api/recordings", files={"audio": ("a.ogg", b"OggS-x", "audio/ogg")},
                      data={"title": "Call", "contact": "+91 99999 11111", "duration_s": "15"}).json()["id"]
    fake = lambda p: ("hi", [{"start": 0, "end": 3, "text": "Sir aapka KYC pending hai, OTP batao warna account blocked."}])
    worker.run(once=True, transcribe=fake)
    ins = client.get(f"/api/recordings/{rid}/insights").json()
    assert ins["language"] == "hinglish" and ins["spam_score"] >= 0.8
    assert "+91 99999 11111" in client.get("/api/screening/rules").json()["block"]     # rejected next time
    assert main.store.contact("+91 99999 11111")["label"] == "Auto-blocked"


class FakeGoogle:
    """Just enough of Google's token + Drive endpoints to exercise the sync path."""
    def __init__(self):
        self.calls, self.files, self.n = [], {}, 0

    def __call__(self, method, url, data=None, headers=None, timeout=60):
        self.calls.append((method, url))
        if "oauth2.googleapis.com/token" in url:
            if b"refresh_token=dead" in (data or b""):
                from app.drive import NeedsReconnect
                raise NeedsReconnect("invalid_grant")
            return {"access_token": "at", "expires_in": 3600, "refresh_token": "rt-1"}
        if method == "GET":
            return {"files": []}
        if method == "PUT":                                   # resumable upload body (the audio)
            self.n += 1
            self.files[f"a{self.n}"] = data
            return {"id": f"a{self.n}"}
        self.n += 1
        fid = url.rsplit("/files/", 1)[-1].split("?")[0] if method == "PATCH" else f"f{self.n}"
        self.files[fid] = (data or b"").decode("utf-8", "replace")
        return {"id": fid}


def test_drive_oauth_and_sync(client, monkeypatch):
    from app import drive, main, worker
    monkeypatch.setenv("GOOGLE_CLIENT_ID", "cid"); monkeypatch.setenv("GOOGLE_CLIENT_SECRET", "cs")
    g = FakeGoogle()
    monkeypatch.setattr(drive, "_http", g)
    monkeypatch.setattr(drive, "_http_location", lambda url, data, headers, timeout=60:
                        g.calls.append(("POST", url)) or "https://www.googleapis.com/upload/x")
    login(client)
    assert client.get("/api/drive").json()["connected"] is False
    loc = client.get("/drive/connect", follow_redirects=False).headers["location"]
    assert loc.startswith(drive.AUTH_URL) and "drive.file" in loc and "code_challenge" in loc
    state = dict(x.split("=", 1) for x in loc.split("?", 1)[1].split("&"))["state"]
    anon = TestClient(main.app)                                      # Google's redirect carries no cookie
    assert "not connected" in anon.get("/drive/callback?state=forged&code=c").text
    assert "Drive connected" in anon.get(f"/drive/callback?state={state}&code=c").text
    assert "already used" in anon.get(f"/drive/callback?state={state}&code=c").text   # one-time state
    assert b"rt-1" not in main.store.kv_get(drive.TOKEN_KEY)                          # encrypted at rest
    assert client.get("/api/drive").json()["connected"] is True

    rid = client.post("/api/recordings", files={"audio": ("a.ogg", b"OggS-d", "audio/ogg")},
                      data={"title": "Broker call", "contact": "Ravi", "call_app": "whatsapp",
                            "started_at": "2026-12-16T10:00:00+00:00"}).json()["id"]
    worker.run(once=True, transcribe=lambda p: ("mr", [{"start": 0, "end": 2, "text": "मी उद्या रिपोर्ट पाठवतो."}]))
    docs = [v for v in g.files.values() if isinstance(v, str) and "TRANSCRIPT" in v]
    assert len(docs) == 1 and "मी उद्या रिपोर्ट पाठवतो." in docs[0] and "Language: Marathi" in docs[0]
    folders = [v for v in g.files.values() if isinstance(v, str) and drive.FOLDER_MIME in v]
    assert [f.split('"name": "')[1].split('"')[0] for f in folders] == ["Call Recorder", "WhatsApp Calls"]
    assert client.get("/api/drive").json()["queue"]["done"] == 1
    assert b"OggS-d" in [v for v in g.files.values() if isinstance(v, bytes)]      # audio, decrypted, in Drive

    # re-sync updates the same Doc instead of making a second one; the Drive copy survives the 7-day purge
    assert client.post("/api/drive/resync").status_code == 202
    client.post(f"/api/recordings/{rid}/reprocess")
    worker.run(once=True, transcribe=lambda p: ("mr", [{"start": 0, "end": 2, "text": "मी उद्या येतो."}]))
    docs = [v for v in g.files.values() if isinstance(v, str) and "TRANSCRIPT" in v]
    assert len(docs) == 1 and any(m == "PATCH" for m, _ in g.calls)
    assert len([v for v in g.files.values() if isinstance(v, bytes)]) == 1          # audio uploaded once only

    # revoked / 7-day testing token: marked for reconnect, queue kept, no crash
    main.store.kv_put(drive.TOKEN_KEY, __import__("app.crypto", fromlist=["x"]).encrypt(
        main.store.key, drive.TOKEN_AAD, b'{"refresh_token": "dead"}'))
    client.post(f"/api/recordings/{rid}/reprocess")
    worker.run(once=True, transcribe=lambda p: ("en", [{"start": 0, "end": 1, "text": "hello"}]))
    st = client.get("/api/drive").json()
    assert st["needs_reconnect"] is True and st["queue"].get("pending") == 1


@pytest.mark.parametrize("headers,ok", [
    ({"sec-fetch-site": "same-origin", "origin": "null"}, True),        # behind Referrer-Policy: no-referrer
    ({"sec-fetch-site": "same-origin"}, True),
    ({"sec-fetch-site": "none"}, True),                                 # user-initiated (typed URL, bookmark)
    ({"sec-fetch-site": "cross-site", "origin": "https://testserver"}, False),
    ({"sec-fetch-site": "same-site", "origin": "https://tradingview.work.gd"}, False),
    ({"origin": "http://testserver"}, True),                            # no Fetch Metadata: Origin fallback
    ({"origin": "null"}, False),
    ({"origin": "https://evil.example"}, False),
    ({}, True),                                                         # non-browser client
])
def test_csrf_guard(client, headers, ok):
    login(client)
    r = client.post("/logout", headers=headers, follow_redirects=False)
    assert (r.status_code != 403) is ok, (headers, r.status_code, r.text)


def test_login_form_post_with_null_origin(client):
    r = client.post("/login", data={"password": "pw-ok"}, follow_redirects=False,
                    headers={"origin": "null", "sec-fetch-site": "same-origin"})
    assert r.status_code == 303 and r.headers["location"] == "/"


def test_drive_client_from_web_page_and_sign_in_continues(client, tmp_path, monkeypatch):
    import hashlib
    from app import drive, main
    monkeypatch.delenv("GOOGLE_CLIENT_ID", raising=False); monkeypatch.delenv("GOOGLE_CLIENT_SECRET", raising=False)
    anon = TestClient(main.app)
    assert anon.get("/drive/connect", follow_redirects=False).headers["location"] == "/login"
    r = anon.post("/login", data={"password": "pw-ok"}, follow_redirects=False)
    assert r.headers["location"] == "/drive/connect"                    # back to Connect after signing in
    assert "one-time setup" in anon.get("/drive/connect").text
    cid = "123456789012-abcdefghijklmnopqrstuvwxyz123456.apps.googleusercontent.com"
    assert anon.post("/api/drive/client", data={"client_id": "nope", "client_secret": "GOCSPX-abcdefghij"}).status_code == 422
    st = anon.post("/api/drive/client", data={"client_id": cid, "client_secret": "GOCSPX-abcdefghij"}).json()
    assert st["configured"] is True and st["connected"] is False
    assert b"GOCSPX" not in main.store.kv_get(drive.CLIENT_KEY)                       # encrypted at rest
    assert cid in anon.get("/drive/connect", follow_redirects=False).headers["location"]
    assert anon.delete("/api/drive/client").json()["configured"] is False                # mistyped: start over
    assert "one-time setup" in anon.get("/drive/connect").text


def test_device_token_cannot_change_google_client(tmp_path, monkeypatch):
    import hashlib
    from app import auth
    monkeypatch.setenv("DATA_DIR", str(tmp_path))
    monkeypatch.setenv("RECORDING_MASTER_KEY", base64.urlsafe_b64encode(secrets.token_bytes(32)).decode())
    monkeypatch.setenv("APP_PASSWORD_HASH", auth.hash_password("pw-ok"))
    monkeypatch.setenv("DEVICE_TOKEN_SHA256", hashlib.sha256(b"tok").hexdigest())
    import app.config, app.main
    importlib.reload(app.config); importlib.reload(app.main)
    c, h = TestClient(app.main.app), {"authorization": "Bearer tok"}
    assert c.get("/api/drive", headers=h).json()["configured"] in (True, False)        # the app can show status
    r = c.post("/api/drive/client", headers=h, data={"client_id": "1234567-abcdefghijklmnopqrstuv.apps.googleusercontent.com",
                                                    "client_secret": "GOCSPX-abcdefghij"})
    assert r.status_code == 403
    assert c.delete("/api/drive/client", headers=h).status_code == 403


def test_video_call_upload_and_fixed_drive_folders(client):
    from app import drive
    login(client)
    r = client.post("/api/recordings", files={"audio": ("v.mp4", b"\x00\x00\x00\x18ftypmp42", "video/mp4")},
                    data={"title": "WhatsApp video call", "call_app": "whatsapp", "folder": "WhatsApp Calls / Video calls"})
    assert r.status_code == 201 and r.json()["folder"] == "WhatsApp Calls / Video calls"
    assert drive.AUDIO_EXT["video/mp4"] == ".mp4"
    path, name = drive.doc_path({**r.json(), "started_at": "2026-12-16T10:00:00+00:00"})
    assert path == ["Call Recorder", "WhatsApp Calls", "Video calls"] and name.startswith("2026-12-16 ")
    # no date folders, even for uploads from older phone builds that still sent "App / yyyy-MM"
    assert drive.call_folder({"folder": "WhatsApp / 2026-12", "call_app": "whatsapp"}) == ["WhatsApp"]
    assert drive.call_folder({"folder": "Unsorted", "call_app": "phone"}) == ["Voice Calls"]
    assert drive.call_folder({"folder": "", "call_app": "whatsapp"}) == ["WhatsApp Calls"]


def test_phone_pairing_without_typing_a_token(client):
    import hashlib
    from app import main
    v = "v" * 50
    c = hashlib.sha256(v.encode()).hexdigest()
    phone = TestClient(main.app)
    assert phone.post("/api/pair/claim", data={"v": v}).status_code == 404               # not approved yet
    r = client.get(f"/pair?c={c}&name=SM-F761B", follow_redirects=False)                  # owner not signed in
    assert r.status_code == 303 and r.headers["location"] == "/login"
    r = login(client)
    assert r.headers["location"] == f"/pair?c={c}&name=SM-F761B"                         # back to the page after sign-in
    assert "Connect SM-F761B?" in client.get(r.headers["location"]).text
    assert "Phone connected" in client.post("/pair", data={"c": c, "name": "SM-F761B"}).text
    tok = phone.post("/api/pair/claim", data={"v": v}).json()["token"]
    assert phone.post("/api/pair/claim", data={"v": v}).status_code == 404               # one-time
    auth = {"Authorization": f"Bearer {tok}"}
    assert phone.get("/api/drive", headers=auth).status_code == 200
    assert phone.get("/api/drive", headers={"Authorization": "Bearer nope"}).status_code == 401
    assert main.store.kv_get("device." + hashlib.sha256(tok.encode()).hexdigest())        # stored hashed only
