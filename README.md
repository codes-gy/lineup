# 🎟️ LineUp: 트래픽 대기열 티켓 시스템

> 로컬 k6 부하 테스트에서 가상 사용자 5,000명 · 121,420건 요청을 실패 0건, 95% 응답 3.25ms로 처리했어요 (초기 코드 · 첫 측정 환경 기준. 2026-12-05 Docker k6 재측정에서는 5,000명 p95 29.7~89.3ms · 실패 0~1건, 2026-12-26 지금 코드 재측정에서는 다른 작업과 함께 돌린 조건에서 p95 36.0~50.4ms, 실패 0~4건, [결과](#부하-테스트-결과-및-분석)).

**Spring WebFlux**와 **Reactive Redis**로 만든 비동기 대기열 + 진입 토큰 검증 시스템이에요.

[ticket-rush](https://github.com/codes-gy/ticket-rush)의 대기열 원형이에요. ticket-rush의 대기열 모듈이 이 저장소의 Redis ZSET 설계를 옮겨 콘서트별 대기열 · Lua 원자 처리로 넓혔어요.

<!-- TODO: 시연 GIF/스크린샷 추가 (대기 화면 index.html → 입장 완료 화면 ticket.html) -->

## 📌 프로젝트 개요

티켓 오픈이나 한정판 상품 판매 시 발생하는 **순간적인 대규모 동시 요청(Flash Traffic)** 환경에서 백엔드 핵심 서비스(예매/결제 데이터베이스)의 과부하 및 다운을 방지하기 위해 설계되었습니다.

클라이언트의 요청을 핵심 데이터베이스로 직접 전달하지 않고 **Redis In-Memory Data Store** 기반의 버퍼 대기열로 수용하며, 대기 순번에 도달한 사용자에게만 추측할 수 없는 무작위 **진입 토큰**(UUID v4)을 발급하여 안정적인 서비스 이용을 보장합니다. 토큰은 `java.util.UUID.randomUUID()`(SecureRandom 기반)로 만든 임의 문자열이고 **암호화나 서명은 하지 않아요**. 유효한지는 Redis에 `token:{UUID}` 키(TTL 5분)가 있는지로만 판단합니다.

### 🎯 핵심 목표
- **Non-blocking I/O 아키텍처**를 통한 최소한의 서버 자원(스레드)으로 고밀도 동시 접속 수용
- **Redis Sorted Set**(ZSET)을 이용한 정확하고 신속한 순번 추적 및 대기 시간 계산
- **입장 화면 접근 통제**: 입장 화면(`ticket.html`)은 정적 파일로 공개하지 않고, 유효한 진입 토큰을 확인한 요청에만 내보내요. 대기열 ID를 서버가 발급하고, 입장 허용·토큰을 5분 TTL로 한 번만 발급해요. 단, 로그인 같은 사용자 인증은 없어서 대기열 ID나 토큰을 넘겨받은 사람은 그대로 쓸 수 있어요([알려진 한계](#알려진-한계와-다음-계획)).
- **사용자 친화적 예외 처리**: 시스템 상태 및 응답 코드에 맞춘 전용 에러 화면으로 사용자 이탈 방지

## 맡은 부분

<!-- TODO: 개인/팀 프로젝트 여부와 역할 범위 확인 후 고쳐 주세요 -->
- 대기열 API와 입장 스케줄러 (WebFlux + Reactive Redis, ZSET 순번 · 진입 토큰)
- 진입 토큰 검증(`TicketPageController`)과 401/403/404/500 에러 화면
- 대기 화면(`index.html`) · 입장 완료 화면(`ticket.html`)
- k6 부하 테스트(`load-test.js`)와 Prometheus 지표 · 알림 규칙(`monitoring/`)

## 핵심 문제와 해결

| 문제 | 해결 | 결과 |
| --- | --- | --- |
| 클라이언트가 보낸 `userId`(예: `user_42`)를 그대로 믿어서, 남의 ID로 `/api/status`를 부르면 그 사람의 입장 토큰을 받을 수 있었어요 | 대기열 ID를 서버가 UUID v4로 발급 ([ADR 0001](docs/adr/0001-issue-queue-id-on-server.md)) | 추측한 ID로 조회하면 `NOT_FOUND` ([기록](docs/troubleshooting/guessable-user-id-token-hijack.md)) |
| 입장 허용(Set 멤버십)에 TTL이 없고, 조회할 때마다 새 토큰을 발급해서 토큰 TTL 5분이 의미 없었어요 | 입장할 때 토큰을 한 번 발급하고 `queue:ticket:allow:{ID}`에 같은 5분 TTL로 저장 ([ADR 0002](docs/adr/0002-store-admission-with-ttl.md)) | 반복 조회해도 같은 토큰, 5분 뒤 `NOT_FOUND` · 403 ([기록](docs/troubleshooting/infinite-token-reissue.md)) |
| 새로고침하면 새 ID로 맨 뒤에 다시 섰고, 버려진 ID가 입장 슬롯을 차지했어요. 입장 허용 뒤 이탈해도 토큰이 5분간 살아 있었어요 | 이미 받은 ID로 재등록하면 상태를 이어 주고(대기 화면은 `sessionStorage`에 보관), 이탈 때 허용 키 · 토큰도 삭제 ([ADR 0003](docs/adr/0003-resume-queue-with-issued-id.md)) | 재등록 3번에도 같은 ID · 순번 유지, 대기열에 추가 없음, 이탈 뒤 `ticket.html` 403 ([기록](docs/troubleshooting/refresh-resets-queue-position.md)) |
| 등록 · 순번 · 토큰 발급 · 이탈을 검증하는 테스트가 없었어요 | 목 단위 테스트 + 환경변수로 켜는 실제 Redis 통합 테스트 ([ADR 0004](docs/adr/0004-opt-in-redis-integration-test.md)) | 테스트 21개 → 44개(실제 Redis 6개 포함) ([기록](docs/troubleshooting/missing-core-queue-tests.md)) |
| 누구나 부르는 `/api/test-error`가 있었고, 500 응답에 예외 메시지(내부 주소 등)를 그대로 내보냈어요 | 엔드포인트 삭제, 500은 고정 문구 + 서버 로그 | `/api/test-error` 404, 응답에 예외 메시지 없음 ([기록](docs/troubleshooting/error-message-leak.md)) |
| 입장 처리와 이탈이 겹치면 이탈한 사람에게 입장 허용 · 토큰이 남았고, 토큰 키와 허용 키의 만료 시각이 달랐어요 | 입장 처리 · 상태 조회 · 이탈을 Lua 스크립트 하나씩으로 원자 처리 ([ADR 0005](docs/adr/0005-atomic-queue-transitions-with-lua.md)) | 10회 반복에서 남은 허용 키 126개 → 0개, 만료 시각 차이 50건 중 50건 → 0건 ([기록](docs/troubleshooting/admit-leave-race.md)) |
| 등록 점수가 밀리초라 같은 밀리초에 온 사람끼리는 순번이 ID 문자열 순서(사실상 무작위)였어요 | `INCR` 시퀀스를 점수로 써서 Redis 도착 순서대로 ([ADR 0006](docs/adr/0006-sequence-score-for-arrival-order.md)) | 200명 동시 등록 10회에서 겹친 점수 1,799개 → 0개 ([기록](docs/troubleshooting/same-millisecond-order.md)) |
| 입장 스케줄러가 서버마다 돌아서 2대로 늘리면 입장 속도도 2배가 됐어요 | 다음 입장 예정 시각을 Redis 키 하나에 두고 입장 Lua 스크립트가 확인 ([ADR 0008](docs/adr/0008-shared-admission-interval-in-admit-script.md)) | 앱 2대에서 3초에 9.94명이던 입장이 4.96명 ([기록](docs/troubleshooting/admission-rate-multiplies-per-server.md)) |
| 입장 화면이 정적 파일이고 필터가 경로를 `/ticket.html`과 글자 그대로 비교해서, `//ticket.html`이나 `/ticket.html/`로 부르면 토큰 없이 열렸어요 | 화면 파일을 정적 폴더 밖으로 옮기고, 토큰을 확인한 컨트롤러만 내보내게 함 ([ADR 0009](docs/adr/0009-serve-ticket-page-from-controller.md)) | 주소 표기 44가지에서 열리던 것이 16가지에서 0가지로 ([기록](docs/troubleshooting/ticket-page-path-bypass.md)) |
| Redis가 끊기면 `/api/register`가 오류 화면 HTML로 답해서, 대기 화면이 등록에 실패한 채 안내 없이 멈췄어요 | `/api/**` 오류는 항상 JSON과 오류 상태 코드로 답하고, 대기 화면이 간격을 늘려 가며 다시 등록 | Redis를 다시 켜자 새로고침 없이 등록됨 ([기록](docs/troubleshooting/waiting-page-stuck-on-redis-error.md)) |
| 5,000명 순간 트래픽에서 응답 지연 · 실패 여부 | Non-blocking WebFlux + Redis ZSET | 첫 측정 실패 0건, p95 3.25ms. 2026-12-05 재측정(Docker k6, 다른 환경) p95 29.7~89.3ms, 실패율 0.00%(최대 1건) ([부하 테스트](#부하-테스트-결과-및-분석)) |

## 🛠️ 기술 스택과 고른 이유

| 분야 | 기술 | 고른 이유 |
| --- | --- | --- |
| 언어 | Java 21 | `build.gradle.kts` toolchain 기준 |
| 프레임워크 | Spring Boot 4.1.0, Spring WebFlux (Netty) | 대기 중인 사용자가 1초마다 순번을 조회하므로, 요청마다 스레드를 붙잡지 않는 Non-blocking 모델로 적은 스레드에서 많은 연결을 받으려고 |
| 데이터 저장소 | Redis (Reactive, Lettuce) | ZSET으로 등록 순서(`INCR` 시퀀스 점수) 정렬 · 순번(`ZRANK`) · 앞에서 꺼내기(`ZPOPMIN`)를 바로 쓸 수 있고, 토큰 만료를 키 TTL로 맡길 수 있어서 |
| 빌드 도구 | Gradle (wrapper 9.5.1) | |
| 관측성 | Spring Boot Actuator, Micrometer(Prometheus) | 대기 인원 · 입장 속도 · 거절 수를 지표로 보고 알림을 걸려고 |
| 부하 테스트 | Grafana k6 | 스크립트로 단계별 가상 사용자 수를 바꿔 같은 시나리오를 반복 실행하려고 |

## 구조: 시스템 아키텍처 및 데이터 흐름

```text
                                        [ 클라이언트 ]
                                              │
      ┌───────────────────────────────────────┼───────────────────────────────────────┐
      │                                       │                                       │
      ▼ (1. 대기열 등록)                       ▼ (2. 순번 주기적 조회)                    ▼ (3. 티켓 페이지 진입)
POST /api/register                      GET /api/status                        GET /ticket.html?token=...
      │                                       │                                       │
      ▼                                       ▼                                       ▼
┌──────────────────┐                    ┌──────────────────┐                    ┌──────────────────┐
│ Queue Controller │                    │ Queue Controller │                    │ TicketPage Ctrl. │
└─────────┬────────┘                    └─────────┬────────┘                    └─────────┬────────┘
          │                                       │                                       │
          ▼                                       ▼                                       │
┌──────────────────┐                    ┌──────────────────┐                              │
│  Queue Service   │                    │  Queue Service   │                              │
└─────────┬────────┘                    └─────────┬────────┘                              │
          │                                       │                                       │
          ▼                                       ▼                                       ▼
┌──────────────────────────────────────────────────────────┐                    ┌──────────────────┐
│                   Redis Data Structure                   │                    │ Redis Key Check  │
│  - Active Queue (ZSET) : [ Queue ID / Sequence ]         │ ◄──(Token Issue)───┤ "token:{UUID}"   │
│  - Pass Token (String) : "token:{UUID}" (TTL: 5m)        │
│  - Allow (String) : "queue:ticket:allow:{ID}" (TTL: 5m)  │                    └─────────┬────────┘
└──────────────────────────────────────────────────────────┘                              │
                                                                                          ├─ Valid   ─► [ 200 OK : ticket.html ]
                                                                                          └─ Invalid ─► [ 303 Redirect : /error/401.html or /error/403.html ]
```

| 단계 | 요청 | 하는 일 |
| --- | --- | --- |
| 1. 등록 | `POST /api/register` | 서버가 추측할 수 없는 대기열 ID(UUID v4)를 발급하고 `queue:ticket:wait`(ZSET)에 넣어요. 점수는 `INCR queue:ticket:seq` 값이라 Redis에 도착한 순서가 곧 순번이에요. 응답의 `userId`가 이 ID예요. 클라이언트가 ID를 정할 수 없어요. |
| 1-1. 재등록 | `POST /api/register?userId={발급 ID}` | 그 ID가 대기 중이면 지금 순번을, 입장 허용됐으면 같은 토큰을 돌려주고 대기열에 다시 넣지 않아요. 대기열에 없는 ID면 무시하고 새 ID를 발급해요. 대기 화면은 새로고침 때 이렇게 불러요. |
| 2. 입장 허용 | 스케줄러 (3초마다) | Lua 스크립트 하나로 대기열 앞 5명을 꺼내 진입 토큰을 **한 번** 발급하고, `token:{UUID}`와 `queue:ticket:allow:{ID}`를 같은 5분 TTL로 저장해요(만료 시각도 같아요). 스케줄러는 서버마다 돌지만 `queue:ticket:admit:next`(다음 입장 예정 시각)를 함께 봐서 서버가 몇 대든 3초에 5명이에요. |
| 3. 순번 조회 | `GET /api/status?userId={발급 ID}` | 입장 허용 키가 있으면 `ALLOWED`와 **같은 토큰**을, 없으면 대기 순번(`WAITING`)이나 `NOT_FOUND`를 돌려줘요. 5분이 지나면 다시 줄을 서야 해요. |
| 4. 진입 | `GET /ticket.html?token=...` | `TicketPageController`가 `token:{UUID}` 키가 있는지 확인하고, 있을 때만 화면 파일을 내보내요. 없으면 401(토큰 없음)/403(만료·위조) 화면으로 303 리다이렉트해요. |
| 이탈 | `POST /api/leave?userId={발급 ID}` | 대기열(ZSET)에서 빠지고, 이미 입장 허용됐으면 허용 키와 진입 토큰도 지워요. 입장 처리와 겹쳐도 되도록 Lua 스크립트 하나로 해요. |


## ▶️ 실행 방법

Redis 접속 정보는 환경변수로 넣습니다. 값이 없으면 로컬 Redis(`localhost:6379`)에 붙습니다.

| 환경변수 | 기본값 | 설명 |
| --- | --- | --- |
| `REDIS_HOST` | `localhost` | Redis 호스트 |
| `REDIS_PORT` | `6379` | Redis 포트 |
| `REDIS_PASSWORD` | (없음) | Redis 비밀번호 |
| `REDIS_SSL` | `false` | Upstash 등 TLS가 필요한 Redis는 `true` |
| `PORT` | `8080` | 서버 포트 |

```bash
# 로컬 Redis
./gradlew bootRun

# Upstash
REDIS_HOST=<host>.upstash.io REDIS_PASSWORD=<password> REDIS_SSL=true ./gradlew bootRun
```

같은 값을 `.env.example`에도 적어 뒀어요. 로컬 Redis가 없으면 Docker로 띄울 수 있어요.

```bash
docker run -d --name lineup-redis -p 6379:6379 redis:7-alpine
./gradlew bootRun   # http://localhost:8080 에서 대기 화면이 열려요
```

> JDK 21이 필요해요(`build.gradle.kts`의 toolchain). Gradle이 PC에 설치된 JDK 21을 찾아 쓰고, 자동 다운로드는 설정돼 있지 않아요.


## ✅ 테스트 실행 방법

단위 테스트는 Redis를 목(Mockito)으로 바꿔서 돌기 때문에 **Redis 없이** 실행돼요. JDK 21만 있으면 돼요. 실제 Redis 통합 테스트(16개)는 `LINEUP_TEST_REDIS_PORT`를 줄 때만 돌아요([ADR 0004](docs/adr/0004-opt-in-redis-integration-test.md)).

GitHub Actions(`.github/workflows/ci.yml`)가 모든 PR(쌓인 PR 포함)과 `develop` · `main` push에서 JDK 21 + Redis 7 서비스 컨테이너로 `./gradlew build`를 돌려요. 배포 job은 없어요.

```bash
./gradlew test                                   # 전체 125개 중 109개 실행, 통합 테스트 16개는 건너뜀
./gradlew test --tests '*QueueControllerTest'     # 테스트 클래스 하나만

# 실제 Redis 통합 테스트까지 (테스트가 이 Redis를 FLUSHDB해요)
docker run -d --name lineup-test-redis -p 6390:6379 redis:7-alpine
LINEUP_TEST_REDIS_PORT=6390 ./gradlew test --rerun   # 125개 전부
```

| 테스트 | 확인하는 것 |
| --- | --- |
| `QueueControllerTest` | 등록하면 클라이언트가 지어낸 `userId`가 아니라 서버가 발급한 UUID v4를 돌려주는지, 발급 ID로 재등록하면 순번 · 토큰을 이어 주는지, `/api/test-error`가 없는지, `userId` 없는 요청이 400인지 |
| `QueueServiceQueueTest` | 등록 · 재등록 · 순번 조회(`WAITING`/`NOT_FOUND`/`ALLOWED`) · 이탈이 어떤 Lua 스크립트를 어떤 키로 부르고 결과를 어떻게 해석하는지 (목) |
| `QueueServiceRedisIntegrationTest` | 실제 Redis에서 등록 순서대로 순번, 동시 등록 점수 중복 없음, 예전 시각 점수 대기자 뒤에 서기, 재등록 시 인원 유지, 허용 키 · 토큰 TTL과 같은 만료 시각, 한 틱 5명, 이탈 시 토큰 삭제, 입장 처리 · 이탈 경합, 서버 여러 대의 입장 간격과 이어받기 |
| `QueueServiceLoggingTest` | 대기열 이벤트가 키-값 구조화 로그로 남는지, 로그에 대기열 ID가 없는지 |
| `GlobalExceptionHandlerTest` | 500 응답에 예외 메시지를 넣지 않는지, 화면을 여는 요청은 500 화면으로 보내고 `/api/**`는 `Accept`와 상관없이 JSON으로 답하는지, 400 · 405 같은 클라이언트 오류를 500으로 바꾸지 않는지 |
| `QueueServiceAdmissionTest` | 입장 허용이 스크립트 하나(5분 TTL, 서로 다른 UUID 토큰 후보)로 처리되는지, 반복 조회해도 같은 토큰인지, 만료 후 `NOT_FOUND`인지 |
| `QueueServiceMetricsTest` | 입장 스케줄러 · 대기 인원 측정이 지표를 올바르게 남기는지 |
| `TicketPageControllerTest` | 토큰 없음 401 / 만료나 위조 403 / 유효 토큰 통과, 토큰을 확인하지 못하면 500 화면 |
| `TicketPageBypassTest` | 실제 서버에 소켓으로 요청 줄을 그대로 보내, 슬래시, 점, 인코딩, 세미콜론, 역슬래시, 대소문자를 바꾼 주소 44개가 GET과 HEAD 모두 토큰 없이 열리지 않는지 |
| `QueueMetricsTest` | 지표 이름 · 태그 |
| `WatingSystemApplicationTests` | 스프링 컨텍스트 로딩 |

결과 보고서는 `build/reports/tests/test/index.html`에 생겨요.

실제 Redis로 흐름을 확인하려면 앱을 띄운 뒤 아래처럼 부를 수 있어요.

```bash
ID=$(curl -s -X POST localhost:8080/api/register | python -c "import sys,json;print(json.load(sys.stdin)['userId'])")
sleep 4                                          # 스케줄러가 3초마다 5명씩 입장시켜요
curl -s "localhost:8080/api/status?userId=$ID"   # 여러 번 불러도 token이 같아요
```

부하 테스트는 [부하 테스트 결과 및 분석](#부하-테스트-결과-및-분석)의 명령을 참고하세요.

## 📈 운영 · 관측성

Spring Boot Actuator + Micrometer(Prometheus)로 지표를 내보냅니다. 외부에는 `health`, `prometheus` 엔드포인트만 열어 둡니다.

| 엔드포인트 | 용도 |
| --- | --- |
| `GET /actuator/health` | 상태 확인 (Redis 연결 포함) |
| `GET /actuator/prometheus` | Prometheus 수집 |

### 구조화 로그

대기열 이벤트는 SLF4J 키-값 필드(`event`, `outcome` 등)를 붙여 남겨요. `LOGGING_STRUCTURED_FORMAT_CONSOLE=logstash`(또는 `ecs`)를 주면 Spring Boot 기본 구조화 로그로 한 줄에 JSON 하나씩 나가요. 대기열 ID와 진입 토큰은 권한(bearer)이라 로그에 남기지 않아요([ADR 0007](docs/adr/0007-structured-logs-without-queue-id.md)).

| `event` | 레벨 | 필드 |
| --- | --- | --- |
| `queue.admit` | INFO(입장 있음) · DEBUG(빈 틱, 차례 아님) · ERROR(실패) | `outcome`(`admitted`/`empty`/`gated`/`failed`), `admitted`, `batchSize` |
| `queue.register` | DEBUG | `outcome`(`new`/`unknown_id`/`resumed`), `rank` 또는 `status` |
| `queue.leave` | DEBUG | `removed` |
| `entry.reject` | DEBUG | `reason`(`missing`/`invalid`) |
| `queue.waiting.sample` | WARN | `outcome`(`failed`) |
| `http.error` | ERROR | `method`, `path` |

```bash
LOGGING_STRUCTURED_FORMAT_CONSOLE=logstash LOGGING_LEVEL_COM_API_TQT_WS=DEBUG ./gradlew bootRun
# {"@timestamp":"...","message":"[스케줄러] 입장 허용 3명","level":"INFO",...,"event":"queue.admit","outcome":"admitted","admitted":3,"batchSize":5}
```

요청마다 생기는 이벤트를 DEBUG로 둔 건 부하 때 로그량 때문이에요. 로그 설정이 응답 시간에 주는 영향은 미측정이에요.

### 지표

| 지표 (Prometheus 이름) | 종류 | 설명 |
| --- | --- | --- |
| `lineup_queue_waiting` | gauge | 대기 인원. 5초마다 `ZCARD`로 측정한 값을 보여줌 (게이지 안에서 Redis를 조회하지 않음) |
| `lineup_queue_admitted_total` | counter | 입장 허용된 사용자 수 (스케줄러가 꺼낸 인원) |
| `lineup_scheduler_last_success_timestamp_seconds` | gauge | 입장 스케줄러가 마지막으로 오류 없이 끝난 시각 (epoch 초). 다른 서버가 먼저 입장시켜 차례가 아니었던 틱도 포함 |
| `lineup_entry_rejected_total{reason,status}` | counter | 진입 토큰 거절 수. `reason="missing",status="401"`(토큰 없음), `reason="invalid",status="403"`(만료·위조) |
| `http_server_requests_seconds_bucket{uri,...}` | histogram | 엔드포인트별 응답 시간 (p95 계산용 버킷 포함) |
| `lettuce_seconds_bucket{db_operation,error,...}` | histogram | Redis 명령별 지연. Boot가 Lettuce에 Micrometer Observation을 자동으로 붙여 만들어 줌 |

> 진입 검증은 거절할 때 `303` 리다이렉트로 응답하므로, 401/403은 `http_server_requests`가 아니라 `lineup_entry_rejected_total`로 봅니다.

### 알림 규칙 (`monitoring/prometheus-alerts.yml`)

| 알림 | 조건 | 의미 |
| --- | --- | --- |
| `LineUpSchedulerStalled` | 5분간 대기 인원 증가 & 모든 서버 합계 입장 0명, 5분 지속 | 입장 스케줄러가 멈췄거나 계속 실패 |
| `LineUpSchedulerLastSuccessStale` | 마지막 성공 후 30초 초과, 30초 지속 | Redis 연결 끊김 또는 스케줄러 정지 |
| `LineUpAdmissionRateTooHigh` | 입장 속도 분당 110명 초과, 5분 지속 | 설계치(3초마다 5명 = 분당 100명)를 넘음. 간격 제한이 없는 예전 버전이 섞여 떠 있거나 서버들이 서로 다른 Redis를 봄 |
| `LineUpHighP95Latency` | 엔드포인트별 p95 > 200ms, 5분 지속 | 부하 테스트 목표(200ms) 초과 |
| `LineUpEntryRejectionSpike` | 401/403 거절 분당 60건 초과, 5분 지속 | 우회 접근 시도 또는 토큰 만료(TTL 5분) 문제 |
| `LineUpRedisCommandErrors` | 오류로 끝난 Redis 명령 발생, 2분 지속 | Redis 명령 실패 (연결 자체가 끊긴 경우는 `LineUpSchedulerLastSuccessStale`이 잡음) |
| `LineUpRedisSlowCommands` | Redis 명령별 p95 > 50ms, 5분 지속 | Redis 서버 부하·네트워크 지연 |

임계값은 부하 테스트 결과와 스케줄러 설정에서 정한 초기값이라 운영 트래픽을 보고 조정합니다.

### 수집 방법

```yaml
# prometheus.yml
rule_files:
  - prometheus-alerts.yml
scrape_configs:
  - job_name: lineup
    metrics_path: /actuator/prometheus
    static_configs:
      - targets: ['localhost:8080']
```

```bash
# 규칙 파일 문법 검사
docker run --rm -v "$PWD/monitoring":/w --entrypoint promtool prom/prometheus check rules /w/prometheus-alerts.yml
```

## 부하 테스트 결과 및 분석
대규모 순간 트래픽 환경에서의 시스템 처리 한계 및 안정성을 검증하기 위해 Grafana k6를 활용해 부하 테스트를 실시했습니다.

> 결과가 세 벌이에요. **2) 첫 측정**은 대기열 ID를 서버가 발급하도록 바꾸기 **전** 코드(커밋 `57ec8d7`, `a8c4094` 시점)를 로컬에서 잰 값이고, **3) 재측정**은 2차 코드를 2026-12-05에 Docker k6로 다시 잰 값이에요(다른 작업이 없을 때 잰 3-1이 기준, 3-2는 참고용 잡음 섞인 값). **4) 재측정**은 지금 코드를 2026-12-26에 잰 값이에요. 실행 환경이 달라서 표들의 수치를 직접 비교할 수 없어요. 코드 변경의 영향은 3)의 같은 환경 수정 전/후 비교로 보세요.

### 1) 테스트 환경 및 시나리오
- **테스트 도구**: Grafana k6 (`load-test.js`)
- **시나리오**: 최고 인원(`PEAK`)까지 가상 사용자(VUs)를 늘렸다 줄이는 50초 동안 대기열 등록(`POST /api/register`)과 순번 조회(`GET /api/status`)를 1초 간격으로 반복
    - 10초 동안 최고 인원의 1/6까지 → 30초 동안 최고 인원까지 → 10초 동안 0명
    - 최고 인원 300 · 1,000 · 3,000 · 5,000명으로 네 번 실행 (`k6 run -e PEAK=5000 load-test.js`), 실행마다 Redis를 비움
- **목표 지표 (Thresholds)**:
    - 요청 실패율 (`http_req_failed`): 1.0% 미만
    - 95% 응답 시간 (`http_req_duration p(95)`): 200ms 미만

### 2) 첫 측정 결과 요약 (초기 코드)

| 최고 인원 | 총 요청 수 | 초당 요청 | 평균 응답 | 95% 응답 | 최대 응답 | 실패율 | 달성 여부 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | :---: |
| 300 VUs | 7,276건 | 147.3 | 1.31 ms | **2.43 ms** | 17.79 ms | **0.00%** | PASS |
| 1,000 VUs | 24,294건 | 479.8 | 1.04 ms | **1.47 ms** | 19.03 ms | **0.00%** | PASS |
| 3,000 VUs | 72,852건 | 1,472.3 | 1.39 ms | **2.20 ms** | 63.09 ms | **0.00%** | PASS |
| 5,000 VUs | 121,420건 | 2,454.5 | 1.61 ms | **3.25 ms** | 38.85 ms | **0.00%** | PASS |

#### 성능 평가 및 분석
* **안정성**: 가상 사용자 5,000명이 몰린 실행에서도 총 121,420건의 요청을 **실패 0건**으로 처리했습니다.
* **응답 속도**: 인원을 300명에서 5,000명으로 약 17배 늘리는 동안 95% 응답 시간은 모두 **4ms 이내**로, 목표(200ms 미만)를 크게 밑돌았습니다.
* **처리량**: 초당 요청이 인원에 비례해 늘어(5,000명에서 초당 약 2,454건), 이 범위에서는 처리 한계에 닿지 않았습니다.

<details>
<summary>
    <b>첫 측정 k6 로그 접기/펼치기 (최고 인원 5,000명)</b>
</summary>

```text
  █ THRESHOLDS 

    http_req_duration
    ✓ 'p(95)<200' p(95)=3.25ms

    http_req_failed
    ✓ 'rate<0.01' rate=0.00%


  █ TOTAL RESULTS 

    checks_total.......: 121420  2454.489709/s
    checks_succeeded...: 100.00% 121420 out of 121420
    checks_failed......: 0.00%   0 out of 121420

    ✓ 등록 성공 (HTTP 200)
    ✓ 순번 조회 성공 (HTTP 200)

    HTTP
    http_req_duration..............: avg=1.61ms min=32.81µs med=1.14ms max=38.85ms p(90)=2.15ms p(95)=3.25ms
      { expected_response:true }...: avg=1.61ms min=32.81µs med=1.14ms max=38.85ms p(90)=2.15ms p(95)=3.25ms
    http_req_failed................: 0.00%  0 out of 121420
    http_reqs......................: 121420 2454.489709/s

    EXECUTION
    iteration_duration.............: avg=2s     min=2s      med=2s     max=2.04s   p(90)=2s     p(95)=2s    
    iterations.....................: 60710  1227.244854/s
    vus............................: 181    min=64          max=4967
    vus_max........................: 5000   min=5000        max=5000

    NETWORK
    data_received..................: 17 MB  343 kB/s
    data_sent......................: 13 MB  270 kB/s
```
</details>

### 3) 재측정 (2026-12-05, 2차 코드)

> 이 절의 "지금 코드"는 2차 PR(`improve/phase2`) 코드예요. Lua 스크립트 · 시퀀스 점수로 바꾼 뒤의 코드는 [4)](#4-재측정-2026-12-26-lua-스크립트-시퀀스-점수-입장-간격-공유-포함)에서 쟀어요.

같은 시나리오(`load-test.js`, 50초, 최고 인원 300 · 1,000 · 3,000 · 5,000명, 실행마다 `FLUSHALL`)를 Docker k6로 다시 돌렸어요.

- 환경: Windows 11 PC, AMD Ryzen 5 7600(6코어 12스레드), RAM 64GB. 앱은 호스트에서 `java -jar`(JDK 21, 기본 JVM 옵션), Redis는 Docker `redis:7-alpine`, k6는 Docker `grafana/k6:1.0.0`이 `host.docker.internal`로 앱을 불렀어요(Docker Desktop 29.8.0, 12 CPU). 앱은 한 번에 하나만 띄웠어요.
- k6가 Docker VM에서 호스트로 가는 네트워크를 거쳐서 첫 측정(로컬 k6 → 로컬 앱)과 조건이 달라요. 첫 측정 값과 직접 비교하지 마세요.
- k6가 `status` URL의 대기열 ID 때문에 시계열이 많다는 경고(5,000명에서 40만 개 이상)를 냈어요. k6 쪽 메모리 부담이라 응답 시간에도 조금 섞였을 수 있어요.

#### 3-1) 다른 작업이 없을 때 (기준)

측정 전 `docker stats --no-stream`에는 이 측정용 Redis 두 개(각 CPU 0.3%)만 있었고, 다른 컨테이너는 없었어요. 앱을 띄우고 10초 뒤 호스트 CPU 사용률은 5%였어요. 5,000명은 결과가 흔들리는지 보려고 여러 번 돌렸어요.

**지금 코드 (`improve/phase2`)**

| 최고 인원 | 총 요청 수 | 초당 요청 | 평균 응답 | 95% 응답 | 최대 응답 | 실패율 | 달성 여부 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | :---: |
| 300 VUs | 7,256건 | 141.0 | 3.83 ms | **5.97 ms** | 44.82 ms | **0.00%** | PASS |
| 1,000 VUs | 24,214건 | 470.2 | 4.07 ms | **7.41 ms** | 109.00 ms | **0.00%** | PASS |
| 3,000 VUs | 72,708건 | 1,411.4 | 3.76 ms | **7.90 ms** | 49.97 ms | **0.00%** | PASS |
| 5,000 VUs | 120,452건 | 2,336.2 | 9.92 ms | **29.70 ms** | 128.82 ms | **0.00%** (1건) | PASS |
| 5,000 VUs (다시 실행) | 119,396건 | 2,310.2 | 19.12 ms | **89.34 ms** | 303.71 ms | **0.00%** (0건) | PASS |

5,000명은 세 번 돌렸는데, 첫 실행 결과 파일을 두 번째 실행이 덮어써서 기록이 남은 두 번만 적었어요. 실패 1건은 `POST /api/register`가 `connection refused`로 끊긴 것(k6 로그)이에요.

**같은 조건 · 같은 날 수정 전 코드 (커밋 `83fac5a`, 1차 PR 끝)**

| 최고 인원 | 총 요청 수 | 초당 요청 | 평균 응답 | 95% 응답 | 최대 응답 | 실패율 | 달성 여부 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | :---: |
| 300 VUs | 7,264건 | 141.0 | 3.22 ms | **4.71 ms** | 124.28 ms | **0.00%** | PASS |
| 1,000 VUs | 24,254건 | 469.9 | 2.89 ms | **4.46 ms** | 67.37 ms | **0.00%** | PASS |
| 3,000 VUs | 72,704건 | 1,408.9 | 3.58 ms | **7.56 ms** | 52.51 ms | **0.00%** | PASS |
| 5,000 VUs | 119,676건 | 2,314.4 | 16.43 ms | **62.39 ms** | 200.74 ms | **0.00%** | PASS |
| 5,000 VUs (다시 실행) | 118,808건 | 2,299.6 | 24.47 ms | **103.97 ms** | 273.85 ms | **0.00%** | PASS |

정리

* 다른 작업이 없을 때는 지금 코드 · 수정 전 코드 모두 300~5,000명 전 단계에서 목표(p95 200ms 미만, 실패율 1% 미만)를 지켰어요.
* 5,000명 p95는 같은 코드로 다시 돌려도 지금 코드 29.7 ↔ 89.3ms, 수정 전 62.4 ↔ 104.0ms로 흔들렸어요. 두 코드의 차이는 이 흔들림 안이라 이번 변경이 성능을 바꿨다고 말할 수 없어요. `load-test.js`는 재등록 파라미터를 보내지 않아서 등록 경로가 하는 Redis 명령도 수정 전과 같아요.
* 첫 측정(5,000명 p95 3.25ms)보다 큰 건 k6를 Docker에서 돌린 조건 차이로 보이지만, 호스트 k6로 같은 날 재지 않아서 확인은 못 했어요(미측정).

#### 3-2) 다른 작업이 CPU를 쓰는 중에 잰 값 (참고용, 잡음 큼)

3-1보다 먼저, 같은 PC에서 다른 Docker 작업(빌드 · 테스트 컨테이너)이 함께 돌던 때 잰 값이에요. 마지막 실행 직후 `docker stats`로 보니 그 컨테이너들이 CPU를 합쳐 약 460% 쓰고 있었어요. 환경 잡음이 커서 결론에는 쓰지 않았어요.

| 코드 | 300 p95 | 1,000 p95 | 3,000 p95 | 5,000 p95 | 실패 |
| :--- | ---: | ---: | ---: | ---: | :--- |
| 지금 코드 | 38.71 ms | 142.65 ms | 103.51 ms | 490.07 ms / 885.61 ms(다시 실행) | 다섯 번 모두 0건 |
| 수정 전 코드 (`83fac5a`) | 57.94 ms | 90.40 ms | 265.12 ms | 798.38 ms | 5,000명에서 44건(0.05%) |

이때는 두 코드 모두 3,000~5,000명에서 p95 200ms 목표를 넘었어요(지금 코드 5,000명, 수정 전 3,000 · 5,000명).

### 4) 재측정 (2026-12-26, Lua 스크립트, 시퀀스 점수, 입장 간격 공유 포함)

3)과 같은 방법(`load-test.js`, 50초, 실행마다 `FLUSHALL`, 호스트에서 `java -jar`, Docker `redis:7-alpine`, Docker `grafana/k6:1.0.0`)으로 앱 한 대를 쟀어요. JVM은 JetBrains Runtime 21.0.11, 기본 옵션이에요.

이번에는 같은 PC에서 다른 개발 작업(테스트, 빌드, 다른 프로젝트의 Redis와 PostgreSQL)이 함께 돌고 있었어요. 실행 직전 호스트 CPU 사용률이 이미 27~65%라, 조용할 때 잰 3-1과도 첫 측정과도 직접 비교할 수 없어요.

| 최고 인원 | 총 요청 수 | 초당 요청 | 평균 응답 | 95% 응답 | 최대 응답 | 실패율 | 실행 직전 CPU | 달성 여부 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :---: |
| 300 VUs | 7,258건 | 140.8 | 3.77 ms | **9.39 ms** | 116.08 ms | **0.00%** | 27% | PASS |
| 1,000 VUs | 24,242건 | 469.7 | 3.15 ms | **8.49 ms** | 56.47 ms | **0.00%** | 42% | PASS |
| 3,000 VUs | 72,662건 | 1,406.9 | 4.27 ms | **10.62 ms** | 66.18 ms | **0.00%** | 51% | PASS |
| 5,000 VUs | 119,960건 | 2,326.1 | 13.47 ms | **50.43 ms** | 163.74 ms | **0.00%** (0건) | 51% | PASS |
| 5,000 VUs (다시 실행) | 120,242건 | 2,324.6 | 10.94 ms | **35.99 ms** | 280.86 ms | **0.00%** (4건) | 65% | PASS |

* 전 단계에서 목표(p95 200ms 미만, 실패율 1% 미만)를 지켰어요.
* 마지막 실행의 실패 4건은 모두 `POST /api/register`가 `connection refused`로 끊긴 것(k6 로그)이에요. 앱 로그에 오류는 없었고 원인은 확인하지 못했어요. 3-1에서도 같은 실패가 1건 있었어요.
* 300명과 5,000명(다시 실행)에서 k6가 최소 응답 시간을 음수로 보고했어요. 측정 중 Docker VM의 시계가 조정된 것으로 보여서, 응답 시간 값에 작은 오차가 있을 수 있어요.
* 이 변경 전 코드를 같은 조건에서 재지는 않았어요. 그래서 이 변경이 응답 시간에 준 영향은 말할 수 없어요.

## 알려진 한계와 다음 계획

- **사용자 인증이 없어요.** 대기열 ID가 곧 비밀값(bearer) 역할이라, ID나 진입 토큰을 넘겨받은 사람은 그대로 쓸 수 있어요. 둘 다 URL 쿼리 파라미터로 오가서 접근 로그 · 브라우저 기록에 남을 수 있어요. 실제 서비스라면 로그인 세션에 대기열을 묶어야 해요.
- Redis가 끊긴 동안 API 응답은 최대 1분(Lettuce 기본 명령 제한 시간)까지 늦어질 수 있어요. 대기 화면은 10초만 기다리고 다시 시도해요.
- **진입 토큰은 1회용이 아니에요.** 5분 안에는 `ticket.html`을 몇 번이든 열 수 있어요.
- 새로고침 때 순번을 이어 주는 ID는 탭의 `sessionStorage`에만 있어요. 다른 탭 · 브라우저에서 열면 새 ID로 맨 뒤에 서요.
- 순번은 Redis에 **도착한** 순서예요. 네트워크 지연이 다른 두 사람 중 누가 먼저 버튼을 눌렀는지는 알 수 없어요.
- Lua 스크립트가 선언하지 않은 키(`token:*` 등)를 접두사로 조합해 써서 단일 Redis(Upstash 포함) 전제예요. Redis Cluster로 옮기려면 키 설계를 바꿔야 해요([ADR 0005](docs/adr/0005-atomic-queue-transitions-with-lua.md)). 두 키의 만료 시각이 같다는 건 Redis 7 이상(스크립트 안 시간 고정) 기준이에요.
- `queue:ticket:seq`(등록 시퀀스)는 TTL 없이 계속 늘어요. double 점수 정밀도(2⁵³)까지는 충분해요.
- 예전 버전이 남긴 TTL 없는 Set `queue:ticket:allow`는 더 이상 읽지 않아요. 이미 배포된 Redis라면 한 번 지워 주세요(`DEL queue:ticket:allow`).
- 입장시키던 서버가 죽으면 다른 서버가 이어받기까지 최대 약 6초가 걸릴 수 있어요. 입장 간격을 모르는 예전 버전과 함께 떠 있는 동안에는 입장이 더 빨라요([ADR 0008](docs/adr/0008-shared-admission-interval-in-admit-script.md)).
- 지금 코드의 부하 테스트는 다른 작업이 CPU를 함께 쓰는 PC에서 쟀어요. 조용한 환경에서의 재측정과 앱을 여러 대 띄운 부하 테스트는 미측정이에요.
- 부하 테스트 재측정은 Docker k6로 해서 첫 측정(로컬 k6)과 조건이 달라요. 같은 코드로 다시 돌려도 5,000명 p95가 최대 3배까지 흔들려요(29.7 ↔ 89.3ms). 호스트 k6로 첫 측정과 같은 방식의 재측정은 미측정이에요.
