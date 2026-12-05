# 0006. 운영에서는 JWT 비밀키가 개발용 기본값이거나 짧으면 서버를 띄우지 않는다

- 상태: 채택
- 날짜: 2026-12-05

## 맥락

`application.yaml`은 `JWT_SECRET`이 없을 때 `local-dev-secret-change-me…`를 기본값으로 쓴다. 로컬 개발을 편하게 하려는 값이지만 저장소에 공개돼 있다. 운영 배포에서 변수를 빠뜨려도 서버는 그대로 떴고, 그러면 누구나 이 값으로 임의 사용자 id의 토큰을 만들 수 있다.

운영 여부를 알려 주는 값은 이미 있다. Heroku와 `docker-compose.prod.yml`은 모두 `COOKIE_SECURE=true`로 띄운다(HTTPS 쿠키). 스프링 프로필은 지금 쓰지 않는다.

## 결정

`JwtProvider` 생성 시 비밀키를 검사한다.

- 비었거나 32바이트보다 짧으면 어디서든 `IllegalStateException`으로 기동 실패.
- `COOKIE_SECURE=true`이거나 `prod` 프로필이 켜져 있는데 개발용 기본값이면 기동 실패.
- 로컬(`COOKIE_SECURE=false`, 프로필 없음)은 기본값으로 계속 뜬다.

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
|---|---|---|---|
| yaml 기본값을 없애고 항상 필수로 | 가장 단순하고 확실 | 로컬 실행 · 테스트마다 값을 넣어야 함 | 로컬 첫 실행 편의를 잃음. 기존 테스트 설정도 바꿔야 함 |
| 운영 프로필(`application-prod.yaml`)을 새로 만들어 기본값 제거 | 설정 파일로 분리돼 명확 | Heroku · compose에 `SPRING_PROFILES_ACTIVE`를 새로 넣어야 함 | 운영 설정을 사람이 바꿔야 효과가 생김. 빠뜨리면 지금과 같음 |
| 기본값이면 경고 로그만 | 기동은 막지 않음 | 로그를 안 보면 그대로 위조 가능 | 문제를 막지 못함 |
| **생성자에서 검사(COOKIE_SECURE 또는 prod 프로필)** | 운영 설정 변경 없이 바로 효과, 로컬은 그대로 | 운영 판단이 쿠키 설정에 기댐 | 채택. prod 프로필도 함께 봄 |

## 결과

- 운영에서 `JWT_SECRET`을 빠뜨리면 배포가 실패하고 원인이 로그에 남는다(조용히 위조 가능한 상태로 뜨지 않음).
- `COOKIE_SECURE=false`로 운영하면 이 검사가 빠진다. 운영은 HTTPS라 이 값이 `true`여야 하는 것이 전제다.
- 검증: `JwtProviderSecretTest` 4개. 문제 해결 기록: [../troubleshooting/jwt-default-secret.md](../troubleshooting/jwt-default-secret.md)
