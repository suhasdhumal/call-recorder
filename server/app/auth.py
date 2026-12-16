"""Single-owner password sign-in (scrypt) with a lockout. Passkeys can be ported from the trader app later."""
import base64
import getpass
import hashlib
import hmac
import secrets
import sys
import time

N, R, P = 2**15, 8, 1


def hash_password(pw: str) -> str:
    salt = secrets.token_bytes(16)
    dk = hashlib.scrypt(pw.encode(), salt=salt, n=N, r=R, p=P, maxmem=64 * 1024 * 1024, dklen=32)
    return "scrypt$" + base64.b64encode(salt).decode() + "$" + base64.b64encode(dk).decode()


def verify_password(pw: str, stored: str) -> bool:
    try:
        algo, salt_b64, dk_b64 = stored.split("$")
        if algo != "scrypt":
            return False
        dk = hashlib.scrypt(pw.encode(), salt=base64.b64decode(salt_b64), n=N, r=R, p=P,
                            maxmem=64 * 1024 * 1024, dklen=32)
        return hmac.compare_digest(dk, base64.b64decode(dk_b64))
    except (ValueError, TypeError):
        return False


class Lockout:
    """5 failures per IP in 15 minutes -> refuse for the rest of the window."""

    def __init__(self, limit: int = 5, window: int = 900):
        self.limit, self.window, self.fails = limit, window, {}

    def blocked(self, ip: str) -> bool:
        now = time.time()
        recent = [t for t in self.fails.get(ip, []) if now - t < self.window]
        self.fails[ip] = recent
        return len(recent) >= self.limit

    def fail(self, ip: str) -> None:
        self.fails.setdefault(ip, []).append(time.time())

    def clear(self, ip: str) -> None:
        self.fails.pop(ip, None)


def token_ok(header: str, hashes: tuple) -> bool:
    """`Authorization: Bearer <token>` from the Android app; only SHA-256 hashes live on the server."""
    if not header.startswith("Bearer ") or not hashes:
        return False
    digest = hashlib.sha256(header[7:].strip().encode()).hexdigest()
    return any(hmac.compare_digest(digest, h) for h in hashes)


if __name__ == "__main__" and sys.argv[1:] == ["hash"]:
    print(hash_password(getpass.getpass("New password: ")))
elif __name__ == "__main__" and sys.argv[1:] == ["token"]:
    tok = secrets.token_urlsafe(32)
    print("Phone app token (enter once in the app):", tok)
    print("Add to DEVICE_TOKEN_SHA256 in deploy/.env:  ", hashlib.sha256(tok.encode()).hexdigest())
