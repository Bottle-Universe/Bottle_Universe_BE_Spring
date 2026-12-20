# 02. Phase 1 — 인증·인가 9개 API 무중단 이관 및 보안 고도화 작업 일지

- **작업 기간**: 2026-12-16
- **대상 브랜치 / PR**: `phase/1-auth-security`
- **관련 문서**:
  - 마스터 계획서: [MIGRATION_PLAN.md](../migration/MIGRATION_PLAN.md) (§7 Phase 1)
  - ADR: [ADR-0004](../adr/0004-refresh-token-family-and-zero-downtime-auth.md)

---

## 1. 이번 단계의 목표 및 완료 기준 (DoD)

- [x] Flyway `V2__refresh_session_family_and_security.sql` 작성 및 기존 Alembic `0007` 데이터 무손실 백필 검증
- [x] Python `pwdlib` 무접두사 `$argon2id$` 해시 및 `PyJWT` Raw UTF-8 HS256 토큰 100% 상호 호환 구현·실측 검증
- [x] 인증 API 9개(`/v1/auth/email/{signup,resend,verify,login}`, `/v1/auth/oauth/{google,kakao}`, `/v1/auth/{refresh,logout,me}`) 100% 계약 호환 구현
- [x] Refresh Token 회전 비관적 잠금(`FOR UPDATE`) + `REQUIRES_NEW` 기반 Session Family 탈취 재사용 감지 + 90일 절대 만료 구현
- [x] Redis Lua 스크립트 기반 인증 Rate Limiting (`429 rate_limit_exceeded` + `Retry-After`) 및 운영 기동 안전성 가드(`AuthProperties.assertSafe`) 구현
- [x] `./gradlew check` 26/26 전수 통과

---

## 2. 주요 구현 내역 (파일·클래스·스키마 단위)

### 2.1 스키마 / 의존성 변경
- `src/main/resources/db/migration/V2__refresh_session_family_and_security.sql`:
  - `refresh_sessions`에 `family_id VARCHAR(36)`, `absolute_expires_at TIMESTAMPTZ` 추가, 기존 행 자동 백필(`family_id = id`, `absolute_expires_at = created_at + 90 days`), `ix_refresh_sessions_family_id` 인덱스 생성
- `build.gradle.kts`:
  - `bcprov-jdk18on:1.79` (Argon2id PHC), `jjwt-{api,impl,jackson}:0.12.6` (HS256 JWT), `spring-boot-starter-mail` 추가

### 2.2 도메인 / 보안 / API 구현
- `app.bottleuniverse.auth.security`:
  - `AuthCrypto`: `Argon2PasswordEncoder` 단독 빈 + 미존재 계정 타이밍 공격 방어 Dummy Hash 검증 + NFKC 닉네임 정규화 + SHA-256 토큰 다이제스트
  - `JwtTokenProvider`: Raw UTF-8 바이트 HS256 서명/검증, `sub`·`type="access"` 클레임 검증
  - `JwtAuthenticationFilter`: Required vs Optional Auth 엄격 분기(헤더 부재=익명, 만료/위조=`401 invalid_access_token`, 비활성=`403 user_unavailable`)
  - `AuthRateLimiter`, `AuthRateLimitFilter`: Redis 원자적 Lua 스크립트(`INCR`+`EXPIRE`+`TTL`) 기반 IP Rate Limiting + Fail-Open
- `app.bottleuniverse.auth.external`:
  - `HttpOAuthProviderClient`: Google/Kakao `RestClient` 코드 교환(PKCE `code_verifier` 지원, 5s/10s 타임아웃, allowlist 오류 코드만 안전 로깅)
  - `DefaultVerificationMailer`: `console` / `smtp` 백엔드 지원, 실패 시 `503 email_delivery_failed`
- `app.bottleuniverse.auth.service`:
  - `AuthService`: 외부 I/O(OAuth/SMTP)를 `TransactionTemplate` 밖으로 격리, 이메일·소셜 자동 연결·비활성 차단·로그아웃 멱등성·Refresh 회전 구현
  - `RefreshFamilyRevoker`: 회전 완료 토큰 재사용 감지 시 `REQUIRES_NEW` 독립 트랜잭션으로 해당 `family_id` 전체 활성 세션 즉시 폐기
- `app.bottleuniverse.auth.controller.AuthController`: 9개 인증 엔드포인트 (`202` / `200` 상태코드, `is_email_verified` 직렬화 100% 일치)

---

## 3. 호환성 및 정합성 검증 결과 (`./gradlew check`)

| 검증 항목 | 검증 클래스 | 결과 | 비고 |
|---|---|---|---|
| Python `pwdlib` Argon2id / `PyJWT` HS256 실제 픽스처 상호 호환 · NFKC 닉네임 · 운영 가드 | `AuthCryptoParityTest` | **PASS (4/4)** | `Bottle_Universe_BE/.venv`로 생성한 실제 해시·토큰 검증 |
| 인증 9개 API 계약 · 레거시 회원 무중단 로그인 · Google/Kakao OAuth · 비활성 차단 · Refresh Family 탈취 감지 · 5스레드 동시 갱신 경합 · 90일 절대 만료 · Redis 429 Rate Limit | `AuthIntegrationTest` | **PASS (7/7)** | Testcontainers PG16 + Redis 7 |
| Phase 0 회귀(커서 4 + 오류 봉투 7 + Flyway V1/V2 승계·백필·Health·Actuator 4) | `CursorCodecTest`, `ErrorEnvelopeContractTest`, `Phase0FoundationIntegrationTest` | **PASS (15/15)** | Alembic `0007` → Flyway `V2` 무손실 백필 포함 |

**총 26/26 테스트 통과 (`BUILD SUCCESSFUL in 9s`)**

---

## 4. 정량적·보안 변화 (Before → After)

| 보안·운영 항목 | As-Is (FastAPI) | To-Be (Spring Boot) |
|---|---|---|
| 기존 회원 비밀번호/JWT 호환 | Python `pwdlib` / `PyJWT` | **100% 무중단 호환** (재가입·재해싱 0건) |
| 동시 Refresh 갱신 경합 | 무잠금(중복 발급 가능) | `SELECT ... FOR UPDATE` 직렬화 (**5스레드 중 정확히 1건만 성공**) |
| 탈취된 Refresh 재사용 방어 | 미구현 (기존 활성 토큰 잔존) | **`family_id` 전체 `REQUIRES_NEW` 즉시 폐기** |
| Refresh 절대 만료 | 미구현 (무한 슬라이딩 가능) | **90일 `absolute_expires_at` 강제 차단** |
| 인증 API Brute-Force 방어 | 미구현 | **Redis 원자적 Lua Rate Limiter (`429` + `Retry-After`)** |

---

## 5. 예상과 달랐던 점 & 코드 리뷰 반영(Hardening) 기록

- **코드 리뷰 봇(P1 5건 · P2 4건 · P3 4건) 전수 반영**:
  1. **V2 Expand/Contract 무중단 롤백 호환**: `family_id`/`absolute_expires_at`을 nullable로 유지(Java 폴백)하고 재귀 CTE로 레거시 회전 체인의 루트 `family_id`를 백필해, V2 적용 후에도 FastAPI 롤백·병행 INSERT가 100% 동작하도록 검증.
  2. **동시 Refresh Grace Window(5초) + 커넥션 1개 분리**: 동시 경합에서 패배한 요청이 5초 Grace 내 도착하면 패밀리를 폐기하지 않아 승자 토큰을 보호하고, Grace 초과 탈취 재사용만 바깥 트랜잭션·행 잠금 해제 후 별도 단일 트랜잭션으로 폐기해 Hikari 커넥션 2중 점유/교착을 제거.
  3. **Argon2id 파라미터 일치(`m=65536, t=3, p=4`) + Semaphore**: Python `pwdlib`과 동일한 비용 파라미터로 계정 열거 타이밍 오라클을 제거하고, 가상 스레드 환경 OOM 방지를 위해 동시 Argon2 실행 수를 CPU 코어 기준 `Semaphore`로 제한.
  4. **XFF 스푸핑 차단 & 이중 Rate Limit**: Tomcat `RemoteIpValve`(`server.forward-headers-strategy=native`) + `request.getRemoteAddr()`만 신뢰하고, 로그인·재발송에 정규화 이메일 해시 버킷을 추가해 분산 크리덴셜 스터핑 방어.
  5. **Pre-Account Takeover 차단 & SMTP/Actuator 정리**: 미인증 이메일 계정에 소셜 자동 연결 시 사전 등록된 비밀번호·토큰을 즉시 제거하고, `spring.mail.*` 10초 타임아웃·production SMTP 가드 및 `management.health.mail.enabled=false`를 반영.
- **검증**: 누락 테스트 6건 포함 총 **27/27 테스트 통과** (`AuthCryptoParityTest` 5/5, `AuthIntegrationTest` 7/7, Phase 0 회귀 15/15).
- **2차 보안 리뷰(CodeRabbit) 9건 반영**:
  1. `AuthRateLimitFilter`: `UrlPathHelper` 디코딩 경로를 사용해 `%73ignup` 등 URL 퍼센트 인코딩 우회 차단.
  2. `RefreshSessionRepository` / `RefreshFamilyRevoker` / `AuthService`: `pg_advisory_xact_lock` 패밀리 단위 직렬화 + 재귀 CTE `replaced_by_id` 양방향 계보 폐기(FastAPI `family_id=NULL` 병행 후손 포함) + 단일 트랜잭션 커밋 후 예외로 READ COMMITTED 스냅샷 경합과 탐지-폐기 간 유실 창 제거.
  3. `application.yml` `mail.smtp.starttls.required=true`, `AuthProperties` `.env.example` 개발 시크릿·빈 쿼리 `?` 차단, NFKC 정규화 후 닉네임 길이 검증, Kakao/Google `displayName` 100자 코드포인트 안전 절삭, 동시 `resendVerification` `FOR UPDATE` 행 잠금 및 동시 소셜 로그인 `provider+subject` 우선 복구 적용.
  4. 회귀 테스트 2건 추가 포함 총 **29/29 테스트 통과** (`./gradlew check --rerun-tasks`).

## 소셜 가입 완료 API

Google·카카오·Apple 소셜 로그인에서 신규 회원에게 닉네임이 필요하면 HTTP 422의
`error.code`는 `nickname_required`, `error.signup_token`은 10분간 유효한 가입 토큰이다.
프론트는 `POST /v1/auth/oauth/complete`에 `signup_token`과 `nickname`을 보내면 기존 로그인 응답을 받는다.

닉네임 중복(409 `nickname_already_taken`)과 입력 오류(422 `invalid_nickname` 또는
`validation_error`)는 같은 토큰으로 재시도할 수 있다. 유효하지 않거나 만료·사용된 토큰은
HTTP 400 `invalid_or_expired_signup_token`을 반환한다.

가입 토큰은 원문 대신 해시를 저장하고, 검증된 소셜 프로필 및 Apple 갱신 토큰은
가입 완료 시까지 PostgreSQL에 보관한다. 완료 요청에서는 토큰 삭제와 계정·세션 저장을
하나의 트랜잭션으로 묶는다. 만료된 대기 행은 주기적으로 삭제한다.

## Apple 로그인 및 계정 삭제 (`DELETE /v1/auth/me`) 운영·API 명세

- **외부 연동 해지 계약(Apple·Kakao 공통)**:
  - `DELETE /v1/auth/me`, 소셜 로그인/대기 토큰 저장, `/v1/auth/oauth/complete`는 모두 동일한 전역 잠금 순서(**Level 1**: 정렬된 `(provider, provider_subject)` 단위 `pg_advisory_xact_lock` → **Level 2**: `users(id) FOR UPDATE` → **Level 3**: `refresh_family` → **Level 4**: 자식 테이블)를 따른다. `deleteAccount`는 사용자 행 잠금 뒤 소셜 연결 목록이 늘어나지 않았는지 재확인하고(변경 시 잠금 해제 후 재시도), 동일 소셜 계정의 `pending_social_signups`를 모두 무효화(대기 행의 Apple refresh token은 `provider_revoke_outbox`로 이관)한 뒤 Apple `/auth/revoke`와 Kakao `/v1/user/unlink`를 모두 성공시켜야 로컬 계정 삭제를 커밋한다.
  - Apple revoke는 HTTP `200`, Kakao unlink는 HTTP `200` 또는 문서화된 `400`(`code = -101`, 이미 연결 해제)만 성공으로 처리하며, 3xx 리다이렉트(비활성화) 및 기타 상태 코드는 실패로 처리한다.
  - 일시적 장애(타임아웃·네트워크·408·429·5xx·시간 예산 초과·동시 처리 상한 초과·DB lock timeout) 시 HTTP `503` (`error.code = provider_revoke_failed`)을 반환하며 로컬 계정을 보존한다(앱에서 잠시 후 재시도 안내).
  - 서버 설정 오류(자격 증명 누락, Apple `invalid_client` 등 영구 4xx, Kakao Admin Key 오류 등) 시 서버 `ERROR` 로그(`ops.account_deletion_failed`, `ops.provider_revoke_misconfigured`)를 기록하고 HTTP `500` (`error.code = provider_revoke_misconfigured`)을 반환하며 로컬 계정을 보존한다(앱에서 고객센터 문의 안내).
  - 운영(`APP_ENV=production`)에서는 `KAKAO_CLIENT_ID`가 설정된 경우 `KAKAO_ADMIN_KEY`가 필수이며, Apple 설정 시 `APPLE_CLIENT_ID = com.bottleuniverse.app` 및 P-256(`secp256r1`) `.p8` 개인키를 기동 단계에서 검증한다.
- **탈퇴 자원 보호 및 고아 토큰 Outbox (`V7`)**:
  - 동시 탈퇴 상한(`app.auth.account-deletion.max-concurrent`, 기본 `3`), 탈퇴 전체 시간 예산(`budget-ms`, 기본 `20000ms`), 트랜잭션 로컬 `SET LOCAL lock_timeout` (`lock-timeout-ms`, 기본 `5000ms`)으로 외부 공급자 지연 시 Hikari 커넥션 풀 고갈을 차단한다.
  - 만료된 `pending_social_signups`, 로그인 DB 실패 고아 Apple 토큰, 탈퇴 시 무효화된 대기 행의 Apple 토큰은 `provider_revoke_outbox`에 내구성 있게 저장되며, 리뷰 분석 워커(`app.review.worker.enabled`)와 독립된 `AuthCleanupScheduler`가 배치 크기 상한(`batch-size`, 기본 `20`)으로 외부 revoke 성공 시에만 행을 삭제한다.
- **삭제 응답 유실 후 재요청 동작 (주의)**:
  - 서버에서 계정 삭제가 이미 커밋된 뒤 네트워크 단절 등으로 클라이언트가 `204 No Content` 응답을 받지 못해 동일 access token으로 `DELETE /v1/auth/me`를 재요청하면, 사용자가 이미 존재하지 않으므로 HTTP `401` (`error.code = invalid_access_token`)이 반환된다.
  - **중요**: 이 `401 invalid_access_token` 응답은 일반 access token 만료/무효화와 동일한 코드이므로, 클라이언트는 `401`만 보고 "탈퇴가 완료되었다"고 단정해서는 안 된다. 클라이언트는 로컬 토큰을 정리하고 재로그인(또는 refresh 시도 후 상태 확인)을 유도해 탈퇴 완료 여부를 사용자가 확인할 수 있게 해야 한다.
- **부분 폐기·장기 장애 시 운영팀 수동 완료 절차**:
  1. **장애 로그 확인**: `bottle-universe-spring-core` 로그에서 아래 마커를 조회한다(시크릿·토큰 원문은 기록되지 않는다).
     ```bash
     docker logs --since 24h bottle-universe-spring-core | grep -E "ops\.account_deletion_failed|ops\.provider_revoke_misconfigured|ops\.provider_revoke_outbox_misconfigured"
     ```
     `ops.account_deletion_failed` 로그의 `user_id`, `failed_provider`, `reason`, `http_status`, `permanent`, `apple_revoked=x/y`, `kakao_unlinked=x/y`로 어느 공급자까지 해지됐는지 확인한다.
  2. **사용자 재시도 우선(멱등)**: Apple `/auth/revoke`는 이미 폐기된 토큰 재호출 시 `200`으로 멱등이고, Kakao `/v1/user/unlink`도 이미 해제된 사용자에 `400/-101`을 성공으로 처리한다. 따라서 일시 장애 복구 후 사용자가 다시 탈퇴를 누르면 안전하게 완료된다.
  3. **장기 장애 또는 설정 오류로 지원팀이 수동 마무리해야 하는 경우**:
     - 원인 조치: `permanent=true`이면 `.env.prod`의 Apple 키(`APPLE_*`) 또는 `KAKAO_ADMIN_KEY`·Kakao Developers 허용 IP/권한을 먼저 수정하고 컨테이너를 재기동한다.
     - 연동 식별자 조회(비밀 값 출력 금지):
       ```bash
       # 대상 사용자의 소셜 연동 상태(provider, provider_subject, 토큰 보유 여부)만 확인
       psql "$DATABASE_URL" -c "SELECT provider, provider_subject, (provider_refresh_token IS NOT NULL) AS has_rt FROM social_accounts WHERE user_id = '<USER_ID>';"
       ```
     - 미완료 외부 공급자 해지(로컬 삭제 커밋 전 필수):
       - **Kakao 연결이 있는 경우** (`provider = 'kakao'`): 반드시 먼저 EC2에서 `.env.prod`의 `KAKAO_ADMIN_KEY`로 `POST https://kapi.kakao.com/v1/user/unlink` (`target_id_type=user_id&target_id=<KAKAO_SUBJECT>`)를 호출해 **HTTP `200` 또는 `400` (`code = -101`)** 성공 응답을 확인한 뒤에만 아래 로컬 삭제를 진행한다. 확인된 `<KAKAO_SUBJECT>` 목록을 아래 SQL의 `v_unlinked_kakao_subjects`에 기입한다.
       - **Apple 미해지 시** (`apple_revoked=0/1`): 설정 복구 후 아래 SQL의 원자적 CTE가 Apple 토큰을 `provider_revoke_outbox`로 이관하면, 커밋 후 `AuthCleanupScheduler`가 정상 `200`으로 소진하는지 확인한다(`SELECT id, provider, attempts, last_error_reason, next_attempt_at FROM provider_revoke_outbox;`).
     - 로컬 계정 삭제 커밋 (재시도가 불가능해 DB에서 직접 마무리하는 경우에만 사용 — `AuthService.deleteAccount`와 동일한 **Level 1 `social_identity` 정렬 잠금 → Level 2 `users FOR UPDATE` → 연결 목록·Kakao unlink 확인 불일치 시 `RAISE EXCEPTION` 즉시 중단 → 원자적 Outbox CTE 이관** 순서 준수):
       ```sql
       -- <USER_ID>와 unlink 성공(200 또는 400/-101)을 확인한 Kakao subject 목록을 치환해 실행한다.
       -- Kakao 연결이 없는 계정은 v_unlinked_kakao_subjects := ARRAY[]::TEXT[] 로 둔다.
       BEGIN;
       SET LOCAL lock_timeout = '5000ms';

       DO $$
       DECLARE
           v_user_id CONSTANT TEXT := '<USER_ID>';
           v_unlinked_kakao_subjects CONSTANT TEXT[] := ARRAY['<KAKAO_SUBJECT>'];
           v_locked_keys TEXT[];
           v_actual_keys TEXT[];
           v_key TEXT;
           v_missing_kakao TEXT;
           v_user_exists INTEGER;
           v_deleted_pending BIGINT;
           v_enqueued_outbox BIGINT;
       BEGIN
           -- 1) Level 1: 사전 조회한 정렬 (provider, provider_subject) 단위 advisory lock을 순차 획득
           SELECT COALESCE(array_agg(identity_key ORDER BY provider, provider_subject), ARRAY[]::TEXT[])
             INTO v_locked_keys
           FROM (
               SELECT DISTINCT provider, provider_subject, provider || ':' || provider_subject AS identity_key
               FROM social_accounts
               WHERE user_id = v_user_id
               ORDER BY provider ASC, provider_subject ASC
           ) s;

           FOR v_key IN
               SELECT u.k
               FROM unnest(v_locked_keys) WITH ORDINALITY AS u(k, ord)
               ORDER BY u.ord
           LOOP
               PERFORM pg_advisory_xact_lock(hashtextextended('social_identity:' || v_key, 0));
           END LOOP;

           -- 2) Level 2: users 행 배타 잠금
           SELECT 1 INTO v_user_exists FROM users WHERE id = v_user_id FOR UPDATE;
           IF v_user_exists IS NULL THEN
               RAISE NOTICE 'User % already deleted', v_user_id;
               RETURN;
           END IF;

           -- 3) 잠금 확보 후 연결 목록 재확인 — 잠금 대상과 불일치하면 예외로 즉시 트랜잭션 중단
           SELECT COALESCE(array_agg(identity_key ORDER BY provider, provider_subject), ARRAY[]::TEXT[])
             INTO v_actual_keys
           FROM (
               SELECT DISTINCT provider, provider_subject, provider || ':' || provider_subject AS identity_key
               FROM social_accounts
               WHERE user_id = v_user_id
               ORDER BY provider ASC, provider_subject ASC
           ) s;

           IF v_actual_keys <> v_locked_keys THEN
               RAISE EXCEPTION 'Social identities changed before user lock (locked=%, actual=%). Aborting; re-run from start.',
                   v_locked_keys, v_actual_keys;
           END IF;

           -- 3-1) 현재 계정에 연결된 모든 Kakao subject가 사전에 unlink 성공(200 또는 400/-101) 확인됐는지 검증
           SELECT provider_subject INTO v_missing_kakao
           FROM social_accounts
           WHERE user_id = v_user_id
             AND provider = 'kakao'
             AND NOT (provider_subject = ANY(v_unlinked_kakao_subjects))
           LIMIT 1;

           IF v_missing_kakao IS NOT NULL THEN
               RAISE EXCEPTION 'Kakao unlink (HTTP 200 or 400/-101) not confirmed for subject=%. Unlink first before committing.',
                   v_missing_kakao;
           END IF;

           -- 4) 대기 가입 행 삭제 + 대기/미폐기 Apple 토큰을 단일 원자 CTE로 provider_revoke_outbox에 이관
           WITH target_socials AS (
               SELECT provider, provider_subject, provider_refresh_token
               FROM social_accounts
               WHERE user_id = v_user_id
           ),
           deleted_pending AS (
               DELETE FROM pending_social_signups p
               USING target_socials s
               WHERE p.provider = s.provider
                 AND p.provider_subject = s.provider_subject
               RETURNING p.provider, p.provider_refresh_token
           ),
           apple_tokens AS (
               SELECT DISTINCT btrim(provider_refresh_token) AS token_value
               FROM deleted_pending
               WHERE provider = 'apple'
                 AND provider_refresh_token IS NOT NULL
                 AND btrim(provider_refresh_token) <> ''
               UNION
               SELECT DISTINCT btrim(provider_refresh_token) AS token_value
               FROM target_socials
               WHERE provider = 'apple'
                 AND provider_refresh_token IS NOT NULL
                 AND btrim(provider_refresh_token) <> ''
           ),
           enqueued AS (
               INSERT INTO provider_revoke_outbox (provider, token_value)
               SELECT 'apple', token_value
               FROM apple_tokens
               RETURNING id
           )
           SELECT (SELECT count(*) FROM deleted_pending),
                  (SELECT count(*) FROM enqueued)
             INTO v_deleted_pending, v_enqueued_outbox;

           -- 5) users 행 삭제 (ON DELETE CASCADE로 연관 데이터 일괄 삭제)
           DELETE FROM users WHERE id = v_user_id;
           RAISE NOTICE 'Deleted user %, pending_deleted=%, apple_outbox_enqueued=%',
               v_user_id, v_deleted_pending, v_enqueued_outbox;
       END $$;

       COMMIT;
       ```
       커밋 후 `AuthCleanupScheduler`가 `provider_revoke_outbox`의 토큰을 `200`으로 소진하는지 `SELECT id, provider, attempts, last_error_reason, next_attempt_at FROM provider_revoke_outbox;`로 확인한다.
- **기존 Apple 연결 중 `provider_refresh_token`이 없는 계정 수동 철회 안내**:
  - `V5` 마이그레이션 이전 또는 수동 복구/다운그레이드 등으로 `social_accounts.provider_refresh_token`이 비어 있는 Apple 연결 계정은 서버가 Apple `/auth/revoke`를 호출할 수 없다. 해당 사용자는 탈퇴 후 iPhone `설정 → Apple 계정 → Apple로 로그인 → Bottle Universe → Apple 계정 사용 중단`에서 직접 연결을 철회하도록 운영·고객지원 가이드로 안내한다.

## 소셜 이메일 자동 연결 차단 (B2)

- **정책**: 새 소셜 로그인(Google·Kakao·Apple)에서 `(provider, provider_subject)`로 연결된 계정이 없을 때, 공급자가 `email_verified=true`를 주장하더라도 이메일 일치만으로 기존 계정에 자동 연결하지 않는다.
- **공급자별 신뢰 가능 이메일 기준 및 롤링 배포 버전 격리 (`V8`)**:
  - **Google**: `email_verified=true`이면서 `@gmail.com` 주소이거나 Google Workspace `hd` 클레임이 이메일 도메인과 일치하는 경우에만 신뢰한다. `hd` 없는 외부 도메인 개인 Google 계정은 공급자가 현재 메일함 소유권을 보장하지 않으므로 `email_verified=false`와 동일하게 처리한다(이메일 조회·`409`·자동 연결·미인증 예약 해제 모두 수행하지 않고 `users.email = NULL` 독립 계정 생성).
  - **Kakao**: `is_email_valid=true && is_email_verified=true`이면서 Kakao가 직접 1:1 발급·운영하는 `@kakao.com` 주소만 신뢰한다. 외부 도메인(`@naver.com`, `@gmail.com`, 기업 도메인 등)은 최초 인증 이후 외부 메일함 소유권 변경을 Kakao가 통제하지 않으므로 `email_verified=false`와 동일하게 `users.email = NULL` 독립 계정으로 처리한다.
  - **Apple**: Apple ID 토큰의 `email_verified=true` 클레임을 신뢰하며, 비공개 릴레이(`@privaterelay.appleid.com`)는 고유 주소별로 독립 계정이 생성되고 재로그인 시 `(apple, sub)`로 정상 로그인된다.
  - **롤링 배포 호환 (`V8__pending_social_signups_email_trust_version.sql`)**: `pending_social_signups.email_trust_version`(`SMALLINT`, 기본 `NULL`) 컬럼을 추가하고 새 코드만 현재 버전(`2`)을 기록한다. 롤링 배포 중 구버전이 생성한 행(`email_trust_version IS NULL` 또는 `< 2`)은 Google·Kakao에 한해 `/v1/auth/oauth/complete`에서 `email_verified=false`로 강등한다(Apple 기준은 동일하므로 유지).
- **미인증 이메일 단독 계정 예약 해제 (Email Squatting 방어)**:
  - 신뢰 가능한 소셜 이메일이 기존 계정과 겹쳤을 때, 기존 계정이 **이메일 미인증(`is_email_verified = false`)이고 소셜 연결(`social_accounts`)도 없는 단독 계정**이면 소셜 쪽이 주소 소유를 입증한 것으로 간주한다.
  - 같은 트랜잭션·동일 잠금 순서(Level 1 `social_identity` → Level 2 `users FOR UPDATE` → Level 4 `email_verifications`/`refresh_sessions`) 안에서 닉네임 중복 검사보다 먼저 미인증 계정의 미사용 인증 토큰과 세션을 폐기하고 `email = NULL, password_hash = NULL, nickname/nickname_key = '~<sha256_19>', is_active = false`로 이메일과 닉네임 예약을 함께 해제한 뒤, **기존 계정에 연결하지 않고 완전히 새로운 소셜 계정**을 생성한다(비밀번호·세션·ID 승계 없음, 같은 닉네임 재사용 가능; 제3자의 닉네임과 충돌 시 트랜잭션 전체 롤백).
  - 반대로 이메일 인증이 완료됐거나(`is_email_verified = true`) 소셜 연결이 존재하는 기존 계정과의 충돌은 `409 account_exists_with_different_method`를 반환한다.
- **오류 계약 (`409 Conflict`, `Cache-Control: no-store`)**:
  ```json
  {
    "error": {
      "code": "account_exists_with_different_method",
      "message": "An account with this email already exists; sign in with your existing method",
      "existing_providers": ["google"]
    }
  }
  ```
  - `error.existing_providers`: 기존 계정에 등록된 로그인 수단 종류만 정렬해 반환한다(`"apple"`, `"email"`, `"google"`, `"kakao"`). 이메일·닉네임·사용자 ID 등 개인정보는 절대 포함하지 않는다.
  - 동시 가입 `INSERT` 경합은 `INSERT ... ON CONFLICT DO NOTHING RETURNING id`로 처리하고, `org.hibernate.engine.jdbc.spi.SqlExceptionHelper` 로거를 `OFF`로 고정하며, `GlobalExceptionHandler`에서도 DB 예외는 `sql_state`, 제약명, `request_id` 등 값 없는 메타데이터만 기록하고 원인 메시지(`DETAIL`)를 출력하지 않아 이메일 PII가 서버 로그에 남지 않도록 차단한다.
- **Apple 로그인 preflight·고아 토큰·`/oauth/complete` 409 경계**:
  - **Apple preflight 잠금 대기**: `preflightSocialLogin`은 `(provider, subject)` 존재를 먼저 확인하고, 미연결인 경우에만 `SET LOCAL lock_timeout`(기본 `5000ms`) 아래 `users(email) FOR UPDATE`로 진행 중인 탈퇴 트랜잭션을 기다린 뒤 충돌 여부를 판단한다. 탈퇴가 5초 이내 커밋되면 헛된 `409` 없이 신규 Apple 가입으로 진행하며, 잠금 시간 초과 시에는 `409`를 합성하지 않고 Apple 일회용 인가 코드를 소모하지 않은 채 재시도 가능한 `503 auth_temporarily_unavailable` (`Cache-Control: no-store`, `Retry-After: 5`)을 반환한다(탈퇴 경로의 `503 provider_revoke_failed`와 분리).
  - **직접 Apple 로그인 이중 장애 경계**: Apple 코드 교환 뒤 DB 단계에서 `409`/`403` 등이 발생하면 새 Apple refresh token을 즉시 폐기하고, 실패 시 `provider_revoke_outbox`에 영속화한다. 드물게 Apple API와 DB가 동시에 장애여 두 경로가 모두 실패하면 토큰 원문을 남기지 않고 `ERROR` 로그(`ops.provider_revoke_outbox_enqueue_failed`)만 기록하며 원래의 `409`/`403` 응답을 그대로 반환한다(이 경우 사용자는 iOS `설정 → Apple 계정 → Apple로 로그인 → Bottle Universe → Apple 계정 사용 중단`으로 수동 철회 가능).
  - **`/v1/auth/oauth/complete` 409 경계**: 대기 가입 완료 시점에 이메일 충돌(`409 account_exists_with_different_method`)이 발생하면(정상 경로 및 `DataIntegrityViolationException` 복구 분기 모두) 닉네임 변경 재시도로는 해소될 수 없는 종결 충돌이므로, 동일 트랜잭션에서 `pending_social_signups` 행을 삭제한 상태를 유지하면서 Apple refresh token이 있으면 `provider_revoke_outbox`에 원자적으로 이관해 커밋한 뒤 `409`를 반환한다(반면 `409 nickname_already_taken`·`422 invalid_nickname`은 기존처럼 롤백해 같은 `signup_token` 재시도를 허용).
- **기존 데이터 마이그레이션 및 계정 존재 여부 노출(열거) 위험**:
  - 이미 `(provider, provider_subject)`로 연결된 기존 사용자는 `social_accounts` 조회로 바로 로그인되므로 영향이 없다(운영 DB 실측: 총 2명, 복수 소셜/이메일+소셜 복합 계정 0건 → 데이터 마이그레이션 불필요).
  - `409`는 공급자가 현재 메일함 소유권을 보장하는 신뢰 이메일(`@gmail.com`/일치 `hd`, `@kakao.com`, Apple `email_verified=true`)에만 반환되므로 임의 이메일 탐색이 불가능하고, 미인증·외부 도메인 이메일은 `409`를 유발하지 않는다. 응답에는 수단 종류만 담고 PII·활성/정지 상태는 노출하지 않으며 `Cache-Control: no-store`와 Redis IP Rate Limit이 적용된다.
