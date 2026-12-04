# 후원 승인이 토스 응답을 기다리는 동안 DB 행 잠금과 커넥션을 붙잡았다

## 문제(왜 중요했나)

후원 승인 API는 주문 행을 `FOR UPDATE`로 잠근 트랜잭션 안에서 토스 승인 API를 불렀다(읽기 제한 시간 30초). 토스가 느려지면 요청 하나가 DB 커넥션 · 행 잠금 · Tomcat 스레드를 최대 35초 붙잡고, 새로고침으로 온 같은 주문의 요청도 잠금에서 줄을 선다. 토스는 승인했는데 우리 커밋이 실패하면 사용자는 오류를 보고 적립도 빠졌다.

## 분석

- 원인: `backend/src/main/java/com/gy/live/donation/DonationService.java:66-94`(`@Transactional confirm()` 안에서 `toss.confirm`), `backend/src/main/java/com/gy/live/donation/toss/HttpTossPaymentsClient.java:25-26`(연결 5초 · 읽기 30초).
- 재현: `DonationConfirmConsistencyTest`가 가짜 토스 응답을 멈춰 둔 채 다른 트랜잭션에서 `select … for update nowait`를 실행한다. 수정 전에는 잠금 획득에 실패했다. 같은 주문의 두 번째 승인 요청은 잠금에 막혀 10초 안에 응답하지 못했다.
- 대안 비교: 제한 시간 단축 / 낙관적 잠금 / 비동기 큐 / 세 단계 + CONFIRMING → [ADR 0007](../adr/0007-donation-confirm-outside-transaction.md).
- 선택: 열린 PR #72의 커밋 d8e726a와 같은 세 단계 설계를 가져왔다(같은 PR의 로그인 · SSE 요청 제한 설정은 관계없어 뺌).

## 조치

- 세 단계(잠금 · 표시 커밋 → 트랜잭션 밖 토스 호출 → 잠금 · 반영), `CONFIRMING` 상태와 `confirm_requested_at`(Flyway V9), 결과 모름은 504 `PAYMENT_PENDING`, `DonationReconcileScheduler`가 토스 주문 조회로 마무리.
- 결제창 복귀 화면은 `PAYMENT_PENDING`을 실패 대신 "확인 중"으로 안내.
- 정합성 테스트 `DonationConfirmConsistencyTest`(실제 PostgreSQL) 3개 추가.
- PR: `improve/phase2` 브랜치 PR(2차).

## 결과

| 지표 | 수정 전 | 수정 후 |
|---|---|---|
| 토스 응답 대기 중 같은 행 `FOR UPDATE NOWAIT` | 실패(잠금 보유) | 성공 |
| 대기 중 같은 주문 두 번째 승인 요청 | 10초 안에 응답 없음(잠금 대기, 테스트 FAILED) | 즉시 504 `PAYMENT_PENDING`, 토스 호출 1번 |
| 토스 승인 뒤 반영 실패 → 재시도 | 테스트 없음 | 재시도 504(토스 재호출 없음) → 정리 작업이 적립 → 재시도 200, 합계 1건 |
| 백엔드 테스트 | 131개 통과 | 149개 통과 |

측정 방법: `./gradlew test`를 eclipse-temurin:25-jdk 컨테이너 + Testcontainers PostgreSQL(postgres:18-alpine)로 실행. 수정 전 결과는 같은 테스트를 기존 코드에서 실행한 것(2개 FAILED). 잠금 보유 시간(초) 자체는 재지 않았다(미측정).
