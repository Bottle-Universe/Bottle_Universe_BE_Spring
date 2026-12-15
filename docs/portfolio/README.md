# Bottle Universe 백엔드 마이그레이션 포트폴리오 허브

이 디렉터리는 **Bottle Universe 백엔드(FastAPI → Java 21 / Spring Boot Core + Python AI Microservice)** 재구축 전 과정의 **설계 의사결정(ADR), 정량 벤치마크(Before/After), 트러블슈팅, 단계별 작업 일지**를 체계적으로 축적하여 **이력서·기술 블로그·기술 면접**에 즉시 활용할 수 있도록 구성한 엔지니어링 기록 허브다.

---

## 1. 디렉터리 구조 및 문서 역할

```text
docs/portfolio/
├── README.md                                            # 포트폴리오 추적 대시보드 · STAR 스토리라인 · 기록 운영 규칙
├── adr/                                                 # 아키텍처 의사결정 기록 (Architecture Decision Records)
│   ├── 0000-template.md
│   ├── 0001-hybrid-architecture-spring-core-python-ai.md
│   ├── 0002-persistence-and-flyway-migration-strategy.md
│   └── 0003-dogam-performance-optimization-strategy.md
├── logs/                                                # As-Is 기준선 및 Phase별 이관 작업 일지
│   ├── TEMPLATE.md
│   └── 00-baseline-as-is.md
├── benchmarks/                                          # EXPLAIN ANALYZE 및 k6 부하 테스트 Before/After 리포트
│   └── TEMPLATE.md
└── troubleshooting/                                     # 장애·호환성·동시성 문제 해결 기록
    └── TEMPLATE.md
```

---

## 2. 전체 이관 진행 상황 추적 대시보드

> 각 Phase 작업 완료 시 상태(`⏳ 대기` → `🚧 진행 중` → `✅ 완료`), 실측 결과 요약, 관련 문서 및 PR/커밋 링크를 즉시 갱신한다.

| 단계 | 핵심 범위 | 상태 | 관련 작업 일지 | 관련 ADR | 벤치마크 리포트 | 트러블슈팅 | PR / 커밋 |
|---|---|---|---|---|---|---|---|
| **Baseline** | 기존 FastAPI 39개 API·DB(`0001~0007`)·실서버 병목 As-Is 정량 측정 및 이관 설계 | ✅ 완료 | [00-baseline-as-is.md](./logs/00-baseline-as-is.md) | [ADR-0001](./adr/0001-hybrid-architecture-spring-core-python-ai.md)<br/>[ADR-0002](./adr/0002-persistence-and-flyway-migration-strategy.md)<br/>[ADR-0003](./adr/0003-dogam-performance-optimization-strategy.md) | As-Is 수치 수록 (`00-baseline-as-is.md` §4) | — | `(init commit)` |
| **Phase 0** | Spring Boot 3.4 / Java 21 기반 구축, Flyway `V1` 승계, 공통 오류 봉투(`422`), Testcontainers | ✅ 완료 | [01-phase0-foundation.md](./logs/01-phase0-foundation.md) | [ADR-0002](./adr/0002-persistence-and-flyway-migration-strategy.md) | — | [01-testcontainers-docker29](./troubleshooting/01-testcontainers-docker29-api-version.md) | `phase/0-foundation-flyway` |
| **Phase 1** | 인증 9개 API 무중단 호환(Argon2id/HS256) + Refresh Session Family 탈취 감지·90일 만료·Rate Limit | ⏳ 대기 | `logs/02-phase1-auth-security.md` | `adr/0004-refresh-token-family-security.md` *(예정)* | — | `(슬롯)` | `(PR #)` |
| **Phase 2** | 도감 7초 병목 해결(`V2` `country_iso` + 복합 부분 인덱스 + `pg_trgm`), 상품 상세·이미지 프록시, 보관함(`tasted:batch`)·스캔 이력 | ⏳ 대기 | `logs/03-phase2-catalog-dogam-personal.md` | [ADR-0003](./adr/0003-dogam-performance-optimization-strategy.md) | `benchmarks/01-dogam-query-optimization.md` *(예정)* | `(슬롯)` | `(PR #)` |
| **Phase 3** | 리뷰 CRUD(`StrictInt`, `FOR UPDATE`, `content_version`), 15축 실시간 집계, 주종 백분위 추천 캐시, 취향 리포트 | ⏳ 대기 | `logs/04-phase3-reviews-flavor-recommend.md` | [ADR-0002](./adr/0002-persistence-and-flyway-migration-strategy.md) | `benchmarks/02-recommendation-cache-benchmark.md` *(예정)* | `(슬롯)` | `(PR #)` |
| **Phase 4** | 하이브리드 검색(`Matcher` DF/IDF + Ratcliff/Obershelp), Python AI 분리, Resilience4j 장애 격리, 무중단 배포 및 k6 종합 검증 | ⏳ 대기 | `logs/05-phase4-ai-isolation-and-cutover.md` | [ADR-0001](./adr/0001-hybrid-architecture-spring-core-python-ai.md) | `benchmarks/03-end-to-end-load-and-chaos-test.md` *(예정)* | `(슬롯)` | `(PR #)` |

---

## 3. 면접·이력서용 핵심 어필 포인트 (STAR 5대 스토리라인)

단순히 "FastAPI를 Spring Boot로 바꿨다"가 아니라, **실제 운영 장애와 쿼리 실행계획, 도메인 정합성 문제를 근거로 아키텍처를 재설계하고 정량적으로 증명한 5가지 엔지니어링 스토리**다.

### Story 1. [DB/성능 최적화] 16.8만 건 도감 조회 6.9초(초회 29.1초) → 50ms 미만 단축: Partial Index 함의 실패(`IS TRUE`) 규명과 `country_iso` 정규화
- **Situation**: 실서버에서 국가별 주류 도감 API(`GET /v1/dogam/countries/{iso}/products`)가 영국(3,892건)·미국뿐 아니라 대만(10건)에서조차 약 6.6~6.9초(초회 29.1초, 동시 요청 시 60.2초 및 500 타임아웃)가 소요됨. 이미 `(country, name, id) WHERE is_active` 인덱스가 추가(`0007`)된 상태였음에도 개선되지 않음.
- **Task**: 프론트엔드 코드 변경 없이 전 조건(국가·주종 필터·이름/지역 부분 검색·커서 페이지네이션) 응답 속도를 1초 이내(목표 p95 < 50ms)로 단축하고 동시 요청 타임아웃을 제거해야 함.
- **Action**:
  1. SQL 컴파일 및 PostgreSQL `EXPLAIN` 분석으로 두 가지 근본 원인을 규명: ① ORM이 생성한 `WHERE is_active IS TRUE`(`BooleanTest`)가 부분 인덱스 조건 `WHERE is_active`와 플래너 함의 증명(`predtest.c`)에 실패해 전 요청이 168,363건 28컬럼(TOAST 포함) `Seq Scan + Sort`로 실행됨, ② `= true`로 교정하더라도 다중 국가 표기 `country IN ('영국','스코틀랜드','잉글랜드','GB')`가 선두 인덱스 정렬을 깨뜨려 `Bitmap Heap Scan + Sort`를 유발함.
  2. Flyway `V2`로 `country_iso VARCHAR(3)` 정규화 컬럼을 백필하고 `(country_iso, [category,] name, id) WHERE is_active = true` 커버링/정렬 인덱스 및 `pg_trgm` GIN 인덱스를 설계, QueryDSL 7컬럼 경량 DTO 프로젝션과 Testcontainers `EXPLAIN` 회귀 단언을 도입.
- **Result**: *(Phase 2 완료 후 `benchmarks/01-dogam-query-optimization.md`의 실측 p50/p95/RPS 및 Buffer Read 감소율 기입)*
- **근거 문서**: [00-baseline-as-is.md §4.1](./logs/00-baseline-as-is.md), [ADR-0003](./adr/0003-dogam-performance-optimization-strategy.md), `benchmarks/01-dogam-query-optimization.md`

### Story 2. [아키텍처/장애 격리] 단일 프로세스 ML 런타임 충돌(`/flavor/position` 500) 해결과 Spring Core + Python AI 하이브리드 장애 격리
- **Situation**: 단일 FastAPI 컨테이너 안에서 인증·카탈로그 트랜잭션과 UMAP/Numba·Anthropic LLM 추론을 함께 구동하다 보니, Python 3.10/3.11 바이트코드 호환성 충돌로 `/flavor/position` 500 장애가 발생하고 조회 경로(`pipeline.py` `_record`)에 동기 LLM+UMAP 추론이 결합되어 지연·장애 전파 위험이 상존함.
- **Task**: Python 과학 연산·LLM 생태계의 강점은 유지하되, 외부 AI 지연·크래시가 코어 도메인(인증·조회·리뷰·보관함) 가용성을 절대 침해하지 않도록 격리해야 함.
- **Action**:
  1. 모든 클라이언트 계약(39개 API)과 PostgreSQL 트랜잭션 단일 소유권은 **Java 21(Virtual Threads) + Spring Boot Core**에 집중하고, Vision 추출·웹 보강·긴 리뷰 분석·UMAP 변환만 Stateless **Python 3.10 AI Microservice**로 경량 분리.
  2. 상품 3D 향미 좌표를 조회 시점 실시간 계산에서 `product_flavors` 사전 영속화(`V4`)로 전환하고, Python AI 호출부 전체에 **Resilience4j(CircuitBreaker·TimeLimiter·Bulkhead)** 폴백(서킷 오픈 시 `Stub/MISS` 우아한 저하)을 적용.
- **Result**: *(Phase 4 완료 후 AI 컨테이너 강제 종료 시 코어 API 성공률 100% 및 `/lookup` 지연 개선 수치 기입)*
- **근거 문서**: [00-baseline-as-is.md §4.2](./logs/00-baseline-as-is.md), [ADR-0001](./adr/0001-hybrid-architecture-spring-core-python-ai.md), `benchmarks/03-end-to-end-load-and-chaos-test.md`

### Story 3. [검색/데이터 정합성] 16.8만 건 하이브리드 라벨 검색(PostgreSQL FTS/GIN + 전역 DF/IDF 리랭크) 무오차 이식 및 MV 배타 락 제거
- **Situation**: 라벨 스캔/검색(`/lookup`, `/scan_base64`)이 한국어 별칭(`라프로익→laphroaig`, `하이랜드파크→highland park`), 한자 사케(`男山`), 영어 위스키/와인을 동시에 처리하며, 전역 코퍼스 DF/IDF와 어휘 유사도 점수로 `HIT(≥0.62)`/`AMBIGUOUS(≥0.38)`/`MISS`를 판정함. 또한 웹 보강 저장(`save_web`) 시 동기 `REFRESH MATERIALIZED VIEW`가 배타 락으로 전체 검색을 블로킹함.
- **Task**: 기존 매칭 정확도와 점수 분포를 100% 보존하면서 Java로 검색 엔진을 이관하고, 쓰기 시 읽기 블로킹을 제거해야 함.
- **Action**:
  1. PostgreSQL `tsvector('simple')` + `text[]` GIN 후보 추출(`JdbcClient` `REPEATABLE READ`)과 Python `difflib.SequenceMatcher`(Ratcliff/Obershelp 알고리즘) + 전역 `product_term_stats` IDF 리랭크를 Java로 정밀 이식하여 골드 쿼리 6종 점수를 소수 셋째 자리까지 일치시킴.
  2. `ix_product_term_stats_token` 고유 인덱스를 활용해 동기 MV 갱신을 비동기 디바운스 `REFRESH MATERIALIZED VIEW CONCURRENTLY`로 분리하여 읽기 무락(Lock-Free Read) 달성.
- **Result**: *(Phase 4 완료 후 골드 쿼리 일치율 100% 및 웹 보강 동시 검색 p99 지연 비교 기입)*
- **근거 문서**: [MIGRATION_PLAN.md §8 함정 2·3](../migration/MIGRATION_PLAN.md), [ADR-0002](./adr/0002-persistence-and-flyway-migration-strategy.md)

### Story 4. [동시성/비동기 상태 머신] 긴 리뷰 비동기 LLM 분석 큐의 Stale Write 차단(`content_version` + `FOR UPDATE SKIP LOCKED`)과 추천 캐싱
- **Situation**: 긴 리뷰는 작성 직후 비동기로 LLM이 15축 향미 점수와 원문 인용 근거(`evidence`)를 추출하는데, 수 초간의 LLM 호출 도중 사용자가 리뷰 본문을 수정하거나 짧은 리뷰(슬라이더)로 전환·삭제하면 늦게 도착한 분석 결과가 최신 리뷰 점수를 덮어쓰는 경합 위험이 있음. 또한 추천/취향 리포트가 매번 4,665개 평가 행을 실시간 `GROUP BY` 집계함.
- **Task**: 외부 메시지 브로커 과잉 도입 없이 다중 워커 중복 처리와 Stale Write를 원천 차단하고, 주종 내 백분위 추천 연산 비용을 최소화해야 함.
- **Action**:
  1. 트랜잭션을 ① `FOR UPDATE SKIP LOCKED` 임대 획득(300초 lease) 즉시 커밋 → ② 무잠금 외부 AI 호출 및 원문 인용 검증(`ground_scores`) → ③ `PESSIMISTIC_WRITE` 재잠금 후 `content_version` 일치 시에만 반영하는 3단계 상태 머신으로 구현.
  2. 2,809개 상품의 주종별 중앙 순위 백분위 분포(`TasteSpace`)를 Caffeine/Redis에 캐싱하고 리뷰·관측값 변경 트랜잭션 커밋 이벤트(`@TransactionalEventListener(AFTER_COMMIT)`)로 갱신.
- **Result**: *(Phase 3·4 완료 후 동시 수정/분석 경합 테스트 결과 및 추천 API p95 단축 수치 기입)*
- **근거 문서**: [MIGRATION_PLAN.md §7 Phase 3~4](../migration/MIGRATION_PLAN.md), `benchmarks/02-recommendation-cache-benchmark.md`

### Story 5. [보안/무중단 호환 이관] 프론트엔드 수정 0줄을 달성한 39개 API 계약·암호화 호환성 확보 및 Refresh Token Family 보안 고도화
- **Situation**: 이미 배포되어 동작 중인 Expo Web / Android 실기기 앱이 39개 엔드포인트, FastAPI 특유의 `422 validation_error` 오류 봉투(`{"error":{"code","fields":[{"location":...}]}}`), `pwdlib` Argon2id 해시, Raw UTF-8 HS256 JWT에 강하게 결합되어 있음. 동시에 기존 서버는 Refresh Token 동시 갱신 경합 및 탈취 재사용 감지가 미구현 상태였음.
- **Task**: 기존 회원 재가입·강제 로그아웃·앱 수정 없이 100% 하위 호환을 유지하면서 Refresh Token 탈취 방어와 Rate Limiting을 도입해야 함.
- **Action**:
  1. 접두사 없는 PHC `$argon2id$` 해시 호환 `Argon2PasswordEncoder`, Raw UTF-8 `HS256` 서명, Optional Auth 엔드포인트의 만료 토큰 `401 invalid_access_token` 엄격 분기, Jackson `StrictInt`/Unknown Field 거절 및 422 오류 봉투 변환기를 구축하고 39개 엔드포인트 Contract Test로 검증.
  2. Flyway `V3`로 `refresh_sessions`에 `family_id`와 `absolute_expires_at(90일)`을 확장하고, 비관적 잠금 회전 및 폐기 토큰 재사용 감지 시 해당 `family_id` 전체 세션을 즉시 무효화하는 보안 계층 완성.
- **Result**: *(Phase 1 완료 후 기존 토큰/해시 호환율 100% 및 탈취 시나리오 차단 테스트 결과 기입)*
- **근거 문서**: [MIGRATION_PLAN.md §6·§8 함정 5·6](../migration/MIGRATION_PLAN.md), `logs/02-phase1-auth-security.md`

---

## 4. 포트폴리오 기록 운영 규칙 (Working Agreement)

마이그레이션 중 "나중에 몰아서 정리"하면 정확한 Before 수치, 실패 로그, 대안 기각 사유가 휘발된다. 모든 작업은 **코드 커밋과 동일한 PR/단위에서 기록 문서를 함께 갱신**한다.

### 4.1 언제 어떤 문서를 작성하는가?

| 트리거 상황 | 작성/갱신 문서 | 필수 포함 요소 |
|---|---|---|
| **각 Phase 착수 ~ 완료 시** | `docs/portfolio/logs/0X-phaseN-*.md` ([템플릿](./logs/TEMPLATE.md)) | 구현 범위, 통과한 Contract/통합 테스트 수, 예상과 달랐던 점, 면접 한 줄 요약 |
| **기술/설계 대안이 2개 이상 존재할 때** | `docs/portfolio/adr/000N-*.md` ([템플릿](./adr/0000-template.md)) | 최소 2~3개 대안의 정량·구조적 트레이드오프 표, 기각 사유, 포기한 것(Consequences) |
| **쿼리·인덱스·캐시·스레드 모델을 변경할 때** | `docs/portfolio/benchmarks/0X-*.md` ([템플릿](./benchmarks/TEMPLATE.md)) | 동일 하드웨어·데이터 건수(168,363건), 변경 전/후 `EXPLAIN (ANALYZE, BUFFERS)`, k6 `p50/p95/p99/RPS/Error%` |
| **버그·호환성 깨짐·동시성 경합·환경 충돌을 해결했을 때** | `docs/portfolio/troubleshooting/0X-*.md` ([템플릿](./troubleshooting/TEMPLATE.md)) | 실제 에러 로그/현상, 표면 원인이 아닌 근본 원인(Root Cause), 재발 방지 회귀 테스트 코드 경로 |
| **Phase 완료 머지 직전** | 본 문서(`docs/portfolio/README.md`) §2·§3 | 진행 상태 `✅`, 핵심 정량 수치(Before → After), PR/커밋 해시 연결 |

### 4.2 브랜치 및 커밋 규칙

- **브랜치 명명**: `phase/<번호>-<도메인>` 또는 `fix/<이슈-요약>`, `perf/<최적화-대상>`, `docs/<문서-대상>`
  - 예: `phase/0-foundation-flyway`, `phase/1-auth-family-security`, `perf/2-dogam-country-iso-index`
- **커밋 메시지 (Conventional Commits)**:
  - `feat(auth): implement refresh session family reuse detection`
  - `perf(dogam): replace country IN scan with country_iso composite partial index`
  - `test(contract): verify 422 validation_error envelope and StrictInt review scores`
  - `docs(portfolio): record phase 2 dogam EXPLAIN ANALYZE and k6 benchmark`
- **불변 수치 원칙**: 모든 벤치마크와 로그에는 추측 표현("약간 빨라짐", "대폭 개선") 대신 **정확한 측정치(`6,800ms → 18.4ms`, `Shared Hit Buffers 42,100 → 12`)와 측정 조건**만 기록한다.
