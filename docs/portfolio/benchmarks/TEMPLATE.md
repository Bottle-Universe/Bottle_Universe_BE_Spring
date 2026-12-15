# Benchmark-0X: <벤치마크 대상 기능 / API 명>

- **측정일**: YYYY-MM-DD
- **관련 Phase / PR**: Phase N / PR `#00`
- **관련 ADR**: `docs/portfolio/adr/000X-*.md`

---

## 1. 측정 목적 및 가설

- **문제 정의**: (As-Is에서 관측된 병목 수치와 원인 요약)
- **검증 가설**: "<변경 사항(인덱스/캐시/프로젝션/비동기 분리)>을 적용하면 동일 168,363건 데이터셋과 동시성 조건에서 p95 응답 시간이 `A ms`에서 `B ms` 이하로 감소하고 에러율 0%를 유지할 것이다."

---

## 2. 실험 환경 및 통제 변수 (Environment & Dataset)

Before(FastAPI)와 After(Spring Boot) 비교의 공정성을 위해 **하드웨어·DB 리소스·데이터 건수를 동일하게 고정**한다.

| 항목 | 설정값 |
|---|---|
| 호스트 머신 / OS | (예: Apple M-series / AWS EC2 t3.small, CPU 코어·RAM 명시) |
| 컨테이너 리소스 제한 | App: `--cpus=2 --memory=1g` / PostgreSQL 16: `--cpus=2 --memory=1g` / Redis 7: `--memory=256m` |
| 데이터 볼륨 | `products`: **168,363건** (활성) / `external_reviews`: **4,701건** / `flavor_observations`: **4,665건** / 테스트 회원 및 시음 기록: `N건` |
| 런타임 설정 | As-Is: Python 3.10 + Uvicorn / To-Be: Temurin JDK 21 (Virtual Threads ON) + Spring Boot 3.4 + HikariCP `maximum-pool-size=20` |
| 부하 도구 및 시나리오 | k6 v0.5x — Warm-up `15s` → Ramp-up `30s` → Sustain `60s` (`VUs = 10 / 50`) |

---

## 3. DB 실행계획 비교 (`EXPLAIN (ANALYZE, BUFFERS)`)

### 3.1 Before (As-Is SQL & Plan)
```sql
-- 실행된 원본 SQL
```
```text
-- EXPLAIN (ANALYZE, BUFFERS) 출력 원문 (Planning Time, Execution Time, Shared Hit/Read 포함)
```

### 3.2 After (To-Be SQL & Plan)
```sql
-- 최적화된 SQL
```
```text
-- EXPLAIN (ANALYZE, BUFFERS) 출력 원문 (Planning Time, Execution Time, Shared Hit/Read 포함)
```

### 3.3 DB 계층 핵심 지표 비교

| 지표 | Before (As-Is) | After (To-Be) | 변화율 |
|---|---:|---:|---:|
| 스캔 방식 (Node Type) | `Seq Scan + Sort` | `Index Scan` | Sort 제거 |
| 읽은 버퍼 수 (`Shared Hit + Read`) | 00,000 blocks | 00 blocks | -00.0% |
| DB Execution Time | 0,000.0 ms | 0.00 ms | -00.0% |

---

## 4. 애플리케이션 부하 테스트 비교 (k6)

| 시나리오 / VU | 지표 | Before (FastAPI) | After (Spring Boot) | 개선 배수 / 변화율 |
|---|---|---:|---:|---:|
| 단독 / 10 VU | **p50** (Median) | 000.0 ms | 00.0 ms | -00.0% |
| 단독 / 10 VU | **p95** | 0,000.0 ms | 00.0 ms | -00.0% |
| 단독 / 10 VU | **p99** | 0,000.0 ms | 00.0 ms | -00.0% |
| 고부하 / 50 VU | **Throughput (RPS)** | 0.0 req/s | 000.0 req/s | **00.0x 향상** |
| 고부하 / 50 VU | **Error Rate (%)** | 00.0% | **0.00%** | 타임아웃 해소 |

---

## 5. 결론 및 한계점

- **목표 달성 여부**: (SLO 달성 여부 판정)
- **남은 병목 / 추가 개선 여지**: (데이터가 100만 건으로 증가할 때의 한계 등 솔직한 엔지니어링 고찰)
- **재현 스크립트 경로**: `perf/k6/<script-name>.js`
