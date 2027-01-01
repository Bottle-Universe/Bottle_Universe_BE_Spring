# Phase 3 작업 일지: 리뷰 CRUD(`StrictInt`·`content_version`) · 15축 향미 집계 · 주종 백분위 추천 · 취향 리포트

- **작업 기간**: 2026-12-16
- **브랜치**: `phase/3-reviews-recommend`
- **관련 벤치마크**: [Benchmark-02](../benchmarks/02-recommendation-cache-benchmark.md)

---

## 1. 구현 범위 (10개 엔드포인트)

### 1.1 리뷰 CRUD & 분석 재시도 (7개)
- `GET /v1/products/{productId}/reviews`, `GET /v1/users/me/reviews`: `(created_at DESC, id DESC)` 튜플 키셋 페이징, `users/me/reviews`에만 `product` 객체 포함.
- `POST /v1/products/{productId}/reviews` (`201`), `GET /v1/products/{productId}/reviews/me`, `PUT /v1/products/{productId}/reviews/me`, `DELETE /v1/products/{productId}/reviews/me` (`204`, 비활성 상품에서도 본인 리뷰 조회·삭제 허용).
- `POST /v1/products/{productId}/reviews/me/analysis/retry` (`202`, `failed` 긴 리뷰만 재대기열 투입, 그 외 `409 analysis_not_retryable`).
- **StrictInt + `extra="forbid"` 파서 (`ReviewRequestParser`)**: `7.0`, `"7"`, `true`/`false`, 범위 외, 알 수 없는 필드, 모든 축 null, 10자 미만 본문 등 14종 이상 케이스를 모두 `422 validation_error`로 거절.
- **동시성·Stale Write 방어**: `SELECT ... FOR UPDATE` 잠금, 리뷰 타입/본문 변경 시 `content_version` 증가 및 기존 `flavor_observations` 즉시 삭제(Phase 4 비동기 워커의 Stale Write 차단 기반).

### 1.2 15축 실시간 향미 집계 (1개)
- `GET /v1/products/{productId}/flavor`: 단일 SQL로 15축 `SUM/COUNT`(NULL 제외) 및 PR #21 출처 분리(`review_count`, `user_review_count`, `app_scored_review_count`, `external_scored_review_count`, `ai_evaluation_count`, `insufficient_reviews`, `includes_ai`) 반환.

### 1.3 주종 백분위 추천 엔진 & 캐싱 (1개)
- `GET /v1/products/{productId}/recommendations`: Python `recommend/engine.py` 1:1 이식(`TasteSpace` 중앙 순위 백분위, `min_category_samples=30` 폴백, 타 주종 시 구조 축 `tannin`/`carbonation`/`alcohol` 제외, `signature_axis` 필터, `rank_score`, 브랜드당 최대 2개·타 주종 비율 2단계 다양성 선택, 한국어 `reason_text`).
- `TasteSpaceCacheService`: Caffeine L1 캐시 + `@TransactionalEventListener(AFTER_COMMIT)` 커밋 후 무효화.
- 2027-01-01에 계산 방식을 바꾸고 순위 점수에 항목 하나를 더했다([5절](#5-리뷰가-있는-술을-모두-추천-후보로-v13-2027-01-01-추가)).

### 1.4 취향 리포트 (1개)
- `GET /v1/users/me/taste-report`: `TasteSpaceCacheService` 재사용, 3개 이상 향미 상품 시 프로필·요약 생성, 6개 이상 시 앞·뒤 절반 취향 변화(`trend_text`, `earlier_top_axes`, `recent_top_axes`), 국가별 ISO 집계 및 최근 5개 시음 기록 반환.

---

## 2. 검증 결과

- **단위·패리티 테스트**: `ReviewRequestParserTest`(15건 StrictInt/`extra="forbid"`), `RecommendEngineParityTest`(중앙 순위 백분위·`signature_axis`·타 주종 구조 축 제외·브랜드 상한).
- **통합·캐시 벤치마크 테스트**: `ReviewsRecommendTasteReportIntegrationTest` + `RecommendCacheBenchmarkTest`(1,000상품/3,000관측치 기준 `p50 12.117ms → 3.353ms (3.6x)`, `p95 17.393ms → 5.207ms (3.3x)`).
- **공개 조회 인증 패리티**: `GET /v1/products/*/{reviews,flavor,recommendations}` 경로를 `JwtAuthenticationFilter.shouldNotFilter`에 추가해 만료된 Bearer 헤더가 공개 조회를 깨뜨리지 않도록 FastAPI 원본과 일치시킴.

---

## 4. Phase 3 교차 리뷰(코드 리뷰 봇) 반영 내역 및 설계 노트

- **P2 #1 (`ReviewRequestParser` Pydantic v2 판별 유니온 위치·유형 1:1 일치)**: `["body","short",...]`, `["body","long",...]`, `union_tag_not_found`, `union_tag_invalid`, `model_attributes_type`, `BigInteger` 범위 초과 `greater_than_equal`/`less_than_equal`까지 완전 일치시키고 위치·유형 검증 테스트 보강.
- **P2 #2 (UTF-32 코드포인트 길이 및 유니코드 공백 제거)**: `codePointCount` + `isWhitespace || isSpaceChar`(U+00A0 NBSP 등 포함)로 Python `len(body.strip())`와 일치(이모지 5/10/5000개 및 NBSP 경계값 테스트 추가).
- **P2 #3 (Python `round()` 정확 2진 ties-to-even 일치)**: `new BigDecimal(value).setScale(scale, HALF_EVEN)`으로 전환(`0.35 → 0.3`, `107/40=2.675 → 2.67` 통합/단위 테스트 검증).
- **P2 #4 (`TasteSpaceCacheService` Stale-Put 경합 및 Stampede 차단)**: `AtomicLong generation` 키 격리 + Caffeine `cache.get()` 단일 비행(Single-Flight) 로딩 + `fallbackExecution = true` 도입, `CountDownLatch` 경합 재현 및 롤백 미무효화 테스트 추가. `cache.get()`은 운영 서버를 멈춰 2026-12-29에 `ReentrantLock`으로 바꿨다([원인과 해결](../troubleshooting/02-virtual-thread-freeze.md)).
- **P3 및 문서화 사항**: `ReviewProperties` `@Validated` 범위 제약, `/flavor` `REPEATABLE_READ` 일관성 스냅샷, `23505` 제약 위반 분기 적용. 확장 항목(`RECOMMEND_REASON_MAX_GAP`, 비활성 상품 `image_proxy_url=null` 일관화) 및 **Phase 4 워커의 `long_review_llm` 저장 시 `FlavorObservationChangedEvent` 발행 의무**를 명시했다.

---

## 5. 리뷰가 있는 술을 모두 추천 후보로 (`V13`, 2027-01-01 추가)

- **배경**: 평가 점수를 4,665건에서 22만 8천 건(상품 13만 5천 개)으로 늘리려 한다. 리뷰가 있는 술은 모두 추천에 나올 수 있어야 하고, 다른 주종도 지금처럼 섞여 나와야 한다. 그런데 이전 방식은 요청마다 모든 후보의 추천 이유까지 만들고 정렬해, 이 데이터에서는 열 명이 함께 쓸 때 한 번에 0.9초, 느리면 2.5초가 걸렸다. 후보를 미리 추리면 빨라지지만 나올 수 없는 술이 생겨 쓰지 않았다.
- **계산**: 고르는 규칙은 그대로 두고 계산 순서만 바꿨다.
  - 후보의 백분위는 스냅샷을 만들 때 한 번만 계산해 배열로 둔다(`CandidateTable`). 요청이 오면 배열만 훑어 모든 후보의 순위 점수를 내고, 힙에서 높은 것부터 꺼낸다. 추천 이유는 뽑힌 술만 만든다.
  - 하나씩 견주어 모두 정렬한 결과와 늘 같은지 `RecommendEngineParityTest`가 무작위 데이터로 확인한다.
- **알아보기 쉬운 술을 조금 앞에**: 사진이나 한국어 이름이 있는 술은 순위 점수에 5%를 더한다(`RECOMMEND_SHOWABLE_BONUS`, 0이면 끔). 후보가 늘면 사진도 한국어 이름도 없는 술이 추천의 절반을 넘기 때문이다. 화면에 보이는 유사도는 그대로이고, 훨씬 비슷한 술을 앞지르지는 못한다.
- **스냅샷 읽기**:
  - 상품 표는 넓어 다 읽으면 5초가 넘는다. `V13`의 두 인덱스만 읽게 하고, 이름과 사진은 추천에 뽑힌 술만 따로 읽는다. 그래서 바꾼 이름과 사진, 내린 상품은 추천 응답에 바로 반영된다.
  - 5분이 지난 스냅샷은 버리지 않고 그대로 답하면서 뒤에서 새로 읽는다. 5분마다 누군가 기다리는 일이 없다. 리뷰를 쓰거나 고치면 전처럼 바로 비우고, 다음 요청이 새로 읽는다.
  - 읽는 사이 리뷰가 바뀌면 그 스냅샷은 저장하지 않는다. 만료가 없어져, 두면 아무도 쓰지 않는 큰 스냅샷이 메모리에 쌓인다.
- **원문 없는 외부 리뷰 점수**: 지금까지 `external_review` 점수는 원문이 든 `external_reviews` 행이 있어야 넣을 수 있었다. `V13`부터는 원문 대신 출처의 리뷰 식별자(`source_key`)만으로 넣을 수 있다. 둘 중 하나만 있어야 하고, 같은 식별자는 한 번만 들어간다. 화면에서는 전과 같이 사용자 리뷰로 센다.
- **검증**: 점수 22만 8천 건을 넣은 로컬 DB에서 쟀다. 수치는 [Benchmark-02의 5절](../benchmarks/02-recommendation-cache-benchmark.md)에 있다.
- **마이그레이션**: `V13`은 인덱스 세 개를 만든 뒤 제약 두 개를 느슨하게 바꾼다. 인덱스를 만드는 동안에는 쓰기만 기다린다. 제약을 바꿀 때는 점수 조회도 막히므로 맨 뒤에 잠깐만 한다. 로컬에서 0.9초 걸렸고 운영에서는 더 걸린다. 오래 걸리면 `V12`와 같은 방식으로 실패하고 이전 버전으로 돌아간다. 기존 행은 모두 새 제약에도 맞는다.
- **점수를 많이 넣은 뒤**: `VACUUM (ANALYZE) products, flavor_observations;`를 실행한다. 하지 않으면 인덱스만 읽지 못하고 상품 표까지 읽어 느려진다.
- **되돌리기**: 앱 서버만 되돌려도 동작하지만, 점수를 많이 넣은 뒤라면 추천이 다시 느려진다. 제약까지 되돌리려면 원문 없는 점수를 지워야 한다.
  ```sql
  BEGIN;
  DELETE FROM flavor_observations WHERE source_type = 'external_review' AND source_key IS NOT NULL;
  ALTER TABLE flavor_observations
      DROP CONSTRAINT ck_flavor_observations_owner,
      DROP CONSTRAINT ck_flavor_observations_external,
      ADD CONSTRAINT ck_flavor_observations_owner CHECK (
          (source_type IN ('short_review','long_review_llm')) = (review_id IS NOT NULL) AND
          (source_type = 'product_ai') = (source_key IS NOT NULL)),
      ADD CONSTRAINT ck_flavor_observations_external CHECK (
          (source_type <> 'external_review' OR external_review_id IS NOT NULL) AND
          (external_review_id IS NULL OR source_type IN ('external_review','product_ai')));
  DROP INDEX uq_flavor_observations_external_key, ix_products_active_category_brand, ix_products_active_showable;
  DELETE FROM flyway_schema_history WHERE version = '13';
  COMMIT;
  ```
