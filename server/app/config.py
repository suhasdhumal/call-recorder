"""Settings from the environment (deploy/.env on the VM). Nothing secret has a default."""
import base64
import os
from dataclasses import dataclass, field
from pathlib import Path


def _b64key(name: str) -> bytes:
    raw = os.environ.get(name, "")
    if not raw:
        return b""
    key = base64.urlsafe_b64decode(raw + "=" * (-len(raw) % 4))
    if len(key) != 32:
        raise RuntimeError(f"{name} must be 32 bytes, urlsafe-base64")
    return key


@dataclass(frozen=True)
class Settings:
    data_dir: Path = field(default_factory=lambda: Path(os.environ.get("DATA_DIR", "/data")))
    # scrypt hash from `python -m app.auth hash`, never the plain password.
    password_hash: str = field(default_factory=lambda: os.environ.get("APP_PASSWORD_HASH", ""))
    session_secret: str = field(default_factory=lambda: os.environ.get("SESSION_SECRET", ""))
    # Master key wraps a fresh per-recording data key (envelope encryption). Back it up off the VM.
    master_key: bytes = field(default_factory=lambda: _b64key("RECORDING_MASTER_KEY"))
    # SHA-256 hex of each phone app token, comma separated (python -m app.auth token prints a new pair).
    device_token_hashes: tuple = field(default_factory=lambda: tuple(
        h.strip().lower() for h in os.environ.get("DEVICE_TOKEN_SHA256", "").split(",") if h.strip()))
    max_upload_mb: int = field(default_factory=lambda: int(os.environ.get("MAX_UPLOAD_MB", "200")))
    retention_days: int = field(default_factory=lambda: int(os.environ.get("RETENTION_DAYS", "7")))  # 0 = keep forever
    cookie_secure: bool = field(default_factory=lambda: os.environ.get("COOKIE_SECURE", "1") == "1")


settings = Settings()
