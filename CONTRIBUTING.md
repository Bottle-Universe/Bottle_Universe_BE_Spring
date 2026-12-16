# 기여 및 개발 컨벤션 가이드 (Contributing & Engineering Conventions)

이 문서는 **Bottle Universe Spring Boot 백엔드**의 브랜치 전략, 커밋·PR·이슈 작성 규칙, 데이터베이스 마이그레이션 원칙 및 코드 리뷰 기준을 정의합니다.

---

## 1. 브랜치 및 머지 전략 (GitHub Flow)

- **`main`**: 항상 배포 가능하고 모든 CI(`Spring Boot + Testcontainers` · `Python AI`)가 통과한 상태를 유지합니다.
- **작업 브랜치 명명**:
  - Phase 단위 이관: `phase/<번호>-<도메인>` (예: `phase/1-auth-security`, `phase/2-catalog-dogam`)
  - 일반 기능·수정·성능·문서: `feat/<주제>`, `fix/<주제>`, `perf/<주제>`, `docs/<주제>`, `chore/<주제>`
- **PR 머지 전략**:
  - **기본값 (Squash & Merge)**: 단일 기능·버그 수정·설정 변경 PR은 깔끔한 1커밋으로 `main`에 병합합니다.
  - **예외 (Merge Commit)**: 대형 Phase PR에서 `feat` 구현 커밋과 코드 리뷰 지적 사항 개선(`fix`) 커밋 이력을 포트폴리오/감사 목적으로 분리 보존해야 할 때 사용합니다.

---

## 2. 언어 및 커밋 메시지 컨벤션

- **커밋 제목**: **영문 Conventional Commits** (`<type>(<scope>): <subject>`)
  - 명령형 현재 시제, 소문자 시작, 마침표 생략, 72자 이내 권장
  - 허용 타입: `feat`, `fix`, `perf`, `refactor`, `test`, `docs`, `ci`, `chore`, `build`
  - 예시:
    - `feat(phase1): migrate auth 9 APIs with Argon2id/HS256 parity and refresh family revocation`
    - `perf(dogam): replace country IN scan with country_iso composite partial index`
    - `fix(phase3): align Pydantic v2 discriminated-union 422 locations and binary rounding`
    - `chore(repo): configure GitHub Actions CI, templates, and conventions`
- **PR 본문 · 이슈 · ADR · 작업일지 · 코드 주석**: **한국어**로 작성합니다.

---

## 3. 데이터베이스 마이그레이션 원칙 (Flyway Expand/Contract)

1. **기존 스키마 무중단 승계**: `V1__baseline_from_alembic_0007.sql`은 기존 FastAPI Alembic `0007`과 1:1 동등합니다.
2. **Expand 단계 우선**: FastAPI 롤백·병행 운영이 깨지지 않도록 신규 컬럼은 먼저 `NULL` 허용으로 추가하고 백필/트리거로 채웁니다. `NOT NULL` 강제나 구 컬럼 제거(Contract)는 컷오버 완료 후 별도 버전에서 수행합니다.
3. **부분 인덱스 술어 규칙**: PostgreSQL 플래너의 함의 증명(`predtest.c`)을 위해 SQL 쿼리에서 `is_active IS TRUE`를 금지하고 항상 `is_active = true`를 사용합니다.
4. **불변 이력 원칙**: 이미 공유 환경에 적용된 마이그레이션 파일의 체크섬을 수정하지 않습니다.

---

## 4. 코드 스타일 및 품질 기준

- 포맷팅은 루트 `.editorconfig`를 따릅니다(UTF-8, LF, Java/Python/SQL 4-space, YAML/JSON/MD 2-space).
- **실제 DB 기반 검증**: H2/SQLite 모킹 대신 Testcontainers(`pgvector/pgvector:pg16` + `redis:7-alpine`)로 PostgreSQL `CHECK`, `GIN`, `tsvector`, `FOR UPDATE SKIP LOCKED`, `EXPLAIN (ANALYZE, BUFFERS)`를 직접 검증합니다.
- **교차 코드 리뷰 및 포트폴리오 연동**:
  - 모든 Phase PR은 코드 리뷰에서 도출된 `P0/P1` 지적 사항을 전수 해소하고 회귀 테스트를 추가한 뒤 병합합니다.
  - 코드 변경과 함께 `docs/portfolio/`(작업 일지·ADR·벤치마크·허브 `README.md`)를 동일 PR에서 갱신합니다.

---

## 5. 로컬 검증 명령어

```bash
# Java 21 지정 전체 빌드 + 단위·계약·Testcontainers 통합 테스트
JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew check --rerun-tasks

# Python 3.10 AI 서비스 계약 테스트 (Phase 4 이후)
cd python-ai && PYTHONPATH=. python -m unittest discover -s tests -v
```
