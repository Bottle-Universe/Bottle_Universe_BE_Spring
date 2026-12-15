# Benchmark-01: 도감 국가별 목록 API 쿼리 실행계획 최적화 (`country_iso` + 복합 부분 인덱스 + `pg_trgm`)

- **측정일**: 2026-12-16
- **관련 Phase / 브랜치**: Phase 2 / `phase/2-catalog-dogam`
- **관련 ADR**: [ADR-0003](../adr/0003-dogam-performance-optimization-strategy.md)
- **자동 회귀 검증 테스트**: [DogamExplainBenchmarkTest.java](../../../src/test/java/app/bottleuniverse/integration/DogamExplainBenchmarkTest.java)

---

## 1. 측정 목적 및 가설

- **문제 정의**: 기존 FastAPI 도감 목록 API(`GET /v1/dogam/countries/{iso}/products`)는 실서버에서 영국·미국뿐 아니라 상품이 10건뿐인 대만에서도 6.6~6.9초(초회 29.1초, 동시 요청 시 60.2초/500 타임아웃)가 소요되었다. 근본 원인은 ① `is_active IS TRUE`(`BooleanTest`)가 부분 인덱스 `WHERE is_active`와 플래너 함의 증명에 실패해 전면 `Seq Scan + Sort`를 유발하고, ② 다중 국가 표기 `country IN ('영국','스코틀랜드','잉글랜드','웨일스','북아일랜드','GB')`가 B-Tree 정렬을 깨뜨리기 때문이었다.
- **검증 가설**: Flyway `V3`로 `country_iso VARCHAR(3)` 정규화 컬럼과 `BEFORE INSERT/UPDATE` 동기화 트리거를 추가하고 `WHERE is_active = true AND country_iso = :iso` + 복합 부분 인덱스(`ix_products_dogam_iso_name`, `ix_products_dogam_iso_cat_name`) + `pg_trgm` GIN 인덱스를 적용하면, 첫 페이지·깊은 커서 페이지·주종 필터 모두에서 `Seq Scan`과 `Sort`가 완전히 제거되고 DB 실행 시간과 읽은 블록 수가 95% 이상 감소할 것이다.

---

## 2. 실험 환경 및 통제 변수

| 항목 | 설정값 |
|---|---|
| 데이터베이스 | PostgreSQL 16.14 (`pgvector/pgvector:pg16`, Testcontainers / Colima 2 vCPU, 4GB RAM) |
| 시드 데이터 볼륨 | `products` **30,000건** (영국 4종 별칭 `'스코틀랜드'/'영국'/'잉글랜드'/'GB'` 포함 10개국 분산, 비활성 10%, `ANALYZE products` 완료 상태) |
| 측정 방식 | 동일 커넥션·동일 테이블·동일 통계 상태에서 `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)` 실행 |

---

## 3. DB 실행계획 실측 비교 (`EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`)

### 3.1 핵심 지표 비교표 (30,000건 기준)

| 시나리오 | SQL 조건 | 스캔 노드 (`Node Type`) | 사용 인덱스 | Planning Time | Execution Time | Shared Blocks (`Hit+Read`) | 개선 효과 |
|---|---|---|---:|---:|---:|---:|---|
| **As-Is (FastAPI 레거시)** | `is_active IS TRUE AND country IN ('영국','스코틀랜드',...) ORDER BY name, id LIMIT 21` | `Limit -> Sort -> Seq Scan` | 없음 (`Seq Scan`) | `0.110 ms` | **`4.262 ms`** | **`696 blocks`** | 기준선 (전수 스캔 + 정렬) |
| **To-Be 첫 페이지** | `is_active = true AND country_iso = '826' ORDER BY name, id LIMIT 21` | `Limit -> Index Scan` | `ix_products_dogam_iso_name` | `0.075 ms` | **`0.023 ms`** | **`16 blocks`** | **실행 시간 185.3x 단축 (-99.46%), 블록 I/O 43.5x 감소 (-97.70%)** |
| **To-Be 깊은 커서 페이지** | `... AND (name, id) > ('Islay Peat Cask 015000', 'bench_015000')` | `Limit -> Index Scan` | `ix_products_dogam_iso_name` | `0.053 ms` | **`0.026 ms`** | **`11 blocks`** | **Sort 0회, O(limit) 일정 시간 유지** |
| **To-Be 주종 필터 (`위스키`)** | `... AND category = '위스키' ORDER BY name, id LIMIT 21` | `Limit -> Index Scan` | `ix_products_dogam_iso_cat_name` | `0.030 ms` | **`0.021 ms`** | **`22 blocks`** | **실행 시간 203.0x 단축 (-99.51%), Sort 0회** |
| **To-Be 부분 문자열 검색 (`q`)** | `... AND (name ILIKE '%Peat Cask 015%' OR region ILIKE '%Peat Cask 015%')` | `Limit -> Sort -> Bitmap Heap Scan -> BitmapOr -> 2x Bitmap Index Scan` | `ix_products_dogam_name_trgm`, `ix_products_dogam_region_trgm` | `0.087 ms` | **`1.543 ms`** | **`286 blocks`** | **전수 `Seq Scan` 제거, Trigram BitmapOr 활용** |

### 3.2 핵심 관찰

1. **부분 인덱스 함의 증명 회복 (`IS TRUE` → `= true`)**: As-Is 쿼리는 30,000건 중 영국 10,800건을 골라내기 위해 테이블 전체(696 blocks)를 `Seq Scan`한 뒤 메모리 `Sort`까지 수행했다. 실운영 168,363건(28컬럼·TOAST 포함) 환경에서는 이 비용이 5.6배 이상 증폭되어 6.6~6.9초 병목으로 이어졌다.
2. **단일 등치 조건(`country_iso = '826'`) + Tuple Keyset**: 다중 국가 별칭(`IN (...)`)을 `country_iso`로 통합하면서 B-Tree `(country_iso, name, id)`가 이미 정렬 상태를 보장하게 되었고, `LIMIT 21`이 리프 노드에서 정확히 21건만 읽고 즉시 중단(`16 blocks`, `0.023ms`)한다.
3. **CI 회귀 잠금**: `DogamExplainBenchmarkTest`가 매 빌드마다 `EXPLAIN (FORMAT JSON)`을 파싱해 `Seq Scan`·`Sort` 재유입 및 블록 수 퇴행을 자동 실패시키므로, 향후 쿼리 리팩터링에서도 성능 회귀가 원천 차단된다.

---

## 4. 한계점 및 후속 계획

- `q` 검색어 길이가 1~2글자이거나 매우 흔한 문자열(예: `"a"`, `"10"`)인 경우 `pg_trgm`의 선택도가 낮아져 `Bitmap Heap Scan` 대상 행이 늘어날 수 있다. 이 경우에도 `country_iso = :iso` 결합 조건이 국가 단위로 후보를 제한한다.
- Phase 4 통합 검증([03-end-to-end-load-and-chaos-test.md](./03-end-to-end-load-and-chaos-test.md))에서는 AI 장애 격리 및 비동기 워커 동시성 검증을 기록하며, 실운영 168k 전체 데이터셋 대상 k6 다중 VU 부하 시험은 스테이징 환경 컷오버 단계의 후속 검증 과제로 분리한다.
