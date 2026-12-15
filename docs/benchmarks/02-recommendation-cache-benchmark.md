# Benchmark-02: 주종 백분위 추천 엔진 `TasteSpace` L1 캐싱 및 `AFTER_COMMIT` 무효화 벤치마크

- **측정일**: 2026-12-16
- **관련 Phase / 브랜치**: Phase 3 / `phase/3-reviews-recommend`
- **자동 검증 테스트**: [RecommendCacheBenchmarkTest.java](../../../src/test/java/app/bottleuniverse/integration/RecommendCacheBenchmarkTest.java)

---

## 1. 측정 목적 및 가설

- **문제 정의**: 기존 FastAPI 추천 API(`GET /v1/products/{id}/recommendations`)와 취향 리포트(`GET /v1/users/me/taste-report`)는 매 요청마다 `flavor_observations` 전체를 `GROUP BY` 집계하고 15축 × 4개 주종의 백분위 정렬 배열(`TasteSpace`)을 처음부터 재구축했다.
- **검증 가설**: `TasteSpaceSnapshot`(활성 상품 프로필 + 정렬된 백분위 배열)을 Caffeine L1 캐시(`tasteSpace`, TTL 5분)에 보관하고 `flavor_observations` 변경 시 `@TransactionalEventListener(AFTER_COMMIT)`으로 커밋 완료 직후에만 무효화하면, 데이터 정합성을 100% 유지하면서도 추천 응답 지연을 3배 이상 단축할 수 있을 것이다.

---

## 2. 실험 환경 및 통제 변수

| 항목 | 설정값 |
|---|---|
| 데이터베이스 | PostgreSQL 16.14 (`pgvector/pgvector:pg16`, Testcontainers) |
| 시드 데이터 볼륨 | 활성 상품 **1,000개** (4개 주종 균등 분산), `flavor_observations` **3,000건** (8개 축 점수 보유) |
| 측정 방법 | JIT 예열 후 Uncached(매 회 캐시 비우고 DB `GROUP BY` + `TasteSpace` 재구축) 30회 vs Cached(Caffeine L1 히트) 100회 실측 |

---

## 3. 실측 결과 비교

| 지표 | Uncached (매 요청 DB `GROUP BY` + `TasteSpace` 재구축) | Cached (Caffeine L1 `TasteSpace` 스냅샷 재사용) | 개선 배수 / 변화율 |
|---|---:|---:|---:|
| **p50 (Median)** | `12.117 ms` | **`3.353 ms`** | **3.6x 단축 (-72.3%)** |
| **p95** | `17.393 ms` | **`5.207 ms`** | **3.3x 단축 (-70.1%)** |
| DB `GROUP BY` 호출 수 (100 요청당) | `100회` | **`1회`** | **DB 부하 99% 절감** |

---

## 4. 정합성 및 한계점

- **롤백 안전 무효화**: 리뷰 작성/수정/삭제 트랜잭션 내부에서 `FlavorObservationChangedEvent`를 발행하고 `@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)`에서 캐시를 비우므로, 트랜잭션이 롤백되거나 커밋 전에 다른 스레드가 구 스냅샷을 재적재하는 레이스 창을 최소화했다(`ReviewsRecommendTasteReportIntegrationTest`에서 `POST /reviews` 직후 추천 및 취향 리포트 즉시 반영 검증 완료).
- **다중 인스턴스 확장 시 고려**: 현재 단일 JVM Caffeine L1은 TTL 5분으로 최종 일관성을 보장한다. 수평 확장(2대 이상) 시에는 `CacheConfig`에 구성된 Redis Pub/Sub 무효화 채널 또는 Redis L2(`redisCacheManager`) 승격으로 즉시 동기화할 수 있다.
