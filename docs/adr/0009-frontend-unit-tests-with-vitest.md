# 0009. 프론트엔드 순수 로직은 Vitest(노드 환경)로 단위 테스트하고 CI에서 돌린다

- 상태: 채택
- 날짜: 2026-12-05

## 맥락

`frontend`의 자동 검사는 `npm run lint` · `npm run build`와 Playwright E2E(`e2e/`)뿐이었다. E2E는 실제 백엔드 · LiveKit이 떠 있어야 해서 CI에서 돌지 않는다. 그래서 댓글 합치기 리듀서(`commentsReducer`: SSE로 온 댓글과 POST 응답 중복 제거, 재연결 시 첫 페이지 교체, 수정 · 삭제)나 시간 · 크기 표시 유틸처럼 화면 없이 확인할 수 있는 로직도 검증 수단이 없었다. 2차 개선에서는 `comments.ts`가 확장자 없는 상대 import(`./api`)를 써서 Node 내장 테스트로 바로 돌릴 수 없어 미뤘다.

## 결정

- `vitest@^4.1.12`를 devDependency로 추가하고 `npm test`(`vitest run`)를 만든다.
- `vitest.config.mts`: `environment: "node"`, `include: ["src/**/*.test.ts"]`(Playwright의 `e2e/*.spec.ts`를 집지 않게), `env.TZ = "Asia/Seoul"`(날짜 표시가 실행 환경 시간대에 따라 달라지지 않게).
- 테스트는 대상 옆에 `src/lib/*.test.ts`로 둔다. 지금은 리듀서 · 유틸만 다루고 컴포넌트 렌더 테스트(jsdom · Testing Library)는 넣지 않는다.
- CI `frontend` 작업에 `npm run lint` 다음 단계로 `npm test`를 넣는다. 작업 이름(`Frontend lint · build`)은 필수 검사 설정이 걸려 있을 수 있어 바꾸지 않았다.
- 기존 E2E는 그대로 둔다.

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
|---|---|---|---|
| Node 내장 `node --test` + 타입 제거 실행 | 의존성 없음 | 확장자 없는 import(`./api`)를 풀지 못해 소스 import를 바꾸거나 로더가 필요 | 테스트하려고 앱 코드를 바꿔야 함 |
| Jest(+ next/jest) | 자료 많음 | ESM · TS 변환 설정(babel/swc)이 더 필요 | Next 문서(`node_modules/next/dist/docs/01-app/02-guides/testing/vitest.md`)도 Vitest 구성을 안내, 설정이 더 짧음 |
| Vitest 5(최신) | 최신 | peer `@types/node ^22 || >=24`라 기존 `@types/node ^20`과 충돌(`npm install` ERESOLVE) | `@types/node`까지 올리면 변경 범위가 커짐. 4.x는 `^20`을 지원 |
| Vitest + jsdom + Testing Library로 컴포넌트까지 | 화면 동작도 확인 | 의존성 4개 추가, 지금 필요한 범위보다 큼 | 사용자 결정은 순수 로직 단위 테스트. 필요할 때 추가 |
| **Vitest 4(노드 환경, 순수 로직만)** | 의존성 1개, 설정 파일 한 개 | 컴포넌트 · 브라우저 동작은 여전히 E2E 몫 | 채택 |

## 결과

- 테스트 41개(4개 파일): `commentsReducer` 8개 · `formatCommentTime` 3개, `formatAgo` · `formatDuration` · `describeTime`, `formatPlayTime` · `formatSize`, `safeNext` · `loginPath`.
- 리듀서를 일부러 깨 보면(재연결 첫 페이지에서 범위 안 기존 항목을 버리지 않게, 모르는 댓글 수정 시 새 객체를 돌려주게) 해당 테스트 2개가 실패하는 것을 확인했다.
- `npm audit`의 critical(cross-spawn) · moderate(minimatch) 경고는 eslint 쪽 기존 의존성이며 Vitest가 들인 것이 아니다(`npm ls`로 확인).
- 문제 해결 기록: [../troubleshooting/frontend-no-unit-tests.md](../troubleshooting/frontend-no-unit-tests.md)
