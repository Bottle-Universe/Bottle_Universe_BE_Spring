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
