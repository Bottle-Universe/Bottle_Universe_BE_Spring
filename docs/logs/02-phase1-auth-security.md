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
  - `DELETE /v1/auth/me`는 `users` 행을 `FOR UPDATE`로 먼저 잠근 뒤 Apple `/auth/revoke`와 Kakao `/v1/user/unlink`를 모두 성공시켜야 로컬 계정 삭제를 커밋한다.
  - 일시적 장애(타임아웃·네트워크·429·5xx) 시 HTTP `503` (`error.code = provider_revoke_failed`)을 반환하며 로컬 계정을 보존한다(앱에서 잠시 후 재시도 안내).
  - 서버 설정 오류(자격 증명 누락, Apple `invalid_client` 등 영구 4xx, Kakao Admin Key 오류 등) 시 서버 `ERROR` 로그(`ops.provider_revoke_misconfigured`)를 기록하고 HTTP `500` (`error.code = provider_revoke_misconfigured`)을 반환하며 로컬 계정을 보존한다(앱에서 고객센터 문의 안내).
  - Kakao에서 이미 연결 해제된 사용자(`HTTP 400`, `code = -101`)는 멱등 성공으로 처리한다.
  - 운영(`APP_ENV=production`)에서는 `KAKAO_CLIENT_ID`가 설정된 경우 `KAKAO_ADMIN_KEY`가 필수이며, Apple 설정 시 `APPLE_CLIENT_ID = com.bottleuniverse.app` 및 P-256(`secp256r1`) `.p8` 개인키를 기동 단계에서 검증한다.
- **삭제 응답 유실 후 재요청 동작**:
  - 서버에서 계정 삭제가 이미 커밋된 뒤 네트워크 단절 등으로 클라이언트가 `204 No Content` 응답을 받지 못해 동일 access token으로 `DELETE /v1/auth/me`를 재요청하면, 사용자가 이미 존재하지 않으므로 HTTP `401` (`error.code = invalid_access_token`)이 반환된다. 클라이언트는 이 경우 로컬 세션을 정리하고 탈퇴 완료·재로그인 화면으로 전환한다.
- **기존 Apple 연결 중 `provider_refresh_token`이 없는 계정 수동 철회 안내**:
  - `V5` 마이그레이션 이전 또는 수동 복구/다운그레이드 등으로 `social_accounts.provider_refresh_token`이 비어 있는 Apple 연결 계정은 서버가 Apple `/auth/revoke`를 호출할 수 없다. 해당 사용자는 탈퇴 후 iPhone `설정 → Apple 계정 → Apple로 로그인 → Bottle Universe → Apple 계정 사용 중단`에서 직접 연결을 철회하도록 운영·고객지원 가이드로 안내한다.
