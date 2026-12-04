# 대기열 핵심 로직(등록 · 순번 · 토큰 발급 · 이탈)을 검증하는 테스트가 없었어요

## 문제 (왜 중요했나)

대기열의 핵심은 "등록한 순서대로 순번이 매겨지고, 순서가 오면 토큰을 한 번 받고, 5분 뒤 끝난다"예요. 그런데 테스트는 지표 기록(`QueueServiceMetricsTest`)과 진입 필터의 거절 사유(`ValidationFilterTest`), 입장 허용 TTL(`QueueServiceAdmissionTest`)만 봤어요. `registerQueue` · `getQueueStatus` · `generateToken` · `leaveQueue`를 고쳐도 순번이 틀어지거나 토큰 TTL이 빠지는 회귀를 잡을 수 없었어요. 실제로 [새로고침 순번 문제](refresh-resets-queue-position.md)도 테스트가 없어서 남아 있었어요.

## 분석

- 근거: `src/test/java/com/api/tqt/ws/service/QueueServiceMetricsTest.java:25-29`(클래스 설명이 "지표를 올바르게 남기는지"), 서비스의 등록 · 조회 · 이탈을 부르는 테스트가 없었어요(`QueueControllerTest`는 등록 ID 형식만 확인).
- 목 테스트만으로는 ZSET 순서, 키 TTL, 키 삭제를 확인할 수 없어요. 반대로 Testcontainers를 쓰면 Docker 없는 환경에서 `./gradlew test`가 깨져요.
- 선택: 목 단위 테스트는 항상, 실제 Redis 테스트는 환경변수로 켤 때만 ([ADR 0004](../adr/0004-opt-in-redis-integration-test.md)).

## 조치

- `QueueServiceQueueTest`(목, 12개)
  - 등록: UUID v4 ID · 등록 시각(ms) 점수로 `ZADD` · `WAITING`과 순번, 빈 ID, 지어낸 ID는 새 ID 발급, 대기 중 ID는 `ZADD` 없이 순번 유지
  - 조회: `ZRANK`를 0부터 순번으로, `NOT_FOUND`와 `-1`, 허용 키가 있으면 대기열을 보지 않고 `ALLOWED` + 토큰
  - 토큰: UUID v4, `token:{토큰}` = 사용자 ID 를 5분 TTL로 저장, 발급마다 다름
  - 이탈: 대기 중이면 `ZREM`, 허용된 사용자면 허용 키 · 토큰 삭제, 없는 ID는 `0`
- `QueueServiceRedisIntegrationTest`(실제 Redis, 6개, `LINEUP_TEST_REDIS_PORT`가 있을 때만)
  - 등록 순서대로 순번 0 · 1 · 2, 대기 중 ID 재등록 시 순번 · ZCARD 유지, 입장 허용 키 · 토큰 TTL 290~300초, 한 틱 5명 제한(6번째는 순번 0), 허용된 ID 재등록 시 같은 토큰 · ZCARD 0, 허용 뒤 이탈 시 토큰 삭제 · `NOT_FOUND`
- 커밋: `f22fce1` (브랜치 `improve/phase2`)

## 결과

| 지표 | 수정 전 | 수정 후 |
| --- | --- | --- |
| `QueueService`의 등록 · 조회 · 토큰 · 이탈을 직접 검증하는 테스트 | 0개 (입장 허용 TTL 3개 제외) | 목 12개 + 실제 Redis 6개 |
| 전체 테스트 (`./gradlew test`, Redis 없이) | 21개 통과 | 44개 중 38개 통과, 6개 건너뜀 |
| 전체 테스트 (`LINEUP_TEST_REDIS_PORT` 지정) | - | 44개 통과 |

측정 방법: 2026-12-05 로컬, JDK 21(Gradle toolchain), `docker run -d -p <포트>:6379 redis:7-alpine` 뒤 `LINEUP_TEST_REDIS_PORT=<포트> ./gradlew test --rerun`. 개수는 `build/test-results/test/*.xml`의 `tests` · `skipped` 값으로 셌어요. "수정 전 21개"는 1차 PR(#12) 기록 값이에요.

이 작업 중 실제 Redis 테스트를 쓰다가 알게 된 점: 등록 점수가 밀리초 단위라 **같은 밀리초에 등록한 사람끼리는 등록 순서가 아니라 ID 문자열 순서**로 순번이 매겨져요(Redis ZSET은 점수가 같으면 멤버 사전순). 테스트에서는 등록 사이에 2ms를 쉬어 피했고, 코드는 바꾸지 않았어요([알려진 한계](../../README.md#알려진-한계와-다음-계획)).
