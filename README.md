# ai-agent-service

Team-JEGL의 AI Agent와 AI Gateway 저장소입니다. Kotlin, Spring Boot, PostgreSQL, Kafka를 사용합니다. D-V41-26에 따라 한 저장소에 두 모듈과 각각의 실행 진입점을 둡니다. 1차 구현은 Mock Provider만 사용합니다(D-V41-21). 실제 AI 공급자, 키, 외부 네트워크 호출은 없습니다.

| 모듈 | 역할 | 진입점 |
| --- | --- | --- |
| `shared` | 공통 Problem 응답, SAS 토큰 검증, SAS client_credentials 토큰 공급자, UUID v7 도구 | 없음(라이브러리) |
| `gateway` | 내부 추론 API, Mock Provider, 호출 한도, 사용량 계측, 감사 로그, 멱등 처리 | `GatewayApplication` (기본 포트 8080) |
| `agent` | 에이전트 등록과 상태(active/offline·재활성화), Kill Switch, 실행 허가, `ai.agent.events` outbox, Gateway 클라이언트 | `AgentApplication` (기본 포트 8081) |

설계 근거는 ai-team의 `docs/common-platfom/AI_AGENT_GATEWAY_MOCK_DESIGN.md`와 `contracts/common-platform/v0.1.0-draft/ai-gateway/`입니다. [Gateway OpenAPI 스냅샷](contracts/openapi/ai-gateway.openapi.yaml), [Agent API 초안](contracts/openapi/ai-agent.openapi.yaml), [이벤트 스키마 초안](contracts/events/schemas/)을 참고하세요.

## Gateway

`POST /api/v1/internal/ai/inferences`(`createAiInference`)는 `ai.inference:invoke` scope를 가진 서비스 토큰만 받습니다. 처리 순서는 다음과 같습니다.

1. 필수 입력 `input`과 선택 필드 `systemInstruction`, `userContext`를 각각 검증합니다. 각 필드는 제공 시 유니코드 코드포인트 기준 1~8,000자입니다. 검증에 실패하면 400을 반환하고 저장하지 않습니다.
2. Agent 모듈에 작업의 실행 허가를 확인합니다. 거부되면 403, 확인할 수 없으면 503입니다. 둘 다 저장하지 않습니다.
3. 멱등키를 확인합니다. 키는 호출 서비스와 operation에 귀속되며 24시간(D-C09) 보존합니다. 같은 본문은 최초 확정 응답을 그대로 재현하고, 본문이 다르면 422, 실행 중이면 409 `IDEMPOTENCY_REQUEST_IN_PROGRESS`입니다.
4. 호출 한도를 적용합니다. 에이전트당 동시 실행 1과 분당 호출 수(에이전트·호출 서비스·기능)는 설정값입니다. 초과하면 429 `RATE_LIMITED`와 `Retry-After`를 반환합니다.
5. 공급자 호출 직전에 실행 허가와 펜스(활동 기간·허가 만료·에이전트 버전·Kill Switch 세대)를 다시 검사합니다. 차단·만료·변경·장애 시 공급자를 호출하지 않고 멱등키를 해제하며 분당 호출 한도를 복구합니다.
6. 기한 안에서 공급자를 호출합니다. 성공, 공급자 실행 후 실패(503), 실행 시작 후 기한 초과(504)는 계측(`inference_attempt`), 감사(`inference_audit`), 멱등 완료(`inference_idempotency`)를 한 트랜잭션으로 저장하고 재현합니다. 공급자가 시작되지 않은 503·504는 저장하지 않으므로 같은 키로 다시 실행할 수 있습니다.

`mock:fixture-v1`은 입력과 관계없이 `Mock inference completed.`와 토큰 `5/4/0/0`, 비용 0을 반환합니다. 시도별 사용량은 `inference_attempt`에 기록합니다. 감사 로그 `inference_audit`는 입력·출력 원문과 토큰을 담지 않으며, DB 트리거와 권한 분리로 `UPDATE`·`TRUNCATE`를 전면 차단하고 전용 정리 역할(`ai_gateway_audit_purger`)만 보존 기간(90일)이 지난 만료 행을 삭제할 수 있습니다.

## Agent

관리자 API(`/api/v1/admin/ai/**`)는 `ADMIN` 역할과 이번 인증의 MFA를 요구하며, 기능별로 scope를 분리합니다(`ai.agent:admin`, `ai.kill-switch:approve`, `ai.kill-switch:release`).

- `POST /api/v1/admin/ai/agents`: 등록. ACTIVE, version 1, `ai.agent.created.v1`
- `GET /api/v1/admin/ai/agents/{agentId}`
- `PUT /api/v1/admin/ai/agents/{agentId}/activity-period`: 승인된 새 설정 버전으로 연장. offline이고 현재 시각이 새 구간에 속하면 ACTIVE로 바꾸고 `ai.agent.reactivated.v1`을 냅니다. 같은 연장의 재시도는 아무것도 바꾸지 않습니다.
- `PUT /api/v1/admin/ai/agents/{agentId}/kill-switch`, `GET/PUT /api/v1/admin/ai/kill-switch`: 에이전트별·전역 Kill Switch. 중단은 `ai.agent:admin`으로 즉시 수행하며 세대(`generation`)를 올립니다. 해제는 해제 요청(`POST .../kill-switch/release-requests`) → 타인 승인(`POST /api/v1/admin/ai/kill-switch/release-requests/{approvalRef}/approve`, `ai.kill-switch:approve`, 자기 승인 차단) → 단발성 `approvalRef` 소비 해제(`ai.kill-switch:release`, 허용 사유 코드 필수, 세대 유지) 절차를 따릅니다. 모든 Kill Switch 변경은 append-only `ai_admin_audit`와 같은 트랜잭션에서 원자적으로 저장됩니다.
- `POST /api/v1/admin/ai/user-provisionings`, `GET /api/v1/admin/ai/user-provisionings?provisioningKey=`: AMC-U1 AI 사용자 프로비저닝(`ai.agent:admin`). 아래 [AMC-U1 프로비저닝](#amc-u1-프로비저닝) 참고. 에이전트 등록은 READY로 프로비저닝된 사용자만 받으며, 그 밖에는 409 `AI_USER_NOT_PROVISIONED`입니다.
- `GET /api/v1/internal/ai/tasks/{taskId}/inference-permit`: Gateway 전용(`ai.task:read`, 호출 클라이언트 `svc-ai-gateway`). `deadline`(활동 종료 시각 상한 반영)·`activeUntil`·`permitExpiresAt`·`agentVersion`·Kill Switch 세대를 반환합니다.

만료 작업은 활동 구간(UTC, 시작 포함·종료 제외)이 끝난 에이전트를 OFFLINE으로 바꾸고 `ai.agent.offline.v1`을 냅니다. 실행 허가는 만료 작업을 기다리지 않고 호출 시점의 상태와 시각을 다시 확인합니다. 상태 변경, `data.version` 증가, outbox 삽입은 한 트랜잭션입니다. 플랫폼 CloudEvent 봉투의 허용 목록에 `ai` 이름공간이 아직 없으므로 Kafka 발행은 기본적으로 꺼져 있습니다(`AI_AGENT_KAFKA_ENABLED=false`). 0원 가상 지급과 중복 지급 방지는 테스트 전용 격리 원장(`VirtualRewardE2eTest`)으로만 검증하며 실제 지급 경로는 포함하지 않습니다(D-V41-29).

## SAS 서비스 토큰

Agent와 Gateway는 서로, 그리고 auth·user 내부 API를 호출할 때 auth-service가 발급한 client_credentials 토큰을 씁니다(D-V41-27, AUTH_INTERFACE §7). 클라이언트와 scope는 auth-service에 이미 등록돼 있습니다(D-V41-42·43). 이 PR은 새 scope를 추가하지 않습니다.

| 클라이언트 | 대상 audience → scope |
| --- | --- |
| `svc-ai-agent` | `ai-gateway` → `ai.inference:invoke`, `auth-service` → `auth.ai-account:provision`, `user-service` → `user.ai-profile:write` |
| `svc-ai-gateway` | `ai-agent-service` → `ai.task:read` |

`ClientCredentialsTokenProvider`의 동작은 다음과 같습니다.

- `private_key_jwt`(RFC 7523)로 클라이언트를 인증합니다. assertion의 `aud`는 항상 `<issuer>/oauth2/token`이고 수명은 1분입니다. 개인 RSA JWK(`kid` 필수, 2048비트 이상)는 비밀 저장소에서 파일로 마운트하고, 공개키만 등록된 `jwks-uri`에 게시합니다.
- audience마다 토큰 하나를 캐시하고, 만료 60초 전(수명이 짧으면 수명의 절반 시점)에 갱신합니다. 같은 audience로 동시에 들어온 요청은 토큰 요청 한 번을 기다려 함께 씁니다(single-flight). 다른 audience끼리는 서로 막지 않습니다.
- 닫힌 실패(fail-closed): 토큰 엔드포인트 오류, 응답 이상(2xx 외 상태, 64KiB 초과, `Bearer`가 아닌 형식, b64token이 아닌 값, `expires_in` 누락, 요청과 다른 scope), 응답 본문을 읽다 연결이 끊기거나 멈춘 경우, assertion 서명 실패이면 `ServiceTokenUnavailable`을 던지고 호출을 보내지 않습니다. 갱신에 실패해도 아직 5초 넘게 유효한 토큰은 계속 쓰고, 실패한 뒤에는 `failure-backoff`(기본 5초) 동안 엔드포인트에 다시 요청하지 않습니다.
- `timeout`(기본 5초)은 연결부터 응답 본문을 다 읽을 때까지 토큰 요청 전체에 걸립니다. JDK `HttpRequest.timeout`은 응답 헤더까지만 적용되므로, 본문을 보내다 멈춘 엔드포인트가 audience 잠금을 쥔 채 호출자를 붙잡지 못하게 전체 기한을 따로 겁니다(`BoundedHttp`). auth·user 내부 API 호출도 같은 방식으로 `provisioning.timeout` 안에 본문까지 읽고, 본문은 64KiB까지만 읽습니다. Agent의 Gateway 추론 호출(`GatewayInferenceClient`)도 한 번 보낼 때마다 `gateway.timeout`(기본 15초, 실행 기한이 더 짧으면 남은 시간) 안에 본문까지 읽고, 본문은 `gateway.max-response-bytes`(기본 256KiB)까지만 읽습니다. 기한을 넘기면 응답 유실로 보고 같은 키로 재시도 규칙(503·504·유실만, 최대 2회)을 따르고, 상한을 넘긴 본문과 검증에 실패한 200 응답(UUIDv7 `inferenceId`·문자열 `output` 누락)은 해석하지 않고 `GATEWAY_RESPONSE_TOO_LARGE`·`GATEWAY_RESPONSE_INVALID` 실패로 돌려줍니다.
- 리소스 서버가 401을 돌려주면 그 토큰을 캐시에서 지웁니다(프로비저닝의 403은 아래 [AMC-U1 프로비저닝](#amc-u1-프로비저닝) 규칙에 따라 정해진 시도에서만 지웁니다). 새 토큰은 지운 토큰을 발급한 지 `reissue-interval`(기본 30초)이 지나야 요청하고, 그 전에는 닫힌 상태로 실패합니다. 그래서 401이 계속되더라도 토큰 재발급은 audience마다 30초에 한 번을 넘지 않습니다. 키 교체처럼 오래된 토큰이 거부되는 경우에는 바로 재발급합니다.
- 토큰, assertion, 응답 본문은 로그·예외 메시지·`toString`에 남기지 않습니다. 실패 로그에는 클라이언트, audience, 고정 사유 코드만 기록합니다. 리다이렉트는 따라가지 않습니다.
- JWK 경로를 지정하지 않으면 기존처럼 모든 외부 호출이 닫힌 상태로 실패합니다(`ServiceTokenProvider.UNCONFIGURED`).

운영 요구사항: `token-uri`와 auth·user 주소는 운영에서 `https`(또는 mTLS 메시)여야 합니다. JDK HTTP 클라이언트 진단 로그(`-Djdk.httpclient.HttpClient.log`, `jdk.internal.httpclient.*` DEBUG)는 `Authorization` 헤더와 assertion을 기록할 수 있으므로 켜지 않습니다.

## AMC-U1 프로비저닝

`POST /api/v1/admin/ai/user-provisionings`는 `provisioningKey`, `approvedConfigVersion`, `nickname`, `bio`(선택)를 받아 다음 순서로 AI 사용자를 만듭니다.

1. `ai_user_provisioning`에 키를 기록합니다(`ACCOUNT_PENDING`). 같은 키에 다른 프로필을 보내면 409 `AI_PROVISIONING_KEY_CONFLICT`입니다.
2. auth-service `POST /api/v1/internal/ai-accounts`(`provisioningKey` 멱등) → `accountId`를 저장합니다(`PROFILE_PENDING`).
3. user-service `PUT /api/v1/internal/ai-profiles/{accountId}`(`approvedConfigVersion` 멱등) → 응답의 `ready=true`·`actorKind=AI`·버전을 확인하고 `READY`로 바꿉니다.

원격 호출 동안 DB 트랜잭션을 잡지 않으며, 단계가 끝날 때마다 저장합니다. 대신 키를 처리하는 쪽(관리자 요청이든 재개 작업이든)은 먼저 그 행의 **임대**(`lease_token`, `leased_until`)를 얻고, 원격 단계마다 직전에 임대를 연장하며, 모든 상태 저장은 임대를 아직 쥐고 있을 때만 성공합니다. 같은 키로 다시 요청해도 다른 쪽이 임대를 쥐고 있으면 원격 호출 없이 503 `AI_PROVISIONING_IN_PROGRESS`(`Retry-After` = 임대 만료까지)를 돌려줍니다. 따라서 같은 키가 동시에 두 번 처리되지 않습니다. 임대가 없으면 재시도 예정 시각이나 403 연속 횟수와 상관없이 바로 이어서 처리합니다.

| 결과 | 분류 | 처리 |
| --- | --- | --- |
| 토큰 없음(`SERVICE_TOKEN_UNAVAILABLE`), 연결 실패·시간 초과(`*_UNREACHABLE`, `*_TIMEOUT`), 401, 404, 429, 5xx, 해석할 수 없는 응답 | 일시 실패 | 실패 코드와 다음 시도 시각(10초부터 두 배씩, 최대 10분)을 기록하고 503 `AI_PROVISIONING_INCOMPLETE`(`Retry-After`) |
| 403 | 일시 실패, 상한 있음 | 같은 토큰으로 재시도합니다. 같은 단계에서 403이 `forbidden-retry-limit`(기본 3)번 연달아 나오면 재개 작업이 더는 재시도하지 않습니다(`suspended=true`, 503 `AI_PROVISIONING_SUSPENDED`) |
| (같은 키를 다른 쪽이 처리 중) | 대기 | 원격 호출 없이 503 `AI_PROVISIONING_IN_PROGRESS`(`Retry-After`) |
| 400, 409, 412, 422 | 확정 거부 | 키를 `FAILED`로 끝내고 실패한 단계를 `failedStep`에 남깁니다(409 `AI_PROVISIONING_REJECTED`) |

- 404는 라우팅·프록시 설정 오류나 배포 누락에서도 나오므로 확정 거부로 보지 않습니다. 프로필 단계에서 404를 확정 거부로 처리하면 계정만 남기 때문입니다.
- 403은 대부분 scope나 클라이언트 등록 오류라서 무한 재시도해도 풀리지 않습니다. 그렇다고 확정 실패로 끝내면 프로필 단계에서 계정만 남고, 설정을 고친 뒤에도 새 키로 계정을 하나 더 만들어야 합니다. 그래서 재시도에 상한을 두고, 상한에 이르면 키를 진행 중 상태로 멈춰 둡니다(suspended). 운영자가 설정을 고친 뒤 같은 요청을 다시 보내면 그 단계부터 이어서 처리합니다. 토큰을 얻지 못했거나 연결되지 않은 시도는 403 연속 횟수를 늘리지도 초기화하지도 않습니다.
- 403 한 번은 일시적일 수 있습니다(리소스 서버의 정책 캐시 갱신, 순차 배포 중). 토큰은 audience 단위로 공유되므로, 첫 403에 토큰을 버리면 같은 audience의 다른 키까지 재발급 간격(30초) 동안 `SERVICE_TOKEN_UNAVAILABLE`로 실패합니다. 그래서 첫 403에는 토큰을 유지한 채 백오프 뒤 재시도하고, **suspend 직전 마지막 자동 시도를 앞둔 403**(기본값이면 두 번째 403)부터 토큰을 버립니다. 그러면 마지막 자동 시도와 suspend 뒤 운영자의 재요청은 현재 클라이언트 등록(scope)으로 새로 발급한 토큰을 씁니다. 기본값 기준 흐름: 403(토큰 유지) → 10초 뒤 403(토큰 폐기) → 20초 뒤 새 토큰으로 마지막 시도 → 403이면 suspend.

재개 작업(`ai.agent.provisioning.resume-delay-ms`, 기본 15초)은 한 번에 최대 `batch-size`(기본 20)행을 처리하되, **행을 하나씩** 임대합니다. 재시도 시각이 지났고 아무도 임대하지 않은 행 하나를 `FOR UPDATE SKIP LOCKED`로 골라 임대하고, 그 행을 끝낸 다음에 다음 행을 임대합니다. 한 행이 실패해도(토큰을 못 얻은 경우 포함) 그 행만 일시 실패로 기록하고 다음 행을 계속 처리합니다. 결과를 기록하면 임대가 끝납니다. 예상하지 못한 오류(DB 등)가 나면 재개 작업은 같은 행을 곧바로 반복하지 않도록 임대가 만료될 때까지 기다리고, 관리자 요청은 운영자가 바로 다시 요청할 수 있게 임대를 반납합니다.

임대 기간(`AiUserProvisioner.rowLease`)은 임대를 연장한 순간부터 그 단계의 결과를 기록할 때까지의 최악 시간을 덮습니다. 기본값으로 90초입니다.

| 요소 | 값(기본) | 근거 |
| --- | --- | --- |
| 임대 연장 문장의 DB 연결 대기 | `provisioning.db-wait` = Hikari `connection-timeout`(30초) | 만료 시각은 문장을 실행하기 전에 계산하므로 연결을 기다린 만큼 임대가 줄어듭니다 |
| 서비스 토큰 | `service-client.timeout` × 2(10초) | 같은 audience의 앞 요청 한 번을 기다린 뒤 자기 요청을 보낼 수 있습니다. 둘 다 `BoundedHttp` 전체 기한입니다 |
| 원격 호출 | `provisioning.timeout`(5초) | 본문까지 포함한 전체 기한입니다 |
| 결과 기록 문장의 DB 연결 대기 | `provisioning.db-wait`(30초) | |
| 인스턴스 간 시계 차이 | `provisioning.clock-skew`(5초) | 다른 인스턴스는 자기 시계로 만료를 판단합니다. **모든 인스턴스는 NTP로 시계를 맞춰야 하며**, 시계 차이 알림 기준은 이 값보다 작아야 합니다 |
| 여유 | 10초 | 문장 실행, GC 정지, 스케줄링 지연 |

Hikari `connection-timeout`을 바꾸면 `provisioning.db-wait`도 같은 값을 따릅니다(`application.yml`에서 같은 설정을 참조). 계산을 넘겨 임대가 끝나더라도 저장 상태는 안전합니다. 다음 소유자가 임대를 가져가면 늦게 끝난 쪽의 기록은 거부되고(WARN `lease lost before the outcome was recorded`), 그쪽은 다음 단계를 진행하지 않습니다. 이때 생길 수 있는 일은 멱등한 원격 호출이 한 번 더 나가는 것뿐입니다.

### 계정만 남은 경우의 수동 정리

계정을 만든 뒤 프로필 단계가 확정 거부되면(예: 409 `USER_ACTOR_KIND_CONFLICT`, 400) auth-service에는 프로필 없는 ACTIVE AI 계정이 남습니다. 이 서비스는 계정을 자동으로 삭제하지 않습니다. 해당 키는 `status=FAILED`, `failedStep=PROFILE`, `userId`(= 남은 계정 ID)로 조회되고, 다음 ERROR 로그가 남습니다(비밀값 없음): `AI user provisioning failed after the account was created; account has no profile: key=… accountId=… code=…`.

1. 대상 찾기: `GET /api/v1/admin/ai/user-provisionings?provisioningKey=…`, 또는 DB에서 `SELECT provisioning_key, account_id, last_error_code, updated_at FROM ai_user_provisioning WHERE status = 'FAILED' AND failed_step = 'PROFILE';`
2. 원인 확인: `lastErrorCode`로 user-service에서 거부한 이유를 확인합니다(같은 ID의 사람 사용자, 설정 버전 충돌 등).
3. 계정 정리: auth-service 운영 절차에 따라 남은 `accountId`를 비활성화하거나 삭제합니다. 이 계정은 에이전트 등록에 쓸 수 없습니다(READY가 아니므로 409 `AI_USER_NOT_PROVISIONED`).
4. 다시 만들기: 원인을 고친 뒤 **새** `provisioningKey`로 요청합니다. `FAILED` 키는 다시 진행되지 않습니다.
5. 처리 내역(키, 계정 ID, 조치)을 운영 기록에 남깁니다.

### 운영 알림 기준

| 신호 | 기준 | 의미와 조치 |
| --- | --- | --- |
| ERROR `account has no profile` / `failed_step = 'PROFILE'` 행 | 1건 이상이면 즉시 | 프로필 없는 계정이 남았습니다. 위 수동 정리 절차를 따릅니다 |
| ERROR `suspended after repeated 403` / 조회 결과 `suspended=true` | 1건 이상이면 즉시 | `svc-ai-agent`의 scope·클라이언트 등록(`auth.ai-account:provision`, `user.ai-profile:write`)을 확인하고 고친 뒤 같은 요청을 다시 보냅니다 |
| WARN `Service token rejected by a resource server` | 같은 audience에서 5분 동안 3회 이상 | 리소스 서버가 토큰을 계속 거부합니다(401: 발급자·audience·키 설정 불일치, 프로비저닝의 반복 403: scope 등록). 재발급은 30초에 한 번으로 제한되므로 그동안 호출은 닫힌 상태로 실패합니다 |
| WARN `Service token request failed` | 같은 audience에서 5분 넘게 계속 | 토큰 엔드포인트 장애나 클라이언트 키 문제입니다. `reason`(`TOKEN_ENDPOINT_STATUS_*`, `TOKEN_ENDPOINT_TIMEOUT`, `TOKEN_ENDPOINT_UNREACHABLE`, `CLIENT_ASSERTION_FAILED` 등)을 봅니다 |
| `ACCOUNT_PENDING`·`PROFILE_PENDING` 행의 `attempts` | 6 이상(약 10분 넘게 미완료) | 원격 서비스 장애나 라우팅 오류(`*_STATUS_404`)일 수 있습니다. `lastErrorCode`를 확인합니다 |
| ERROR `AI user provisioning resume failed` | 1건 이상 | 예상하지 못한 오류(DB 등)입니다. 해당 행은 임대가 끝나면 다시 시도됩니다 |
| WARN `lease lost before the outcome was recorded` | 1건 이상 | 한 단계가 임대 기간(기본 90초)보다 오래 걸렸습니다. DB 연결 대기, 인스턴스 시계 차이(NTP), GC 정지를 확인합니다. 상태는 안전하지만 원격 호출이 중복됐을 수 있습니다 |

## 실행

Java 25, PostgreSQL 18이 필요합니다. 먼저 인접한 `platform-common` 저장소에서 CI에 고정된 리비전을 `./gradlew --no-daemon --max-workers=2 publishToMavenLocal`로 게시합니다.

감사 로그 권한 분리(D-V41-22·D-V41-28)를 위해 각 서비스는 **마이그레이션 소유자 / 최소 권한 앱 로그인 / 감사 정리 전용 로그인** 3개 계정을 분리합니다. 로컬 PostgreSQL 부트스트랩(`deploy/compose.local.yml`, `deploy/postgres/init-roles.sh`, `deploy/.env.example`)과 운영 설치 절차는 [DB 역할 분리 및 설치 가이드](docs/DATABASE_ROLES.md)를 참고하세요. 앱이 감사 테이블 소유자·superuser·정리 역할 권한으로 기동되면 `AuditDbPrivilegeGuard`가 기동을 즉시 실패시킵니다.

| 환경 변수 | 용도 |
| --- | --- |
| `AI_GATEWAY_DB_URL`, `AI_GATEWAY_DB_USER`, `AI_GATEWAY_DB_PASSWORD` | Gateway 최소 권한 런타임 앱 로그인(`ai_gateway_app` 멤버) |
| `AI_GATEWAY_MIGRATION_DB_USER`, `AI_GATEWAY_MIGRATION_DB_PASSWORD` | Gateway Flyway 마이그레이션 소유자(`ai_gateway_migrator`) |
| `AI_GATEWAY_AUDIT_PURGE_DB_URL`(선택), `AI_GATEWAY_AUDIT_PURGE_DB_USER`, `AI_GATEWAY_AUDIT_PURGE_DB_PASSWORD` | Gateway 90일 만료 감사 정리 전용 로그인(`ai_gateway_audit_purger` 멤버) |
| `AI_GATEWAY_JWT_ISSUER`, `AI_GATEWAY_JWT_JWK_SET_URI`(선택) | Gateway의 OIDC 발급자 |
| `AI_AGENT_BASE_URL` | Gateway가 실행 허가를 확인할 Agent 주소 |
| `AI_AGENT_DB_URL`, `AI_AGENT_DB_USER`, `AI_AGENT_DB_PASSWORD` | Agent 최소 권한 런타임 앱 로그인(`ai_agent_app` 멤버) |
| `AI_AGENT_MIGRATION_DB_USER`, `AI_AGENT_MIGRATION_DB_PASSWORD` | Agent Flyway 마이그레이션 소유자(`ai_agent_migrator`) |
| `AI_AGENT_AUDIT_PURGE_DB_URL`(선택), `AI_AGENT_AUDIT_PURGE_DB_USER`, `AI_AGENT_AUDIT_PURGE_DB_PASSWORD` | Agent 90일 만료 감사 정리 전용 로그인(`ai_agent_audit_purger` 멤버) |
| `AI_AGENT_JWT_ISSUER`, `AI_AGENT_JWT_JWK_SET_URI`(선택) | Agent의 OIDC 발급자 |
| `AI_GATEWAY_BASE_URL`, `AI_AGENT_KAFKA_BOOTSTRAP_SERVERS`, `AI_AGENT_KAFKA_ENABLED` | Gateway 주소, Kafka |
| `AI_AGENT_CLIENT_JWK_PATH`, `AI_AGENT_TOKEN_URI`(선택) | `svc-ai-agent` 개인 RSA JWK 파일 경로(비밀 저장소 마운트), 토큰 엔드포인트(기본 `<issuer>/oauth2/token`) |
| `AI_GATEWAY_CLIENT_JWK_PATH`, `AI_GATEWAY_TOKEN_URI`(선택) | `svc-ai-gateway` 개인 RSA JWK 파일 경로, 토큰 엔드포인트 |
| `AI_AGENT_AUTH_BASE_URL`, `AI_AGENT_USER_BASE_URL` | AMC-U1이 호출할 auth-service, user-service 주소 |

`./gradlew --no-daemon --max-workers=2 :gateway:bootRun` 또는 `:agent:bootRun`으로 시작합니다. 클라이언트 JWK 경로를 지정하지 않으면 서비스 토큰을 얻을 수 없으므로 Gateway와 Agent 사이의 호출과 AMC-U1 프로비저닝이 닫힌 상태로 실패합니다.

## 검증

Docker를 사용할 수 있는 환경에서 `./gradlew --no-daemon --max-workers=2 build`를 실행하면 3개 분리 DB 계정(마이그레이션 소유자·최소 권한 앱 로그인·감사 정리 로그인)으로 PostgreSQL 통합 테스트, 기동 시 소유자 권한 차단 테스트, ktlint, detekt, Kover 80% 검사를 실행합니다. 테스트는 JVM당 PostgreSQL 컨테이너 하나를 공유하며, `AI_TEST_JDBC_URL`과 `AI_TEST_JDBC_USER`를 지정하면 기존 DB를 사용합니다. 토큰은 테스트 프로세스 안의 임시 키로 서명합니다. SAS 연동은 테스트 토큰 엔드포인트(`TestTokenEndpoint`: client assertion 검증 후 테스트 발급자 키로 서명)와 JWKS로 토큰을 검증하는 auth·user·Gateway 대역으로 검증합니다(토큰 만료·갱신, 발급 실패, 동시 요청, 프로비저닝 재시도·재개). CI에서는 Secret scan도 별도로 실행합니다.

## 안내소와 대화 흠 정책 (DL-AI01)

Duet-D04·D75와 AMC §2를 따릅니다. 아래 수치는 모두 랩 가설값이라 `ai.agent.info-desk.*` 설정으로 바꿀 수 있고, 코드에는 기본값만 있습니다.

### 마을 시계와 교대 (Duet-D75)

- 마을 시계는 하나입니다. 기본 시간대는 `Asia/Seoul`이고 구간은 넷입니다: 06~07 새벽, 07~18 낮, 18~19 노을, 19~06 밤(`phase-starts`). 경계 계산에만 시간대를 쓰고 저장·비교·응답 시각은 UTC입니다. 각 구간은 시작 포함·종료 제외입니다.
- 낮 근무자(`DAY_KEEPER`)와 밤 근무자(`NIGHT_KEEPER`)가 교대합니다. 구간별 담당은 `phase-keepers`이고, 기본값은 새벽을 밤 근무자가, 노을을 낮 근무자가 이어서 맡는 것입니다. 그래서 교대는 07시와 19시에 일어납니다. 두 역할이 모두 근무를 맡아야 하며, 구간 순서나 경계가 맞지 않으면 기동에 실패합니다.
- 근무 에이전트와 캐릭터(`keepers.<역할>.agent-id`, `persona-key`)와 캐릭터 파일(`personas-path`, `AI_AGENT_PERSONAS_PATH`)은 비공개 운영 설정이라 저장소에 없습니다. 환경마다 주입하며, 주입되지 않으면 안내소는 503 `AI_INFO_DESK_UNSTAFFED`입니다. 테스트는 가짜 캐릭터만 씁니다.
- `GET /api/v1/ai/info-desk/shift`(사용자 토큰, `ai.info-desk:read`): 현재 구간, 근무 역할, 근무 AI 사용자 ID, 구간과 근무의 시작·끝(UTC).

### 대화 속 흠 정책 (Duet-D04)

- 허용: 말버릇, 기분, 같은 답변 안에서 바로 고치는 착각. 캐릭터 파일의 `flaws`에는 `VERBAL_TIC`, `MOOD`, `SELF_CORRECTED_SLIP`만 쓸 수 있습니다. 금지된 흠(`STAGED_FACT_ERROR`, `DEFERRED_ANSWER`, `FORGOTTEN_PROMISE`)이나 모르는 값이 있으면 기동에 실패하며, 오류 메시지에는 캐릭터 키와 규칙만 남깁니다.
- 안내소의 `PromptAssembler`는 서버가 만든 역할·캐릭터·흠 정책과 사실 자리표시자를 `systemInstruction`에 넣습니다. 사용자 메시지 원문은 `input`으로, JSON으로 인코딩한 인수인계 메모는 `userContext`로 분리해 보냅니다. 두 필드의 내용은 사용자 데이터로 취급합니다.

#### 사실은 자리표시자로만 (2026-12-25 결정)

정규식으로 한국어 숫자를 읽어 사실과 대조하던 방식은 쓰지 않습니다. 모델은 검증이 필요한 값을 직접 쓰지 않고, 서버가 발급한 자리표시자만 씁니다.

1. 서버는 이번 답변에 쓸 수 있는 사실(`Fact`)을 정합니다. 사실마다 이름, 설명, 값이 있습니다. 프롬프트의 `[FACTS]`에는 `{"{{price}}": "참가비(골드)"}`처럼 **자리표시자와 설명만** 넣고 값은 넣지 않습니다.
2. 자리표시자 이름은 `[a-z][a-z_]{0,31}`입니다(소문자와 밑줄, 숫자 없음). 모델은 `{{price}}`처럼 쓰고, 같은 자리표시자를 여러 번 써도 됩니다.
3. 모델 출력이 오면 서버(`DialogueOutputGuard`)는 NFKC로 정규화하고 보이지 않는 서식 문자(제로폭 공백 등)를 지운 뒤 차례로 검사합니다.
   - 서버가 이번 답변에 발급하지 않은 자리표시자, 형식이 틀린 자리표시자(`{{ price }}`, `{{Price}}`, `{price}`), 남은 `{`·`}` → `UNKNOWN_PLACEHOLDER`
   - 모델이 직접 쓴 숫자(아래 규칙) → `LITERAL_NUMBER`
   - 흠 정책 위반 → `STAGED_FACT_ERROR`, `DEFERRED_ANSWER`, `FORGOTTEN_PROMISE`
4. 모두 통과하면 서버가 자리표시자를 검증된 값으로 채웁니다. 형식은 서버가 정합니다.

| 값 종류 | 예 |
| --- | --- |
| `Gold` | `1,000G` |
| `Won` | `15,000원` |
| `Count` | `3개`, `2명` |
| `Percent` | `50%` |
| `Date` | `2026년 3월 10일` |
| `Time` (KST) | `19시`, `19시 30분` |
| `DateTime` (KST) | `2026년 12월 25일 19시 30분` |

#### "모델이 직접 쓴 숫자" 판정 규칙

자리표시자를 지운 뒤 다음 중 하나라도 있으면 막습니다. 숫자 값을 읽거나 사실과 대조하지 않습니다.

- 숫자 문자: 정규화 전후 어느 쪽이든 유니코드 숫자(아라비아·전각 `５`·원문자 `⑤`·`❺`·아랍-인도 `٥`·로마 `Ⅻ` 등)
- 한자 수사: `零〇一二三四五六七八九十百千万萬億兆` 및 갖은자(`壹貳參…`). `㊄` 같은 원문자 한자는 NFKC 뒤 `五`가 됩니다.
- 한글 수사 + 숫자 단위: 단어 첫머리의 한글 수사(한자어 `일이삼사오육칠팔구십백천만억조`, 고유어 `하나·한·둘·두·셋·세·석·넷·네·넉·다섯…아홉·열·스물…아흔`) 뒤에 공백 0~1개와 단위가 오면, **단위 뒤에 무엇이 오든** 막습니다(`열 시네요`, `세 개라고`, `오천 원보다`, `삼 일간`, `열 시반`).
  - 일반 단위(모든 수사와 결합): `원`, `G`(뒤에 영문자가 없을 때), `골드`, `%`, `퍼센트`, `프로`, `년`, `개월`, `월`, `주일`, `일`, `분`, `초`, `명`, `등`, `점`, `배`
  - 고유어 단위: `시`, `시간`, `달`, `개`, `장`, `번째`. 한국어에서 이 단위들은 고유어 수사(`두 시`, `세 개`, `한 달`)나 한자어 복합 수사(`십구 시`, `이십사 시간`, `백 개`)와 결합하고, 한자어 한 글자(`일`~`구`)와는 결합하지 않습니다. 그래서 한자어 한 글자 + 고유어 단위는 숫자로 보지 않습니다. 이 구조 하나로 존칭 `-시-`(`오시는`, `사시는`), `일시`, 지시어 `이 시간`·`이 달`·`이 개`·`이 장소`, `사 달라고`가 예외 사전 없이 통과합니다.
  - 예: `오천 원`, `천사백 원`, `만사천 원`, `일조 원`, `세 개`, `열두시`, `오월 칠일`, `이분`(이+분), `오일`(오+일)
- 월 이름 `유월`, `시월`
- 자리표시자 바로 뒤의 `반`(`{{handover}} 반` → 시각 변조)
- 일상어 예외 사전은 없습니다. `사원`, `이분`, `오일`, `만일`, `이 일은`, `이 점은`, `구분`, `이 원칙`, `두시면`처럼 수사+일반 단위(또는 고유어 수사+고유어 단위) 모양인 일상어는 막힙니다. `이 분`(2분), `이 일`(2일), `이 점`(2점)처럼 실제로 숫자로 쓰이는 형태라, 풀면 틀린 숫자가 통과합니다. 막히면 대체 답변이 나갈 뿐 잘못된 사실이 나가지는 않습니다.

#### 흠 정책과 자리표시자

- `아니야`·`아니에요`·`아뇨`·`아닌데`는 답변 첫머리가 아닐 때만 정정 표현으로 봅니다(`{{price}}야. 아, 아니야! {{fee}}야`는 보류, `아니에요, 참가비는 {{price}}예요`는 통과).
- 허용된 흠(말버릇, 기분, 같은 답변 안에서 바로 고치는 착각)은 사실이 없는 답변에서만 허용됩니다.
- `STAGED_FACT_ERROR`: 자리표시자를 쓰거나, 숫자를 직접 쓰거나, 날짜·규칙·보상·판결·가격을 말하는 답변에서 스스로 고치는 표현이 있으면 보류합니다. 서버가 발급한 값끼리 바꿔 말하는 연출(`{{price}}야. 아, 아니 {{fee}}!`)도 금지입니다.
- 모델은 숫자를 쓸 수 없으므로 틀린 값을 지어낼 수 없습니다. 답변에 나오는 값은 서버가 고른 값뿐입니다.
- `DEFERRED_ANSWER`: "나중에 알려 줄게", "확인해 보고 다시 알려줄게" 같은 답 미루기.
- `FORGOTTEN_PROMISE`: "깜빡했어", "까먹었어" 같은 약속 깜빡하기 연출.
- 보류된 답변은 `InfoDeskReply.Held`로 사유 코드만 반환하고 원문은 남기지 않습니다.

#### 남은 위험

- **단위 없는 한글 수사는 막지 않습니다.** `참가비는 오천이야`, `오늘만 오만이야`, `남은 자리는 하나야`, `한번만 할 수 있어`, `총 다섯 번이야`(`번`은 `이번` 때문에 단위 목록에 없음)는 통과합니다. 이런 문장은 프롬프트 지시로만 막습니다. 테스트(`residual risk`)가 이 동작을 고정합니다.
- 단어 중간에 붙은 수사(`참가비는오천원`처럼 띄어쓰기 없는 문장)는 단어 첫머리가 아니라서 막지 않습니다.
- `영`·`공`(0)은 수사 목록에 없습니다(`영원`, `공원`).
- 모델이 발급된 자리표시자를 엉뚱한 자리에 쓰는 것(`마감은 {{price}}야`)은 막지 못합니다.
- 한자어 한 글자 + 고유어 단위(`오 시`, `삼 개`, `이 장`)는 통과합니다. 표준 표기는 `다섯 시`, `세 개`, `두 장`이라 모델이 쓸 가능성은 낮지만 0은 아닙니다. 테스트(`residual risk`)가 이 동작을 고정합니다.
- 순위 `위`, 개략수(`서너 개`, `대여섯 개`, `예닐곱 명`), 서수 `첫`·`제삼`, 고유어 날수(`이틀`, `사흘`, `열흘`)는 막지 않습니다.
- 서버가 채운 값 뒤의 조사는 모델이 고릅니다(`{{fee}}야` → `15,000원야`). 뜻은 바뀌지 않지만 어색할 수 있습니다.
- 가드는 일부러 엄격합니다. 3차 리뷰의 일상 문장 40건 중 39건이 통과합니다(`사원 앞에서…` 보류). 4차 리뷰의 안내소 표현 20건 중 15건(75%)이 통과합니다(`이분이`, `이 일은`, `이 점은`, `만일을`, `구분이` 보류). 실모델을 붙이면 보류율을 보고 프롬프트 유도나 1회 재시도로 흡수합니다.
- 모델은 Mock(`mock:fixture-v1`)만 씁니다(D-V41-21). 유료 모델은 호출하지 않습니다.

### 교대 인수인계 메모

- 유저가 동의한 항목만 담습니다. 항목은 `PREFERRED_NAME`(부르는 이름), `OPEN_REQUEST`(이어서 도와줄 요청), `GUIDE_PROGRESS`(안내 진행 상황) 세 가지뿐입니다. 쓰기는 AMC §2의 전용 경로(`HandoffMemoService.handOver`)로만 하며, 항목 유형·출처(지금 근무 중인 에이전트)·대상(다음 근무)·동의·유효기간을 서버가 확인합니다.
- 유효기간: 메모는 넘겨받는 근무가 끝날 때 만료되고, 만료된 행은 정리 작업이 물리 삭제합니다. 전달은 넘겨받는 근무 시간에 그 근무자에게만 합니다.
- 삭제 경로:
  - 동의 철회(`DELETE /api/v1/ai/info-desk/handoff-consent`): 동의와 메모를 즉시 모두 삭제
  - 동의 범위 축소(`PUT .../handoff-consent`): 빠진 항목의 메모를 즉시 삭제
  - 메모 삭제(`DELETE /api/v1/ai/info-desk/handoff-memos`): 내 메모를 즉시 모두 삭제
  - 만료: 정리 작업이 삭제
- **기본값은 OFF입니다**(`handoff-memo.enabled=false`). AI가 유저에 대해 기억하는 내용의 보존 기간(Q-14)이 아직 정해지지 않았기 때문입니다. OFF인 동안에는 새 동의와 메모를 저장하지 않고 전달하지도 않습니다(409 `AI_HANDOFF_MEMO_DISABLED`). 조회와 삭제는 계속 동작하므로 유저는 언제든 남은 데이터를 보고 지울 수 있습니다. 켜더라도 메모는 넘겨받는 근무가 끝날 때까지만 남습니다. 메모를 전달할 수 있는 가장 짧은 기간입니다.
- 사용자 경로는 BFF가 전달한 사용자 토큰으로 호출자 자신(`sub`)의 데이터만 다룹니다. 조회는 `ai.info-desk:read`, 동의 변경과 삭제는 `ai.info-desk.handoff:write`입니다. 두 scope의 auth-service 등록은 DL-A01에서 합니다.

### AI 인상

옵트인한 유저에 대해 AI마다 인상(-10~+10)을 두고 말투와 잡담에만 반영합니다(Duet-D05, DL-AI02). 도움·규칙·보상·판정은 모두에게 같습니다.

- **기본값은 OFF입니다**(`ai.agent.impression.enabled=false`). 보존 기간(Q-14)이 정해지지 않았기 때문이며(D-V41-119), 정해지기 전에는 켜지 않습니다. OFF인 동안에는 동의를 받지 않고(409 `AI_IMPRESSION_DISABLED`), 집계·배치·프롬프트 반영을 하지 않습니다. 조회와 철회는 계속 동작합니다.
- 동의: `PUT /api/v1/ai/impressions/consent`로 명시적으로 동의한 유저만 대상입니다. 인상과 집계 행은 동의 행을 외래키로 참조하므로 동의 없이는 저장할 수 없습니다. `DELETE`로 철회하면 동의·인상·미반영 집계를 즉시 물리 삭제합니다.
- 집계: 날짜별 횟수만 저장하고 대화 내용은 저장하지 않습니다. `TALKED`는 안내소가 답변을 내보낼 때 셉니다. `UNFRIENDLY`는 `ImpressionService.record`가 받을 수 있지만, 무례함을 판정할 근거가 정해지지 않아 지금 호출하는 곳은 없습니다. 따라서 지금은 켜더라도 인상이 0 아래로 내려가지 않습니다.
- 배치: 마을 시계 기준으로 하루 한 번(00:10 KST) 끝난 날의 집계를 반영하고 지웁니다. 하루 변화는 최대 ±1입니다. 늦게 돌거나 다시 돌아도 결과가 같습니다.
- 단계: `거리 둠`·`보통`·`아는 사이`·`친한 사이`. 문턱은 설정 기본값을 쓰고, AI마다 비공개 캐릭터 파일의 `impressionThresholds`(`distantAt`·`familiarAt`·`closeAt`)로 바꿉니다. 유저는 `GET /api/v1/ai/impressions`로 자기 단계 단어만 봅니다. 숫자는 API·프롬프트·로그에 나가지 않습니다.
- 프롬프트: 서버가 쓴 말투 지시 한 줄만 넣습니다. 서버 사실(`[FACTS]`)이 있는 답변에는 넣지 않습니다.
- scope `ai.impression:read`·`ai.impression:write`는 아직 auth-service에 등록되지 않은 제안값입니다. 등록 전에는 아무도 이 경로를 호출할 수 없습니다.
- 가중치·문턱·하루 상한은 모두 가설값이며 `ai.agent.impression.*`에서 바꿉니다.
