# 02. 동시 요청이 맞물려 서버 전체가 멈춤 (가상 스레드 · 캐시 잠금 · 연결 풀)

- **발생 일자**: 2026-12-28 ~ 2026-12-29 (운영)
- **관련 Phase**: Phase 0 (가상 스레드), Phase 3 (추천 캐시)
- **영향 범위**: 모든 API. 세 번 멈췄다.

| 시작 (KST) | 길이 | 끝난 까닭 |
|---|---:|---|
| 12-28 12:55 | 30분 | 저절로 풀림 |
| 12-29 07:49 | 24분 | 저절로 풀림 |
| 12-29 12:42 | 21분 | 앱 서버 재시작 |

---

## 1. 증상 (Symptom)

- Caddy가 모든 요청에 503을 돌려준다. 앱 서버 컨테이너는 켜져 있고 재시작한 기록도 없지만 `/health`에 답하지 않아 `unhealthy`다.
- 앱 서버가 CPU 2개 중 1.26개를 계속 쓴다. 메모리는 572MB / 1.75GB이고, DB는 CPU 4%에 연결 6개로 한가하다.
- 앱 서버 로그에는 원인이 남지 않는다.

---

## 2. 멈춘 순간의 스레드

상품 상세 2, 향미 2, 내 리뷰 1, 추천 2로 모두 7개 요청이 끝나지 않고 있었다. 그중 셋이 서로를 기다렸다.

```text
# 추천 A: 캐시 잠금을 쥔 채 DB 연결을 돌려주는 중 (일꾼 스레드 1을 차지)
java.lang.VirtualThread.parkOnCarrierThread
com.zaxxer.hikari.util.ConcurrentBag.requite(ConcurrentBag.java:184)
app.bottleuniverse.review.ReviewRepository.findActiveFlavorProfiles
app.bottleuniverse.recommend.TasteSpaceCacheService.loadSnapshot
com.github.benmanes.caffeine.cache.BoundedLocalCache.doComputeIfAbsent

# 추천 B: A가 쥔 잠금을 기다리는 중 (일꾼 스레드 2를 차지)
java.util.concurrent.ConcurrentHashMap.compute
com.github.benmanes.caffeine.cache.BoundedLocalCache.doComputeIfAbsent
app.bottleuniverse.recommend.TasteSpaceCacheService.getSnapshot

# 향미 C: DB 연결을 기다리는 중. 움직일 일꾼 스레드가 없다
java.util.concurrent.SynchronousQueue.poll
com.zaxxer.hikari.util.ConcurrentBag.borrow(ConcurrentBag.java:151)
app.bottleuniverse.review.ReviewController.getProductFlavor
```

운영 이미지는 JRE라 `jcmd`가 없고, `kill -3`으로는 가상 스레드가 보이지 않는다. JVM의 attach 소켓(`/tmp/.java_pid1`)에 `Thread.dump_to_file` 명령을 직접 보내 기록을 떴다.

---

## 3. 근본 원인 (Root Cause)

세 가지가 겹쳤다.

1. **Java 21의 가상 스레드는 `synchronized` 안에서 기다릴 때 일꾼(carrier) 스레드를 놓지 않는다.** 일꾼 스레드는 CPU 수만큼이고 운영 서버는 2개다.
2. **추천 캐시가 잠금을 쥔 채 DB를 읽었다.** Caffeine의 `cache.get(key, 읽는 함수)`는 함수가 끝날 때까지 `synchronized`를 쥔다.
3. **HikariCP 5.1은 연결을 돌려줄 때, 기다리는 요청이 있으면 그 요청이 받아 갈 때까지 제자리에서 되풀이한다.**

그래서 이렇게 맞물린다.

1. A가 캐시 잠금을 쥐고 DB를 읽는다. 연결이 모자라 C가 연결을 기다린다.
2. B가 A의 잠금을 기다리며 일꾼 스레드 하나를 차지한다.
3. A가 연결을 돌려주려는데 C가 아직 기다리는 것으로 되어 있어, 남은 일꾼 스레드를 차지한 채 C를 기다린다.
4. C는 일꾼 스레드가 없어 움직이지 못한다. `/health`도 마찬가지다.

연결의 최대 수명(기본 30분)이 지나 HikariCP가 그 연결을 버려야 A가 빠져나온다. 저절로 풀린 두 번이 모두 30분을 넘지 않은 까닭이다. 최대 수명을 30초와 60초로 줄인 서버는 29초와 59초 만에 풀렸다.

이 코드는 Phase 3부터 있었다. 멈추려면 추천 캐시(5분)가 비어 있을 때 추천 요청 두 개가 겹치고, 동시에 온 요청이 쉬고 있는 연결(5개)보다 많아야 한다. 앱은 상세 화면이나 별을 열 때 상세·향미·리뷰·추천을 한꺼번에 요청한다.

---

## 4. 대안 비교 및 적용 해결책

| 대안 | 장점 | 단점 | 채택 |
|---|---|---|---|
| 요청을 플랫폼 스레드로 처리 (`spring.threads.virtual.enabled: false`) | `synchronized`를 쓰는 라이브러리까지 한 번에 안전해진다. | 동시에 처리하는 요청이 Tomcat 기본값인 200개까지다. 오래 걸리는 AI 요청은 Bulkhead가 스캔 10개, 웹 검색 5개로 묶고 있어 충분하다. | ✅ |
| 추천 캐시를 `ReentrantLock`으로 지키며 읽기 | 가상 스레드를 다시 켜도 이 캐시는 서버를 멈추지 않는다. | 이 캐시만 해결한다. | ✅ |
| HikariCP 7.1로 올리기 | 연결을 돌려줄 때 헛도는 문제를 고친 버전이다(#2402). | Spring Boot 3.4가 정한 5.1과 차이가 크고, 다른 `synchronized`에서 생기는 멈춤은 남는다. | ❌ |
| Java 24 이상으로 올리기 | `synchronized` 안에서도 일꾼 스레드를 놓는다(JEP 491). | Spring Boot와 이미지, 도구를 함께 올려야 한다. | 나중에 |

---

## 5. 검증 및 재발 방지

- `TasteSpaceCacheFreezeTest`가 실제 HikariCP로 위의 맞물림을 순서대로 만든다. 고치기 전 코드에서는 요청이 끝나지 않아 실패한다.
- `Phase0FoundationIntegrationTest#requestsRunOnPlatformThreads`가 가상 스레드가 다시 켜지면 실패한다.
- CPU를 2개로 묶은 서버에 사고 때와 같은 요청 7개를 55초 동안 되풀이해 보냈다. 묶음마다 추천 캐시를 비우고, 쉬는 연결을 1개로 줄여 연결이 자주 모자라게 했다(고친 서버에서 세 묶음에 한 번꼴).

  | 서버 | 보낸 묶음 | 멈춘 횟수 |
  |---|---:|---:|
  | 고치기 전 | 11 | 6 |
  | 스레드 설정만 바꿈 | 933 | 0 |
  | 추천 캐시만 바꿈 | 956 | 0 |
  | 둘 다 바꿈 | 876 | 0 |

  고치기 전 서버는 멈출 때마다 기다리느라 묶음 수가 적다. 쉬는 연결을 운영처럼 5개로 두었을 때도 다섯 번째 묶음에서 멈췄다.
- **Java 24로 올리기 전에 가상 스레드를 다시 켜면 안 된다.** 잠금을 쥔 채 밖을 부르는 곳이 더 있다. `HttpPythonAiGateway#checkHealth`(캐시 안에서 AI 서비스 확인)와 `HttpOAuthProviderClient#resolveAppleSigningKey`(`synchronized` 안에서 Apple 공개 키 요청)다.
- 앱 서버가 `unhealthy`여도 Docker는 스스로 재시작하지 않는다. 다시 멈추면 위 방법으로 기록을 남긴 뒤 `docker restart bottle-universe-spring-core`로 살린다. 이번에는 다시 답할 때까지 46초 걸렸다.
