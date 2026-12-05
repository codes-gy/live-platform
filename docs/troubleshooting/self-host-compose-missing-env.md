# 자체 호스팅 compose로 띄우면 후원 API가 503, 녹화가 꺼졌다

## 문제(왜 중요했나)

README는 `docker-compose.prod.yml`로 Docker가 있는 어느 서버에서도 띄울 수 있다고 안내한다. 그런데 backend 환경변수에 `TOSS_*` · `R2_*`가 없어, `.env.prod`에 값을 넣어도 컨테이너로 전달되지 않았다. 대안 구성에서는 후원(503 `PAYMENT_NOT_CONFIGURED`)과 녹화가 조용히 꺼진다.

## 분석

- 원인: `docker-compose.prod.yml:27-39` backend `environment`에 해당 변수 없음. compose는 `environment`에 적은 변수만 컨테이너에 넣는다.
- 재현: `.env.prod`에 `TOSS_CLIENT_KEY`를 넣고 `docker compose --env-file .env.prod -f docker-compose.prod.yml config` → backend 환경에 `TOSS_*`가 없음.
- 대안: `env_file: .env.prod`로 통째로 넘기기(필요 없는 `DB_PASSWORD` 외 값까지 전부 들어감) / 필요한 변수만 선택값으로 나열. 기존 파일이 변수를 하나씩 나열하는 방식이라 후자를 골랐다.

## 조치

- backend `environment`에 `TOSS_CLIENT_KEY` · `TOSS_SECRET_KEY` · `R2_ACCOUNT_ID` · `R2_ACCESS_KEY_ID` · `R2_SECRET_ACCESS_KEY` · `R2_BUCKET`을 `${VAR:-}`(선택)로 추가. 비우면 지금처럼 후원 503 · 녹화 꺼짐.
- `.env.prod.example`에 같은 항목 추가.

## 결과

| 지표 | 수정 전 | 수정 후 |
|---|---|---|
| `docker compose config`의 backend `TOSS_CLIENT_KEY` | 없음 | `.env.prod` 값(`test_ck_dummy`로 확인) |
| 값을 비웠을 때 | — | 빈 문자열(기동 · 동작 변화 없음) |

측정 방법: `docker:cli` 컨테이너에서 `docker compose --env-file <예시 파일> -f docker-compose.prod.yml config` 출력 확인. 실제 자체 호스팅 서버에서 후원 · 녹화까지 띄워 보지는 않았다(미확인).
