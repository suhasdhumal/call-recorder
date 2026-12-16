# Google Drive: copy transcripts + summaries to your Drive

For every call the worker puts two files in **My Drive › Call Recorder › 2026-12 › WhatsApp** (or `Phone`):
the recording itself (`.m4a`) and a Google Doc with the English summary, the summary in the call's language
(Hindi / Marathi / Hinglish), action items and the timestamped transcript. `DRIVE_UPLOAD_AUDIO=0` keeps audio out.
Free Google accounts have 15 GB; a 10-minute call is about 5 MB. The 7-day purge covers the VM and the phone only; Drive copies stay until you delete them.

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

## 2. Paste the client into Call Recorder (no VM editing)
Open <https://callrecorder.work.gd> → **Google Drive · AI assistant** → paste the client ID and secret → **Save and
connect**. (Alternatively put `GOOGLE_CLIENT_ID` / `GOOGLE_CLIENT_SECRET` in `deploy/.env`; that wins if both exist.)

## 3. Connect
Google opens: pick your account → (unverified app screen: **Advanced › Go to Call Recorder**) → **Continue**.
The phone app's **Setup › Google Drive** shows the same status and has a **Connect Google Drive** button.
Every call already transcribed is copied within a few minutes. **Copy all again** re-syncs (updates the same Docs,
no duplicates). **Disconnect** revokes the token; files already in Drive stay.
