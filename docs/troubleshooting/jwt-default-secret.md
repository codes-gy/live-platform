# 운영에서 JWT_SECRET을 빠뜨려도 공개된 기본값으로 서버가 떴다

## 문제(왜 중요했나)

`JWT_SECRET`이 없으면 저장소 `application.yaml`에 적힌 개발용 문자열로 토큰을 서명했다. 운영 배포에서 이 변수 하나를 빠뜨리면 서버는 정상처럼 뜨지만, 저장소를 본 누구나 임의 사용자 id로 로그인 쿠키를 만들어 남의 방송을 수정 · 삭제 · 송출할 수 있다.

## 분석

- 원인: `backend/src/main/resources/application.yaml:32` `secret: ${JWT_SECRET:local-dev-secret-change-me-…}`, `backend/src/main/java/com/gy/live/global/security/JwtProvider.java:25` 생성자는 값을 검사하지 않고 키를 만들었다.
- 재현: `COOKIE_SECURE=true`이고 `JWT_SECRET`이 없는 상태로 `new JwtProvider(...)` → 예외 없이 생성되고 토큰 발급 · 검증이 됨.
- 대안 비교: 항상 필수 / 운영 프로필 신설 / 경고 로그 / 생성자 검사 → [ADR 0006](../adr/0006-reject-default-jwt-secret-in-production.md).
- 선택: 운영 설정을 바꾸지 않아도 효과가 있는 생성자 검사. 운영 판단은 `COOKIE_SECURE=true` 또는 `prod` 프로필.

## 조치

- `JwtProvider`: 비었거나 32바이트 미만이면 항상, 운영인데 개발용 기본값이면 `IllegalStateException`으로 기동 실패.
- 테스트 `JwtProviderSecretTest`(단위 4개, Docker 불필요).
- PR: `improve/phase2` 브랜치 PR(2차).

## 결과

| 지표 | 수정 전 | 수정 후 |
|---|---|---|
| COOKIE_SECURE=true + 기본값으로 기동 | 성공(위조 가능) | `IllegalStateException`(기동 실패) |
| prod 프로필 + 기본값 | 성공 | 기동 실패 |
| 빈 값 · 32바이트 미만 | jjwt `WeakKeyException`(코드 기준, 원인 문구 없음) | 원인이 적힌 `IllegalStateException` |
| 로컬(COOKIE_SECURE=false) + 기본값 | 기동 | 기동(변화 없음) |

측정 방법: `./gradlew test`(eclipse-temurin:25-jdk 컨테이너) — `JwtProviderSecretTest` 4개 통과, 전체 149개 통과. 수정 전 코드에서는 새 생성자가 없어 테스트가 컴파일되지 않았다(검사 자체가 없었음).
