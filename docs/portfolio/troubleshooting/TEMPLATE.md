# Troubleshooting-0X: <문제 현상 및 핵심 원인 요약 제목>

- **발생일 / 해결일**: YYYY-MM-DD
- **관련 Phase / 도메인**: Phase N / `<auth | catalog | dogam | review | recommend | personal | ai-infra>`
- **심각도**: Critical (장애/데이터 오염) | High (계약 불일치/심각한 지연) | Medium (엣지케이스 오류)

---

## 1. 증상 (Symptom)

- 어떤 요청·부하·환경 조건에서 어떤 비정상 동작(HTTP 상태코드, 응답 지연, 데이터 불일치, 프론트 오작동)이 관측되었는가?
- 기대 동작(Expected) vs 실제 동작(Actual) 명시.

---

## 2. 재현 조건 및 로그 / 근거 데이터 (Reproduction & Evidence)

```text
# 실제 스택트레이스, HTTP 요청/응답 페이로드, SQL 로그, EXPLAIN 출력 등 원문 발췌 (민감 정보 마스킹)
```

- 최소 재현 절차(1 → 2 → 3).

---

## 3. 근본 원인 분석 (Root Cause Analysis)

- **표면적 원인**: (직접 예외가 터진 지점)
- **근본 원인 (Why-Why 추적)**: (프레임워크 기본 동작 차이, 트랜잭션 격리/잠금 범위, 직렬화 규칙, 플래너 동작 등 왜 그런 현상이 구조적으로 발생했는지 규명)

---

## 4. 해결 대안 비교 (Alternatives Evaluated)

| 대안 | 접근 방식 | 장점 | 단점 / 부작용 | 채택 여부 |
|---|---|---|---|---|
| 대안 1 (임시 우회) | | | | 기각 |
| 대안 2 (구조적 해결) | | | | **채택** |

---

## 5. 적용한 해결책 (Resolution)

- 수정한 클래스·메서드·설정·SQL 요약 (핵심 코드 스니펫 전/후 비교).

---

## 6. 재발 방지 및 회귀 테스트 (Prevention & Regression Test)

- **추가한 자동화 테스트**: `src/test/java/app/bottleuniverse/.../*Test.java` (`testMethodName`)
- **아키텍처/팀 규칙 반영 사항**: (동일 유형의 실수가 다른 도메인에서 반복되지 않도록 추가한 정적 검증·공통 유틸·체크리스트)
