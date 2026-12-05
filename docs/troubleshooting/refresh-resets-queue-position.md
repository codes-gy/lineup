# 새로고침하면 맨 뒤로 다시 섰고, 이탈해도 받은 입장 토큰이 살아 있었어요

## 문제 (왜 중요했나)

대기열에서 새로고침은 흔한 행동이에요. 그런데 새로고침할 때마다 새 대기열 ID로 **맨 뒤**에 다시 섰어요. 이전 ID는 대기열에 그대로 남아 순서가 오면 입장 허용 슬롯(3초마다 5명)을 하나 차지했어요. 아무도 쓰지 않는 허용이라 다른 사람의 입장이 그만큼 늦어져요.

또 입장 허용된 뒤 "대기 취소"를 눌러도 입장 허용 키와 진입 토큰이 5분 동안 살아 있어서, 그 토큰으로 `ticket.html`에 들어갈 수 있었어요.

## 분석

- 원인
  - `QueueService.java:32-38`(수정 전): `registerQueue()`가 부를 때마다 새 UUID를 만들어 현재 시각 점수로 `ZADD`
  - `index.html`(수정 전): 받은 대기열 ID를 메모리 변수에만 두어 새로고침하면 잃어버림
  - `QueueService.java:53-55`(수정 전): `leaveQueue()`가 `ZREM`만 하고 `queue:ticket:allow:{ID}` · `token:{토큰}`은 그대로 둠
- 지시서의 원래 설명(같은 `userId`로 `ZADD`하면 점수가 덮여 맨 뒤로 밀림, 허용된 사용자가 다시 `WAIT_KEY`에 들어감)은 1차 PR(#12)에서 서버가 ID를 발급하게 바뀌면서 **그대로는 재현되지 않아요**(같은 ID로 다시 `ZADD`할 길이 없음). 같은 증상이 "새 ID로 다시 서기"로 바뀌어 남아 있었어요.
- 재현 (수정 전 코드, 실제 Redis): 대기열에 40명을 넣고 등록한 뒤 다시 등록(새로고침)을 3번 하면, 매번 다른 ID로 그때의 맨 뒤 순번을 받았어요. 입장 허용 뒤 `leave`는 `0`을 돌려주고 `ticket.html?token=...`은 200, `status`는 계속 `ALLOWED`였어요.
- 대안 비교: [ADR 0003](../adr/0003-resume-queue-with-issued-id.md) (발급 ID로 상태 이어 주기 / `ZADD NX` / 쿠키 / 허용 키만 삭제)
- 선택: 이미 받은 ID를 `register`에 함께 보내면 대기 중 · 입장 허용 상태를 그대로 돌려주고, 대기열에 없는 ID는 무시하고 새로 발급. 이탈 때 허용 키와 토큰도 삭제.

## 조치

- `QueueService.registerQueue(String existingUserId)`: 허용 키가 있으면 `ALLOWED` + 같은 토큰, 대기 중이면 지금 순번을 돌려주고 `ZADD`하지 않아요. `NOT_FOUND`면 새 UUID 발급.
- `QueueController.register`: 선택 파라미터 `userId`를 받아 넘겨요.
- `index.html`: 받은 ID를 `sessionStorage`(`lineup.queueId`)에 두고 새로고침 때 `POST /api/register?userId=...`로 보내요. 이탈 · `NOT_FOUND`면 지워요.
- `QueueService.leaveQueue`: `ZREM`과 함께 `GET queue:ticket:allow:{ID}` → `DEL queue:ticket:allow:{ID} token:{토큰}`.
- 테스트: `QueueControllerTest`(재등록 2개), `QueueServiceQueueTest`(이탈 3개), `QueueServiceRedisIntegrationTest`(실제 Redis 재등록 · 이탈)
- 커밋: `cc0dde0` (브랜치 `improve/phase2`)

## 결과

| 지표 | 수정 전 | 수정 후 |
| --- | --- | --- |
| 새 테스트 3개 (대기 중 ID 재등록, 허용된 ID 재등록, 허용 뒤 이탈) | 3개 실패 | 3개 통과 |
| 대기 40명 뒤에 등록 후 재등록 3번 (실제 Redis) | ID가 매번 바뀌고 순번이 그때의 맨 뒤(40 → 41 → 37 → 38, 사이사이 입장 처리로 앞이 줄어듦). 이전 ID 3개가 대기열에 남음 | 같은 ID, 순번 40 → 35 → 30 → 30 (입장 처리만큼만 줄어듦). 대기열에 추가 없음 |
| 입장 허용 뒤 `POST /api/leave` 응답 | `0` | `1` |
| 이탈 뒤 `ticket.html?token=...` | `200` (진입 가능) | `303` → `/error/403.html` |
| 이탈 뒤 `status` | `ALLOWED` + 같은 토큰 | `NOT_FOUND` |
| 지어낸 ID(`user_42`)로 재등록 | (수정 전에는 파라미터 무시) 새 ID | 새 ID (그 값은 쓰지 않음) |

측정 방법: 2026-12-05 로컬. 수정 전은 커밋 `83fac5a`(1차 PR 끝), 수정 후는 이 브랜치를 각각 `java -jar`(JDK 21)로 띄우고, 따로 띄운 Docker Redis(`redis:7-alpine`)에 `redis-cli ZADD queue:ticket:wait <지금 ms> filler-1 ... filler-40`으로 40명을 넣은 뒤 curl로 등록 · 재등록 · 4초 대기 후 `status` · `leave` · `ticket.html`을 불렀어요. 스케줄러가 3초마다 5명씩 계속 입장시켜서 순번 숫자는 실행 시점에 따라 달라요. 수정 전 재등록은 ID를 넘겨도 무시되므로 "새로고침해서 다시 등록"과 같아요.
