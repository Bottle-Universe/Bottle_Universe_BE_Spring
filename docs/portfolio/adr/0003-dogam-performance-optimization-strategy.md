# ADR-0003: 도감 국가별 목록 6~7초(초회 29.1초) 병목의 실행계획 수준 원인 규명 및 `country_iso` 정규화·복합 인덱스 최적화 전략

- **상태 (Status)**: Accepted
- **작성일 (Date)**: 2026-12-15
- **관련 단계 / 모듈**: `Phase 2`, `bottleuniverse/dogam/{countries.py, service.py, router.py}`, `alembic/versions/{0002_products.py, 0007_products_country_name_index.py}`

---

## 1. 배경 및 문제 맥락 (Context)

실서버 점검(`Bottle_Universe_FE/docs/서버_전달사항_통합.md` #14, 2026-11-28~29)에서 국가별 주류 도감 목록 API(`GET /v1/dogam/countries/{iso}/products`)가 다른 API(`/v1/products/{id}` 0.1초, `/v1/dogam/countries` 0.02초)보다 **60~300배 느린 심각한 병목**을 보였다.

| 실서버 측정 요청 | 상품 모수 | 응답 시간 |
|---|---:|---:|
| `/v1/dogam/countries/826/products?limit=50` (영국, 첫 요청 Cold) | 3,892건 | **29.1초** |
| `/v1/dogam/countries/826/products?limit=50` (영국, 단독 Warm) | 3,892건 | **5.9초** |
| `/v1/dogam/countries/826/products?limit=50&category=위스키` | 3,067건 | **6.6 ~ 6.9초** |
| `/v1/dogam/countries/840/products?limit=50` (미국, 단독 / `q=lagavulin`) | 수만 건 | **6.8초 / 6.7초** |
| `/v1/dogam/countries/158/products?limit=50&category=위스키` (**대만**) | **총 10건** | **6.6초** |
| 미국 목록 + 미국 맥주 필터 **동시 요청** | 수만 건 | **60.2초 / 30초 후 HTTP 500** |

특히 주목할 현상은 다음 두 가지다.
1. 이미 `0007_products_country_name_index.py`(2026-11-23)로 `CREATE INDEX ix_products_country_name ON products (country, name, id) WHERE is_active` 인덱스를 추가해 배포했음에도 **응답 속도가 전혀 개선되지 않았다**.
2. 수만 건인 미국(`840`)뿐 아니라 **전체 상품이 10건뿐인 대만(`158`)조차 동일하게 6.6초**가 걸렸다.

### 코드 및 PostgreSQL 실행계획(`EXPLAIN`) 정밀 분석으로 규명한 4중 근본 원인

실제 `dogam/service.py`(132~148행)가 SQLAlchemy를 통해 생성하는 SQL과 PostgreSQL 플래너 동작을 대조 검증한 결과, 단순한 "인덱스 부재"가 아니라 **4가지 구조적 원인이 중첩**되어 있었다.

#### 원인 1 (결정적 스모킹 건): Partial Index 술어(`WHERE is_active`)와 쿼리(`WHERE is_active IS TRUE`) 불일치로 인한 전면 `Seq Scan`
- `0002_products.py`와 `0007_products_country_name_index.py`의 모든 부분 인덱스는 `WHERE is_active`로 선언되어 있다.
- 반면 `dogam/service.py` 132행의 `CatalogProduct.is_active.is_(True)`는 SQL `WHERE products.is_active IS true`(`BooleanTest` 노드)로 컴파일된다.
- PostgreSQL 옵티마이저(`predtest.c`)는 `is_active = true`(`OpExpr`)는 `WHERE is_active`로 단순화하여 부분 인덱스 사용 가능함을 증명하지만, **`is_active IS TRUE`(`BooleanTest`)는 `WHERE is_active`를 함의(imply)한다고 증명하지 못한다**.
- 실제 PostgreSQL `EXPLAIN` 검증 결과:
  ```text
  -- [As-Is] WHERE is_active IS TRUE AND country IN ('대만') ORDER BY name, id LIMIT 51
  Limit  (cost=3574.22..3574.25 rows=12 width=437)
    ->  Sort  (cost=3574.22..3574.25 rows=12 width=437)
          Sort Key: name, id
          ->  Seq Scan on products  (cost=0.00..3574.00 rows=12 width=437)
                Filter: ((is_active IS TRUE) AND (country = '대만'::text))

  -- [비교] WHERE is_active = TRUE AND country IN ('대만') ORDER BY name, id LIMIT 51
  Limit  (cost=0.41..44.26 rows=12 width=437)
    ->  Index Scan using ix_products_country_name on products  (cost=0.41..44.26 rows=12 width=437)
          Index Cond: (country = '대만'::text)
  ```
- 즉, **모든 도감 요청이 `ix_products_country_name`을 단 한 번도 타지 못하고 168,363행 전체를 매번 `Seq Scan`하고 있었다.** 대만(10건)과 미국(수만 건)이 똑같이 6.6~6.8초가 걸린 이유가 정확히 이것이다.

#### 원인 2: `is_active = TRUE`로 고쳐도 해결되지 않는 다중 국가 표기 `country IN (...)`의 정렬 붕괴
- `dogam/countries.py`(71~77행)는 지구본 ISO 코드 단위로 여러 원본 국가 문자열을 묶는다(예: 영국 `826` → `['스코틀랜드', '영국', '잉글랜드', '웨일스', 'GB']`, 미국 `840` → `['미국', 'US']`, 이스라엘 `376` → `['이스라엘', 'IL']`).
- 선두 컬럼 `country`에 2개 이상의 `IN (...)` 값이 들어오면 `(country, name, id)` B-Tree 인덱스는 값별로 `(name, id)`가 나뉘어 있어 전역 `(name, id)` 정렬을 보장하지 못한다.
- 실제 `EXPLAIN` 검증 결과, `is_active = TRUE`로 수정해도 다중 표기 국가는 `ix_products_country_name` 정렬 스캔을 포기하고 **해당 국가 전체 행(수천~수만 건)을 `Bitmap Heap Scan`으로 읽은 뒤 메모리/디스크 `Sort`를 수행**한다:
  ```text
  -- WHERE is_active = TRUE AND country IN ('영국', '스코틀랜드', '잉글랜드') ORDER BY name, id LIMIT 51
  Limit  (cost=3374.39..3374.52 rows=51 width=437)
    ->  Sort  (cost=3374.39..3383.83 rows=3775 width=437)
          Sort Key: name, id
          ->  Bitmap Heap Scan on products  (cost=90.12..3248.45 rows=3775 width=437)
                Recheck Cond: ((country = ANY ('{영국,스코틀랜드,잉글랜드}'::text[])) AND is_active)
                ->  Bitmap Index Scan on ix_products_country_id
  ```

#### 원인 3: `select(CatalogProduct)` 전체 28컬럼 조회로 인한 거대 Heap / TOAST I/O 증폭
- `DogamProductOut` 응답에 필요한 컬럼은 7개(`id, name, brand, category, region, abv, image_url`)뿐인데, `select(CatalogProduct)`가 `description`(장문 텍스트), `attributes`(JSONB), `search_text`, `doc_tokens`(`TEXT[]`), `search_tokens`(`TEXT[]`), `search_doc`(`TSVECTOR`)까지 28개 전 컬럼을 읽어 힙 스캔 및 정렬 메모리 폭증을 유발했다.

#### 원인 4: `category` 필터 및 `q` 부분 일치(`ILIKE '%...%'`) 전용 인덱스 부재
- `category = '위스키'` 조건이 붙으면 `(country, name, id)` 인덱스로 필터링할 수 없고, PR #20에서 추가된 `name ILIKE '%q%' OR region ILIKE '%q%'`는 선행 와일드카드(`%`) 때문에 일반 B-Tree 인덱스를 전혀 사용할 수 없다.

---

## 2. 검토한 대안 (Considered Options)

### 대안 A: 쿼리의 `.is_(True)`만 `== True`로 고치고 애플리케이션(Redis) 결과 캐싱으로 방어
- **장점**: 스키마 변경 없이 코드 한 줄과 캐시만으로 단일 국가명 조회 및 재요청 속도를 개선할 수 있다.
- **단점**: 영국(`826`), 미국(`840`) 등 다중 표기 국가와 `category` 필터, `q` 검색어, `cursor` 페이지 조합(캐시 미스 경로)에서는 여전히 수만 건 `Bitmap Heap Scan + Sort`가 발생하여 근본 해결이 되지 않는다.

### 대안 B: 함수 기반 인덱스 `CREATE INDEX ON products (country_to_iso(country), category, name, id)`
- **장점**: 테이블에 새 컬럼을 추가하지 않고 `IMMUTABLE` PL/pgSQL 매핑 함수로 인덱스를 구성할 수 있다.
- **단점**: 88개국 + 별칭 매핑 규칙이 Java(`CountryIsoRegistry`)와 PostgreSQL `IMMUTABLE` 함수 두 곳에 중복 관리되어야 하며, 매핑 추가 시 함수 수정 후 전체 `REINDEX`가 필요하다.

### 대안 C: `products.country_iso` 정규화 컬럼 추가 + 복합 부분 인덱스 2종 + `pg_trgm` GIN + 7컬럼 프로젝션
- **설명**:
  1. Flyway `V2`로 `products`에 `country_iso VARCHAR(3)` 컬럼을 추가하고 기존 168,176건을 일괄 백필(미매핑 187건은 `NULL`)하며, 상품 적재/웹 보강(`save_web`) 시 `CountryIsoRegistry`가 항상 `country_iso`를 채우도록 정규화한다.
  2. 쿼리 술어는 항상 `is_active = true`와 `country_iso = :iso`(단일 등치 비교!)로 통일한다.
  3. 정렬·필터용 부분 B-Tree 인덱스 2종과 부분 문자열 검색용 `pg_trgm` GIN 인덱스를 생성한다:
     - `ix_products_dogam_iso_name ON products (country_iso, name, id) WHERE is_active = true`
     - `ix_products_dogam_iso_cat_name ON products (country_iso, category, name, id) WHERE is_active = true`
     - `ix_products_dogam_search_trgm ON products USING gin ((name || ' ' || region) gin_trgm_ops) WHERE is_active = true`
  4. QueryDSL에서 `DogamProductRow(id, name, brand, category, region, abv, imageUrl)` **7컬럼만 프로젝션**하고, 국가별 통계 요약(`/v1/dogam/countries`)은 Caffeine(L1) + Redis(L2)에 캐싱한다.

### 대안 비교 요약

| 평가 기준 | 대안 A (`= true` + 캐시만) | 대안 B (PL/pgSQL 함수 인덱스) | 대안 C (`country_iso` 컬럼 + 복합 B-Tree/Trigram + 7컬럼 프로젝션) |
|---|---|---|---|
| 다중 표기 국가(`826`, `840`) 첫 페이지 복잡도 | $O(N_{\text{country}} \log N)$ (`Sort` 발생) | $O(\text{limit})$ (51건 Index Scan) | **$O(\text{limit})$ (정확히 51건 Ordered Index Scan, Sort 0회)** |
| `category` 필터 시 복잡도 | 비매칭 행 전부 필터 스캔 | $O(\text{limit})$ | **$O(\text{limit})$ (`ix_products_dogam_iso_cat_name`)** |
| `q` (`%keyword%`) 부분 검색 | 국가 내 전수 스캔 | 국가 내 전수 스캔 | **`pg_trgm` GIN BitmapAnd 결합 고속 필터링** |
| 매핑 규칙 단일 진실 공급원(SSOT) | Java 단독 | DB 함수 + Java 이중화 | **Java 단독** (+ `taste-report`/`summary` 국가 집계도 DB `GROUP BY country_iso`로 단순화) |

---

## 3. 결정 (Decision)

**대안 C (`country_iso` 정규화 컬럼 + 복합 부분 인덱스 2종 + `pg_trgm` GIN + 7컬럼 DTO 프로젝션 + 국가 요약 캐시)** 를 채택한다.

또한 기존에 불필요해지는 `0007`의 `ix_products_country_name` 인덱스는 `V2`에서 `ix_products_dogam_iso_*` 생성 검증 후 정리하여 쓰기 인덱스 유지 비용을 상쇄한다.

---

## 4. 결과 및 트레이드오프 (Consequences)

### 긍정적 효과 (Positive)
- 국가 상품 수가 10개(대만)이든 60,000개(미국)이든 `q`가 없는 모든 목록·주종 필터·다음 페이지(`cursor`) 요청이 **정렬(`Sort`) 노드 없이 B-Tree 리프 노드를 앞에서부터 정확히 `limit + 1`(최대 51)건만 읽고 즉시 종료**된다.
- 28컬럼 엔티티 대신 7컬럼 스칼라 프로젝션만 수행하므로 페이지당 힙/TOAST I/O가 극적으로 줄어든다(Warm **p95 < 50ms**, 기존 6,800ms 대비 **99% 이상 단축 목표**).
- 부수 효과로 `/v1/dogam/countries` 요약 집계와 `/v1/users/me/taste-report`의 국가별 통계도 애플리케이션 루프 변환 대신 `GROUP BY country_iso`로 직접 집계할 수 있다.

### 감수하는 비용 및 완화책 (Negative & Mitigations)
- **추가 인덱스(`ix_products_dogam_iso_cat_name`, `ix_products_dogam_search_trgm`) 저장 공간 약 수십 MB 증가** → 카탈로그는 99.9% 읽기 위주(Read-Heavy) 워크로드이며 기존 미활용 인덱스(`ix_products_country_name`)를 대체하므로 쓰기 부담은 무시할 수준이다.
- **쿼리 작성자 실수로 `IS TRUE`가 재도입될 위험** → Testcontainers 통합 테스트에 `EXPLAIN (FORMAT JSON)` 검증 헬퍼(`ExplainPlanAssertions.assertNoSeqScanAndNoSort(...)`)를 추가하여 CI에서 부분 인덱스 누락 시 빌드가 즉시 실패하도록 잠근다.

### 검증 기준 (Verification)
- Phase 2에서 168,363건 데이터셋 적재 후 `826`(영국 전체/위스키), `840`(미국 전체/맥주/`q=lagavulin`), `158`(대만) 시나리오에 대해 `EXPLAIN (ANALYZE, BUFFERS)`와 k6 동시 50 VU 부하 테스트를 실행하고 결과를 `docs/portfolio/benchmarks/01-dogam-query-optimization.md`에 기록한다.
