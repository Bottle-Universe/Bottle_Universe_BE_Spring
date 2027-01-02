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

---

## 5. 상품 표시 이름 (`V10`·`V11`, 2026-12-26 추가)

- **배경**: 상품명이 라벨 원문뿐이라 앱 목록에 한자·가나·로마자·한글이 섞여 나왔고, 도감 목록에서는 사케·위스키를 한글 이름으로 찾을 수 없었다.
- **결정**: 라벨 원문 `name`은 그대로 두고 `name_ko`·`name_en`·`name_aliases`를 nullable로 추가했다. 라벨 인식과 중복 상품 묶기(`V9`)가 `name`을 비교하기 때문이다. 이름이 없는 상품은 앱이 `name`을 보여 준다.
- **마이그레이션**: `V10`은 열·함수·트리거만 추가해 바로 끝난다. 상품 전체를 읽는 제약 검증과 인덱스 생성은 `V11`로 나눠, 그동안에도 상품을 조회할 수 있다. `V10`은 `products`를 읽는 작업이 끝나기를 기다린다. 배포할 때는 이전 서버가 이미 내려가 있으므로 매일 12:30(KST)의 백업과 겹치는 것만 피하면 된다.
- **API**: 상품을 돌려주는 모든 응답에 `name_ko`·`name_en`(없으면 `null`)을 더했다. `GET /v1/dogam/countries/{iso}/products`는 `lang=ko|en`을 받으면 그 언어 이름순으로 정렬하고, 빼면 기존 순서와 커서를 그대로 쓴다. 정렬 방식이 다른 커서를 섞으면 `400`이다.
- **검색**: `q`와 직접 입력 검색(`/lookup`)이 세 이름과 다른 표기(`구보타`→`쿠보타`)를 함께 찾는다. 다른 표기는 화면에 내보내지 않는다.
  - 단어별로 찾으므로 중간 단어를 빼도 된다. (`맥캘란 더블 캐스크`→`맥캘란 12년 더블 캐스크`)
  - 띄어쓰기·문장부호·대소문자와 소리가 같은 한글(`맥켈란`=`맥캘란`, `쉐리`=`셰리`)은 구별하지 않는다. 규칙은 `product_name_key()`와 앱 `src/data/names.ts`의 `squash()`가 같아야 하며, 양쪽 테스트가 같은 표로 확인한다.
  - `/lookup`은 이름 전체가 같고 달리 맞는 상품이 없을 때만 확정하고 나머지는 후보로 돌려준다. 숫자는 통째로 맞아야 한다(`18`≠`1841`, `5년`≠`15년`).
  - `V9`로 묶인 같은 상품은 하나만 나온다. 라벨로 찾든 이름으로 찾든 묶음에서 먼저 등록한 상품을 돌려준다. 함께 등록한 상품끼리는 예전처럼 입력에 더 가까운 쪽이 나온다.
  - 원어 이름 점수가 높아도 이름 일부만 적어 여러 상품이 맞으면 후보로 돌려준다. 예전에는 그중 하나를 확정해서 `johnnie walker blue`가 블루 라벨이 아닌 블루 애니버서리로 나왔다. 이름을 붙이지 않은 와인·맥주는 예전과 같다.
  - 원어 이름 전체를 그대로 적으면 점수가 더 높은 상품이 있어도 그 상품이 먼저다. 점수는 설명까지 비교하고 `reserve` 같은 단어는 빼므로, 예전에는 빈티지나 등급이 다른 와인이 나올 때가 있었다(표본 1,000건 중 5건). 이름이 똑같고 주종이나 도수가 다른 상품이 있으면 와인·맥주도 확정하지 않고, 주종·도수마다 하나씩 후보로 돌려준다. (도수가 40%와 52.8%인 `Dalmore 50` 두 상품) 도수를 모르는 상품은 출처만 다른 같은 술일 때가 많아 세지 않는다.
- **한글 라벨** (2027-01-02 추가): 라벨에는 원어 이름이 적혀 있다고 보고 한글 이름과 비교하지 않았다. 그래서 카스처럼 라벨이 한글인 술은 이름을 정확히 읽어도 거의 찾지 못했다. 이제 라벨에 한글이 있으면 `name_ko`와 다른 표기도 비교한다(`KoreanLabelName`, `withKoreanLabelMatches`). 한글이 없는 라벨과 직접 입력 검색은 그대로다.
  - 라벨은 생산자·상표·이름이 나뉘어 오고, 생산자는 상품 이름에 없는 제조사나 수입사일 때가 많다(오비맥주 / 카스 / 프레시). 상표와 이름을 이은 것으로 찾고, 이름 뒤의 주종과 용량(`싱글 몰트 위스키`, `생맥주 500ml`)은 뗀다.
  - 이름 전체가 같은 상품이 하나면 확정한다. 이름이 같고 도수만 다르면 라벨에 적힌 도수로 가린다. 상표까지 읽었는데 나머지만 같으면(카스 / 프레시와 "프레시") 확정하지 않고 후보로 보여 준다. 단어가 빠졌거나 글자를 틀리게 읽었으면 비슷한 이름을 후보로 보여 준다.
  - 회사만 같은 상품은 보여 주지 않는다. DB에 없는 테라를 찍었을 때 같은 회사의 다른 맥주가 나오지 않게 하려는 것이다.
  - 로컬 DB에서 한글 이름이 있는 상품 1,050개로 라벨을 읽은 결과를 흉내 내 시험했다. 실제 사진으로 시험한 것은 아니다.

    | 읽은 모양 | 시험 수 | 맞게 확정: 전 → 후 | 후보 셋 안: 전 → 후 |
    |---|---:|---:|---:|
    | 생산자 + 이름 | 1,050 | 10 → 1,035 | 21 → 15 |
    | 수입사 + 상표 + 이름 | 1,050 | 0 → 1,042 | 0 → 8 |
    | 원어 생산자 + 한글 이름 | 1,050 | 393 → 1,042 | 565 → 8 |
    | 이름 뒤에 주종이 붙음 | 1,050 | 0 → 1,031 | 30 → 19 |
    | 단어 하나가 빠짐 | 696 | 5 → 29 | 14 → 632 |
    | 한 글자를 틀리게 읽음 | 1,050 | 0 → 14 | 17 → 888 |

    단어를 빼니 실제로 있는 다른 술의 이름과 같아진 것(벤리악 10년 큐리오시타스 → 벤리악 10년)은 그 술로 확정한다(23개). 숙성 연수나 연도가 다른, DB에 없는 술 513개는 하나도 확정하지 않았다.
- **채우기**: `python -m scripts.import_product_names names.csv` ([배포 가이드 §5](../deploy/AWS_DEPLOYMENT_GUIDE.md)). 원어 이름이 DB와 다른 줄은 건너뛰고, 열이 겹치거나 칸 수가 맞지 않는 파일은 DB를 바꾸기 전에 거절한다. 사케는 1,496건 전부, 위스키는 3,529건 중 2,566건에 이름을 붙였다. 독립병입 제품 등 나머지 위스키는 `name`을 그대로 보여 준다. 한글 표기는 국내 판매처에서 많이 쓰는 쪽을 따랐다.
- **빠진 상품**: 앱에 든 도감 목록에는 있는데 DB에는 없는 상품이 3,011건 있었다. DB를 채운 CSV에 번호가 이어진 구간이 통째로 빠져 있었기 때문이다(`whisky_0002`~`0241`, `sake_1345`~`1428`, `wine_055646`~`101693` 중 세 구간). DB에 없는 상품은 시음 기록·찜·리뷰를 서버에 저장할 수 없다.
  - `python -m scripts.add_missing_products products.csv`는 DB에 없는 상품만 넣고 검색 단어 통계(`product_term_stats`)를 새로 고친다. 이미 있던 168,261건을 같은 규칙으로 다시 계산해, 나중에 손으로 고친 값 말고는 같은 것을 확인했다.
  - 로컬 DB에 와인 2,682건, 위스키 224건, 사케 84건을 모두 넣어 171,353건이 됐다. 남은 21건은 DB가 받지 않는 증류주다.
  - 원본 CSV를 구하지 못해 앱 목록에서 꺼냈고, 앱에서 약 300자로 잘린 설명은 공개 원본(와인 `winemag-data-130k-v2.csv`, 위스키 `scotch_review.csv`)에서 되살렸다. 같은 방법으로 기존 상품의 원본 행을 만들어 DB에 남은 해시와 비교하니 와인 116,097건, 사케 1,412건, 위스키 1,902건이 모두 같았다.
  - 새 위스키 중 96건은 같은 술이 다른 번호로 이미 있어 `link_duplicate_products`로 묶었다(전체 515묶음 1,089건). 이름이 조금 달라 규칙으로 못 묶은 7쌍은 `CONFIRMED_PAIRS`에 더했다.
  - 이름 찾기와 라벨 인식은 묶음에서 먼저 등록한 상품을 돌려준다. 나중에 넣은 같은 상품이 이미 쓰던 ID를 밀어내면, 같은 병을 다시 찍었을 때 사용자의 기록이 둘로 나뉜다. 추천에 나오는 묶음의 대표(`group_id`)는 향미 평가가 가장 많은 상품이고, 평가 수가 같을 때만 먼저 등록한 상품이라 둘이 다를 수 있다.
  - 도수가 다른 `Talisker 30`(51.9%)이 들어와, 도수를 모르는 `whisky_wp_0398`은 45.8% 제품과 더는 묶이지 않는다. 새 상품에는 향미 평가가 없어 추천에는 나오지 않는다.
- **검증 (로컬, 전체 카탈로그 171,353건)**:
  - 사케·위스키 이름 4,062건 입력. 같은 파일을 다시 넣으면 변경 0건.
  - 상품을 더 넣기 전에 같은 DB에 이전 서버와 새 서버를 붙여 응답 176건을 비교했다. 169건은 새 필드 말고 같고, 7건은 새 이름이 반영된 검색 결과다. 이전 서버가 `V10` DB에서 그대로 동작하므로 앱 서버만 되돌릴 수 있다.
  - 직접 입력 검색(확정/후보/없음): 한글 이름 103건은 9/31/63에서 36/65/2, 영문 94건은 83/8/3에서 65/28/1, 위스키 원어 이름 200건은 199/1/0에서 197/3/0이 됐다. 확정에서 후보로 바뀐 25건 중 19건은 이름 일부만 맞는 상품을 확정하던 것이고, 6건은 이름이 같고 도수가 다른 상품이 있는 경우다.
  - 화면에 보이는 한글·영문 이름 6,956개를 모두 그대로 입력하면 이름이 `???`인 사케 한 병 말고는 그 술이 결과에 있다. 6,192개는 그 술로 확정되고 762개는 후보로 나온다. 엉뚱한 술로 확정되거나 같은 술이 두 번 나오는 경우는 없다.
  - 새로 넣은 2,990건 모두 시음 기록과 찜이 저장된다. 상품을 넣기 전후의 추천·향미·리뷰 응답 108건씩은 같다.
  - 새 상품을 라벨처럼 찾으면 사케 84건 전부, 위스키 224건 중 212건, 와인 표본 1,000건 중 982건이 그 술로 확정된다. 기존 와인 표본 1,000건은 980건이다. 틀린 것은 대부분 산지나 배치만 다른 제품이다.
  - 넣기 전후로 상품 1,900건을 라벨처럼 찾아 비교하면 1,897건이 같다. 2건은 먼저 있던 같은 술의 ID로 바뀌었고, 1건은 산지만 다른 와인끼리 바뀌었다.
  - 목록 검색은 3~30ms, 상품이 가장 많은 미국의 두 글자 검색은 이전과 같은 약 135ms다. `lang=ko|en` 전체 페이지를 넘겨도 빠지거나 겹친 상품이 없다.
- **되돌리기**: 앱 서버만 되돌릴 때는 스키마를 그대로 둔다. 열까지 지우려면 서버를 이전 버전으로 되돌린 뒤 아래 SQL을 실행한다. 이름 데이터도 지워지므로, 다시 배포하면 이름을 다시 넣어야 한다.
  ```sql
  BEGIN;
  DROP TRIGGER IF EXISTS products_name_search_sync ON products;
  DROP FUNCTION IF EXISTS sync_product_name_search();
  ALTER TABLE products
      DROP COLUMN IF EXISTS name_ko, DROP COLUMN IF EXISTS name_en,
      DROP COLUMN IF EXISTS name_aliases, DROP COLUMN IF EXISTS name_search;
  DROP FUNCTION IF EXISTS product_name_key(TEXT);
  -- V11과 V12의 인덱스는 열과 함께 지워진다. 이력을 남겨 두면 다시 배포해도 V10~V12가 적용되지 않는다.
  DELETE FROM flyway_schema_history WHERE version IN ('10', '11', '12');
  COMMIT;
  ```

---

## 6. 짧은 한글 검색과 상태 확인 (`V12`, 2026-12-26 추가)

- **배경**: 와인·맥주 이름을 넣어 이름 있는 상품이 4,062건에서 34,221건으로 늘자 운영에서 세 가지 문제가 드러났다. 로컬은 메모리가 넉넉해 보이지 않던 것들이다.
  - 단어가 모두 두 글자인 검색(`모엣 샹동`)이 처음 한 번 8~20초 걸렸다. trigram 인덱스는 세 글자부터 쓸 수 있어 이름 있는 상품을 모두 읽었다. 두 글자 한 단어(`말벡`)는 전부터 그 나라의 상품을 모두 읽어 처음 한 번 31초였다.
  - 같은 연결로 열 번쯤 검색하면 세 글자가 넘는 검색도 느려진다. PostgreSQL이 검색어를 보지 않고 세운 공용 실행 계획으로 바꾸는데, 그 계획은 그 나라의 상품을 모두 읽는다. 서버를 새로 켠 뒤에는 보이지 않는다.
  - 데이터를 넣는 동안 DB가 느려지자 API 전체가 503이 됐다(세 번, 최대 33초). `/health`가 요청마다 상품을 세는데, Caddy는 5초 안에 답이 없으면 서버가 멈춘 것으로 본다.
- **검색**: 한글 한두 글자로 찾을 때만 방식을 바꿨다. 세 글자가 넘거나 한글이 아닌 검색은 조회문이 전과 같다.
  - `ix_products_name_search_jamo_trgm`은 이름을 자모로 풀어 담는다. 두 글자도 네 글자가 넘어(`말벡`→`ㅁㅏㄹㅂㅔㄱ`) trigram으로 찾을 수 있다. 자모로만 견주면 `바로`가 `바롤로`에도 맞으므로 글자 단위로 한 번 더 확인한다.
  - 이름과 라벨은 따로 찾아 합친다(`DogamSearch`). `OR`로 묶으면 한쪽만 인덱스를 못 써도 모두 읽기 때문이다. 이름 인덱스만으로 찾지 못하는 상품은 약 4천 건이고 `ix_products_dogam_iso_hangul_leftovers`에 담았다. 라벨이나 지역에 한글이 있거나, 이름에 `ㅁ` 같은 자모가 있거나, 이름이 한쪽 언어에만 있는 상품이다.
  - 한 글자(`모`)는 걸리는 상품이 많아, 이름순으로 읽다가 한 쪽이 차면 멈춘다. 앱이 입력 도중에도 검색을 보내므로 이런 요청이 많다.
  - `plan_cache_mode = force_custom_plan`으로 조회마다 계획을 새로 세운다. 대신 조회마다 1~3ms가 더 든다.
- **상태 확인**: 상품 수는 `CatalogSize`가 뒤에서 세고 `/health`는 마지막으로 센 값을 바로 돌려준다.
  - 1분이 지나면 다시 센다. 한 번에 하나만 세므로 느린 DB에 같은 조회가 쌓이지 않는다.
  - 30초 안에 다 세지 못하면 `catalog_unavailable`이다. DB 연결이 끊기지 않은 채 응답만 멈춰도 읽기를 끊어, 다음에 다시 셀 수 있다. 5분이 넘은 값은 쓰지 않는다.
  - 센 값이 없으면 3초까지 기다리고, 그래도 모르면 `catalog_counting`을 돌려준다. 배포 스크립트는 이 값이거나 요청이 실패하면 다시 묻고, 60초가 지나도 DB가 확인되지 않으면 이전 버전으로 되돌린다.
- **검증 (전체 카탈로그 171,353건)**:
  - 이전 서버와 새 서버에 도감 검색 1,035건과 직접 입력 검색 399건을 보내 응답이 모두 같은 것을 확인했다.
  - 상품 이름과 라벨에서 뽑은 검색어 2,886개로 두 서버가 만드는 도감 조회문을 견줬다. 짧은 한글이 없는 검색어는 조회문이 글자까지 같다. 같은 단어를 되풀이해 적은 36개만 되풀이된 조건이 빠졌다.
  - 상품 테이블을 12초 동안 잠그고 `/health`를 부르면 이전 서버는 10초, 새 서버는 0.007초 만에 답한다.
  - 메모리를 640MB, 디스크를 초당 3,000회로 묶은 DB에서 한국어 목록을 검색한 시간이다. `처음`은 DB 메모리를 비운 직후다.

    | 검색 | 처음 (전 → 후) | 다시 (전 → 후) |
    |---|---:|---:|
    | 미국 `샤또 딸보` | 2.85초 → 0.01초 | 122ms → 4ms |
    | 프랑스 `모엣 샹동` | 2.78초 → 0.01초 | 124ms → 5ms |
    | 미국 `말벡` | 9.91초 → 0.21초 | 117ms → 11ms |
    | 미국 `모` | 9.91초 → 0.51초 | 113ms → 13ms |
    | 미국 `뷁` (맞는 이름이 없는 글자) | 9.91초 → 1.70초 | 124ms → 24ms |
    | 미국 `ㅁ` | 9.90초 → 0.01초 | 120ms → 5ms |
    | 영국 `아란` | 0.40초 → 0.08초 | 15ms → 10ms |
    | 미국 `카베르네` | 0.82초 → 0.80초 | 18ms → 22ms |

  - 메모리가 넉넉한 로컬 DB에서 열 번 넘게 검색한 뒤에는 미국 `opus one`이 132ms에서 8ms, `카베르네`가 115ms에서 7ms가 됐다. 직접 입력 검색은 `모엣 샹동`이 89ms에서 19ms가 됐고 나머지는 전과 비슷하다.
  - 같은 글자를 50번 띄어 적은 검색처럼 부자연스러운 입력은 공용 계획이 우연히 더 빨라, 29ms에서 218ms가 됐다.
- **마이그레이션**: `V12`는 인덱스 두 개만 만든다. 위 DB에서 1.4초 걸렸고 운영에서는 더 걸린다(`V11`은 로컬 0.4초, 운영 16초였다). 그동안 상품을 조회할 수 있고 쓰기만 기다린다. 다른 작업이 10초 넘게 상품을 쓰고 있거나 인덱스 하나에 45초가 넘게 걸리면 실패하고, 배포 스크립트가 이전 버전으로 되돌린다.
- **되돌리기**: 앱 서버만 되돌리면 된다. 인덱스까지 지우려면 서버를 되돌린 뒤 아래 SQL을 실행한다.
  ```sql
  BEGIN;
  DROP INDEX IF EXISTS ix_products_name_search_jamo_trgm;
  DROP INDEX IF EXISTS ix_products_dogam_iso_hangul_leftovers;
  DELETE FROM flyway_schema_history WHERE version = '12';
  COMMIT;
  ```

---

## 7. 와인 도수의 추정 표시 (2027-01-01 추가)

- **배경**: `winemag-data-130k (Wine Enthusiast)`에서 온 와인 도수는 품종마다 값 하나로 채운 추정치인데, 11만 7천여 건의 `abv_estimated`가 `false`로 들어 있다.
- **해결**: 행을 고쳐 쓰는 대신 `GET /v1/products/{productId}`가 출처를 보고 `abv_estimated: true`로 답한다. 한꺼번에 많은 상품을 고치면 작은 운영 DB가 느려지기 때문이다. DB에 이미 `true`인 상품은 그대로다.
