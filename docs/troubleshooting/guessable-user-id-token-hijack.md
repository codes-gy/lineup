# 추측하기 쉬운 userId만 알면 남의 입장 토큰을 받을 수 있었어요

## 문제 (왜 중요했나)

대기열의 목적은 "순서가 된 사람만" 티켓 페이지에 들어가게 하는 거예요. 그런데 `/api/status`가 클라이언트가 보낸 `userId`만 믿어서, 남의 ID를 알거나 추측하면 그 사람 대신 진입 토큰을 받을 수 있었어요. 대기 화면이 만드는 ID는 `user_0`~`user_9999` 1만 개뿐이라 전부 돌려 보는 것도 어렵지 않았어요. README의 "우회 접근 차단"이 실제로는 지켜지지 않았어요.

## 분석

- 원인
  - `QueueController.java:17-20`(수정 전): `register(@RequestParam String userId)`가 받은 값을 그대로 대기열 ID로 사용
  - `QueueService.java:37-43`(수정 전): `getQueueStatus(userId)`가 그 ID가 입장 허용 Set에 있으면 바로 토큰을 발급
  - `index.html:82`(수정 전): `"user_" + Math.floor(Math.random() * 10000)`
- 재현 (수정 전 코드)
  1. 피해자가 `user_42`로 등록하고 입장 허용됨
  2. 공격자가 `GET /api/status?userId=user_42` → `{"status":"ALLOWED","token":"..."}`
  3. 그 토큰으로 `/ticket.html?token=...` 진입 성공
  - 같은 ID로 `POST /api/register?userId=user_42`를 다시 부르면 `ZADD`가 등록 시각을 덮어써서 피해자를 대기열 맨 뒤로 보낼 수도 있었어요.
- 대안 비교: [ADR 0001](../adr/0001-issue-queue-id-on-server.md) 참고 (서버 발급 UUID / 별도 비밀값 / 로그인 / HMAC 서명)
- 선택: 인증 시스템이 없는 범위에서 가장 작은 변경으로 추측을 막는 "서버가 UUID v4로 대기열 ID 발급"

## 조치

- `QueueController.register()`는 `userId`를 받지 않고, `QueueService.registerQueue()`가 `UUID.randomUUID()`로 ID를 만들어 응답의 `userId`로 돌려줘요.
- `index.html`과 `load-test.js`는 등록 응답의 `userId`를 저장해 `status`·`leave`에 써요.
- 테스트: `src/test/java/com/api/tqt/ws/controller/QueueControllerTest.java` (3개)
- 커밋: `5b4cd29` (브랜치 `improve/high-findings-docs`)

## 결과

| 지표 | 수정 전 | 수정 후 |
| --- | --- | --- |
| `QueueControllerTest` (3개) | 3개 실패 — `userId` 없이 등록하면 `400 BAD_REQUEST`, `user_42`로 등록하면 응답 `userId`가 `"user_42"` 그대로 | 3개 통과 — 응답 `userId`가 UUID v4, 등록마다 다른 값 |
| `register?userId=user_42` 응답의 `userId` | `user_42` | `d6844060-4ca2-4e09-92cf-2920965432eb` (서버 발급) |
| 추측한 ID로 `status?userId=user_42` | (피해자가 허용됐다면) `ALLOWED` + 토큰 | `{"rank":-1,"status":"NOT_FOUND","token":null}` |
| 전체 단위 테스트 `./gradlew test` | 15개 통과 | 21개 통과 |

측정 방법

- 단위 테스트: `./gradlew test --tests '*QueueControllerTest'` (JDK 21, Redis 목). 수정 전 실패 메시지는 `build/test-results/test/TEST-*QueueControllerTest.xml`에서 확인했어요.
- 실제 Redis 확인 (2026-12-04, 로컬): `docker run -p 6390:6379 redis:7-alpine`, `REDIS_PORT=6390 PORT=18080 ./gradlew bootRun` 뒤 `curl -X POST "localhost:18080/api/register?userId=user_42"`, `curl "localhost:18080/api/status?userId=user_42"`.
- 수정 후 코드로 k6 `PEAK=300`을 Docker(`grafana/k6:1.0.0`, `host.docker.internal` 경유)로 한 번 돌려 바뀐 스크립트가 동작하는지만 확인했어요: 요청 6,816건, 실패 0.00%, 체크 100% 통과. 응답 시간은 Docker Desktop 네트워크를 거쳐 README의 기존 측정과 환경이 달라 비교하지 않았어요(같은 조건 재측정은 미측정).
