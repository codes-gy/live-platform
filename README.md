# 지이잉 (live-platform)

[![CI](https://github.com/codes-gy/live-platform/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/codes-gy/live-platform/actions/workflows/ci.yml)

> PC 화면 공유와 휴대폰 카메라 라이브를 다른 기기에서 로그인 없이 시청하는 서비스를 Heroku에 상시 운영하고, 권한, 방송 상태 전이, 웹훅, 중복 결제 승인을 백엔드 테스트 192개와 CI 브라우저 E2E 4개로 검증합니다.

PC 화면 공유나 휴대폰 카메라로 라이브 방송을 송출하고, 다른 기기에서 로그인 없이 실시간으로 시청하는 웹 서비스입니다.

<!-- TODO: 시연 영상 링크 추가 (영상은 촬영했지만 업로드 링크가 아직 없음, 아래 표 "시연 영상" 칸) -->

| | |
|---|---|
| 서비스 주소 | **https://onair-live-web-28fc2f0d1715.herokuapp.com** |
| API 문서 | [Swagger UI](https://onair-live-api-daf462a2a9af.herokuapp.com/swagger-ui/index.html) (운영 백엔드) |
| 운영 | 상시 운영(Heroku + Neon PostgreSQL). 오래 접속이 없었다면 첫 요청이 1~2초 늦을 수 있습니다(DB 대기 해제) |
| 시연 영상 | **TODO: 링크 없음(업로드 대기)** — 촬영한 영상 내용, 1분 28초: PC 브라우저 탭(유튜브) 송출 → 다른 브라우저 비로그인 시청 → 실시간 댓글 → 종료 → 권한 거절 → 휴대폰 카메라 송출 → PC 시청 → 종료. 운영 주소에서 자동 녹화했으며 휴대폰 장면은 휴대폰 화면 크기 에뮬레이션, 영상에는 소리가 없습니다 |
| 테스트 계정 | 아래 [테스트 계정](#테스트-계정) 참고 |

## 맡은 부분

공모전 개인 출전작으로 기획 · 백엔드(Spring) · 프론트엔드(Next.js) · 배포(Heroku · Neon · LiveKit Cloud)를 모두 맡았습니다. 개발에 AI 도구(Claude Code)를 활용했습니다.

## 핵심 문제와 해결

결정 이유는 [`docs/DESIGN.md`](docs/DESIGN.md) 8절 "주요 결정과 이유"에 표로 모아 두었고, 2차 개선부터는 [`docs/adr/`](docs/adr) · [`docs/troubleshooting/`](docs/troubleshooting)에 따로 남깁니다.

| 문제 | 해결 (설계 근거) | 결과 (검증) |
|---|---|---|
| 화면 버튼만 숨기면 다른 사용자가 API · LiveKit으로 직접 송출 · 수정할 수 있음 | 소유자 확인을 `BroadcastService.findOwned` 한 곳에 모으고, 송출 토큰은 소유자 + LIVE일 때만 발급, 시청 토큰은 받기 전용 ([DESIGN 3.2절](docs/DESIGN.md#32-인가-규칙-서버에서-검증)) | 비로그인 · 소유자 · 다른 사용자별 허용/거절을 `BroadcastControllerTest` · `BroadcastLiveControllerTest` · `CommentControllerTest`로 검증 |
| 종료 버튼을 눌러도 이미 연결된 송출 · 시청이 계속될 수 있음 | 종료 시 LiveKit 방을 삭제해 모든 연결을 강제로 끊음 ([DESIGN 5.3절](docs/DESIGN.md#53-종료와-송출-중단)) | 운영 주소 브라우저 E2E(`frontend/e2e/live.spec.ts`)에서 송출 → 시청 → 종료 확인(11-17, PROGRESS.md) |
| 방송자가 탭을 닫거나 웹훅이 유실되면 방송이 영원히 LIVE로 남음 | 30초 이탈 유예 + 1분마다 LIVE 방송을 LiveKit과 대조, 모든 종료 경로를 비관적 잠금 아래 `endLocked()` 하나로 ([DESIGN 5.4절](docs/DESIGN.md#54-비정상-종료-정리-탭-닫기--네트워크-끊김)) | `LiveReconcileTest` · `LiveKitWebhookControllerTest` |
| 같은 결제 승인 통지가 반복되면 후원이 두 번 적립될 수 있음 | 주문 행 `FOR UPDATE` 잠금 + `order_id` · `payment_key` 유니크 + 토스 `Idempotency-Key` ([DESIGN 7.1절](docs/DESIGN.md#71-도네이션-12-토스페이먼츠-테스트-모드-구현됨)) | `DonationControllerTest`: 같은 승인 반복 시 1회 적립 · 토스 1회 호출 |
| 후원 승인이 토스 응답(최대 35초)을 기다리는 동안 DB 행 잠금 · 커넥션을 붙잡음, 토스 승인 뒤 커밋 실패 시 적립 누락 | 잠금 · 표시 커밋 → 트랜잭션 밖 토스 호출 → 잠금 · 반영의 세 단계, 결과 모름은 `CONFIRMING` + 1분 주기 토스 조회 ([ADR 0007](docs/adr/0007-donation-confirm-outside-transaction.md)) | 대기 중 같은 행 `FOR UPDATE NOWAIT` 실패 → 성공, 동시 승인 토스 1회, 반영 실패 뒤 정리 작업으로 1회 적립 ([기록](docs/troubleshooting/donation-confirm-holds-row-lock.md)) |
| 운영에서 `JWT_SECRET`을 빠뜨려도 저장소에 공개된 기본값으로 떠서 토큰 위조 가능 | `COOKIE_SECURE=true` 또는 `prod` 프로필이면 기본값 · 짧은 키로 기동 거부 ([ADR 0006](docs/adr/0006-reject-default-jwt-secret-in-production.md)) | `JwtProviderSecretTest` 4개 ([기록](docs/troubleshooting/jwt-default-secret.md)) |
| 녹화 종료 웹훅을 놓치면 녹화가 영원히 `RECORDING`("만드는 중")으로 남음 | 10분마다 4시간(LiveKit 파일 녹화 한도 3시간 + 1시간, [ADR 0010](docs/adr/0010-recording-stale-after-from-egress-limits.md)) 넘은 `RECORDING` 녹화를 LiveKit Egress 상태 조회로 READY · FAILED 정리, 반영은 행 잠금 뒤 재확인 ([ADR 0008](docs/adr/0008-reconcile-stale-recordings-by-egress-lookup.md)) | `RecordingReconcileTest` 9개: 완료 → READY · 실패/없음 → FAILED · 진행 중 유지 · 동시 2회 실행 시 1회 반영 ([기록](docs/troubleshooting/recording-stuck-in-recording.md)) |
| 프론트 댓글 합치기 리듀서 등 순수 로직을 확인할 자동 테스트가 없음 | Vitest(노드 환경)로 리듀서 · 유틸 단위 테스트, CI에 `npm test` 추가 ([ADR 0009](docs/adr/0009-frontend-unit-tests-with-vitest.md)) | 41개 통과, 리듀서를 일부러 깨면 2개 실패 ([기록](docs/troubleshooting/frontend-no-unit-tests.md)) |
| 3시간 시간 한도로 끝난 녹화(`LIMIT_REACHED`)는 파일이 올라가도 실패 처리 | LiveKit 문서대로 파일 결과가 있으면 `READY` ([ADR 0010](docs/adr/0010-recording-stale-after-from-egress-limits.md)) | `RecordingReconcileTest` 3개 추가, 수정 전 2개 실패 ([기록](docs/troubleshooting/recording-limit-reached-and-stale-after.md)) |
| 방송 · 시청자 수, 후원 승인 실패를 운영 중에 볼 방법이 없음 | Actuator Prometheus 지표(`METRICS_TOKEN` Bearer로만 열림) + JSON(ECS) 구조화 로그 ([ADR 0011](docs/adr/0011-prometheus-metrics-and-structured-logs.md)) | `ObservabilityTest` 4개(수정 전 4개 실패), 로컬 LiveKit으로 띄운 서버에서 `live_broadcasts_live 1.0` · JSON 로그 확인 ([기록](docs/troubleshooting/no-runtime-metrics.md)) |
| 브라우저 E2E가 LiveKit 키 · 띄워 둔 서버가 필요해 CI에서 안 돎 | 로컬 LiveKit(`--dev`) · 백엔드 · 프론트 · Playwright 컨테이너 구성 + CI `e2e` 작업 ([ADR 0012](docs/adr/0012-e2e-in-ci-with-local-livekit.md)) | 로컬 Docker 4개 통과(31.4초), CI 4개 통과(14.5초) ([기록](docs/troubleshooting/e2e-not-in-ci.md)) |
| 서버를 2대로 늘리면 다른 서버의 시청자가 댓글과 종료를 못 받음 | 커밋 뒤 Redis Pub/Sub으로 전달하고, 놓쳤을 수 있으면 연결을 닫아 목록을 다시 받게 함 ([ADR 0014](docs/adr/0014-relay-comment-events-with-redis-pubsub.md)) | `MultiServerTest`: 앱 두 개를 띄워 작성, 수정, 삭제, 종료를 한 번씩만 수신 |
| 로그인 대입과 댓글 도배에 제한이 없음 | 로그인 실패(계정, IP)와 댓글(사용자)을 Redis에서 합쳐 세고 429 + `Retry-After` ([ADR 0013](docs/adr/0013-rate-limits-shared-in-redis.md)) | 서버 두 대에 동시 40번 로그인하면 10번만 확인, Redis가 멈춰도 서버별로 계속 제한(`RedisOutageTest`) |
| 자체 호스팅 compose로 띄우면 후원 503 · 녹화 꺼짐 | `docker-compose.prod.yml`에 `TOSS_*` · `R2_*` 선택 전달 | `docker compose config`로 전달 확인 ([기록](docs/troubleshooting/self-host-compose-missing-env.md)) |

## 주요 기능

| 영역 | 기능 |
|---|---|
| PC 방송 | 화면(탭 · 창 · 전체 화면) 공유 + 탭/시스템 소리 + 마이크 동시 송출(최대 1080p 60fps), 송출 중 화면 바꾸기 · 마이크 음소거, 마이크 음량 표시 |
| 모바일 방송 | 휴대폰 카메라 + 마이크 송출, 전면/후면 카메라 전환, 방송 중 화면 꺼짐 방지 |
| 시청 | 목록(방송 중 · 전체 · 종료, 송출 화면 썸네일 30초마다 갱신) → 상세에서 바로 재생, 로그인 불필요, 시청자 수 · 소리 켜기 · 전체 화면 |
| 방송 관리 | 등록 · 수정 · 삭제, 상태 `방송 전 → 방송 중 → 종료`, 종료 시 송출 연결 즉시 끊김, 새로고침해도 30초 안에 "방송 재개" |
| 인증 · 인가 | 회원가입 · 로그인 · 로그아웃(JWT HttpOnly 쿠키), 프로필 사진(내 방송 화면), 수정 · 삭제 · 송출 제어는 서버가 소유자 확인 |
| 댓글 (선택) | 방송별 실시간 댓글(SSE), 작성자만 수정, 작성자 · 방송자가 삭제 |
| 도네이션 (선택) | 방송 중인 다른 사람의 방송에 후원(1천~100만 원 · 메시지), 토스페이먼츠 **테스트 모드** 결제창, 방송별 후원 합계 · 최근 내역 |
| 녹화 · 다시보기 (선택) | 방송을 자동 녹화(LiveKit Egress → Cloudflare R2), 헤더의 **다시보기** 목록 · 재생, 종료된 방송 상세의 다시보기 버튼 |

## 테스트 계정

로그인 화면(`/login`)에서 아래 계정으로 로그인하세요. 운영 서버에 일반 회원가입으로 만들어 둔 계정입니다.

| 역할 | 이메일 | 비밀번호 | 용도 |
|---|---|---|---|
| 방송자 | `demo-streamer@example.com` | `jiing2026!` | 방송 만들기 · 송출 |
| 시청자 | `demo-viewer@example.com` | `jiing2026!` | 다른 사용자로 권한 거절 확인 · 댓글 |

회원가입(`/signup`)으로 새 계정을 만들어도 모든 기능을 쓸 수 있습니다.

## 기능 확인 방법

> 송출은 HTTPS(배포 주소) 또는 `localhost`에서만 됩니다(브라우저 보안 정책).

### 1. PC 방송 (PC Chrome · Edge)
1. 방송자 계정으로 로그인 → 첫 화면 **방송 시작하기**(또는 내 방송의 **방송 만들기**) → 제목 입력 후 저장
2. 방송 상세에서 **송출 화면** → 모드 **화면 공유**
3. **화면 선택** → 공유할 대상을 고릅니다
   - 탭 소리: **Chrome 탭**을 고르고 "탭 오디오도 공유"를 켭니다
   - 시스템 소리: Windows에서 **전체 화면**을 고르고 "시스템 오디오도 공유"를 켭니다
4. **마이크 켜기** → 음량 막대가 움직이는지 확인 → **방송 시작**
5. 방송 중: 마이크 음소거, **화면 바꾸기**, 오른쪽 댓글 패널, 제목 옆 시청자 수
6. **방송 종료** → 확인 → 방송자 · 시청자 모두 "방송이 종료되었습니다"

### 2. 모바일 방송 (iOS Safari · Android Chrome)
1. 휴대폰에서 서비스 주소 접속 → 방송자 로그인 → 방송 만들기
2. **송출 화면** → **카메라 켜기**(카메라 · 마이크 권한 허용) → 미리보기 확인
3. **방송 시작** → 방송 중 **전면/후면 전환**으로 카메라 바꾸기
4. **방송 종료**

휴대폰 브라우저는 화면 공유를 지원하지 않아 카메라 모드만 보입니다. PC에서도 **카메라** 모드를 고르면 웹캠으로 송출할 수 있습니다.

### 3. 시청 (다른 기기 · 비로그인)
1. 다른 기기(또는 시크릿 창)에서 서비스 주소 접속 — 로그인하지 않아도 됩니다
2. 첫 화면 **방송 중** 탭에서 방송 선택 → 영상 재생
3. 브라우저가 자동 재생을 막으면 **"눌러서 소리 켜기"** 를 누릅니다
4. 방송자가 종료하면 시청 화면도 바로 종료 화면으로 바뀝니다

### 4. 방송 상태 · 종료 처리
| 상황 | 결과 |
|---|---|
| 방송자가 **방송 종료** | 즉시 `종료`, LiveKit 방을 삭제해 모든 송출 · 시청 연결이 끊김 |
| 방송자가 새로고침 · 잠깐 끊김 | 30초 안에 **방송 재개**를 누르면 이어짐 |
| 방송자가 탭을 닫고 돌아오지 않음 | 30초 유예 뒤 서버가 자동 `종료` |
| 서버 재시작 · 웹훅 유실 | 1분마다 LIVE 방송을 LiveKit과 대조해 방송자가 없으면 `종료` |
| 종료된 방송 | 다시 시작할 수 없음(한 방송 = 한 번의 라이브), 댓글은 읽기 전용 |

### 5. 권한 (서버에서 검증)
| 동작 | 비로그인 | 다른 사용자 | 소유자 |
|---|---|---|---|
| 목록 · 상세 · 시청 | ✅ | ✅ | ✅ |
| 방송 등록 | ❌ 로그인 화면으로 | ✅ | ✅ |
| 수정 · 삭제 · 송출 시작/종료 | ❌ 401 | ❌ 403 | ✅ |
| 댓글 작성 | ❌ 로그인 링크 | ✅ | ✅ |

확인 예: `demo-streamer@example.com`로 방송을 만든 뒤 `demo-viewer@example.com`로 로그인해 그 방송의 `/broadcasts/{id}/edit` 또는 `/studio/{id}`에 들어가면 권한 없음 안내가 나오고, API는 403(`NOT_BROADCAST_OWNER`)을 돌려줍니다. 화면 버튼을 숨기는 것과 별개로 모든 판단은 서버가 합니다.

## 지원 환경

| 기능 | 지원 | 비고 |
|---|---|---|
| PC 화면 공유 | Chrome · Edge (최신) | 최대 1080p 60fps. Firefox · Safari는 화면은 되지만 소리 공유 미지원 |
| 탭 소리 | Chrome · Edge의 **탭** 공유 | |
| 시스템 소리 | **Windows** Chrome · Edge의 **전체 화면** 공유 | macOS는 OS 제약으로 시스템 소리 불가 → 탭 소리 사용 |
| 모바일 송출 | iOS Safari 15+ · Android Chrome | HTTPS 필수 |
| 시청 | 최신 데스크톱 · 모바일 브라우저 | 자동 재생이 막히면 "소리 켜기" 버튼 |

## 기술 스택과 고른 이유

| 영역 | 사용 기술 | 고른 이유 |
|---|---|---|
| Backend | Java 25, Spring Boot 4.1, Spring Security(JWT HttpOnly 쿠키), Spring Data JPA, PostgreSQL 18, Flyway, springdoc(Swagger) | 인증 · 인가 · 방송 상태 관리 · LiveKit 제어를 한 서버에 모음. HttpOnly 쿠키라 XSS로 토큰을 읽을 수 없음 |
| Frontend | Next.js 16 (App Router), React 19, TypeScript, Tailwind CSS 4 | `/api` rewrites로 백엔드와 같은 출처를 만들어 쿠키 인증 · CORS를 단순하게 유지 |
| Streaming | LiveKit (WebRTC SFU) — `livekit-client`, `@livekit/components-react`, `livekit-server` Java SDK | 미디어 서버를 직접 운영하지 않고 저지연 1:N 송출, 화면 공유 소리 · 모바일 브라우저 지원이 SDK에 있음. P2P는 시청자 수 한계, RTMP/HLS는 지연이 수 초 |
| 서버 간 공유 | Redis(Spring Data Redis, 선택) | 요청 제한 횟수와 댓글 이벤트를 여러 서버가 함께 씀. 없으면 서버 메모리로 동작 |
| Payment · Storage | 토스페이먼츠(테스트 모드), Cloudflare R2 | 선택 기능(도네이션 · 녹화). R2는 S3 호환이라 서명 주소로 비공개 재생 |
| Test | JUnit 5, Testcontainers(PostgreSQL, Redis), MockMvc 192개, Vitest(프론트 단위 41개), Playwright(E2E 4개, CI에서는 로컬 LiveKit 컨테이너) | 실제 PostgreSQL로 통합 테스트, LiveKit, 토스, R2는 가짜 구현으로 대체. 프론트 순수 로직은 브라우저 없이 Vitest로 |
| Infra | Heroku(컨테이너), Neon(PostgreSQL), LiveKit Cloud, GitHub Actions(CI) | HTTPS 자동(카메라 · 화면 공유는 보안 컨텍스트 필요), DB를 앱 밖에 두어 앱을 다시 만들어도 데이터 유지 |

자세한 비교는 [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) 1절과 [`docs/DESIGN.md`](docs/DESIGN.md) 8절을 참고하세요.

## 구조

```mermaid
flowchart LR
    B["방송자 브라우저"] -- "HTTPS (제어)" --> N["Next.js<br/>/api → rewrite"]
    V["시청자 브라우저"] -- HTTPS --> N
    N --> S["Spring Boot<br/>인증 · 인가 · 방송 상태"]
    S --> DB[("PostgreSQL")]
    S -- "방 생성 · 삭제" --> LK["LiveKit<br/>(WebRTC SFU)"]
    LK -- "웹훅(서명 검증)" --> S
    B == "WebRTC 송출<br/>(소유자 · LIVE 때만 토큰)" ==> LK
    LK == "WebRTC 수신<br/>(받기 전용 토큰)" ==> V
```

- **제어와 미디어를 분리**했습니다. 로그인 · 방송 CRUD · 송출 시작/종료처럼 권한 판단이 필요한 일은 모두 Spring을 거치고, 영상 · 음성은 브라우저와 LiveKit 사이로만 흐릅니다.
- **송출 권한 = 토큰.** Spring은 소유자이면서 방송이 LIVE일 때만 송출 토큰을 발급하고, 시청 토큰은 받기 전용입니다. 종료하면 LiveKit 방을 지워 연결을 강제로 끊습니다.
- 방송 상태 전이는 엔티티 한 곳(`Broadcast.start()` · `end()`)에만 있고, 상태 변경은 비관적 잠금으로 직렬화합니다. 종료 경로(소유자 · 웹훅 · 유예 만료 · 주기 점검)는 모두 `BroadcastLiveService.endLocked()` 하나를 지납니다.

자세한 설계 문서:
- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — 구성도, 요청 경로, 패키지 구조, 배포, 환경변수
- [`docs/DESIGN.md`](docs/DESIGN.md) — ERD, 상태 머신, 인가 표, API 목록, 시퀀스, 결정 이유, 알려진 한계
- [`docs/DEPLOY.md`](docs/DEPLOY.md) — 운영 배포 절차 · 배포 후 확인 · 되돌리기
- [`docs/REQUIREMENTS.md`](docs/REQUIREMENTS.md) — 공모전 요구사항 항목별 구현 상태
- [`SECURITY.md`](SECURITY.md) — 취약점 신고 방법 · 보안 설계 요약

API 명세는 [운영 Swagger](https://onair-live-api-daf462a2a9af.herokuapp.com/swagger-ui/index.html) 또는 로컬 백엔드 실행 후 `http://localhost:8080/swagger-ui/index.html`에서 볼 수 있습니다.

## 로컬 실행 방법

### 요구 사항
- JDK 25, Node.js 20 이상(배포 이미지는 24), Docker

### 1. 환경변수
```bash
cp .env.example .env    # 값 설명은 파일 안 주석 참고
```

| 변수 | 설명 | 로컬 기본값 |
|---|---|---|
| `DB_URL` · `DB_USERNAME` · `DB_PASSWORD` | PostgreSQL 접속 | `docker-compose.yml`과 같음 |
| `JWT_SECRET` | JWT 서명 키(32자 이상) | 직접 입력 |
| `COOKIE_SECURE` | HTTPS에서만 쿠키 전송 | 로컬 `false`, 운영 `true` |
| `CORS_ALLOWED_ORIGINS` | 허용할 프론트 주소 | `http://localhost:3000` |
| `LIVEKIT_URL` · `LIVEKIT_API_KEY` · `LIVEKIT_API_SECRET` | LiveKit 서버 | 아래 둘 중 하나 |
| `REDIS_URL` | 여러 서버가 함께 쓰는 요청 제한과 댓글 전달(선택) | 비어 있으면 서버 메모리로 동작(1대 기준) |
| `TRUSTED_PROXIES` | 백엔드 앞에서 `X-Forwarded-For`를 붙이는 프록시 수(ADR 0013) | `2`(Heroku 구성) |
| `TOSS_CLIENT_KEY` · `TOSS_SECRET_KEY` | 도네이션(토스페이먼츠 테스트 키, 선택) | 비어 있으면 후원 API가 503 |
| `R2_ACCOUNT_ID` · `R2_ACCESS_KEY_ID` · `R2_SECRET_ACCESS_KEY` · `R2_BUCKET` | 녹화 저장소(Cloudflare R2, 선택) | 비어 있으면 녹화 없이 방송만 |
| `METRICS_TOKEN` | 운영 지표 `/actuator/prometheus` 접근 Bearer 토큰(선택) | 비어 있으면 지표 주소 닫힘 |
| `LOGGING_STRUCTURED_FORMAT_CONSOLE` | `ecs` 등으로 두면 JSON 구조화 로그(선택) | 비어 있으면 기존 한 줄 로그 |
| `BACKEND_URL` | 프론트 `/api` 요청을 넘길 주소(빌드 시 읽음) | `http://localhost:8080` |

LiveKit은 둘 중 하나를 고릅니다.
- **로컬 LiveKit 서버(키 발급 불필요)**: `docker compose --profile livekit up -d` → `LIVEKIT_URL=ws://localhost:7880`, `LIVEKIT_API_KEY=devkey`, `LIVEKIT_API_SECRET=secret`
- **LiveKit Cloud**: https://cloud.livekit.io → Settings → Keys에서 발급(무료 플랜으로 충분)

### 2. 실행
```bash
docker compose up -d                       # PostgreSQL, Redis (+ --profile livekit 이면 로컬 LiveKit)

cd backend
set -a; . ../.env; set +a                  # 환경변수 불러오기
./gradlew bootRun                          # http://localhost:8080 (Flyway가 테이블 생성)

cd ../frontend
npm ci
npm run dev                                # http://localhost:3000
```

`localhost`는 HTTPS가 아니어도 화면 공유 · 카메라를 쓸 수 있어 PC 송출까지 로컬에서 확인할 수 있습니다. 휴대폰 실기기 송출은 HTTPS가 필요하므로 배포 주소를 사용하세요.

## 테스트 실행 방법

```bash
(cd backend && ./gradlew test)                 # 192개, Testcontainers가 PostgreSQL과 Redis를 띄움, Docker 실행 필요
(cd frontend && npm run lint && npm test && npm run build)   # npm test = Vitest 단위 테스트 41개
docker compose -f docker-compose.e2e.yml up --build --abort-on-container-exit --exit-code-from e2e   # 브라우저 E2E를 외부 서비스 없이(로컬 LiveKit) 한 번에, CI와 같은 명령
docker compose -f docker-compose.e2e.yml down -v
(cd frontend && E2E_BASE_URL=http://localhost:3000 npm run e2e)   # 이미 띄운 서버(운영 주소 등)에 대고 실행, frontend/e2e/README.md
```

백엔드 테스트는 비로그인 · 소유자 · 다른 사용자별 허용/거절, 상태 전이, 웹훅 서명 위조 · 중복, 방송자 이탈 유예, 주기 정리(LIVE 방송 · 결과 모르는 후원 · 멈춘 녹화), 댓글 권한 · SSE, 도네이션 승인 · 중복 적립 방지, 녹화 상태 · 재생 주소를 검증합니다. LiveKit · 토스 · R2 호출은 테스트용 가짜 구현(`FakeLiveKitRoomClient` · `FakeLiveKitRecorder` · `FakeTossPaymentsClient` · `FakeRecordingStorage`)으로 대체합니다. 프론트 단위 테스트(`frontend/src/lib/*.test.ts`, Vitest)는 댓글 합치기 리듀서와 시간 · 크기 · 이동 경로 유틸을 확인합니다. PR마다 GitHub Actions(`.github/workflows/ci.yml`)가 같은 검사를 실행합니다.

브라우저 E2E(`frontend/e2e`, Playwright)는 가짜 카메라 · 마이크로 실제 송출 → 비로그인 시청(영상 · 소리) → 댓글 실시간 수신 → 종료와, 비로그인 · 다른 사용자 권한 거절을 확인합니다. 운영 주소에서 4개 모두 통과했습니다(11-17). 12-05부터는 `docker-compose.e2e.yml`로 로컬 LiveKit(`--dev`)을 띄워 CI(`e2e` 작업)에서도 돌립니다(로컬 Docker 실행 4개 통과, 31.4초). 토스 · R2는 이 구성에서 꺼져 있고 E2E도 다루지 않습니다.

## 운영 배포
```bash
scripts/deploy-heroku.sh [api|web|all]     # Heroku (docker · heroku CLI 로그인 필요)
scripts/self-host.sh up                    # 대안: 한 대에서 DB까지 Docker Compose로 + HTTPS 공개
```
운영 설정 · 배포 후 확인 · 되돌리기는 [`docs/DEPLOY.md`](docs/DEPLOY.md)를 참고하세요.

## 외부 서비스 의존과 대안

| 서비스 | 역할 | 대체 방법 |
|---|---|---|
| LiveKit Cloud | 영상 · 음성 중계(SFU) | LiveKit 서버는 오픈소스(Apache-2.0)라 직접 운영할 수 있습니다. `docker-compose.yml`의 `livekit` 서비스와 같은 이미지를 UDP 포트가 열린 서버에 띄우고 `LIVEKIT_*` 값만 바꾸면 코드 변경 없이 옮겨집니다 |
| Heroku | 프론트 · 백엔드 실행 | `docker-compose.prod.yml` + `scripts/self-host.sh`로 Docker가 있는 어느 서버에서도 DB까지 한 번에 띄울 수 있습니다(11-16 송출 · 시청 검증, `docs/DEPLOY.md` 2절) |
| Neon | PostgreSQL | 표준 PostgreSQL이라 `DB_URL`만 바꾸면 어떤 PostgreSQL로도 옮길 수 있습니다(스키마는 Flyway가 생성) |

## 알려진 한계
- 서버를 2대 이상으로 늘리려면 `REDIS_URL`이 필요합니다. 운영은 아직 Redis 없이 서버 1대라 요청 제한을 서버 메모리로 셉니다(재시작하면 초기화).
- 방송자 이탈 유예 예약은 웹훅을 받은 서버의 메모리에 있습니다. 재시작으로 사라지면 1분 주기 점검이 정리합니다.
- 후원을 받은 방송은 후원 기록을 남기기 위해 삭제할 수 없습니다. 목록에서 숨기는 기능은 없습니다.
- 웹훅이 유실된 채 방송자가 짧게 나갔다 들어오기를 반복하면, 주기 점검은 두 번 확인한 시점에 모두 없었는지만 보고 종료할 수 있습니다.
- 로그인은 계정마다 15분에 10번, IP마다 100번 틀리면 막힙니다. 남이 일부러 틀려도 그 계정은 최대 15분 로그인할 수 없습니다. 회원가입에는 제한이 없습니다.
- API 주소로 직접 부르면 `X-Forwarded-For`를 꾸며 IP 기준 제한을 피할 수 있습니다. 계정 기준 제한은 그대로 걸립니다(ADR 0013).
- 로그아웃은 쿠키를 지웁니다. 무상태 JWT라 이미 복사해 둔 토큰은 만료(12시간)까지 유효합니다.
- 시청자 수는 3초 간격으로 갱신되어 몇 초 늦을 수 있습니다.
- 세로 카메라 영상은 16:9 플레이어 안에 좌우 여백을 두고 표시됩니다.
- 녹화는 LiveKit Cloud 무료 플랜 한도(월 60분) 안에서 동작합니다. 한도를 넘거나 R2 설정이 없으면 방송은 정상이고 다시보기만 만들어지지 않습니다.
- 도네이션은 토스페이먼츠 **테스트 모드**입니다(실제 결제 없음). 운영 서비스에는 테스트 키가 설정되어 있지만, 결제창에서 테스트 결제 → 승인 → 적립까지 전체 흐름은 아직 사람이 직접 확인하지 않았습니다(PROGRESS.md 11-20). 로컬에서 쓰려면 `TOSS_CLIENT_KEY` · `TOSS_SECRET_KEY`를 설정해야 합니다.
- 후원 승인 응답이 늦거나 끊기면 화면에 "결제 결과를 확인하고 있습니다"(504)가 뜨고, 승인된 결제는 1분 주기 정리 작업이 토스 조회로 반영합니다(최대 약 2분).
- 녹화 종료 웹훅을 놓친 녹화는 정리 작업이 4시간 뒤부터(10분 주기) LiveKit 조회로 끝냅니다. 그 사이에는 "녹화 영상을 만드는 중"으로 보입니다. LiveKit Cloud의 `ListEgress`가 끝난 녹화를 돌려주는지는 확인하지 못했습니다(문서는 "포함하지 않는다", 오픈소스 서버는 24시간 보관). 돌려주지 않으면 파일이 있어도 `FAILED`가 됩니다(ADR 0010).
- 프론트 단위 테스트는 순수 로직(리듀서 · 유틸)만 다룹니다. 화면 동작은 E2E 4개(권한 · 카메라 송출 → 시청 → 댓글 → 종료)로 확인하고, PC 화면 공유 · 후원 결제창 · 다시보기 재생은 E2E가 없습니다.
- 운영 지표의 방송 · 시청자 수는 1분 정리 주기에 갱신되어 최대 1분 늦습니다.
- 시연 영상 링크가 아직 없습니다(위 표의 TODO).

## 오픈소스 및 출처
- [LiveKit](https://github.com/livekit/livekit) (Apache-2.0) — 미디어 서버(LiveKit Cloud · 로컬 `livekit/livekit-server` 이미지)
- [livekit-client](https://github.com/livekit/client-sdk-js) · [@livekit/components-react](https://github.com/livekit/components-js) (Apache-2.0) — 브라우저 송출 · 시청
- [livekit-server-sdk-kotlin](https://github.com/livekit/server-sdk-kotlin) (Apache-2.0) — 백엔드 토큰 발급 · 방 관리 · 웹훅 검증
- [Pretendard](https://github.com/orioncactus/pretendard) (SIL OFL-1.1) — 글꼴, jsDelivr CDN으로 로드
- [Spring Boot](https://spring.io/projects/spring-boot) · [Next.js](https://nextjs.org) · [jjwt](https://github.com/jwtk/jjwt) · [springdoc-openapi](https://springdoc.org) · [Testcontainers](https://testcontainers.com) 등 각 라이브러리는 해당 라이선스를 따릅니다
- 개발에 AI 도구(Claude Code)를 활용했습니다

## 라이선스

[MIT](LICENSE)
