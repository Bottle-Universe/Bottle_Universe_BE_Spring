# Bottle Universe Backend (Spring Boot Core + Python AI)

[![CI](https://github.com/Bottle-Universe/Bottle_Universe_BE_Spring/actions/workflows/ci.yml/badge.svg)](https://github.com/Bottle-Universe/Bottle_Universe_BE_Spring/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-21%20LTS-007396?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.4.5-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16%20(pgvector)-4169E1?logo=postgresql&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white)

> 기존 FastAPI 단일 백엔드(`Bottle_Universe_BE`, 39개 API · 16.8만 건 주류 카탈로그)의 **실운영 병목·런타임 장애·동시성 한계를 해결**하기 위해 **Java 21(Virtual Threads) / Spring Boot 3.4 Core + Stateless Python 3.10 AI Microservice** 하이브리드 아키텍처로 재구축한 백엔드 프로젝트입니다.

---

## 1. 프로젝트 목표 및 아키텍처

프론트엔드(Expo Web / Android) **코드 변경 0줄(100% API 계약 하위 호환)** 을 유지하면서 다음 5가지 엔지니어링 문제를 정량적으로 해결합니다.

1. **도감 6~7초(초회 29.1초) 병목 해소**: PostgreSQL 부분 인덱스 함의 실패(`is_active IS TRUE` vs `= true`) 및 다중 국가 표기 `IN` 정렬 붕괴를 `country_iso` 정규화·복합 부분 인덱스·`pg_trgm`·Tuple Keyset으로 해결
2. **AI/ML 장애 격리**: 단일 프로세스 UMAP/Numba 충돌 및 동기 LLM 결합을 제거하고, Spring Core(단일 진입점·단일 DB 소유) + Stateless Python 3.10 AI(BizRouter) + Resilience4j 도메인별 서킷 브레이커로 분리
3. **16.8만 건 하이브리드 라벨 검색 이식**: PostgreSQL GIN FTS + `search_tokens &&` + 전역 DF/IDF + Ratcliff/Obershelp(`SequenceMatcher`) 이식 및 무락 `REFRESH MATERIALIZED VIEW CONCURRENTLY` 적용
4. **동시성·캐시 정합성 확보**: `FOR UPDATE SKIP LOCKED` + `content_version` 3단계 비동기 리뷰 분석 워커(Stale Write 차단) 및 세대(Generation) 키 격리 + `AFTER_COMMIT` 무효화 `TasteSpace` 추천 캐시
5. **무중단 인증 호환 및 보안 고도화**: 기존 `pwdlib` Argon2id / Raw UTF-8 HS256 JWT 무중단 호환 + Refresh Session Family 탈취 감지 + Redis Lua Rate Limit

```mermaid
flowchart LR
    Client["Expo Web / Android Client<br/>(39 APIs · Zero FE Changes)"] --> Core

    subgraph Core["Spring Boot 3.4.5 Core (Java 21 Virtual Threads)"]
        Auth["Auth & Security<br/>Argon2id · HS256 · Redis Lua RL"]
        Catalog["Dogam · Catalog · Personal<br/>country_iso Index · Keyset · SSRF Proxy"]
        Review["Reviews · Flavor · Recommend<br/>StrictInt · TasteSpace L1 · Async Worker"]
        Lookup["Hybrid Search Engine<br/>GIN FTS · DF/IDF · SequenceMatcher"]
        CB["Resilience4j<br/>aiVision · aiEnrich · aiFlavor · aiReviewAnalysis"]
        Lookup --> CB
        Review --> CB
    end

    Core --> PG[("PostgreSQL 16<br/>pgvector · pg_trgm · Flyway")]
    Core --> Redis[("Redis 7<br/>Rate Limit · L2 Cache")]
    CB -- "X-Internal-Token<br/>Fallback on Failure" --> PyAI["Python 3.10 AI Microservice<br/>Vision · Web Search · UMAP · Review LLM"]
    PyAI --> BizRouter["BizRouter AI Gateway<br/>(Anthropic Compatible)"]
```

---

## 2. 마이그레이션 로드맵 & 포트폴리오 기록

모든 아키텍처 의사결정(ADR), 실행계획(`EXPLAIN ANALYZE`)·캐시·카오스 검증 리포트, 단계별 작업 일지는 **[포트폴리오 허브 (`docs/portfolio/README.md`)](./docs/portfolio/README.md)** 에서 추적합니다.

| 단계 | 브랜치 | 핵심 범위 | 관련 문서 |
|---|---|---|---|
| **Baseline & Phase 0** | `main` | 39개 API 전수 분석, Spring Boot 3.4 스캐폴딩, Flyway `V1`(Alembic 0007 승계), `422` 오류 봉투, 3종 커서 코덱, Testcontainers | [마스터 계획](./docs/migration/MIGRATION_PLAN.md) · [Phase 0 일지](./docs/portfolio/logs/01-phase0-foundation.md) |
| **Phase 1** | `phase/1-auth-security` | 인증 9개 API 무중단 호환(Argon2id/HS256), `V2` Refresh Family 탈취 감지 + Grace Window, Redis Lua Rate Limit | [ADR-0002](./docs/portfolio/adr/0002-persistence-and-flyway-migration-strategy.md) |
| **Phase 2** | `phase/2-catalog-dogam` | 도감 `V3` `country_iso` 복합 부분 인덱스·`pg_trgm`, 상품 상세·이미지 프록시, 보관함(`tasted:batch`)·스캔 이력 (14개 API) | [ADR-0003](./docs/portfolio/adr/0003-dogam-performance-optimization-strategy.md) |
| **Phase 3** | `phase/3-reviews-recommend` | 리뷰 CRUD(`StrictInt`/`content_version`), 15축 실시간 집계, `TasteSpace` 백분위 추천 캐시, 취향 리포트 (10개 API) | [포트폴리오 허브](./docs/portfolio/README.md) |
| **Phase 4** | `phase/4-ai-isolation` | 하이브리드 검색(`Matcher`), `V4` 3D 좌표, Resilience4j 장애 격리, 긴 리뷰 스케줄 워커, Python 3.10 BizRouter AI 분리 (5개 API + `/health`) | [ADR-0001](./docs/portfolio/adr/0001-hybrid-architecture-spring-core-python-ai.md) |

---

## 3. 기술 스택

| 영역 | 기술 |
|---|---|
| **Core Runtime** | Java 21 LTS (Virtual Threads), Spring Boot 3.4.5, Spring Security, Spring Data JPA + `JdbcClient` + QueryDSL 5.1 |
| **Database & Migration** | PostgreSQL 16 (`pgvector`, `pg_trgm`, `tsvector`, Partial Index, `SKIP LOCKED`), Flyway |
| **Cache & Resilience** | Caffeine (L1), Redis 7 (Rate Limit Lua · L2), Resilience4j 2.2 (`CircuitBreaker`, `Bulkhead`) |
| **AI Microservice** | Python 3.10, FastAPI, BizRouter (Anthropic SDK), `umap-learn` / `scikit-learn` / `numpy` |
| **Observability & Test** | Spring Boot Actuator + Micrometer Prometheus, ECS Structured JSON Logging, JUnit 5 + Testcontainers |

---

## 4. 로컬 실행 및 테스트

### 사전 요구사항
- JDK 21 (Temurin / OpenJDK 21)
- Docker (PostgreSQL 16 · Redis 7 실행 및 Testcontainers)

### 인프라 기동 및 애플리케이션 실행
```bash
# 1. 환경변수 파일 준비
cp .env.example .env

# 2. PostgreSQL 16 (pgvector) + Redis 7 기동
docker compose up -d postgres redis

# 3. Spring Boot 실행 (포트 8000)
./gradlew bootRun
```

### 테스트 실행 (실제 PostgreSQL 16 + Redis 7 컨테이너 기반)
```bash
./gradlew check --rerun-tasks
```

---

## 5. 개발 컨벤션

브랜치 전략(GitHub Flow), Conventional Commits, PR/이슈 작성 및 Flyway 규칙은 [CONTRIBUTING.md](./CONTRIBUTING.md)를 참고해 주세요.
