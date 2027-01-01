# Bottle Universe Backend 엔지니어링 문서

Bottle Universe 백엔드(FastAPI → Java 21 / Spring Boot Core + Python 3.10 AI Microservice) 마이그레이션의 **아키텍처 의사결정(ADR), 성능 벤치마크, 단계별 구현 기록, 트러블슈팅**을 관리합니다.

---

## 1. 문서 구조

```text
docs/
├── README.md                                  # 엔지니어링 문서 인덱스 및 진행 현황
├── migration/
│   └── MIGRATION_PLAN.md                      # FastAPI → Spring Boot 마스터 이관 설계서
├── adr/                                       # 아키텍처 의사결정 기록 (ADR)
│   ├── 0001-hybrid-architecture-spring-core-python-ai.md
│   ├── 0002-persistence-and-flyway-migration-strategy.md
│   ├── 0003-dogam-performance-optimization-strategy.md
│   └── 0004-refresh-token-family-and-zero-downtime-auth.md
├── logs/                                      # As-Is 기준선 및 Phase별 구현·검증 기록
│   ├── 00-baseline-as-is.md
│   ├── 01-phase0-foundation.md
│   ├── 02-phase1-auth-security.md
│   ├── 03-phase2-catalog-dogam-personal.md
│   ├── 04-phase3-reviews-flavor-recommend.md
│   └── 05-phase4-ai-isolation-and-cutover.md
├── benchmarks/                                # EXPLAIN ANALYZE · 캐시 · 장애 격리 검증 리포트
│   ├── 01-dogam-query-optimization.md
│   ├── 02-recommendation-cache-benchmark.md
│   └── 03-end-to-end-load-and-chaos-test.md
└── troubleshooting/                           # 기술 트러블슈팅 기록
    ├── 01-testcontainers-docker29-api-version.md
    └── 02-virtual-thread-freeze.md
```

---

## 2. 마이그레이션 진행 현황

| 단계 | 핵심 범위 | 상태 | 구현 기록 | ADR | 벤치마크 / 트러블슈팅 |
|---|---|---|---|---|---|
| **Baseline** | 기존 FastAPI 39개 API · DB(`0001~0007`) · 실운영 병목 분석 및 이관 설계 | 완료 | [00-baseline-as-is.md](./logs/00-baseline-as-is.md) | [ADR-0001](./adr/0001-hybrid-architecture-spring-core-python-ai.md) · [ADR-0002](./adr/0002-persistence-and-flyway-migration-strategy.md) · [ADR-0003](./adr/0003-dogam-performance-optimization-strategy.md) | — |
| **Phase 0** | Spring Boot 3.4 / Java 21 기반 구축, Flyway `V1` 승계, `422` 오류 봉투, 3종 커서, Testcontainers | 완료 | [01-phase0-foundation.md](./logs/01-phase0-foundation.md) | [ADR-0002](./adr/0002-persistence-and-flyway-migration-strategy.md) | [Testcontainers Docker 29 대응](./troubleshooting/01-testcontainers-docker29-api-version.md) |
| **Phase 1** | 인증 9개 API 무중단 호환(Argon2id/HS256), `V2` Refresh Family 탈취 감지 · Grace Window, Redis Lua Rate Limit | 완료 | [02-phase1-auth-security.md](./logs/02-phase1-auth-security.md) | [ADR-0004](./adr/0004-refresh-token-family-and-zero-downtime-auth.md) | — |
| **Phase 2** | 도감 `V3` `country_iso` 복합 부분 인덱스 · `pg_trgm`, 상품 상세 · 이미지 프록시, 보관함(`tasted:batch`) · 스캔 이력 | 완료 | [03-phase2-catalog-dogam-personal.md](./logs/03-phase2-catalog-dogam-personal.md) | [ADR-0003](./adr/0003-dogam-performance-optimization-strategy.md) | [도감 쿼리 최적화 벤치마크](./benchmarks/01-dogam-query-optimization.md) |
| **Phase 3** | 리뷰 CRUD(`StrictInt`/`content_version`), 15축 실시간 집계, `TasteSpace` 백분위 추천 캐시, 취향 리포트 | 완료 | [04-phase3-reviews-flavor-recommend.md](./logs/04-phase3-reviews-flavor-recommend.md) | [ADR-0002](./adr/0002-persistence-and-flyway-migration-strategy.md) | [추천 캐시 벤치마크](./benchmarks/02-recommendation-cache-benchmark.md) · [추천 캐시로 서버가 멈춘 문제](./troubleshooting/02-virtual-thread-freeze.md) |
| **Phase 4** | 하이브리드 검색(`Matcher` DF/IDF · `SequenceMatcher`), `V4` 3D 좌표, Resilience4j 장애 격리, 긴 리뷰 워커, Python 3.10 AI 분리 | 완료 | [05-phase4-ai-isolation-and-cutover.md](./logs/05-phase4-ai-isolation-and-cutover.md) | [ADR-0001](./adr/0001-hybrid-architecture-spring-core-python-ai.md) | [통합 검증 & 카오스 리포트](./benchmarks/03-end-to-end-load-and-chaos-test.md) |

---

## 3. 핵심 엔지니어링 결정 및 개선 요약

### 1. 도감 조회 병목 해결 (`country_iso` 정규화 · 복합 부분 인덱스 · `pg_trgm`)
- **배경**: 실서버에서 `GET /v1/dogam/countries/{iso}/products`가 `(country, name, id) WHERE is_active` 인덱스가 있음에도 6.6~6.9초(초회 29.1초) 지연 발생.
- **원인**: ORM이 생성한 `WHERE is_active IS TRUE`(`BooleanTest`)가 부분 인덱스 조건 `WHERE is_active`의 플래너 함의 증명(`predtest.c`)에 실패해 168,363건 Full `Seq Scan + Sort`를 유발했고, 다중 국가 표기 `country IN (...)`이 정렬을 깨뜨림.
- **해결**: Flyway `V3`로 `country_iso VARCHAR(3)` 정규화 컬럼·자동 동기화 트리거와 `(country_iso, [category,] name, id) WHERE is_active = true` 복합 부분 인덱스, `pg_trgm` GIN 인덱스, 7컬럼 경량 DTO 프로젝션 도입.
- **검증**: 전체 카탈로그 168,363건 기준 영국 첫 페이지가 읽는 블록 **`38,153 → 53`**, 실행 시간 `31ms → 0.06ms`, `Seq Scan`/`Sort` 제거. 운영 API는 `5.9초 → 44ms`이며, 이 수치에는 Spring 전환과 서버 이전 효과가 함께 포함됨 ([벤치마크](./benchmarks/01-dogam-query-optimization.md)).

### 2. Spring Core + Stateless Python 3.10 AI 하이브리드 장애 격리
- **배경**: 단일 FastAPI 컨테이너에 트랜잭션 API와 UMAP/Numba·LLM 추론이 결합되어 런타임 충돌(`/flavor/position` 500)과 지연 전파 위험이 상존.
- **해결**: 39개 외부 API와 DB 소유권은 **Java 21 + Spring Boot Core**에 집중하고, Vision 추출·웹 보강·긴 리뷰 분석·UMAP 투영만 Stateless **Python 3.10 AI 서비스**로 분리. 도메인별 Resilience4j(`aiVision`, `aiEnrich`, `aiFlavor`, `aiReviewAnalysis`) 서킷 브레이커·벌크헤드 및 `V4 product_flavors` 사전 계산 영속화로 격리.
- **검증**: Testcontainers 카오스 테스트(Python AI 장애 주입)에서 코어 API HTTP 200 유지, `aiVision` 10회 실패 시 `OPEN` 전환 및 `/flavor/position` 409 미오염 검증 ([검증 리포트](./benchmarks/03-end-to-end-load-and-chaos-test.md)).

### 3. 16.8만 건 하이브리드 라벨 검색 이식 및 무락 MV 갱신
- **배경**: 한글 별칭·한자 사케·영문 위스키를 동시 처리하는 전역 DF/IDF + 어휘 유사도 검색을 Java로 이식하고, 웹 보강 저장 시 동기 `REFRESH MATERIALIZED VIEW`의 배타 락 블로킹을 제거해야 함.
- **해결**: `REPEATABLE READ` GIN FTS + `search_tokens &&` 후보 추출, UTF-32 기반 `SequenceMatcher`(Ratcliff/Obershelp) + 전역 IDF 리랭크 이식, 30초 최소 간격 비동기 쓰로틀 `REFRESH MATERIALIZED VIEW CONCURRENTLY` 전환.
- **검증**: 6종 골드 쿼리(한글 별칭·영문·OCR 오탈자·한자 사케·빈티지 와인) 100% `HIT` 패리티, Python 64자리 SHA-256 `saveWeb` ID 일치 검증 ([Phase 4 일지](./logs/05-phase4-ai-isolation-and-cutover.md)).

### 4. 비동기 리뷰 분석 상태 머신(`SKIP LOCKED` · `content_version`) 및 추천 캐싱
- **배경**: 긴 리뷰 LLM 분석 중 사용자가 리뷰를 수정·전환·삭제할 때 Stale Write 위험이 존재하고, 추천·취향 리포트가 매 요청마다 전체 평가 행을 실시간 집계함.
- **해결**: `FOR UPDATE SKIP LOCKED` 임대 커밋 → 무잠금 AI 호출·원문 인용 검증 → `FOR UPDATE` + `content_version` 일치 시에만 반영하는 3단계 워커와, 세대(Generation) 키 격리 + Single-Flight Caffeine L1 `TasteSpace` 캐시(`AFTER_COMMIT` 무효화) 적용.
- **검증**: 1,000상품/3,000관측치 기준 추천 **`p50 12.117ms → 3.353ms (3.6x)`**, **`p95 17.393ms → 5.207ms (3.3x)`** ([추천 캐시 벤치마크](./benchmarks/02-recommendation-cache-benchmark.md)).
- **후속 (2027-01-01)**: 추천 후보를 13만 5천 개로 늘려도 모두 견줄 수 있게 계산 방식을 바꿈. 열 명이 함께 쓸 때 **`851ms → 38ms`**. 사진이나 한국어 이름이 있는 술은 순위 점수에 5%를 더함 ([Phase 3 일지 5절](./logs/04-phase3-reviews-flavor-recommend.md)). 견준 항목이 적으면 유사도를 낮춰, 와인 추천의 절반이 "100%"로 보이던 문제를 고침 ([6절](./logs/04-phase3-reviews-flavor-recommend.md)).

### 5. 프론트엔드 수정 없는 39개 API 계약 호환 및 인증 보안 고도화
- **배경**: 운영 중인 Expo Web / Android 앱이 39개 API 계약, `422 validation_error` 봉투, `pwdlib` Argon2id 해시, Raw UTF-8 HS256 JWT에 결합되어 있으며, Refresh 동시 갱신 경합 및 탈취 재사용 감지가 필요함.
- **해결**: 무접두사 PHC `$argon2id$`(`m=65536, t=3, p=4`) · Raw UTF-8 HS256 호환, Expand/Contract `V2` Refresh Session Family 탈취 감지 + 5초 Grace Window + 90일 절대 만료, Redis Lua 이중(IP+이메일) Rate Limiting, Pre-Account Takeover 방어 구현.
- **검증**: Python `.venv` 실제 생성 해시·토큰 상호 호환, 5스레드 동시 Refresh 경합, 탈취 Family 즉시 폐기, Redis 429 Rate Limit 통합 테스트 통과 ([Phase 1 일지](./logs/02-phase1-auth-security.md)).
