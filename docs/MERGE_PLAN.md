# merge 계획 (열린 PR 정리)

- 기준: 2026-12-05. 대상 PR: 우리 쌓인 PR #77 → #78 → #79 (→ 4차 PR), 겹치는 열린 PR #72 · #76, 의존성 PR #73 · #74 · #75.
- 아래 충돌 목록은 로컬 임시 브랜치에서 실제로 `git merge`해 본 결과다(push하지 않음). 다른 PR 브랜치는 건드리지 않았다.

## 1. 권장 순서

| 순서 | PR | base | 이유 |
|---|---|---|---|
| 1 | #72 후원 승인 트랜잭션 분리 · 로그인/SSE 요청 제한 | `main` | #78이 #72의 후원 커밋(d8e726a)을 가져왔고, #76이 #72 위에 쌓여 있다 |
| 2 | #76 용어집 · ADR 0001~0005 · CLAUDE.md | `fix/advancement-2026-11`(#72) | #72가 merge되면 base가 `main`으로 바뀐다. `CLAUDE.md`가 ADR 0004를 가리킨다 |
| 3 | #77 문서 정리 · SECURITY.md · CI 트리거 | `main` | 우리 맨 아래 PR |
| 4 | #78 후원 승인 정합성 · 운영 JWT 기동 거부 | #77 | |
| 5 | #79 멈춘 녹화 정리 · 프론트 Vitest | #78 | |
| 6 | 4차 PR(`improve/phase4`) | #79 | E2E CI · 관측성 · 보안 자동화 |
| 아무 때나 | #73 Dependabot · #74 · #75 npm 의존성 | `main` | 위 순서로 합친 결과 위에 각각 시험 merge해도 충돌이 없었다. 4차 PR의 `.github/dependabot.yml`은 #73과 같은 내용이라 add/add 충돌이 나지 않는다 |

## 2. 예상 충돌과 해결

권장 순서(`main` ← #72 ← #76 ← #77 ← #78 ← #79)로 시험한 결과다. #72 · #76은 충돌 없이 들어간다.

| 단계 | 충돌 파일 | 해결 |
|---|---|---|
| #77 | `README.md` | 시연 영상 칸은 #77 쪽(`TODO: 링크 없음`)을 남긴다. 알려진 한계는 #77의 도네이션 줄 + #72의 "토스 승인 응답이 늦거나 끊기면 … 확인 중" 줄을 둘 다 남긴다 |
| #77 | `PROGRESS.md` | 두 기록(#72의 11-25, #77의 12-04)을 둘 다 남긴다 |
| #78 | `HttpTossPaymentsClient.java` · `TossPaymentsClient.java` | #78 쪽을 남긴다(409 · 429를 "결과 모름"으로 보는 수정, 테스트용 생성자). #72에는 이 수정이 없다 |
| #78 | `FakeTossPaymentsClient.java` | #78 쪽을 남긴다(`beforeConfirm` 훅, 정합성 테스트가 쓴다) |
| #78 | `DonationServiceTxTest.java`(양쪽 추가) | **#72 쪽**을 남긴다. #72는 `AppProperties`에 `login` · `commentStream`을 더해 생성자 인자가 8개다 |
| #78 | `docs/DESIGN.md` 7.1절 | #78 쪽(결과 모름에 409 · 429 포함) |
| #79 | 없음 | |

- 우리 쪽에서 미리 정리한 것: #78의 새 단위 테스트(`JwtProviderSecretTest` · `HttpTossPaymentsClientTest`)가 `AppProperties` 생성자 대신 목을 써서, #72와 합쳐도 컴파일된다. ADR 0007은 #76의 ADR 0004를 보완하는 기록으로 정리했다(번호 충돌은 없음: #76 0001~0005, 우리 0006~).
- 검증: 위 해결로 합친 트리에서 `./gradlew test`(eclipse-temurin:25-jdk + Testcontainers) 33개 클래스 175개 통과 · 실패 0(2026-12-05).

## 3. 합친 뒤 고칠 문서

#72가 로그인 실패 제한과 SSE 연결 제한을 넣으므로, 우리 PR이 쓴 아래 문장은 #72 merge 뒤에는 사실과 다르다. 우리 브랜치에는 아직 그 기능이 없어 미리 고치지 않았다.

- `SECURITY.md` "알려진 보안 한계"의 "로그인 · 댓글 작성 · 댓글 스트림(SSE)에 요청 횟수 제한이 없습니다" → "댓글 작성에만 없다"로
- `docs/DESIGN.md` 9절의 같은 문장

## 4. 배포 전 설정 (Heroku `onair-live-api`)

| 항목 | 들어오는 PR | 할 일 |
|---|---|---|
| Flyway V9(`donations` 상태 `CONFIRMING`, `confirm_requested_at`) | #72 · #78(같은 파일) | 배포하면 자동 적용된다. 되돌리려면 새 마이그레이션이 필요하다 |
| `JWT_SECRET` | #78 | 운영은 `COOKIE_SECURE=true`라 JWT 비밀키가 개발용 기본값이거나 32바이트 미만이면 **기동하지 않는다**. 배포 전에 `heroku config:get JWT_SECRET -a onair-live-api`로 무작위 값인지 확인 |
| `LOGIN_MAX_FAILURES` · `LOGIN_WINDOW` · `COMMENT_STREAM_MAX_PER_IP` | #72 | 선택(기본 5회 · 15분 · 30개) |
| `APP_RECORDING_STALE_AFTER` | #79 · 4차 | 선택(4차 기본 4h) |
| `METRICS_TOKEN` | 4차 | 지표(`/actuator/prometheus`)를 쓰려면 무작위 값. 비우면 지표 주소는 닫힌다 |
| `LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs` | 4차 | 선택. JSON 로그 |
| 운영 시간 | #72 문서 | `dyno-schedule.yml`은 꺼진 상태(상시 운영). 다시 켜지 않는다 |
