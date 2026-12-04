# 한 번 입장 허용되면 진입 토큰을 끝없이 새로 받을 수 있었어요

## 문제 (왜 중요했나)

진입 토큰은 5분 TTL로 저장돼서 "입장 기회는 5분"처럼 보였어요. 하지만 입장 허용 자체는 TTL 없는 Set 멤버십이었고, `ALLOWED` 상태에서 `/api/status`를 부를 때마다 새 토큰을 발급했어요. 그래서 한 번 순서가 온 사람은 언제든 새 토큰을 받아 다시 들어갈 수 있었고, 토큰 TTL 5분은 사실상 의미가 없었어요. 허용 Set도 줄지 않고 계속 커졌어요.

## 분석

- 원인
  - `QueueService.java:73`(수정 전): 스케줄러가 `SADD queue:ticket:allow {userId}` — TTL 없음
  - `QueueService.java:39-43`(수정 전): `SISMEMBER`가 참이면 매번 `generateToken(userId)` 호출
  - `QueueService.java:99-104`(수정 전): `generateToken`은 부를 때마다 새 UUID를 만들어 `token:{UUID}`(TTL 5분) 저장
- 재현 (수정 전 코드): 입장 허용된 ID로 `status`를 연달아 부르면 매번 다른 `token`이 오고, 5분이 지나도 계속 `ALLOWED`예요. 단위 테스트에서는 같은 사용자의 두 번째 조회에서 `"tok-1"` 대신 새 UUID(`ae90e9ea-...`)가 나왔어요.
- 대안 비교: [ADR 0002](../adr/0002-store-admission-with-ttl.md) 참고 (사용자별 TTL 키 / Set + SET NX / ZSET 시각 정리 / Lua 원자 저장)
- 선택: 만료를 Redis TTL에 맡기고 조회를 `GET` 한 번으로 끝내는 "사용자별 String 키 + 입장 때 토큰 1회 발급"

## 조치

- 스케줄러(`admitUsers` → `admit`)가 토큰을 한 번 발급(`token:{UUID}`, 5분)하고 `queue:ticket:allow:{ID}` = 토큰 을 같은 5분 TTL(`ENTRY_TTL`)로 저장해요.
- `getQueueStatus`는 `GET queue:ticket:allow:{ID}`로 같은 토큰을 돌려주고, 없으면 대기 순번 · `NOT_FOUND`로 넘어가요. 새 토큰은 발급하지 않아요.
- 테스트: `src/test/java/com/api/tqt/ws/service/QueueServiceAdmissionTest.java` (3개) 추가, `QueueServiceMetricsTest`는 저장 방식에 맞게 목을 바꿈
- 커밋: `865131f` (브랜치 `improve/high-findings-docs`)

## 결과

| 지표 | 수정 전 | 수정 후 |
| --- | --- | --- |
| `QueueServiceAdmissionTest` (3개) | 3개 실패 — 두 번째 조회 토큰이 새 UUID, 허용 키 TTL 저장 없음(`WantedButNotInvoked`), 만료 뒤에도 `ALLOWED` | 3개 통과 |
| 허용된 ID로 `status` 3번 조회 (실제 Redis) | 매번 다른 토큰 (단위 테스트로 확인) | 3번 모두 `32aca327-be79-4fad-a880-8a389f138412` |
| 입장 허용 키 TTL | 없음 (Set 멤버십) | `TTL queue:ticket:allow:{ID}` = 280 (조회 시점에 280초 남음) |
| 허용 키 · 토큰 만료 뒤 `status` | `ALLOWED` + 새 토큰 | `{"rank":-1,"status":"NOT_FOUND","token":null}` |
| 만료 뒤 `ticket.html?token=...` | 새 토큰으로 계속 진입 가능 | `303` → `/error/403.html` |
| Redis의 `token:*` 키 수 (사용자 1명, 조회 4번) | 조회마다 1개씩 늘어남 | 1개 |
| 전체 단위 테스트 `./gradlew test` | 15개 통과 | 21개 통과 |

측정 방법

- 단위 테스트: `./gradlew test --tests '*QueueServiceAdmissionTest'` (JDK 21, Redis 목). 수정 전 실패 메시지는 `build/test-results/test/TEST-*QueueServiceAdmissionTest.xml`에서 확인했어요.
- 실제 Redis 확인 (2026-12-04, 로컬): `docker run -p 6390:6379 redis:7-alpine`, `REDIS_PORT=6390 PORT=18080 ./gradlew bootRun` 뒤 등록 → 4초 대기 → `status` 3번, `redis-cli TTL queue:ticket:allow:{ID}`, `redis-cli --scan --pattern 'token:*' | wc -l`. 5분을 기다리는 대신 `redis-cli EXPIRE <키> 1`로 두 키를 만료시킨 뒤 `status`와 `ticket.html`을 다시 불렀어요.
- "수정 전" 열의 실제 Redis 동작은 수정 전 코드를 띄워 측정하지 않았고, 코드와 단위 테스트로 확인한 내용이에요.
