# 0004. 대기열 핵심 로직은 목 단위 테스트로 늘 돌리고, 실제 Redis 통합 테스트는 환경변수로 켤 때만 돌린다

- 상태: 채택
- 날짜: 2026-12-05

## 맥락

기존 테스트(`QueueServiceMetricsTest`, `QueueServiceAdmissionTest`)는 지표 기록과 입장 허용 TTL만 봤고, 등록 · 순번 조회 · 토큰 발급 · 이탈을 검증하는 테스트가 없었어요. 목(Mockito) 테스트는 "어떤 Redis 명령을 불렀는지"는 확인하지만, ZSET 순서 · 키 TTL · 키 삭제처럼 Redis가 실제로 하는 일은 확인하지 못해요.

`./gradlew test`는 지금까지 Redis 없이 JDK 21만으로 돌았어요. 이 성질은 지키고 싶었어요.

## 결정

- `QueueServiceQueueTest`: 목으로 등록 · 재등록 · 순번 조회 · 토큰 발급 · 이탈을 검증해요. 항상 돌아요.
- `QueueServiceRedisIntegrationTest`: `LettuceConnectionFactory`로 실제 Redis에 붙어 순번 순서, 재등록 시 인원 유지, 입장 허용 TTL, 한 틱 5명 제한, 이탈 시 토큰 삭제를 검증해요. `LINEUP_TEST_REDIS_PORT`(선택: `LINEUP_TEST_REDIS_HOST`)가 있을 때만 돌고, 없으면 건너뛰어요(`@EnabledIfEnvironmentVariable`). 테스트마다 `FLUSHDB`를 해요.

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
| --- | --- | --- | --- |
| 목 단위 테스트 + 환경변수로 켜는 실제 Redis 테스트 (채택) | 의존성 추가 없음. 기본 `./gradlew test`는 Redis 없이 돎 | 환경변수를 안 주면 통합 테스트가 건너뛰어져 놓치기 쉬움 | - |
| Testcontainers로 Redis 자동 기동 | 설정 없이 늘 실제 Redis로 검증 | Docker가 없는 환경에서 `./gradlew test`가 실패하거나 느려짐. 의존성 추가 | 지금까지의 "Redis · Docker 없이 테스트" 성질이 깨짐 |
| 임베디드 Redis(자바 구현) | Docker 불필요 | 실제 Redis와 명령 동작이 다를 수 있고 관리되지 않는 라이브러리가 많음 | 검증 대상이 Redis 동작이라 신뢰도가 낮음 |
| 목 테스트만 | 가장 단순 | ZSET 순서 · TTL을 확인 못 함 | 실제 Redis 동작을 검증하는 빈틈이 남음 |

## 결과

- 기본 `./gradlew test`: 44개 중 38개 실행 · 통과, 6개 건너뜀(통합 테스트). Redis 컨테이너와 `LINEUP_TEST_REDIS_PORT`를 주면 44개 모두 돌아요.
- CI가 없어서 통합 테스트는 사람이 켜서 돌려야 해요. CI를 붙이면 Redis 서비스 컨테이너와 이 환경변수를 넣는 게 다음 단계예요.
