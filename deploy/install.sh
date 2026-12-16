#!/usr/bin/env bash
# One-time install of Call Recorder on the trader's OCI VM (Ubuntu, Docker already there). Safe to re-run.
#
#   curl -fsSL <raw link from the chat> -o install.sh   # or copy it over
#   bash install.sh
#
# It: makes a read-only deploy key -> clones to /opt/call-recorder -> writes deploy/.env with fresh secrets
# (asks for your web password) -> builds and starts recorder + worker + ollama -> pulls the summary model ->
# installs the 2-minute auto-deploy timer -> checks https://callrecorder.work.gd.
set -Eeuo pipefail

REPO_URL="git@github.com:suhasdhumal/call-recorder.git"
DIR=/opt/call-recorder
DOMAIN="${RECORDER_DOMAIN:-callrecorder.work.gd}"
KEY="$HOME/.ssh/call_recorder_deploy"
say() { printf '\n\033[1;36m== %s\033[0m\n' "$*"; }
die() { printf '\033[1;31mERROR: %s\033[0m\n' "$*" >&2; exit 1; }

command -v docker >/dev/null || die "docker not found (this is meant for the trader VM)"
docker compose version >/dev/null || die "docker compose plugin missing"
[ "$(id -u)" != 0 ] || die "run as the normal user (ubuntu), not root; it uses sudo where needed"

say "1/7 Shared network with the trader's Caddy"
docker network inspect edge >/dev/null 2>&1 || docker network create edge >/dev/null
if docker network inspect edge -f '{{range .Containers}}{{.Name}} {{end}}' | grep -q caddy; then
  echo "trader Caddy is on 'edge' ✔"
else
  echo "trader Caddy is not on 'edge' yet: run 'sudo systemctl start journal-autodeploy.service' after this (PR #64)."
fi

say "2/7 Read-only deploy key and clone"
if [ ! -d "$DIR/.git" ]; then
  [ -f "$KEY" ] || ssh-keygen -q -t ed25519 -N "" -C "call-recorder deploy (read-only) $(hostname)" -f "$KEY"
  echo "Add this key in GitHub → suhasdhumal/call-recorder → Settings → Deploy keys → Add (leave 'Allow write' OFF):"
  echo; cat "$KEY.pub"; echo
  read -rp "Press Enter once it is added… " _
  sudo mkdir -p "$DIR" && sudo chown "$(id -u):$(id -g)" "$DIR"
  GIT_SSH_COMMAND="ssh -i $KEY -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new" \
    git clone --branch main "$REPO_URL" "$DIR"
  git -C "$DIR" config core.sshCommand "ssh -i $KEY -o IdentitiesOnly=yes"
else
  echo "already cloned ✔ (updates arrive through the auto-deploy timer)"
fi

say "3/7 Secrets (deploy/.env)"
ENV="$DIR/deploy/.env"
if [ ! -f "$ENV" ]; then
  while :; do
    read -rsp "Choose the web sign-in password (12+ chars): " P1; echo
    read -rsp "Repeat it: " P2; echo
    [ "$P1" = "$P2" ] && [ ${#P1} -ge 12 ] && break
    echo "didn't match or too short, again"
  done
  umask 077
  python3 - "$ENV" "$P1" <<'PY'
import base64, hashlib, secrets, sys
path, pw = sys.argv[1], sys.argv[2]
salt = secrets.token_bytes(16)
dk = hashlib.scrypt(pw.encode(), salt=salt, n=2**15, r=8, p=1, maxmem=64 * 1024 * 1024, dklen=32)
master = base64.urlsafe_b64encode(secrets.token_bytes(32)).decode()
token = secrets.token_urlsafe(32)
# Single quotes: docker compose would otherwise expand the "$" separators in the hash as variables.
open(path, "w").write(f"""APP_PASSWORD_HASH='scrypt${base64.b64encode(salt).decode()}${base64.b64encode(dk).decode()}'
SESSION_SECRET={secrets.token_urlsafe(48)}
RECORDING_MASTER_KEY={master}
DEVICE_TOKEN_SHA256={hashlib.sha256(token.encode()).hexdigest()}
MAX_UPLOAD_MB=200
RETENTION_DAYS=7
COOKIE_SECURE=1
WHISPER_LANGUAGE=
""")
print("\n\033[1;33mSAVE THESE TWO NOW (password manager). They are shown only once.\033[0m")
print("  Recording master key (losing it = losing all recordings):", master)
print("  Phone app device token (paste into the Android app → Vault):", token)
PY
  unset P1 P2
  chmod 600 "$ENV"
  read -rp "Saved both? Press Enter to continue… " _
else
  echo "deploy/.env exists, kept ✔"
fi

say "3b/7 Size the AI to this VM"
CPUS=$(nproc); MEM_GB=$(awk '/MemTotal/ {printf "%d", $2/1048576}' /proc/meminfo)
setenv() { grep -q "^$1=" "$ENV" || echo "$1=$2" >> "$ENV"; }    # never overwrites a value you changed
THREADS=$(( CPUS > 1 ? CPUS - 1 : 1 ))
if [ "$CPUS" -ge 4 ]; then setenv WHISPER_MODEL small; else setenv WHISPER_MODEL base; fi
setenv WHISPER_THREADS "$THREADS"
if [ "$MEM_GB" -ge 12 ]; then
  setenv COMPOSE_PROFILES llm; setenv OLLAMA_URL http://ollama:11434
  if [ "$CPUS" -ge 4 ]; then setenv OLLAMA_MODEL qwen2.5:3b; else setenv OLLAMA_MODEL qwen2.5:1.5b; fi
else
  setenv OLLAMA_URL ""
fi
echo "VM: $CPUS CPU, ${MEM_GB} GB RAM -> $(grep -E '^(WHISPER_MODEL|WHISPER_THREADS|COMPOSE_PROFILES|OLLAMA_MODEL)=' "$ENV" | tr '\n' ' ')"

say "4/7 Build and start (first build of the AI worker takes a few minutes)"
cd "$DIR/deploy"
# Clean up the first attempt, which ran under the trader's project name "deploy". Only these three
# recorder containers/volumes, by exact name; the trader's deploy-app-1, deploy-caddy-1 and its volumes are untouched.
for c in deploy-recorder-1 deploy-worker-1 deploy-ollama-1; do docker rm -f "$c" >/dev/null 2>&1 || true; done
for v in deploy_recorder-data deploy_whisper-models deploy_ollama-models; do docker volume rm "$v" >/dev/null 2>&1 || true; done
docker compose up -d --build

say "5/7 Waiting for the app to be healthy"
for i in $(seq 1 40); do
  st=$(docker inspect -f '{{.State.Health.Status}}' "$(docker compose ps -q recorder)" 2>/dev/null || echo starting)
  [ "$st" = healthy ] && { echo "recorder healthy ✔"; break; }
  sleep 3
  [ "$i" = 40 ] && { docker compose logs --tail 50 recorder; die "recorder not healthy"; }
done

say "6/7 Summary model"
if grep -q '^COMPOSE_PROFILES=.*llm' .env; then
  MODEL=$(grep -E '^OLLAMA_MODEL=' .env | cut -d= -f2-)
  docker compose exec -T ollama ollama pull "$MODEL" || echo "model pull failed; offline summaries meanwhile. Retry: docker compose exec ollama ollama pull $MODEL"
else
  echo "Under 12 GB RAM: local LLM skipped, summaries use the offline method. Transcripts and search work as normal."
fi

say "7/7 Auto-deploy timer (pulls 'release' every 2 minutes, rolls back on failure)"
chmod 0755 "$DIR/deploy/autodeploy.sh"
sudo install -m 0644 "$DIR"/deploy/systemd/recorder-autodeploy.* /etc/systemd/system/
sudo sed -i "s/^User=.*/User=$(id -un)/" /etc/systemd/system/recorder-autodeploy.service
sudo systemctl daemon-reload
sudo systemctl enable --now recorder-autodeploy.timer

say "Check: https://$DOMAIN"
if curl -fsS --max-time 15 -o /dev/null "https://$DOMAIN/login"; then
  echo "✔ https://$DOMAIN is live. Sign in with the password you chose."
else
  echo "Not reachable over HTTPS yet. Usually Caddy is still getting the certificate (1-2 min) or the trader"
  echo "Caddy hasn't picked up PR #64: sudo systemctl start journal-autodeploy.service; then retry:"
  echo "  curl -I https://$DOMAIN/login"
fi
