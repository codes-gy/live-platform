# 녹화 종료 웹훅을 놓치면 녹화가 영원히 "만드는 중"으로 남았다

## 문제(왜 중요했나)

녹화는 방송이 시작되면 LiveKit Egress로 걸고, 방이 닫힌 뒤 LiveKit이 보내는 `egress_ended` 웹훅으로만 끝났다. 웹훅을 놓치면 `recordings.status`가 `RECORDING`에 머물러, 종료된 방송 상세에 "녹화 영상을 만드는 중"이 계속 보이고 실제로 R2에 올라간 영상도 다시보기 목록(READY만 보임)에 나오지 않았다. 방송(`LiveReconcileScheduler`)과 후원(`DonationReconcileScheduler`)에는 같은 상황용 정리 작업이 있는데 녹화만 없었다.

## 분석

- 원인: `RecordingService.onEgressEnded`(수정 전 `RecordingService.java:86-102`)가 유일한 종료 경로. 주기 정리 없음.
- 놓치는 경우: ① 웹훅 유실(배포 · 재시작 중 도착, LiveKit 재시도 소진) ② `startRecording`이 Egress 시작 뒤 별도 트랜잭션에서 행을 저장하는데, 아주 짧은 방송이면 그 전에 `egress_ended`가 도착해 "알 수 없는 녹화 종료 알림"으로 버려지고 행은 나중에 `RECORDING`으로 생김.
- 재현: 테스트에서 `Recording.started(...)` 행을 만들고 `created_at`을 7시간 전으로 바꾼 뒤 정리 메서드를 부른다(`RecordingReconcileTest`). 수정 전에는 정리 메서드가 없었고, 빈 스텁(`return 0`)으로 돌리면 9개 중 6개가 실패했다(나머지 3개는 "바꾸지 않아야 함"을 확인하는 테스트).
- 대안 비교와 선택: 시간만 보고 FAILED(파일이 있어도 실패 처리됨) / 종료 방송 기준 / R2 파일 확인 / Egress 상태 조회 중 사용자가 Egress 상태 조회를 골랐다. 비교 표는 [ADR 0008](../adr/0008-reconcile-stale-recordings-by-egress-lookup.md).

## 조치

- `LiveKitRecorder.findEgress(egressId)` 추가, `SdkLiveKitRecorder`는 SDK `listEgress(null, egressId)`로 구현(실패는 `LiveKitException`).
- `RecordingService.reconcileStale(Duration)`: 기준 시간이 지난 `RECORDING` 행 최대 50건 → 트랜잭션 밖 Egress 조회 → 행 잠금 뒤 여전히 `RECORDING`이면 반영(끝났으면 웹훅과 같은 `applyEnded`, 없으면 FAILED, 진행 중이면 그대로). 조회 실패 시 그 실행 중단.
- `RecordingReconcileScheduler`(10분 주기, `app.recording.stale-after` 기본 6h, `app.recording.reconcile-interval` 기본 10m). 웹훅 처리도 같은 `applyEnded`를 쓰도록 정리.
- 테스트: `FakeLiveKitRecorder`에 Egress 상태 · 조회 실패 · 조회 직전 훅을 넣고 `RecordingReconcileTest` 9개 추가. 실제 LiveKit은 부르지 않았다.

## 결과

| 지표 | 수정 전 | 수정 후 |
|---|---|---|
| 7시간 전 시작 · LiveKit에서 완료된 녹화 | RECORDING 유지(정리 경로 없음) | READY, 파일 위치 · 65,000ms · 1,048,576바이트 저장 |
| LiveKit에서 실패 · 작업 없음 | RECORDING 유지 | FAILED(LiveKit 오류 문구 / "찾지 못했습니다") |
| LiveKit에서 아직 ACTIVE · 시작 1시간 된 녹화 · 이미 READY | — | 그대로(1시간 · READY는 조회도 안 함) |
| LiveKit 조회 실패 | — | 아무것도 안 바꾸고 첫 실패에서 중단(조회 1회) |
| 조회 중 웹훅이 먼저 READY로 바꿈 | — | 정리는 0건 반영, READY 유지 |
| 두 실행이 동시에 같은 녹화를 정리(둘 다 조회 완료 후 반영) | — | LiveKit 조회 2회, 반영 1회 |
| 백엔드 전체 테스트 | 149개 통과 | 158개 통과(30개 클래스, 실패 0) |

측정 방법: `./gradlew test --no-daemon`을 `eclipse-temurin:25-jdk` 컨테이너(로컬 Docker, Windows 11 호스트) + Testcontainers PostgreSQL로 실행. 수정 전 수치는 같은 테스트를 빈 스텁으로 돌린 결과(6개 FAILED). 운영 LiveKit에서의 동작과 LiveKit의 Egress 정보 보관 기간은 확인하지 않았다(미확인).
