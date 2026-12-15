# 00. As-Is 기준선 기록 (FastAPI 백엔드 및 실서버 운영 현황)

- **기록일**: 2026-12-15
- **분석 대상**:
  - `Bottle_Universe_BE` 로컬 `HEAD`(`0f06719`, 2026-11-23, PR #15) 및 원격 배포 브랜치 `origin/main`(`c377784`, 2026-11-29, PR #16~#26)
  - `Bottle_Universe_FE/docs/서버_전달사항_통합.md` (2026-11-28~29 실서버 `https://api.bottleuniverse.app` 검증 결과)
  - `Bottle_Universe_BE/reports/{catalog-import.json, catalog-api-check.json, review-analysis-smoke.json}`
- **목적**: Java 21 / Spring Boot 마이그레이션 이후 모든 성능·안정성·보안 개선 효과를 객관적으로 대조할 **변경 전(Before) 정량 기준선**을 확정한다.

---

## 1. 기존 시스템(As-Is) 기술 스택 및 배포 토폴로지

| 항목 | 현재 구성 (`Bottle_Universe_BE`) | 근거 파일 |
|---|---|---|
| 런타임 / 웹 프레임워크 | Python 3.10 (`Dockerfile` PR #26에서 3.11→3.10 다운그레이드) + FastAPI 0.110+ + 단일 `uvicorn` 프로세스 | `Dockerfile`, `entrypoint.sh`, `pyproject.toml` |
| DB / ORM / 마이그레이션 | PostgreSQL 16 (`pgvector/pgvector:pg16`, 확장은 미활성) + SQLAlchemy 2.0 (동기 `psycopg` 3) + Alembic (`0001`~`0007`) | `docker-compose.yml`, `bottleuniverse/database.py`, `alembic/versions/` |
| 인증 / 암호화 | `PyJWT`(HS256, Access 15분) + 불투명 Refresh Token(SHA-256 해시 DB 저장, 30일 미사용 만료) + `pwdlib[argon2]` 비밀번호 해시 | `bottleuniverse/auth/security.py`, `auth/config.py` |
| AI / 향미 의존성 | `anthropic>=0.40`(Claude Vision, Web Search, Review Analysis), `numpy`, `scikit-learn`, `umap-learn>=0.5`, 루트 체크인 `flavor_embedder.pkl`(371KB) | `requirements.txt`, `bottleuniverse/extractor.py`, `flavor/embedder.py` |
| 운영 인프라 / 리버스 프록시 | AWS EC2(`3.36.98.178`, `ap-northeast-2`) + Caddy 2(`api.bottleuniverse.app`, `auth.bottleuniverse.app`, `read_timeout 60s`) + GitHub Actions SSH 이미지 전송 후 `--force-recreate app` | `Caddyfile`, `docker-compose.prod.yml`, `.github/workflows/deploy.yml` |

---

## 2. 데이터 규모 및 스키마 정량 현황

### 2.1 카탈로그 및 향미 데이터 볼륨 (`reports/` & `docs/reviews-flavor-api.md` §10)

| 항목 | 정확한 수치 | 비고 |
|---|---:|---|
| 원본 CSV 입력 행 수 (`주류_통합_데이터셋_최종완성.csv`, 104.7MB) | **168,319 행** | `증류주` 58건 제외 → 초기 적재 **168,261건** (적재 소요 260.7초) |
| 초기 적재 주종 분포 | 위스키 **3,305** · 와인 **116,156** · 맥주 **47,388** · 사케 **1,412** | 도수(`abv`) 누락 `NULL` **4,462건** (앱 기본 바틀 55개 중 27개 누락) |
| `0005_export_dataset` 반영 후 전체 활성 상품 (`dataset_size`) | **168,363 건** | 기존 상품 갱신 2,707건 + 신규(`ws_`, Vivino) 102건 추가 |
| 도감 매핑 가능 상품 (`88개국` ISO 3166-1 numeric) | **168,176 건** | 국가 미상/빈 문자열 187건 제외 (`docs/dogam-api.md`) |
| 외부 리뷰 원문 (`external_reviews`) | **4,701 건** | `expert_review` 2,567건 · `user_review` 2,134건 (위스키 1,462개 · 와인 1,347개 = 총 **2,809개** 상품 대상) |
| 적재된 향미 평가 (`flavor_observations`) | **4,665 건** | `product_ai` 2,566건 · `external_review` 2,099건 (점수 미추출 36건 제외). 사용자 리뷰 3개 이상 보유 상품 **438개** |
| 외부 이미지 URL 보유 상품 | **332 건** | 주로 `www.connosr.com` (브라우저 Referer 핫링크 `403` 차단 발생) |

### 2.2 DB 객체 현황 (`0001_auth` ~ `0007_products_country_name`)

- **업무 테이블 11개**: `users`, `social_accounts`, `email_verifications`, `refresh_sessions`, `products`, `product_sources`, `product_reviews`, `external_reviews`, `flavor_observations`, `user_products`, `scan_histories`
- **Materialized View 1개**: `product_term_stats` (`token`, `document_frequency`, `corpus_size` — `token=''` 행에 전체 활성 상품 수 보관)
- **트리거 1개**: `products_search_document` (`BEFORE INSERT OR UPDATE OF search_text` → `to_tsvector('simple', NEW.search_text)`)
- **목표 대비 미구현 테이블 6개 (`docs/database-spec.md`)**: `refresh_session_families`, `flavor_models`, `product_flavors`, `posts`, `comments`, `post_likes`, `friend_connections`, `user_blocks` 중 커뮤니티 제외 코어 보강 대상은 **세션 패밀리**와 **향미 좌표 영속화(`flavor_models`/`product_flavors`)** 다.

---

## 3. API 엔드포인트 및 자동화 테스트 현황

### 3.1 OpenAPI v0.2.0 엔드포인트 수 (`origin/main` 기준 총 39개)

| 도메인 | 라우터 파일 | 엔드포인트 수 | 목록 요약 |
|---|---|---:|---|
| System / Health | `bottleuniverse/api.py` | 1 | `GET /health` |
| Scan / Lookup | `bottleuniverse/api.py` | 3 | `POST /lookup`, `POST /scan`, `POST /scan_base64` |
| Flavor Space | `bottleuniverse/api.py` | 2 | `POST /flavor/vectorize`, `POST /flavor/position` |
| Auth | `bottleuniverse/auth/router.py` | 9 | 이메일 4종(`signup`, `resend`, `verify`, `login`), OAuth 2종(`google`, `kakao`), `refresh`, `logout`, `me` |
| Products | `bottleuniverse/products/router.py` | 2 | `GET /v1/products/{id}`, `GET /v1/products/{id}/image`*(PR #24)* |
| Dogam | `bottleuniverse/dogam/router.py` | 2 | `GET /v1/dogam/countries`, `GET /v1/dogam/countries/{iso}/products`*(PR #20 `q` 검색)* |
| Reviews & Flavor | `bottleuniverse/reviews/router.py` | 8 | 상품 리뷰 목록/작성, 내 리뷰 조회/수정/삭제/재분석, 내가 쓴 리뷰 목록, 상품 15축 향미 집계 |
| Recommendations | `bottleuniverse/recommend/router.py` | 1 | `GET /v1/products/{id}/recommendations` |
| Personal & Scans | `bottleuniverse/personal/router.py` | 11 | 보관함 목록/요약/단건상태, `favorite` PUT/DELETE, `tasted` PUT/DELETE, `tasted:batch` POST*(PR #22)*, `taste-report`, `scans` GET/DELETE |
| **합계** | — | **39** | 프론트 연동 중 35개 (`scan`, `flavor/vectorize`, `flavor/position`, `health` 4개는 앱 직접 미호출) |

### 3.2 기존 Pytest 테스트 스위트 현황

- 로컬 `HEAD`(`0f06719`) 기준: **12개 파일, 총 108개 테스트 함수**
  - 인증: `test_auth_api.py`(13), `test_auth_integrations.py`(8), `test_auth_settings.py`(4) = 25개
  - 상품/검색: `test_product_postgres.py`(10), `test_product_import.py`(7), `test_product_flavor_file.py`(2) = 19개
  - 도감: `test_dogam_postgres.py`(11)
  - 개인 기록: `test_personal_postgres.py`(11)
  - 리뷰/분석: `test_review_postgres.py`(21), `test_review_analysis.py`(9), `test_review_schemas.py`(5) = 35개
  - 추천: `test_recommend_engine.py`(7)
- `origin/main`(`c377784`) 추가분: `test_image_proxy.py` 및 배치·도감 검색·ABV 백필 테스트 추가.

---

## 4. 성능 기준선(Before) 및 실서버 장애·병목 기록

### 4.1 API별 응답 지연 측정치

| API / 시나리오 | 측정 환경 | 측정치 (Before) | 출처 |
|---|---|---:|---|
| `GET /v1/dogam/countries/826/products?limit=50` (첫 요청, Cold) | 실서버 EC2 (`2026-11-28`) | **29,100 ms (29.1s)** | `서버_전달사항_통합.md` #14 |
| `GET /v1/dogam/countries/826/products?limit=50` (단독 Warm) | 실서버 EC2 (`2026-11-29`) | **5,900 ms (5.9s)** | `서버_전달사항_통합.md` #14 |
| `GET /v1/dogam/countries/826/products?limit=50&category=위스키` | 실서버 EC2 (`2026-11-29`) | **6,900 ms (6.9s)** | `서버_전달사항_통합.md` #14 |
| `GET /v1/dogam/countries/840/products?limit=50` (미국) | 실서버 EC2 (`2026-11-29`) | **6,800 ms (6.8s)** | `서버_전달사항_통합.md` #14 |
| `GET /v1/dogam/countries/840/products?limit=50&q=lagavulin` | 실서버 EC2 (`2026-11-29`) | **6,700 ms (6.7s)** | `서버_전달사항_통합.md` #14 |
| `GET /v1/dogam/countries/158/products?limit=50` (대만, 총 10건) | 실서버 EC2 (`2026-11-28`) | **6,600 ms (6.6s)** | `서버_전달사항_통합.md` #14 |
| `GET /v1/dogam/countries/840/products` (동시 요청 시) | 실서버 EC2 (`2026-11-28`) | **60,200 ms (60.2s)** / 맥주 필터 **30s 후 HTTP 500** | `서버_전달사항_통합.md` #14 |
| `GET /v1/dogam/countries` (프로세스 내 5분 캐시 히트 시) | 실서버 EC2 (`2026-11-28`) | **20 ms (0.02s)** | `서버_전달사항_통합.md` #14 |
| `GET /v1/products/{id}` | 실서버 EC2 (`2026-11-28`) | **100 ms (0.1s)** | `서버_전달사항_통합.md` #14 |
| `GET /v1/products/{id}/flavor` | 실서버 EC2 (`2026-11-28`) | **200 ms (0.2s)** | `서버_전달사항_통합.md` #14 |
| `POST /lookup` (실서버 단건 / 로컬 30회 표본) | 실서버 EC2 / 로컬 PG16 (168,261건, AI 비활성) | 실서버 **~1,000 ms** (간헐 **502**) / 로컬 **p50 108.6ms, p95 143.6ms** | `서버_전달사항_통합.md` #15, `reports/catalog-api-check.json` |
| 긴 리뷰 LLM 분석 (`anthropic/claude-opus-5.5`, `effort=low`) | BizRouter 실호출 5건 스모크 | 건당 **1.67 ~ 2.85s** (평균 입력 1,662 tok / 출력 95 tok, 건당 약 12.2원) | `reports/review-analysis-smoke.json` |

### 4.2 코드·실행계획 수준에서 확인한 실서버 이슈 근본 원인 요약

1. **도감 6~7초 고정 지연 및 동시 요청 500 (`dogam/service.py` + `0007_products_country_name`)**:
   - 부분 인덱스(`WHERE is_active`)와 SQLAlchemy 쿼리 조건(`WHERE products.is_active IS true`) 간 PostgreSQL 플래너 함의 증명 불일치로 인덱스가 전면 무시되어 매 요청 **168,363행 × 28컬럼 Full `Seq Scan + Sort`** 실행.
   - `= true`로 수정하더라도 `country IN ('영국', '스코틀랜드', '잉글랜드')` 다중 조건이 `(country, name, id)` B-Tree 정렬을 깨뜨려 `Bitmap Heap Scan + Sort` 발생, `category` 필터 및 `q`(`ILIKE '%...%'`) 전용 인덱스도 부재.
2. **`/flavor/position` 500 및 `/lookup` 좌표 누락 (`Dockerfile` + `flavor/embedder.py` + `pipeline.py`)**:
   - 초기 `Dockerfile`에서 `pip install .`로 선택 의존성 `umap-learn`이 누락되어 미학습 상태(`409`)였다가, PR #25에서 `.[flavor]`를 설치했으나 `python:3.11-slim` 런타임에서 Python 3.10 기반 Numba 피클(`flavor_embedder.pkl`)의 `transform()`이 크래시하여 `500` 발생(PR #26에서 `python:3.10-slim`으로 긴급 우회). 이때 `pipeline.py` `_record()`는 `try ... except Exception`으로 오류를 삼켜 `/lookup`에서 좌표가 조용히 빠짐.
   - 더 근본적으로, 조회 시점(`_record`)마다 `product_text(p)`로 벡터화 + UMAP 변환을 동기 수행하는 구조 자체가 운영 환경에서 LLM 활성화 시 심각한 지연 폭탄이 됨.
3. **`/lookup` 간헐적 502 Bad Gateway (`deploy.yml` + `docker-compose.prod.yml` + `products/repository.py`)**:
   - 단일 `app` 컨테이너를 `--force-recreate`로 교체하는 배포 중 다운타임과 단일 `uvicorn` 워커의 동기 블로킹(및 `save_web`의 `REFRESH MATERIALIZED VIEW` 배타 락)이 겹칠 때 Caddy가 업스트림 응답을 받지 못해 502 반환.
4. **외부 이미지 프록시 404 (`products/image_proxy.py`)**:
   - 코드상 `PRODUCT_IMAGE_PROXY_ENABLED=1` 환경변수가 켜져 있고 호스트가 `https://www.connosr.com/image/*`인 경우에만 동작하도록 옵트인 설계되어 있으나, 운영 `.env` 미활성화 및 타 출처(`sake_0474` 등) 미지원으로 전부 `404 image_not_available` 반환.
5. **보안·운영 미완성 부채 (`auth/service.py`, `recommend/router.py`)**:
   - Refresh Token 회전 시 행 잠금(`FOR UPDATE`) 부재, 폐기 토큰 재사용 시 세션 패밀리 폐기 미구현, 90일 절대 만료 미구현, API Rate Limit 부재.
   - 추천 및 취향 리포트 호출마다 `active_flavor_profiles(db)`가 4,665개 `flavor_observations`를 매번 DB에서 재집계하고 인메모리 캐시가 없음.
   - 로컬/실서버 환경변수에 `ANTHROPIC_API_KEY` 미투입 시 `/health`가 `extractor: "stub"`, `vectorizer: "stub"`으로 동작하며 부정문(`not sweet at all` → `sweet: 7`) 오분석 발생.
