# Phase 4 작업 일지: 하이브리드 검색(`Matcher`) · AI 마이크로서비스 격리 · Resilience4j · 긴 리뷰 워커 · 39개 API 완결

- **작업 기간**: 2026-12-16
- **브랜치**: `phase/4-ai-isolation`
- **관련 ADR / 벤치마크**: [ADR-0001](../adr/0001-hybrid-architecture-spring-core-python-ai.md), [Benchmark-03](../benchmarks/03-end-to-end-load-and-chaos-test.md)

---

## 1. 구현 범위 (잔여 6개 엔드포인트 + V4 + 워커 + Python 3.10 AI 서비스)

### 1.1 Flyway `V4__product_flavors_3d_coordinates.sql`
- `flavor_models` 및 `product_flavors` 테이블을 추가해 3D 향미 좌표를 조회 시점 실시간 LLM+UMAP 계산에서 **사전 계산 영속화 조인**으로 전환.

### 1.2 하이브리드 라벨 검색 & 매칭 엔진 (`lookup/`)
- `TextNormalizer`: `normalize.py` 1:1 이식(`TOKEN_ALIAS` 13종 → 재분할 → `NOISE_TOKENS` 21종, CJK 유지).
- `SequenceMatcher`: Python `difflib.SequenceMatcher` Ratcliff/Obershelp 알고리즘 정밀 이식.
- `LookupMatcher`: 전역 `product_term_stats` DF/IDF 기반 TF-IDF 코사인 + `0.6*Jaccard + 0.4*SequenceMatcher` + 5종 속성 소프트 리랭크(`producer/age/vintage/abv/cask`).
- `HybridLookupService` + `CatalogTermStatsRefresher`: `REPEATABLE READ` GIN FTS + `search_tokens &&` 검색, 5가지 판정(`HIT/AMBIGUOUS/LOW_CONFIDENCE/ENRICHED/MISS`), `saveWeb` 시 30초 최소 간격 비동기 쓰로틀 `REFRESH MATERIALIZED VIEW CONCURRENTLY` (신규 웹 보강 상품의 전역 DF/IDF 반영은 최대 30초 지연 트레이드오프).

### 1.3 Resilience4j 장애 격리 & Python 3.10 AI 마이크로서비스 (`infra/ai/`, `python-ai/`)
- `HttpPythonAiGateway`: `aiVision`, `aiEnrich`, `aiFlavor`, `aiReviewAnalysis` 도메인별 CircuitBreaker + Bulkhead + 타임아웃(`aiVision` Java `HttpClient` 23s 벽시계 기한·취소 / Python 비동기 비전 20s 벽시계 기한·동시성 상한, `aiFlavor` 8s · `aiEnrich` 45s[Python 전체 마감 38s 초과] · `aiReviewAnalysis` 50s 동기 `RestClient`) + `X-Internal-Token` 인증 + 도메인별 장애 처리(`aiVision` 이미지 스캔 실패 시 503 `vision_unavailable` 및 이력 미저장, 업스트림 이미지 거절 400/413은 422 `validation_error`로 서킷 제외, 벌크헤드/Python 포화도 서킷 제외, 힌트 전용 `/scan`·`StubFlavorVectorizer`·`aiEnrich` `MISS` 폴백).
- `python-ai/`: `python:3.10-slim` 고정 Dockerfile(`numpy`/`scikit-learn`/`umap-learn` 및 `FlavorEmbedder` 포함), **BizRouter** 게이트웨이 연동:
  - `/internal/v1/vision/extract`: Claude Vision 추출(API 키 미설정 시 힌트 폴백)
  - `/internal/v1/enrich`: 원본 `enricher.py`의 `web_search_20250305` + `pause_turn` 루프 + `emit_product` 1:1 이식, 전체 벽시계 마감(`ENRICH_TOTAL_DEADLINE_SECONDS=38s`, `WEB_ENRICH_ENABLED=false` 옵트인 기본값)
  - `/internal/v1/flavor/vectorize` · `/internal/v1/flavor/position`: LLM 벡터화 및 `FlavorEmbedder`(`BOTTLE_FLAVOR_MODEL_PATH`, `./models:/models:ro`) 3D 투영. 기동 시 `transform_one` 워밍업 검증 실패(예: 구 Numba/pynndescent 레거시 피클 `KeyError: 78`) 시 `None` 처리해 `/internal/health`가 정직하게 `flavor_space_fitted: false`를 보고. 운영 3D 좌표계는 호스트에서 `scripts/backfill_product_flavors.py` 실행(읽기/쓰기 트랜잭션 분리 + 임시 파일 저장→DB 커밋→원자적 rename, 관찰 데이터 없는 상품은 미생성 의도) 후 `docker compose restart python-ai`로 활성화.
  - `/internal/v1/reviews/analyze`: Anthropic SDK 예외(401/403/404/429/502/504) 명시적 HTTP 매핑 및 계약 테스트(`python-ai/tests/test_main.py`, `HttpPythonAiGatewayContractTest`) 완비.

### 1.4 잔여 엔드포인트 & 긴 리뷰 비동기 워커
- `POST /lookup`, `POST /scan`(Optional Auth + `scan_histories` 저장), `POST /scan_base64`(data URL 프리픽스 제거), `POST /flavor/vectorize`, `POST /flavor/position`, `GET /health`(AI 상태 비차단 결합).
- `LongReviewAnalysisWorker` + `ReviewEvidenceGrounder`: `FOR UPDATE SKIP LOCKED` 임대 커밋 → 무잠금 AI 호출 및 원문 인용 검증 → `FOR UPDATE` + `content_version` 일치 검증(Stale Write 차단) + `FlavorObservationChangedEvent` 발행.

---

## 2. 39개 API 이관 완결 현황

- Phase 0: `GET /health` (1개)
- Phase 1: Auth 9개 (`/v1/auth/...`)
- Phase 2: 도감 2개 + 상품 상세/이미지 프록시 2개 + 개인 보관함 8개 + 스캔 이력 2개 (14개)
- Phase 3: 리뷰 CRUD/재시도 7개 + 향미 집계 1개 + 추천 1개 + 취향 리포트 1개 (10개)
- Phase 4: 검색/스캔 3개 (`/lookup`, `/scan`, `/scan_base64`) + 향미 2개 (`/flavor/vectorize`, `/flavor/position`) (5개)
- **합계: 39 / 39개 API 엔드포인트 매핑 및 통합·단위 테스트 범위 검증 완료** (실운영 3D 좌표 노출은 `scripts/backfill_product_flavors.py`로 모델 피클 생성·적재 후 활성화).

---

## 4. Phase 4 교차 리뷰(코드 리뷰 봇) · PM 봇 조건부 보류 반영 내역

- **P0-1 (`@EnableScheduling` + `LongReviewAnalysisScheduler`)**: 운영 주기 폴링 러너(`batch-size=3 < lease 300s / timeout 50s`), 다중 인스턴스 `FOR UPDATE OF r SKIP LOCKED` 안전성, 설정 오류 시 `config-backoff-seconds` 쿨다운 및 자동 실행 통합 테스트(`LongReviewSchedulerWiringTest`) 완비.
- **P0-2 / PM P1-A·P1-B·P1-C (`python-ai` 실구현 + 예외 매핑 + 3D 적재 경로)**:
  - `enrich_product`에 `web_search_20250305` + `pause_turn` 루프 + `emit_product`(`found`/confidence) 1:1 이식 및 `WEB_ENRICH_ENABLED` 플래그 기반 정직한 `/internal/health` 보고.
  - `app/embedder.py`(`FlavorEmbedder` + 레거시 `bottleuniverse.flavor.embedder` 호환 Unpickler), `requirements.txt`(`numpy`/`scikit-learn`/`umap-learn`/`psycopg`), `docker-compose.yml` `./models:/models:ro` 볼륨 마운트, `scripts/backfill_product_flavors.py` 운영 배치 적재 잡 구현.
  - Anthropic SDK 예외 핸들러(`401/403/404/429/502/504`) 및 Python/Java 양측 계약 테스트(`python-ai/tests/test_main.py`, `HttpPythonAiGatewayContractTest`) 추가.
- **P1-1 / P1-2 / P1-3 / P1-4 / PM P2 (Resilience4j 서킷 브레이커 정교화)**:
  - `@Bulkhead`의 중복 `fallbackMethod` 제거(예외가 바깥 `@CircuitBreaker`로 전파되어 10회 실패 시 실제 `OPEN` 전환 검증).
  - `aiFlavor` 인스턴스 분리 + `ApiException` ignoreExceptions 설정(`/flavor/position` 409가 `/scan` `aiVision`을 절대 오염시키지 않음).
  - `aiReviewAnalysis` ignoreExceptions에 `AiConfigUnavailableException` + `NonRetryableReviewAnalysisException` 제외, `CallNotPermittedException`·`BulkheadFullException` 시 `releaseJob(30s)`로 시도 횟수 환원 + `AiConfigUnavailableException` 시 잔여 배치 전체 반납·중단 + Step 3 `analysis_attempts` 리스 소유권 검증.
- **P1-5 / PM P2 (`saveWeb` Python 1:1 계약 일치)**: 64자리 SHA-256 `web_` ID 골드 픽스처 검증(`web_e03613c9...`), `content_hash` 키(`price_usd`/`rating`/`rating_scale_max` 포함) 일치, `pg_advisory_xact_lock(6142824)`, 비활성 중복 미부활, `abv`/NUL/신뢰도 검증, `product_sources(web_ondemand, unreviewed)` 기록, 30초 쓰로틀 `CONCURRENTLY` MV 갱신.
- **PM 조건부 승인 잔여 P1 2건 및 P2 마감 반영**:
  - **P1 #1 (UMAP 레거시 pkl `KeyError: 78` 방어 및 정책 명문화)**: `_load_embedder()`에 `transform_one` 워밍업 스모크 검증 및 실패 시 `None` 폴백(정직한 `flavor_space_fitted: false` 보고)을 추가하고 단위 테스트 검증 완료. ADR-0001 및 일지 05를 "신규 Python 3.10 런타임 `backfill_product_flavors.py` 재생성 정책"으로 정정.
  - **P1 #2 (`web_search` enrich 타임아웃 예산 정렬)**: Python 전체 루프 벽시계 마감(`ENRICH_TOTAL_DEADLINE_SECONDS=38s`) < Spring `enrichClient` read timeout(`45s`)으로 정렬하고 `WEB_ENRICH_ENABLED=false` 안전 옵트인 기본값 적용.
  - **P2 (`backfill_product_flavors.py` 운영 안전성)**: SELECT 후 읽기 트랜잭션 종료(`idle in transaction` 제거), 임시 파일 저장 → DB 커밋 → `os.replace` 원자적 교체, 실행 후 `docker compose restart python-ai` 절차 명문화.
- **P1-6 / P1-7 / P3 & 마이그레이션 유의사항**: `TextNormalizer` `U+3000`/NBSP 유니코드 공백 분리 + `SequenceMatcher` UTF-32 코드포인트 배열, `ScanHistoryService.recordScanSafely` `REQUIRES_NEW` 롤백 안전성, `/scan_base64` `@NotNull` 422 검증. *(주의: 리뷰 반영 과정에서 `V3`/`V4` 체크섬이 수정되었으므로 기존 공유 DB에 이미 초기 `V3`/`V4`가 적용된 경우 `flyway repair` 또는 신규 마이그레이션 적용이 필요하다.)*

---

## 5. AI 사용량 제한 (2026-12-28 추가)

- **배경**: 라벨 스캔과 웹 검색은 부를 때마다 AI 비용이 든다. 그런데 비회원도 쓸 수 있고, 동시에 부르는 수(Bulkhead)만 제한할 뿐 횟수는 제한하지 않았다. 웹 검색은 한 번에 스캔의 10배쯤 드는데, 이름을 입력하거나 라벨을 스캔했을 때 도감에 없으면 저절로 나갔다.
- **웹 검색은 버튼으로만**: 앱에서 "웹에서 찾기"를 눌렀을 때(`/lookup`의 `web_search: true`)만 웹에서 찾는다. 도감에 비슷한 술이 있어도 찾는다. 이름 입력(`web_search: false`)과 라벨 스캔은 도감에서만 찾는다.
  - `web_search`를 보내지 않는 앱(1.1.0, 1.2.0 빌드 13까지)은 보낸 값으로 구분한다. 이름 하나뿐이면 입력하는 동안 나간 검색이므로 도감에서만 찾는다. 라벨에서 읽은 값이면 버튼을 누른 것이므로, 도감에 없을 때 웹에서 찾는다.
- **제한**: `AiUsageLimiter`가 횟수를 Redis에 센다. 스캔은 한국 시간 자정부터, 웹 검색은 매달 1일 자정부터 다시 센다. 둘은 따로 센다.

  | 대상 | 세는 단위 | 라벨 스캔 | 웹 검색 |
  |---|---|---|---|
  | 회원 | 계정 | 하루 50번 (`AI_MEMBER_DAILY_LIMIT`) | 한 달 10번 (`AI_WEB_SEARCH_MONTHLY_LIMIT`) |
  | 비회원 | IP | 하루 10번 (`AI_GUEST_DAILY_LIMIT`) | 한 달 10번 (위와 같은 설정) |

  - AI를 부르기 직전에 센다. 이미지 파일이 아닌 요청은 세지 않는다. AI가 실패한 스캔은 비용이 들었을 수 있어 센다. 서킷이 열렸거나 동시 처리 수를 넘어 부르지 못한 스캔도 구분하지 않고 센다.
  - 웹 검색은 횟수가 적으므로, AI가 검색하지 못한 요청(연결 실패, 서킷 열림, 동시 처리 수 초과)은 횟수를 되돌려준다. 시간이 초과됐거나 검색하는 중에 끊긴 요청은 비용이 들었을 수 있어 되돌려주지 않는다.
  - Redis가 멈추면 제한하지 않고 통과시킨다. 인증 요청 제한과 같은 방식이며, Lua 스크립트를 `FixedWindowRateLimiter`로 옮겨 함께 쓴다. 횟수를 0으로 정한 호출은 Redis가 멈춰도 막는다.
- **응답**:
  - 스캔은 횟수를 넘으면 `429 rate_limit_exceeded`와 `Retry-After`(자정까지 남은 초)로 거절한다. 비회원 횟수가 0이면 `401 missing_access_token`이다.
  - 웹 검색은 거절하지 않고 `MISS`에 `web_skipped`를 더해, 웹에도 없는 것과 찾아보지 못한 것을 앱이 구분할 수 있게 했다. 값은 `monthly_limit`(한 달 횟수를 다 씀), `login_required`, `unavailable`(AI가 답하지 못함)이다.
  - `/lookup`과 스캔 응답의 `web_searches_left`는 이번 달에 남은 웹 검색 횟수다. 앱이 버튼 옆에 보여준다.
  - `/lookup`도 로그인 정보를 읽는다. 토큰을 보내지 않는 앱 1.2.0 빌드 12까지는 회원도 IP로 센다. 토큰이 잘못되면 다른 선택 인증 API처럼 `401 invalid_access_token`이다.
- **비회원 차단**: 스토어에 있는 앱 1.1.0은 거절된 스캔을 서버 장애로 안내한다. 로그인을 안내하는 버전이 스토어에 나올 때까지 비회원에게 10번을 허용하고, 그 뒤 `AI_GUEST_DAILY_LIMIT=0`으로 바꾼다.
- **닫은 주소**: `/flavor/vectorize`와 `/flavor/position`도 AI를 부르지만 앱은 쓴 적이 없다. 비회원에게는 `401`, 회원에게는 `403`을 돌려준다.
- **검증**: `AiUsageLimitIntegrationTest`가 실제 Redis로 계정별·IP별 횟수, 위조한 `X-Forwarded-For`, 동시 요청 40개, 거절할 때 AI를 부르지 않는 것, 이름 입력과 스캔이 웹 검색으로 이어지지 않는 것을 확인한다. `VisionScanFailureIntegrationTest`는 웹 검색이 실패했을 때 되돌려주는 경우와 아닌 경우를 확인한다.

---

## 6. 라벨 읽기·웹 검색 모델을 Sonnet 5.6으로 지정 (2026-12-28 추가)

- **배경**: 코드에는 라벨 읽기와 웹 검색 모델이 Claude Sonnet 4.5로 적혀 있었다. 4.5는 지원이 끝났고 비즈라우터의 모델 목록에도 없다. 비즈라우터는 4.5로 보낸 요청을 이미 Sonnet 5.6으로 넘기고 있었다(응답의 `model` 값으로 확인). 모델은 바뀌었는데 요청은 4.5에 맞춘 그대로였다.
- **바꾼 것**:
  - `VISION_MODEL`과 `ENRICH_MODEL`의 기본값을 `anthropic/claude-sonnet-5.6`으로 바꾸고, 서버 환경 변수로도 정할 수 있게 했다. 긴 리뷰 분석(`REVIEW_ANALYSIS_MODEL`)은 그대로다.
  - 5.6은 생각을 끌 수 없고, 생각에 쓴 토큰도 `max_tokens`에 들어간다. `effort`를 `low`로 보내고 `max_tokens`를 라벨 읽기 512 → 2048, 웹 검색 1200 → 4096으로 늘렸다.
  - 웹 검색 결과는 모델이 도구 호출을 끝까지 쓴 경우(`stop_reason=tool_use`)에만 돌려준다. 답이 중간에 끊기면 이유를 로그에 남기고 찾지 못한 것으로 답한다.
- **확인**: 운영 서버에서 같은 사진 22장과 검색어 2개를 두 설정으로 돌렸다. 둘 다 5.6이 답했으므로 4.5와의 비교가 아니다. 사진은 위키미디어 커먼즈에서 고르고, 정답은 시험 전에 사진을 확대해 라벨 글자를 읽어 적어 두었다.

  | | `effort` 없음(기본값 `medium`) | `effort: low` |
  |---|---:|---:|
  | 이름·브랜드 | 39/39 | 39/39 |
  | 주종 | 22/22 | 22/22 |
  | 숙성 연수·도수·빈티지 | 10/10 | 10/10 |
  | 라벨 읽기 시간 평균 / 최대 | 2.6초 / 3.5초 | 2.4초 / 3.5초 |
  | 라벨 읽기 출력 토큰 평균 / 최대 | 200 / 317 | 172 / 322 |
  | 웹 검색 시간 | 8.2초, 7.0초 | 8.8초, 5.7초 |
  | 웹 검색 출력 토큰 | 835, 869 | 937, 631 |

  - 라벨 읽기 결과에는 차이가 없었다. 웹 검색은 이전 한도 1,200토큰의 70% 안팎을 이미 쓰고 있어, 검색을 더 하는 술에서는 답이 잘릴 수 있었다.
  - 공개 단가로 계산한 비용은 라벨 읽기 한 번에 약 0.7센트, 웹 검색 한 번에 약 7.6센트다.
- **되돌리기**: 운영 서버의 `.env.prod`에 `VISION_MODEL`이나 `ENRICH_MODEL`을 다른 모델(예: `anthropic/claude-sonnet-5.5`)로 적고 `python-ai` 컨테이너만 다시 띄운다. `effort`를 받는 모델이어야 한다. Haiku 4.5는 400으로 거절한다. 배포할 때의 상태 확인은 모델을 부르지 않으므로, 바꾼 뒤에는 스캔과 웹 검색을 한 번씩 직접 불러 본다.

---

## 7. 맥주 라벨을 양조장으로도 찾기 (2027-01-02 추가)

- **배경**: 맥주 47,388개는 `brand`와 `attributes.producer`에 양조장이 아니라 맥주 이름이 들어 있다. 라벨에서 양조장과 이름을 함께 읽으면 생산자가 다르다고 보아 점수를 깎았다. 표본 450개를 "양조장 + 이름"으로 찾으면 8개만 확정하고 218개는 찾지 못했다.
- **정한 것**: 맥주는 `brand`에 양조장을 넣고, `attributes.producer`는 이름 첫머리로 둔다. 이름을 입력해 찾을 때 `producer`와 견주므로, 여기에 양조장을 넣으면 한국어 이름이 없는 맥주는 이름을 그대로 적어도 절반 넘게 나오지 않았다.
- **바꾼 것** (`LookupMatcher`, `brand`와 `producer`가 다른 상품에만 해당한다):
  - 라벨의 생산자를 `producer`뿐 아니라 `brand`와도 견준다.
  - 글자가 비슷한 정도를 `brand`를 넣은 것과 뺀 것 두 가지로 재고 높은 쪽을 쓴다. 이름만 읽은 라벨의 점수가 양조장 때문에 낮아지지 않는다.
- **순서**: 이 변경을 먼저 배포하고, 기존 맥주의 `brand`를 채운 뒤, 새 맥주를 넣는다. 지금은 맥주의 `brand`와 `producer`가 모두 같아서 배포만으로는 맥주를 찾는 결과가 달라지지 않는다. 기존 맥주의 양조장을 비워 둔 채 새 맥주를 넣으면, 기존 맥주의 라벨이 같은 양조장의 새 맥주로 잘못 확정된다.
- **확인**: 로컬 DB에서 단계마다 쟀다. "양조장 + 이름"은 기존 맥주 450개, 나머지는 네 주종에서 뽑은 499개다. 라벨 사진이 아니라 읽은 글자로 시험했다.

  | 단계 | 양조장 + 이름: 맞음 / 틀림 | 이름 입력: 확정 | 이름만 읽은 라벨: 확정 |
  |---|---:|---:|---:|
  | 지금 | 8 / 5 | 460 | 472 |
  | 이 변경만 배포 | 8 / 5 | 460 | 472 |
  | 기존 맥주 47,235개에 양조장 | 447 / 3 | 460 | 472 |
  | 새 맥주 17,945개 추가 | 446 / 4 | 460 | 473 |

  새 맥주 450개는 "양조장 + 이름"으로 449개를 맞게 확정했다.
- **운영에 넣은 결과** (2027-01-02): 기존 맥주 47,226개에 양조장을 채우고 새 맥주 17,945개를 넣었다. 운영에서 "양조장 + 이름" 100개(기존 60, 새 맥주 40)를 찾으니 모두 맞게 확정했다.

---

## 8. 흔한 단어가 든 검색을 빠르게 하고 간헐적인 502 없애기 (2027-01-02 추가)

### 8.1 검색이 읽는 상품 줄이기

- **배경**: 단어가 하나라도 겹치는 상품을 모두 읽어 몇 개 겹치는지 센 뒤 600개만 남겼다. 흔한 단어가 들면 한 번에 상품 표를 만 쪽 넘게 읽는다. 운영 DB는 메모리가 상품 표보다 작아 대부분을 디스크에서 읽으므로, 긴 이름을 찾는 데 3~11초가 걸렸고 셋이 겹치자 30초를 넘긴 것도 있었다. 또 검색할 때마다 상품이 있는지 보려고 전체를 셌다.
- **바꾼 것**:
  - 드문 단어는 하나만 겹쳐도 읽고, 흔한 단어는 둘 이상 겹칠 때만 읽는다(`CandidateTerms`). 둘이 함께 들었는지는 색인만 보고 알 수 있다. 드문 단어부터 더해 상품 수의 합이 1,000을 넘지 않는 데까지를 드문 단어로 본다. 상품에 있는 단어 중 가장 드문 것은 이보다 흔해도 혼자 찾는다. 긴 한국어 이름과 숫자는 8.3에서 다르게 바꿨다.
  - 상품이 있는지는 하나만 찾아 확인한다.
- **확인**: 운영과 같은 상품 189,298개를 넣은 로컬 DB(`shared_buffers`도 운영과 같은 180MB)에서, 같은 질의를 전과 후의 서버에 보냈다. 읽은 양은 질의 하나의 평균이고 한 쪽은 8KB다.

  | 질의 | 디스크에서 읽은 쪽: 전 → 후 | 메모리까지 모두: 전 → 후 |
  |---|---:|---:|
  | 라벨(생산자 + 이름) | 2,525 → 425 | 79,343 → 5,997 |
  | 원어 이름 입력 | 4,958 → 1,254 | 97,916 → 9,137 |
  | 이름 앞부분 입력 | 2,048 → 419 | 64,777 → 3,500 |
  | 한국어 이름 입력 | 968 → 73 | 65,888 → 1,098 |

  네 주종에서 뽑은 7,473개의 결과는 다음과 같다. 맞게 확정한 수는 라벨·이름·한국어 이름에서 모두 그대로다. 단어를 빼고 엉뚱한 단어를 넣은 라벨 1,400개에서는 맞는 상품이 후보에 든 것이 1,045개에서 1,058개로 늘었다. 글자를 틀리게 읽은 라벨과 입력 2,800개에서는 확정한 수가 467개로 같고, 후보에 든 것은 1,298개에서 1,295개가 됐다.
- **달라지는 것**: 흔한 단어만 여러 개 적었는데 함께 든 상품이 없으면(예: barolo summer) 단어 하나만 겹치는 상품을 보여 주던 것이 "없음"이 되기도 한다.

### 8.2 간헐적인 502

- **원인**: Caddy는 쉬는 연결을 2분 동안 두고 다시 쓰는데, Spring(Tomcat)은 60초 쉰 연결을 끊는다. 끊기는 순간에 POST를 보내면 Caddy는 다시 보내지 않고 502를 준다. [Caddy 문서](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy)에도 같은 경고가 있다.
- **바꾼 것**: Caddy가 쉬는 연결을 30초만 둔다(`deploy/Caddyfile`).
- **확인**: 1초 쉰 연결을 끊는 서버를 Caddy 뒤에 두고 POST를 1초 안팎 간격으로 1,200번 보냈다. 기본 설정에서는 38번이 502였고, 그보다 짧게 두니 한 번도 없었다.

### 8.3 긴 한국어 이름을 처음 찾을 때 느리던 것

- **배경**: 8.1을 배포한 뒤에도 "아미치 나파 밸리 소비뇽 블랑 2015" 같은 이름은 처음 찾을 때 7초가 걸렸다. 한국어 이름은 상품의 단어에 거의 없어서, 상품에 있는 단어 중 가장 드문 것이 "블랑", "셰리"처럼 종류를 가리키는 말이나 연도가 된다. 그 단어 하나로 상품 수천 개를 읽었지만, 답은 그다음에 하는 한국어 이름 검색이 찾았다.
- **바꾼 것** (`CandidateTerms`):
  - 한글이 든 검색어가 세 단어 이상이면 흔한 단어 하나로는 찾지 않는다. 너무 흔해서 빼는 단어도 적은 단어로 센다.
  - 그런 검색어의 한글 단어와 숫자는 상품 수의 합이 100을 넘지 않을 때만 혼자 찾는다. 영어로 바꿔 찾는 단어에는 상표(발베니 → balvenie)가 있어 1,000을 그대로 쓴다.
  - 흔한 숫자는 숫자만 적었을 때만 혼자 찾는다. 연도나 숙성 연수만 같은 상품은 찾는 상품이 아니다.
- **확인**: 8.1과 같은 로컬 DB에서 질의마다 읽은 쪽(메모리와 디스크 모두)을 `auto_explain`으로 셌다.

  | 질의 | 평균 | 가운데값 | 가장 많은 것 |
  |---|---:|---:|---:|
  | 한국어 와인 이름 400개 | 13,062 → 760 | 4,777 → 126 | 100,539 → 18,799 |
  | 네 주종의 한국어 이름 473개 | 4,902 → 815 | 206 → 105 | 98,913 → 21,023 |

  라벨·원어 이름·한국어 이름·글자를 틀린 것 등 17,734개를 전과 후의 서버에 보냈다. 맞게 확정한 수와 맞는 상품이 후보에 든 수는 모든 종류에서 줄지 않았다.
- **달라지는 것**: 없는 이름에 숫자를 붙여 적으면(예: 조니워커 블랙 17) 이름이 "17"인 맥주처럼 숫자만 같은 술을 보여 주던 것이 "없음"이 된다.
