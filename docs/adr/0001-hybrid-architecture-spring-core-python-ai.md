# ADR-0001: 전면 Java 포팅 대신 Spring Boot Core + Python AI Microservice 하이브리드 아키텍처 채택

- **상태 (Status)**: Accepted
- **작성일 (Date)**: 2026-12-15
- **관련 단계 / 모듈**: 전체 아키텍처 (`Phase 0 ~ Phase 4`), `bottleuniverse/{api.py, extractor.py, enricher.py, pipeline.py, flavor/*, reviews/analysis.py}`

---

## 1. 배경 및 문제 맥락 (Context)

기존 `Bottle_Universe_BE`는 단일 FastAPI 프로세스(`uvicorn`) 안에 다음 두 성격이 완전히 다른 워크로드를 혼재시키고 있었다.

1. **트랜잭션·도메인·고빈도 조회 워크로드**:
   - 회원 인증·세션 회전(`auth/`), 168,363개 카탈로그 조회·하이브리드 검색(`products/`, `matcher.py`), 88개국 도감(`dogam/`), 리뷰 CRUD·15축 집계(`reviews/`), 주종 백분위 추천(`recommend/`), 개인 보관함·시음 배치 동기화(`personal/`).
   - 엄격한 트랜잭션 경계(`FOR UPDATE`, `SKIP LOCKED`, `REPEATABLE READ`), 다중 스레드 동시성, 캐시 일관성, 낮은 p95 지연(< 50~80ms)이 핵심이다.
2. **AI / ML 과학 연산 워크로드**:
   - `VisionLLMExtractor`(`extractor.py` — Claude Vision tool-use), `WebEnricher`(`enricher.py` — Claude `web_search_20250305` 다중 턴 `pause_turn` 루프), `ClaudeReviewAnalyzer`(`reviews/analysis.py` — Structured Output JSON Schema + `ground_scores` 원문 인용 검증), `FlavorEmbedder`(`flavor/embedder.py` — `numpy` / `scikit-learn` / `umap-learn` / `numba` 기반 `flavor_embedder.pkl` 3D 좌표 변환).
   - 호출당 1.7~12초의 긴 외부 I/O 또는 Numba JIT/네이티브 연산이 발생하며 Python 생태계 의존성이 절대적이다.

실제 운영 서버(`서버_전달사항_통합.md`, 2026-11-29)에서 이 두 영역의 강결합은 직접적인 장애로 이어졌다.
- **런타임 충돌 장애**: `Dockerfile`(PR #25)의 `python:3.11-slim` 환경에서 Python 3.10으로 직렬화된 UMAP/Numba 모델(`flavor_embedder.pkl`)이 로드(`fitted: true`)까지는 통과했으나 `POST /flavor/position` 추론(`transform`) 시점에 **500 `internal_server_error`**를 일으켰고, 결국 코어 API 서버 전체의 베이스 이미지를 Python 3.10으로 다운그레이드(PR #26 `9fa1b2a`)해야 했다.
- **조회 경로 동기 블로킹 위험**: `pipeline.py`의 `_record()`(76~88행)가 `FLAVOR_ON_LOOKUP=1`일 때 매 `/lookup`·`/scan` 결과마다 `flavor.position(text=product_text(p))`을 동기 호출하도록 짜여 있어, 운영 환경에서 `ANTHROPIC_API_KEY`를 켜는 순간 단순 이름 검색 1회(`AMBIGUOUS` 후보 3개)마다 실시간 LLM 호출 3회 + UMAP 변환 3회가 코어 워커를 점유하는 구조였다.

---

## 2. 검토한 대안 (Considered Options)

### 대안 A: 100% 순수 Java / Spring Boot 단일 서버로 전면 포팅 (Python 완전 제거)
- **설명**: Anthropic 호출은 Spring AI / `RestClient`로 재작성하고, UMAP 3D 좌표 변환까지 Java 수식 또는 별도 JVM 수치 라이브러리로 대체한다.
- **장점**: 배포 아티팩트가 단일 JVM 컨테이너 1개로 단순해지고 내부 네트워크 홉이 없다.
- **단점 / 리스크**:
  - JVM 생태계에는 Python `umap-learn`(Numba 기반 stochastic k-NN 그래프 투영)과 동일한 `transform()` 결과를 보장하는 호환 구현체가 없어, 기존 학습된 `flavor_embedder.pkl` 좌표계가 완전히 깨지고 프론트엔드 3D 별자리(`UniverseEngine.ts`) 배치가 왜곡된다.
  - Anthropic `web_search_20250305` 서버 도구의 `pause_turn` 재전송 루프(`enricher.py` 90~93행) 및 `beta.messages.create`의 `output_config` JSON Schema·`server-side-fallback` 베타 기능은 공식 Python SDK(`anthropic>=0.40`)에서 가장 먼저 안정적으로 지원된다.

### 대안 B: 외부 라우팅 분리 (Caddy에서 경로별로 Spring과 기존 FastAPI로 트래픽 분할)
- **설명**: `/v1/auth`, `/v1/dogam` 등은 Spring Boot로, `/scan_base64`, `/lookup`, `/flavor/*`는 기존 FastAPI로 리버스 프록시에서 분기하고 두 서버가 동일한 PostgreSQL을 공유한다.
- **장점**: 기존 Python 스캔·검색 코드를 거의 건드리지 않고 일부 API만 Spring으로 옮길 수 있다.
- **단점 / 리스크**:
  - **Shared Database 안티패턴**: `/scan_base64`는 인증 토큰 검증(`users`), 후보 검색(`products`, `product_term_stats`), 웹 보강 쓰기(`products`, `product_sources`), 스캔 이력 저장(`scan_histories`)을 모두 수행하므로 두 프레임워크에 인증·트랜잭션·오류 봉투·스키마 모델이 이중화된다.
  - Flyway와 Alembic/SQLAlchemy 모델 간 스키마 드리프트가 발생하며, Python 컨테이너 장애 시 `/scan_base64`·`/lookup` 자체가 여전히 502로 죽는다.

### 대안 C: Spring Boot Core(단일 진입점 · 단일 DB 소유) + Stateless Python AI Microservice 경량 분리
- **설명**:
  - **Spring Boot Core (Java 21 + Virtual Threads, 2026-12-29부터 [플랫폼 스레드](../troubleshooting/02-virtual-thread-freeze.md))**가 39개 전체 외부 API, 인증/인가, PostgreSQL 단독 소유(Flyway), 카탈로그 하이브리드 검색(`Matcher`), 도감, 리뷰/집계, 추천(`TasteSpace`), 보관함, 비동기 큐(`FOR UPDATE SKIP LOCKED`), 캐시, **Resilience4j 장애 격리**를 전담한다.
  - **Python AI Microservice (Python 3.10 고정, DB 무접근)**는 내부망 전용 엔드포인트 5종(`/internal/v1/vision/extract`, `/internal/v1/enrich`, `/internal/v1/reviews/analyze`, `/internal/v1/flavor/vectorize`, `/internal/v1/flavor/position`)만 제공하는 순수 Stateless 추론기로 축소한다.
  - 상품 3D 좌표는 DB(`product_flavors`)에 사전 계산·영속화하여 `/lookup` 시점의 런타임 AI/UMAP 의존성을 제거한다.

### 대안 비교 요약

| 평가 기준 | 대안 A (100% Java 단일) | 대안 B (프록시 분기 + DB 공유) | 대안 C (Spring Core + Stateless Python AI) |
|---|---|---|---|
| UMAP 3D 좌표계(`FlavorEmbedder`) 재현·운영성 | 불가 (재설계·좌표 왜곡) | 호환 가능 | **Python 3.10 격리 + 신규 버전 백필(`backfill_product_flavors.py`)로 안정 재현** |
| DB 트랜잭션·스키마 단일 소유권 | 단일 소유 (양호) | 이중 소유 (스키마 드리프트 위험) | **Spring Core 단독 소유** (명확한 경계) |
| AI 장애·지연 시 코어 서비스 생존성 | 스레드 풀/서킷 격리 필요 | 스캔·조회 경로 동반 502 장애 | **프로세스 + Resilience4j 이중 격리 (코어 100% 생존)** |
| 배포·운영 복잡도 | 낮음 (컨테이너 1개) | 높음 (양쪽 DB/인증 동기화) | 중간 (내부 Stateless 컨테이너 1개 추가) |

---

## 3. 결정 (Decision)

**대안 C (Spring Boot Core + Stateless Python AI Microservice 하이브리드 아키텍처)** 를 채택한다.

1. 외부 클라이언트(`Bottle_Universe_FE`)와 PostgreSQL 16은 오직 **Spring Boot Core**와만 통신한다.
2. 카탈로그 후보 검색과 DF/IDF 리랭크(`matcher.py`), 주종 내 백분위 추천(`recommend/engine.py`)은 외부 AI가 아닌 결정론적 도메인 알고리즘이므로 **Java로 직접 이식**하여 내부 네트워크 홉 없이 메모리/DB에서 고속 처리한다.
3. 순수 ML/LLM 의존 영역(Claude Vision, Claude Web Search, 긴 리뷰 Structured Output 추출, UMAP `transform`)만 **Stateless Python 3.10 서비스**로 분리하고, 모든 호출을 Spring Core의 **Resilience4j(CircuitBreaker, Bulkhead) + 동기 `RestClient` 소켓 타임아웃** 뒤에 배치한다.

---

## 4. 결과 및 트레이드오프 (Consequences)

### 긍정적 효과 (Positive)
- **완벽한 장애 격리**: Python AI 컨테이너가 OOM으로 재시작되거나 Anthropic API가 30초 이상 지연되어도, Spring Core의 인증·도감·상품 상세·로컬 `/lookup`·리뷰·보관함 API는 영향 없이 동작하며 `/scan_base64` 역시 500/502 대신 서킷 브레이커 폴백(`LOW_CONFIDENCE`/`MISS` → 수동 검색 유도)으로 우아하게 저하(Graceful Degradation)된다.
- **런타임 독립성 및 워밍업 가드 확보**: Java 21 LTS와 Python 3.10을 독립 배포·스케일링할 수 있다. 특히 Numba/pynndescent 버전 차이에 따른 레거시 피클 직렬화 오류(실물 371KB pkl `KeyError: 78` 재현 확인)를 방어하기 위해 `_load_embedder()` 기동 시 `transform_one` 워밍업 검증을 강제하고, 운영 컷오버 시 `scripts/backfill_product_flavors.py`로 현재 Python 3.10 런타임에 맞는 새 `flavor_models.version` 피클·DB 좌표를 일괄 생성하는 정책을 채택했다.
- **조회 성능 극대화**: `pipeline.py`의 조회 시점 실시간 `flavor.position()` 호출을 제거하고 DB 영속 좌표(`product_flavors`)로 전환하여 `/lookup` 지연을 수백 ms~수 초에서 수십 ms로 단축한다.

### 감수하는 비용 및 완화책 (Negative & Mitigations)
- **내부 HTTP 통신 오버헤드 (~1~3ms)** → Python AI가 호출되는 경로는 원래 수백 ms~수 초가 걸리는 Vision/LLM/UMAP 추론뿐이므로 1~3ms의 로컬 루프백/브리지 오버헤드는 전체 지연의 0.2% 미만이다. 고빈도 연산(`Matcher`, `RecommendEngine`)은 Java 내부에 두어 홉 비용이 0이다.
- **두 컨테이너 간 내부 계약 관리 필요** → `/internal/v1/*` 요청·응답 JSON 스키마를 OpenAPI/Contract Test로 고정하고, `docker-compose.yml` 헬스체크 및 Python 이미지 빌드 시 `embedder.transform_one()` 스모크 검증을 강제한다.

### 검증 기준 (Verification)
- Phase 4 통합 카오스 테스트(`Phase4LookupWorkerChaosIntegrationTest`: Python AI 미연결 `base-url=http://127.0.0.1:19999` 장애 주입, Testcontainers PostgreSQL 16 + Redis 7)에서 코어 API(`/health`, `/v1/dogam/countries`, `/lookup`) HTTP 200 유지, `/scan_base64` 5xx 0건 및 `aiVision` 서킷 `OPEN` 전환, `/flavor/position` 409의 `aiVision` 미오염, `/health`의 `extractor: "stub"` 상태 전이를 검증한다. (실운영 트래픽 규모 `docker stop python-ai + k6` 부하 시험은 스테이징 컷오버 단계 후속 검증 범위다.)
