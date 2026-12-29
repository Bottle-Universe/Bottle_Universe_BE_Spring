# Bottle Universe Java 21 / Spring Boot 마스터 이관 계획서

- **문서 버전**: v1.0 (Phase 0 착수 기준선)
- **작성 기준일**: 2026-12-15
- **분석 원본(As-Is)**:
  - 백엔드(`Bottle_Universe_BE`): 로컬 `HEAD`(`0f06719`, PR #15) 및 원격 배포 기준 `origin/main`(`c377784`, PR #16~#26 포함, OpenAPI v0.2.0 총 39개 엔드포인트)
  - 프론트엔드(`Bottle_Universe_FE`): `docs/서버_전달사항_통합.md` (2026-11-29 실서버 점검) 및 `src/{auth,catalog,collection,reviews,scan}/` 클라이언트 계약
- **이관 대상(To-Be)**: `/Users/imingyu/Developer/전종설/Bottle_Universe_BE_Spring`

---

## 1. 이관 배경 및 정량 목표

기존 FastAPI 단일 애플리케이션(`Bottle_Universe_BE`)은 168,363개 주류 카탈로그, 소셜/이메일 인증, 15축 향미 집계·추천, 개인 보관함·스캔 이력·도감 API를 빠르게 MVP로 구축하는 데 성공했으나, 실서버(`https://api.bottleuniverse.app`) 운영 점검에서 다음의 구조적 한계가 드러났다.

1. **도감 국가별 목록 조회 병목**: `GET /v1/dogam/countries/{iso}/products`가 국가 상품 수와 무관하게(대만 10개조차) **초회 29.1초, 이후 매 조건 5.9~6.9초**, 동시 요청 시 **60.2초 지연 및 30초 타임아웃 500** 발생 (`서버_전달사항_통합.md` #14).
2. **코어 도메인과 AI/ML 런타임의 강결합**:
   - `Dockerfile`의 Python 3.11 vs 직렬화된 `flavor_embedder.pkl`(Numba/UMAP Python 3.10 바이트코드) 충돌로 `POST /flavor/position`이 **500 `internal_server_error`**를 반환하고, `pipeline.py` `_record()`가 예외를 삼켜 `/lookup` 응답에서 `coordinates`가 누락됨 (`서버_전달사항_통합.md` #3, 커밋 `e039a9b`, `9fa1b2a`).
   - `pipeline.py`의 `FLAVOR_ON_LOOKUP=1` 구조상 `ANTHROPIC_API_KEY` 활성화 시 `/lookup` 1회(`AMBIGUOUS` 후보 3개)당 동기 LLM 호출 3회 + UMAP `transform` 3회가 조회 경로를 블로킹하는 설계 결함 내재.
3. **단일 컨테이너 무중단 배포 부재 및 장애 전파**: 단일 `uvicorn` 컨테이너 강제 재생성(`--force-recreate app`) 및 동기 블로킹 I/O(외부 OAuth, 이미지 프록시, `REFRESH MATERIALIZED VIEW` 배타 락)로 인한 간헐적 **`POST /lookup` 502 Bad Gateway** (`서버_전달사항_통합.md` #15).
4. **미완성 보안·운영 과제**: `auth/service.py`의 Refresh Token 회전 시 동시 갱신 잠금(`FOR UPDATE`) 부재, 탈취 토큰 재사용 감지(Session Family 폐기) 및 90일 절대 만료 미구현, Rate Limit·관측 지표(Actuator/Prometheus) 부재.

### 정량적 이관 목표 (SLO)

| 지표 | As-Is (실서버 / 코드 측정치) | To-Be 목표 (Spring Boot Core + Python AI) | 검증 수단 |
|---|---|---|---|
| 도감 국가별 목록 응답 (`limit=50`, 필터·검색 포함) | Cold **29.1s** / Warm **5.9~6.9s** / 동시 요청 **500** | Warm **p95 < 50ms**, Cold **p95 < 200ms**, 동시 50 VU 에러율 **0%** | `EXPLAIN (ANALYZE, BUFFERS)` + k6 부하 테스트 |
| 라벨 검색 (`POST /lookup`) 정확도 및 지연 | 로컬 p50 **108.6ms** / p95 **143.6ms**, 골드 쿼리 6종 일치 | 골드 쿼리 6종 상태·상위 ID·점수(±0.001) **100% 일치**, **p95 < 80ms** | Contract/Parity Test + k6 |
| 추천 / 취향 리포트 (`GET .../recommendations`, `.../taste-report`) | 매 요청 4,665건 `GROUP BY` 재집계 (~100~200ms) | 인메모리/Redis 프로필 캐시 적용 **p95 < 20ms** | Testcontainers + k6 |
| 외부 AI 장애 격리 (`/scan_base64`, `/lookup`, 긴 리뷰 워커) | AI 지연·예외가 코어 API 스레드/프로세스에 직접 전파 | Python AI 다운 시에도 코어 조회·도감·리뷰·인증 **가용성 100%** 유지 (Circuit Breaker Fallback) | Resilience4j 카오스/장애 주입 테스트 |
| 프론트엔드 호환성 | Expo Web / Android 실기기 39개 엔드포인트 연동 중 | 프론트엔드 코드 수정 **0줄** (39개 엔드포인트 + 오류 봉투 100% 호환) | OpenAPI 스키마 대조 + FE E2E 연동 |

---

## 2. 목표 아키텍처 (Spring Boot Core + Python AI Microservice)

### 2.1 아키텍처 다이어그램

```mermaid
flowchart TB
    subgraph Client["Client (Android App Link / Expo Web)"]
        FE["Bottle_Universe_FE<br/>(React Native / Expo)"]
    end

    subgraph Edge["Reverse Proxy & TLS"]
        Caddy["Caddy 2<br/>api.bottleuniverse.app<br/>auth.bottleuniverse.app (/.well-known/assetlinks.json)"]
    end

    subgraph Core["Spring Boot Core Service (Java 21 + Virtual Threads)"]
        Sec["Spring Security Filter Chain<br/>(HS256 JWT / Optional Auth / Rate Limit)"]
        Api["REST Controllers & Global Error Envelope<br/>(39 Public Endpoints - 100% Contract Parity)"]
        Domain["Core Domain Services<br/>Auth · Catalog/Matcher · Dogam · Reviews · Recommend · Personal"]
        CacheL1["Caffeine L1 Cache<br/>(TasteSpace · Country Metadata)"]
        R4J["Resilience4j<br/>(CircuitBreaker · TimeLimiter · Bulkhead · Retry)"]
        Worker["Long-Review Analysis Poller & MV Refresh Scheduler<br/>(FOR UPDATE SKIP LOCKED / CONCURRENTLY)"]
        Metrics["Spring Actuator + Micrometer Prometheus"]
    end

    subgraph AI["Python AI Microservice (Internal Only, Python 3.10)"]
        AiApi["FastAPI Internal Worker (:8081)<br/>/internal/v1/vision/extract<br/>/internal/v1/enrich/web<br/>/internal/v1/reviews/analyze<br/>/internal/v1/flavor/vectorize<br/>/internal/v1/flavor/transform"]
        Umap["Pinned UMAP/Numba Embedder<br/>(flavor_embedder.pkl / Transform Smoke Verified)"]
    end

    subgraph Infra["Data & External Providers"]
        PG[("PostgreSQL 16<br/>(pg_trgm · GIN/FTS · JSONB · Flyway)")]
        Redis[("Redis 7<br/>(Cache · Rate Limit · Token Blacklist/Lock)")]
        ExtAuth["Google / Kakao OAuth2 · SMTP"]
        Anthropic["Anthropic / BizRouter API<br/>(Claude Vision · Web Search · Structured Output)"]
        ImgOrigin["Allowlisted Image Host<br/>(www.connosr.com)"]
    end

    FE -->|HTTPS JSON / Multipart| Caddy
    Caddy --> Sec --> Api --> Domain
    Domain --> CacheL1
    Domain --> PG
    Domain --> Redis
    Domain -->|OAuth Code Exchange / SMTP / Image Proxy| R4J
    R4J --> ExtAuth
    R4J --> ImgOrigin
    Domain -->|Sync Scan Extract / Web Enrich / Flavor Pos| R4J
    Worker -->|Claim Pending Long Reviews| PG
    Worker -->|Async LLM Flavor Extraction| R4J
    R4J -->|Internal HTTP + X-Internal-Token| AiApi
    AiApi --> Umap
    AiApi --> Anthropic
```

### 2.2 서비스 책임 경계 (Core vs Python AI)

- **외부 단일 진입점(API Gateway 역할 겸임)**: 클라이언트는 오직 **Spring Boot Core**만 호출한다. Python AI Microservice는 외부 인터넷에 포트를 노출하지 않고 내부 Docker 네트워크(`internal`)에서만 통신한다.
- **데이터베이스 단일 소유권(Single Writer Principle)**: PostgreSQL 스키마(Flyway)와 모든 트랜잭션(`users`, `products`, `product_reviews`, `flavor_observations`, `scan_histories`, `user_products` 등)은 **Spring Boot Core가 단독 소유**한다. Python AI 서비스는 **Stateless 추론 전용(DB 무접근)**으로 격리하여 스키마 결합과 커넥션 고갈을 원천 차단한다.

| 영역 | 엔드포인트 / 기능 | 최종 소유자 | Python AI 위임 여부 및 동작 방식 |
|---|---|---|---|
| 시스템 | `GET /health` | **Spring Core** | DB 카탈로그 건수 확인 + Python AI `/internal/health` 캐시 조회(AI 다운 시에도 DB 정상이면 `status: "ok"`, `extractor: "stub"` 폴백 보고) |
| 인증 | `/v1/auth/**` (9개 전체) | **Spring Core** | 위임 없음. Argon2id, HS256 JWT, Refresh Family 회전, Google/Kakao `RestClient`, SMTP 직접 처리 |
| 상품·이미지 | `GET /v1/products/{id}`, `.../image` (2개) | **Spring Core** | 위임 없음. allowlist(`www.connosr.com`), 2MB 제한, 리다이렉트 금지 스트리밍 프록시 직접 처리 |
| 도감 | `/v1/dogam/**` (2개) | **Spring Core** | 위임 없음. `country_iso` 정규화 인덱스 + Keyset 페이지네이션 + Redis/Caffeine 캐시 |
| 라벨 검색 | `POST /lookup` | **Spring Core** | 기본 카탈로그 후보 검색(GIN/FTS) + DF/IDF + Ratcliff/Obershelp 리랭크는 **Spring Core 직접 수행**. 로컬 `MISS` 시에만 Resilience4j 경유로 Python AI `/internal/v1/enrich/web` 호출 후 DB `web_` 저장 |
| 라벨 스캔 | `POST /scan`, `POST /scan_base64` | **Spring Core** (오케스트레이션) | 이미지 크기·매직바이트 검증 후 Python AI `/internal/v1/vision/extract` 호출 → 반환된 `LabelExtraction`으로 Spring Core가 `lookup` + `scan_histories` 저장. AI 타임아웃/서킷 오픈 시 `confidence=0.0`(`LOW_CONFIDENCE`/`MISS`) 우아한 폴백 |
| 리뷰 CRUD / 집계 | `/v1/products/{id}/reviews/**`, `/v1/users/me/reviews`, `/v1/products/{id}/flavor` (8개) | **Spring Core** | CRUD, `SELECT ... FOR UPDATE`, `content_version` 검증, 15축 `SUM/COUNT` 실시간 집계 모두 Spring Core 단독 처리 |
| 긴 리뷰 비동기 분석 | 백그라운드 워커 (`product_reviews` 큐) | **Spring Core** (큐 제어) + **Python AI** (추론) | Spring Core 워커가 `FOR UPDATE SKIP LOCKED`로 임대(300초) 획득·커밋 → Python AI `/internal/v1/reviews/analyze` 호출(Structured Output + `ground_scores` 인용 검증) → Spring Core가 `content_version` 대조 후 `flavor_observations` 저장 및 좌표 갱신 |
| 향미 추천 / 취향 리포트 | `GET /v1/products/{id}/recommendations`, `GET /v1/users/me/taste-report` (2개) | **Spring Core** | 위임 없음. `recommend/engine.py`의 주종 내 중앙 순위 백분위(`TasteSpace`) 알고리즘을 Java로 100% 이식 + 프로필 인메모리/Redis 캐시 |
| 향미 벡터·3D 좌표 | `POST /flavor/vectorize`, `POST /flavor/position` (2개) | **Spring Core** (프록시/검증) + **Python AI** (UMAP/LLM) | 요청 검증 및 에러 코드 매핑(`400 text_or_scores_required`, `409 flavor_space_not_built`) 후 Python AI `/internal/v1/flavor/*` 위임. 상품 조회용 3D 좌표는 DB `product_flavors`에 사전 계산·영속화하여 런타임 UMAP 호출 제거 |
| 개인 보관함·스캔 이력 | `/v1/users/me/products/**`, `/v1/users/me/scans/**` (10개) | **Spring Core** | 위임 없음. 단건 및 `tasted:batch`(100건 원자적 `ON CONFLICT DO UPDATE`) 직접 처리 |

### 2.3 내부 통신, 비동기 큐 및 Resilience4j 장애 격리 설계

1. **Spring Core ↔ Python AI 내부 통신**:
   - Java 21 **Virtual Threads (`spring.threads.virtual.enabled=true`)** + 동기 `RestClient`(Apache HttpClient 5 커넥션 풀) 조합을 사용한다. WebFlux 리액티브 오염 없이 블로킹 대기 비용을 제거하고 직관적인 트랜잭션·예외 흐름을 유지한다. 2026-12-29부터 요청은 플랫폼 스레드로 처리한다([이유](../troubleshooting/02-virtual-thread-freeze.md)).
   - 내부 인증: `X-Internal-Token` 공유 시크릿 헤더 및 Docker 내부 브리지 네트워크 격리.
2. **Resilience4j 인스턴스별 격리 정책**:
   - `aiVision` (`/scan`, `/scan_base64`): Timeout **8s**, Bulkhead 동시 **10**, CircuitBreaker 실패율 **50%**(최소 10건, 오픈 유지 30s). 서킷 오픈 시 500 에러 대신 `Stub/Empty Extraction(confidence=0.0)`으로 폴백하여 프론트엔드가 수동 검색 화면으로 자연스럽게 전환되도록 보장한다.
   - `aiEnrich` (`/lookup` 웹 검색 폴백): Timeout **12s**, Bulkhead 동시 **5**, CircuitBreaker 실패율 **50%**. 실패/오픈 시 즉시 로컬 `MISS` 응답 반환(조회 API 전체 장애 차단).
   - `aiReviewAnalysis` (긴 리뷰 워커): Timeout **60s**, Bulkhead 동시 **3**, Retry 없음(재시도는 DB 큐 `analysis_attempts` 지수 백오프 `60s × 2^(attempt-1)`가 담당하여 이중 재시도 폭주 방지).
   - `oauthProvider` / `imageProxy`: Timeout **5s**(connect **2s**), `followRedirects=false`.
3. **비동기 큐 전략 (PostgreSQL `FOR UPDATE SKIP LOCKED` 유지 + Spring `@Scheduled`/Virtual Thread Worker)**:
   - 기존 `0004_review_analysis_queue`의 `ix_product_reviews_analysis_queue` 설계(임대 만료 `analysis_available_at`, `content_version` 낙관적 차단, 프로세스 재시작 시 임대 자동 회수)는 이미 트랜잭션 정합성이 매우 우수하다. 외부 브로커(Kafka/RabbitMQ)를 과잉 도입하지 않고 PostgreSQL 큐를 그대로 승계하되, Spring Core 내부 워커 풀과 메트릭(`queue.pending`, `analysis.latency`, `analysis.dropped_axes`)을 붙여 관측성을 확보한다.

---

## 3. 기술 스택 및 선정 근거

| 구분 | 선정 기술 | 선정 근거 |
|---|---|---|
| Language / Runtime | **Java 21 LTS** (Virtual Threads) | I/O 바운드 비중이 높은 외부 호출(OAuth, SMTP, 이미지 프록시, Python AI 호출)에서 플랫폼 스레드 고갈 없이 높은 동시성을 달성하고, `record`·패턴 매칭(`sealed interface ReviewPayload`)으로 도메인 모델을 간결하게 표현 |
| Framework | **Spring Boot 3.4+** / **Gradle (Kotlin DSL)** | 최신 Virtual Thread 네이티브 지원, `RestClient`, 정교한 Security/Validation/Actuator 생태계 활용 |
| Persistence | **Spring Data JPA + QueryDSL 5 + Spring `JdbcClient` (하이브리드)** | 일반 엔티티 CRUD·연관관계·비관적 잠금(`PESSIMISTIC_WRITE`)은 **JPA**, 동적 필터·Keyset 페이지네이션·7컬럼 DTO 프로젝션은 **QueryDSL**, PostgreSQL 고유 문법(`tsvector @@ to_tsquery('simple', ...)`, `text[] &&`, `ON CONFLICT DO UPDATE`, `REFRESH MATERIALIZED VIEW CONCURRENTLY`, 15축 동적 `SUM/COUNT` 단일 스캔)은 **`JdbcClient`** 로 역할 분담 (상세 비교는 `ADR-0002` 참조) |
| DB Migration | **Flyway** | 기존 운영 PostgreSQL 16 스키마(`alembic_version = 0007`)를 무손실 베이스라인(`V1__baseline_from_alembic_0007.sql`)으로 승계하고, `V2+`부터 성능·보안 스키마 진화를 버전 관리 (`ADR-0002`) |
| Cache & Rate Limit | **Caffeine (L1) + Redis 7 (L2)** | 단일 프로세스 파이썬 `dict + threading.Lock`(`dogam/service.py`)의 멀티 인스턴스 불일치 및 콜드 스타트 문제를 해결. `TasteSpace`(2,809개 향미 분포)는 L1/L2 캐싱, 인증/스캔 API Rate Limit(Bucket4j-Redis 또는 Lua 스크립트) 적용 |
| Security | **Spring Security 6** (`OAuth2` 커스텀 코드 교환 + Stateless JWT) | 기존 프론트 계약(앱이 App Link로 `code` 수신 후 `POST /v1/auth/oauth/{provider}` 전달)을 그대로 유지. BouncyCastle 기반 `Argon2PasswordEncoder`로 기존 `$argon2id$` 해시 무중단 호환, Raw UTF-8 `HS256` JWT 검증 |
| Resilience | **Resilience4j** | 외부 AI·OAuth·이미지 오리진 장애를 코어 도메인으로부터 격리하고 상태 전이 메트릭을 Prometheus로 노출 |
| Test & Quality | **JUnit 5 + Testcontainers (`pgvector/pgvector:pg16`, `redis:7`) + MockMvc / RestAssured** | SQLite 인메모리 타협 없이 실제 PostgreSQL 16의 GIN, `tsvector`, `pg_trgm`, Partial Index, `SKIP LOCKED`, CHECK 제약과 `EXPLAIN` 실행계획까지 CI에서 자동 검증 |
| Load & Observability | **k6 + Spring Boot Actuator + Micrometer Prometheus / Grafana** | Before(FastAPI) vs After(Spring Boot) 동일 조건 p50/p95/p99·RPS·에러율 정량 비교 벤치마크 수행 |

---

## 4. 패키지 및 모듈 구조 설계

단일 Gradle 프로젝트 내 도메인 중심 패키지 구조(Modular Monolith 스타일)를 채택하여 도메인 간 순환 참조를 금지하고, Python AI 연동은 `infra/ai` 어댑터 계층으로 격리한다.

```text
Bottle_Universe_BE_Spring/
├── build.gradle.kts
├── settings.gradle.kts
├── docker-compose.yml                  # postgres(pg16), redis(7), spring-core, python-ai
├── python-ai/                          # 경량 분리된 Stateless Python 3.10 AI Microservice
│   ├── Dockerfile
│   ├── pyproject.toml
│   └── app/                            # vision_extractor, web_enricher, review_analyzer, flavor_umap
├── docs/
│   ├── migration/MIGRATION_PLAN.md     # 본 문서
│   ├── README.md                       # 엔지니어링 문서 인덱스
│   ├── adr/                            # 아키텍처 의사결정 기록 (ADR)
│   ├── benchmarks/                     # 실행계획·캐시·장애 격리 검증 리포트
│   ├── logs/                           # 단계별 구현·검증 기록
│   └── troubleshooting/                # 기술 트러블슈팅 기록
└── src/
    ├── main/
    │   ├── resources/
    │   │   ├── application.yml
    │   │   └── db/migration/           # Flyway V1 ~ V4 SQL 스크립트
    │   └── java/app/bottleuniverse/
    │       ├── common/                 # ErrorCode, ApiException, GlobalExceptionHandler({"error":{...}}),
    │       │                           # CursorCodec(3종 커서 호환), TimeProvider, SecurityUtils
    │       ├── config/                 # SecurityConfig, RedisCacheConfig, ResilienceConfig, JacksonConfig
    │       ├── auth/                   # User, SocialAccount, EmailVerification, RefreshSession(Family),
    │       │                           # JwtTokenProvider, Argon2 호환, Google/Kakao OAuthClient, Mailer
    │       ├── catalog/                # Product, ProductSource, ProductDetailService, ImageProxyService,
    │       │                           # TextNormalizer, HybridLookupService, Matcher(Ratcliff/Obershelp + TF-IDF)
    │       ├── dogam/                  # CountryIsoRegistry(88개국 + 별칭), DogamQueryRepository, DogamService
    │       ├── review/                 # ProductReview, ExternalReview, FlavorObservation, ReviewService,
    │       │                           # FlavorAggregationRepository, LongReviewAnalysisWorker
    │       ├── recommend/              # FlavorAxis(15축+BASELINES), TasteSpace, RecommendEngine, RecommendCache
    │       ├── personal/               # UserProduct, ScanHistory, CollectionService(tasted:batch 포함),
    │       │                           # ScanHistoryService, TasteReportService
    │       ├── flavor/                 # /flavor/vectorize, /flavor/position 컨트롤러 및 ProductFlavor 좌표 조회
    │       └── infra/ai/               # PythonAiClient(RestClient + Resilience4j), DTO 및 Stub Fallback
    └── test/
        └── java/app/bottleuniverse/
            ├── support/                # PostgresRedisTestcontainersBase, ExplainPlanAssertions
            ├── contract/               # 39개 엔드포인트 상태코드·JSON 스키마·오류 봉투 호환 테스트
            └── parity/                 # Matcher 골드 쿼리 6종, 추천 엔진 백분위, 커서 인코딩 동치성 테스트
```

---

## 5. DB 마이그레이션 전략 (Alembic `0001~0007` → Flyway 승계)

### 5.1 기존 Alembic 스키마 전수 분석 (`0001` ~ `0007`)

현재 운영 DB는 업무 테이블 **11개** + Materialized View **1개**(`product_term_stats`) + 트리거 함수 **1개**(`catalog_search_document()`) + 관리 테이블 **1개**(`alembic_version`)로 구성되어 있다.

| Alembic Revision | 대상 객체 | 핵심 제약조건 · 인덱스 · 특이사항 |
|---|---|---|
| `0001_auth` | `users`, `social_accounts`, `email_verifications`, `refresh_sessions` | PK 전부 `VARCHAR(36)` UUID 문자열. `users.email` UK(NULL 허용), `users.nickname_key` UK(`ix_users_nickname_key`), `social_accounts(provider, provider_subject)` UK, `token_hash` `VARCHAR(64)`(SHA-256) UK. `refresh_sessions.replaced_by_id`는 물리 FK 없음 |
| `0002_products` | `products`, `product_sources`, `product_term_stats`(MV), `catalog_search_document()` | `products.id` `TEXT` PK(CSV ID 및 `web_<sha256>`). `category IN ('위스키','와인','맥주','사케')`. `search_text` 변경 시 트리거가 `to_tsvector('simple', NEW.search_text)` 자동 갱신. GIN 인덱스 2개(`ix_products_search_doc`, `ix_products_search_tokens`), 부분 인덱스 2개(`ix_products_category_id`, `ix_products_country_id` — 모두 `WHERE is_active`). `product_term_stats`에 `token=''` 행으로 `corpus_size` 저장 + `ix_product_term_stats_token` UNIQUE 인덱스 |
| `0003_reviews` | `product_reviews`, `flavor_observations` | `uq_product_reviews_user_product(user_id, product_id)`, 복합 FK용 `uq_product_reviews_id_product(id, product_id)`. `ck_product_reviews_shape`(short⇔body NULL, long⇔body 비공백). `flavor_observations`는 15개 향미 축 `SMALLINT`(0~10 또는 NULL) + `num_nonnulls(...) >= 1` CHECK + `uq_flavor_observations_product_ai` 부분 UNIQUE |
| `0004_review_analysis_queue` | `product_reviews` 큐 인덱스 개편 | `analysis_requested_at` → `analysis_available_at` 리네임. 부분 인덱스 `ix_product_reviews_analysis_queue(analysis_available_at) WHERE analysis_status IN ('pending','processing','failed') AND analysis_available_at IS NOT NULL` |
| `0005_export_dataset` | `external_reviews`, `products` 컬럼 7개 추가, 향미 축 6개 리네임 | 축 이름 변경(`sweetness→sweet`, `alcohol_burn→alcohol`, `nutty_roast→nutty_roasted`, `woody_vanilla→oak_vanilla`, `yeasty_earthy→yeast_earthy`, `peaty_smoky→peat_smoky`). `products`에 `name_orig`, `style_orig`, `vintage`, `wine_key`, `abv_estimated`, `image_url`, `image_source` 추가. `flavor_observations.external_review_id` 및 `source_type='external_review'` 추가 |
| `0006_personal_records` | `user_products`, `scan_histories` | `user_products` 복합 PK `(user_id, product_id)`, `ck_user_products_state (is_favorite OR tasted_at IS NOT NULL)`, `products` FK `ON DELETE RESTRICT`. `scan_histories` JSONB 형태·길이(`jsonb_array_length(candidates) <= 10`) CHECK |
| `0007_products_country_name` | `ix_products_country_name` | `CREATE INDEX ix_products_country_name ON products (country, name, id) WHERE is_active` (※ 쿼리의 `is_active IS TRUE` 및 다중 국가명 `IN (...)` 조건 때문에 실서버에서 인덱스 미활용됨 — `ADR-0003`) |

### 5.2 무손실 Flyway 승계 및 신규 마이그레이션 로드맵

기존 168,363개 상품, 4,701개 외부 리뷰, 4,665개 향미 평가 및 실서버 회원 데이터를 **단 1건의 유실 없이** 그대로 연결할 수 있도록 Baseline + 증분 마이그레이션으로 설계한다.

1. **`V1__baseline_from_alembic_0007.sql`**:
   - `0001~0007`이 모두 반영된 최종 DDL을 단일 기준선 스크립트로 통합 작성한다.
   - **빈 DB(로컬/Testcontainers/신규 환경)**: `V1`부터 순차 실행하여 동일한 스키마를 즉시 구축한다.
   - **기존 운영/개발 DB 승계 시**: `spring.flyway.baseline-on-migrate=true`, `spring.flyway.baseline-version=1`로 기동하여 기존 데이터를 보존한 채 `flyway_schema_history`를 `V1` 완료 상태로 마킹하고 `V2`부터만 적용한다(`alembic_version` 테이블은 롤백 대비 읽기 전용으로 보존).
2. **`V2__dogam_country_iso_and_trgm_indexes.sql` (도감 7초 병목 해결)**:
   - `CREATE EXTENSION IF NOT EXISTS pg_trgm;`
   - `products`에 `country_iso VARCHAR(3)` 컬럼 추가 및 `dogam/countries.py` 매핑(88개국 한글명·ISO2·영국 권역 별칭 `'스코틀랜드'`, `'잉글랜드'`, `'웨일스'`, `'북아일랜드'` → `'826'`) 일괄 `UPDATE` 백필 + INSERT/UPDATE 트리거(또는 애플리케이션 저장 경로 강제)로 동기화.
   - 핵심 부분 인덱스 생성:
     - `ix_products_dogam_iso_name ON products (country_iso, name, id) WHERE is_active = true`
     - `ix_products_dogam_iso_cat_name ON products (country_iso, category, name, id) WHERE is_active = true`
     - `ix_products_dogam_search_trgm ON products USING gin ((name || ' ' || region) gin_trgm_ops) WHERE is_active = true`
3. **`V3__refresh_session_family_and_security.sql` (인증 보안 보강)**:
   - `refresh_sessions`에 `family_id VARCHAR(36)`(기존 행은 `id`로 백필 후 `NOT NULL`), `absolute_expires_at TIMESTAMPTZ`(기존 행은 `created_at + INTERVAL '90 days'` 백필 후 `NOT NULL`) 및 `ix_refresh_sessions_family_id` 인덱스 추가. (기존 테이블을 깨지 않고 Session Family 재사용 감지와 90일 절대 만료를 달성)
4. **`V4__product_flavors_3d_coordinates.sql` (향미 3D 좌표 사전 영속화)**:
   - `database-spec.md` 목표 설계에 있던 `flavor_models`, `product_flavors(product_id, model_id, coordinates_x, coordinates_y, coordinates_z, known_axes, coverage, updated_at)` 테이블을 추가하여, `/lookup`·`/scan_base64` 호출 시 런타임 LLM/UMAP 호출 없이 DB 조인만으로 즉시 `coordinates: {x, y, z}`를 반환한다.

---

## 6. 전체 API 계약 매핑 및 호환성 체크리스트 (39개 전수)

### 6.1 공통 계약 불변 원칙 (프론트엔드 무수정 보장)

1. **공통 오류 봉투 (`bottleuniverse/errors.py` & FE `src/auth/errors.ts`)**:
   - 모든 4xx/5xx 응답은 `{"error": {"code": "<snake_case_code>", "message": "<영문 기본 메시지>"}}` 형식을 엄수한다.
   - **검증 오류 상태코드는 반드시 HTTP `422 Unprocessable Entity`** (Spring 기본 `400` 아님!)이며, `fields: [{"location": ["body", "<field_name>"], "type": "<error_type>"}]` 배열을 포함한다.
   - FE `src/auth/errors.ts`(`fieldNames()`)는 `fields[].location`의 **마지막 문자열 요소**(`email`, `password`, `nickname`, `display_name`, `token`)로 안내 문구를 분기하며, 비밀번호·토큰 등 입력 원문(`rejectedValue`)은 절대 응답이나 로그에 노출하지 않는다.
2. **Optional Auth 엔드포인트의 엄격한 401 규칙 (`personal/router.py` `optional_user`)**:
   - 인증 선택 API(`/lookup`, `/scan`, `/scan_base64`, `/v1/products/{id}`, `/v1/dogam/countries`, `/v1/dogam/countries/{iso}/products`)에서 `Authorization` 헤더가 **아예 없으면 익명(200)** 으로 처리하되, **만료되었거나 잘못된 Bearer 토큰이 전달된 경우에는 익명으로 무시하지 않고 반드시 `401 invalid_access_token`(비활성 계정은 `403 user_unavailable`)을 반환**해야 한다. 프론트 `authorizedFetch`가 이 `401 invalid_access_token`을 감지해 토큰을 자동 갱신하고 재요청하기 때문이다.
3. **시간 및 JSON 직렬화**:
   - 모든 시각은 UTC ISO-8601 (`2026-11-22T03:00:00Z`)로 직렬화한다.
   - `snake_case` 필드명을 전역 또는 DTO `@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)`로 100% 일치시킨다.

### 6.2 엔드포인트 39개 전수 매핑 표

| # | 도메인 | 메서드 | 경로 | 인증 | 성공 코드 | 필수 오류 코드 / 호환 주의사항 |
|---:|---|---|---|---|---|---|
| 1 | System | `GET` | `/health` | 없음 | 200 | 카탈로그 0건/DB 장애 시 HTTP 200 + `status: "degraded"`, `dataset_error: "catalog_empty"\|"catalog_unavailable"`. `extractor`, `enricher`, `flavor.{vectorizer,fitted,backend}` 구조 유지 |
| 2 | Scan/Lookup | `POST` | `/lookup` | 선택 | 200 | 카탈로그 미준비 시 `503 catalog_unavailable`. `distillery` 입력 별칭 → `producer` 수용(`LabelExtraction.from_dict`). `HIT`/`AMBIGUOUS`/`LOW_CONFIDENCE`/`ENRICHED`/`MISS` 판정 및 `product.description` 200자 말줄임(`…`) 유지. 웹 검색은 `web_search: true`일 때만 하고, 한 달 횟수를 넘으면 `MISS`에 `web_skipped`를 더해 반환 |
| 3 | Scan/Lookup | `POST` | `/scan` | 선택 | 200 | `multipart/form-data` (`image` + 개발용 `hint` 폼 필드 6종). 로그인 시 `scan_histories` 저장 후 `scan_id` 반환(실패 시에도 응답은 200 + `scan_id: null`). 하루 스캔 횟수를 넘으면 `429 rate_limit_exceeded` + `Retry-After`, 비회원 횟수가 0이면 `401 missing_access_token` |
| 4 | Scan/Lookup | `POST` | `/scan_base64` | 선택 | 200 | `data:image/...;base64,` 프리픽스 자동 제거. 손상된 base64 입력 시 예외 대신 빈 바이트(`confidence=0.0` → `LOW_CONFIDENCE`/`MISS`) 처리 호환(또는 크기 초과 413/422 방어). 횟수 제한은 `/scan`과 같음 |
| 5 | Flavor Space | `POST` | `/flavor/vectorize` | 닫음 | 200 | `{text, category?}` → `{scores(15축), labels, known(축 배열!), coverage, category(영문 정규화), source}` (`FlavorVector.to_public()` 주의: `api-spec.md` 예시의 숫자 `known: 9`와 달리 실제 코드 `types.py`는 `known: list[str]` 반환 — 실제 코드 기준 유지). 앱이 쓰지 않아 2026-12-28에 닫음(비회원 `401`, 회원 `403`) |
| 6 | Flavor Space | `POST` | `/flavor/position` | 닫음 | 200 | `text`·`scores` 둘 다 비면 `400 text_or_scores_required`. 모델 미로드 시 `409 flavor_space_not_built`. `{coordinates:{x,y,z}, flavor:{...}}`. 앱이 쓰지 않아 2026-12-28에 닫음(비회원 `401`, 회원 `403`) |
| 7 | Auth | `POST` | `/v1/auth/email/signup` | 없음 | **202** | `password` 10~128자, `nickname` NFKC 정규화 후 `^[A-Za-z0-9_가-힣]{2,20}$` 불일치 시 `422 invalid_nickname`. 중복 `409 email_already_registered` / `409 nickname_already_taken`. SMTP 실패 `503 email_delivery_failed` |
| 8 | Auth | `POST` | `/v1/auth/email/resend` | 없음 | **202** | 계정 존재·인증 여부를 노출하지 않고 항상 `{"message":"verification_email_sent_if_eligible"}`. 재발송 시 기존 미사용 토큰 즉시 무효화 |
| 9 | Auth | `POST` | `/v1/auth/email/verify` | 없음 | 200 | SHA-256 해시 대조, 만료(24h)·재사용 시 `400 invalid_or_expired_verification_token`, 비활성 계정 `403 user_unavailable`. 성공 시 즉시 `TokenOut` 발급 |
| 10 | Auth | `POST` | `/v1/auth/email/login` | 없음 | 200 | `password` 1~128자. 미존재 계정에도 타이밍 공격 방어용 Dummy Argon2 검증 수행 후 `401 invalid_credentials`. 비활성 `403 user_unavailable`, 미인증 `403 email_not_verified` |
| 11 | Auth | `POST` | `/v1/auth/oauth/google` | 없음 | 200 | 허용 목록 밖 `redirect_uri`는 Google 호출 **전** `400 invalid_redirect_uri`로 거절(code 미소모 보장). 교환 실패 `401 oauth_exchange_failed`. 신규 가입 시 `nickname` 없으면 `422 nickname_required`. 검증된 동일 이메일 기존 계정 자동 연결 |
| 12 | Auth | `POST` | `/v1/auth/oauth/kakao` | 없음 | 200 | Google과 동일 + Kakao 이메일 미제공(`email=null`, `is_email_verified=false`) 가입 허용, `is_email_valid && is_email_verified` 둘 다 참일 때만 기존 이메일 계정과 자동 연결 |
| 13 | Auth | `POST` | `/v1/auth/refresh` | 없음 | 200 | SHA-256 해시 조회 + 회전(기존 세션 `revoked_at`, `replaced_by_id` 기록). 무효·만료 `401 invalid_refresh_token`, 비활성 사용자 `403 user_unavailable` |
| 14 | Auth | `POST` | `/v1/auth/logout` | 없음 | 200 | 멱등 처리(이미 폐기·미존재 토큰이어도 `200 {"message":"logged_out"}`) |
| 15 | Auth | `GET` | `/v1/auth/me` | 필수 | 200 | 토큰 누락 `401 missing_access_token`, 만료·위조·삭제 회원 `401 invalid_access_token`, 비활성 회원 `403 user_unavailable` |
| 16 | Products | `GET` | `/v1/products/{product_id}` | 선택 | 200 | 활성 상품 공개. **비활성 상품(`is_active=false`)은 로그인 사용자가 본인 보관함(관심/마셔 봄) 또는 본인 리뷰를 보유한 경우에만 200으로 노출**, 그 외 `404 product_not_found`. `image_proxy_url` 및 로그인 시 `me` 포함 |
| 17 | Products | `GET` | `/v1/products/{product_id}/image` | 없음 | 200 | PR #24 계약: `PRODUCT_IMAGE_PROXY_ENABLED=true` 및 `https://www.connosr.com/image/*.{jpg,jpeg,png,webp}`만 허용, 최대 2MB, 리다이렉트 금지. 비활성/미허용/실패 모두 `404 image_not_available` |
| 18 | Dogam | `GET` | `/v1/dogam/countries` | 선택 | 200 | 88개국 ISO 3자리 코드 기준 집계(`total` 내림차순, `iso` 오름차순). 비로그인 시 `tasted`, `tasted_categories`, `tasted_country_count`는 `null` |
| 19 | Dogam | `GET` | `/v1/dogam/countries/{iso}/products` | 선택 (`tasted_only` 시 필수) | 200 | 쿼리 `category`, `q`(최대 100자, `%`/`_`/`\` 이스케이프 후 이름·지역 대소문자 무시 부분 일치), `tasted_only`, `limit`(1~50, 기본 20), `cursor`(Base64 JSON `[name, id]`). 미존재 ISO `404 country_not_found`, 비로그인 `tasted_only=true` 시 `401 missing_access_token`, 손상 커서 `400 invalid_cursor` |
| 20 | Reviews | `GET` | `/v1/products/{product_id}/reviews` | 없음 | 200 | 비활성 상품 `404 product_not_found`. 최신순 `(created_at DESC, id DESC)`, 커서 Base64 `created_at\|uuid`. 외부 리뷰(`external_reviews`)는 노출하지 않고 앱 리뷰만 반환 |
| 21 | Reviews | `POST` | `/v1/products/{product_id}/reviews` | 필수 | **201** | `type="short"`(15축 중 최소 1개 `0~10` **엄격 정수**, 실수·문자열·불리언·알 수 없는 필드 `422 validation_error`) 또는 `type="long"`(trim 후 10~5,000자). 중복 작성 `409 review_already_exists` |
| 22 | Reviews | `GET` | `/v1/products/{product_id}/reviews/me` | 필수 | 200 | 내 리뷰 없으면 `404 review_not_found` (주의: 상품 활성 여부보다 내 리뷰 조회 우선 — 비활성화된 상품의 내 리뷰도 조회/삭제 가능해야 함) |
| 23 | Reviews | `PUT` | `/v1/products/{product_id}/reviews/me` | 필수 | 200 | 비활성 상품 수정 시 `404 product_not_found`, 내 리뷰 없으면 `404 review_not_found`. `short↔long` 전환 및 본문 변경 시 `content_version += 1` + 기존 분석 점수 즉시 제거 |
| 24 | Reviews | `DELETE` | `/v1/products/{product_id}/reviews/me` | 필수 | **204** | 상품이 비활성화되었어도 본인 리뷰 삭제 가능. 없으면 `404 review_not_found` |
| 25 | Reviews | `POST` | `/v1/products/{product_id}/reviews/me/analysis/retry` | 필수 | **202** | `review_type == "long"` 이고 `analysis_status == "failed"` 일 때만 `pending` 전환, 아니면 `409 analysis_not_retryable` |
| 26 | Reviews | `GET` | `/v1/users/me/reviews` | 필수 | 200 | 이 엔드포인트에서만 각 리뷰 객체의 `product: {id, name, category, is_active}` 채움(나머지 리뷰 API는 `product: null`) |
| 27 | Flavor | `GET` | `/v1/products/{product_id}/flavor` | 없음 | 200 | 비활성 상품 `404 product_not_found`. 15축 고정 순서 평균(소수 둘째 자리 반올림). PR #21 필드 `app_scored_review_count`, `external_scored_review_count` 포함 |
| 28 | Recommend | `GET` | `/v1/products/{product_id}/recommendations` | 없음 | 200 | `limit` 1~30(기본 10). 비활성 상품 `404 product_not_found`. 기준 상품 유효 축 3개 미만이면 200 + `status: "insufficient_flavor_data"`, `items: []`. PR #21 `rank_score` 포함. `items[].product.image_url`은 상품 사진 주소(없으면 `null`) |
| 29 | Personal | `GET` | `/v1/users/me/products` | 필수 | 200 | `filter=all\|favorite\|tasted`, `limit` 1~50, `cursor` Base64 `timestamp\|product_id`. `tasted`는 `(tasted_at DESC, product_id ASC)`, 나머지는 `(updated_at DESC, product_id ASC)` 정렬 주의! |
| 30 | Personal | `GET` | `/v1/users/me/products/summary` | 필수 | 200 | 마셔 본 상품 기준 `tasted_count`, `favorite_count`, `categories`, `countries`(원본 국가 문자열), `average_abv`(소수 첫째 자리) |
| 31 | Personal | `GET` | `/v1/users/me/products/{product_id}` | 필수 | 200 | 보관함에 없어도 상품이 DB에 존재하면 `200 {is_favorite:false, tasted:false, tasted_at:null, updated_at:null}`. 상품 자체가 아예 없을 때만 `404 product_not_found` |
| 32 | Personal | `PUT` | `/v1/users/me/products/{product_id}/favorite` | 필수 | 200 | 활성 상품만 가능(`404 product_not_found`). 기존 `tasted_at` 보존 Upsert |
| 33 | Personal | `DELETE` | `/v1/users/me/products/{product_id}/favorite` | 필수 | 200 | 멱등 처리. `is_favorite=false` 후 `tasted_at`도 `null`이면 행 물리 삭제(`ck_user_products_state` 준수) |
| 34 | Personal | `PUT` | `/v1/users/me/products/{product_id}/tasted` | 필수 | 200 | 본문 생략 가능(현재 UTC). 타임존 없는 시각 `422 validation_error`/`tasted_at_timezone_required`, 현재+5분 초과 미래 시각 `422 tasted_at_in_future` |
| 35 | Personal | `DELETE` | `/v1/users/me/products/{product_id}/tasted` | 필수 | 200 | 멱등 처리. `tasted_at=null` 후 `is_favorite`도 `false`면 행 물리 삭제 |
| 36 | Personal | `POST` | `/v1/users/me/products/tasted:batch` | 필수 | 200 | PR #22 계약: `items` 1~100개, 배치 내 중복 `product_id` 시 `422 validation_error`, 비활성/미존재 상품 1개라도 섞이면 전체 미적용 + `404 product_not_found` (FE가 이를 받아 해당 청크만 단건 재시도함), 기존 `is_favorite` 상태 보존 |
| 37 | Personal | `GET` | `/v1/users/me/taste-report` | 필수 | 200 | 향미 있는 시음 상품 3개 이상 시 `enough_data: true` + `axes`/`top_axes`/`summary_text`, 6개 이상 시 전반·후반 비교 `trend_text` |
| 38 | Personal | `GET` | `/v1/users/me/scans` | 필수 | 200 | `(created_at DESC, id DESC)`, 커서 Base64 `created_at\|scan_uuid` |
| 39 | Personal | `DELETE` | `/v1/users/me/scans/{scan_id}` | 필수 | **204** | 미존재 또는 타인 스캔 이력 `404 scan_not_found` |

---

## 7. 단계별 실행 계획 (Phase 0 ~ Phase 4)

```mermaid
flowchart LR
    P0["Phase 0<br/>기반 구축 · Flyway V1~V2<br/>공통 오류 봉투 · 관측성"]
    P1["Phase 1<br/>인증 · 보안 고도화<br/>(Auth 9종 + Family 회전)"]
    P2["Phase 2<br/>카탈로그 · 도감 최적화<br/>보관함 · 스캔이력 (15종)"]
    P3["Phase 3<br/>리뷰 · 향미 집계 · 추천<br/>취향 리포트 (10종)"]
    P4["Phase 4<br/>Python AI 분리 · Resilience4j<br/>k6 벤치마크 · 무중단 배포"]
    P0 --> P1 --> P2 --> P3 --> P4
```

### Phase 0: 프로젝트 스캐폴딩, DB 기준선 승계 및 공통 인프라 구축
- **세부 작업**:
  1. Java 21 + Spring Boot 3.4 + Gradle(Kotlin DSL) 프로젝트 초기화 및 Virtual Threads 활성화.
  2. `V1__baseline_from_alembic_0007.sql` 작성 및 Testcontainers(`pgvector/pgvector:pg16`, `redis:7`) 통합 테스트 베이스 구축.
  3. `GlobalExceptionHandler` 구현: FastAPI v0.2 호환 `{"error":{"code","message","fields"}}` 봉투, `422 validation_error` 매핑, 민감 입력값 마스킹.
  4. 3종 `CursorCodec`(도감 JSON 배열형, 리뷰 시각|UUID형, 보관함 시각|문자열형) 유틸리티 및 단위 테스트 작성.
  5. Spring Actuator + Micrometer Prometheus + 구조화 JSON 로깅 설정.
- **의존성**: 없음 (출발 단계).
- **검증 방법**: Testcontainers 상에서 빈 DB `V1` 마이그레이션 성공 및 기존 `0007` 스키마 덤프 대비 `baseline-on-migrate` 무결성 검증, 오류 봉투 MockMvc 계약 테스트.
- **완료 기준 (DoD)**: `./gradlew check` 그린, `GET /health` 및 공통 400/401/404/405/422/500 에러 응답이 FastAPI와 100% 동일한 JSON 구조를 반환.
- **관련 문서**: `logs/01-phase0-foundation.md`, `adr/0002-persistence-and-flyway-migration-strategy.md` 검증 결과 업데이트.

### Phase 1: 인증·인가 이관 및 보안 아키텍처 고도화 (`/v1/auth/**` 9개)
- **세부 작업**:
  1. `Argon2PasswordEncoder` 기반 기존 `pwdlib` `$argon2id$` 해시 호환 검증기 + 타이밍 공격 방어용 Dummy Hash 상수 검증 구현.
  2. Raw UTF-8 시크릿 기반 `HS256` JWT 발급·검증기(`sub`, `type="access"`, `iat`, `exp`) 및 `Required` vs `Optional` 인증 필터 분리.
  3. 이메일 가입·인증·재발송·로그인 및 Google/Kakao 인가 코드 교환(`RestClient` + Resilience4j 타임아웃 + PKCE `code_verifier` 전달) 구현.
  4. `V3__refresh_session_family_and_security.sql` 적용: `SELECT ... FOR UPDATE` 동시 갱신 직렬화, **폐기된 Refresh Token 재사용 시 Family 전체 즉시 폐기(탈취 방어)**, **90일 절대 만료**, Redis 기반 인증 엔드포인트 Rate Limiting 추가.
- **의존성**: Phase 0 완료.
- **검증 방법**: Python `pwdlib`가 생성한 실제 Argon2 해시 픽스처 및 PyJWT가 발급한 토큰 픽스처 상호 호환 테스트, 동시 Refresh 경합 멀티스레드 테스트, Mock OAuth 서버 계약 테스트(기존 `test_auth_api.py` 13개 + `test_auth_integrations.py` 8개 시나리오 전수 통과).
- **완료 기준 (DoD)**: 인증 API 9개 계약 100% 일치 + Refresh Token 탈취 재사용 시 세션 패밀리 차단 통합 테스트 통과.
- **관련 문서**: `logs/02-phase1-auth-security.md`, `adr/0004-refresh-token-family-and-zero-downtime-auth.md`(신규 작성), 트러블슈팅 기록(발생 시).

### Phase 2: 카탈로그 상세·이미지 프록시·도감 성능 최적화·개인 보관함 (`/v1/products`, `/v1/dogam`, `/v1/users/me` 14개)
- **세부 작업**:
  1. `V2__dogam_country_iso_and_trgm_indexes.sql` 적용: 168,363건 `country_iso` 정규화 백필, 복합 부분 인덱스(`WHERE is_active = true`) 및 `pg_trgm` GIN 인덱스 구축.
  2. 도감 API 2종 이관: 7컬럼 경량 DTO 프로젝션, Keyset 페이지네이션, `q` 와일드카드 이스케이프(`%`, `_`, `\`) 검색, 국가 요약 Redis/Caffeine 캐싱.
  3. 상품 상세(`GET /v1/products/{id}` — 비활성 상품 본인 소유 가시성 규칙 포함) 및 옵트인 이미지 프록시(`GET /v1/products/{id}/image` — SSRF 방어 allowlist, 2MB 상한, 리다이렉트 차단) 구현.
  4. 개인 보관함(`favorite`, `tasted`, `tasted:batch` 100건 원자적 Upsert, 둘 다 해제 시 물리 삭제, `summary`) 및 스캔 이력 조회·삭제 구현.
- **의존성**: Phase 1 (`optional_user` 및 `current_user` 인증 필터).
- **검증 방법**:
  - 16.8만 건 실데이터(또는 동등 볼륨 시드) 적재 Testcontainers에서 `EXPLAIN (ANALYZE, BUFFERS)` 자동 단언: `Seq Scan` 0건, `Index Scan using ix_products_dogam_iso_*` 사용 확인.
  - `tasted:batch` 원자성(미존재 ID 1건 포함 시 전체 롤백 + `404 product_not_found`) 및 `is_favorite` 보존 테스트.
- **완료 기준 (DoD)**: 도감 국가별 목록 전 조건 로컬/스테이징 **p95 < 50ms** 달성 및 k6 Before/After 1차 측정 완료.
- **관련 문서**: `logs/03-phase2-catalog-dogam-personal.md`, `adr/0003-dogam-performance-optimization-strategy.md` 실측치 반영, `benchmarks/01-dogam-query-optimization.md`.

### Phase 3: 리뷰·15축 향미 집계·주종 정규화 추천·취향 리포트 (10개)
- **세부 작업**:
  1. 리뷰 CRUD 6종 + `StrictInt`(실수·문자열·불리언 거절) 및 `extra="forbid"` 엄격 역직렬화 구현.
  2. `SELECT ... FOR UPDATE` 비관적 잠금 및 `content_version` 증가·평가 행 즉시 삭제 정합성 구현.
  3. `GET /v1/products/{id}/flavor`: 단일 쿼리 15축 `SUM/COUNT` + `app_scored_review_count` / `external_scored_review_count` / `ai_evaluation_count` 집계 구현.
  4. `recommend/engine.py`의 `TasteSpace`(주종 내 중앙 순위 백분위, 표본 30개 미만 폴백, 구조 축 `tannin/carbonation/alcohol` 교차 주종 제외, `signature_axis` 상위 10% 필터, 브랜드 최대 2개·타 주종 34% 다양성 규칙) Java 이식 + Caffeine/Redis 프로필 캐시(리뷰 변경 이벤트 시 무효화) 적용.
  5. `GET /v1/users/me/taste-report` 이식(3개 이상 프로필, 6개 이상 전반·후반 트렌드 비교).
- **의존성**: Phase 2 완료.
- **검증 방법**: Python `test_review_postgres.py`(21개), `test_recommend_engine.py`(7개) 동일 픽스처 교차 검증 — 동일 입력에 대해 `similarity`, `rank_score`(소수 6자리), `reasons`, `reason_text` 100% 일치 확인.
- **완료 기준 (DoD)**: 무작위 200개 상품 `/flavor` 및 `/recommendations` 응답이 Python 기준선과 오차 없이 일치하며 캐시 히트 시 p95 < 20ms.
- **관련 문서**: `logs/04-phase3-reviews-flavor-recommend.md`, `benchmarks/02-recommendation-cache-benchmark.md`.

### Phase 4: 하이브리드 검색(`Matcher`), Python AI Microservice 분리, Resilience4j 및 무중단 배포 (6개 + 워커)
- **세부 작업**:
  1. `normalize.py`(`TOKEN_ALIAS`, `NOISE_TOKENS`, 한·한자·가나·라틴 유니코드 보존) + `ProductRepository.rank()`(`REPEATABLE READ`, `product_term_stats` DF 조회, `tsvector` + `search_tokens &&` GIN 후보 600개 추출) + `Matcher`(전역 IDF 코사인 유사도 + **Ratcliff/Obershelp `SequenceMatcher`** 어휘 유사도 + 속성 부스트/페널티) Java 이식.
  2. `save_web` 개선: 동기 배타 락 `REFRESH MATERIALIZED VIEW`를 제거하고 백그라운드 디바운스 `REFRESH MATERIALIZED VIEW CONCURRENTLY product_term_stats`로 전환.
  3. `V4__product_flavors_3d_coordinates.sql` 적용 및 기존 점수 보유 상품 3D 좌표 사전 백필.
  4. `python-ai` 경량 컨테이너 분리(Python 3.10 고정, 이미지 빌드 시 `transform_one` 실행 스모크 테스트 강제, `/internal/v1/*` 엔드포인트 5종 제공).
  5. Spring Core `LongReviewAnalysisWorker`(`FOR UPDATE SKIP LOCKED` + Python AI 호출 + `content_version` 검증) 및 `/scan`, `/scan_base64`, `/flavor/*` Resilience4j 서킷 브레이커 연동.
  6. `Bottle_Universe_FE`(Expo Web / Android) 전체 화면 연동 검증, k6 종합 부하 테스트(정상 부하 + Python AI 컨테이너 강제 중지 장애 격리 시나리오), Rolling/Blue-Green 무중단 배포 구성(Caddy upstream health check 연동으로 배포 중 502 제거).
- **의존성**: Phase 3 완료.
- **검증 방법**: `reports/catalog-api-check.json` 골드 쿼리 6종 점수 100% 일치 검증, Python AI 컨테이너 `docker stop` 상태에서 `/lookup`·`/scan_base64`·도감·리뷰 API 정상 응답(서킷 오픈 폴백) 카오스 테스트, FE 실연동 스모크.
- **완료 기준 (DoD)**: 39개 전 엔드포인트 계약 테스트 통과, k6 종합 벤치마크 리포트 완성, 배포 중 502 에러 0건 확인.
- **관련 문서**: `logs/05-phase4-ai-isolation-and-cutover.md`, `benchmarks/03-end-to-end-load-and-chaos-test.md`, `troubleshooting/*`, `docs/README.md` 최종 수치 마감.

---

## 8. 주요 기술 리스크 & 이관 함정 (Code-Level Pitfalls & Mitigations)

실제 `Bottle_Universe_BE`와 `Bottle_Universe_FE` 소스코드를 대조 분석하여 식별한 **8대 핵심 함정**과 대응 설계다.

### 함정 1: PostgreSQL Partial Index 조건 불일치 (`WHERE is_active` vs `is_active IS TRUE`)
- **발견 근거**: `0002_products.py`(38~39행)와 `0007_products_country_name_index.py`(11행)는 부분 인덱스를 `WHERE is_active`로 생성했으나, `dogam/service.py`(132행)는 SQLAlchemy `CatalogProduct.is_active.is_(True)`를 사용해 `WHERE products.is_active IS true`(`BooleanTest`)를 생성한다. PostgreSQL 플래너(`predtest.c`)는 `is_active = true`는 `WHERE is_active`와 동치로 증명하지만 `is_active IS TRUE`는 부분 인덱스 조건 함의로 증명하지 못해, **대만(10건) 조회에서조차 인덱스를 버리고 168,363건 전체 `Seq Scan + Sort`를 수행**했다. 또한 다중 국가 표기 `country IN ('영국', '스코틀랜드', '잉글랜드')`는 `= true`로 고쳐도 `(country, name, id)` 정렬 순서를 깨뜨려 `Bitmap Heap Scan + Sort`를 유발한다.
- **대응 방안**:
  1. `V2`에서 `country_iso` 단일 정규화 컬럼 및 `(country_iso, [category,] name, id) WHERE is_active = true` 인덱스를 생성한다.
  2. QueryDSL/JPA/JdbcClient 쿼리에서 절대 `IS TRUE` 문법을 쓰지 않고 `is_active = true`를 생성하도록 강제하며(특히 jOOQ 사용 시 `.isTrue()`가 `is true`를 생성하는 방언 특성 주의), Testcontainers에서 `EXPLAIN (FORMAT JSON)`에 `"Node Type": "Seq Scan"`이 없음을 자동 검증한다.

### 함정 2: `Matcher`의 `difflib.SequenceMatcher` vs 일반 편집 거리(Levenshtein) 불일치 및 다어절 별칭 토큰화
- **발견 근거**:
  - `bottleuniverse/matcher.py`(72행)는 어휘 점수(`0.6 * jaccard + 0.4 * ratio`) 계산에 Python 표준 `difflib.SequenceMatcher(None, qkey, k).ratio()`(**Ratcliff/Obershelp 최장 공통 연속 부분열 재귀 알고리즘**)를 사용한다. Java에서 흔히 쓰는 Apache Commons Text의 Levenshtein이나 Jaro-Winkler로 대체하면 점수가 달라져 `THETA_HIGH(0.62)` / `THETA_LOW(0.38)` 경계의 판정(`HIT` ↔ `AMBIGUOUS` ↔ `MISS`)이 깨진다.
  - `bottleuniverse/normalize.py`(14행, 34행, 46행)에서 `"하이랜드파크": "highland park"`처럼 공백이 포함된 별칭 치환 **후** 다시 `.split()`하여 `NOISE_TOKENS`(`"highland"` 포함!)를 제거하므로 최종 토큰은 `["park"]`가 된다. 토큰 단위로 먼저 불용어를 제거하거나 재분할을 생략하면 한국어 검색 매칭이 불일치한다.
- **대응 방안**: `norm_text()` → `TOKEN_ALIAS` 치환 → 재분할 → `NOISE_TOKENS` 필터 순서를 그대로 구현하고, Ratcliff/Obershelp `ratio()` 알고리즘을 Java로 정확히 포팅한 뒤 `reports/catalog-api-check.json`의 6개 기준 쿼리 점수(`0.917`, `0.891`, `0.868`, `0.924`, `0.893`, `MISS`)와 소수 셋째 자리까지 일치하는지 단위 테스트로 고정한다.

### 함정 3: `save_web`의 동기 `REFRESH MATERIALIZED VIEW` 배타 락(Exclusive Lock) 블로킹
- **발견 근거**: `products/repository.py`(21~22행, 130행)는 웹 보강 상품을 1건 저장할 때마다 트랜잭션 내부에서 `REFRESH MATERIALIZED VIEW product_term_stats`(`CONCURRENTLY` 없음!)를 동기 실행한다. PostgreSQL에서 `CONCURRENTLY` 없는 MV 갱신은 `ACCESS EXCLUSIVE` 락을 잡아, 갱신이 끝날 때까지 **모든 `/lookup` 및 `/scan`의 DF/IDF 조회(`SELECT ... FROM product_term_stats`)를 전면 블로킹**한다.
- **대응 방안**: `0002_products.py`(62행)에 이미 `CREATE UNIQUE INDEX ix_product_term_stats_token ON product_term_stats(token)`이 존재하므로 `CONCURRENTLY` 요건을 충족한다. `save_web` 트랜잭션 커밋 후 비동기 디바운스 스케줄러가 `REFRESH MATERIALIZED VIEW CONCURRENTLY product_term_stats`를 실행하도록 분리한다.

### 함정 4: `pipeline.py` 조회 경로의 런타임 LLM/UMAP 동기 결합 및 Numba Pickle 호환성
- **발견 근거**: `pipeline.py`(80~87행)는 `FLAVOR_ON_LOOKUP=1`일 때 매 `/lookup`·`/scan` 결과마다 `flavor.position(text=product_text(p))`을 동기 호출한다. `ANTHROPIC_API_KEY` 투입 시 조회 1건당 실시간 LLM API 호출이 발생할 뿐 아니라, Python 마이너 버전(3.10 vs 3.11) 차이만으로 직렬화된 UMAP Numba 객체가 런타임 `500`을 일으켰다.
- **대응 방안**: 조회 API(`/lookup`, `/scan_base64`)에서 런타임 `flavor.position()` 호출을 완전히 제거하고 `V4`의 `product_flavors` 테이블에 사전 계산된 3D 좌표를 읽어 반환한다. Python AI 컨테이너는 `python:3.10-slim` 고정 및 빌드·기동 시 `embedder.transform_one([5.0]*15)` 실제 추론 검증을 수행한다.

### 함정 5: JWT Raw UTF-8 시크릿 바이트 & 프리픽스 없는 Argon2id 해시 & Optional Auth 401 계약
- **발견 근거**:
  - `auth/security.py`(52, 56행): PyJWT는 `JWT_SECRET` 문자열을 Base64 디코딩하지 않고 **UTF-8 원문 바이트**로 HS256 서명하며, 클레임 `"type": "access"`를 검증한다.
  - `auth/security.py`(16, 33행): `pwdlib`는 `{argon2}` 접두사 없는 순수 PHC 문자열(`$argon2id$v=19$...`)을 `users.password_hash`에 저장한다.
  - `personal/router.py`(30~36행) & FE `src/auth/session.ts`(153행): 인증 선택 API라도 만료된 토큰이 들어오면 익명 폴백 대신 반드시 `401 invalid_access_token`을 반환해야 FE가 토큰을 갱신한다.
- **대응 방안**: `SecretKeySpec(secret.getBytes(UTF_8), "HmacSHA256")` 사용, `Argon2PasswordEncoder` 단독 빈 등록(접두사 불필요), Spring Security 필터에서 헤더 부재(Anonymous 통과)와 헤더 존재+검증 실패(`401 invalid_access_token` 즉시 응답)를 명확히 분기한다.

### 함정 6: Jackson 기본 타입 강제 변환(Coercion)과 리뷰 슬라이더 `StrictInt` / `extra="forbid"` 위반
- **발견 근거**: `reviews/schemas.py`(14~18, 37, 43행)는 Pydantic `StrictInt`와 `ConfigDict(extra="forbid")`를 사용하여 `7.5`, `"7"`, `true` 입력이나 허용되지 않은 추가 필드(`short`에 `body` 포함, `rating` 포함 등)를 모두 `422 validation_error`로 거절하며, `tests/test_review_schemas.py` 및 `test_review_postgres.py`(14종 검증)가 이를 강제한다. 반면 Spring Boot의 기본 Jackson `ObjectMapper`는 `"7" → 7`, `7.5 → 7` 자동 변환을 허용하고 알 수 없는 필드를 무시한다.
- **대응 방안**: 리뷰 입력 DTO에 Jackson `CoercionConfig`(Float/String/Boolean → Integer `Fail`) 및 `@JsonIgnoreProperties(ignoreUnknown = false)`(또는 전용 `ObjectReader` `FAIL_ON_UNKNOWN_PROPERTIES`)를 적용하여 14종 비정상 입력 모두 정확히 `422 validation_error`를 반환하게 한다.

### 함정 7: 긴 리뷰 비동기 분석 중 사용자 수정/삭제 경합 (`content_version` Stale Write 방지)
- **발견 근거**: `reviews/service.py`(106~116, 200~236행)는 LLM 분석(수 초 소요) 도중에는 DB 락을 잡지 않고, 분석 완료 후 반영 시점에 `ProductReview`를 `SELECT ... FOR UPDATE`로 잠근 뒤 `review.content_version == job.content_version` 및 `review.review_type == "long"`을 확인해 불일치 시 분석 결과를 폐기한다.
- **대응 방안**: Spring `@Transactional`을 ① 작업 임대 획득(`claimJobs` — `SKIP LOCKED` 후 즉시 커밋), ② 트랜잭션 밖 Python AI 호출, ③ 결과 반영(`recordResult` — `PESSIMISTIC_WRITE` + `content_version` 대조 후 커밋) 3단계로 엄격히 분리한다. 절대 LLM 호출을 `@Transactional` 메서드 안에 두어 DB 커넥션과 행 잠금을 점유하지 않도록 한다.

### 함정 8: 콜론(`:`) 포함 경로 `POST /v1/users/me/products/tasted:batch` 및 3종 커서/정렬 방향 차이
- **발견 근거**:
  - `personal/router.py`의 `/v1/users/me/products/tasted:batch`와 `/v1/users/me/products/{product_id}`가 공존한다.
  - 커서 정렬 방향이 도메인마다 다르다: 도감은 `(name ASC, id ASC)`, 리뷰·스캔은 `(created_at DESC, id DESC)`, **보관함은 `(sort_col DESC, product_id ASC)` 혼합 정렬**(`personal/service.py` 161~162행: `sort_col < at OR (sort_col == at AND product_id > key)`)이다! `user_products` 인덱스 `ix_user_products_user_updated (user_id, updated_at DESC, product_id)` 역시 `updated_at DESC, product_id ASC`로 생성되어 있으므로 정렬 방향을 `DESC, DESC`로 잘못 이식하면 커서 누락·중복과 인덱스 역방향 스캔이 발생한다.
- **대응 방안**: Spring MVC에서 리터럴 경로 `/products/tasted:batch` 매핑 우선순위를 계약 테스트로 고정하고, 각 도메인 Keyset 조건의 부등호 방향(`>` vs `<`)을 기존 SQL과 1:1 대조 테스트한다.
