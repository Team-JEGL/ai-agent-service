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

1. 입력 검증. 실패하면 400이며 저장하지 않습니다.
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
- 닫힌 실패(fail-closed): 토큰 엔드포인트 오류, 응답 이상(2xx 외 상태, 64KiB 초과, `Bearer`가 아닌 형식, b64token이 아닌 값, `expires_in` 누락, 요청과 다른 scope)이면 `ServiceTokenUnavailable`을 던지고 호출을 보내지 않습니다. 갱신에 실패해도 아직 5초 넘게 유효한 토큰은 계속 쓰고, 실패한 뒤에는 `failure-backoff`(기본 5초) 동안 엔드포인트에 다시 요청하지 않습니다. 리소스 서버가 401을 돌려주면 그 토큰을 캐시에서 지웁니다.
- 토큰, assertion, 응답 본문은 로그·예외 메시지·`toString`에 남기지 않습니다. 실패 로그에는 클라이언트, audience, 고정 사유 코드만 기록합니다. 리다이렉트는 따라가지 않습니다.
- JWK 경로를 지정하지 않으면 기존처럼 모든 외부 호출이 닫힌 상태로 실패합니다(`ServiceTokenProvider.UNCONFIGURED`).

운영 요구사항: `token-uri`와 auth·user 주소는 운영에서 `https`(또는 mTLS 메시)여야 합니다. JDK HTTP 클라이언트 진단 로그(`-Djdk.httpclient.HttpClient.log`, `jdk.internal.httpclient.*` DEBUG)는 `Authorization` 헤더와 assertion을 기록할 수 있으므로 켜지 않습니다.

## AMC-U1 프로비저닝

`POST /api/v1/admin/ai/user-provisionings`는 `provisioningKey`, `approvedConfigVersion`, `nickname`, `bio`(선택)를 받아 다음 순서로 AI 사용자를 만듭니다.

1. `ai_user_provisioning`에 키를 기록합니다(`ACCOUNT_PENDING`). 같은 키에 다른 프로필을 보내면 409 `AI_PROVISIONING_KEY_CONFLICT`입니다.
2. auth-service `POST /api/v1/internal/ai-accounts`(`provisioningKey` 멱등) → `accountId`를 저장합니다(`PROFILE_PENDING`).
3. user-service `PUT /api/v1/internal/ai-profiles/{accountId}`(`approvedConfigVersion` 멱등) → 응답의 `ready=true`·`actorKind=AI`·버전을 확인하고 `READY`로 바꿉니다.

원격 호출 동안 DB 트랜잭션을 잡지 않으며, 단계가 끝날 때마다 저장합니다. 토큰을 얻지 못했거나 네트워크 오류, 401·403·429·5xx, 해석할 수 없는 응답이면 실패 코드와 다음 시도 시각(10초부터 두 배씩, 최대 10분)을 기록하고 503 `AI_PROVISIONING_INCOMPLETE`(`Retry-After`)를 돌려줍니다. 같은 요청을 다시 보내거나 재개 작업(`ai.agent.provisioning.resume-delay-ms`, 기본 15초)이 기록된 단계부터 이어서 처리합니다. 재개 작업은 행을 임대(lease)해서 여러 인스턴스가 같은 행을 동시에 처리하지 않게 합니다. 400·404·409·412·422는 확정 거부로 보고 키를 `FAILED`로 끝냅니다(409 `AI_PROVISIONING_REJECTED`). 동시 요청이 겹쳐도 두 원격 API가 멱등이고 상태 전이가 조건부라서 계정은 하나만 생깁니다.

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
