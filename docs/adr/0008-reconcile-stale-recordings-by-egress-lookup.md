# 0008. 6시간 넘게 RECORDING인 녹화는 LiveKit Egress 상태를 조회해 완료 · 실패로 정리한다

- 상태: 채택 (기준 시간 기본값과 `LIMIT_REACHED` 규칙은 [ADR 0010](0010-recording-stale-after-from-egress-limits.md)에서 바꿈)
- 날짜: 2026-12-05

## 맥락

녹화 행(`recordings`)은 LiveKit `egress_ended` 웹훅을 받아야만 `RECORDING`에서 `READY` · `FAILED`로 바뀐다. 웹훅이 유실되거나(서버 재시작 · 배포 중), 녹화 행 저장(방송 시작 응답 뒤 별도 스레드) 전에 웹훅이 먼저 도착하면 행이 `RECORDING`에 영구히 남는다. 그러면 종료된 방송 상세에 "녹화 영상을 만드는 중"이 계속 보이고, 실제로 R2에 올라간 파일도 다시보기 목록에 나오지 않는다.

같은 종류의 문제(외부 알림을 놓쳐 상태가 멈춤)는 이미 두 번 풀었다. LIVE로 남은 방송은 `LiveReconcileScheduler`가 1분마다 LiveKit 방을 조회해 정리하고, 결과를 모르는 후원은 `DonationReconcileScheduler`가 토스 결제 조회로 정리한다. 둘 다 "대상 조회 → 트랜잭션 밖에서 외부 조회 → 행 잠금 뒤 상태를 다시 보고 반영" 방식이다.

2차 개선에서는 "이미 파일이 올라간 녹화를 시간만 보고 FAILED로 잘못 바꾸면 안 된다"는 이유로 미뤘고, 사용자가 Egress 상태 조회 방식을 골랐다(기준 시간 기본 6시간).

## 결정

`RecordingReconcileScheduler`가 `app.recording.reconcile-interval`(기본 10분)마다 `RecordingService.reconcileStale(app.recording.stale-after, 기본 6h)`를 부른다.

- 대상: `status = RECORDING`이고 `created_at`이 기준 시간보다 오래된 행, 오래된 것부터 최대 50건.
- 행마다 트랜잭션 밖에서 `LiveKitRecorder.findEgress(egressId)`(SDK `listEgress(null, egressId)`)를 부른다.
- 반영은 `findForUpdateByEgressId`로 행을 잠그고, **여전히 RECORDING일 때만** 한다.
  - Egress가 끝남(`COMPLETE` · `FAILED` · `ABORTED` · `LIMIT_REACHED`) → 웹훅과 같은 함수(`applyEnded`)로 `COMPLETE` + 파일 있으면 `READY`(파일 위치 · 길이 · 크기), 아니면 `FAILED`(LiveKit 오류 문구).
  - LiveKit에 그 작업이 없음 → `FAILED`("LiveKit에서 녹화 작업을 찾지 못했습니다").
  - 아직 진행 중(`STARTING` · `ACTIVE` · `ENDING`) → 그대로 두고 다음 주기에 다시.
- LiveKit 조회가 실패하면 그 실행은 접는다(아무것도 바꾸지 않음). 방송 정리 작업과 같다.
- 녹화 설정이 없으면(`recorder.enabled() == false`) 아무것도 하지 않는다.

여러 서버가 동시에 돌거나 웹훅과 겹쳐도, 잠금 안에서 상태를 다시 보므로 한 번만 바뀐다. 별도 분산 잠금(ShedLock 등)은 쓰지 않는다(방송 · 후원 정리 작업과 같은 판단).

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
|---|---|---|---|
| 기준 시간이 지나면 조회 없이 FAILED | 외부 호출 없음, 가장 단순 | 파일이 R2에 올라갔는데도 FAILED가 됨(웹훅만 놓친 경우) | 다시보기를 잃는다. 2차에서 미룬 이유 그대로 |
| 종료된 방송 기준으로 정리(방송 ENDED 후 N분) | 방송 상태와 연결돼 직관적 | 결국 Egress 결과를 모르면 같은 문제, 방송 종료 시각 조인 필요 | 판정에 Egress 조회가 필요한 것은 같음 |
| R2에 파일이 있는지 직접 확인(HEAD) | LiveKit 보존 기간과 무관 | R2 서명 요청 코드 추가, 길이 · 크기 정보 없음, 업로드 중인지 구분 불가 | 상태의 원본은 Egress. 범위가 커짐 |
| ShedLock 같은 분산 스케줄 잠금 | 한 번에 한 서버만 실행 | 의존성 · 잠금 테이블 추가 | 행 잠금 + 상태 재확인으로 이미 중복 반영이 없음. 중복 조회 비용은 작음 |
| **Egress 상태 조회 + 행 잠금 뒤 재확인** | 실제 결과대로 READY/FAILED, 기존 정리 작업과 같은 구조 | LiveKit API 호출(10분마다, 대상 있을 때만) | 채택 |

## 결과

- 웹훅을 놓친 녹화도 최대 "기준 시간 + 주기"(기본 6시간 10분) 안에 실제 결과대로 끝난다. 파일이 올라간 녹화는 `READY`가 되어 다시보기에 나온다.
- 6시간보다 긴 방송은 Egress가 아직 `ACTIVE`라 그대로 두므로 녹화 중인 행을 실패로 만들지 않는다.
- `EGRESS_LIMIT_REACHED`는 웹훅과 같은 규칙이라 파일이 있어도 `FAILED`다(기존 동작 유지, DESIGN 7.2절). → ADR 0010에서 파일이 있으면 `READY`로 바꿨다.
- LiveKit이 끝난 Egress 정보를 얼마나 보관하는지는 확인하지 않았다(확인 필요). → ADR 0010에 문서 · 소스 확인 결과(오픈소스 서버 24시간, Cloud는 미확인)와 기본값 4h 근거를 적었다. 보관 기간이 지나 "없음"으로 오면 파일이 있어도 `FAILED`가 된다.
- 검증: `RecordingReconcileTest` 9개(LiveKit은 `FakeLiveKitRecorder`, 실제 호출 없음). 문제 해결 기록: [../troubleshooting/recording-stuck-in-recording.md](../troubleshooting/recording-stuck-in-recording.md)
