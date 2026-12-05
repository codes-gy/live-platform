# 브라우저 E2E가 CI에서 돌지 않아 송출 · 시청 흐름이 깨져도 PR에서 알 수 없었다

## 문제(왜 중요했나)

이 서비스의 핵심(PC · 카메라 송출 → 비로그인 시청 → 댓글 → 종료)은 브라우저 · LiveKit · 백엔드 · 프론트가 모두 있어야 확인된다. `frontend/e2e`의 Playwright 테스트 4개는 LiveKit 키가 있는 실행 중인 서버가 필요해서 사람이 운영 주소에 대고 손으로만 돌렸고(마지막 11-17), CI(`ci.yml`)는 단위 · 통합 테스트와 빌드만 했다.

## 분석

- 원인: E2E가 기대는 외부 서비스가 LiveKit Cloud(키 필요)뿐이고, 이를 대신할 실행 구성이 저장소에 없었다(`frontend/e2e/README.md` "E2E는 LiveKit 키와 실행 중인 서버가 필요해서 수동").
- 토스 · R2는 E2E가 다루지 않는다(후원 · 녹화 테스트 없음). 키를 비우면 후원은 503, 녹화는 꺼지고 방송은 그대로 된다(`application.yaml`, `RecordingService`).
- 재현: CI 로그에 E2E 단계가 없음(`ci.yml`의 작업은 backend · frontend 둘).
- 대안 비교(Cloud 키 · LiveKit API 가짜 · 러너 직접 실행 · 호스트 Playwright)와 선택은 [ADR 0012](../adr/0012-e2e-in-ci-with-local-livekit.md). 오픈소스 LiveKit 서버 `--dev` 컨테이너가 실제 WebRTC를 중계하므로 영상 · 소리 수신까지 확인할 수 있다.
- 컨테이너 안에서 실행한 이유: `http://frontend:3000`은 보안 컨텍스트가 아니라 `getUserMedia`가 막히고, Docker Desktop에서는 호스트 브라우저가 LiveKit 컨테이너 IP로 UDP를 보낼 수 없다. Playwright 컨테이너가 프론트 네트워크를 같이 쓰면 `localhost:3000`이 되고, LiveKit은 같은 compose 네트워크에서 닿는다.

## 조치

- `docker-compose.e2e.yml`(PostgreSQL · LiveKit `--dev` · 백엔드 · 프론트 · Playwright), `scripts/e2e-wait.mjs`(준비 대기).
- `ci.yml`에 `e2e` 작업(실패 시 compose 로그 · trace artifact, 항상 `down -v`).
- `frontend/e2e/README.md`에 실행 방법.

## 결과

| 지표 | 수정 전 | 수정 후 |
|---|---|---|
| E2E를 돌리는 데 필요한 것 | LiveKit 키 + 띄워 둔 서버 + 사람 | Docker만 (`docker compose -f docker-compose.e2e.yml up --build ...`) |
| PR에서 E2E 실행 | 안 함 | CI `e2e` 작업 |
| 로컬 실행 결과 | — | 4개 통과(31.4초), 전체 8분 45초(이미지 받기 · 빌드 포함) |
| CI 실행 결과(PR #80, ubuntu-latest) | — | 4개 통과(14.5초), 작업 전체 2분 31초 |

측정 방법: Windows 11 호스트, Docker Desktop에서 위 명령을 실행하고 Playwright 출력(`4 passed (31.4s)`)과 `time` 결과를 적었다. CI 수치는 PR #80의 `E2E (local LiveKit)` 작업 로그(`4 passed (14.5s)`)와 작업 시작 · 종료 시각에서 가져왔다.
