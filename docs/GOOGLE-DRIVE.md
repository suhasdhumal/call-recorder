# Google Drive: copy transcripts + summaries to your Drive

The worker writes one Google Doc per call to **My Drive › Call Recorder › 2026-12 › WhatsApp** (or `Phone`):
English summary, summary in the call's language (Hindi / Marathi / Hinglish), action items, timestamped transcript.
Audio is never uploaded. The 7-day purge covers the VM and the phone only; Drive copies stay until you delete them.

Least privilege: scope `drive.file`, so the app can see only the folders and Docs it created, nothing else in your
Drive. The refresh token is stored encrypted with `RECORDING_MASTER_KEY`.

## 1. Google Cloud (once, ~5 minutes)
1. <https://console.cloud.google.com/projectcreate> → project `call-recorder`.
2. **APIs & Services › Library › Google Drive API › Enable**.
3. **Google Auth Platform › Branding**: app name `Call Recorder`, your email as support + developer contact.
   **Audience**: External, add your own Gmail as a test user.
   **Data access › Add scopes**: `.../auth/drive.file` (non-sensitive).
4. **Clients › Create client › Web application**. Authorised redirect URI:
   `https://callrecorder.work.gd/drive/callback`. Copy the client ID and secret.
5. **Audience › Publish app** (to *In production*). Do this: while an app is in *Testing*, Google expires the
   refresh token after 7 days and you would have to reconnect weekly. `drive.file` needs no verification; you will
   see an "unverified app" screen once when connecting (Advanced › Go to Call Recorder). If Publish stays
   disabled, it still works; the vault shows **Reconnect Drive** when the token expires, and nothing is lost: the
   queue waits.

## 2. VM
```bash
cd /opt/call-recorder/deploy
read -rp "Client ID: " CID; read -rsp "Client secret: " CS; echo
sed -i '/^GOOGLE_CLIENT_ID=/d;/^GOOGLE_CLIENT_SECRET=/d' .env
printf 'GOOGLE_CLIENT_ID=%s\nGOOGLE_CLIENT_SECRET=%s\nPUBLIC_URL=https://callrecorder.work.gd\n' "$CID" "$CS" >> .env
unset CID CS; chmod 600 .env
docker compose up -d recorder worker
```

## 3. Connect
Open <https://callrecorder.work.gd> → **AI assistant › Connect Drive** → pick your Google account → allow.
Every call already transcribed is copied within a few minutes. **Copy all again** re-syncs (updates the same Docs,
no duplicates). **Disconnect** revokes the token; files already in Drive stay.
