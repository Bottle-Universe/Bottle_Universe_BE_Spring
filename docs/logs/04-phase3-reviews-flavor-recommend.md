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
