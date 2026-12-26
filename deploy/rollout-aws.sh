#!/usr/bin/env bash
set -euo pipefail
umask 077

: "${AWS_REGION:?AWS_REGION is required}"
: "${ECR_REGISTRY:?ECR_REGISTRY is required}"
: "${ECR_REPOSITORY_PREFIX:?ECR_REPOSITORY_PREFIX is required}"
: "${DEPLOY_SHA:?DEPLOY_SHA is required}"
[[ "$DEPLOY_SHA" =~ ^[0-9a-f]{40}$ ]]

APP_DIR="${APP_DIR:-/opt/bottle-universe}"
RELEASE_DIR="${RELEASE_DIR:-/etc/bottle-universe}"
GIT_USER="${GIT_USER:-ubuntu}"
ROLLOUT_WAIT_TIMEOUT="${ROLLOUT_WAIT_TIMEOUT:-120}"
[[ "$ROLLOUT_WAIT_TIMEOUT" =~ ^[0-9]+$ ]]
HEALTH_WAIT_TIMEOUT="${HEALTH_WAIT_TIMEOUT:-60}"
[[ "$HEALTH_WAIT_TIMEOUT" =~ ^[0-9]+$ ]]

run_git() {
  if [[ "$GIT_USER" == "-" ]]; then
    git "$@"
  else
    sudo -u "$GIT_USER" git "$@"
  fi
}

cd "$APP_DIR"
test -s .env.prod

PREV_RELEASE_SHA=""
PREV_IMAGE_TAG=""
PREV_SPRING_CORE_IMAGE=""
PREV_PYTHON_AI_IMAGE=""
if [[ -f "$RELEASE_DIR/release.env" ]]; then
  # shellcheck disable=SC1091
  source "$RELEASE_DIR/release.env"
  PREV_IMAGE_TAG="${IMAGE_TAG:-}"
  PREV_RELEASE_SHA="${GIT_SHA:-${IMAGE_TAG:-}}"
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
if [[ -f "$RELEASE_DIR/compose.ip.yml" ]]; then
  compose+=(-f "$RELEASE_DIR/compose.ip.yml")
fi

# NOTE: Called inside `if ! verify_release ...`, where Bash disables `set -e`.
# Every command MUST check its exit status explicitly (`|| return 1`).
verify_release() {
  local expected_spring_image="$1"
  local expected_python_image="$2"
  local spring_cid=""
  local python_cid=""
  local actual_spring_image=""
  local actual_python_image=""
  local health_json=""

  "${compose[@]}" run --rm --no-deps caddy caddy validate --config /etc/caddy/Caddyfile || return 1
  "${compose[@]}" up -d --no-build --wait --wait-timeout "$ROLLOUT_WAIT_TIMEOUT" || return 1

  spring_cid="$("${compose[@]}" ps -q spring-core)" || return 1
  [[ -n "$spring_cid" ]] || {
    echo "ERROR: spring-core container ID is empty after compose up." >&2
    return 1
  }
  actual_spring_image="$(docker inspect --format '{{.Config.Image}}' "$spring_cid")" || return 1
  if [[ "$actual_spring_image" != "$expected_spring_image" ]]; then
    echo "ERROR: spring-core image mismatch: expected=$expected_spring_image actual=$actual_spring_image" >&2
    return 1
  fi

  python_cid="$("${compose[@]}" ps -q python-ai)" || return 1
  [[ -n "$python_cid" ]] || {
    echo "ERROR: python-ai container ID is empty after compose up." >&2
    return 1
  }
  actual_python_image="$(docker inspect --format '{{.Config.Image}}' "$python_cid")" || return 1
  if [[ "$actual_python_image" != "$expected_python_image" ]]; then
    echo "ERROR: python-ai image mismatch: expected=$expected_python_image actual=$actual_python_image" >&2
    return 1
  fi

  "${compose[@]}" exec -T caddy caddy reload --config /etc/caddy/Caddyfile || return 1

  # A failed request or "catalog_counting" means the server has not confirmed the database yet, so keep asking until it has.
  # Every request needs its own limit: one that never ends would keep us from rolling back.
  local health_deadline=$((SECONDS + HEALTH_WAIT_TIMEOUT))
  while :; do
    if health_json="$(docker exec "$spring_cid" curl -fsS --max-time 10 http://127.0.0.1:8000/health)" &&
        jq -e '.auth == "ready" and .dataset_error != "catalog_unavailable" and .dataset_error != "catalog_counting" and .flavor.backend == "python-ai"' <<< "$health_json" >/dev/null; then
      return 0
    fi
    if (( SECONDS >= health_deadline )); then
      echo "ERROR: spring-core is not ready after ${HEALTH_WAIT_TIMEOUT}s: ${health_json:-no answer}" >&2
      return 1
    fi
    sleep 2
  done
}

ensure_images_present() {
  local expected_spring_image="$1"
  local expected_python_image="$2"
  if docker image inspect "$expected_spring_image" >/dev/null 2>&1 \
      && docker image inspect "$expected_python_image" >/dev/null 2>&1; then
    return 0
  fi
  "${compose[@]}" pull spring-core python-ai || return 1
}

rollback_release() {
  local target_tag="$PREV_IMAGE_TAG"
  local target_git="$PREV_RELEASE_SHA"
  if [[ -z "$target_tag" || "$target_tag" == "$DEPLOY_SHA" ]]; then
    echo "ERROR: Deployment of $DEPLOY_SHA failed and no previous release is recorded for rollback." >&2
    return 1
  fi
  if [[ ! "$target_git" =~ ^[0-9a-f]{40}$ || "$target_git" == "$DEPLOY_SHA" ]]; then
    echo "ERROR: Rollback target git commit '$target_git' from release.env is invalid; refusing to mix configs and images." >&2
    return 1
  fi
  echo "WARN: Deployment of $DEPLOY_SHA failed; rolling back to $target_tag (git $target_git)" >&2
  if ! run_git checkout --detach "$target_git"; then
    echo "ERROR: Rollback git checkout $target_git failed; aborting rollback to prevent mixed config/image." >&2
    return 1
  fi

  export IMAGE_TAG="$target_tag"
  export SPRING_CORE_IMAGE="${PREV_SPRING_CORE_IMAGE:-$ECR_REGISTRY/$ECR_REPOSITORY_PREFIX-spring-core}"
  export PYTHON_AI_IMAGE="${PREV_PYTHON_AI_IMAGE:-$ECR_REGISTRY/$ECR_REPOSITORY_PREFIX-python-ai}"
  local rollback_spring="${SPRING_CORE_IMAGE}:${IMAGE_TAG}"
  local rollback_python="${PYTHON_AI_IMAGE}:${IMAGE_TAG}"

  if ! ensure_images_present "$rollback_spring" "$rollback_python"; then
    echo "ERROR: Rollback images for $target_tag could not be retrieved; manual intervention required." >&2
    return 1
  fi
  if verify_release "$rollback_spring" "$rollback_python"; then
    echo "WARN: Rollback to $target_tag succeeded; service restored." >&2
    return 0
  fi
  echo "ERROR: Rollback to $target_tag also failed; manual intervention required." >&2
  return 1
}

aws ecr get-login-password --region "$AWS_REGION" |
  docker login --username AWS --password-stdin "$ECR_REGISTRY"

run_git fetch --depth=1 origin "$DEPLOY_SHA"
run_git checkout --detach "$DEPLOY_SHA"

export IMAGE_TAG="$DEPLOY_SHA"
export SPRING_CORE_IMAGE="$ECR_REGISTRY/$ECR_REPOSITORY_PREFIX-spring-core"
export PYTHON_AI_IMAGE="$ECR_REGISTRY/$ECR_REPOSITORY_PREFIX-python-ai"
EXPECTED_SPRING_IMAGE="${SPRING_CORE_IMAGE}:${IMAGE_TAG}"
EXPECTED_PYTHON_IMAGE="${PYTHON_AI_IMAGE}:${IMAGE_TAG}"

if ! "${compose[@]}" pull spring-core python-ai; then
  echo "ERROR: Failed to pull images for $DEPLOY_SHA; restoring last known-good checkout." >&2
  if [[ "$PREV_RELEASE_SHA" =~ ^[0-9a-f]{40}$ ]]; then
    run_git checkout --detach "$PREV_RELEASE_SHA" || echo "ERROR: Failed to restore git checkout $PREV_RELEASE_SHA." >&2
  fi
  exit 1
fi

if ! verify_release "$EXPECTED_SPRING_IMAGE" "$EXPECTED_PYTHON_IMAGE"; then
  if ! rollback_release; then
    exit 2
  fi
  exit 1
fi

install -d -m 0755 "$RELEASE_DIR"
release_file="$(mktemp "$RELEASE_DIR/release.env.XXXXXXXX")"
printf 'GIT_SHA=%s\nIMAGE_TAG=%s\nSPRING_CORE_IMAGE=%s\nPYTHON_AI_IMAGE=%s\n' \
  "$DEPLOY_SHA" "$IMAGE_TAG" "$SPRING_CORE_IMAGE" "$PYTHON_AI_IMAGE" > "$release_file"
mv "$release_file" "$RELEASE_DIR/release.env"
echo "Deployed $DEPLOY_SHA"
