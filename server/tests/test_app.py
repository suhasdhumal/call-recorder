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
