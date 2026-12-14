# ai-agent-service

Team-JEGL의 AI Agent와 AI Gateway 저장소입니다. Kotlin, Spring Boot, PostgreSQL, Kafka를 사용합니다. D-V41-26에 따라 한 저장소에 두 모듈과 각각의 실행 진입점을 둡니다. 1차 구현은 Mock Provider만 사용합니다(D-V41-21). 실제 AI 공급자, 키, 외부 네트워크 호출은 없습니다.

| 모듈 | 역할 | 진입점 |
| --- | --- | --- |
| `shared` | 공통 Problem 응답, SAS 토큰 검증, UUID v7 도구 | 없음(라이브러리) |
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
- `GET /api/v1/internal/ai/tasks/{taskId}/inference-permit`: Gateway 전용(`ai.task:read`, 호출 서비스 `ai-gateway`). `deadline`(활동 종료 시각 상한 반영)·`activeUntil`·`permitExpiresAt`·`agentVersion`·Kill Switch 세대를 반환합니다.

만료 작업은 활동 구간(UTC, 시작 포함·종료 제외)이 끝난 에이전트를 OFFLINE으로 바꾸고 `ai.agent.offline.v1`을 냅니다. 실행 허가는 만료 작업을 기다리지 않고 호출 시점의 상태와 시각을 다시 확인합니다. 상태 변경, `data.version` 증가, outbox 삽입은 한 트랜잭션입니다. 플랫폼 CloudEvent 봉투의 허용 목록에 `ai` 이름공간이 아직 없으므로 Kafka 발행은 기본적으로 꺼져 있습니다(`AI_AGENT_KAFKA_ENABLED=false`). 0원 가상 지급과 중복 지급 방지는 테스트 전용 격리 원장(`VirtualRewardE2eTest`)으로만 검증하며 실제 지급 경로는 포함하지 않습니다(D-V41-29).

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

`./gradlew --no-daemon --max-workers=2 :gateway:bootRun` 또는 `:agent:bootRun`으로 시작합니다. 서비스 토큰 발급은 이번 범위가 아닙니다. 외부로 나가는 서비스 토큰 포트(`ServiceTokenProvider`)의 기본 구현은 항상 실패하므로, SAS 연동 전에는 Gateway와 Agent 사이의 호출이 닫힌 상태로 실패합니다. audience·scope 값은 SAS 등록 계약 전까지 자리표시자입니다.

## 검증

Docker를 사용할 수 있는 환경에서 `./gradlew --no-daemon --max-workers=2 build`를 실행하면 3개 분리 DB 계정(마이그레이션 소유자·최소 권한 앱 로그인·감사 정리 로그인)으로 PostgreSQL 통합 테스트, 기동 시 소유자 권한 차단 테스트, ktlint, detekt, Kover 80% 검사를 실행합니다. 테스트는 JVM당 PostgreSQL 컨테이너 하나를 공유하며, `AI_TEST_JDBC_URL`과 `AI_TEST_JDBC_USER`를 지정하면 기존 DB를 사용합니다. 토큰은 테스트 프로세스 안의 임시 키로 서명합니다. CI에서는 Secret scan도 별도로 실행합니다.
