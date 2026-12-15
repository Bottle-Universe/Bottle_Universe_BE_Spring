# 01. Phase 0 — 프로젝트 스캐폴딩, DB 기준선 승계 및 공통 인프라 구축 작업 일지

- **작업 기간**: 2026-12-15
- **대상 브랜치 / 커밋**: `phase/0-foundation-flyway` *(로컬 초기화 완료)*
- **관련 문서**:
  - 마스터 계획서: [MIGRATION_PLAN.md](../../migration/MIGRATION_PLAN.md) (§7 Phase 0)
  - ADR: [ADR-0002](../adr/0002-persistence-and-flyway-migration-strategy.md)
  - 트러블슈팅: [01-testcontainers-docker29-api-version.md](../troubleshooting/01-testcontainers-docker29-api-version.md)

---

## 1. 이번 단계의 목표 및 완료 기준 (DoD)

- [x] Java 21 + Spring Boot 3.4.5 + Gradle 8.14(Kotlin DSL) 기반 구축 및 Virtual Threads 활성화 (`app.bottleuniverse` 네임스페이스)
- [x] `V1__baseline_from_alembic_0007.sql` 작성 — 빈 DB 구축 및 기존 Alembic `0007` DB의 `baseline-on-migrate` 무손실 승계 검증
- [x] FastAPI v0.2 호환 공통 오류 봉투(`{"error":{"code","message","fields"}}`), `422 validation_error` 매핑 및 민감 입력 마스킹 구현
- [x] 3종 `CursorCodec`(도감 JSON 배열형, 리뷰/스캔 시각|UUID형, 보관함 시각|키형) 구현 및 Python 동치성 검증
- [x] PostgreSQL 16(`pgvector/pgvector:pg16`) + Redis 7(`redis:7-alpine`) Docker Compose 및 Testcontainers 통합 테스트 베이스 구축
- [x] Spring Actuator + Micrometer Prometheus + ECS 구조화 로깅 + BizRouter AI 게이트웨이 설정 바인딩 완료
- [x] `./gradlew check` 전수 통과 및 `GET /health` FastAPI 계약 호환성 검증

---

## 2. 확정된 초기 아키텍처 결정

| 항목 | 확정값 | 비고 |
|---|---|---|
| Java 패키지 네임스페이스 | `app.bottleuniverse` | 도메인 중심 모듈러 모놀리스 구조 |
| 캐시/인프라 도입 시점 | Phase 0부터 Caffeine(L1) + Redis 7(L2) 동시 세팅 | Phase 1 Rate Limit, Phase 2·3 캐시 즉시 활용 |
| AI 호출 게이트웨이 | **BizRouter** (`app.ai.gateway.provider=bizrouter`) | 기존 `REVIEW_ANALYSIS_BASE_URL` / `BIZROUTER_API_KEY` 호환 유지 |

---

## 3. 주요 구현 내역 (파일·클래스·스키마 단위)

### 3.1 스키마 / 인프라 구성
- `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, Gradle 8.14 Wrapper (`./gradlew`):
  - Java 21 Toolchain, Spring Boot 3.4.5, JPA + QueryDSL 5.1.0(`jakarta`), Flyway(PostgreSQL), Redis + Caffeine, Resilience4j 2.2.0, Actuator + Prometheus, Testcontainers BOM 1.21.4
  - macOS Colima 소켓 자동 감지 및 Docker Engine 29+ 대응(`systemProperty("api.version", "1.44")`)
- `docker-compose.yml`, `.env.example`, `src/main/resources/application.yml`:
  - `spring.threads.virtual.enabled=true`, `open-in-view=false`, `ddl-auto=validate`, `SNAKE_CASE` 직렬화, UTC 타임존
  - `aiVision` / `aiEnrich` / `aiReviewAnalysis` Resilience4j CircuitBreaker·Bulkhead·TimeLimiter 정책 사전 구성
- `src/main/resources/db/migration/V1__baseline_from_alembic_0007.sql`:
  - Alembic `0001_auth` ~ `0007_products_country_name` 최종 상태와 1:1 일치하는 **11개 테이블, 1개 Materialized View(`product_term_stats`), 1개 트리거 함수(`catalog_search_document`), 모든 CHECK/UNIQUE/GIN/Partial Index** 반영

### 3.2 공통 계층 & 시스템 API
- `app.bottleuniverse.common.error.{ErrorCode, ApiException, ErrorResponse, GlobalExceptionHandler}`:
  - 기존 `bottleuniverse/errors.py`의 30+ 오류 코드 1:1 매핑
  - 검증 예외(`@Valid`, `@RequestParam`, Jackson `UnrecognizedPropertyException`/`InvalidFormatException` 등)를 **HTTP 422 `validation_error`**로 통합하고, `camelCase` 필드명을 `snake_case` `location` 배열로 변환하며 입력 원문(`rejectedValue`)을 원천 차단
  - 미처리 500 예외에도 허용된 CORS Origin 헤더 부착
- `app.bottleuniverse.common.cursor.CursorCodec`:
  - 도감(`[name, id]`), 리뷰·스캔(`iso_datetime|uuid`), 보관함(`iso_datetime|product_id`) 3종 커서 Base64URL 무패딩 인코딩·디코딩 및 타임존 없는 naive timestamp 거절(`400 invalid_cursor`)
- `app.bottleuniverse.config.{SecurityConfig, CacheConfig, CorsProperties, AiProperties}`:
  - Stateless Security 체인(인증 실패 시 `401 missing_access_token` 오류 봉투 반환), Caffeine L1 + Redis L2 `CacheManager` 분리 구성
- `app.bottleuniverse.system.HealthController`:
  - `GET /health`에서 `products` 활성 건수(`WHERE is_active = true`) 기반 `ok` / `degraded` (`catalog_empty` / `catalog_unavailable`) 응답

---

## 4. 호환성 및 정합성 검증 결과 (`./gradlew check`)

| 검증 항목 | 검증 클래스 | 결과 | 비고 |
|---|---|---|---|
| 3종 커서 인코딩·Python 동치성·오류 거절 | `CursorCodecTest` | **PASS (4/4)** | Python `json.dumps`/`isoformat(+00:00)` 생성 커서 디코딩 검증 |
| 오류 봉투·422 검증·민감정보 비노출·CORS 500·401 | `ErrorEnvelopeContractTest` | **PASS (7/7)** | `short-secret-pw` 등 입력 원문 미노출 및 `fields[].location` snake_case 검증 |
| Flyway V1 11개 테이블/MV/트리거/CHECK, Alembic 0007 `baseline-on-migrate`, `/health`, Redis, Actuator/Prometheus, BizRouter | `Phase0FoundationIntegrationTest` | **PASS (4/4)** | 실제 Testcontainers `pgvector/pgvector:pg16` + `redis:7-alpine` (총 5s) |

**총 15/15 테스트 통과 (`BUILD SUCCESSFUL`)**

---

## 5. 예상과 달랐던 점 & 트러블슈팅 요약

- **이슈 1**: macOS Colima(Docker Engine 29.5.2, 최소 API 1.40) 환경에서 Testcontainers 1.20.6(`docker-java` 기본 API 1.32)이 `Status 400: client version 1.32 is too old`로 실패 → Testcontainers BOM `1.21.4` + `systemProperty("api.version", "1.44")` 적용으로 해결 ([상세 기록](../troubleshooting/01-testcontainers-docker29-api-version.md)).
- **이슈 2**: Spring Boot 3.4 테스트 컨텍스트에서는 Prometheus export가 기본 비활성화되어 `/actuator/prometheus`가 `404` 반환 → `application-test.yml`에 `management.prometheus.metrics.export.enabled: true` 명시로 해결.

---

## 6. 면접·이력서 한 줄 요약 (Takeaway)

- **이력서 불릿 초안**: "기존 FastAPI/PostgreSQL 16 운영 스키마(Alembic 7개 리비전, 11개 테이블·MV·GIN/트리거)를 무손실 Flyway 베이스라인(`V1`)과 422 오류 봉투·3종 커서 코덱 계약 테스트로 100% 호환 승계하고, Testcontainers(PG16·Redis 7) 기반 검증 파이프라인을 구축함."
