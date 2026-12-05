# 입장 처리와 이탈이 겹치면 이탈한 사람에게 입장 허용 · 토큰이 남았어요

## 문제 (왜 중요했나)

이탈(`POST /api/leave`)은 "대기열에서 빠지고, 입장 허용됐으면 허용 키와 토큰도 지운다"고 약속해요(2차 PR #13). 그런데 입장 스케줄러가 같은 순간에 그 사람을 꺼내면, 이탈 응답을 받은 뒤에도 그 사람의 입장 허용 키와 진입 토큰이 5분간 살아 있었어요. 떠난 사람이 입장 슬롯을 차지하고, 토큰 URL을 가진 사람은 그대로 들어갈 수 있었어요. 같은 이유로 토큰 키와 허용 키의 만료 시각이 달라서, 그 틈에는 상태 조회가 이미 만료된 토큰을 `ALLOWED`로 돌려줬어요.

## 분석

- 원인 (`improve/phase2` 기준 `QueueService.java`)
  - `admitUsers()`: `ZPOPMIN`으로 꺼낸 뒤 사람마다 `SET token:{토큰}` → `SET queue:ticket:allow:{ID}`를 따로 보냄
  - `leaveQueue()`: `ZREM`과 `GET 허용 키` → `DEL`을 따로 보냄
  - 경합: 이탈의 `ZREM`이 꺼낸 뒤라 0을 받고, `GET 허용 키`가 허용 키 저장 전이라 빈 값을 받으면, 이탈은 아무것도 못 지우고 끝나요. 그다음 입장 처리가 허용 키를 저장해요.
  - 만료 시각: 토큰 키를 먼저, 허용 키를 나중에 저장해서 허용 키가 늦게 만료돼요.
- 재현: 실제 Redis에 200명을 등록하고, 입장 처리(5명씩 45번)와 200명 이탈(동시 32개)을 동시에 돌린 뒤 남은 허용 키 · 토큰을 셌어요(`QueueServiceRedisIntegrationTest.입장_처리와_이탈이_겹쳐도_...`).
- 대안 비교: [ADR 0005](../adr/0005-atomic-queue-transitions-with-lua.md) (`MULTI`/`EXEC`, `WATCH`, 보상 로직, Lua)
- 선택: 입장 처리 · 상태 조회 · 이탈을 Lua 스크립트 하나씩으로 처리

## 조치

- `QueueLuaScripts.ADMIT`: `ZPOPMIN`과 두 키 `SET ... PX`를 한 스크립트에서. 토큰은 Java가 UUID로 만들어 넘겨요.
- `QueueLuaScripts.LEAVE`: `ZREM` · 허용 키 읽기 · 두 키 삭제를 한 스크립트에서.
- `QueueLuaScripts.STATUS`: 허용 키와 순번을 한 번에 읽어서, 입장 처리 도중 `NOT_FOUND`로 보이던 틈(재등록 때 새 ID 발급)도 없앴어요.
- 테스트: `QueueServiceRedisIntegrationTest`의 경합 테스트 · `PEXPIRETIME` 비교 테스트(수정 전 둘 다 실패), `QueueServiceAdmissionTest`(입장 처리가 스크립트 하나만 부르는지)
- PR: 4차 PR(`improve/phase4`)

## 결과

| 지표 (10회 반복 합계) | 수정 전 (`improve/phase2`) | 수정 후 |
| --- | --- | --- |
| 이탈한 2,000명 중 남은 입장 허용 키 | 126개 | 0개 |
| 이탈한 2,000명 중 남은 진입 토큰 | 126개 | 0개 |
| 토큰 키 · 허용 키 만료 시각이 다른 입장 | 50건 중 50건 (최대 12ms 차이) | 50건 중 0건 |

측정 방법: 2026-12-05, 로컬 Docker `redis:7-alpine`, JDK 21. 위 재현 시나리오와 "5명 등록 → 입장 처리 1번 → 두 키 `PEXPIRETIME` 비교"를 각각 10번 돌린 임시 측정 테스트(커밋하지 않음)를 두 브랜치에서 똑같이 실행했어요. 경합 횟수는 PC 부하에 따라 달라요.
