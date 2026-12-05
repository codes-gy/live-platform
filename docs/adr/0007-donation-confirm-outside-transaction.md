# 0007. 후원 승인은 토스 호출을 트랜잭션 밖에 두고, 결과를 모르면 CONFIRMING으로 남겨 조회로 마무리한다

- 상태: 채택
- 날짜: 2026-12-05
- 참고: 열린 PR #72(커밋 d8e726a)와 같은 설계이고, 열린 PR #76의 [ADR 0004](0004-donation-confirm-outside-transaction-with-reconciler.md)와 같은 결정이다. 권장 merge 순서(#72 → #76 → #77 → #78 → #79, [MERGE_PLAN](../MERGE_PLAN.md))에서는 0004가 먼저 들어오고 `CLAUDE.md`가 0004를 가리키므로 **0004를 기준 결정으로 두고, 이 문서는 0004를 보완하는 기록**으로 남긴다(검토한 대안 · 정합성 테스트 · 409/429 처리). #76이 merge되지 않으면 이 문서가 기준이다.

## 맥락

`DonationService.confirm()`은 주문 행을 `FOR UPDATE`로 잠근 트랜잭션 안에서 토스 승인 API를 불렀다. `HttpTossPaymentsClient`의 제한 시간은 연결 5초 + 읽기 30초다. 토스가 느리면 그동안 DB 커넥션과 행 잠금을 붙잡고, 같은 주문의 다른 요청도 잠금에서 기다린다(Heroku 설정은 Tomcat 스레드 40개). 또 토스는 승인했는데 우리 커밋이 실패하면 적립이 빠진 채 사용자에게 오류가 보였고, 그 뒤 복구 흐름을 확인하는 테스트가 없었다.

## 결정

승인을 세 단계로 나눈다.

1. 짧은 트랜잭션: 행을 잠그고 확인한 뒤 `CONFIRMING`(+`confirm_requested_at`)으로 표시하고 커밋.
2. 트랜잭션 밖에서 토스 승인(`Idempotency-Key: orderId`).
3. 짧은 트랜잭션: 다시 잠그고 결과 반영(DONE, 거절 · 응답 불일치면 PENDING).

결과를 모르면(시간 초과 · 연결 끊김 · 3단계 실패) `CONFIRMING`으로 남기고 504 `PAYMENT_PENDING`을 준다. 1분 안의 같은 요청은 토스를 다시 부르지 않는다. `DonationReconcileScheduler`(1분)가 1분 넘은 `CONFIRMING` 주문을 토스 주문 조회(`GET /v1/payments/orders/{orderId}`)로 DONE 또는 PENDING으로 마무리한다.

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
|---|---|---|---|
| 그대로 두고 읽기 제한 시간만 줄이기 | 변경 최소 | 잠금은 여전히 몇 초씩 잡힘, 커밋 실패 시 적립 누락은 그대로 | 근본 원인(네트워크 호출을 잠금 안에서)이 남음 |
| 잠금 없이 낙관적 잠금(@Version)만 | 잠금 대기 없음 | 동시 요청이 둘 다 토스를 부름(토스 멱등에 기댐), 결과 모름 상태를 표현 못 함 | 토스 호출 횟수 · 결과 모름 처리가 더 불분명 |
| 비동기 큐(메시지 브로커)로 승인 처리 | 요청 스레드와 완전히 분리 | 브로커 운영 필요, 서버 1대 구조에 과함 | 운영 부담 대비 이득이 작음 |
| **세 단계 + CONFIRMING + 주기 조회** | 잠금은 밀리초 단위, 결과 모름도 자동 복구 | 상태 하나 · 스케줄러 · 마이그레이션(V9)이 늘어남 | 채택 |

## 결과

- 토스 응답을 기다리는 동안 다른 트랜잭션이 같은 주문 행을 바로 잠글 수 있다(수정 전에는 실패).
- 사용자는 504를 "확인 중"으로 본다(`DonationResult.tsx`). 승인된 결제는 최대 약 2분 뒤 후원 내역에 반영된다.
- 토스 호출을 다시 트랜잭션 안으로 옮기는 "단순화"는 이 문제를 되살린다.
- 검증: `DonationConfirmConsistencyTest` 3개, `DonationServiceTxTest` 4개, `DonationControllerTest`. 문제 해결 기록: [../troubleshooting/donation-confirm-holds-row-lock.md](../troubleshooting/donation-confirm-holds-row-lock.md)
- (4차 리뷰, 12-05) 토스 4xx 중 409(`IDEMPOTENT_REQUEST_PROCESSING`, 같은 멱등 키 요청이 아직 처리 중) · 429는 거절이 아니라 결과 모름으로 본다. 거절로 보고 PENDING으로 되돌리면 토스가 뒤늦게 승인해도 정리 작업(CONFIRMING만 조회)이 다시 보지 않아 적립이 빠진다. 검증: `HttpTossPaymentsClientTest`(로컬 HTTP 서버로 400 거절 · 409 · 429 · 500 결과 모름 · 404 조회 없음).
