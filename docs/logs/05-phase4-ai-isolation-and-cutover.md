# Phase 4 작업 일지: 하이브리드 검색(`Matcher`) · AI 마이크로서비스 격리 · Resilience4j · 긴 리뷰 워커 · 39개 API 완결

- **작업 기간**: 2026-12-16
- **브랜치**: `phase/4-ai-isolation`
- **관련 ADR / 벤치마크**: [ADR-0001](../adr/0001-hybrid-architecture-spring-core-python-ai.md), [Benchmark-03](../benchmarks/03-end-to-end-load-and-chaos-test.md)

---

## 1. 구현 범위 (잔여 6개 엔드포인트 + V4 + 워커 + Python 3.10 AI 서비스)

### 1.1 Flyway `V4__product_flavors_3d_coordinates.sql`
- `flavor_models` 및 `product_flavors` 테이블을 추가해 3D 향미 좌표를 조회 시점 실시간 LLM+UMAP 계산에서 **사전 계산 영속화 조인**으로 전환.

### 1.2 하이브리드 라벨 검색 & 매칭 엔진 (`lookup/`)
- `TextNormalizer`: `normalize.py` 1:1 이식(`TOKEN_ALIAS` 13종 → 재분할 → `NOISE_TOKENS` 21종, CJK 유지).
- `SequenceMatcher`: Python `difflib.SequenceMatcher` Ratcliff/Obershelp 알고리즘 정밀 이식.
- `LookupMatcher`: 전역 `product_term_stats` DF/IDF 기반 TF-IDF 코사인 + `0.6*Jaccard + 0.4*SequenceMatcher` + 5종 속성 소프트 리랭크(`producer/age/vintage/abv/cask`).
- `HybridLookupService` + `CatalogTermStatsRefresher`: `REPEATABLE READ` GIN FTS + `search_tokens &&` 검색, 5가지 판정(`HIT/AMBIGUOUS/LOW_CONFIDENCE/ENRICHED/MISS`), `saveWeb` 시 비동기 디바운스 `REFRESH MATERIALIZED VIEW CONCURRENTLY`.

### 1.3 Resilience4j 장애 격리 & Python 3.10 AI 마이크로서비스 (`infra/ai/`, `python-ai/`)
- `HttpPythonAiGateway`: `aiVision`, `aiEnrich`, `aiReviewAnalysis` CircuitBreaker + Bulkhead + 명시적 커넥션/리드 타임아웃 + `X-Internal-Token` 인증 + 우아한 폴백(`StubFlavorVectorizer`, 힌트 추출, `MISS`).
- `python-ai/`: `python:3.10-slim` 고정 Dockerfile(Numba/UMAP 3.10/3.11 직렬화 충돌 근본 해결), **BizRouter** 게이트웨이(`BIZROUTER_BASE_URL`, `BIZROUTER_API_KEY`, `REVIEW_ANALYSIS_MODEL=anthropic/claude-opus-5.5`, `X-Title: bottle-universe-review-analysis`) 연동, `docker-compose.yml` 통합.

### 1.4 잔여 엔드포인트 & 긴 리뷰 비동기 워커
- `POST /lookup`, `POST /scan`(Optional Auth + `scan_histories` 저장), `POST /scan_base64`(data URL 프리픽스 제거), `POST /flavor/vectorize`, `POST /flavor/position`, `GET /health`(AI 상태 비차단 결합).
- `LongReviewAnalysisWorker` + `ReviewEvidenceGrounder`: `FOR UPDATE SKIP LOCKED` 임대 커밋 → 무잠금 AI 호출 및 원문 인용 검증 → `FOR UPDATE` + `content_version` 일치 검증(Stale Write 차단) + `FlavorObservationChangedEvent` 발행.

---

## 2. 39개 API 이관 완결 현황

- Phase 0: `GET /health` (1개)
- Phase 1: Auth 9개 (`/v1/auth/...`)
- Phase 2: 도감 2개 + 상품 상세/이미지 프록시 2개 + 개인 보관함 8개 + 스캔 이력 2개 (14개)
- Phase 3: 리뷰 CRUD/재시도 7개 + 향미 집계 1개 + 추천 1개 + 취향 리포트 1개 (10개)
- Phase 4: 검색/스캔 3개 (`/lookup`, `/scan`, `/scan_base64`) + 향미 2개 (`/flavor/vectorize`, `/flavor/position`) (5개)
- **합계: 39 / 39개 API 100% 이관 및 계약 검증 완료.**

---

## 4. Phase 4 교차 리뷰(코드 리뷰 봇) P0/P1 전수 반영 내역

- **P0-1 (`@EnableScheduling` + `LongReviewAnalysisScheduler`)**: 운영 주기 폴링 러너(`batch-size=3 < lease 300s / timeout 50s`), 다중 인스턴스 `FOR UPDATE OF r SKIP LOCKED` 안전성, 설정 오류 시 `config-backoff-seconds` 쿨다운 및 자동 실행 통합 테스트(`LongReviewSchedulerWiringTest`) 완비.
- **P0-2 (`python-ai/app/main.py` 실구현 + 정직한 헬스 보고 + V4 활성 모델 제약)**: BizRouter 기반 실제 Claude Vision 추출·웹 보강·LLM 향미 벡터화·선택적 UMAP 피클 로더(`BOTTLE_FLAVOR_MODEL_PATH`) 및 정직한 `/internal/health` 보고, `/internal/live` 비인증 프로브, `docker-compose.yml` 내부 `expose` 격리, 운영 기본 토큰 fail-fast, `V4` 단일 활성 `flavor_models` 유니크 인덱스 및 조인 필터 적용.
- **P1-1 / P1-2 / P1-3 / P1-4 (Resilience4j 서킷 브레이커 정교화)**:
  - `@Bulkhead`의 중복 `fallbackMethod` 제거(예외가 바깥 `@CircuitBreaker`로 전파되어 10회 실패 시 실제 `OPEN` 전환 검증).
  - `aiFlavor` 인스턴스 분리 + `ApiException` ignoreExceptions 설정(`/flavor/position` 409가 `/scan` `aiVision`을 절대 오염시키지 않음).
  - `CallNotPermittedException`·`BulkheadFullException` 시 `releaseJob(30s)`로 시도 횟수 환원 + `AiConfigUnavailableException` 시 잔여 배치 전체 반납·중단 + Step 3 `analysis_attempts` 리스 소유권 검증.
- **P1-5 (`saveWeb` Python 1:1 계약 일치)**: 64자리 SHA-256 `web_` ID 골드 픽스처 검증(`web_e03613c9...`), `pg_advisory_xact_lock(6142824)`, 비활성 중복 미부활, `abv`/NUL/신뢰도 검증, `product_sources(web_ondemand, unreviewed)` 기록, 30초 쓰로틀 `CONCURRENTLY` MV 갱신.
- **P1-6 / P1-7 / P3**: `TextNormalizer` `U+3000`/NBSP 유니코드 공백 분리 + `SequenceMatcher` UTF-32 코드포인트 배열, `ScanHistoryService.recordScanSafely` `REQUIRES_NEW` 롤백 안전성, `/scan_base64` `@NotNull` 422 검증 완료.
