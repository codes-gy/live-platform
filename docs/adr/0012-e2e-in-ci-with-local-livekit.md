# 0012. 브라우저 E2E는 로컬 LiveKit(--dev) 컨테이너로 외부 서비스 없이 CI에서 돌린다

- 상태: 채택
- 날짜: 2026-12-05

## 맥락

`frontend/e2e`(Playwright 4개: 권한 3 · 송출 → 시청 → 댓글 → 종료 1)는 LiveKit 키가 있는 실행 중인 서버가 필요해서 사람이 운영 주소에 대고 손으로만 돌렸다(마지막 11-17). CI는 백엔드 테스트 · 프론트 lint · 단위 테스트 · build만 돌렸다. 그래서 화면 · 송출 흐름이 깨져도 PR에서 알 수 없었다. CI에서 실제 LiveKit Cloud · 토스 · R2를 부르면 비용 · 비밀값 노출 · 외부 상태 의존이 생기므로 쓰지 않는다.

## 결정

- 루트 `docker-compose.e2e.yml`에 PostgreSQL · `livekit/livekit-server:v1.9.1 --dev`(공개 개발용 키 `devkey`/`secret`) · 백엔드(배포 Dockerfile) · 프론트(배포 Dockerfile, `BACKEND_URL=http://backend:8080`) · Playwright(`mcr.microsoft.com/playwright:v1.56.1-noble`) 컨테이너를 둔다. 토스 · R2 키는 비워 두어 후원 · 녹화는 꺼진다(이 E2E는 둘을 다루지 않는다).
- Playwright 컨테이너는 `network_mode: service:frontend`로 프론트와 네트워크를 같이 써서 `http://localhost:3000`으로 접속한다. `localhost`는 보안 컨텍스트라 HTTP여도 가짜 카메라 · 마이크(`getUserMedia`)가 동작한다. 브라우저는 백엔드가 알려 준 `ws://livekit:7880`(compose 네트워크 이름)으로 LiveKit에 붙는다. 호스트 포트를 열지 않는다.
- E2E 컨테이너는 프론트 의존성 전체 대신 이미지 브라우저와 같은 버전의 `@playwright/test@1.56.1`만 설치하고, `scripts/e2e-wait.mjs`로 `/api/broadcasts`가 200이 될 때까지 기다린 뒤 실행한다.
- CI에 `e2e` 작업을 추가한다(`up --build --abort-on-container-exit --exit-code-from e2e`, 실패하면 compose 로그와 trace를 `e2e-results` artifact로 올림, 끝나면 `down -v`).

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
|---|---|---|---|
| CI에서 LiveKit Cloud 키로 실행 | 운영과 같은 미디어 서버 | 비밀값을 CI에 둬야 함, 외부 상태 · 무료 한도 의존, 포크 PR에서 못 돎 | 실제 외부 서비스 호출 금지 |
| LiveKit 가짜(API만 흉내) | 가벼움 | 실제 WebRTC 송출 · 수신을 확인할 수 없음 | E2E 핵심(영상 · 소리 수신)을 못 봄 |
| 러너에서 직접 `npm run dev` + `./gradlew bootRun` | 이미지 빌드 없음 | JDK 25 · Node · LiveKit · DB를 따로 준비, 로컬과 CI 절차가 달라짐 | 한 파일로 로컬 · CI 같은 명령 |
| Playwright를 호스트에서 실행 | 설치 익숙 | 브라우저가 LiveKit 컨테이너 IP로 UDP를 보내야 함(Docker Desktop에서는 안 닿음), `http://frontend:3000`은 보안 컨텍스트가 아님 | 컨테이너 안에서 실행 |

## 결과

- 로컬(Windows 11, Docker Desktop) 실행: 4개 통과(Playwright 31.4초), 이미지 받기 · 빌드 포함 전체 8분 45초. CI(PR #80, ubuntu-latest): 4개 통과(14.5초), 작업 전체 2분 31초.
- 배포 Dockerfile을 그대로 빌드하므로 배포 이미지 빌드 실패도 PR에서 드러난다.
- 운영 LiveKit Cloud와의 차이(TURN · 지역 · 웹훅)는 이 E2E가 확인하지 않는다. 로컬 LiveKit에는 웹훅 설정이 없어 웹훅 경로(room_finished 등)는 백엔드 통합 테스트로만 확인한다.
- 문제 해결 기록: [../troubleshooting/e2e-not-in-ci.md](../troubleshooting/e2e-not-in-ci.md)
