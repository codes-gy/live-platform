# 방송 수 · 시청자 수 · 후원 승인 실패를 운영 중에 볼 방법이 없었다

## 문제(왜 중요했나)

운영 서버에서 "지금 방송 · 시청자가 몇인지", "후원 승인이 실패하고 있는지"를 알려면 Heroku 로그를 눈으로 읽어야 했다. Actuator는 `health`만 열려 있었고, 로그는 한 줄 문자열이라 `orderId` · `broadcastId`로 거르기 어려웠다.

## 분석

- 원인: `application.yaml` `management.endpoints.web.exposure.include: health`, 지표 등록 코드 없음, 로그 형식 기본값.
- 시청자 수는 LiveKit에만 있다. 1분 LIVE 정리 작업(`BroadcastLiveService.reconcileLive`)이 이미 LIVE 방송마다 LiveKit 참가자 목록을 받아 방송자만 확인하고 버리고 있었다.
- 지표 주소를 공개하면 운영 정보가 새고, 로그인으로 막으면 Prometheus가 긁을 수 없다.
- 선택과 대안 비교는 [ADR 0011](../adr/0011-prometheus-metrics-and-structured-logs.md).

## 조치

- `micrometer-registry-prometheus`, `LiveMetrics`: `live_broadcasts_live` · `live_viewers`(정리 작업에서 갱신) · `donation_confirm_failures_total{reason}`.
- `LiveKitRoomClient.participantIdentities`로 정리 작업이 같은 응답에서 방송자 확인과 시청자 수를 함께 얻음.
- `/actuator/prometheus`는 `METRICS_TOKEN` Bearer만 허용(`SecurityConfig`).
- `LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs`로 JSON 로그, 후원 실패 · 방송 자동 종료 로그는 key-value.

## 결과

| 지표 | 수정 전 | 수정 후 |
|---|---|---|
| `/actuator/prometheus` | 노출하지 않음(health만) | 토큰 없음 · 틀림 401, 로그인 쿠키 403, 맞는 토큰 200 |
| 방송 중 1개(로컬 LiveKit, 시청자 없음) | 볼 수 없음 | `live_broadcasts_live 1.0`, `live_viewers 0.0` |
| 후원 실패 카운터 | 없음 | `donation_confirm_failures_total{reason="rejected"\|"unknown"\|"mismatch"}` 0부터 노출 |
| 방송 자동 종료 로그(`LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs`) | `방송 자동 종료: broadcast=4, 이유=방송자 이탈` 문자열 | `{"message":"방송 자동 종료","broadcastId":4,"reason":"방송자 이탈", ...}` |
| `ObservabilityTest` 4개 | 4개 실패 | 4개 통과 |

측정 방법: ① `ObservabilityTest`를 `eclipse-temurin:25-jdk` + Testcontainers로 수정 전 · 후 실행. ② `docker-compose.e2e.yml`로 postgres · livekit · backend를 띄우고, 같은 네트워크의 `curlimages/curl` 컨테이너로 가입 → 방송 시작 → 100초 뒤 지표 조회, 방송자가 접속하지 않아 정리 작업이 자동 종료한 로그를 `docker compose logs`로 확인(2026-12-05, 로컬 Docker). 운영(Heroku)에는 배포하지 않았다.
