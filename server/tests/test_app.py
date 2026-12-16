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
