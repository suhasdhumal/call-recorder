# PRD: Call Recorder (AI call recorder and conversation intelligence)

Owner: Suhas · Status: living document · Last updated: 2026-12-17
Related documents: [HLD](HLD.md) · [LLD](LLD.md) · [SECURITY](SECURITY.md) · [TEST_PLAN](TEST_PLAN.md) · [GAP-ANALYSIS](GAP-ANALYSIS.md)

## 1. Vision
The app is a personal, owner-only call recorder. It runs on a Samsung Galaxy Z Flip7 FE (One UI 9, Android 17, Indian firmware), with a self-hosted vault on an OCI Always Free VM. For each call it does the following:

**capture or import → transcribe (en / hi / mr / Hinglish) → summarise → action items → screen spam → back up to Google Drive**

The audio is kept for 7 days. Notes are kept in Drive.

We do not assume that every call on every Android phone can be recorded. Every requirement below is graded against what Android actually allows (§3).

## 2. Users and goals
| User | Goal |
|---|---|
| Owner (single user) | Every SIM and WhatsApp call recorded where possible, findable by contact, words or date, and summarised in English plus the call's own language. Spam handled without having to pick up. Zero maintenance: no adb, no tokens, no VM edits. |
| Other party | Is told about the recording (consent, §8). Their data is deleted after the retention period. |

## 3. Feasibility (Phase 0, validated on the Flip7 FE)
| Scenario | Android reality | Our approach | Status |
|---|---|---|---|
| Both sides of a SIM call | `CAPTURE_AUDIO_OUTPUT` / `VOICE_CALL` source is limited to privileged system apps. Being the default dialer does not grant it. | **Import the Samsung Phone app's own recordings** (it records both sides from the modem on Indian firmware) into `Voice Calls/` | Built (PR 3, 8) |
| WhatsApp voice call | VoIP audio is not capturable. A non-system mic gets silence while WhatsApp holds `VOICE_COMMUNICATION`. | Accessibility service plus an on-screen REC pill (the concurrent-capture policy then shares the mic). Far side is acoustic only, so use speaker. **Banned on Google Play.** | Built (PR 7). Device test pending. |
| WhatsApp video call | Picture is available via MediaProjection, with a system consent prompt every time on Android 14+. Playback capture cannot hear VoIP. | Tap REC pill, then **Start**. The screen MP4 is muxed with the mic take. | Built (PR 8). Device test pending. |
| One UI 9.5 "Record calls in other apps" | Samsung's native recording of WhatsApp calls (reported, not yet on this phone) | Import it like SIM calls once available. This replaces the Accessibility method. | Planned |
| Bluetooth headset calls | The mic is the headset's, so the far side is near-silent | Documented limitation | n/a |
| Telegram / Teams / Meet | Same as WhatsApp | Web recorder (PWA, speaker plus 2nd device) or a manual import | Partial |
| Silent background auto-recording of SIM calls by our own code | Mic FGS from the background is restricted on Android 14+, and the far side is not reachable anyway | Not attempted. The OEM recorder does it. | Won't do |
| Answer spam calls with an AI voice | No API lets an app speak into a SIM call | Screening (reject, silence, SMS). The AI voice needs carrier forwarding to a paid cloud number (deferred, owner's choice). | Screening built |
| Import existing recordings | Fully supported | Samsung auto-import, web import | Built |

## 4. MVP functional requirements
Status key: ✅ built · 🟡 partial · ⬜ gap. Approach references point to the [LLD](LLD.md).

| ID | Requirement | Approach | Status |
|---|---|---|---|
| F1 | Incoming call detection | SIM calls: Samsung recorder plus a MediaStore content trigger. WhatsApp: call notification (ringing then ongoing then removed). Spam: `CallScreeningService` (non-contacts only). | ✅ |
| F2 | Outgoing call detection | WhatsApp: ongoing notification without a prior ringing state. SIM calls: covered by Samsung auto-record. | ✅ |
| F3 | Recording (auto plus manual), where supported and consented | Auto: SIM import, WhatsApp mic. Manual: video tap, PWA recorder, 10 s test. | ✅ |
| F4 | Start/stop lifecycle and visible status | REC pill overlay, `RecordingFgs` notification, silence detection warning | ✅ |
| F5 | Automatic, secure saving | MediaStore `Documents/Call Recorder/<fixed folder>`. Vault AES-GCM envelope. | 🟡 phone copy is not encrypted (owner chose folders visible in My Files, see SECURITY §4) |
| F6 | Recording history: caller, date, time, duration, size | Vault web list (caller, date, duration, summary, spam). The phone app has no list screen. | 🟡 |
| F7 | Playback: play, pause, seek, speed | Vault web `<audio>`/`<video>` (play, seek, speed via the browser menu). No native player. | 🟡 |
| F8 | Search and filters | Vault FTS5 over title, contact, transcript and summary, plus folders | ✅ (web) |
| F9 | Export and share | Files sit in My Files and Drive, so the system share sheet works there. No in-app share button. | 🟡 |
| F10 | Delete, single and bulk | Vault single delete. Phone: 7-day auto purge. No bulk UI. | 🟡 |
| F11 | Settings: quality, storage, preferences, retention | Mic source, incoming-only, screening rules. Retention fixed at 7 days. No quality setting. | 🟡 |
| F12 | Notifications: recording, done, failure | Recording (low), warnings (silent channel), update ready | ✅ |
| F13 | Transcript next to each recording | `<name>.txt` written by `NoteWorker` | ✅ |
| F14 | Fixed folders, no dates (owner) | Voice Calls · WhatsApp Calls/Voice calls · WhatsApp Calls/Video calls (phone, vault and Drive) | ✅ |
| F15 | Zero-touch connection (owner) | Sign in once in the browser (pairing). No token fields. | ✅ PR 9 |
| F16 | OTA updates (owner) | GitHub releases, verified, installed with PackageInstaller (silent on Android 12+ once allowed) | ✅ PR 9 (sideload build only) |

## 5. AI features
| ID | Feature | Approach | Status |
|---|---|---|---|
| A1 | Transcription | faster-whisper (CPU, int8) on the VM | ✅ |
| A2 | Multilingual: en, hi, mr, Hinglish | Language detection restricted to en/hi/mr, plus a Hinglish heuristic and prompt | ✅ |
| A3 | Summary, plus a summary in the call's language | Ollama qwen2.5 (local), with an extractive fallback | ✅ |
| A4 | Action items, caller intent | Same LLM call (JSON) | ✅ |
| A5 | Spam scoring and auto-block | Rules plus LLM intent. Auto-block at score ≥ 0.8, synced to the phone. | ✅ |
| A6 | Follow-up email draft | LLM prompt over summary and actions | ⬜ |
| A7 | Speaker diarisation | pyannote is too heavy for 1 OCPU. Use a light option (energy/turn heuristic or whisperX on a bigger VM). | ⬜ |
| A8 | Semantic search | Embeddings (small multilingual model) plus sqlite-vec | ⬜ |
| A9 | Cloud backup | Google Drive (`drive.file`): audio/video plus a Google Doc per call | ✅ |

No paid APIs without the owner's approval. Local models are the default.

## 6. UI requirements
| Spec screen | Current | Target |
|---|---|---|
| Splash | Android 12+ system splash with the icon | Keep (SplashScreen API, themed) |
| Onboarding: permissions, privacy, consent, compatibility | Setup tab "One-time setup" checklist | A dedicated first-run flow with a compatibility check (OEM recorder present, One UI version, Accessibility allowed) |
| Home dashboard: status, recent calls, storage | Home tab: status pill, counts | Add recent calls (from a local index) and storage used |
| Recording details: player, metadata, rename, share, delete | Web vault only | Native screen (Media3 player, speed, share, delete, transcript) |
| Settings: rules, quality, security, retention | Setup and Assistant tabs | A Settings screen with retention, quality and app lock |

Theme: dark, from the shield/waveform icon. Light, dark and system modes are supported. TalkBack labels and scalable text are required.

## 7. Non-functional requirements
| NFR | Target | How it's measured |
|---|---|---|
| Cold start | < 3 s | Macrobenchmark on the Flip7 FE |
| Crash-free sessions | ≥ 99.5 % | Local crash log (no third-party SDK), uploaded to the vault |
| Recording reliability | ≥ 99 % on supported paths (SIM import, WhatsApp voice with pill) | Test plan device runs |
| Data integrity | No loss of a finalised recording | Write is pending, then publish. Queue survives reboot. |
| Offline | Recording, import and local files work offline. Upload is deferred. | ✅ |
| Battery | No polling. Content triggers and notification callbacks only. | Battery historian |
| Storage | Low-storage warning below 500 MB. 7-day purge. | ⬜ warning |

## 8. Privacy, consent and legal
- India: recording a call you are party to is generally permitted. The DPDP Act 2023 applies to the other party's personal data, so purpose limitation and retention apply. The app shows a consent reminder and keeps audio for 7 days only.
- There is a visible indicator while recording (the REC pill plus a notification). There is no hidden recording mode.
- Uploads go only to the owner's own vault and the owner's own Drive. No third-party processors.

## 9. Distribution: two builds from one codebase (owner's decision, 2026-12-17)
Google Play bans three things the full app uses:
1. Accessibility used for remote call audio.
2. `SEND_SMS` outside default SMS apps.
3. `REQUEST_INSTALL_PACKAGES` used for self-updates.

So there are two Gradle product flavours:

| Capability | `full` (sideload, GitHub releases) | `play` (Google Play) |
|---|---|---|
| SIM calls: Samsung recorder import | ✅ | ✅ |
| WhatsApp voice via Accessibility mic | ✅ | ❌ removed (policy) |
| WhatsApp video via screen capture (user taps Start) | ✅ | ✅ (MediaProjection is allowed; it needs the user's consent each time). The audio comes from the mic **only while the app is in the foreground**. |
| Call screening (reject/silence) | ✅ | ✅ (needs Call Screening role) |
| SMS auto-reply to rejected callers | ✅ | ❌ (SMS policy) |
| OTA self-update | ✅ | ❌ (Play updates the app) |
| In-app recorder (meetings, speakerphone, VoIP-in-app) | ✅ | ✅ |
| AI pipeline, vault, Drive, pairing | ✅ | ✅ |

Gating is done at compile time: flavour-specific manifests and source sets. The `play` manifest does not contain the Accessibility service, SEND_SMS or REQUEST_INSTALL_PACKAGES at all, so Play's static review passes. Shared code lives in `core`, `domain` and `data` modules (see [GAP-ANALYSIS](GAP-ANALYSIS.md)).

## 10. Out of scope
- Rooted/Magisk capture (it breaks the owner's trading apps).
- An AI voice answering SIM calls (deferred, needs a paid number).
- iOS.
