# Phase 2 작업 일지: 도감 성능 최적화 · 상품 상세/이미지 프록시 · 보관함(`tasted:batch`) · 스캔 이력

- **작업 기간**: 2026-12-16
- **브랜치**: `phase/2-catalog-dogam`
- **관련 ADR / 벤치마크**: [ADR-0003](../adr/0003-dogam-performance-optimization-strategy.md), [Benchmark-01](../benchmarks/01-dogam-query-optimization.md)

---

## 1. 구현 범위 (14개 엔드포인트 + Flyway V3)

### 1.1 Flyway `V3__dogam_country_iso_and_trgm_indexes.sql`
- Expand/Contract 원칙 준수: `products.country_iso VARCHAR(3)`를 **nullable**로 추가해 기존 FastAPI/CSV 적재와 병행 호환 유지.
- `IMMUTABLE` SQL 매핑 함수 `dogam_country_iso_for(TEXT)` 및 `BEFORE INSERT OR UPDATE OF country` 트리거(`products_country_iso_sync`)를 도입해, 어느 경로로 상품이 적재되든 `country_iso`가 자동 동기화되도록 보장.
- 기존 행 백필 및 부분 인덱스 4종 생성(`WHERE is_active = true`):
  - `ix_products_dogam_iso_name (country_iso, name, id)`
  - `ix_products_dogam_iso_cat_name (country_iso, category, name, id)`
  - `ix_products_dogam_name_trgm USING gin (name gin_trgm_ops)`
  - `ix_products_dogam_region_trgm USING gin (region gin_trgm_ops)`

### 1.2 도감 API (2개)
- `GET /v1/dogam/countries`: `CountryRegistry`(88개국 ISO + 별칭) + Caffeine `dogamSummary` 캐시 기반 국가별 집계, Optional Auth 지원(익명 시 `tasted*` null, 잘못된 토큰은 즉시 401).
- `GET /v1/dogam/countries/{iso}/products`: `is_active = true AND country_iso = :iso` + 7컬럼 경량 프로젝션 + Tuple Keyset `(name, id) > (:name, :id)` + PR #20 `q` 부분 검색(`%`, `_`, `\` 이스케이프) + `tasted_only=true`(미인증 시 401 `missing_access_token`).

### 1.3 상품 상세 & 옵트인 이미지 프록시 (2개)
- `GET /v1/products/{productId}`: 활성 상품 익명/인증 조회, 비활성 상품은 본인 보관함/리뷰 이력이 있을 때만 허용(타인·익명 404).
- `GET /v1/products/{productId}/image`: PR #24 옵트인(`app.catalog.image-proxy.enabled`, 기본 `false`) + SSRF 방어(DB URL 한정, `https://www.connosr.com/image/*.{jpg,jpeg,png,webp}`, 포트 443/기본만, userinfo·query·fragment 금지, `Proxy.NO_PROXY`, 리다이렉트 차단, 2MB 상한, `X-Content-Type-Options: nosniff`).

### 1.4 개인 보관함 & 스캔 이력 (10개)
- `GET /v1/users/me/products` (`filter=all|favorite|tasted`, 혼합 키셋 `(sort_col DESC, product_id ASC)`)
- `GET /v1/users/me/products/summary` (`COUNT(*) FILTER`, `average_abv` 소수 첫째 자리 반올림)
- `GET /v1/users/me/products/{productId}`, `PUT/DELETE .../favorite`, `PUT/DELETE .../tasted` (`SELECT ... FOR UPDATE` 해제 동시성 방어, 타임존 미지정 `422 tasted_at_timezone_required`, 미래 +5분 초과 `422 tasted_at_in_future`)
- `POST /v1/users/me/products/tasted:batch`: PR #22 1~100건 원자적(All-or-Nothing) 일괄 동기화, 중복 ID `422`, 미존재/비활성 상품 포함 시 전체 롤백 `404`, 기존 `is_favorite` 상태 보존.
- `GET /v1/users/me/scans`, `DELETE /v1/users/me/scans/{scanId}` (`204 No Content`, 본인 소유 외 404 `scan_not_found`).

---

## 2. 검증 결과

- **통합·단위·벤치마크 테스트**: `JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew check` 전수 통과.
- **실측 `EXPLAIN (ANALYZE, BUFFERS)` (30,000건 시드)**:
  - 첫 페이지: `4.262ms (696 blocks, Seq Scan + Sort)` → **`0.023ms (16 blocks, Index Scan)`** (**185.3x 단축**)
  - 깊은 커서 페이지: **`0.026ms (11 blocks, Index Scan)`**
  - 주종 필터: **`0.021ms (22 blocks, Index Scan)`**
  - `q` 검색: **`1.543ms (BitmapOr Trigram Index Scan, Seq Scan 0)`**

---

## 3. 예상과 달랐던 점 및 해결

1. **레거시 Alembic 0007 시뮬레이션 스키마에서 `V3` 백필 검증**: `Phase0FoundationIntegrationTest`의 `legacy_alembic_sim.products` 모의 테이블에 실제 Alembic 0007 컬럼(`country`, `region`, `category`, `is_active`)을 반영하여 `V1 → V2 → V3` 연속 업그레이드와 기존 `'스코틀랜드'` 행의 `country_iso = '826'` 자동 백필까지 회귀 테스트로 고정했다.
2. **PostgreSQL `CHECK` 제약(`ck_scan_histories_status`)의 조기 검증 효과**: 테스트 픽스처에서 잘못된 상태 문자열(`NO_MATCH`)을 넣었을 때 실제 PostgreSQL 16 `CHECK` 제약이 즉시 위반을 감지해 유효 상태(`MISS`)로 교정할 수 있었다(H2/SQLite였다면 놓쳤을 계약).
