# 누구나 부를 수 있는 에러 테스트 엔드포인트가 있었고, 500 응답에 예외 메시지를 그대로 내보냈어요

## 문제 (왜 중요했나)

`GET /api/test-error`는 개발 때 에러 핸들러를 확인하려고 만든 엔드포인트인데 운영 코드에 남아 있어서 누구나 부를 수 있었어요. 또 `GlobalExceptionHandler`는 JSON 요청의 500 응답에 `e.getMessage()`를 그대로 넣었어요. Redis 연결이 끊기면 `Unable to connect to <호스트>:<포트>` 같은 내부 주소가 응답으로 밖에 나갈 수 있었어요.

## 분석

- 원인
  - `QueueController.java:34-37`(수정 전): `@GetMapping("/test-error")`가 `RuntimeException`을 던짐
  - `GlobalExceptionHandler.java:39-41`(수정 전): `message = e.getMessage() != null ? e.getMessage() : "서버 내부 오류가 발생했습니다."`를 응답 본문에 넣음
- 재현: `Accept: application/json`으로 `/api/test-error`를 부르면 `{"error":"에러 핸들러 테스트"}`(500)가 와요. 단위 테스트에서 `RedisConnectionFailureException("Unable to connect to redis-internal.local:6379")`을 넘기면 그 문자열이 그대로 응답 본문에 들어갔어요.
- 대안 비교
  - 엔드포인트를 `@Profile("dev")`로 남기기: 쓰는 곳이 없고 테스트(`GlobalExceptionHandlerTest`)로 대신할 수 있어서 지웠어요.
  - 예외 종류별로 메시지를 골라 내보내기: 지금 500으로 오는 예외는 모두 내부 오류라 사용자에게 보여 줄 메시지가 없어요.
- 선택: 엔드포인트를 지우고, 500 응답은 고정 문구로, 원인은 서버 로그(`log.error`)에만 남겨요.

## 조치

- `QueueController`에서 `testError()`를 지웠어요.
- `GlobalExceptionHandler.handleException`이 `{"error":"서버 내부 오류가 발생했습니다."}`만 돌려주고, 요청 메서드 · 경로와 예외를 `log.error`로 남겨요. 브라우저 요청의 `/error/500.html` 리다이렉트는 그대로예요.
- 테스트: `GlobalExceptionHandlerTest`(2개), `QueueControllerTest.에러_테스트_엔드포인트는_운영_코드에_없다`
- 커밋: `271b4bf` (브랜치 `improve/phase2`)

## 결과

| 지표 | 수정 전 | 수정 후 |
| --- | --- | --- |
| 새 테스트 3개 | 2개 실패(엔드포인트 200 대신 404 기대, 응답에 예외 메시지 포함) · 1개 통과(브라우저 리다이렉트) | 3개 통과 |
| `curl -H 'Accept: application/json' /api/test-error` (실제 실행) | 확인 안 함(코드상 500 + 예외 메시지) | `{"error":"요청하신 리소스를 찾을 수 없습니다."}` 404 |

측정 방법: `./gradlew test` (JDK 21). 실제 실행은 2026-12-05 로컬 Docker Redis(`redis:7-alpine`) + `java -jar build/libs/ws-0.0.1-SNAPSHOT.jar`(JDK 21)에서 curl로 확인했어요.

## 추가: 클라이언트 오류(400 · 405)까지 500으로 바뀌던 문제 (4차 리뷰)

- 문제: `handleNotFoundException`이 404가 아닌 `ResponseStatusException`을 모두 `handleException`으로 넘겨서, `userId` 없이 `/api/status` · `/api/leave`를 부르는 요청(WebFlux `ServerWebInputException`, 400)이나 `GET /api/leave`(405)가 500이 됐어요. 이 PR에서 `handleException`에 `log.error`를 넣어서 클라이언트 실수마다 스택 트레이스가 ERROR로 남고, 5xx 비율 알림(`monitoring/prometheus-alerts.yml`)도 클라이언트 실수로 울릴 수 있었어요. 400 → 500 변환 자체는 기본 브랜치부터 있던 동작이에요.
- 조치: 4xx `ResponseStatusException`은 그 상태 코드 그대로 `{"error":"잘못된 요청입니다."}`로 돌려주고 DEBUG로만 남겨요. 5xx는 전처럼 500 고정 문구 + `log.error`예요.
- 테스트: `GlobalExceptionHandlerTest` 3개(400 · 405 · 5xx 유지), `QueueControllerTest.userId_없이_순번_조회나_이탈을_부르면_500이_아니라_400을_준다`. 수정 전 3개 실패(400 · 405 단위 2개, 컨트롤러 1개), 5xx 유지 테스트는 수정 전에도 통과.

| 지표 | 수정 전 | 수정 후 |
| --- | --- | --- |
| `curl -H 'Accept: application/json' /api/status` (userId 없음) | `{"error":"서버 내부 오류가 발생했습니다."}` 500 | `{"error":"잘못된 요청입니다."}` 400 |
| `curl -H 'Accept: application/json' -X GET /api/leave` | 500 | 405 |
| 위 요청에 대한 서버 ERROR 로그 | 요청마다 남음 | 없음 |

측정 방법: 2026-12-05 로컬 Docker Redis(`redis:7-alpine`) + `java -jar`(JDK 21)로 수정 전 · 후 jar를 각각 띄우고 curl. `Accept` 헤더가 없거나 `*/*`이면 수정 전에는 `/error/500.html`로 303 리다이렉트됐어요.
