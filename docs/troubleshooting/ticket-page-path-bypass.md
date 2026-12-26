# 주소 표기만 바꾸면 토큰 없이 입장 화면이 열렸어요

## 문제 (왜 중요했나)

대기열을 거치지 않아도 `//ticket.html`처럼 주소를 조금 다르게 적으면 입장 화면이 200으로 열렸어요. 거절 지표에도 잡히지 않았어요.

## 분석

- 원인: `ValidationFilter.java:31`(수정 전)이 경로가 정확히 `/ticket.html`일 때만 토큰을 확인했고, 정적 자원 처리기는 경로를 정리한 뒤 같은 파일을 찾아 줬어요.
- 재현: `TicketPageBypassTest`가 주소 표기 44가지를 실제 서버에 보냈더니 16가지가 200이었어요. 겹친 슬래시, 끝 슬래시, `/./`, `%2f`, `%5c`가 붙은 주소가 여기에 들어가요. 대소문자(`/TICKET.HTML`), 끝 공백(`%20`), 끝 점은 Windows에서 클래스 폴더로 실행할 때 열렸어요. jar로 띄우면 `/TICKET.HTML`은 열리지 않았어요(나머지 둘은 수정 전 jar에서 재지 않음).
- 대안 비교와 선택: [ADR 0009](../adr/0009-serve-ticket-page-from-controller.md)

## 조치

- `ticket.html`을 `static/`에서 `pages/`로 옮기고 `ValidationFilter`를 `TicketPageController`로 바꿨어요.
- 테스트: `TicketPageBypassTest`, `TicketPageControllerTest`

## 결과

jar를 띄우고 `curl --path-as-is`로 토큰 없이 부른 결과예요. HEAD도 GET과 상태 코드가 같았어요.

| 주소 | 수정 전 | 수정 후 |
| --- | --- | --- |
| `/ticket.html`, `/%74icket.html`, `/ticket.html;a=b` | 303 | 303 (401 화면) |
| `//ticket.html`, `/ticket.html/`, `/./ticket.html`, `/%2fticket.html` | 200 | 303 (404 화면) |

측정 방법: 2026-12-27, 로컬 Docker `redis:7-alpine`, `java -jar`(JDK 21). 404 화면으로 가는 303은 `Accept: text/html`일 때예요.
