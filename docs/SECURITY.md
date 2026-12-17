# SECURITY: Call Recorder

## 1. Assets
1. Call audio, video and transcripts: third-party personal data under the DPDP Act 2023.
2. Device tokens.
3. The vault password.
4. `RECORDING_MASTER_KEY`.
5. The Google refresh token.
6. The APK signing key.

## 2. Threat model (summary)
| Threat | Vector | Control | Residual |
|---|---|---|---|
| Stolen device token | Phone compromise, logs | Stored in app-private prefs (`allowBackup=false`). Server keeps SHA-256 only. Never in URLs or logs. | Valid until revoked. Revocation UI is a gap. |
| Rogue pairing | Attacker gets the owner to open a crafted `/pair` link | Owner sign-in plus an explicit confirm button showing the device name. Challenge TTL 15 min. Claim is one-time. CSRF via Sec-Fetch-Site. | Owner must not confirm a pairing they didn't start |
| Token baked in a public APK | The repo and releases are **public** | No secret in the APK (pairing instead) | — |
| Vault brute force | Internet | PBKDF2 hash, IP lockout 5 per 15 min, Caddy TLS | Password strength |
| CSRF / XSS | Browser | SameSite=Strict session, Sec-Fetch-Site/Origin check, strict CSP (no inline script), output escaping | — |
| Data at rest on the VM | Disk or snapshot theft | AES-256-GCM envelope per file (wrapped data key, AAD = record id). Drive token and client encrypted with the master key. | Master key in `.env` on the same VM |
| Data at rest on the phone | Lost or unlocked phone | Android FBE. Files are deliberately visible in My Files (owner requirement). 7-day purge. | **Not app-encrypted.** See §4. |
| Malicious update | Tampered release / MITM | TLS to GitHub. APK must match package, be a newer versionCode, and share a signer with the installed app. Android also enforces the signature on update. | GitHub account compromise, so: 2FA, protected `main` |
| Supply chain (server) | Dependencies, images | pip-audit, bandit, Trivy, gitleaks in CI. Base images from ECR Public. Read-only containers. | — |
| Over-broad Google scope | Drive | `drive.file` (only files the app created). Revoke on disconnect. | — |
| Logging PII | Logs | Logs carry ids and device model, never numbers, transcripts or tokens | Audit pending |

## 3. Platform and policy constraints (the reasons for design choices)
- `CAPTURE_AUDIO_OUTPUT` is signature|privileged. SIM-call audio comes only from the OEM recorder (import).
- Google Play: the Accessibility API "cannot be used to … record remote call audio". `REQUEST_INSTALL_PACKAGES` may not be used for self-updates. `SEND_SMS` and call-log permissions are restricted to default handlers. These are the reasons for the `play` flavour.
- Android 14+: mic and mediaProjection FGS need while-in-use or consent. The app never starts the mic from a background context without the Accessibility binding.

## 4. Gaps and planned controls
| Gap | Plan | Phase |
|---|---|---|
| Phone copies not encrypted by the app | Optional **Private mode**: store in app-specific storage, encrypted with AES-GCM using a Keystore-backed key; show in-app only. The default stays visible folders (owner's choice). | 2 |
| No app lock | BiometricPrompt (class 3 or device credential) on open and on playback | 2 |
| No device revocation UI | Web vault "Devices" list (name, created, last seen) plus revoke (delete `kv device.*`) | 2 |
| Master key on the same host | Move to OCI Vault or KMS-wrapped, or a passphrase entered at boot | 3 |
| Crash/diagnostic log | Local ring buffer with PII scrubbing, uploaded to the vault on demand | 2 |
| Consent record | Per-recording consent flag plus an announce option (pre-recorded line or SMS) | 2 |

## 5. Secrets inventory
| Secret | Where |
|---|---|
| Keystore and passwords | GitHub Actions secrets `ANDROID_KEYSTORE_*` (+ owner's offline copy) |
| Master key, password hash, session secret | VM `deploy/.env` (0600) |
| Google OAuth client | `.env`, or pasted on the web (encrypted in SQLite) |
| Device tokens | Phone prefs; hashes on the VM |

Rotation: device token via unpair/pair. Password: regenerate the hash with `python -m app.auth`. The signing key is **never rotated casually**, because that breaks OTA and forces a reinstall.
