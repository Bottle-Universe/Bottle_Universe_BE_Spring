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
- `HybridLookupService` + `CatalogTermStatsRefresher`: `REPEATABLE READ` GIN FTS + `search_tokens &&` 검색, 5가지 판정(`HIT/AMBIGUOUS/LOW_CONFIDENCE/ENRICHED/MISS`), `saveWeb` 시 30초 최소 간격 비동기 쓰로틀 `REFRESH MATERIALIZED VIEW CONCURRENTLY` (신규 웹 보강 상품의 전역 DF/IDF 반영은 최대 30초 지연 트레이드오프).

### 1.3 Resilience4j 장애 격리 & Python 3.10 AI 마이크로서비스 (`infra/ai/`, `python-ai/`)
- `HttpPythonAiGateway`: `aiVision`, `aiEnrich`, `aiFlavor`, `aiReviewAnalysis` 도메인별 CircuitBreaker + Bulkhead + 동기 `RestClient` 소켓 타임아웃(connect 2~3s / read 8~50s) + `X-Internal-Token` 인증 + 우아한 폴백(`StubFlavorVectorizer`, 힌트 추출, `MISS`).
- `python-ai/`: `python:3.10-slim` 고정 Dockerfile(`numpy`/`scikit-learn`/`umap-learn` 및 `FlavorEmbedder` 포함), **BizRouter** 게이트웨이 연동:
  - `/internal/v1/vision/extract`: Claude Vision 추출(API 키 미설정 시 힌트 폴백)
  - `/internal/v1/enrich`: 원본 `enricher.py`의 `web_search_20250305` + `pause_turn` 루프 + `emit_product` 1:1 이식(`WEB_ENRICH_ENABLED` 플래그 제어)
  - `/internal/v1/flavor/vectorize` · `/internal/v1/flavor/position`: LLM 벡터화 및 `FlavorEmbedder`(`BOTTLE_FLAVOR_MODEL_PATH`, `./models:/models:ro`) 3D 투영 + `scripts/backfill_product_flavors.py` 오프라인 배치 적재 스크립트(모델 파일 미마운트 시 정직하게 `409 flavor_space_not_built` 반환)
  - `/internal/v1/reviews/analyze`: Anthropic SDK 예외(401/403/404/429/502/504) 명시적 HTTP 매핑 및 계약 테스트(`python-ai/tests/test_main.py`, `HttpPythonAiGatewayContractTest`) 완비.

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
- **합계: 39 / 39개 API 엔드포인트 매핑 및 통합·단위 테스트 범위 검증 완료** (실운영 3D 좌표 노출은 `scripts/backfill_product_flavors.py`로 모델 피클 생성·적재 후 활성화).

---

## 4. Phase 4 교차 리뷰(코드 리뷰 봇) · PM 봇 조건부 보류 반영 내역

- **P0-1 (`@EnableScheduling` + `LongReviewAnalysisScheduler`)**: 운영 주기 폴링 러너(`batch-size=3 < lease 300s / timeout 50s`), 다중 인스턴스 `FOR UPDATE OF r SKIP LOCKED` 안전성, 설정 오류 시 `config-backoff-seconds` 쿨다운 및 자동 실행 통합 테스트(`LongReviewSchedulerWiringTest`) 완비.
- **P0-2 / PM P1-A·P1-B·P1-C (`python-ai` 실구현 + 예외 매핑 + 3D 적재 경로)**:
  - `enrich_product`에 `web_search_20250305` + `pause_turn` 루프 + `emit_product`(`found`/confidence) 1:1 이식 및 `WEB_ENRICH_ENABLED` 플래그 기반 정직한 `/internal/health` 보고.
  - `app/embedder.py`(`FlavorEmbedder` + 레거시 `bottleuniverse.flavor.embedder` 호환 Unpickler), `requirements.txt`(`numpy`/`scikit-learn`/`umap-learn`/`psycopg`), `docker-compose.yml` `./models:/models:ro` 볼륨 마운트, `scripts/backfill_product_flavors.py` 운영 배치 적재 잡 구현.
  - Anthropic SDK 예외 핸들러(`401/403/404/429/502/504`) 및 Python/Java 양측 계약 테스트(`python-ai/tests/test_main.py`, `HttpPythonAiGatewayContractTest`) 추가.
- **P1-1 / P1-2 / P1-3 / P1-4 / PM P2 (Resilience4j 서킷 브레이커 정교화)**:
  - `@Bulkhead`의 중복 `fallbackMethod` 제거(예외가 바깥 `@CircuitBreaker`로 전파되어 10회 실패 시 실제 `OPEN` 전환 검증).
  - `aiFlavor` 인스턴스 분리 + `ApiException` ignoreExceptions 설정(`/flavor/position` 409가 `/scan` `aiVision`을 절대 오염시키지 않음).
  - `aiReviewAnalysis` ignoreExceptions에 `AiConfigUnavailableException` + `NonRetryableReviewAnalysisException` 제외, `CallNotPermittedException`·`BulkheadFullException` 시 `releaseJob(30s)`로 시도 횟수 환원 + `AiConfigUnavailableException` 시 잔여 배치 전체 반납·중단 + Step 3 `analysis_attempts` 리스 소유권 검증.
- **P1-5 / PM P2 (`saveWeb` Python 1:1 계약 일치)**: 64자리 SHA-256 `web_` ID 골드 픽스처 검증(`web_e03613c9...`), `content_hash` 키(`price_usd`/`rating`/`rating_scale_max` 포함) 일치, `pg_advisory_xact_lock(6142824)`, 비활성 중복 미부활, `abv`/NUL/신뢰도 검증, `product_sources(web_ondemand, unreviewed)` 기록, 30초 쓰로틀 `CONCURRENTLY` MV 갱신.
- **P1-6 / P1-7 / P3 & 마이그레이션 유의사항**: `TextNormalizer` `U+3000`/NBSP 유니코드 공백 분리 + `SequenceMatcher` UTF-32 코드포인트 배열, `ScanHistoryService.recordScanSafely` `REQUIRES_NEW` 롤백 안전성, `/scan_base64` `@NotNull` 422 검증. *(주의: 리뷰 반영 과정에서 `V3`/`V4` 체크섬이 수정되었으므로 기존 공유 DB에 이미 초기 `V3`/`V4`가 적용된 경우 `flyway repair` 또는 신규 마이그레이션 적용이 필요하다.)*
