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

## AI features (self-hosted, nothing leaves the VM, no paid API)
- **Transcripts**: faster-whisper `small` (int8, CPU) in the `worker` container; auto-detects English / Hindi /
  Marathi per call; tap a transcript line to jump the audio there. Roughly 1-3 min per 10-min call on 3 A1 cores.
- **Summary + action items**: local LLM via Ollama (`qwen2.5:3b` by default). Without it, an offline extractive
  summary and rule-based to-dos ("I will send…", "उद्या…", "by Friday") are used.
- **Caller labels + spam**: your own caller book (label, spam mark, note per name/number) plus spam signals from the
  transcript (OTP/KYC/loan/lottery/remote-access/"digital arrest"/guaranteed-returns phrases, unknown short calls).
  No third-party caller database: labels are yours.
- **Search across calls**: SQLite FTS5 over titles, contacts, transcripts and summaries, prefix matching, snippets.
- Transcripts, summaries and search entries are deleted with the recording (7-day retention). They are stored as
  plain text inside the data volume (needed for search); audio stays AES-GCM encrypted.

## Why not automatic WhatsApp capture
Android 10+ gives every other app silence while a VoIP app holds the mic (`VOICE_COMMUNICATION`), Play has banned
Accessibility-based call recording since May 2022, and iOS forbids it. See docs/DEPLOY.md for the roadmap.

## Layout
```
server/app      FastAPI app, crypto, store, PWA (static/)
server/tests    pytest: auth, lockout, CSRF, encryption at rest, tamper detection
deploy/         compose (joins external network `edge`), Caddy site snippet, .env.example
```
