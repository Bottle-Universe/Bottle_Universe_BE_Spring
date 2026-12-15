# Benchmark-03: Phase 4 AI 장애 격리(Chaos) · 워커 동시성 · 무락(Lock-Free) 검색 통합 검증 리포트

- **측정일**: 2026-12-16
- **관련 Phase / 브랜치**: Phase 4 / `phase/4-ai-isolation`
- **검증 범위**: Testcontainers(PostgreSQL 16 + Redis 7) 통합·단위 테스트 범위 (실운영 168k k6 다중 VU 부하 테스트는 스테이징 컷오버 후속 과제)
- **관련 ADR**: [ADR-0001](../adr/0001-hybrid-architecture-spring-core-python-ai.md), [ADR-0002](../adr/0002-persistence-and-flyway-migration-strategy.md)
- **자동 검증 테스트**:
  - [Phase4LookupWorkerChaosIntegrationTest.java](../../../src/test/java/app/bottleuniverse/integration/Phase4LookupWorkerChaosIntegrationTest.java)
  - [LookupMatcherParityTest.java](../../../src/test/java/app/bottleuniverse/lookup/LookupMatcherParityTest.java)
  - [ReviewEvidenceGrounderTest.java](../../../src/test/java/app/bottleuniverse/review/ReviewEvidenceGrounderTest.java)

---

## 1. 카오스(Chaos) 장애 격리 검증: Python AI 전면 중단 시 코어 가용성

- **장애 주입 조건**: `app.ai.python-service.base-url=http://127.0.0.1:19999` (Python AI 컨테이너 완전 다운 / TCP Connection Refused 상태)
- **검증 결과**:

| 엔드포인트 / 기능 | Python AI 다운 시 기대 동작 | 실측 결과 | 비고 |
|---|---|---|---|
| `GET /health` | 코어 DB 상태 기준 HTTP 200 `status="ok"` | **200 OK** (400ms 헬스 타임아웃 격리) | 코어 헬스 무영향 |
| `GET /v1/dogam/countries` | 코어 도감 API 무영향 | **200 OK** | 100% 정상 |
| `POST /lookup` (로컬 HIT + V4 3D 좌표) | DB `product_flavors` 조인으로 무AI 3D 좌표 부착 | **200 OK (`HIT` + `coordinates`)** | 동기 LLM/UMAP 제거 검증 |
| `POST /lookup` (로컬 MISS) | `aiEnrich` CircuitBreaker 폴백 → 500 대신 `MISS` | **200 OK (`MISS`)** | 장애 전파 0건 |
| `POST /scan` (multipart + hint + 인증) | `aiVision` 폴백으로 힌트 추출 + `scan_histories` 저장 | **200 OK (`HIT` + `scan_id`)** | Optional Auth 401 유지 |
| `POST /flavor/vectorize` | `aiFlavor` 폴백 → 로컬 `StubFlavorVectorizer` | **200 OK (`source="stub"`)** | 우아한 저하 |
| `POST /flavor/position` | 미학습/AI 다운 시 FastAPI 계약 동일 `409` (`aiFlavor` 격리, `aiVision` 미오염) | **409 `flavor_space_not_built`** | 500 크래시 제거 |

---

## 2. 검색 엔진 패리티 및 무락(Lock-Free) MV 갱신 검증

1. **6종 골드 쿼리 패리티 (`LookupMatcherParityTest`)**:
   - 한글 별칭(`라프로익 10`, `맥캘란 12 셰리`), 영문(`Lagavulin 16`), OCR 오탈자(`Glenfidich 12`), 한자 사케(`男山 純米大吟醸`), 빈티지 와인(`Chateau Margaux 2015`) 6종 모두 `THETA_HIGH(0.62)` 이상 정확 매칭 및 Python `difflib.SequenceMatcher` / `normalize.py`(`TOKEN_ALIAS` → 재분할 → `NOISE_TOKENS`) 1:1 일치 검증.
2. **읽기 무락(Lock-Free Read) 통계 갱신**:
   - `saveWeb()` 저장 시 `CatalogTermStatsRefresher`가 고유 인덱스 `ix_product_term_stats_token`을 이용해 **30초 최소 간격 비동기 쓰로틀(`TERM_STATS_REFRESH_MIN_INTERVAL_MS=30000`)** 로 `REFRESH MATERIALIZED VIEW CONCURRENTLY product_term_stats`를 수행하여 기존 동기 `ACCESS EXCLUSIVE` 블로킹을 제거. (트레이드오프: 신규 웹 보강 상품의 전역 DF/IDF 반영은 최대 30초 지연될 수 있음.)

---

## 3. 비동기 긴 리뷰 워커 동시성 검증 (`LongReviewAnalysisWorker`)

- **`FOR UPDATE SKIP LOCKED` 중복 방지**: 첫 번째 워커가 임대(300s lease)한 즉시 두 번째 워커 클레임은 0건 반환.
- **Stale Write 원천 차단**: `content_version=1` 작업 진행 중 사용자가 `PUT /reviews/me`로 본문을 수정(`content_version=2`)하면, 뒤늦게 도착한 `v1` 분석 결과는 `recordSuccess(jobV1)`가 `false`를 반환하며 안전하게 폐기되고 `v2` 분석만 반영.
- **할루시네이션 차단 + 캐시 연동**: 원문에 없는 인용(`"없는 과일향 인용"`)은 `ReviewEvidenceGrounder`가 드롭하고, 근거 있는 축만 `long_review_llm`으로 커밋한 직후 `FlavorObservationChangedEvent`로 `TasteSpaceCacheService` 세대를 자동 증가.
