# 0007. 대기열 이벤트는 키-값 구조화 로그로 남기고, 대기열 ID · 토큰은 로그에 남기지 않는다

- 상태: 채택
- 날짜: 2026-12-05

## 맥락

지표(Micrometer)는 이미 있지만, 로그는 "[스케줄러] 입장 허용 3명" 같은 문장뿐이라 로그 수집기에서 이벤트별로 세거나 거르기 어려웠어요. 한편 대기열 ID와 진입 토큰은 그 자체가 권한(bearer)이라 로그에 남으면 로그를 읽는 사람이 남의 토큰을 받을 수 있어요.

## 결정

- SLF4J 2 fluent API(`log.atInfo().addKeyValue(...)`)로 `event` · `outcome` 등 필드를 붙여요. 이벤트: `queue.register`(`outcome`=`new`/`unknown_id`/`resumed`, `rank`), `queue.leave`(`removed`), `queue.admit`(`outcome`=`admitted`/`empty`/`failed`, `admitted`, `batchSize`), `queue.waiting.sample`(실패), `entry.reject`(`reason`=`missing`/`invalid`), `http.error`(`method`, `path`).
- JSON 출력은 Spring Boot 기본 구조화 로그로 켜요: `LOGGING_STRUCTURED_FORMAT_CONSOLE=logstash`(또는 `ecs`). 값이 없으면 지금처럼 사람이 읽는 형식이에요.
- 레벨: 사람이 입장할 때(`queue.admit` admitted>0)와 오류만 INFO 이상, 요청마다 생기는 등록 · 이탈 · 진입 거절은 DEBUG예요. 5,000명 부하에서 초당 천 건이 넘는 로그가 생기지 않게 하려는 것이에요. 필요하면 `LOGGING_LEVEL_COM_API_TQT_WS=DEBUG`.
- 대기열 ID · 토큰은 메시지에도 필드에도 넣지 않아요.

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
| --- | --- | --- | --- |
| logstash-logback-encoder 의존성 | 널리 쓰임 | 의존성 · 설정 파일 추가 | Boot 기본 기능으로 충분해요 |
| MDC에 필드 넣기 | 오래된 API | 리액티브 스레드 전환 때 값이 새요 | 이벤트 필드는 이벤트에 붙이는 게 맞아요 |
| 대기열 ID 해시를 남겨 추적 | 요청끼리 묶을 수 있어요 | 해시도 ID 유추 단서가 되고, 지금은 필요한 사례가 없어요 | 필요해지면 다시 검토해요 |
| JSON 로그를 기본값으로 | 설정 없이 수집 가능 | 로컬 개발에서 읽기 어려워요 | 환경변수로 켜게 했어요 |

## 결과

- `QueueServiceLoggingTest`(5개)가 이벤트 필드와 ID 미포함을 확인해요.
- 2026-12-05 로컬 실행(`LOGGING_STRUCTURED_FORMAT_CONSOLE=logstash`, Docker Redis)에서 `{"...","event":"queue.admit","outcome":"admitted","admitted":3,"batchSize":5}` 같은 줄이 나오고, 이탈한 대기열 ID는 로그 파일에 0번 나왔어요.
