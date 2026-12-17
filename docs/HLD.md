# HLD: Call Recorder

## 1. Context
```mermaid
flowchart LR
  subgraph Phone["Galaxy Z Flip7 FE (Android 17)"]
    SD[Samsung Phone app\nauto-record SIM calls] -->|Recordings/Call| IMP[SimCalls importer]
    WA[WhatsApp] -->|call notification| CW[CallWatcher\nNotificationListener]
    CW --> RS[RecorderService\nAccessibility + REC pill]
    RS -->|tap pill| SC[ScreenCaptureFgs\nMediaProjection]
    RS & SC --> MUX[Mux → MP4]
    IMP & RS & MUX --> FS[(Documents/Call Recorder\nVoice Calls / WhatsApp Calls)]
    FS --> UP[UploadWorker]
    NW[NoteWorker] -->|.txt beside file| FS
    CS[AssistantScreeningService\nCallScreening role] --> SL[ScreeningLog]
    UPD[Updater] -->|PackageInstaller| Phone
  end
  subgraph VM["OCI A1 VM (Docker Compose, read-only containers)"]
    CAD[Caddy TLS] --> API[FastAPI vault]
    API --> DB[(SQLite + FTS5)]
    API --> BL[(AES-GCM blobs)]
    WK[worker: faster-whisper + Ollama] --> DB
    WK --> DRV[Drive sync]
  end
  UP -->|Bearer device token| CAD
  NW -->|GET /note| CAD
  SL -->|/api/screening| CAD
  DRV -->|drive.file OAuth| GD[(Google Drive\nCall Recorder/…)]
  GH[GitHub Actions\nCI + signed releases] -->|releases/latest| UPD
  GH -->|promote main→release| VM
```

## 2. Components
| Component | Responsibility | Tech |
|---|---|---|
| Android app | Detect, capture or import, store, upload, screen spam, show status, self-update | Kotlin, views in code, Material 3, WorkManager, OkHttp, MediaRecorder, MediaMuxer, MediaProjection |
| Vault API | Owner auth (password plus session), device auth (hashed tokens), encrypted storage, search, screening rules, pairing, Drive OAuth | FastAPI, SQLite (FTS5), AES-256-GCM envelope |
| Worker | Transcribe, detect language, summarise, extract actions and intent, score spam, auto-block, sync to Drive | faster-whisper (CPU), Ollama qwen2.5, a stdlib urllib Drive client |
| Edge | TLS, request size limit (210 MB), single origin | Caddy (shared with the trader app via the `edge` network) |
| CI/CD | Tests, SAST (bandit), SCA (pip-audit), secrets (gitleaks), image scan (Trivy), APK build, lint, release | GitHub Actions. The VM pulls the `release` branch every 2 min, with rollback. |

## 3. Key flows
1. **SIM call.** Samsung writes the file to `Recordings/Call`. A content trigger fires `ImportWorker`, which copies the file to `Voice Calls/` and queues it. `UploadWorker` sends it to the vault and gets back an id. The worker transcribes and summarises. `NoteWorker` writes `<name>.txt`, and the Drive copy follows.
2. **WhatsApp voice.** The notification goes from ongoing to `RecorderService.start` (pill, then mic, then FGS). The notification is removed, which calls `stop`. The file is saved to `WhatsApp Calls/Voice calls`, then follows flow 1.
3. **WhatsApp video.** Same as flow 2, plus: tapping the pill opens `VideoConsentActivity`, which starts `ScreenCaptureFgs` (H.264 at 540p). At call end, `Mux` combines video with the mic audio into an MP4 in `Video calls`. If the MP4 is over 190 MB, the upload sends the audio copy instead.
4. **Spam.** An unknown number hits `CallScreeningService`. Rules come from the vault (block list, auto-blocked numbers, 140-series, international). The call is rejected or silenced, plus an optional SMS. The event is logged to the vault.
5. **Pairing.** The app keeps a verifier and opens `/pair?c=sha256(v)`. The owner signs in and confirms. The app claims and receives its device token (the server stores only the hash).
6. **Update.** `UpdateWorker` reads `releases/latest`, downloads the APK, and verifies the package, version and signing cert. PackageInstaller installs it, silently on Android 12+ once allowed. `MY_PACKAGE_REPLACED` re-arms the workers.

## 4. Deployment
- VM: Ubuntu 24.04, ARM A1. Docker Compose project `call-recorder` with `recorder` (API), `worker`, and an optional `ollama` profile. The trader stack's Caddy fronts `callrecorder.work.gd`.
- Config: `deploy/.env`, holding the master key, password hash, Google client (or pasted on the web page and stored encrypted), and model sizes.
- Phone: sideloaded, signed with the release key (cert SHA-256 `2D:36:52:DC…`). The first install is via adb, OTA after that.

## 5. Build flavours
One repository produces two builds, chosen by the owner on 2026-12-17:
- `full`: sideload, GitHub releases, OTA.
- `play`: Google Play, which drops Accessibility, SMS and self-update.

```
android/
  app/src/main/        shared: Storage, Layout, SimCalls, Screening, Upload/Note workers, Pairing, ScreenCapture, UI
  app/src/full/        RecorderService (a11y), SMS reply, Updater, manifest entries for those
  app/src/play/        no-op stubs (FeatureFlags.a11y = false …), Play-only manifest overrides
```
`BuildConfig.FLAVOR` plus a `Features` object gate the UI, so the Play build never shows a feature it can't ship. Later phases split the code into `core/`, `domain/`, `data/` and `feature/*` Gradle modules (see GAP-ANALYSIS).

## 6. Quality attributes
- **Availability.** The phone keeps everything locally and retries uploads, so a VM outage loses nothing.
- **Cost.** Always Free tier only. No paid APIs.
- **Privacy.** Everything is first-party (owner's VM and owner's Drive with the `drive.file` scope). 7-day retention on the phone and the vault.
