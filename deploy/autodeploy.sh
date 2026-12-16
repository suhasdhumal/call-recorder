#!/usr/bin/env bash
# Pull-based deploy for Call Recorder (systemd timer every 2 min). Same model as the trader app:
# `release` only moves after CI passes on main; the VM fetches it with its read-only deploy key.
set -Eeuo pipefail
REPO="${REPO:-/opt/call-recorder}"
BRANCH=release
FAILED="$REPO/.git/autodeploy-failed"
log() { echo "[recorder-autodeploy] $*"; }

exec 9>/tmp/recorder-autodeploy.lock
flock -n 9 || exit 0
cd "$REPO"
git fetch --quiet origin "+refs/heads/$BRANCH:refs/remotes/origin/$BRANCH"
target=$(git rev-parse "origin/$BRANCH"); current=$(git rev-parse HEAD)
[ "$target" = "$current" ] && exit 0
[ "$(cat "$FAILED" 2>/dev/null)" = "$target" ] && exit 0
git diff --quiet && git diff --cached --quiet || { log "tracked files edited on the VM; refusing"; exit 1; }
git merge-base --is-ancestor "$current" "$target" || { log "release not ahead of $current; refusing"; exit 1; }

log "deploying ${target:0:12} (was ${current:0:12})"
cd deploy
for img in call-recorder-app call-recorder-worker; do
  docker image inspect "$img:latest" >/dev/null 2>&1 && docker tag "$img:latest" "$img:previous"
done

healthy() {
  for _ in $(seq 1 40); do
    [ "$(docker inspect -f '{{.State.Health.Status}}' "$(docker compose ps -q recorder)" 2>/dev/null)" = healthy ] && return 0
    sleep 3
  done
  return 1
}
rollback() {
  log "FAILED ($1), rolling back to ${current:0:12}"
  echo "$target" > "$FAILED"
  git -C "$REPO" checkout --quiet -B deployed "$current"
  for img in call-recorder-app call-recorder-worker; do
    docker image inspect "$img:previous" >/dev/null 2>&1 && docker tag "$img:previous" "$img:latest"
  done
  docker compose up -d --no-build --remove-orphans || true
  exit 1
}

git -C "$REPO" checkout --quiet -B deployed "$target"
docker compose build --pull recorder worker || rollback "build"
docker compose up -d --remove-orphans || rollback "compose up"
healthy || rollback "health check"
rm -f "$FAILED"
docker image prune -f >/dev/null 2>&1 || true
log "deployed ${target:0:12}"
