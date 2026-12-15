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

## 5. 예상과 달랐던 점 & 개선 기록

- `AuthProperties.assertSafe(env)`가 인자로 받은 `env` 대신 필드 `appEnv`를 참조해 개발 기본 Kakao HTTP URL을 production 검증에 섞는 버그를 단위 테스트(`AuthCryptoParityTest`)가 즉시 포착하여 `redirectUrisFor(provider, env)` 오버로드로 수정했다.
- Java `record`의 `boolean emailVerified` 필드는 Jackson `SNAKE_CASE` 전략에서 `email_verified`로 직렬화되므로, FastAPI 계약 `is_email_verified`를 지키기 위해 `UserResponse`에 `@JsonProperty("is_email_verified")`를 명시했다.
