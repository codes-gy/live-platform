# 보안 정책

## 지원 범위

| 대상 | 지원 |
|---|---|
| `main` 브랜치 · 운영 서비스(https://onair-live-web-28fc2f0d1715.herokuapp.com) | ✅ |
| 그 외 브랜치 · 오래된 커밋 | ❌ |

## 취약점 신고

- **취약점 세부 내용(재현 방법, 공격 코드, 토큰 등)을 공개 이슈 · PR · 댓글에 쓰지 마세요.**
- 저장소 **Security 탭 → Report a vulnerability**(GitHub Private vulnerability reporting, 2026-12-05 켬)로 비공개 신고해 주세요.
- 운영 서비스를 대상으로 서비스 거부 · 대량 요청 · 다른 사용자 계정 접근을 시도하지 마세요. 확인은 로컬 실행(README "로컬 실행 방법")이나 테스트 계정으로 해 주세요.
- 개인 프로젝트라 응답 기한을 보장하지는 못합니다. 확인되면 수정 PR에 신고 내용을 (원하시면 이름과 함께) 기록합니다.


## 현재 보안 설계 요약

자세한 내용은 [`docs/DESIGN.md`](docs/DESIGN.md) 3절(인증 · 인가)과 [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) 3절을 참고하세요.

| 영역 | 방식 |
|---|---|
| 인증 | JWT를 HttpOnly 쿠키(`access_token`, SameSite=Lax, 운영은 Secure)로 전달. 비밀번호는 BCrypt |
| 요청 제한 | 로그인 실패는 계정마다 15분에 10번, IP마다 100번. 댓글은 사용자마다 30초에 10번, 댓글 스트림은 IP마다 동시에 100개. 넘으면 429(`docs/adr/0013-rate-limits-shared-in-redis.md`) |
| CSRF | 브라우저는 같은 출처 `/api/**`만 호출(Next.js rewrites), SameSite=Lax로 막음 |
| 인가 | 수정 · 삭제 · 송출 제어는 서버가 소유자를 확인(`BroadcastService.findOwned`). 비로그인 · 소유자 · 다른 사용자별 허용/거절을 통합 테스트로 검증 |
| 송출 권한 | LiveKit 송출 토큰은 소유자에게 방송이 LIVE일 때만 발급. 시청 토큰은 받기 전용. 종료 시 방을 지워 연결을 끊음 |
| 웹훅 | LiveKit 웹훅은 서명 JWT와 본문 해시를 검증한 뒤에만 처리 |
| 결제(테스트 모드) | 서버에 저장한 주문과 금액 · 주문자를 대조한 뒤 토스 승인, 주문 행 잠금 + `order_id` · `payment_key` 유니크로 중복 적립 방지 |
| 녹화 파일 | 비공개 R2 버킷, 재생할 때만 서명된 주소(2시간) 발급 |
| 운영 지표 | `/actuator/prometheus`는 로그인과 별개인 `METRICS_TOKEN` Bearer가 정확히 같을 때만 열림(비우면 닫힘, 로그인 사용자도 403) |
| 자동 점검 | GitHub secret scanning · push protection, Dependabot(주 1회 버전 업데이트 · 보안 업데이트), CodeQL(java-kotlin · javascript-typescript · actions, PR과 주 1회) |
| 비밀값 | `.env`는 커밋하지 않음(`.gitignore`). 예시는 `.env.example`, 운영 값은 Heroku 설정에만 둠 |

## 알려진 보안 한계

- 회원가입에는 요청 횟수 제한이 없습니다.
- API 주소로 직접 부르면 `X-Forwarded-For`를 꾸며 IP 기준 제한을 피할 수 있습니다. 로그인의 계정 기준 제한은 그대로 걸립니다.
- 남이 일부러 비밀번호를 틀려 어떤 계정의 로그인을 최대 15분 막을 수 있습니다.
- 무상태 JWT라 로그아웃해도 이미 복사된 토큰은 만료(12시간)까지 유효합니다.
- README의 테스트 계정 비밀번호는 공개되어 있습니다. 이 계정으로 만든 데이터는 누구나 바꿀 수 있다고 보고 운영하세요.
