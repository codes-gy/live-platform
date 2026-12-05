# 0010. 멈춘 녹화 정리 기준은 LiveKit 파일 녹화 시간 한도(3시간)에 여유 1시간을 더한 4시간으로 하고, 시간 한도로 끝난 녹화도 파일이 있으면 READY로 둔다

- 상태: 채택 (ADR 0008의 기준 시간 · `LIMIT_REACHED` 규칙을 바꾼다)
- 날짜: 2026-12-05

## 맥락

ADR 0008은 `RECORDING`으로 6시간 넘게 남은 녹화를 LiveKit `ListEgress`로 조회해 정리했다. 6시간이라는 값과 "끝난 Egress 정보를 LiveKit이 얼마나 보관하는지"는 근거 없이 남아 있었고(ADR 0008 결과 "확인 필요"), `EGRESS_LIMIT_REACHED`는 파일이 있어도 `FAILED`로 만들었다. 공식 문서와 LiveKit 서버 소스에서 확인한 내용은 다음과 같다(2026-12-05 확인).

| 출처 | 내용 |
|---|---|
| [LiveKit Cloud Quotas and limits → Egress time limits](https://docs.livekit.io/home/cloud/quotas-and-limits/) | "The LiveKit Cloud Egress service has time limits, which vary based on the output type." 표: File output (MP4, OGG, WebM) **3 hours**, HLS · 스트리밍 12 hours. "When these time limits are reached, any active egress ends with a `LIMIT_REACHED` status." "**The recorded data, however, is still sent to your configured output destinations.**" |
| [Egress API → ListEgress](https://docs.livekit.io/home/egress/api/) | "Used to list active egress. Does not include completed egress." |
| [livekit/livekit `pkg/service/redisstore.go`](https://github.com/livekit/livekit/blob/master/pkg/service/redisstore.go) (오픈소스 서버) | `// Deletes egress info 24h after the egress has ended`, 30분마다 `CleanEndedEgress()`가 `time.Now().Add(-24 * time.Hour)`보다 먼저 끝난 Egress 정보를 지운다. `ListEgress`는 `active=false`면 끝난 Egress도 돌려준다 |

이 서비스의 녹화는 Room Composite Egress → MP4 파일(R2)이라 LiveKit Cloud에서는 **3시간이 지나면 반드시 끝난다**(정상 종료 또는 `LIMIT_REACHED`).

## 결정

1. `app.recording.stale-after` 기본값을 6h → **4h**로 바꾼다. 파일 녹화 최대 3시간 + 업로드 · 웹훅 도착 여유 1시간. 이 시간이 지나도 `RECORDING`이면 웹훅을 놓친 것이므로 조회한다. `APP_RECORDING_STALE_AFTER`로 바꿀 수 있다.
2. `EGRESS_LIMIT_REACHED`로 끝났어도 **파일 결과가 있으면 `READY`**로 둔다(웹훅 · 정리 작업 공통 `applyEnded`). 파일 결과가 없으면 지금처럼 `FAILED`.
3. 기준 시간은 끝난 Egress 정보 보관 기간(오픈소스 서버 기준 종료 뒤 24시간)보다 충분히 짧아야 한다. 4시간 + 정리 주기 10분이면 서버가 약 20시간 멈춰 있지 않는 한 보관 기간 안에 조회한다.

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
|---|---|---|---|
| 6시간 유지 | 변경 없음 | 근거가 없고, 웹훅을 놓친 녹화가 2시간 더 "만드는 중"으로 보임 | 문서로 3시간 상한이 확인됨 |
| 3시간(여유 없음) | 가장 빨리 정리 | 3시간 한도에 닿은 녹화는 그 직후 업로드 · 웹훅이 오는 중일 수 있음(행 잠금 뒤 재확인이라 중복 반영은 없지만 조회가 헛돎) | 여유 1시간을 둠 |
| 24시간 가까이 | LiveKit 쪽 판단을 오래 기다림 | 보관 기간(24시간) 경계에 걸려 "없음 → FAILED" 위험이 커짐 | 보관 기간보다 충분히 짧아야 함 |
| `LIMIT_REACHED`는 계속 FAILED | 기존 동작 | 문서상 파일은 출력 대상에 올라가므로 다시보기를 잃음 | 문서와 어긋남 |

## 결과

- 웹훅을 놓친 녹화는 최대 약 4시간 10분 안에 정리된다(이전 6시간 10분).
- 시간 한도로 잘린 3시간 넘는 방송도 올라간 앞부분은 다시보기로 남는다.
- 검증: `RecordingReconcileTest`에 3개 추가(`LIMIT_REACHED` + 파일 → READY, 파일 없음 → FAILED, 기본값 4h). 수정 전 코드에서 2개가 실패(기본값 6h, `LIMIT_REACHED` → FAILED)했고 수정 후 통과했다.
- **남은 위험**: Egress API 문서는 `ListEgress`가 "끝난 Egress를 포함하지 않는다"고 적는다. 오픈소스 서버는 `active=false`면 24시간 동안 돌려주지만, LiveKit Cloud가 같은지는 확인하지 못했다(실제 Cloud를 호출하지 않음). Cloud가 끝난 Egress를 돌려주지 않으면 웹훅을 놓친 녹화는 파일이 있어도 "없음 → FAILED"가 된다. 그때는 R2에 파일이 있는지(HEAD) 확인하는 보완이 필요하다(PROGRESS 다음 작업).
- 자체 호스팅 Egress의 시간 한도는 문서에서 찾지 못했다. 자체 호스팅에서 3시간보다 긴 녹화를 하면 4시간 뒤 조회 때 아직 `ACTIVE`라 그대로 두므로(ADR 0008) 잘못 실패로 만들지는 않는다.
