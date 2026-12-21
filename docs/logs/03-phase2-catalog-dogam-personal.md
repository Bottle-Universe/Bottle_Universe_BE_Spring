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
- `GET /v1/dogam/countries`: `CountryRegistry`(89개국 ISO + 별칭) + Caffeine `dogamSummary` 캐시(5분 TTL, 카탈로그 import/비활성화 직후 최대 5분 지연 일관성) 기반 국가별 집계, Optional Auth 지원(익명 시 `tasted*` null, 잘못된 토큰은 즉시 401).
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
- **실측 `EXPLAIN (ANALYZE, BUFFERS)` (30,000건 시드, CI 회귀 검증용)**:
  - 첫 페이지: `4.262ms (696 blocks, Seq Scan + Sort)` → **`0.023ms (16 blocks, Index Scan)`**
  - 깊은 커서 페이지: **`0.026ms (11 blocks, Index Scan)`**
  - 주종 필터: **`0.021ms (22 blocks, Index Scan)`**
  - `q` 검색: **`1.543ms (BitmapOr Trigram Index Scan, Seq Scan 0)`**
- **전체 카탈로그 재측정 (168,363건, 2026-12-21 추가)**: 영국 첫 페이지 읽은 블록 `38,153 → 53`, 실행 시간 `31ms → 0.06ms`. 30,000건 시드는 테이블이 작아 운영 병목의 크기를 재현하지 못하므로 성능 수치는 [Benchmark-01 §4](../benchmarks/01-dogam-query-optimization.md#4-전체-카탈로그-재측정-168363건)를 기준으로 한다.

---

## 3. 예상과 달랐던 점 및 해결

1. **레거시 Alembic 0007 시뮬레이션 스키마에서 `V3` 백필 검증**: `Phase0FoundationIntegrationTest`의 `legacy_alembic_sim.products` 모의 테이블에 실제 Alembic 0007 컬럼(`country`, `region`, `category`, `is_active`)을 반영하여 `V1 → V2 → V3` 연속 업그레이드와 기존 `'스코틀랜드'` 행의 `country_iso = '826'` 자동 백필까지 회귀 테스트로 고정했다.
2. **PostgreSQL `CHECK` 제약(`ck_scan_histories_status`)의 조기 검증 효과**: 테스트 픽스처에서 잘못된 상태 문자열(`NO_MATCH`)을 넣었을 때 실제 PostgreSQL 16 `CHECK` 제약이 즉시 위반을 감지해 유효 상태(`MISS`)로 교정할 수 있었다(H2/SQLite였다면 놓쳤을 계약).

---

## 4. V3 배포 런북 · 수동 롤백 SQL 및 교차 리뷰 반영 내역

### 4.1 V3 배포 전제조건 및 무중단 가이드
- **권한 전제조건**: `CREATE EXTENSION IF NOT EXISTS pg_trgm` 실행을 위해 마이그레이션 DB 계정에 `CREATE` / 확장 설치 권한이 필요하다(AWS RDS 등에서는 사전 설치 또는 rds_superuser 확인).
- **락 영향 및 무중단 분리 절차**: `V3`는 단일 트랜잭션에서 `ALTER TABLE ADD COLUMN`, 백필 `UPDATE`, 인덱스 4개 생성을 함께 수행하므로, `ALTER TABLE`이 취득한 `ACCESS EXCLUSIVE` 락이 백필·인덱스 완료까지 유지된다(16.8만 건 기준 수 초~수십 초 쓰기·읽기 대기). 따라서 운영 적용은 **① 점검 창에 `V3` 일괄 실행**하거나, **② 완전 무중단이 필요할 경우 3단계로 분리**해 실행한다:
  1. 짧은 트랜잭션으로 `ALTER TABLE products ADD COLUMN country_iso` + 함수/트리거만 먼저 커밋(`ACCESS EXCLUSIVE` 락 즉시 해제)
  2. 배치 단위 `UPDATE products SET country_iso = dogam_country_iso_for(country)` 백필 수행
  3. 비트랜잭션 마이그레이션(`-- flyway:executeInTransaction=false`)에서 4개 인덱스를 `CREATE INDEX CONCURRENTLY`로 생성 후 Spring 조회 경로로 트래픽 전환
- **수동 롤백(Contract) SQL**:
  ```sql
  DROP TRIGGER IF EXISTS products_country_iso_sync ON products;
  DROP FUNCTION IF EXISTS sync_product_country_iso();
  DROP FUNCTION IF EXISTS dogam_country_iso_for(TEXT);
  DROP INDEX IF EXISTS ix_products_dogam_iso_name;
  DROP INDEX IF EXISTS ix_products_dogam_iso_cat_name;
  DROP INDEX IF EXISTS ix_products_dogam_name_trgm;
  DROP INDEX IF EXISTS ix_products_dogam_region_trgm;
  ALTER TABLE products DROP COLUMN IF EXISTS country_iso;
  ```

### 4.2 Phase 2 교차 리뷰(코드 리뷰 봇) 반영 완료 항목
- **P2 #1**: `JwtAuthenticationFilter.shouldNotFilter`에서 `GET /v1/products/*/image` 제외(만료/오류 Bearer 토큰이 이미지 로딩을 깨지 않도록 원본 계약 일치).
- **P2 #2**: `ProductImageProxyService`에 전체 벽시계 마감 시간(5초), 동시 fetch 벌크헤드(`Semaphore(8)`), Caffeine 바이트 캐시(32MB / 1시간 TTL), 경로 정규화(`..`/`%2e` 차단) 및 로컬 `HttpServer` 기반 업스트림 검증 테스트 추가.
- **P2 #3**: `V3` `btrim(raw_country, E' \t\r\n\u00a0')` 공백 정규화 일치 및 배포·수동 롤백 런북 문서화.
- **P2 #4 / P3 #5~#11**: `tasted_at` Pydantic `AwareDatetime` 형식(공백 구분자/`+0900`) 수용 및 빈 문자열 `422` 거절, `tasted:batch` 422-before-404 검증 순서 정렬 및 단일 `unnest` 벌크 UPSERT 전환, 비활성 상품 `image_proxy_url=null`, `CursorCodec` `ISO_OFFSET_DATE_TIME` 초 포함 직렬화 및 FastAPI 교차 디코딩·동시성·89개국 SQL/Java 패리티 테스트 보강.
