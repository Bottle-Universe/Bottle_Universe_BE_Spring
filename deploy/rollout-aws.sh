#!/usr/bin/env bash
set -euo pipefail
umask 077

: "${AWS_REGION:?AWS_REGION is required}"
: "${ECR_REGISTRY:?ECR_REGISTRY is required}"
: "${ECR_REPOSITORY_PREFIX:?ECR_REPOSITORY_PREFIX is required}"
: "${DEPLOY_SHA:?DEPLOY_SHA is required}"
[[ "$DEPLOY_SHA" =~ ^[0-9a-f]{40}$ ]]

cd /opt/bottle-universe
test -s .env.prod
sudo -u ubuntu git fetch --depth=1 origin "$DEPLOY_SHA"
sudo -u ubuntu git checkout --detach "$DEPLOY_SHA"

export IMAGE_TAG="$DEPLOY_SHA"
export SPRING_CORE_IMAGE="$ECR_REGISTRY/$ECR_REPOSITORY_PREFIX-spring-core"
export PYTHON_AI_IMAGE="$ECR_REGISTRY/$ECR_REPOSITORY_PREFIX-python-ai"
export DOCKER_CONFIG
DOCKER_CONFIG="$(mktemp -d)"
cleanup() {
  if [[ -f "$DOCKER_CONFIG/config.json" ]]; then
    unlink "$DOCKER_CONFIG/config.json"
  fi
  rmdir "$DOCKER_CONFIG"
}
trap cleanup EXIT

compose=(docker compose --env-file .env.prod -f docker-compose.prod.yml)
if [[ -f /etc/bottle-universe/compose.ip.yml ]]; then
  compose+=(-f /etc/bottle-universe/compose.ip.yml)
fi

aws ecr get-login-password --region "$AWS_REGION" |
  docker login --username AWS --password-stdin "$ECR_REGISTRY"
"${compose[@]}" pull spring-core python-ai
"${compose[@]}" run --rm --no-deps caddy caddy validate --config /etc/caddy/Caddyfile
"${compose[@]}" up -d --no-build --wait --wait-timeout 160
"${compose[@]}" exec -T caddy caddy reload --config /etc/caddy/Caddyfile
"${compose[@]}" exec -T spring-core curl -fsS http://127.0.0.1:8000/health |
  jq -e '.auth == "ready" and .dataset_error != "catalog_unavailable" and .flavor.backend == "python-ai"'

install -d -m 0755 /etc/bottle-universe
release_file="$(mktemp /etc/bottle-universe/release.env.XXXXXXXX)"
printf 'IMAGE_TAG=%s\nSPRING_CORE_IMAGE=%s\nPYTHON_AI_IMAGE=%s\n' \
  "$IMAGE_TAG" "$SPRING_CORE_IMAGE" "$PYTHON_AI_IMAGE" > "$release_file"
mv "$release_file" /etc/bottle-universe/release.env
echo "Deployed $DEPLOY_SHA"
