# 시간 한도로 끝난 녹화를 파일이 있어도 실패로 처리했고, 멈춘 녹화 정리 기준(6시간)에 근거가 없었다

## 문제(왜 중요했나)

- LiveKit Egress가 `EGRESS_LIMIT_REACHED`로 끝나면 `applyEnded`는 파일 결과가 있어도 `FAILED`로 바꿨다. 그 녹화는 다시보기 목록(READY만)에 나오지 않는다.
- 멈춘 녹화 정리(ADR 0008)의 기준 시간 6시간은 근거 없이 정한 값이었고, "LiveKit이 끝난 Egress 정보를 얼마나 보관하는지"도 확인 필요로 남아 있었다. 보관 기간보다 늦게 조회하면 파일이 있어도 "없음 → FAILED"가 된다.

## 분석

- 원인: `RecordingService.applyEnded`(수정 전 `info.getStatus() == EGRESS_COMPLETE && !files.isEmpty()`만 READY), `application.yaml` `app.recording.stale-after: 6h`.
- 공식 문서 · 소스 확인(2026-12-05, 링크는 [ADR 0010](../adr/0010-recording-stale-after-from-egress-limits.md)):
  - LiveKit Cloud Quotas and limits: 파일 출력(MP4) 시간 한도 3시간. 한도에 닿으면 `LIMIT_REACHED`로 끝나지만 "The recorded data, however, is still sent to your configured output destinations."
  - Egress API: `ListEgress`는 "Used to list active egress. Does not include completed egress."
  - 오픈소스 서버 `redisstore.go`: 끝난 Egress 정보를 종료 24시간 뒤 지운다.
- 재현: `RecordingReconcileTest`에서 `EGRESS_LIMIT_REACHED` + 파일 결과가 있는 Egress를 가짜 LiveKit에 넣고 정리를 부르면 수정 전에는 `FAILED`가 됐다. 설정 기본값 테스트는 6h라 실패했다.
- 선택: 기준을 "파일 녹화 최대 3시간 + 여유 1시간 = 4시간"으로 줄이고, `LIMIT_REACHED`도 파일이 있으면 `READY`. 대안 비교는 ADR 0010.

## 조치

- `applyEnded`: `COMPLETE` 또는 `LIMIT_REACHED`이고 파일 결과가 있으면 `READY`(웹훅 · 정리 공통).
- `app.recording.stale-after` 기본 4h(`RecordingReconcileScheduler`의 기본값도 4h).
- 테스트 3개 추가: `LIMIT_REACHED` + 파일 → READY, `LIMIT_REACHED` + 파일 없음 → FAILED, 설정 기본값 4h.

## 결과

| 지표 | 수정 전 | 수정 후 |
|---|---|---|
| `LIMIT_REACHED` + 파일 결과 | FAILED | READY(파일 위치 저장) |
| `LIMIT_REACHED` + 파일 없음 | FAILED | FAILED |
| 웹훅을 놓친 녹화가 정리되기까지 최대 | 6시간 + 주기 10분 | 4시간 + 주기 10분 |
| 새 테스트 3개 | 2개 실패(기본값 6h, LIMIT_REACHED → FAILED) | 3개 통과 |

측정 방법: `./gradlew test --tests RecordingReconcileTest --tests ObservabilityTest`를 `eclipse-temurin:25-jdk` 컨테이너(로컬 Docker, Windows 11 호스트) + Testcontainers PostgreSQL로 수정 전 · 후 실행. LiveKit은 `FakeLiveKitRecorder`(실제 호출 없음).

남은 위험: LiveKit Cloud의 `ListEgress`가 끝난 Egress를 돌려주는지는 확인하지 못했다(문서는 "포함하지 않는다"). 돌려주지 않으면 웹훅을 놓친 녹화는 파일이 있어도 FAILED가 된다. R2 HEAD 확인이 다음 작업이다.
