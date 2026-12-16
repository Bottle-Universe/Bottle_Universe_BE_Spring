# ADR-0004: 무중단 인증 호환성 확보 및 Refresh Token Family 탈취 방어 설계

- **상태**: Accepted (Phase 1 구현 및 Testcontainers 검증 완료)
- **작성일**: 2026-12-16
- **관련 Phase**: Phase 1 (`phase/1-auth-security`)
- **관련 문서**: [MIGRATION_PLAN.md](../migration/MIGRATION_PLAN.md) (§6·§8 함정 5), [02-phase1-auth-security.md](../logs/02-phase1-auth-security.md)

---

## 1. 컨텍스트 (Context)

기존 FastAPI 백엔드(`Bottle_Universe_BE`)에는 실사용 중인 이메일·Google·Kakao 인증 계약(9개 엔드포인트)과 `users` / `social_accounts` / `email_verifications` / `refresh_sessions` 데이터가 존재한다.

1. **하위 호환성 제약**:
   - 기존 회원의 `users.password_hash`는 Python `pwdlib`가 생성한 접두사 없는 순수 PHC 문자열(`$argon2id$v=19$m=65536,t=3,p=4$...`)이다.
   - 기존 발급된 Access Token은 PyJWT가 `JWT_SECRET`의 **Raw UTF-8 바이트**로 서명한 HS256 JWT(`sub`, `type="access"`, `iat`, `exp`)이다.
   - Expo 프론트엔드(`src/auth/session.ts`)는 Optional Auth 경로에서도 만료 토큰이 전달되면 익명 폴백이 아닌 `401 invalid_access_token`을 받아 자동 갱신을 수행한다.
2. **기존 FastAPI의 미완성 보안 과제 (`backend-status-and-roadmap.md` §3)**:
   - Refresh 회전 시 동시 갱신 잠금(`FOR UPDATE`)이 없어 레이스 컨디션에서 중복 토큰이 발급될 수 있었다.
   - 이미 회전·폐기된 Refresh Token이 재사용(토큰 탈취 징후)되어도 기존 활성 세션을 무효화하지 않았다.
   - 슬라이딩 30일 만료만 있어 무한 연장 가능했으며, 90일 절대 만료와 인증 엔드포인트 Rate Limiting이 부재했다.

---

## 2. 결정 (Decision)

### 2.1 암호화·JWT·필터 100% 무중단 호환
- **Argon2id**: Spring Security `DelegatingPasswordEncoder`(`{argon2}` 접두사 요구) 대신 `Argon2PasswordEncoder`(BouncyCastle `bcprov-jdk18on`)를 단독 사용해 접두사 없는 순수 PHC 문자열을 직접 생성·검증한다. PHC 헤더에 담긴 `m/t/p` 파라미터를 자동 파싱하므로 Python `pwdlib` 해시를 재해싱 없이 즉시 검증한다.
- **HS256 JWT**: `JWT_SECRET`을 Base64 디코딩하지 않고 `StandardCharsets.UTF_8` 바이트로 직접 HMAC-SHA256 키를 생성한다.
- **Optional Auth 401 엄격 분기**: `JwtAuthenticationFilter`는 공개/토큰 발급 경로를 제외한 모든 경로에서 `Authorization` 헤더가 **없을 때만** 익명 통과시키고, 헤더가 **존재하면서 검증 실패하면 즉시 `401 invalid_access_token`**, 비활성 회원이면 **`403 user_unavailable`**을 반환한다.

### 2.2 Refresh Session Family 탈취 감지 + 패밀리 직렬화 + Grace Window(5초)
- Flyway `V2__refresh_session_family_and_security.sql`은 Expand/Contract 패턴으로 `family_id`, `absolute_expires_at`을 nullable 추가하고, 재귀 CTE로 기존 회전 체인의 루트 `family_id`까지 백필하여 FastAPI 롤백·병행 운영 시에도 INSERT 호환을 유지한다.
- `/v1/auth/refresh`는 먼저 `ix_refresh_sessions_replaced_by_id` 부분 인덱스를 타는 `replaced_by_id` 역추적 재귀 CTE(`resolveRootFamilyId`, PostgreSQL `CYCLE` 보호)로 루트 패밀리 키를 구한 뒤 PostgreSQL 트랜잭션 범위 advisory lock(`pg_advisory_xact_lock(hashtextextended('refresh_family:' || :familyId, 0))`)을 획득하고 `FOR UPDATE` 행 잠금을 수행한다. Spring 트래픽 내 동시 회전(`R2→R3`)과 지연된 선조 토큰 재사용(`R1`) 폐기는 READ COMMITTED 스냅샷 경합 없이 패밀리 단위로 직렬화된다. *(단, FastAPI와 동시 active-active 쓰기 시에는 FastAPI 경로가 advisory lock을 획득하지 않으므로, 쓰기 컷오버는 단일 리더 전환을 권장한다.)*
- 이미 회전된 토큰이 재제출되었을 때 `revoked_at`으로부터 **5초 Grace Window** 이내면 동시 탭/모바일 재시도로 간주해 패밀리를 유지한 채 `401`만 반환한다. Grace Window 초과 시에는 동일 트랜잭션(커넥션 1개, advisory lock 보유) 내에서 재귀 CTE(`revokeActiveLineage`)로 `family_id` 일치 행과 FastAPI 병행 중 `family_id = NULL`로 이어진 `replaced_by_id` 계보 전체를 원자적으로 폐기·커밋한 뒤 트랜잭션 밖에서 `401 invalid_refresh_token`을 반환한다.
- 미인증 이메일 계정에 검증된 소셜 계정이 자동 연결될 때는 기존 비밀번호 해시와 미사용 토큰을 즉시 제거해 Pre-Account Takeover를 차단한다.

### 2.3 외부 I/O 트랜잭션 분리 & Redis Lua Rate Limiting
- OAuth 코드 교환(`RestClient`, 5s/10s 타임아웃)과 SMTP 메일 발송은 `TransactionTemplate` 경계 밖에서 실행하여 외부 지연이 HikariCP DB 커넥션을 점유하지 않게 한다.
- 인증 민감 엔드포인트(가입·재발송·인증·로그인·OAuth·갱신)는 Redis 원자적 Lua 스크립트(`INCR` + 첫 요청 `EXPIRE` + `TTL`)로 IP당 요청률을 제한하고, 초과 시 `429 rate_limit_exceeded` + `Retry-After`를 반환한다. Redis 장애 시에는 Fail-Open으로 인증 전면 장애를 방지한다.

---

## 3. 대안 비교 (Alternatives Considered)

| 항목 | 채택안 | 기각 대안 및 기각 사유 |
|---|---|---|
| 비밀번호 마이그레이션 | 순수 PHC `$argon2id$` 직접 검증 | 로그인 시 강제 비밀번호 재설정(UX 치명적) / `{argon2}` 접두사 일괄 UPDATE(기존 FastAPI 롤백 불가) |
| 탈취 시 Family 폐기 트랜잭션 | 패밀리 `pg_advisory_xact_lock` + 단일 트랜잭션 내 계보 폐기 커밋 후 밖에서 예외 | 동일 트랜잭션 내 UPDATE 후 예외(롤백으로 폐기 취소) / 별도 트랜잭션 분리(탐지~폐기 사이 크래시 유실·동시 회전 경합) |
| Rate Limit 구현 | Redis 원자적 Lua 스크립트 | JVM 인메모리 Map(멀티 인스턴스 불일치) / Redis `INCR`+`EXPIRE` 2회 왕복(중간 장애 시 영구 키 잔존) |

---

## 4. 결과 및 트레이드오프 (Consequences)

- **장점**:
  - 기존 회원은 재가입·비밀번호 재설정·강제 로그아웃 없이 Spring Boot로 무중단 전환 가능하다(`AuthCryptoParityTest`, `AuthIntegrationTest`로 실제 Python `pwdlib`/`PyJWT` 픽스처 검증 완료).
  - 탈취 토큰 재사용 시 정상 사용자의 최신 토큰까지 즉시 무효화되어 세션 하이재킹 피해 창을 최소화한다.
  - 5개 동시 갱신 요청 경합에서도 정확히 1건만 성공하고 중복 세션이 생성되지 않는다.
- **트레이드오프 / 유의점**:
  - 동시 네트워크 재시도는 5초 Grace Window로 보호하되, 5초를 초과한 지연 재시도는 탈취 징후로 간주해 계보 전체를 폐기하므로 재로그인이 필요하다.
