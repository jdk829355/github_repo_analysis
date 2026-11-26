# 관측 가능성: 로그·메트릭·업타임 계획

리팩터링 순서(0 → 6)와 별도로 진행하는 작업이다. 운영 서버에서 서비스가 살아 있는지, 분석이 왜 실패했는지, 자원을 얼마나 쓰는지를 SSH 없이 볼 수 있게 만든다.

Spring 마이그레이션(S-7) 뒤로 앱은 컨테이너 `app` 하나이고 로그는 Spring Boot 내장 logstash 형식이다. 완료된 O-1~O-4 절의 파일 링크와 필드 이름은 Node 앱 기준이라 지금 코드와 다르다. 바뀐 점은 [마이그레이션 계획의 S-1 결과](spring-htmx-migration-plan.md#s-1-spring-프로젝트-골격)에 있다.

## 시작 시점의 상태

- 서버 한 대에서 docker compose로 `next-app`, `worker`(BullMQ), `redis`를 띄운다. DB는 외부 Supabase Postgres다.
- 서버 코드에 로그가 한 줄도 없었다. `console.*`는 브라우저에서 도는 `error.tsx` 두 곳뿐이었다.
- 헬스체크 엔드포인트, 컨테이너 재시작 정책, Docker 로그 로테이션이 없었다.
- 분석 실패 원인은 DB의 `analysis_jobs.error_message`로만 알 수 있었다.

## 결정된 사항

- 로그는 stdout에 JSON 한 줄씩 쓴다(Spring Boot 내장 logstash 형식). 수집은 앱이 아니라 수집기(Grafana Alloy)가 Docker 로그를 읽어서 한다.
- 로그 줄마다 고정된 `event` 이름을 붙인다(`job.failed`, `repo.failed`, `llm.call` 등). 앱 메트릭은 처음에는 따로 만들지 않고 이 이벤트로 로그에서 뽑는다.
- `jobId`, `repo`는 JSON 본문에만 넣는다. Loki 레이블은 컨테이너 이름과 `level` 정도로 둔다. 값이 계속 늘어나는 필드를 레이블로 쓰면 Loki가 느려지고 무료 한도를 넘긴다.
- 로그 저장·대시보드·알림은 Grafana Cloud 무료 플랜을 쓴다. 계정과 토큰은 사용자가 만든다.
- 남기지 않는 것: 토큰·API 키·DB 비밀번호, LLM 프롬프트(README와 커밋 메시지가 들어 있어 남의 비밀값이 섞일 수 있다), LLM 원본 응답(길이만 남긴다).
- 마스킹은 두 겹이다. 필드 이름으로 가리는 `LogMembersCustomizer`와, 에러 메시지·스택에서 `ghp_`·`github_pat_`·`sk-`·`Bearer`·URL 안 비밀번호를 지우는 `SecretScrubber`다. 둘 다 `global/logging/`에 있다.

## 진행 방식

- `main` 체크아웃에서 작업한다. `main`에 push하면 배포 워크플로가 테스트 → 이미지 빌드 → 배포 순서로 돈다.
- 확인 기준: 커밋마다 `./gradlew test`를 실행한다.

| # | 작업 | 상태 |
|---|---|---|
| O-1 | 헬스체크 엔드포인트, 재시작 정책, 로그 로테이션 | 완료 `a62d1df` |
| O-2 | pino 로거, 워커·작업 생명주기 로그 | 완료 `01a7aca` |
| O-3 | GitHub·LLM 클라이언트 로그 | 완료 `b1f9198` |
| O-4 | API 500 처리와 사용자에게 보이는 내부 에러 정리 | 완료 |
| O-5 | Alloy로 Grafana Cloud에 로그 보내기 | 완료 `ed74891` |
| O-6 | 인프라 메트릭 수집 | 완료 `4d817a8` |
| O-7 | 업타임 체크 등록 | 완료 (사용자) |
| O-8 | 로그 기반 대시보드와 알림 | 완료 |

---

## O-1. 헬스체크 엔드포인트, 재시작 정책, 로그 로테이션

- [app/api/health/route.ts](../../app/api/health/route.ts): Redis `PING`, DB `SELECT 1`, BullMQ 워커 연결 수를 확인한다. 모두 정상이면 200, 하나라도 실패하면 503을 돌려준다. 확인 하나당 3초 제한을 둔다.
- [docker-compose.yml](../../docker-compose.yml): 세 서비스에 `restart: unless-stopped`와 json-file 로그 로테이션(10MB × 3개)을 넣었다.
- 운영 서버에서 `/api/health` 응답은 아직 직접 확인하지 못했다.

## O-2. pino 로거, 워커·작업 생명주기 로그

- [lib/logger.ts](../../lib/logger.ts): `level`은 문자열(`"info"`)로, `time`은 ISO 형식으로 쓴다. pid와 hostname은 수집기가 컨테이너 이름을 붙이므로 뺐다. `LOG_LEVEL`로 수준을 바꾸고 테스트에서는 기본값이 `silent`다.
- 에러는 커스텀 에러의 필드(`statusCode`, `endpoint`, `phase`)를 그대로 남긴다. `LLMAPIError.rawResponse`는 `rawResponseLength`로 바꾼다.
- 남기는 이벤트:

| event | 위치 | 수준 | 주요 필드 |
|---|---|---|---|
| `worker.started`, `worker.stopping` | [workers/index.ts](../../workers/index.ts) | info | `concurrency`, `signal` |
| `process.unhandled_rejection`, `process.uncaught_exception` | 같은 파일 | fatal | `err`. 기록 후 종료해 컨테이너 재시작에 맡긴다 |
| `worker.error` | [analysis-worker.ts](../../workers/analysis-worker.ts) | error | `err` |
| `job.stalled` | 같은 파일 | warn | `jobId` |
| `job.started` | [orchestrator.ts](../../services/analysis/orchestrator.ts) | info | `jobId`, `username` |
| `job.completed` | 같은 파일 | info | `durationMs`, `repos`(total·reused·completed·skipped·failed), `profileReused` |
| `job.failed` | 같은 파일 | error | `durationMs`, `repos`, `err`. 정리 작업 전에 남겨 원래 에러가 가려지지 않게 한다 |
| `repo.completed`, `repo.skipped`, `repo.failed` | [repo-analysis.ts](../../services/analysis/repo-analysis.ts) | info, info, warn | `jobId`, `repo`, `durationMs`, `commitCount`, `err` |

## O-3. GitHub·LLM 클라이언트 로그

외부 API 실패가 분석 실패 원인의 대부분이다. 최종 실패는 위의 `repo.failed`, `job.failed`에 `err`로 남으므로 여기서는 그 앞 단계를 남긴다.

### GitHub ([services/github-client.ts](../../services/github-client.ts))

- `github.retry`(warn): 재시도할 때마다 `endpoint`, `status`, `attempt`, `delayMs`, `rateLimitRemaining`. REST와 GraphQL 둘 다 남긴다.
- `github.rate_limit_low`(warn): 응답 헤더의 `x-ratelimit-remaining`이 100 미만일 때 `remaining`, `endpoint`. 한도는 시간당 5,000이라 이 로그가 찍히면 곧 분석이 막힌다는 뜻이다.

### LLM ([services/llm-client.ts](../../services/llm-client.ts))

- `llm.call`(info): 응답을 받을 때마다 `kind`(`repository` 또는 `profile`), `model`, `durationMs`, `finishReason`, `promptTokens`, `completionTokens`, `totalTokens`. 지금은 `completion.usage`를 버리고 있어서 비용을 볼 방법이 없다.
- `llm.invalid_response`(warn): JSON 파싱이나 Zod 검증이 실패해 다시 시도할 때 `kind`, `attempt`, `reason`, `rawResponseLength`, `finishReason`. `finishReason`이 `length`이면 `max_tokens`에 걸려 응답이 잘렸다는 뜻이다.
- 프롬프트와 응답 본문은 남기지 않는다.

### 확인

- 각 이벤트가 맞는 필드로 찍히는지 테스트한다. 로거를 mock해서 호출 인자를 본다.
- 기존 `github-client`, `llm-client` 테스트가 그대로 통과해야 한다.

## O-4. API 500 처리와 사용자에게 보이는 내부 에러 정리

내부 에러 메시지가 사용자 화면까지 가던 곳이 네 군데였다.

- [analyze/route.ts](../../app/api/analyze/route.ts), [verify-star/route.ts](../../app/api/verify-star/route.ts): 500 응답에 `error.message`를 그대로 넣었고 서버 로그는 남기지 않았다. DB 호스트나 `REDIS_URL environment variable is not set` 같은 내용이 보일 수 있었다.
- [orchestrator.ts](../../services/analysis/orchestrator.ts): 원본 에러 메시지를 SSE로 보내고 `error_message`에 저장했다. [events/route.ts](../../app/api/analysis/[jobId]/events/route.ts)가 그 값을 다시 보낸다.
- [profile-aggregation.ts](../../services/analysis/profile-aggregation.ts): LLM 원본 응답 500자를 에러 메시지에 붙여 `aggregation_failed`로 보냈다. 화면은 이 이벤트를 처리하지 않지만 브라우저 네트워크 탭에서는 보였다.
- [repo-analysis.ts](../../services/analysis/repo-analysis.ts): 저장소 하나가 실패하면 원본 메시지를 `repo_analysis_failed`로 보냈고 진행 화면에 `실패: …`로 나왔다.

바꾼 것:

- [lib/errors.ts](../../lib/errors.ts)의 `toUserMessage`가 에러를 정해진 문구로 바꾼다. 고정된 저장소 없음, 분석할 저장소 없음, 타임아웃, GitHub rate limit만 따로 안내하고 나머지는 모두 "분석 중 오류가 발생했습니다"로 보낸다. 앞의 셋은 `AnalysisError`의 메시지 문자열로 구분하므로, 던지는 쪽 메시지를 바꾸면 이 함수도 함께 고쳐야 한다.
- `error_message` 컬럼에는 사용자용 문구를 저장한다. 상세 원인은 `jobId`로 `job.failed` 로그에서 찾는다. 스키마와 SSE 라우트는 그대로 둔다.
- 라우트의 500과 GitHub 토큰 권한 문제(502)는 `api.error`(error)로 남긴다. 필드는 `route`, `status`, `err`다. 사용자에게는 정해진 문구만 보낸다.

남은 것:

- 이미 DB에 저장된 실패 작업의 `error_message`에는 원본 메시지가 그대로 있고 SSE 스냅샷이 그 값을 보낸다. 필요하면 UPDATE 한 번으로 지운다.
- O-5 전까지 상세 원인은 서버의 Docker 로그(10MB × 3개)에만 있어서 로테이션되면 사라진다.

## O-5. Alloy로 Grafana Cloud에 로그 보내기

- 사용자가 Grafana Cloud 스택과 토큰을 만들어 서버 `.env`에 `GRAFANA_LOKI_URL`, `GRAFANA_LOKI_USER`, `GRAFANA_CLOUD_TOKEN`으로 넣었다.
- [docker-compose.yml](../../deploy/docker-compose.yml)에 `grafana/alloy:v1.21.3` 서비스를 추가했다. Docker 소켓은 읽기 전용으로 마운트한다. 소켓에 접근하는 컨테이너에는 사실상 호스트 권한이 있으므로 공식 이미지를 버전까지 고정해 쓴다.
- [config.alloy](../../deploy/config.alloy): `discovery.docker` → `loki.source.docker` → `loki.process` → `loki.write`. 같은 서버의 다른 컨테이너 로그가 나가지 않도록 이 compose 프로젝트의 컨테이너만 읽는다. 레이블은 컨테이너 이름과 `level`만 붙인다.
- `level` 값은 `ERROR`처럼 대문자다. 쿼리 조건도 대문자로 쓴다.
- `config.alloy`만 바꾸면 배포해도 반영되지 않는다. 서버에서 `docker compose --project-directory . -f deploy/docker-compose.yml up -d --force-recreate alloy`를 실행한다.
- 로컬 Loki로 수집 경로를 확인했다. 레이블이 위 설명대로 붙었고 다른 compose 프로젝트의 로그는 들어오지 않았다.
- `GRAFANA_LOKI_URL`에는 `/loki/api/v1/push`까지 넣는다. 호스트만 넣으면 Loki가 405를 돌려주고 로그가 버려진다.
- 배포 후 Grafana Explore에서 앱 로그가 들어오는 것을 사용자가 확인했다.

## O-6. 인프라 메트릭 수집

- 같은 Alloy 설정에 `prometheus.exporter.unix`(서버 CPU·메모리·디스크)와 `prometheus.exporter.cadvisor`(컨테이너별 사용량)를 추가하고 `prometheus.remote_write`로 보낸다. 서버 `.env`의 `GRAFANA_PROM_URL`, `GRAFANA_PROM_USER`를 쓴다.
- [docker-compose.yml](../../deploy/docker-compose.yml)에 호스트 경로를 읽기 전용으로 마운트했다. Alloy 문서의 Docker 예시는 `privileged: true`를 쓰지만 권한을 줄이려고 빼고 시작한다. 컨테이너별 메트릭이 비면 이 설정부터 다시 본다.
- 로컬 Prometheus로 서버 메트릭과 `instance="pinned-signal"` 레이블을 확인했다. 시계열은 약 2,300개였다. Docker Desktop에서는 cAdvisor가 컨테이너별 값을 만들지 못해서 이 부분과 `mountpoint="/"` 디스크 값은 서버에서만 확인할 수 있다. cAdvisor가 Docker를 찾지 못해도 Alloy는 멈추지 않았다.
- 배포 후 Grafana에서 서버 메모리·디스크와 컨테이너별 CPU·메모리 값이 모두 나오는 것을 사용자가 확인했다. `privileged: true`는 넣지 않았다.

## O-7. 업타임 체크 등록

- 서버 밖에서 `/api/health`를 1~5분마다 호출하고 실패하면 알린다. Grafana Cloud Synthetic Monitoring을 쓰면 알림을 한곳에서 관리할 수 있다. UptimeRobot도 된다.
- 사용자가 등록한다.

## O-8. 로그 기반 대시보드와 알림

- [dashboard.json](../../deploy/grafana/dashboard.json): 성공률, 시간당 작업 수, 작업 소요 시간(p50·p95), 시간당 LLM 토큰, 저장소 분석 실패 원인을 보여 준다. Grafana의 Dashboards → New → Import로 넣고 데이터 소스는 `grafanacloud-<스택명>-logs`를 고른다.
- 저장소 분석 실패 원인은 `stack_trace` 첫 줄의 예외 클래스와 `err_statusCode`로 묶는다.
- 알림은 Alerting → Alert rules에서 직접 만든다. 로그 쿼리에 결과가 없으면 정상 상태이므로 로그 알림의 No data 상태는 Normal로 둔다.
- 작업 연속 실패(logs): 결과가 0보다 크면 알린다. 1시간 안에 `job.failed`가 2번 이상이고 `job.completed`가 없을 때다.

  ```
  sum(count_over_time({container="github_repo_analysis-app-1"} | json | event="job.failed" [1h])) >= 2 unless sum(count_over_time({container="github_repo_analysis-app-1"} | json | event="job.completed" [1h])) > 0
  ```

- GitHub 한도 부족(logs): 결과가 0보다 크면 알린다.

  ```
  sum(count_over_time({container="github_repo_analysis-app-1"} | json | event="github.rate_limit_low" [5m]))
  ```

- 폴러 멈춤(logs): 결과가 0보다 크면 알린다. 폴러가 60초 넘게 poll을 끝내지 못하면 `AnalysisJobPollerWatchdog`가 1분마다 `queue.poller_stalled`(error)를 남긴다. 멈춘 폴러는 예외를 던지지 않아서 이 이벤트 말고는 로그가 남지 않는다. `stack_trace`에는 멈춘 폴러 스레드의 지금 스택이 들어 있다.

  ```
  sum(count_over_time({container="github_repo_analysis-app-1"} | json | event="queue.poller_stalled" [5m]))
  ```

- 2026-11에 폴러가 DB 쿼리 실행 안에서 멈춰 새 분석이 시작되지 않았다. Supabase 연결이 앱 모르게 끊긴 것으로 본다. Grafana Synthetic Monitoring이 헬스 체크 실패를 메일로 알렸지만 멈춘 폴러는 로그를 남기지 않아서 멈춘 위치는 thread dump로 찾았다. 그 뒤 PgJDBC `socketTimeout`을 10초로 걸었다(SSL 연결에서는 20초 뒤 끊긴다). `queue.poller_stalled` 알림은 그래도 폴러가 멈추면 멈춘 위치까지 로그로 알려 주기 위한 것이다.

- 디스크 사용량(prom): 90 이상이 5분 지속되면 알린다.

  ```
  100 * (1 - node_filesystem_avail_bytes{mountpoint="/"} / node_filesystem_size_bytes{mountpoint="/"})
  ```

- 업타임 실패 알림은 O-7의 체크에서 설정한다.
- 로컬 Loki와 Grafana에 표본 로그를 넣어 쿼리와 import를 확인했다. Grafana Cloud의 실제 데이터로는 아직 확인하지 않았다.

---

## 이 계획에서 하지 않는 것

| 항목 | 이유 |
|---|---|
| `prom-client`로 앱 메트릭 엔드포인트 추가 | 로그 이벤트로 먼저 본다. 실시간 큐 길이처럼 로그로 알 수 없는 값이 필요해지면 한다 |
| 요청 접근 로그 | 앱에 요청 로그가 없다(S-1). 서버 앞에 리버스 프록시가 있으면 그 로그를 쓴다. 프록시 구성을 확인한 뒤 정한다 |
| 브라우저 에러 수집 | 서버 로그 범위 밖이다 |
| OpenAI SDK 내부 재시도 로그 | SDK 내부 재시도는 앱 로그에 남지 않는다. `llm.call`의 `durationMs`로 먼저 본다 |