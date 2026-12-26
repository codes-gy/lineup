# merge 계획

2026-12-05 기준 열린 PR과 merge 순서, 예상 충돌, 해결법, 배포 전 설정이에요. 충돌은 로컬 임시 브랜치에서 실제로 merge해 보고 적었어요(push 안 함).

## 열린 PR

| PR | 브랜치 → base | 내용 |
| --- | --- | --- |
| #12 | `improve/high-findings-docs` → `develop` | 대기열 ID 서버 발급, 입장 허용 5분 TTL, 문서, CI |
| #13 | `improve/phase2` → `improve/high-findings-docs` | 재등록 순번 유지 · 이탈 시 토큰 회수, 핵심 테스트, 에러 응답 정리 |
| #14 | `improve/phase4` → `improve/phase2` | Lua 원자 처리, INCR 순번, 구조화 로그, Dependabot · CodeQL |
| #10 | `chore/dependabot` → `develop` | Dependabot(gradle) |
| #9 | `fix/advancement-2026-11` → `develop` | 대기열 세션(쿠키) 본인 확인, 토큰-세션 바인딩, Lua 원자 처리, CI |
| #11 | `docs/agent-domain-docs` → `fix/advancement-2026-11` | #9 기준 용어집 · ADR 0001~0005 · CLAUDE.md |

## 먼저 정해야 할 것: #9 · #11과 #12 · #13 · #14는 함께 merge할 수 없어요

#9와 #12~#14는 같은 문제(남의 ID로 토큰 조회, 무한 토큰 재발급, 재등록 순번, 원자성)를 **다른 설계**로 풀었어요.

| | #12~#14 (이 스택) | #9 (+ #11) |
| --- | --- | --- |
| 본인 확인 | 서버가 발급한 UUID v4 대기열 ID가 곧 권한(bearer) | 등록 때 32바이트 세션(헤더 + HttpOnly 쿠키), 조회 · 이탈은 세션으로만 |
| 진입 토큰 | `token:{UUID}` 존재만 확인. URL을 넘기면 다른 사람도 입장 | 토큰 주인과 쿠키 세션 주인이 같아야 입장 |
| 클라이언트 `userId` | 받지 않음(재등록용 발급 ID만) | 선택값, 다른 세션이 쓰면 409 |
| 원자성 | Lua 4개(`QueueLuaScripts`) | Lua 5개(`QueueRedisScripts`) |
| 같은 밀리초 순서 | `INCR` 시퀀스 점수 | 밀리초 점수(`ZADD NX`) |
| 테스트 · 문서 | 목 + 실제 Redis 통합 테스트(CI에서 실행), ADR 0001~0007, 문제 해결 기록, k6 재측정 | 실제 Redis 통합 테스트, #11의 ADR 0001~0005 · 용어집 |

둘 중 한 스택을 고르고, 다른 스택은 닫거나 필요한 부분만 새 PR로 옮기는 걸 권해요. 둘 다 merge하면 아래처럼 핵심 파일 거의 전부가 충돌하고, 해결은 사실상 한쪽 설계를 고르는 일이 돼요.

## 권장 순서 (이 스택을 고를 때)

1. **#10** (Dependabot) → `develop`: 충돌 없음
2. **#12** → `develop`: 충돌 없음
3. **#13**: #12가 merge되면 GitHub가 base를 `develop`으로 바꿔요. 충돌 없음
4. **#14**: #13 merge 뒤 base가 `develop`으로 바뀌어요. 충돌 1개
   - `.github/dependabot.yml` (add/add): #14 쪽 파일을 그대로 쓰면 돼요. gradle 항목은 #10과 글자까지 같고 github-actions 항목만 더해져요. `git checkout --theirs .github/dependabot.yml`(#14를 merge하는 쪽 기준)
   - 해결 뒤 트리는 `improve/phase4`와 같았어요(로컬 확인).
5. **#9 · #11**: 닫는 걸 권해요. #9에만 있는 "토큰을 세션 쿠키에 묶기"가 필요하면 이 스택 위에 새 PR로 옮기는 게 쉬워요.

이 스택 merge 뒤 #9를 그대로 merge하면 충돌하는 파일(로컬 확인, #12 · #13까지 merge한 상태 기준): `.github/workflows/ci.yml`(add/add), `README.md`, `load-test.js`, `QueueController.java`, `GlobalExceptionHandler.java`, `QueueService.java`, `index.html`, `QueueServiceMetricsTest.java`.

## 반대로 #9 스택을 고를 때

`develop` ← #10 ← #9 ← #11은 서로 충돌 없이 merge돼요. 그 위에 #12~#14를 merge하면 충돌하는 파일(로컬 확인): `.github/dependabot.yml`, `.github/workflows/ci.yml`(둘 다 add/add), `README.md`, `load-test.js`, `ValidationFilter.java`, `QueueController.java`, `GlobalExceptionHandler.java`, `QueueService.java`, `index.html`, `QueueServiceMetricsTest.java`. 이 경우 #12~#14는 닫고, #9에 없는 것(INCR 시퀀스 점수, 400/405 응답 수정, 이탈 · 입장 경합 통합 테스트, 구조화 로그, CodeQL)만 #9 위에 새 PR로 옮기는 걸 권해요.

## ADR 번호

#11의 `docs/adr/0001~0005`와 이 스택의 `docs/adr/0001~0007`은 파일 이름이 달라 git 충돌은 없지만 번호가 겹쳐요. 이 스택의 번호는 바꾸지 않았어요. #11의 ADR 0001 · 0003은 #9 코드(세션, `QueueRedisScripts`)를 설명하는 문서라 이 스택을 고르면 내용부터 맞지 않고, #9 스택을 고르면 이 스택의 ADR이 맞지 않기 때문이에요. 고른 쪽 번호를 유지하고, 다른 쪽에서 옮겨 오는 ADR만 다음 번호로 다시 매기면 돼요.

## CI

`.github/workflows/ci.yml`(#12에서 추가)은 `pull_request`에 브랜치 제한이 없어서 쌓인 PR(#13, #14)에서도 돌아요. push는 `develop` · `main`만이고 배포 job은 없어요. Redis 서비스 컨테이너와 `LINEUP_TEST_REDIS_PORT`로 실제 Redis 통합 테스트까지 돌리고, 테스트 · 건너뜀 개수를 job 요약에 남겨요. #14는 CodeQL workflow를 더해요.

## 배포 전 설정

- **구버전과 신버전 인스턴스를 동시에 띄우지 마세요.** 구버전은 밀리초 시각을, #14는 `INCR` 시퀀스를 점수로 써요. 섞이면 구버전에서 등록한 사람이 나중에 신버전에서 등록한 사람보다 뒤로 밀려요. 입장 간격을 여러 서버가 함께 지키는 것도 [ADR 0008](adr/0008-shared-admission-interval-in-admit-script.md) 이후 버전끼리만 돼요.
- 예전 버전이 남긴 TTL 없는 Set을 지우세요: `DEL queue:ticket:allow` (#12부터 읽지 않아요).
- `queue:ticket:seq`는 처음 등록 때 대기열 맨 뒤 점수에서 자동으로 시작해요. 따로 만들 필요 없어요.
- Redis 7 이상을 권해요(Lua 스크립트 안에서 시간이 멈춰서 토큰 키와 허용 키의 만료 시각이 같아요). 단일 Redis(Upstash 포함) 전제예요. Cluster는 안 돼요.
- 클라이언트 변경: `POST /api/register`는 클라이언트가 정한 `userId`를 받지 않고 서버가 발급해요(재등록 때만 발급 ID를 보내요). 다른 클라이언트가 있다면 응답의 `userId`를 쓰도록 바꿔야 해요.
- 선택: JSON 로그가 필요하면 `LOGGING_STRUCTURED_FORMAT_CONSOLE=logstash`(#14).
- 새 비밀값 · 필수 환경변수는 없어요(`.env.example` 참고).
