#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROLLOUT_SCRIPT="$SCRIPT_DIR/rollout-aws.sh"

OLD_SHA="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
NEW_SHA="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
THIRD_SHA="cccccccccccccccccccccccccccccccccccccccc"
REGISTRY="123456789012.dkr.ecr.ap-northeast-2.amazonaws.com"
PREFIX="bottle-universe-prod"

TMP_ROOT="$(mktemp -d)"
trap 'rm -rf "$TMP_ROOT"' EXIT

fail() {
  echo "FAIL: $*" >&2
  exit 1
}

assert_eq() {
  local expected="$1"
  local actual="$2"
  local label="$3"
  if [[ "$expected" != "$actual" ]]; then
    fail "$label: expected='$expected' actual='$actual'"
  fi
}

assert_file_contains() {
  local file="$1"
  local pattern="$2"
  local label="$3"
  if ! grep -Fq -- "$pattern" "$file"; then
    echo "--- $file ---" >&2
    cat "$file" >&2
    fail "$label: expected to find '$pattern'"
  fi
}

setup_fixture() {
  local case_dir="$1"
  rm -rf "$case_dir"
  mkdir -p "$case_dir/bin" "$case_dir/app" "$case_dir/etc" "$case_dir/state"

  printf 'APP_ENV=production\n' > "$case_dir/app/.env.prod"
  printf 'IMAGE_TAG=%s\nSPRING_CORE_IMAGE=%s/%s-spring-core\nPYTHON_AI_IMAGE=%s/%s-python-ai\n' \
    "$OLD_SHA" "$REGISTRY" "$PREFIX" "$REGISTRY" "$PREFIX" > "$case_dir/etc/release.env"

  printf '%s\n' "$OLD_SHA" > "$case_dir/state/git_head"
  printf '%s/%s-spring-core:%s\n' "$REGISTRY" "$PREFIX" "$OLD_SHA" > "$case_dir/state/spring_image"
  printf '%s/%s-python-ai:%s\n' "$REGISTRY" "$PREFIX" "$OLD_SHA" > "$case_dir/state/python_image"
  printf 'cid-old-spring\n' > "$case_dir/state/spring_cid"
  printf 'cid-old-python\n' > "$case_dir/state/python_cid"
  : > "$case_dir/state/calls.log"

  cat > "$case_dir/bin/aws" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
echo "aws $*" >> "$MOCK_STATE/calls.log"
echo "mock-ecr-password"
EOF

  cat > "$case_dir/bin/git" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
echo "git $*" >> "$MOCK_STATE/calls.log"
case "$1" in
  rev-parse)
    cat "$MOCK_STATE/git_head"
    ;;
  fetch)
    exit 0
    ;;
  checkout)
    target="$3"
    if [[ "${MOCK_FAIL_ROLLBACK_CHECKOUT:-0}" == "1" && "$target" == "$MOCK_OLD_SHA" ]]; then
      echo "mock rollback git checkout failed" >&2
      exit 1
    fi
    printf '%s\n' "$target" > "$MOCK_STATE/git_head"
    ;;
  *)
    echo "unexpected git command: $*" >&2
    exit 1
    ;;
esac
EOF

  cat > "$case_dir/bin/docker" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
echo "docker $*" >> "$MOCK_STATE/calls.log"
case "$1" in
  login)
    cat >/dev/null
    exit 0
    ;;
  image)
    # docker image inspect <image>
    exit 0
    ;;
  inspect)
    cid="${@: -1}"
    if [[ "$cid" == *"spring"* ]]; then
      cat "$MOCK_STATE/spring_image"
    else
      cat "$MOCK_STATE/python_image"
    fi
    ;;
  exec)
    cid="$2"
    shift 2
    if [[ "$*" == *"http://127.0.0.1:8000/health"* ]]; then
      if [[ "${MOCK_FAIL_HEALTH_NEW:-0}" == "1" && "$cid" == "cid-new-spring" ]]; then
        echo '{"auth":"degraded","dataset_error":"catalog_unavailable","flavor":{"backend":"python-ai"}}'
        exit 0
      fi
      if [[ "$cid" == "cid-new-spring" ]]; then
        checks=$(( $(cat "$MOCK_STATE/health_checks" 2>/dev/null || echo 0) + 1 ))
        echo "$checks" > "$MOCK_STATE/health_checks"
        if (( checks <= ${MOCK_FAILED_REQUESTS_NEW:-0} )); then
          echo "curl: (22) The requested URL returned error: 503" >&2
          exit 22
        fi
        if (( checks <= ${MOCK_COUNTING_CHECKS_NEW:-0} )); then
          echo '{"auth":"ready","dataset_error":"catalog_counting","flavor":{"backend":"python-ai"}}'
          exit 0
        fi
      fi
      # Old container stays healthy even during failed deployments (reproduces Codex's bug!)
      echo '{"auth":"ready","dataset_error":null,"flavor":{"backend":"python-ai"}}'
      exit 0
    fi
    exit 1
    ;;
  compose)
    # Strip compose global flags up to subcommand
    shift
    while [[ $# -gt 0 ]]; do
      case "$1" in
        --env-file|-f) shift 2 ;;
        *) break ;;
      esac
    done
    sub="$1"
    shift
    case "$sub" in
      pull)
        exit 0
        ;;
      run)
        if [[ "${MOCK_FAIL_CADDY_VALIDATE_NEW:-0}" == "1" && "${IMAGE_TAG:-}" == "$MOCK_NEW_SHA" ]]; then
          echo "mock caddy validate failed" >&2
          exit 1
        fi
        exit 0
        ;;
      up)
        if [[ "${MOCK_FAIL_COMPOSE_UP_NEW:-0}" == "1" && "${IMAGE_TAG:-}" == "$MOCK_NEW_SHA" ]]; then
          echo "mock compose up failed" >&2
          exit 1
        fi
        if [[ "${MOCK_STALE_IMAGE_ON_NEW:-0}" == "1" && "${IMAGE_TAG:-}" == "$MOCK_NEW_SHA" ]]; then
          # Simulate compose up returning 0 without actually replacing spring-core image
          exit 0
        fi
        if [[ "${IMAGE_TAG:-}" == "$MOCK_NEW_SHA" ]]; then
          printf '%s:%s\n' "$SPRING_CORE_IMAGE" "$IMAGE_TAG" > "$MOCK_STATE/spring_image"
          printf '%s:%s\n' "$PYTHON_AI_IMAGE" "$IMAGE_TAG" > "$MOCK_STATE/python_image"
          printf 'cid-new-spring\n' > "$MOCK_STATE/spring_cid"
          printf 'cid-new-python\n' > "$MOCK_STATE/python_cid"
        else
          printf '%s:%s\n' "$SPRING_CORE_IMAGE" "$IMAGE_TAG" > "$MOCK_STATE/spring_image"
          printf '%s:%s\n' "$PYTHON_AI_IMAGE" "$IMAGE_TAG" > "$MOCK_STATE/python_image"
          printf 'cid-rollback-spring\n' > "$MOCK_STATE/spring_cid"
          printf 'cid-rollback-python\n' > "$MOCK_STATE/python_cid"
        fi
        exit 0
        ;;
      ps)
        svc="${@: -1}"
        if [[ "$svc" == "spring-core" ]]; then
          cat "$MOCK_STATE/spring_cid"
        else
          cat "$MOCK_STATE/python_cid"
        fi
        ;;
      exec)
        if [[ "${MOCK_FAIL_CADDY_RELOAD_NEW:-0}" == "1" && "${IMAGE_TAG:-}" == "$MOCK_NEW_SHA" ]]; then
          echo "mock caddy reload failed" >&2
          exit 1
        fi
        if [[ "${MOCK_FAIL_CADDY_RELOAD_ROLLBACK:-0}" == "1" && "${IMAGE_TAG:-}" == "$MOCK_OLD_SHA" ]]; then
          echo "mock rollback caddy reload failed" >&2
          exit 1
        fi
        exit 0
        ;;
      *)
        echo "unexpected docker compose subcommand: $sub" >&2
        exit 1
        ;;
    esac
    ;;
  *)
    echo "unexpected docker command: $*" >&2
    exit 1
    ;;
esac
EOF

  # Runs the command without a limit. MOCK_HANG_EXEC_NEW pretends that the command never ended.
  cat > "$case_dir/bin/timeout" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
[[ "$1" == "-k" ]] && shift 2
echo "timeout $*" >> "$MOCK_STATE/calls.log"
shift
if [[ "${MOCK_HANG_EXEC_NEW:-0}" == "1" && "$*" == "docker exec cid-new-spring "* ]]; then
  exit 124
fi
exec "$@"
EOF

  chmod +x "$case_dir/bin/aws" "$case_dir/bin/git" "$case_dir/bin/docker" "$case_dir/bin/timeout"
}

run_case() {
  local case_dir="$1"
  shift
  local deploy_sha="${TEST_DEPLOY_SHA:-$NEW_SHA}"
  env \
    PATH="$case_dir/bin:$PATH" \
    AWS_REGION="ap-northeast-2" \
    ECR_REGISTRY="$REGISTRY" \
    ECR_REPOSITORY_PREFIX="$PREFIX" \
    DEPLOY_SHA="$deploy_sha" \
    APP_DIR="$case_dir/app" \
    RELEASE_DIR="$case_dir/etc" \
    GIT_USER="-" \
    ROLLOUT_WAIT_TIMEOUT="10" \
    HEALTH_WAIT_TIMEOUT="2" \
    MOCK_STATE="$case_dir/state" \
    MOCK_OLD_SHA="$OLD_SHA" \
    MOCK_NEW_SHA="$deploy_sha" \
    "$@" \
    bash "$ROLLOUT_SCRIPT" >"$case_dir/stdout.log" 2>"$case_dir/stderr.log"
}

# 1. Happy path
c1="$TMP_ROOT/case1"
setup_fixture "$c1"
run_case "$c1" || fail "case1 happy path should succeed"
assert_eq "$NEW_SHA" "$(cat "$c1/state/git_head")" "case1 git_head"
assert_file_contains "$c1/etc/release.env" "IMAGE_TAG=$NEW_SHA" "case1 release.env"
assert_file_contains "$c1/state/calls.log" "timeout 15 docker exec cid-new-spring curl -fsS --max-time 10 http://127.0.0.1:8000/health" "case1 health pinned to new cid"

# 2. Caddy validate fails on new release (old spring-core is still healthy!) -> must fail & roll back
c2="$TMP_ROOT/case2"
setup_fixture "$c2"
rc=0
run_case "$c2" MOCK_FAIL_CADDY_VALIDATE_NEW=1 || rc=$?
assert_eq "1" "$rc" "case2 exit code"
assert_eq "$OLD_SHA" "$(cat "$c2/state/git_head")" "case2 rolled back git_head"
assert_file_contains "$c2/etc/release.env" "IMAGE_TAG=$OLD_SHA" "case2 release.env untouched"
assert_file_contains "$c2/stderr.log" "Rollback to $OLD_SHA succeeded" "case2 rollback logged"

# 3. Compose up fails on new release (old spring-core is still healthy!) -> must fail & roll back
c3="$TMP_ROOT/case3"
setup_fixture "$c3"
rc=0
run_case "$c3" MOCK_FAIL_COMPOSE_UP_NEW=1 || rc=$?
assert_eq "1" "$rc" "case3 exit code"
assert_eq "$OLD_SHA" "$(cat "$c3/state/git_head")" "case3 rolled back git_head"
assert_file_contains "$c3/etc/release.env" "IMAGE_TAG=$OLD_SHA" "case3 release.env untouched"
assert_file_contains "$c3/stderr.log" "Rollback to $OLD_SHA succeeded" "case3 rollback logged"

# 4. Stale image after compose up (container not replaced) -> must fail image check & roll back
c4="$TMP_ROOT/case4"
setup_fixture "$c4"
rc=0
run_case "$c4" MOCK_STALE_IMAGE_ON_NEW=1 || rc=$?
assert_eq "1" "$rc" "case4 exit code"
assert_eq "$OLD_SHA" "$(cat "$c4/state/git_head")" "case4 rolled back git_head"
assert_file_contains "$c4/etc/release.env" "IMAGE_TAG=$OLD_SHA" "case4 release.env untouched"
assert_file_contains "$c4/stderr.log" "spring-core image mismatch" "case4 mismatch error logged"

# 5. Caddy reload fails on new release -> must fail & roll back
c5="$TMP_ROOT/case5"
setup_fixture "$c5"
rc=0
run_case "$c5" MOCK_FAIL_CADDY_RELOAD_NEW=1 || rc=$?
assert_eq "1" "$rc" "case5 exit code"
assert_eq "$OLD_SHA" "$(cat "$c5/state/git_head")" "case5 rolled back git_head"
assert_file_contains "$c5/etc/release.env" "IMAGE_TAG=$OLD_SHA" "case5 release.env untouched"

# 6. Health check fails on new release -> must fail & roll back to old image
c6="$TMP_ROOT/case6"
setup_fixture "$c6"
rc=0
run_case "$c6" MOCK_FAIL_HEALTH_NEW=1 || rc=$?
assert_eq "1" "$rc" "case6 exit code"
assert_eq "$OLD_SHA" "$(cat "$c6/state/git_head")" "case6 rolled back git_head"
assert_eq "$REGISTRY/$PREFIX-spring-core:$OLD_SHA" "$(cat "$c6/state/spring_image")" "case6 restored spring image"
assert_file_contains "$c6/etc/release.env" "IMAGE_TAG=$OLD_SHA" "case6 release.env untouched"
assert_file_contains "$c6/stderr.log" "Rollback to $OLD_SHA succeeded" "case6 rollback logged"

# 7. Rollback git checkout fails -> must abort rollback immediately without running compose up on mixed config
c7="$TMP_ROOT/case7"
setup_fixture "$c7"
rc=0
run_case "$c7" MOCK_FAIL_HEALTH_NEW=1 MOCK_FAIL_ROLLBACK_CHECKOUT=1 || rc=$?
assert_eq "2" "$rc" "case7 exit code (rollback failed)"
assert_file_contains "$c7/etc/release.env" "IMAGE_TAG=$OLD_SHA" "case7 release.env untouched"
assert_file_contains "$c7/stderr.log" "Rollback git checkout $OLD_SHA failed" "case7 checkout error logged"
# Verify compose up ran ONLY once (for initial deploy) and NEVER during aborted rollback
up_count="$(grep -Fc "docker compose --env-file .env.prod -f docker-compose.prod.yml up " "$c7/state/calls.log")"
assert_eq "1" "$up_count" "case7 compose up must not run after rollback checkout failure"

# 8. Rollback caddy reload fails (even though restored spring-core health is 200) -> must report rollback failure (exit 2)
c8="$TMP_ROOT/case8"
setup_fixture "$c8"
rc=0
run_case "$c8" MOCK_FAIL_HEALTH_NEW=1 MOCK_FAIL_CADDY_RELOAD_ROLLBACK=1 || rc=$?
assert_eq "2" "$rc" "case8 exit code (rollback verify failed)"
assert_file_contains "$c8/stderr.log" "Rollback to $OLD_SHA also failed" "case8 rollback failure logged"

# 9. Two consecutive failed deployments after rollback checkout failure:
#    Deploy 1 leaves dirty HEAD at NEW_SHA while release.env still records OLD_SHA;
#    Deploy 2 (THIRD_SHA) fails health and MUST roll back both git checkout and images to OLD_SHA (never dirty NEW_SHA).
c9="$TMP_ROOT/case9"
setup_fixture "$c9"
rc1=0
TEST_DEPLOY_SHA="$NEW_SHA" run_case "$c9" MOCK_FAIL_HEALTH_NEW=1 MOCK_FAIL_ROLLBACK_CHECKOUT=1 || rc1=$?
assert_eq "2" "$rc1" "case9 deploy1 exit code"
assert_eq "$NEW_SHA" "$(cat "$c9/state/git_head")" "case9 dirty HEAD left at failed deploy1 commit"
assert_file_contains "$c9/etc/release.env" "IMAGE_TAG=$OLD_SHA" "case9 release.env still records OLD_SHA"

rc2=0
TEST_DEPLOY_SHA="$THIRD_SHA" run_case "$c9" MOCK_FAIL_HEALTH_NEW=1 || rc2=$?
assert_eq "1" "$rc2" "case9 deploy2 exit code"
assert_eq "$OLD_SHA" "$(cat "$c9/state/git_head")" "case9 deploy2 rolled back git_head to release.env OLD_SHA (not dirty NEW_SHA)"
assert_eq "$REGISTRY/$PREFIX-spring-core:$OLD_SHA" "$(cat "$c9/state/spring_image")" "case9 restored spring image to OLD_SHA"
assert_eq "$REGISTRY/$PREFIX-python-ai:$OLD_SHA" "$(cat "$c9/state/python_image")" "case9 restored python image to OLD_SHA"
assert_file_contains "$c9/etc/release.env" "IMAGE_TAG=$OLD_SHA" "case9 release.env untouched"
assert_file_contains "$c9/stderr.log" "Rollback to $OLD_SHA succeeded" "case9 rollback to OLD_SHA logged"

# 10. New release is still counting the catalog on the first health check -> must ask again and succeed
c10="$TMP_ROOT/case10"
setup_fixture "$c10"
run_case "$c10" MOCK_COUNTING_CHECKS_NEW=1 HEALTH_WAIT_TIMEOUT=30 || fail "case10 should succeed once the catalog is counted"
assert_eq "2" "$(cat "$c10/state/health_checks")" "case10 health checks"
assert_file_contains "$c10/etc/release.env" "IMAGE_TAG=$NEW_SHA" "case10 release.env"

# 11. New release never confirms the database -> must not be recorded as a good release
c11="$TMP_ROOT/case11"
setup_fixture "$c11"
rc=0
run_case "$c11" MOCK_COUNTING_CHECKS_NEW=1000 || rc=$?
assert_eq "1" "$rc" "case11 exit code"
assert_eq "$OLD_SHA" "$(cat "$c11/state/git_head")" "case11 rolled back git_head"
assert_file_contains "$c11/etc/release.env" "IMAGE_TAG=$OLD_SHA" "case11 release.env untouched"
assert_file_contains "$c11/stderr.log" "spring-core is not ready" "case11 reason logged"

# 12. First health request to the new release fails -> must ask again instead of rolling back
c12="$TMP_ROOT/case12"
setup_fixture "$c12"
run_case "$c12" MOCK_FAILED_REQUESTS_NEW=1 HEALTH_WAIT_TIMEOUT=30 || fail "case12 should succeed once the server answers"
assert_eq "2" "$(cat "$c12/state/health_checks")" "case12 health checks"
assert_file_contains "$c12/etc/release.env" "IMAGE_TAG=$NEW_SHA" "case12 release.env"

# 13. New release never answers -> must fail & roll back
c13="$TMP_ROOT/case13"
setup_fixture "$c13"
rc=0
run_case "$c13" MOCK_FAILED_REQUESTS_NEW=1000 || rc=$?
assert_eq "1" "$rc" "case13 exit code"
assert_eq "$OLD_SHA" "$(cat "$c13/state/git_head")" "case13 rolled back git_head"
assert_file_contains "$c13/etc/release.env" "IMAGE_TAG=$OLD_SHA" "case13 release.env untouched"
assert_file_contains "$c13/stderr.log" "no answer" "case13 reason logged"

# 14. docker exec itself hangs for the new release -> must fail & roll back
c14="$TMP_ROOT/case14"
setup_fixture "$c14"
rc=0
run_case "$c14" MOCK_HANG_EXEC_NEW=1 || rc=$?
assert_eq "1" "$rc" "case14 exit code"
assert_file_contains "$c14/etc/release.env" "IMAGE_TAG=$OLD_SHA" "case14 release.env untouched"
assert_file_contains "$c14/stderr.log" "Rollback to $OLD_SHA succeeded" "case14 rollback logged"

echo "PASS: all 14 rollout-aws.sh scenarios succeeded"
