# 0011. 운영 지표는 Actuator Prometheus로 내보내고 수집용 토큰으로만 열며, 로그는 환경변수로 JSON(ECS) 구조화한다

- 상태: 채택
- 날짜: 2026-12-05

## 맥락

운영 중 "지금 방송이 몇 개고 시청자가 몇 명인지", "후원 승인이 실패하고 있는지"를 알 방법이 로그를 눈으로 읽는 것뿐이었다. Actuator는 `health`만 열려 있었고, 로그는 한 줄 문자열이라 `orderId` 같은 값으로 거르기 어렵다.

제약:
- 지표 요청(보통 15~60초마다)마다 DB · LiveKit을 부르는 구조는 피하고 싶었다. LIVE 정리 작업(`reconcileLive`)이 이미 1분마다 LIVE 방송을 DB에서 읽고 방마다 LiveKit 참가자 목록을 부른다.
- 시청자 수는 LiveKit에만 있다(서버 DB에 없음). 지표 요청마다 방마다 LiveKit을 부르면 비용 · 지연이 커진다.
- 지표 주소를 아무나 보게 두면 운영 정보가 새고, 로그인 사용자 권한으로 열면 Prometheus가 로그인할 수 없다.

## 결정

- `micrometer-registry-prometheus`를 넣고 `management.endpoints.web.exposure.include=health,prometheus`.
- 지표(`global.metrics.LiveMetrics`):
  - `live_broadcasts_live`: 방송 중(LIVE) 방송 수
  - `live_viewers`: 방송 중인 방들의 시청자(`viewer-`) 수 합계(방송자 제외)
  - `donation_confirm_failures_total{reason}`: 후원 승인 실패. `rejected`(토스 거절) · `unknown`(결과 모름, 504) · `mismatch`(토스 응답이 주문과 다름). 0이어도 보이게 미리 등록
- 두 게이지는 **이미 1분마다 도는 LIVE 정리 작업**(`reconcileLive`)에서 갱신한다. 그 작업은 원래 LIVE 방송마다 LiveKit 참가자 목록을 부르므로, 같은 응답에서 방송자 확인과 시청자 수를 함께 얻는다(`LiveKitRoomClient.participantIdentities`). 지표 요청은 DB · LiveKit을 부르지 않는다. LiveKit 조회가 실패하면 지표도 바꾸지 않는다(일부만 센 값을 남기지 않음).
- `/actuator/prometheus`는 `Authorization: Bearer <METRICS_TOKEN>`이 정확히 같을 때만 연다(상수 시간 비교). 토큰이 비면 항상 닫힘. 토큰 없음 · 틀림은 401, 로그인 사용자는 403.
- 구조화 로그: Spring Boot 기본 기능 `logging.structured.format.console`을 환경변수 `LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs`로 켠다(기본은 기존 한 줄 로그). 후원 승인 실패 · 방송 자동 종료 로그는 SLF4J key-value(`orderId` · `broadcastId` · `reason`)로 남겨 JSON 필드가 되게 했다.

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
|---|---|---|---|
| 게이지가 지표 요청마다 DB `count` · LiveKit 조회 | 항상 최신 | 수집 주기만큼 DB 쿼리 · LiveKit 호출이 늘고, 수집이 몰리면 그대로 부하가 됨 | 정리 작업이 이미 같은 값을 1분마다 얻음. 1분 늦어도 충분 |
| 시청자 수를 웹훅(participant_joined/left)으로 세기 | LiveKit 호출 없음 | 웹훅 유실 · 재시작 시 숫자가 틀어지고 되돌릴 기준이 없음 | 정리 작업이 이미 참가자 목록을 받음 |
| 지표 주소 공개(permitAll) | 설정 단순 | 운영 정보 노출 | 보안 |
| 관리 포트 분리(`management.server.port`) | 외부에 안 열림 | Heroku는 포트 하나만 공개, 다른 포트로 긁을 수 없음 | 운영 환경과 안 맞음 |
| 로그 형식을 기본값으로 JSON 고정 | 설정 불필요 | 로컬 개발 · 기존 Heroku 로그 읽기가 불편 | 환경변수로 켜는 선택으로 둠 |

## 결과

- Prometheus 설정 예: `authorization: { type: Bearer, credentials: <METRICS_TOKEN> }`, 대상 `https://<api>/actuator/prometheus`.
- 게이지는 최대 1분(정리 주기) 늦고, 시작한 지 30초(방송자 이탈 유예) 안 된 방송의 시청자는 다음 주기에 잡힌다. 서버 여러 대면 서버마다 같은 값을 낸다(DB · LiveKit 기준이라 합치지 말고 하나만 보면 된다). 실패 카운터는 서버별이다.
- 검증: `ObservabilityTest` 4개(토큰 접근 제한, 방송 · 시청자 게이지, LiveKit 실패 시 유지, 실패 이유별 카운터). 수정 전 코드에서 4개 모두 실패했다. E2E 구성(`docker-compose.e2e.yml`)에서 실제 서버의 지표 · JSON 로그를 확인한 결과는 [문제 해결 기록](../troubleshooting/no-runtime-metrics.md)에 있다.
