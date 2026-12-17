# Gap analysis and roadmap

Baseline: main after PR 9 (2026-12-17). Spec: the owner's PRD (Kotlin, Compose, Clean/MVVM, Room, Hilt, Media3, Keystore, Play release).

## 1. Built vs spec
| Area | Spec asks | Today | Gap |
|---|---|---|---|
| Feasibility | Validate before building | Done on device: OEM import ✅, WhatsApp mic (pill fix pending test), video via MediaProjection | Record the M4/M5 results |
| Detection (in/out) | Call-state monitor | WhatsApp notifications. SIM via OEM files. Screening role. | `READ_PHONE_STATE` not needed. Call log intentionally not used (Play-restricted). |
| Recording engine | AudioRecord/MediaRecorder, FGS | MediaRecorder AAC 44.1 kHz mono 64 kbps. FGS. Mux. | Quality setting (32/64/128 kbps). WAV option. |
| Storage | App-specific, encrypted, Room | MediaStore visible folders (owner's choice). Vault encrypted. No Room. | Room index. Optional Private mode (Keystore AES-GCM). |
| UI | Splash, onboarding, dashboard, details, settings (Compose) | 4 tabs built with Views in code. History, playback and search live in the web vault. | Compose rewrite with 5 screens and a native player (Media3: speed, seek). Share, rename, favourite, bulk delete. |
| Settings | Quality, retention, security | Mic source, screening. Retention fixed at 7 d. | Retention picker, quality, app lock |
| Notifications | Status, done, failure | Recording, silent warnings, update ready | "Saved and transcribed" notice (silent) |
| Security | Biometric/PIN, Keystore, no PII logs, consent | Server side strong. Pairing. Signed OTA. | Biometric lock, revocation UI, consent record, log audit |
| AI | Transcribe, multilingual, summary, actions, email, diarisation, semantic search, backup | Transcribe ✅ en/hi/mr/Hinglish ✅ summary + local ✅ actions ✅ intent/spam ✅ Drive ✅ | Email drafts, diarisation, semantic search |
| Architecture | Clean + MVVM + Hilt, multi-module | Single module, service-oriented objects | Modularise when moving to Compose (Phase 1) |
| Distribution | Play release | Sideload, GitHub releases, OTA | `play` flavour plus store assets, privacy policy, Data Safety |
| Docs | PRD, HLD, LLD, SECURITY, TEST_PLAN | ✅ this set | Keep updated per PR |

## 2. Spec items we deliberately do differently
1. **"No automatic third-party uploads."** Uploads go only to the owner's own vault and own Drive. Those are first-party, so they stay automatic.
2. **"App-specific storage."** The owner asked for visible folders in My Files. Private mode becomes an opt-in.
3. **Pyannote diarisation.** It is too heavy for the 1-OCPU Always Free VM. Use a lighter method, or run it only when the VM has 4 OCPU.
4. **Hosted LLMs (OpenAI, Gemini, Claude).** Local Ollama is the default. A paid API only with the owner's approval.

## 3. Roadmap (two flavours: `full` sideload, `play` store)
| Phase | Scope | Exit criteria |
|---|---|---|
| **0: Feasibility** (now) | Device runs of M3–M6 on the Flip7 FE. Confirm the WhatsApp pill fix and video mux. | Results logged. Supported-paths list frozen. |
| **1: Core MVP on device** | Gradle flavours `full`/`play` with source-set gating. Room index. Compose UI: splash, onboarding (with compatibility check), dashboard (recent calls, storage), recording details (Media3 player, speed, share, rename, delete, transcript), settings (retention, quality). Bulk delete, favourites, search on device. | Play build compiles without the a11y/SMS/installer manifest entries. M1–M12 pass. |
| **2: Production readiness** | Biometric/PIN lock. Optional Private mode (Keystore AES-GCM). Device revocation in the web vault. Consent record and announce option. Low-storage alerts. Crash log. Robolectric/instrumented tests. | Security gaps in SECURITY §4 closed. 7-day soak crash-free ≥ 99.5 %. |
| **3: AI+** | Follow-up email drafts. Light diarisation (speaker turns). Semantic search (multilingual embeddings + sqlite-vec). Per-call "ask a question". | Quality spot-check on 20 real calls (en/hi/mr/Hinglish) |
| **4: Play release** (`play` flavour) | AAB, store listing (512 icon, 1024×500 graphic, screenshots), privacy policy page on the vault domain, Data Safety, FGS declarations (microphone, mediaProjection), content rating, internal → closed testing. | Approved on internal testing track |
| **5: Later** | AI voice for spam via a forwarding number (paid, needs approval). One UI 9.5 "record calls in other apps" import replaces the a11y path. | — |

Already done ahead of phase: AI transcription and summaries, Drive backup, spam screening, OTA, pairing.
