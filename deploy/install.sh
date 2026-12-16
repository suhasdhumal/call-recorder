#!/usr/bin/env bash
# Install Call Recorder on its own OCI VM (fresh Ubuntu 24.04, arm64 A1). Safe to re-run.
#
#   scp install.sh ubuntu@<VM IP>:~ && ssh ubuntu@<VM IP> bash install.sh
#
# MODE is detected (override with MODE=standalone|shared bash install.sh):
#  shared     - another container (the trader app's Caddy) already publishes port 80: no Caddy of our own; the app
#               joins the `edge` network and that Caddy serves callrecorder.work.gd (trader repo PR #64).
#  standalone - fresh VM: installs Docker, opens 80/443 in the host firewall, adds swap and unattended security
#               updates, then runs its own Caddy (Let's Encrypt) in front of the app.
#
# Then: read-only deploy key -> clone /opt/call-recorder -> deploy/.env with fresh secrets (asks for your web
# password) -> build + start -> AI sized to the VM -> 2-minute auto-deploy timer -> HTTPS check.
set -Eeuo pipefail
MODE="${MODE:-auto}"
OWN_CADDY=call-recorder-caddy-1
if [ "$MODE" = auto ]; then
  other80=""
  command -v docker >/dev/null && other80=$(docker ps --filter publish=80 --format '{{.Names}}' 2>/dev/null | grep -vx "$OWN_CADDY" || true)
  if [ -n "$other80" ]; then MODE=shared; else MODE=standalone; fi
fi

REPO_URL="git@github.com:suhasdhumal/call-recorder.git"
DIR=/opt/call-recorder
DOMAIN="${RECORDER_DOMAIN:-callrecorder.work.gd}"
KEY="$HOME/.ssh/call_recorder_deploy"
say() { printf '\n\033[1;36m== %s\033[0m\n' "$*"; }
die() { printf '\033[1;31mERROR: %s\033[0m\n' "$*" >&2; exit 1; }

[ "$(id -u)" != 0 ] || die "run as the normal user (ubuntu), not root; it uses sudo where needed"

if [ "$MODE" = standalone ]; then
  say "0/7 Prepare the VM: updates, Docker, firewall 80/443, swap"
  if ! command -v docker >/dev/null; then
    sudo apt-get update -q
    sudo DEBIAN_FRONTEND=noninteractive apt-get upgrade -y -q
    sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -q ca-certificates curl git iptables-persistent unattended-upgrades
    sudo install -m 0755 -d /etc/apt/keyrings
    sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
    echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
      | sudo tee /etc/apt/sources.list.d/docker.list >/dev/null
    sudo apt-get update -q
    sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -q docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
    sudo usermod -aG docker "$(id -un)"
    sudo dpkg-reconfigure -f noninteractive unattended-upgrades
  fi
  # Oracle's Ubuntu image REJECTs everything but SSH in iptables, on top of the VCN security list.
  for rule in "-p tcp --dport 80" "-p tcp --dport 443" "-p udp --dport 443"; do
    # shellcheck disable=SC2086
    if ! sudo iptables -C INPUT $rule -m state --state NEW -j ACCEPT 2>/dev/null; then
      pos=$(sudo iptables -L INPUT --line-numbers | awk '/REJECT/ {print $1; exit}')
      # shellcheck disable=SC2086
      sudo iptables -I INPUT "${pos:-1}" $rule -m state --state NEW -j ACCEPT
    fi
  done
  sudo netfilter-persistent save >/dev/null 2>&1 || true
  echo "firewall: 80/443 open ✔"
  if ! swapon --show | grep -q /swapfile; then        # headroom for Whisper / image builds on small shapes
    sudo fallocate -l 4G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile >/dev/null && sudo swapon /swapfile
    grep -q /swapfile /etc/fstab || echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab >/dev/null
  fi
  # Newly added to the docker group: continue this script with that group active.
  if ! docker info >/dev/null 2>&1; then exec sg docker -c "MODE=$MODE bash '$(readlink -f "$0")'"; fi
fi
command -v docker >/dev/null || die "docker not found"
docker compose version >/dev/null || die "docker compose plugin missing"

say "1/7 Network (mode: $MODE)"
docker network inspect edge >/dev/null 2>&1 || docker network create edge >/dev/null
if [ "$MODE" = shared ]; then
  docker rm -f "$OWN_CADDY" >/dev/null 2>&1 || true            # leftover from a standalone attempt
  front=$(docker ps --filter publish=80 --format '{{.Names}}' | head -1)
  echo "port 80 is served by '$front': using it as the front door"
  if ! docker network inspect edge -f '{{range .Containers}}{{.Name}} {{end}}' | grep -qw "$front"; then
    docker network connect edge "$front" && echo "connected '$front' to 'edge' (its compose file keeps it there, PR #64)"
  fi
  if ! docker exec "$front" sh -c 'grep -q RECORDER_DOMAIN /etc/caddy/Caddyfile' 2>/dev/null; then
    echo "WARNING: '$front' has no callrecorder site block yet. Deploy the trader repo (PR #64):"
    echo "         sudo systemctl start journal-autodeploy.service"
  fi
fi
echo "network 'edge' ✔"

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
CPUS=$(nproc); MEM_GB=$(awk '/MemTotal/ {printf "%d", ($2+524288)/1048576}' /proc/meminfo)
setenv() { grep -q "^$1=" "$ENV" || echo "$1=$2" >> "$ENV"; }    # never overwrites a value you changed
if [ "$MODE" = standalone ]; then
  setenv COMPOSE_FILE docker-compose.yml:docker-compose.standalone.yml
  setenv RECORDER_DOMAIN "$DOMAIN"
else
  sed -i '/^COMPOSE_FILE=/d;/^RECORDER_DOMAIN=/d' "$ENV"      # shared: base compose file only, no own Caddy
fi
THREADS=$(( CPUS > 1 ? CPUS - 1 : 1 ))
# Hindi/Marathi need at least "small"; "medium" is clearly better for Marathi and Hinglish and fits 4 OCPU / 16 GB+.
if [ "$CPUS" -ge 4 ] && [ "$MEM_GB" -ge 16 ]; then setenv WHISPER_MODEL medium; setenv WORKER_MEM_LIMIT 4g
elif [ "$CPUS" -ge 4 ]; then setenv WHISPER_MODEL small; else setenv WHISPER_MODEL base; fi
setenv WHISPER_THREADS "$THREADS"
setenv WHISPER_LANGUAGES en,hi,mr
if [ "$MEM_GB" -ge 12 ]; then
  setenv COMPOSE_PROFILES llm; setenv OLLAMA_URL http://ollama:11434
  # 7B writes usable Hindi/Marathi summaries; 3B mostly manages English only.
  if [ "$CPUS" -ge 4 ] && [ "$MEM_GB" -ge 20 ]; then setenv OLLAMA_MODEL qwen2.5:7b; setenv OLLAMA_MEM_LIMIT 8g
  elif [ "$CPUS" -ge 4 ]; then setenv OLLAMA_MODEL qwen2.5:3b; else setenv OLLAMA_MODEL qwen2.5:1.5b; fi
else
  setenv OLLAMA_URL ""
fi
echo "VM: $CPUS CPU, ${MEM_GB} GB RAM -> $(grep -E '^(WHISPER_MODEL|WHISPER_THREADS|COMPOSE_PROFILES|OLLAMA_MODEL|WORKER_MEM_LIMIT|OLLAMA_MEM_LIMIT)=' "$ENV" | tr '\n' ' ')"

say "4/7 Build and start (first build of the AI worker takes a few minutes)"
cd "$DIR/deploy"
# Clean up the first attempt, which ran under the trader's project name "deploy". Only these three
# recorder containers/volumes, by exact name; the trader's deploy-app-1, deploy-caddy-1 and its volumes are untouched.
for c in deploy-recorder-1 deploy-worker-1 deploy-ollama-1; do docker rm -f "$c" >/dev/null 2>&1 || true; done
for v in deploy_recorder-data deploy_whisper-models deploy_ollama-models; do docker volume rm "$v" >/dev/null 2>&1 || true; done
docker compose up -d --build --remove-orphans    # project "call-recorder" only: never the trader's containers
if [ "$MODE" = shared ]; then
  for v in call-recorder_caddy-data call-recorder_caddy-config; do docker volume rm "$v" >/dev/null 2>&1 || true; done
fi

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
  echo "Not reachable over HTTPS yet. Check, in order:"
  echo "  1. DNS: dig +short $DOMAIN  must print this VM's public IP (OCI console › Instance › Public IP)"
  echo "  2. OCI security list allows TCP 80 and 443 from 0.0.0.0/0 (see docs/NEW-VM.md)"
  echo "  3. Caddy log: docker compose logs --tail 30 caddy   (certificate takes 1-2 min after DNS is right)"
  echo "  then: curl -I https://$DOMAIN/login"
fi
