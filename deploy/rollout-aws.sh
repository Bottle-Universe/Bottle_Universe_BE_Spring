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

PREV_GIT_SHA="$(sudo -u ubuntu git rev-parse HEAD 2>/dev/null || true)"
PREV_IMAGE_TAG=""
PREV_SPRING_CORE_IMAGE=""
PREV_PYTHON_AI_IMAGE=""
if [[ -f /etc/bottle-universe/release.env ]]; then
  # shellcheck disable=SC1091
  source /etc/bottle-universe/release.env
  PREV_IMAGE_TAG="${IMAGE_TAG:-}"
  PREV_SPRING_CORE_IMAGE="${SPRING_CORE_IMAGE:-}"
  PREV_PYTHON_AI_IMAGE="${PYTHON_AI_IMAGE:-}"
fi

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

verify_release() {
  "${compose[@]}" run --rm --no-deps caddy caddy validate --config /etc/caddy/Caddyfile
  "${compose[@]}" up -d --no-build --wait --wait-timeout 160
  "${compose[@]}" exec -T caddy caddy reload --config /etc/caddy/Caddyfile
  "${compose[@]}" exec -T spring-core curl -fsS http://127.0.0.1:8000/health |
    jq -e '.auth == "ready" and .dataset_error != "catalog_unavailable" and .flavor.backend == "python-ai"'
}

rollback_release() {
  local target_tag="$PREV_IMAGE_TAG"
  local target_git="${PREV_GIT_SHA:-$PREV_IMAGE_TAG}"
  if [[ -z "$target_tag" || "$target_tag" == "$DEPLOY_SHA" ]]; then
    echo "ERROR: Deployment of $DEPLOY_SHA failed and no previous release is recorded for rollback." >&2
    return 1
  fi
  echo "WARN: Deployment of $DEPLOY_SHA failed; rolling back to $target_tag" >&2
  if [[ "$target_git" =~ ^[0-9a-f]{40}$ ]]; then
    sudo -u ubuntu git checkout --detach "$target_git" || true
  fi
  export IMAGE_TAG="$target_tag"
  export SPRING_CORE_IMAGE="${PREV_SPRING_CORE_IMAGE:-$ECR_REGISTRY/$ECR_REPOSITORY_PREFIX-spring-core}"
  export PYTHON_AI_IMAGE="${PREV_PYTHON_AI_IMAGE:-$ECR_REGISTRY/$ECR_REPOSITORY_PREFIX-python-ai}"
  if verify_release; then
    echo "WARN: Rollback to $target_tag succeeded; service restored." >&2
  else
    echo "ERROR: Rollback to $target_tag also failed; manual intervention required." >&2
  fi
}

sudo -u ubuntu git fetch --depth=1 origin "$DEPLOY_SHA"
sudo -u ubuntu git checkout --detach "$DEPLOY_SHA"

export IMAGE_TAG="$DEPLOY_SHA"
export SPRING_CORE_IMAGE="$ECR_REGISTRY/$ECR_REPOSITORY_PREFIX-spring-core"
export PYTHON_AI_IMAGE="$ECR_REGISTRY/$ECR_REPOSITORY_PREFIX-python-ai"

aws ecr get-login-password --region "$AWS_REGION" |
  docker login --username AWS --password-stdin "$ECR_REGISTRY"
"${compose[@]}" pull spring-core python-ai

if ! verify_release; then
  rollback_release
  exit 1
fi

install -d -m 0755 /etc/bottle-universe
release_file="$(mktemp /etc/bottle-universe/release.env.XXXXXXXX)"
printf 'IMAGE_TAG=%s\nSPRING_CORE_IMAGE=%s\nPYTHON_AI_IMAGE=%s\n' \
  "$IMAGE_TAG" "$SPRING_CORE_IMAGE" "$PYTHON_AI_IMAGE" > "$release_file"
mv "$release_file" /etc/bottle-universe/release.env
echo "Deployed $DEPLOY_SHA"
