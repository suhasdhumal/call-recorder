# Android app (sideloaded): AI call assistant + call recording

- **Spam shield** (Assistant tab): a `CallScreeningService` holding Android's *Call screening* role. For each
  incoming call from a number not in your contacts it rings, rings silently or rejects, using: your vault's spam
  list (including numbers the server AI auto-blocked after a spammy call), TRAI 140-series telemarketers,
  international numbers, and your choice for other unknown numbers. Optional SMS auto-reply to rejected unknown
  *mobiles* only (never to spam). Screened calls show on Home and in the vault.
- **SIM calls**: imports the Samsung Phone app's own recordings (both sides, from the modem) from
  `Recordings/Call/` and sends them to the vault. Turn on *Phone › ⋮ › Settings › Record calls › Auto record calls*.
- **WhatsApp calls**: optional and off by default. Either One UI 9.5's own *Record calls in other apps* (imported
  like SIM calls, once your phone gets it) or the microphone + accessibility recorder (Record tab toggle).
- **Updates**: release builds are signed with your own key (CI secrets `ANDROID_KEYSTORE_*`), so
  `adb install -r CallRecorder-N.apk` installs over the top and keeps settings. Notifications are silent
  (min priority) except the ongoing one Android requires while the microphone records.
- Server side: transcripts in English / Hindi / Marathi / Hinglish, English summary + summary in the call's
  language, action items, optional Google Drive copy (`docs/GOOGLE-DRIVE.md`).
- Not possible on Android 17 for any non-system app: speaking into a SIM call. AI voice answering needs operator
  call forwarding (when busy) to a cloud number; rejected calls are already "busy", so that plugs in later.

Starts recording when a WhatsApp / WhatsApp Business call becomes active (from WhatsApp's own call
notification) and stops when it ends. Files go to fixed folders (no date folders), the same on the phone, in the
vault and in Google Drive:

    Documents/Call Recorder/Voice Calls/                  SIM calls (copied from the Samsung Phone app's recorder)
    Documents/Call Recorder/WhatsApp Calls/Voice calls/   .m4a
    Documents/Call Recorder/WhatsApp Calls/Video calls/   .mp4 (screen + call audio) or .m4a if video wasn't started
    Documents/Call Recorder/Test/                         10-second test takes

Each recording's transcript + summary is saved next to it as `<same name>.txt` once the vault has processed it.
Video: during a WhatsApp video call tap the red REC pill and choose **Start** (Android asks once per call; it
can't be pre-approved). The picture comes from screen capture, the sound from the microphone take, muxed into
one MP4 when the call ends. Files older than 7 days are deleted; each one is uploaded to the vault
(`https://callrecorder.work.gd`) with a device token (an MP4 over 190 MB sends its audio-only copy instead).

## Install (Galaxy Z Flip7 FE, One UI 9 / Android 17)
1. **Settings › Security and privacy › Auto Blocker › Off** (it blocks every APK not from Galaxy Store/Play).
2. On the phone, open the latest **android-N** release, download `CallRecorder-N.apk`, open it, and allow
   "Install unknown apps" for the browser once. Check its SHA-256 against `SHA256SUMS`. Play Protect may warn
   about an unknown developer: **More details › Install anyway**. You can turn Auto Blocker back on afterwards.
   - Alternative that avoids the restricted-settings step: `adb install -r CallRecorder-N.apk` from a PC
     (Developer options › USB debugging).
3. Open Call Recorder and work down its screen:
   1. **Allow microphone + notifications.**
   2. **Open notification access** › Call Recorder › On. Android 13+ shows *Restricted setting* for a sideloaded
      app: that's expected.
   3. **Open App info** › ⋮ (top right) › **Allow restricted settings** › fingerprint/PIN. The ⋮ entry only appears
      after Android has blocked step 2 once. Then redo step 2.
   4. **Open Accessibility** › Installed apps › Call Recorder › On.
   5. **Allow background running**, and add it to Settings › Battery › Background usage limits ›
      *Never auto sleeping apps*.
   6. **Record a 10-second test**, speak, and play `Documents/Call Recorder/Test/…` in My Files.
4. Vault: paste the server URL (default `https://callrecorder.work.gd`) and the device token, then **Save**.

### Device token
The installer printed it once. If you didn't keep it, make a new one on the VM. This replaces the old hash, so any
phone using the old token stops uploading:
```bash
cd /opt/call-recorder/deploy
TOK=$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')
sed -i "s/^DEVICE_TOKEN_SHA256=.*/DEVICE_TOKEN_SHA256=$(printf %s "$TOK" | sha256sum | cut -d' ' -f1)/" .env
docker compose up -d recorder && echo "Paste into the app: $TOK"; unset TOK
```
For a second phone, add its hash after a comma (`DEVICE_TOKEN_SHA256=<hash1>,<hash2>`).

### Signing (do once, before relying on updates)
Without the `ANDROID_KEYSTORE_*` secrets, CI signs with a throwaway debug key that changes on every run, so each
new APK needs an uninstall first (which wipes the app's settings; recordings in shared storage stay). Make your own
key once and keep a backup of it:
```bash
keytool -genkeypair -v -keystore callrecorder.jks -alias callrecorder -keyalg RSA -keysize 4096 -validity 10000
gh secret set ANDROID_KEYSTORE_B64 -R suhasdhumal/call-recorder < <(base64 -w0 callrecorder.jks)
gh secret set ANDROID_KEYSTORE_PASSWORD -R suhasdhumal/call-recorder
gh secret set ANDROID_KEY_ALIAS -R suhasdhumal/call-recorder -b callrecorder
gh secret set ANDROID_KEY_PASSWORD -R suhasdhumal/call-recorder
```

## What it captures (honest limits)
- **Your voice: always.** The other person: through the mic, from the earpiece/speaker. Loud and clear on
  speaker; on earpiece it depends on the phone and volume (the app raises call volume to 75% while recording).
  If they are faint, try another *Microphone source* in the app.
- **Bluetooth earbuds / car:** the call audio and mic move to the headset, so the phone records little or nothing.
- Android gives no third-party app the raw WhatsApp audio stream; only root or the OS vendor can.
- If Android's *Advanced Protection* is on, it blocks accessibility for apps that aren't accessibility tools, so
  recording won't work.
- A *Recording was silent* notification means Android gave the app no mic audio (usually the accessibility
  switch was turned off by an update or by Samsung).
- Regular SIM calls: use Samsung's built-in dialer recorder (available on Indian firmware).
