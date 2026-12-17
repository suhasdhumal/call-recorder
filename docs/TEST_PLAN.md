# TEST PLAN: Call Recorder

## 1. Automated (CI gates; every PR, all must pass)
| Layer | Suite | Covers |
|---|---|---|
| Server unit/API | `server/tests` (pytest, 28) | Auth and lockout, CSRF, encrypted round-trip, uploads incl. video/mp4, FTS search, languages (en/hi/mr/Hinglish), spam and auto-block, screening sync, Drive OAuth/sync/fixed folders, notes endpoint, pairing |
| Server security | bandit, pip-audit, gitleaks, Trivy | SAST, SCA, secrets, image CVEs |
| Android unit (JVM) | `SpamRulesTest`, `LayoutTest`, `PairingUpdaterTest` | Screening rules, folder/name layout, pairing hash, tag parsing |
| Android static | `lintRelease` (errors fail the build) | API levels, permissions, manifest |
| To add (Phase 1–2) | Robolectric for workers; Compose UI tests; instrumented MediaStore tests on an emulator (API 34/35/37) | Queue, migration, notes, updater verify |

## 2. Device matrix
| Device | Android / UI | Role |
|---|---|---|
| Galaxy Z Flip7 FE SM-F761B (India) | 17 / One UI 9 | Primary acceptance (folded and unfolded) |
| Any Pixel (emulator) | 15–17 | Play-flavour behaviour (no OEM recorder) |
| Second Samsung (if available) | 14–16 | OEM import path regression |

## 3. Manual acceptance scripts (Flip7 FE, `full` build)
| # | Scenario | Steps | Expected |
|---|---|---|---|
| M1 | First install | adb install. Open the app. | Setup lists the steps. The folders exist in My Files › Documents › Call Recorder. |
| M2 | Pairing | Tap Connect (sign in once). Sign in. Tap Connect this phone. Return to the app. | Toast "Phone connected". Drive card shows its status. No token fields anywhere. |
| M3 | SIM call | Samsung auto-record on. A 30 s call in each direction. | The file appears in `Voice Calls` within 1 min. The `.txt` appears beside it within about 10 min. The vault shows the summary. Drive gets the audio and a Doc. |
| M4 | WhatsApp voice (speaker) | Recording on, Accessibility on. A 60 s call. | The REC pill is visible. The `.m4a` in `WhatsApp Calls/Voice calls` has both voices (far side quieter). No "silent" warning. |
| M5 | WhatsApp video | Video call. Tap the pill, then Start. 60 s. | One `.mp4` in `Video calls` with picture and sound in sync (±200 ms). The `.txt` appears beside it. |
| M6 | Video not started | Video call without tapping | The `.m4a` lands in `Video calls` |
| M7 | Spam | Call from a 140-series or block-listed number | Rejected or silenced per settings. Shows in the Assistant tab and the vault. |
| M8 | Retention | Set the clock or wait 7 days | Phone files and the vault copy are gone. Drive copy stays. |
| M9 | OTA | Allow "Install unknown apps". Publish android-N+1. | Installs within 6 h (or on app open) without a prompt, or one notification tap. Settings, pairing and Accessibility survive. |
| M10 | OTA during a call | Release while recording | The install waits until the call ends |
| M11 | Migration | Have old `Recordings/CallRecorder/...` files. Update. | They move into the fixed folders. Pending uploads still go. |
| M12 | Offline | Airplane mode during and after a call | Saved locally. Uploads and notes catch up when online. |
| M13 | Low storage | Fill storage below 500 MB | Warning (after Phase 2). No corrupt files. |

## 4. Non-functional checks
- Cold start under 3 s (Macrobenchmark).
- No wakelocks while idle (`dumpsys batterystats`).
- Large video: 25 min upload falls back to audio when over 190 MB.
- 7-day soak on the primary device with crash count recorded.

## 5. Play-flavour specific (Phase 4)
- Pre-launch report clean.
- Manifest has no `BIND_ACCESSIBILITY_SERVICE`, `SEND_SMS` or `REQUEST_INSTALL_PACKAGES`.
- Data Safety form matches the actual data flows.
