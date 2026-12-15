# 01. Testcontainers + Docker Engine 29 API 버전 충돌 및 테스트 Prometheus 404 해결

- **발생 일자**: 2026-12-15
- **관련 Phase**: Phase 0 (기반 구축 및 통합 테스트 환경)
- **영향 범위**: `Phase0FoundationIntegrationTest` (Testcontainers PG16 + Redis 7 실행)

---

## 1. 증상 (Symptom)

1. macOS Colima(Docker Engine `29.5.2`) 환경에서 `./gradlew check` 실행 시 단위·계약 테스트 11건은 통과했으나, Testcontainers를 사용하는 통합 테스트 4건이 컨테이너 기동 단계에서 `IllegalStateException: Could not find a valid Docker environment`로 실패했다.
2. Docker 연결 해결 후 15건 중 14건이 통과했으나 `GET /actuator/prometheus` 호출 테스트만 `404 NOT_FOUND`를 반환했다.

---

## 2. 재현 및 핵심 에러 로그

```text
BadRequestException (Status 400:
  {"message":"client version 1.32 is too old. Minimum supported API version is 1.40, please upgrade your client to a newer version"}
)
```

- Testcontainers 버전: Spring Boot 3.4.5 BOM 기본 `1.20.6`
- Docker Engine 버전: `29.5.2` (API `1.54`, 최소 지원 API `1.40`)

---

## 3. 근본 원인 (Root Cause)

1. **Docker Engine 29 최소 API 상향 vs `docker-java` 기본값**:
   - Docker Engine 29부터 하위 호환 최소 API 버전이 `1.40`으로 올라갔으나, `docker-java`(Testcontainers 1.20.6 내장)는 명시 설정이 없으면 구형 API `1.32`로 요청을 전송한다.
   - 또한 macOS Colima는 `/var/run/docker.sock` 대신 `~/.colima/default/docker.sock`을 사용하므로 `DOCKER_HOST` 미지정 시 기본 Unix 소켓 탐색이 실패한다.
2. **Spring Boot 테스트 컨텍스트의 Metrics Export 기본 비활성화**:
   - Spring Boot 3.x는 `@SpringBootTest` 실행 시 외부 모니터링 서버로 테스트 지표가 오염되는 것을 막기 위해 `management.prometheus.metrics.export.enabled`를 기본적으로 `false`로 둔다.

---

## 4. 대안 비교 및 적용 해결책

| 대안 | 장점 | 단점 | 채택 |
|---|---|---|---|
| 로컬 `~/.docker-java.properties` 수동 생성 | 빠른 우회 | 팀원/CI 환경마다 재현성 깨짐 | ❌ |
| `build.gradle.kts`에 Testcontainers BOM `1.21.4` + `systemProperty("api.version", "1.44")` + Colima 소켓 자동 감지 | 코드로 버전 관리, 모든 macOS/Linux CI에서 무설정 동작 | 없음 | ✅ |
| `application-test.yml`에 `management.prometheus.metrics.export.enabled: true` 명시 | 통합 테스트에서도 실제 스크래핑 엔드포인트 검증 가능 | 없음 | ✅ |

---

## 5. 검증 및 재발 방지

- 수정 후 `JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew check` 실행:
  - Testcontainers가 `unix:///Users/imingyu/.colima/default/docker.sock` (Server `29.5.2`, API `1.54`)에 정상 연결
  - `pgvector/pgvector:pg16` + `redis:7-alpine` 기동 및 **15/15 테스트 통과 (5초)**
- 재발 방지: `Phase0FoundationIntegrationTest#redisL2ConnectionActuatorAndBizRouterConfigAreReady`가 Redis, `/actuator/health`, `/actuator/prometheus`를 CI 매 빌드마다 자동 검증한다.
