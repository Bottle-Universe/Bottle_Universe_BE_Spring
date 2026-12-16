## 배경 및 목적
<!-- 이 PR이 해결하는 문제, 마이그레이션 Phase 범위, 설계 의도를 간결하게 설명합니다. -->

- 관련 이슈: Closes #
- 관련 마일스톤 / Phase: `Phase X`

## 주요 변경 사항
<!-- 핵심 구현·최적화·보안·리팩터링 항목을 bullet으로 정리합니다. -->

-
-

## API · DB · 인프라 영향도
- [ ] **API 계약 하위 호환**: 기존 FastAPI/FE 계약(URL, 상태코드, `422 validation_error` 봉투, JSON 필드명) 100% 유지
- [ ] **Flyway 마이그레이션 포함**: Expand/Contract 원칙 준수 및 기존 데이터 백필/롤백 경로 확인 (해당 없으면 미체크)
- [ ] **캐시 / 동시성 / 장애 격리**: 락 범위(`FOR UPDATE` / `SKIP LOCKED`), `AFTER_COMMIT` 무효화, CircuitBreaker 격리 검토

## 테스트 및 검증
<!-- 실행한 명령어, 통과 테스트 수, EXPLAIN ANALYZE / 벤치마크 실측 요약 -->

```bash
./gradlew check --rerun-tasks
```

- 통과 결과: `XX / XX PASS`
- 성능 / 벤치마크 요약 (해당 시):

## 포트폴리오 문서 연동
- [ ] Phase 작업 일지(`docs/portfolio/logs/`) 작성/갱신
- [ ] 설계 의사결정 ADR(`docs/portfolio/adr/`) 작성/갱신 (해당 시)
- [ ] 정량 벤치마크(`docs/portfolio/benchmarks/`) 작성/갱신 (해당 시)
- [ ] 포트폴리오 허브 대시보드(`docs/portfolio/README.md`) 최신화
