# LLD: Call Recorder

## 1. Android app (package `gd.work.callrecorder`)
| Class | Kind | Key behaviour |
|---|---|---|
| `CallWatcher` | NotificationListenerService | Tracks WhatsApp/W4B call notifications. A notification with an Answer action is ringing, and its key is remembered as incoming. An ongoing (chronometer or ONGOING) notification calls `start`. Removal calls `stop`. Video is detected from the text (`video`, `वीडियो`, `व्हिडिओ`), never from the contact title. |
| `RecorderService` | AccessibilityService (`full`) | Shows the REC overlay *before* opening the mic (the concurrent-capture "UI on top" rule). Tries sources in this order: chosen → VOICE_RECOGNITION → MIC → VOICE_COMMUNICATION → CAMCORDER. Calls `setPrivacySensitive(false)`. Samples a 1 s peak, and warns if the peak stays below 200. Tapping the pill opens `VideoConsentActivity`. |
| `RecordingFgs` | FGS microphone/specialUse | Keeps the process alive during a call. The stop is deferred if `onStartCommand` hasn't run yet. |
| `VideoConsentActivity` / `ScreenCaptureFgs` | Activity + FGS mediaProjection | Consent, then `getMediaProjection` *after* `startForeground`, `registerCallback` *before* `createVirtualDisplay`. Records H.264 at a 540 px short side, multiples of 16, 24 fps, 1.2 Mbps. |
| `Mux` | object | MediaExtractor ×2 → MediaMuxer. Audio samples are shifted by `videoStart − audioStart`, and negatives are dropped. |
| `Layout` | pure object | Fixed folders and file names (unit-tested). |
| `Storage` | object | MediaStore `Files` inserts with `IS_PENDING` → publish. Owns the queue (`filesDir/queue/*.json`), the fallback audio, the purge, `ensureFolders`, and `migrateLegacy`. |
| `SimCalls` | object | Finds `Recordings/Call/` and `Call/` since `lastImportedAt` (seconds), copies into `Voice Calls`, and parses the contact from the Samsung name. |
| `AssistantScreeningService` / `SpamRules` | CallScreeningService + pure rules | Allow list > block list > 140-series > international > unknown action |
| `Pairing` | object | 36 random bytes → verifier (base64url). The challenge is hex SHA-256 and goes to `/pair`. `claim()` POSTs the verifier. |
| `Updater` / `UpdateWorker` / `InstallResultReceiver` | `full` only | GitHub `releases/latest`, then a tag → versionCode check, download, verify (package, version > installed, signer ∩ installed signer ≠ ∅), and a PackageInstaller session with `USER_ACTION_NOT_REQUIRED`. |
| `Workers` | WorkManager | See the table below |

### WorkManager jobs
| Name | Type | Trigger | Does |
|---|---|---|---|
| `cleanup` / `cleanup-now` | periodic 6 h / once | — | ensureFolders, one-time migrate, purge >7 d, Samsung purge offer (max 1/day) |
| `upload` / `upload-now` | periodic 1 h / once | network | finish pairing, then upload the queue and register notes |
| `sim-watch` | once | content URI (audio) | import, then re-arm |
| `sim-import` | periodic 1 h | — | import (backstop) |
| `screening` | periodic 6 h | network | pull rules, push events |
| `notes` | once, linear backoff 10 min | network | fetch `.txt` for uploaded calls (gives up after 2 days) |
| `update` / `update-now` | periodic 6 h / on app open (≥1 h) | network | OTA |

### Files
`Documents/Call Recorder/{Voice Calls | WhatsApp Calls/Voice calls | WhatsApp Calls/Video calls | Test}/yyyy-MM-dd HH-mm-ss {In|Out} <contact>[ (Business)].{m4a|mp4}` with `<same>.txt` beside it.

## 2. Vault API
| Method + path | Auth | Purpose |
|---|---|---|
| `POST /login` | password (PBKDF2), lockout 5/15 min | session; continues to `/drive/connect` or `/pair?…` |
| `POST /api/recordings` | owner or device | multipart upload (audio/* or video/mp4, ≤ MAX_UPLOAD_MB) → `{id, folder…}` |
| `GET /api/recordings` | owner/device | list or search (FTS5) |
| `GET /api/recordings/{id}/audio` | owner/device | decrypted media |
| `GET /api/recordings/{id}/insights` | owner/device | JSON insights |
| `GET /api/recordings/{id}/note` | owner/device | text/plain note. 409 pending, 410 failed. |
| `POST /api/recordings/{id}/reprocess`, `DELETE /api/recordings/{id}` | owner/device | — |
| `GET/POST /api/contacts` | owner/device | caller book, spam marks |
| `GET /api/screening/rules`, `POST/GET /api/screening/events` | owner/device | spam sync |
| `GET /pair`, `POST /pair` | owner session | confirm phone (CSRF: Sec-Fetch-Site) |
| `POST /api/pair/claim` | verifier | one-time → device token (stored as `kv device.<sha256>`) |
| `GET /api/drive`, `/drive/connect`, `/drive/callback`, `POST/DELETE /api/drive/client`, `/api/drive/disconnect`, `/api/drive/resync` | owner (client changes: session only) | Google Drive |

### Data model (SQLite)
- `recordings(id, title, contact, source, call_app, duration_s, consent, device, started_at, folder, mime, size, created_at, …)`: blob encrypted on disk.
- `insights(id, status, language, transcript, segments, summary, summary_local, actions, intent, spam_score, spam_reasons, engine, error, attempts, …)`
- `rec_fts` (FTS5), `contacts`, `screened_calls`, `drive_sync(id, status, file_id, audio_file_id, …)`, `kv(k, v, expires)`. The `kv` table holds the Drive token and client (encrypted), the OAuth state, the folder cache, pairing challenges (15 min), and device token hashes.

### Proposed on-device index (Room, Phase 1)
This maps the spec's schema onto what exists. Media stays in MediaStore. Room holds the metadata, so the phone gets history, search and playback without the vault.

| Field | Source |
|---|---|
| recording_id (UUID) | new |
| phone_number, contact_name | notification title, Samsung file name, screening |
| call_type (IN/OUT/UNKNOWN), call_app, is_video | CallWatcher / SimCalls |
| start, end, duration, file_uri, file_size, mime | Storage |
| status (RECORDING, SAVED, UPLOADED, TRANSCRIBED, FAILED), consent_status | workers |
| vault_id, transcript_path, summary (cached) | UploadWorker / NoteWorker |
| is_favorite, is_encrypted, created_at, updated_at | UI |

## 3. Worker pipeline (VM)
`claim pending` → decrypt to tmpfs → `detect()` (whisper over en/hi/mr, with Hinglish when en ≥ 0.2 and hi ≥ 0.2) → transcribe (beam 2, int8) → `summarize()` (Ollama JSON, with an extractive fallback) → spam signals plus intent → save → `auto_block` → `drive.sync_pending`.
