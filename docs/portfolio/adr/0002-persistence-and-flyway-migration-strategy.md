# ADR-0002: PostgreSQL 특화 워크로드 대응 영속성 전략(JPA + QueryDSL + JdbcClient) 및 Alembic → Flyway 무손실 승계

- **상태 (Status)**: Accepted
- **작성일 (Date)**: 2026-12-15
- **관련 단계 / 모듈**: `Phase 0 ~ Phase 4`, `alembic/versions/0001~0007`, 전 도메인 Repository 계층

---

## 1. 배경 및 문제 맥락 (Context)

`Bottle_Universe_BE`의 데이터베이스는 단순한 테이블 CRUD가 아니라 **PostgreSQL 16 고유 기능**을 핵심 도메인 로직에 적극 활용하고 있다.

1. **전문 검색(FTS) + 배열 역색인 혼합 쿼리 (`products/repository.py` 85~101행)**:
   - `REPEATABLE READ` 격리 수준에서 `product_term_stats` Materialized View의 DF를 조회한 뒤, `search_doc @@ to_tsquery('simple', :query) OR search_tokens && CAST(:terms AS text[])` GIN 인덱스 조건과 `unnest(CAST(:terms AS text[]))` 매칭 개수 정렬로 상위 600개 후보를 추출한다.
2. **복합 체크 제약·부분 인덱스·원자적 Upsert**:
   - `user_products`의 `INSERT ... ON CONFLICT (user_id, product_id) DO UPDATE`(`tasted:batch` 100건 일괄 동기화 시 기존 `is_favorite` 유지, `personal/service.py`).
   - `product_reviews`의 `SELECT ... FOR UPDATE SKIP LOCKED`(`reviews/service.py` 317행) 및 비관적 행 잠금(`with_for_update()`).
   - `flavor_observations`의 15개 향미 축 컬럼 동적 `SUM/COUNT` 및 `CASE WHEN source_type IN (...)` 단일 패스 집계(`reviews/repository.py` 108~120행, 135~148행).
   - `products.attributes`, `flavor_observations.evidence`, `scan_histories.{extraction, candidates}` 등 `JSONB` 컬럼.
   - 다중 컬럼 **Keyset(커서) 페이지네이션** 4종 (`(name, id)`, `(created_at DESC, id DESC)`, `(updated_at DESC, product_id ASC)`, `(tasted_at DESC, product_id ASC)`).
3. **기존 운영 데이터 무손실 승계 요구**:
   - 이미 Alembic `0001_auth` ~ `0007_products_country_name`으로 구축된 168,363개 상품, 4,701개 외부 리뷰, 4,665개 향미 관측값, 실서버 회원 데이터를 손실·재적재 없이 Spring Boot에서 그대로 이어받아야 하며, 동시에 `country_iso` 정규화 등 신규 스키마 진화를 안전하게 버전 관리해야 한다.

---

## 2. 검토한 대안 (Considered Options)

### 2.1 영속성 계층 대안

#### 대안 A: Spring Data JPA (Hibernate 6) 단독 사용 (+ `@Query(nativeQuery = true)`)
- **장점**: 엔티티 생명주기 관리, 더티 체킹, `@Lock(PESSIMISTIC_WRITE)` 사용이 간편하고 추가 빌드 설정이 적다.
- **단점**: 도감 목록의 동적 조건(`category`, `q`, `tasted_only`, `cursor`)과 보관함 필터(`all`/`favorite`/`tasted`별 정렬 컬럼 변경)를 JPQL이나 문자열 Native SQL 분기로 작성하면 타입 안정성이 무너지고 유지보수가 급격히 악화된다. 또한 28컬럼 엔티티(`CatalogProduct`) 전체 조회 시 불필요한 TOAST(`description`, `search_doc`, `doc_tokens`) 로딩 오버헤드가 크다.

#### 대안 B: jOOQ 전면 도입 (JPA 배제, DB-First 코드 생성)
- **장점**: PostgreSQL 고유 연산자(`@@`, `&&`, `ON CONFLICT`, `SKIP LOCKED`, 15축 동적 컬럼 집계)까지 컴파일 타임 타입 안전 DSL로 표현할 수 있다.
- **단점**:
  - 빌드 파이프라인에서 실제 PostgreSQL 컨테이너(Testcontainers-jOOQ-codegen)를 띄워 코드를 생성해야 하므로 초기 빌드 복잡도가 높다.
  - **치명적 방언 주의점**: jOOQ PostgreSQL 방언의 ` BOOLEAN_FIELD.isTrue()`는 기본적으로 `is_active is true` SQL을 생성하는데, 이는 PostgreSQL `WHERE is_active` 부분 인덱스 함의 증명을 실패시켜 Full `Seq Scan`을 유발할 수 있다(`eq(true)`를 강제해야 함).
  - 채용 시장(한국 백엔드 포트폴리오 기준)에서 JPA + QueryDSL 숙련도 증명 요구가 매우 높다.

#### 대안 C: JPA + QueryDSL 5 (주력) + Spring `JdbcClient` (PostgreSQL 고유 연산 특화) 하이브리드
- **장점**:
  - **JPA**: `User`, `SocialAccount`, `RefreshSession`, `ProductReview`, `UserProduct`, `ScanHistory`의 상태 전이·비관적 잠금(`PESSIMISTIC_WRITE`)·Hibernate 6 `@JdbcTypeCode(SqlTypes.JSON)` JSONB 매핑을 깔끔하게 처리한다.
  - **QueryDSL 5**: 도감(`category`, `q`, `tasted_only`, Keyset 커서)·리뷰 목록·보관함 목록의 동적 `BooleanExpression` 조립과 **필요한 7개 컬럼만 읽는 `Projections.constructor` DTO 프로젝션**을 타입 안전하게 구현한다.
  - **Spring 6.1+ `JdbcClient`**: JPA/QueryDSL로 억지 추상화할 때 오히려 가독성과 성능이 나빠지는 4개 지점 — ① `tsvector @@ to_tsquery` + `text[] &&` 후보 600건 검색, ② `tasted:batch` 100건 `ON CONFLICT DO UPDATE`, ③ `FOR UPDATE SKIP LOCKED` 큐 클레임, ④ `REFRESH MATERIALIZED VIEW CONCURRENTLY` 및 15축 일괄 집계 — 만 명시적이고 최적화된 파라미터 바인딩 SQL로 직관적 처리.
- **단점**: 세 가지 접근 도구가 공존하므로 팀 내 명확한 사용 경계 규칙이 필요하다.

### 2.2 DB 마이그레이션 승계 대안

- **방안 1 (`ddl-auto: update/validate`만 사용)**: 인덱스 조건(`WHERE is_active = true`), `pg_trgm`, 트리거, Materialized View, 복합 CHECK 제약을 표현·관리할 수 없어 **기각**.
- **방안 2 (Alembic 유지 + 별도 Python 컨테이너로 마이그레이션 실행)**: DB 소유권이 Spring과 Python으로 분열되어 ADR-0001 원칙에 위배되므로 **기각**.
- **방안 3 (Flyway 도입 + `V1` Baseline 승계 + `ddl-auto: validate`)**: `0001~0007` 최종 스키마를 `V1__baseline_from_alembic_0007.sql`로 확정하고, 기존 운영 DB 연결 시 `baseline-version=1`로 무손실 마킹 후 `V2`(도감 `country_iso`), `V3`(세션 패밀리), `V4`(3D 좌표 테이블)를 순차 적용한다.

### 대안 비교 요약 (영속성 계층)

| 평가 기준 | 대안 A (JPA 단독 + Native 문자열) | 대안 B (jOOQ 단독) | 대안 C (JPA + QueryDSL 5 + JdbcClient) |
|---|---|---|---|
| 동적 필터 · Keyset 페이지네이션 | 취약 (문자열 결합 위험) | 매우 우수 | **매우 우수** (QueryDSL `BooleanExpression`) |
| PostgreSQL FTS/GIN/`ON CONFLICT`/`SKIP LOCKED` | 어노테이션 문자열 난립 | 매우 우수 | **우수** (`JdbcClient` 격리 캡슐화) |
| 엔티티 도메인 모델링 · 잠금 관리 | 우수 | 수동 레코드 매핑 필요 | **우수** (JPA 영속성 컨텍스트) |
| 빌드 단순성 · 포트폴리오 범용성 | 높음 | 코드젠 파이프라인 부담 | **높음** (표준 스택 + 실용적 SQL 제어 증명) |

---

## 3. 결정 (Decision)

1. 영속성 계층은 **대안 C (Spring Data JPA + QueryDSL 5 + Spring `JdbcClient`)** 를 채택하되, 아래의 **엄격한 계층 사용 규칙**을 둔다.
   - **규칙 1**: 단건 조회·저장·비관적 잠금(`FOR UPDATE`) 상태 변경은 **JPA Repository**를 사용한다.
   - **규칙 2**: 다중 필터·커서 페이지네이션·목록 조회는 반드시 **QueryDSL DTO 프로젝션**을 사용하며, `products` 테이블의 대용량 컬럼(`description`, `attributes`, `search_text`, `doc_tokens`, `search_tokens`, `search_doc`)은 목록 조회 엔티티/프로젝션에서 제외한다.
   - **규칙 3**: `tsvector`, `text[] &&`, `ON CONFLICT DO UPDATE`, `FOR UPDATE SKIP LOCKED`, `REFRESH MATERIALIZED VIEW CONCURRENTLY`, 15축 동적 `SUM/COUNT`는 억지 Hibernate Custom Function 등록 대신 **`JdbcClient` 전용 Query/Command 어댑터**로 작성한다.
2. 스키마 형상 관리는 **Flyway (`V1` Baseline + `V2~V4` 증분 스크립트)** 와 `spring.jpa.hibernate.ddl-auto=validate` 조합을 채택한다.

---

## 4. 결과 및 트레이드오프 (Consequences)

### 긍정적 효과 (Positive)
- ORM 추상화 누수(Leaky Abstraction) 없이 JPA의 생산성과 PostgreSQL 16 네이티브 엔진 성능을 모두 100% 끌어낼 수 있다.
- 빈 Testcontainers DB에서는 `V1 → V4`가 자동 실행되어 운영과 100% 동일한 CHECK 제약·트리거·GIN 인덱스·MV 위에서 통합 테스트가 돌고, 기존 운영 DB에서는 데이터 재적재 없이 `V2`부터 즉시 무중단 승계된다.

### 감수하는 비용 및 완화책 (Negative & Mitigations)
- **JPA 영속성 컨텍스트와 `JdbcClient` 혼용 시 1차 캐시 불일치 가능성** → `JdbcClient`를 사용하는 쓰기 작업(`tasted:batch`, `SKIP LOCKED` 클레임, MV 갱신)은 독립된 서비스 트랜잭션 단위로만 실행하고 동일 트랜잭션 내 JPA 엔티티 조회와 섞지 않는다(필요 시 `EntityManager.flush()` / `clear()` 명시).
- **SQLite 경량 테스트 불가** → 기존 Python 프로젝트도 PostgreSQL 전용 기능은 임시 스키마 통합 테스트로 검증했듯, Testcontainers Singleton 컨테이너 재사용(`withReuse(true)`) 패턴으로 전체 테스트 스위트 기동 오버헤드를 2~3초 이내로 억제한다.

### 검증 기준 (Verification)
- Phase 0에서 ① 빈 PG 16 컨테이너 `V1` 적용 후 스키마 메타데이터 일치 검증, ② Alembic `0007`로 생성된 DB에 Flyway `baseline-on-migrate=true`(`baseline-version=1`) 적용 후 기존 데이터 무손실 및 `V2` 정상 승급 테스트를 자동화한다.
