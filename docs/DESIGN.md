# 설계 — 지이잉(live-platform)

도메인 모델, 방송 상태, 권한, API, 주요 흐름과 결정 이유를 정리한다.
시스템 구성과 코드 구조는 [`ARCHITECTURE.md`](ARCHITECTURE.md)를 본다.

- 기준: 2026-12-04, 브랜치 `main`. 선택 기능(댓글 · 도네이션 #12 · 녹화 #13)은 모두 구현되어 `main`에 반영됐다

## 1. 데이터 모델

```mermaid
erDiagram
    users ||--o{ broadcasts : "소유"
    users ||--o{ comments : "작성"
    broadcasts ||--o{ comments : "포함 (ON DELETE CASCADE)"
    broadcasts ||--o{ donations : "후원 (남은 후원이 있으면 삭제 거절, V10)"
    users ||--o{ donations : "후원자"
    broadcasts ||--o{ recordings : "녹화 (ON DELETE CASCADE)"

    users {
        bigserial id PK
        varchar email UK "255"
        varchar password_hash "BCrypt"
        varchar nickname "30"
        timestamptz created_at
    }
    broadcasts {
        bigserial id PK
        bigint owner_id FK
        varchar title "100"
        varchar description "1000, 빈 값은 null"
        varchar status "CHECK READY|LIVE|ENDED"
        timestamptz started_at
        timestamptz ended_at
        timestamptz broadcaster_presence_changed_at "V11, 방송자가 마지막으로 드나든 시각"
        timestamptz created_at
        timestamptz updated_at
    }
    comments {
        bigserial id PK
        bigint broadcast_id FK
        bigint author_id FK
        varchar content "500"
        timestamptz created_at
        timestamptz updated_at
    }
    donations {
        bigserial id PK
        bigint broadcast_id FK
        bigint donor_id FK
        varchar order_id UK "64"
        integer amount "CHECK > 0"
        varchar message "100"
        varchar status "CHECK PENDING|CONFIRMING|DONE"
        varchar payment_key UK "200"
        timestamptz created_at
        timestamptz approved_at
        timestamptz confirm_requested_at "V9, CONFIRMING일 때만"
    }
    recordings {
        bigserial id PK
        bigint broadcast_id FK
        varchar egress_id UK "100, 시작 실패 시 null"
        varchar status "CHECK RECORDING|READY|FAILED"
        varchar object_key "300, R2 위치"
        bigint duration_ms
        bigint size_bytes
        varchar error_message "300"
        timestamptz created_at
        timestamptz ended_at
    }
```

썸네일(`broadcast_thumbnails`, V4 · V5)과 프로필 사진(`user_avatars`, V6) 테이블은 그림에서 뺐다. 도네이션 · 녹화 테이블은 V7 · V8.

인덱스: `broadcasts(status, created_at desc)` 목록 필터, `broadcasts(owner_id, created_at desc)` 내 방송, `comments(broadcast_id, id desc)` 댓글 커서.

LiveKit 쪽 이름은 DB에 저장하지 않고 규칙으로 만든다(`RoomNames`): 방 `broadcast-{id}`, 방송자 `broadcaster-{userId}`, 시청자 `viewer-{uuid}`.

## 2. 방송 상태 머신

```mermaid
stateDiagram-v2
    [*] --> READY : 방송 등록 (POST /broadcasts)
    READY --> LIVE : 소유자 start<br/>(LiveKit 방 생성 성공 후)
    LIVE --> ENDED : 소유자 end
    LIVE --> ENDED : 웹훅 room_finished
    LIVE --> ENDED : 방송자 이탈 후 30초 내 복귀 없음
    LIVE --> ENDED : 1분 주기 점검에서 방송자 없음
    READY --> [*] : 삭제
    ENDED --> [*] : 삭제
    note right of LIVE
        삭제 불가 (409)
        publisher-token 재발급 가능 (새로고침 · 재접속)
        viewer-token 발급 가능
        댓글 작성 가능
    end note
    note right of ENDED
        재시작 불가 (한 방송 = 한 번의 라이브)
        댓글 조회만 가능
    end note
```

- 전이 규칙은 엔티티 `Broadcast`에만 있다: `start()`(READY→LIVE), `end()`(LIVE→ENDED), `checkLive()`, `checkDeletable()`. 어긋나면 409(`BROADCAST_ALREADY_LIVE` · `BROADCAST_NOT_LIVE` · `BROADCAST_ENDED` · `BROADCAST_LIVE_CANNOT_DELETE`).
- 적립됐거나(DONE) 승인 결과를 확인하는 중(CONFIRMING)인 후원이 있는 방송은 삭제하지 않는다(409 `BROADCAST_HAS_DONATIONS`). 승인 전 주문만 있으면 주문과 함께 지운다. DB 외래 키도 CASCADE가 아니라 거절이다(V10).
- 상태 변경은 `findForUpdateById`(비관적 잠금)로 직렬화한다. 소유자 종료와 웹훅 종료가 동시에 와도 한 번만 ENDED가 된다. 정보 수정 · 삭제도 같은 행 잠금을 잡아 시작 · 종료와 겹쳐도 변경이 사라지지 않는다(#46).
- 종료는 모두 `BroadcastLiveService.endLocked()` 한 곳을 지나며 `BroadcastEndedEvent`를 발행한다. 종료 경로가 몇 개든 후처리(댓글 SSE `ended`)는 한 곳에서 걸린다.
- 종료 API는 멱등이다. 이미 ENDED면 200을 그대로 돌려준다.

## 3. 인증 · 인가

### 3.1 인증

- 로그인 성공 시 JWT를 **HttpOnly 쿠키 `access_token`** 으로 내린다(SameSite=Lax, 운영 Secure). `Authorization: Bearer`도 허용한다(Swagger · 테스트용).
- 비밀번호는 BCrypt. 로그아웃은 쿠키를 `Max-Age=0`으로 지운다(무상태, 서버 세션 없음).
- 심사용 테스트 계정은 별도 기능 없이 운영 서버에 일반 회원가입으로 만들어 두었다(`demo-streamer@example.com` · `demo-viewer@example.com`, README에 공개). 처음에는 비밀번호 없이 로그인하는 테스트 로그인 API와 시작 시 계정 자동 생성이 있었으나, 인증을 우회하는 경로를 운영에 두지 않으려고 11-17에 없앴다.
- 프론트: `proxy.ts`가 쿠키 유무만 보고 보호 경로를 `/login?next=`로 보낸다(빠른 1차 차단). 실제 판단은 서버가 한다. `safeNext`로 오픈 리다이렉트를 막는다.

### 3.2 인가 규칙 (서버에서 검증)

| 동작 | 비로그인 | 로그인(다른 사용자) | 방송 소유자 |
|---|---|---|---|
| 방송 목록 · 상세 조회 | ✅ | ✅ | ✅ |
| 시청 토큰 발급 (LIVE만) | ✅ | ✅ | ✅ |
| 방송 등록 | ❌ 401 | ✅ | ✅ |
| 방송 수정 · 삭제 | ❌ 401 | ❌ 403 | ✅ |
| 송출 시작 · 재접속 토큰 · 종료 | ❌ 401 | ❌ 403 | ✅ |
| 댓글 목록 · SSE 구독 | ✅ | ✅ | ✅ |
| 댓글 작성 (LIVE만) | ❌ 401 | ✅ | ✅ |
| 댓글 수정 | ❌ 401 | 작성자만 | 작성자만 |
| 댓글 삭제 | ❌ 401 | 작성자만 | 작성자 또는 방송 소유자 |

- 1차: `SecurityConfig` — 공개 경로는 인증 POST 4개, `GET /api/broadcasts/**`, `POST …/viewer-token`, 웹훅, health, Swagger. 나머지는 인증 필요.
- 2차: 서비스 계층 — 소유자 확인은 `BroadcastService.findOwned(userId, id)` 한 곳으로 모았다(없으면 404, 남의 것이면 403 `NOT_BROADCAST_OWNER`).
- 3차: LiveKit 토큰 권한 — 송출 토큰은 소유자에게 LIVE일 때만 발급되고, 시청 토큰은 `canPublish=false` · `hidden`이다. 시청자가 토큰을 조작해 송출할 수 없다.
- 각 행은 `BroadcastControllerTest` · `BroadcastLiveControllerTest` · `CommentControllerTest`에서 비로그인/소유자/타인 별로 검증한다.

### 3.3 오류 형식

모든 오류는 `{ "code": "BROADCAST_NOT_FOUND", "message": "…" }`. `ErrorCode` enum이 HTTP 상태와 메시지를 가진다. 프론트는 `ApiError{status, code, message}`로 받아 코드별로 안내한다. 지원하지 않는 메서드 · Content-Type은 500이 아니라 405 · 415(`UNSUPPORTED_REQUEST`)로 응답한다(#46).

## 4. API

| 메서드 · 경로 | 권한 | 설명 |
|---|---|---|
| `POST /api/auth/signup` · `login` · `logout` | 공개 | 쿠키 발급 · 삭제 |
| 위 `login` | 공개 | 계정이나 IP의 실패가 한도를 넘으면 429 `TOO_MANY_LOGIN_ATTEMPTS` + `Retry-After` |
| `GET /api/auth/me` | 로그인 | 내 정보 |
| `POST /api/broadcasts` | 로그인 | 등록 → 201 + Location, 상태 READY |
| `GET /api/broadcasts?status=&ownerId=&page=&size=` | 공개 | 최신순, size ≤ 50, `PageResponse` |
| `GET /api/broadcasts/{id}` | 공개 | 상세 |
| `PATCH` · `DELETE /api/broadcasts/{id}` | 소유자 | 수정 · 삭제(LIVE이거나 후원을 받은 방송은 삭제 409) |
| `POST /api/broadcasts/{id}/start` | 소유자 | READY→LIVE, 방 생성, 송출 토큰 |
| `POST /api/broadcasts/{id}/publisher-token` | 소유자 | LIVE 재접속용 송출 토큰 |
| `POST /api/broadcasts/{id}/end` | 소유자 | LIVE→ENDED, 방 삭제(멱등) |
| `POST /api/broadcasts/{id}/viewer-token` | 공개 | LIVE만, 받기 전용 토큰 |
| `POST /api/livekit/webhook` | LiveKit 서명 | room_finished · participant_left · egress_ended(녹화 완료) |
| `GET /api/broadcasts/{id}/comments?before=&size=` | 공개 | 최신순 커서 `{items, hasNext, nextBefore}` |
| `GET /api/broadcasts/{id}/comments/stream` | 공개 | SSE: `comment`, `comment-updated`, `comment-deleted`, `ended`. IP당 연결이 너무 많으면 429 `TOO_MANY_STREAMS` |
| `PUT /api/broadcasts/{id}/thumbnail` | 소유자 · 방송 중 | 송출 화면 JPEG(300KB 이하). 스튜디오가 30초마다 올리고 방송마다 마지막 1장만 둔다 |
| `GET /api/broadcasts/{id}/thumbnail` | 공개 | 목록 카드 썸네일(`image/jpeg`). 없으면 404, 카드는 방송자 아바타로 대신한다 |
| `PUT /api/users/me/avatar` | 본인 | 프로필 이미지 JPEG(200KB 이하). 화면이 가운데 기준 256px 정사각형으로 줄여 보낸다 |
| `DELETE /api/users/me/avatar` | 본인 | 프로필 이미지 삭제 |
| `GET /api/users/{id}/avatar` | 공개 | 프로필 이미지(`image/jpeg`). 사용자 · 방송 소유자 응답의 `avatarUpdatedAt`을 버전으로 붙여 부른다 |
| `POST /api/broadcasts/{id}/comments` | 로그인 | LIVE만. 너무 잦으면 429 `TOO_MANY_COMMENTS` + `Retry-After` |
| `PATCH` · `DELETE /api/broadcasts/{id}/comments/{cid}` | 작성자(삭제는 + 방송 소유자) | |
| `POST /api/broadcasts/{id}/donations/orders` | 로그인 · 남의 LIVE 방송 | 후원 주문(1천~100만 원) → orderId · clientKey (7.1절) |
| `POST /api/donations/confirm` | 주문자 | 토스 승인 · 금액 대조 후 적립(같은 승인 반복 시 1회만) |
| `GET /api/broadcasts/{id}/donations` | 공개 | 후원 합계 · 건수 · 최근 내역 |
| `GET /api/recordings` | 공개 | READY 녹화 최신순 (7.2절) |
| `GET /api/recordings/{id}` | 공개 | 녹화 상세, READY면 서명된 `playbackUrl` |
| `GET /api/broadcasts/{id}/recordings` | 공개 | 방송별 녹화 |

라이브 응답 `LiveAccessResponse{serverUrl, roomName, identity, token, broadcast}`. 상세 명세는 실행 후 Swagger(`/swagger-ui/index.html`).

## 5. 주요 흐름

### 5.1 송출 시작 (PC)

```mermaid
sequenceDiagram
    actor S as 방송자 브라우저
    participant N as Next.js /studio/:id
    participant A as Spring
    participant D as PostgreSQL
    participant L as LiveKit Cloud

    S->>N: 스튜디오 진입 (RequireAuth, 소유자 확인)
    S->>S: getDisplayMedia(화면 + 탭/시스템 소리) · getUserMedia(마이크)
    S->>S: 미리보기
    S->>A: POST /broadcasts/{id}/start
    A->>D: SELECT … FOR UPDATE, READY 확인
    A->>L: CreateRoom(broadcast-{id}, emptyTimeout 2m, departureTimeout 1m)
    alt LiveKit 실패
        A-->>S: 502 LIVEKIT_UNAVAILABLE (READY 유지)
    else 성공
        A->>D: status=LIVE, started_at
        A-->>S: serverUrl · token(canPublish, 화면 · 화면 소리 · 마이크 · 카메라)
        S->>L: Room.connect(token)
        S->>L: publish ScreenShare · ScreenShareAudio · Microphone 트랙
    end
```

- 외부 호출(LiveKit)은 DB 트랜잭션 밖에서 한다. 방 생성이 성공해야만 LIVE가 되므로 "LIVE인데 방이 없는" 상태가 생기지 않는다.
- 화면 소리와 마이크는 **믹싱하지 않고 별도 트랙**으로 보낸다. 시청자 쪽 `RoomAudioRenderer`가 두 트랙을 함께 재생한다. 브라우저 오디오 그래프를 다루지 않아도 되고, 마이크 음소거가 화면 소리에 영향을 주지 않는다.
- 탭 소리는 Chrome · Edge 탭 공유에서, 시스템 소리는 Windows Chrome · Edge 화면 전체 공유에서만 브라우저가 제공한다(macOS 시스템 소리 불가). README 지원 환경에 명시한다.
- 새로고침 · 일시 이탈: LIVE면 스튜디오가 "방송 재개"를 보여 주고 `publisher-token`으로 다시 연결한다.

### 5.2 시청

```mermaid
sequenceDiagram
    actor V as 시청자 (비로그인 가능)
    participant A as Spring
    participant L as LiveKit Cloud

    V->>A: GET /broadcasts/{id}
    alt READY
        V->>V: "방송 전" 화면, 10초마다 다시 조회
    else ENDED
        V->>V: "방송이 종료되었습니다"
    else LIVE
        V->>A: POST /broadcasts/{id}/viewer-token
        A-->>V: token(subscribe only, hidden)
        V->>L: LiveKitRoom 연결
        L-->>V: 화면(또는 카메라) 영상 + 오디오 트랙
        V->>V: 화면 우선 표시, "눌러서 소리 켜기"(자동재생 정책)
    end
```

### 5.3 종료와 송출 중단

```mermaid
sequenceDiagram
    actor S as 방송자
    participant A as Spring
    participant D as PostgreSQL
    participant L as LiveKit Cloud
    actor V as 시청자

    S->>A: POST /broadcasts/{id}/end
    A->>D: FOR UPDATE, LIVE→ENDED, ended_at (endLocked)
    A->>A: BroadcastEndedEvent → 댓글 SSE "ended"
    A-->>S: 200
    A->>L: DeleteRoom(broadcast-{id}) (실패해도 ENDED 유지, 404 무시)
    L-->>S: Disconnected(ROOM_DELETED) → 캡처 정리
    L-->>V: Disconnected(ROOM_DELETED) → 종료 화면
```

방 삭제가 곧 **송출 강제 중단**이다. 방송자가 다시 붙으려 해도 `publisher-token`이 ENDED에서 409이므로 재송출할 수 없다.

### 5.4 비정상 종료 정리 (탭 닫기 · 네트워크 끊김)

```mermaid
sequenceDiagram
    participant L as LiveKit Cloud
    participant A as Spring (웹훅)
    participant D as PostgreSQL

    L->>A: participant_left (broadcaster-{userId}) + 서명 JWT
    A->>A: 서명 · 본문 SHA-256 검증 (실패 401)
    A->>A: 30초 뒤 확인 예약 (broadcaster-grace)
    Note over A: 그 사이 새로고침 후 재접속하면 유지
    A->>L: hasParticipant(broadcast-{id}, broadcaster-{userId})
    alt 방송자 없음
        A->>D: LIVE→ENDED (endLocked)
        A->>L: DeleteRoom
    end
    L->>A: room_finished (모두 나감 · 아무도 안 들어옴)
    A->>D: LIVE면 ENDED
```

- 유예 예약은 메모리 스케줄러라 서버가 재시작되면 사라진다. 이 경우 LiveKit의 `emptyTimeout`(2분) · `departureTimeout`(1분)으로 방이 닫히며 오는 `room_finished`와, 1분마다 LIVE 방송을 LiveKit 참가자와 대조하는 `LiveReconcileScheduler`(#34)가 안전망이다. 웹훅이 유실돼도 방송자가 없으면 유예 뒤 ENDED가 된다.
- 유예는 마지막으로 나간 때부터 센다. 방송자가 나가거나(`participant_left`) 들어올 때(`participant_joined`) 시각을 `broadcaster_presence_changed_at`에 남기고, 유예가 끝났을 때 그 뒤에 드나든 기록이 있으면 끝내지 않는다. 그래서 돌아왔다가 다시 나가도 앞선 예약이 방송을 일찍 끝내지 않는다. 웹훅을 받는 서버가 매번 달라도 되게 DB에 둔다.
- 웹훅은 중복 · 순서 뒤바뀜에도 안전하다(상태 전이가 LIVE일 때만 일어남).

### 5.5 댓글 실시간 전송

- 작성 시 방송 행을 `FOR SHARE`로 잠가, 종료 커밋 뒤에 댓글이 생기지 않게 한다.
- 이벤트는 `@TransactionalEventListener(AFTER_COMMIT)`로 커밋된 것만 SSE로 보낸다. 구독 목록은 연결을 가진 서버의 메모리(`CommentStreams`), 30분 타임아웃, 20초 `:ping`, `retry: 3000`, `X-Accel-Buffering: no`.
- 다른 서버의 시청자에게는 `BroadcastRelay`가 Redis Pub/Sub(`broadcast:{id}`)으로 전달한다. 자기가 발행한 메시지는 버려 한 번만 간다. 구독이 끊겼다 붙거나 발행에 실패했으면 시청자 연결을 닫아 목록을 다시 받게 한다([ADR 0014](adr/0014-relay-comment-events-with-redis-pubsub.md)).
- 작성은 사용자마다 30초에 10번, 스트림은 IP마다 동시에 100개까지. 넘으면 429([ADR 0013](adr/0013-rate-limits-shared-in-redis.md)).
- 종료 시 `ended` 이벤트를 보내고 스트림을 닫는다. 이미 종료된 방송을 구독하면 즉시 `ended`.
- 프론트(`components/comment/`, `lib/comments.ts`): 상태는 **id를 키로 한 리듀서**(`first-page` · `older-page` · `upsert` · `edited` · `remove`). 내 POST 응답과 SSE로 돌아온 같은 댓글이 id로 합쳐져 한 번만 보인다. 표시는 id 오름차순(채팅 순서), 위쪽 "이전 댓글 더 보기"는 `before` 커서.
- SSE는 LIVE일 때만 연결. 서버 오류로 끊겨도 자동으로 다시 연결한다(#46). 다시 붙으면 첫 페이지를 다시 받아 그 범위는 서버 스냅샷으로 교체(놓친 삭제 반영), 그보다 새 항목은 유지. `ended` 이벤트 → 연결 닫고 상세를 다시 불러 종료 화면으로.
- Next.js 기본 gzip 압축이 `text/event-stream`을 모아 두어 실시간 수신이 멈추므로 `next.config.ts`에 `compress: false`(압축은 앞단 프록시 · 호스팅이 맡음). E2E에서 rewrite 경유 수신 지연 약 250ms 확인.

## 6. 송출 스튜디오 클라이언트 설계

`useBroadcastSession`의 상태:

```mermaid
stateDiagram-v2
    [*] --> setup
    setup --> connecting : 방송 시작(start) / 방송 재개(publisher-token)
    connecting --> live : Room 연결 · 트랙 퍼블리시 성공
    connecting --> setup : 실패 (안내 문구)
    live --> ending : 종료 확인
    ending --> ended : end API 성공
    live --> ended : ROOM_DELETED · BROADCAST_ENDED
    live --> setup : 그 밖의 끊김 (재개 버튼)
```

- 캡처(`media.ts`): `Capture{screen, screenAudio, mic, micMuted}`. 화면 선택 취소는 null, 마이크 실패도 null(화면만으로 송출 가능).
- 브라우저의 "공유 중지"를 누르면 방 연결은 유지하고 화면만 다시 고르게 한다.
- 화면을 떠나거나 `<Activity>`로 숨겨지면 연결 · 캡처를 모두 정리한다(숨은 탭에서 화면을 계속 캡처하지 않기 위해). 종료 API는 부르지 않으므로 30초 안에 돌아오면 재개, 아니면 서버 유예로 자동 종료.
- 늦게 도착한 비동기 결과는 epoch 카운터로 버린다. 마이크 버튼을 연달아 눌러도 요청은 한 번만 처리한다(#46).
- 방송 중 앱 안 링크로 스튜디오를 떠나려 하면 확인 창을 띄운다(#46).

### 6.1 모바일 송출 (#8)

- 송출 방식 `StudioMode = "screen" | "camera"`, 캡처는 `Capture{ video?: VideoCapture, mic?, micMuted }`이고 `VideoCapture`는 `{kind:"screen", track, audio?}` 또는 `{kind:"camera", track, facing}`이다.
- 휴대폰(`getDisplayMedia` 없음)은 카메라만. PC는 기본 화면 공유이고 setup 단계에서 "화면 공유 | 카메라"로 웹캠을 고를 수 있다. 둘 다 없으면(HTTPS 아님 등) HTTPS · 지원 브라우저 안내.
- 카메라는 `createLocalVideoTrack({facingMode, 1280×1280 · 30fps})`, 마이크는 카메라를 켤 때 함께 요청한다. 가로세로를 같게 요청해 세로로 든 휴대폰 영상이 16:9로 잘리지 않는다(PR #44). 미리보기는 전면 카메라일 때만 CSS로 거울 반전(송출 트랙은 그대로).
- 전면/후면 전환은 `restartTrack({facingMode})` — 같은 퍼블리케이션을 유지해 방송 중에도 시청자 연결이 끊기지 않는다. 버튼은 휴대폰에서만 보인다.
- 방송 중 카메라가 끊기면(앱 전환 등) LiveKit SDK가 같은 트랙으로 다시 잡고, 실패하면 음소거한다(`LocalParticipant.handleTrackEnded`). 우리 코드는 방송 전(setup)에만 미리보기를 비운다.
- 연결 · 방송 · 종료 중에는 Screen Wake Lock으로 화면 꺼짐을 막고, 탭이 다시 보이면 다시 요청한다(`useWakeLock`).
- 서버 변경 없음 — 송출 토큰에 camera · microphone 권한이 있고, 시청 화면은 ScreenShare 다음으로 Camera 트랙을 고른다.

### 6.2 방송자 · 시청자 화면 보조 정보 (#28)

- **시청자 수**: 시청자는 hidden 참가자라 참가자 목록에는 안 보이지만, LiveKit이 보내는 방 정보 `room.numParticipants`에는 포함된다(로컬 LiveKit으로 방송자 1 + 시청자 2 → 3 확인). 시청자 수 = `numParticipants - 1`(방송자). 바뀔 때 이벤트가 없어 3초마다 읽는다(`useViewerCount`). 서버 변경 없음.
- **스튜디오 댓글**: 상세 화면과 같은 `CommentPanel`을 스튜디오 오른쪽(좁은 화면은 아래)에 둔다. 방송자는 방송 중 댓글을 보고 남의 댓글을 삭제할 수 있다. 방송 종료는 스튜디오가 룸 연결로 먼저 알기 때문에 패널의 종료 알림은 쓰지 않는다.
- **마이크 음량 막대**: 마이크 트랙을 WebAudio `AnalyserNode`에 연결해 매 프레임 최댓값을 막대 길이로 그린다. 리렌더를 피하려고 state 대신 요소의 transform을 직접 바꾼다.
- **글꼴 · 줄바꿈**: Pretendard(OFL-1.1) 가변 글꼴을 jsDelivr의 동적 서브셋 CSS로 불러온다(쓴 글자 구간만 받음). 본문은 `word-break: keep-all`로 어절 단위로 줄을 바꾼다.

### 6.3 송출 화질 (PR #44)

- LiveKit 기본값(화면 공유 15fps, 카메라 낮은 층 20fps)은 끊겨 보여 `PUBLISH_OPTIONS`(`media.ts`)로 올렸다.
- 화면 공유: 최대 1920×1080 · 60fps, 6Mbps, 보조 층 720p 30fps.
- 카메라: 휴대폰에서 60fps가 불안정해 30fps, 최상위 층 2.5Mbps, 보조 층(180p · 360p)도 30fps.
- 시청: `adaptiveStream: { pixelDensity: "screen" }`로 화면 해상도에 맞는 층을 받는다(`LivePlayer`).

## 7. 선택 기능 설계

### 7.1 도네이션 (#12, 토스페이먼츠 테스트 모드, 구현됨)

```mermaid
sequenceDiagram
    actor U as 후원자 (로그인)
    participant A as Spring
    participant T as 토스페이먼츠
    participant D as PostgreSQL

    U->>A: POST /broadcasts/{id}/donations/orders {amount, message}
    A->>D: donation_orders(orderId, broadcastId, amount, PENDING)
    A-->>U: orderId · amount · 클라이언트 키
    U->>T: 결제창 (테스트 카드)
    T-->>U: successUrl?paymentKey&orderId&amount
    U->>A: POST /donations/confirm {paymentKey, orderId, amount}
    A->>D: 주문 조회, 금액 · 대상 · 상태 대조
    A->>T: 결제 승인 API (서버 시크릿 키)
    A->>D: donations INSERT (payment_key UNIQUE), 주문 DONE
    A-->>U: 후원 완료
```

- 금액 · 대상은 **서버에 저장한 주문**과 대조한다(클라이언트 값 불신).
- 같은 승인 통지가 반복돼도 `payment_key` · `order_id` 유니크 제약과 주문 상태 확인으로 한 번만 적립한다.
- 방송별 후원 내역 · 합계 조회 API, 상세 화면에 합계 표시.
- 구현: 주문 · 결과를 `donations` 한 테이블(V7, `status` PENDING → CONFIRMING → DONE, V9에서 CONFIRMING 추가)에 둔다. 주문은 로그인 · 방송 중 · 자기 방송 아님 · 1천~100만 원. 승인은 세 단계다: ① 주문 행을 `FOR UPDATE`로 잠그고 확인한 뒤 CONFIRMING(+`confirm_requested_at`)으로 표시하고 바로 커밋 ② 트랜잭션 밖에서 토스 승인 호출 ③ 다시 잠그고 결과 반영(DONE, 거절 · 응답 불일치면 PENDING으로 되돌림). 토스 호출(최대 35초)이 DB 커넥션 · 행 잠금을 붙잡지 않는다. 이미 DONE이면 같은 `paymentKey`는 그대로 성공(토스 재호출 없음) · 다른 키는 409. 승인 중(1분 안)에 같은 요청이 다시 오면 토스를 또 부르지 않고 504 `PAYMENT_PENDING`. 토스 승인 요청에 `Idempotency-Key: orderId`.
- 결과를 모를 때(시간 초과 · 연결 끊김 · 서버 재시작 · 토스 5xx · 409 멱등 요청 처리 중 · 429): CONFIRMING으로 남기고 504 `PAYMENT_PENDING`. `DonationReconcileScheduler`(`app.toss.reconcile-interval`, 기본 1분)가 1분 넘게 CONFIRMING인 주문을 `GET /v1/payments/orders/{orderId}`로 조회해 DONE이면 적립, 결제 없음 · CANCELED · ABORTED · EXPIRED면 PENDING으로 되돌리고, 진행 중이거나 조회 실패면 다음 주기에 다시 본다. API: `POST /api/broadcasts/{id}/donations/orders` · `POST /api/donations/confirm` · `GET /api/broadcasts/{id}/donations`(공개). 결제창 복귀 화면 `/donations/success` · `/donations/fail`

### 7.2 녹화 · 다시보기 (#13, 구현됨)

```mermaid
sequenceDiagram
    participant A as Spring
    participant L as LiveKit Cloud (Egress)
    participant R as Cloudflare R2 (비공개 버킷)
    participant D as PostgreSQL
    actor V as 시청자

    A->>A: start() 커밋 → BroadcastStartedEvent
    A->>L: StartRoomCompositeEgress(방, MP4 720p, R2 업로드 설정)
    A->>D: recordings(egress_id, RECORDING, object_key)
    Note over L: 방송 내내 방 화면 · 소리를 녹화
    A->>L: 종료 시 DeleteRoom → 녹화도 끝남
    L->>R: MP4 업로드
    L-->>A: 웹훅 egress_ended(파일 · 길이 · 크기)
    A->>D: READY(길이 · 크기) 또는 FAILED
    V->>A: GET /api/recordings/{id}
    A-->>V: 서명된 R2 주소(2시간)
    V->>R: <video> 재생
```

- 녹화 시작은 방송 시작이 **커밋된 뒤** 별도 스레드에서 한다(시작 응답을 늦추지 않음). 녹화는 부가 기능이라 시작에 실패해도 방송은 그대로 두고 녹화만 `FAILED`로 남긴다. R2 설정이 없으면 녹화를 시도하지 않는다.
- 녹화 종료는 따로 부르지 않는다. 모든 종료 경로가 LiveKit 방을 닫으므로(소유자 종료 · 유예 만료 · 주기 정리) 방이 닫히면 Egress가 스스로 끝나고 `egress_ended`를 보낸다.
- `recordings(broadcast_id, egress_id UNIQUE, status, object_key, duration_ms, size_bytes, error_message, created_at, ended_at)`(V8). `egress_ended`는 `egress_id`로 행을 잠그고 처리하며, 같은 알림이 반복돼도 결과가 같다.
- 버킷은 **비공개**다. 상세 API가 요청마다 AWS SigV4 쿼리 서명으로 2시간짜리 GET 주소를 만든다(`R2RecordingStorage`, AWS SDK 없이 표준 라이브러리로 계산, 실제 R2로 확인).
- API(모두 공개): `GET /api/recordings`(READY만 최신순), `GET /api/recordings/{id}`(READY면 `playbackUrl`), `GET /api/broadcasts/{id}/recordings`. 화면: `/recordings` 목록, `/recordings/[id]` 재생, 종료된 방송 상세의 "다시보기" 버튼, 헤더 메뉴.
- 멈춘 녹화 정리([ADR 0008](adr/0008-reconcile-stale-recordings-by-egress-lookup.md)): 웹훅을 놓치면 행이 `RECORDING`에 남으므로 `RecordingReconcileScheduler`가 10분(`app.recording.reconcile-interval`)마다 시작한 지 4시간(`app.recording.stale-after`, [ADR 0010](adr/0010-recording-stale-after-from-egress-limits.md): LiveKit Cloud 파일 녹화 시간 한도 3시간 + 여유 1시간) 넘은 `RECORDING` 행을 최대 50건 골라 LiveKit `ListEgress`로 상태를 조회한다. 끝났으면 웹훅과 같은 규칙으로 READY · FAILED, LiveKit에 없으면 FAILED, 진행 중이면 그대로. 조회는 트랜잭션 밖, 반영은 행 잠금 뒤 여전히 `RECORDING`일 때만 해서 서버 여러 대 · 웹훅과 겹쳐도 한 번만 바뀐다. 조회 실패 시 그 실행은 접는다.
- 한도: LiveKit Cloud 무료 플랜은 녹화가 월 60분이고, 파일 녹화 한 건은 최대 3시간이다. 시간 한도에 닿아 `EGRESS_LIMIT_REACHED`로 끝나도 LiveKit 문서상 녹화 데이터는 R2에 올라가므로, 파일 결과가 있으면 `READY`, 없으면 `FAILED`다(ADR 0010).

## 8. 주요 결정과 이유

| 결정 | 이유 | 대안 |
|---|---|---|
| LiveKit Cloud (SFU) 사용 | 미디어 서버 운영 없이 저지연 1:N, 화면 공유 오디오 · 모바일 브라우저 지원이 SDK에 있다 | 직접 WebRTC(P2P는 시청자 수 한계), RTMP/HLS(지연 수 초, 브라우저 송출 어려움) |
| 제어는 Spring, 미디어는 LiveKit | 권한 판단을 한 서버에 모으고 미디어 부하는 SFU에 맡긴다 | — |
| 방 생성은 시작 시점, 방 삭제로 송출 중단 | 송출 권한이 "LIVE 상태"와 항상 일치. 종료 즉시 모든 연결이 끊긴다 | 토큰 만료만으로 차단(즉시 끊기지 않음) |
| JWT를 HttpOnly 쿠키로 | XSS로 토큰을 읽을 수 없고, 같은 출처 rewrites와 함께 쓰면 CORS · CSRF 처리가 단순 | localStorage + Bearer |
| 화면 소리 · 마이크 별도 트랙 | 믹싱 코드 없이 두 소리를 동시에 전달, 개별 음소거 가능 | WebAudio 믹싱 후 단일 트랙 |
| 한 방송 = 한 번의 라이브 (ENDED 재시작 불가) | 상태 단순화, 녹화 · 후원 · 댓글이 한 회차에 묶인다 | 재시작 허용 |
| 방송자 이탈 30초 유예 | 새로고침 · 순간 끊김에 방송이 끝나지 않게 | 즉시 종료 |
| 패키지를 도메인별로 | 기능 단위로 읽고 테스트하기 쉽다. 외부 시스템은 `livekit/` 경계에 격리 | 계층별 패키지 |

## 9. 알려진 한계

- 여러 대로 늘리려면 `REDIS_URL`이 필요하다. 비어 있으면 댓글 전달과 요청 제한이 서버 안에서만 동작한다. 유예 예약은 메모리에 있고, 사라지면 1분 주기 정리가 마무리한다.
- `start` 요청 중 화면을 떠나면 서버는 LIVE인데 방송자가 없을 수 있다 → `emptyTimeout`(2분) 뒤 `room_finished`로 ENDED.
- 회원가입에는 요청 횟수 제한이 없다. API 주소로 직접 부르면 IP 기준 제한을 피할 수 있다(ADR 0013).
- 로그아웃은 쿠키만 지운다. 무상태 JWT라 이미 복사된 토큰은 만료(12시간)까지 유효하다.
- 시스템 소리는 브라우저 · OS 제약(Windows Chrome/Edge만)을 따른다.
- 세로 카메라 영상은 16:9 플레이어 안에 좌우 여백을 두고 표시된다.
- 도네이션은 토스페이먼츠 **테스트 모드**다(실제 결제 없음). 운영에서 결제창 → 승인 → 적립 전체 흐름은 아직 사람이 직접 확인하지 않았다(PROGRESS.md 11-20).
- 녹화는 LiveKit Cloud 무료 플랜 한도(월 60분) 안에서만 동작한다. 넘거나 R2 설정이 없으면 방송은 정상이고 녹화만 남지 않는다.
- 녹화 종료 웹훅이 유실되거나 녹화 행 저장(시작 응답 뒤 별도 스레드) 전에 도착하면 4시간 뒤 정리 작업(7.2절)이 끝낼 때까지 `RECORDING`으로 보인다. 오픈소스 LiveKit 서버는 끝난 Egress 정보를 24시간 보관하지만, LiveKit Cloud의 `ListEgress`가 끝난 Egress를 돌려주는지는 미확인(문서는 "포함하지 않는다"). 돌려주지 않으면 파일이 있어도 FAILED(ADR 0010).
- 시청자 수는 LiveKit 방 정보 갱신 주기와 3초 폴링 때문에 몇 초 늦게 바뀐다. 목록 카드에는 없다(서버가 방마다 참가자 수를 물어야 함).
