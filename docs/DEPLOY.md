# Deploy on the trader VM

1. DNS: add an `A` record for the recorder subdomain to the VM's reserved IP (same Free Domain panel).
2. Shared network (once): `docker network create edge`
3. Trader repo PR: join its `caddy` service to `edge` (external network) and append `deploy/caddy-site.snippet`
   to its Caddyfile, with `RECORDER_DOMAIN` set in the caddy environment.
4. VM: clone this repo to `/opt/call-recorder` with a read-only deploy key, create `deploy/.env` from
   `.env.example` (chmod 600), then `cd deploy && docker compose up -d --build`.
5. Autodeploy: copy the trader's `autodeploy.sh` + systemd timer with `REPO=/opt/call-recorder`,
   `IMAGE=call-recorder-app`.
6. Backups: the trader's `backup.sh` pattern for the `recorder-data` volume. Keep `RECORDING_MASTER_KEY` off the VM too.

Storage: Always Free gives 200 GB block storage; at 32 kbps that is roughly 14,000 hours of audio.

## AI worker (first time)
```
cd /opt/call-recorder/deploy
docker compose up -d --build                     # recorder + worker + ollama
docker compose exec ollama ollama pull qwen2.5:3b   # ~2 GB, once
docker compose logs -f worker                    # first job downloads the Whisper model (~0.5 GB) into a volume
```
CPU/RAM: worker capped at 3 CPUs / 3 GB, Ollama at 3 CPUs / 6 GB (unloads after 5 idle minutes); the trader app
keeps its own limits. Disable summaries by LLM: set `OLLAMA_URL=` (empty) in `.env` and stop the ollama service.

## Roadmap
- Phase 2: small Kotlin companion (sideloaded) that watches the dialer's recordings folder and auto-uploads.
- Passkey sign-in ported from the trader app; Whisper transcription (CPU, ARM) with search over transcripts.
