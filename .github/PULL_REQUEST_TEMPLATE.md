## 변경 내용

<!-- 무엇을 왜 바꿨는지 적어 주세요. 고친 문제라면 근거 파일:줄과 원인도 적어 주세요. -->

## 테스트

<!-- 실행한 명령과 결과를 적어 주세요. 못 돌렸다면 이유를 적어 주세요. -->

```
./gradlew test
```

## 체크리스트

- [ ] 문서 갱신 (README, `docs/troubleshooting/`)
- [ ] 설계 결정이 있으면 ADR 추가 (`docs/adr/`)
- [ ] 새 환경변수가 있으면 `.env.example`과 README 표에 추가
- [ ] 비밀값(.env, 비밀번호, 키, 토큰)이 커밋에 없음
- [ ] 테스트 추가 · 통과 (`./gradlew test`)
- [ ] API 응답 · 요청 형식이 바뀌면 `index.html`과 `load-test.js`도 맞춤
