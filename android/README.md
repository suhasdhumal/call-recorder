# Android app (sideloaded): automatic WhatsApp call recording

Starts recording when a WhatsApp / WhatsApp Business call becomes active (from WhatsApp's own call
notification) and stops when it ends. Saves to `Recordings/CallRecorder/<App>/<yyyy-MM>/` on the phone, deletes
files older than 7 days, and uploads each one to the vault (`https://callrecorder.work.gd`) with a device token.

## Install (Samsung, One UI)
1. Download the APK from the repo's latest **android-N** release on the phone, open it, allow "Install unknown apps"
   for the browser once. Check the SHA-256 against `SHA256SUMS`.
2. Open Call Recorder → **Allow microphone + notifications**.
3. **Open notification access** → enable Call Recorder.
4. **Open App info** → ⋮ (top right) → **Allow restricted settings** (Samsung/Android blocks accessibility for
   sideloaded apps until you do this), then **Open Accessibility** → Installed apps → Call Recorder → On.
5. App info → Battery → **Unrestricted**.
6. Vault: on the VM run `docker compose run --rm recorder python -m app.auth token`, put the hash in
   `DEVICE_TOKEN_SHA256`, restart, and paste the token in the app.

## What it captures (honest limits)
- **Your voice: always.** The other person: through the mic, from the earpiece/speaker. Loud and clear on
  speaker; on earpiece it depends on the phone and volume (the app raises call volume to 75% while recording).
  If they are faint, try another *Microphone source* in the app.
- Android gives no third-party app the raw WhatsApp audio stream; only root or the OS vendor can.
- Regular SIM calls: use Samsung's built-in dialer recorder (available on Indian firmware).
