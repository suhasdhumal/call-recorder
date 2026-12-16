# Call Recorder

Owner-only call recording vault for phone and tablet (installable PWA), hosted next to Experiential Trader on the
same OCI Always Free Ampere VM, behind the same Caddy.

## What it does
- **Record** on phone or tablet with the mic (Opus 32 kbps ≈ 14 MB/hour). WhatsApp/VoIP: call on speaker, or the
  tablet records beside the phone. Echo cancellation is off so the far side isn't cancelled out.
- **Never lose a take**: every recording sits in IndexedDB until the server confirms it (offline, tab closed).
- **Import** recordings the phone's own dialer made (m4a / amr / ogg / mp3 / wav).
- **7-day retention, both places**: the phone/tablet keeps each recording in app storage for 7 days (play, save
  file, remove) and then deletes it; the vault deletes its copy 7 days after upload (hourly sweep, `RETENTION_DAYS`).
- **Folders**: created on the fly (auto `WhatsApp / 2026-12`, or any name incl. Marathi), filter and move in the vault.
- **Vault**: AES-256-GCM per recording with a wrapped data key (envelope), recording id bound as AAD; SQLite metadata;
  search, play, delete.
- **Consent**: a checkbox per call; recordings without it are flagged in the list.

## Why not automatic WhatsApp capture
Android 10+ gives every other app silence while a VoIP app holds the mic (`VOICE_COMMUNICATION`), Play has banned
Accessibility-based call recording since May 2022, and iOS forbids it. See docs/DEPLOY.md for the roadmap.

## Layout
```
server/app      FastAPI app, crypto, store, PWA (static/)
server/tests    pytest: auth, lockout, CSRF, encryption at rest, tamper detection
deploy/         compose (joins external network `edge`), Caddy site snippet, .env.example
```
