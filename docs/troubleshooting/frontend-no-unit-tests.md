# 프론트엔드 댓글 리듀서 · 표시 유틸을 확인할 자동 테스트가 없었다

## 문제(왜 중요했나)

댓글은 목록 API · 실시간 SSE · 내 POST 응답이 섞여 들어와 `commentsReducer`가 id로 합친다. 재연결하면 첫 페이지 범위 안의 기존 항목은 버리고(그 사이 삭제된 댓글 반영) 더 새 항목만 남기는 등 규칙이 미묘하다. 그런데 CI는 lint · build만 돌았고 E2E는 실서비스가 필요해 CI에서 돌지 않아, 이 규칙이 깨져도 알 방법이 없었다.

## 분석

- 원인: `frontend/package.json`에 테스트 러너 · `test` 스크립트가 없음, `.github/workflows/ci.yml` frontend 작업은 `npm ci` · `lint` · `build`뿐.
- 2차 개선에서 Node 내장 테스트를 시도하지 않은 이유: `src/lib/comments.ts`가 `import { api } from "./api"`(확장자 없음)라 Node가 바로 풀지 못함.
- 대안: Node 내장 테스트(소스 import 수정 필요) / Jest(변환 설정 필요) / Vitest 5(`@types/node` 충돌) / Vitest 4. 선택 이유는 [ADR 0009](../adr/0009-frontend-unit-tests-with-vitest.md).

## 조치

- `vitest@^4.1.12`, `npm test` = `vitest run`, `vitest.config.mts`(노드 환경, `src/**/*.test.ts`, `TZ=Asia/Seoul`).
- 테스트 파일: `src/lib/comments.test.ts` · `broadcast.test.ts` · `recordings.test.ts` · `navigation.test.ts`.
- CI frontend 작업에 `npm test` 추가(lint 다음, build 전). E2E는 그대로.

## 결과

| 지표 | 수정 전 | 수정 후 |
|---|---|---|
| 프론트 단위 테스트 | 0개(러너 없음) | 41개 통과(4개 파일, 약 0.4초) |
| CI frontend 단계 | lint · build | lint · test · build |
| 리듀서를 일부러 깨뜨렸을 때(재연결 범위 처리 · 모르는 댓글 수정) | 감지 수단 없음 | 2개 테스트 실패로 감지 |
| 시간대가 다른 환경(`TZ=UTC npm test`) | — | 41개 통과(설정에서 KST 고정) |

측정 방법: Windows 11 · Node 24에서 `npm test`, `npm run lint`, `npm run build` 실행. 리눅스 확인은 `node:24-slim` 컨테이너에서 `npm ci --ignore-scripts && npm test`(41개 통과). 리듀서 변형 확인 뒤 원래 코드로 되돌렸다. 기존 로직은 모두 올바르게 동작해 고친 버그는 없다.
