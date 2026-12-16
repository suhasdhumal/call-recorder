"""Envelope encryption: each recording gets its own AES-256-GCM data key, wrapped by the master key.

File layout: b"CR1" | 12B wrap nonce | 48B wrapped data key | 12B data nonce | ciphertext+tag
The recording id is bound as associated data, so a file can't be swapped under another id.
"""
import secrets

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAGIC = b"CR1"


def encrypt(master_key: bytes, rec_id: str, plaintext: bytes) -> bytes:
    dkey = AESGCM.generate_key(bit_length=256)
    wn, dn = secrets.token_bytes(12), secrets.token_bytes(12)
    aad = rec_id.encode()
    wrapped = AESGCM(master_key).encrypt(wn, dkey, aad)
    return MAGIC + wn + wrapped + dn + AESGCM(dkey).encrypt(dn, plaintext, aad)


def decrypt(master_key: bytes, rec_id: str, blob: bytes) -> bytes:
    if blob[:3] != MAGIC:
        raise ValueError("not a recording file")
    aad = rec_id.encode()
    wn, wrapped, dn, ct = blob[3:15], blob[15:63], blob[63:75], blob[75:]
    dkey = AESGCM(master_key).decrypt(wn, wrapped, aad)
    return AESGCM(dkey).decrypt(dn, ct, aad)
