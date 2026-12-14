# 감사 로그 DB 역할 분리 및 설치 가이드

`ai-gateway`와 `ai-agent-service`는 D-V41-22·D-V41-28(append-only 감사 로그, 권한 분리, 90일 보존)을 충족하기 위해 서비스마다 PostgreSQL 로그인 계정을 **셋으로 분리**합니다.

## 1. 계정 및 권한 매트릭스

| 구분 | Gateway 계정(예시) | Agent 계정(예시) | 속성 | 감사 테이블 권한 | 비고 |
| --- | --- | --- | --- | --- | --- |
| 마이그레이션 소유자 | `ai_gateway_migrator` | `ai_agent_migrator` | `NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT` | 테이블·스키마 소유 (`spring.flyway.*`) | Flyway 스키마 마이그레이션 전용. 앱 런타임 사용 금지 |
| 최소 권한 앱 로그인 | `ai_gateway_app_login` (`ai_gateway_app` 멤버) | `ai_agent_app_login` (`ai_agent_app` 멤버) | `NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT` | `SELECT, INSERT` 전용 (`UPDATE`/`DELETE`/`TRUNCATE` 불가) | `spring.datasource.*` 런타임 전용. `public` 스키마 `CREATE` 없음 |
| 감사 정리 전용 로그인 | `ai_gateway_audit_purger_login` (`ai_gateway_audit_purger` 멤버) | `ai_agent_audit_purger_login` (`ai_agent_audit_purger` 멤버) | `NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT` | `SELECT, DELETE` 전용(90일 초과 만료 행만 트리거 통과, `INSERT`/`UPDATE`/`TRUNCATE` 불가) | `ai.*.audit.purge.*` 배치 정리 전용 |

> `ai_*_app`과 `ai_*_audit_purger`는 `NOLOGIN` 기능 역할이며, 사전 프로비저닝된 상태에서 Flyway(`V1__gateway.sql`, `V1__agent.sql`)가 실행되면 마이그레이션 소유자에게 `CREATEROLE` 권한이 필요하지 않습니다.

## 2. 기동 시 권한 검증 (`AuditDbPrivilegeGuard`)

두 서비스는 기동 시 런타임 `spring.datasource` 계정에 대해 다음 조건을 검사하며 하나라도 위반하면 **기동을 즉시 실패**시킵니다.

- `SUPERUSER` 여부
- 감사 테이블(`inference_audit` / `ai_admin_audit`)의 소유자이거나 소유자 역할의 멤버인지 여부
- 전용 정리 역할(`ai_gateway_audit_purger` / `ai_agent_audit_purger`)의 멤버인지 여부 (또는 역할 미존재)
- 감사 테이블에 `UPDATE`, `DELETE`, `TRUNCATE` 권한 보유 여부
- 감사 테이블에 `INSERT` 권한 누락 여부

## 3. 로컬 개발 설치 (`deploy/compose.local.yml`)

비밀번호는 절대 파일에 하드코딩하지 않고 환경변수 또는 gitignore된 로컬 env 파일(`deploy/.env` 등)로만 주입합니다.

1. `deploy/.env.example`을 참고해 로컬 env 파일(저장소 외부 또는 gitignore된 `deploy/.env`)에 각 비밀번호를 설정합니다.
   - 서비스별 3개 로그인 계정(마이그레이션 소유자, 앱 로그인, 감사 정리 로그인) 이름은 서로 모두 달라야 하며, `NOLOGIN` 기능 역할(`ai_*_app`, `ai_*_audit_purger`) 및 같은 클러스터의 다른 서비스 로그인 계정과도 중복되면 안 됩니다.
2. PostgreSQL을 기동하면 `deploy/postgres/init-roles.sh`가 자동으로 DB(`ai_gateway`, `ai_agent`), `NOLOGIN` 기능 역할, 서비스별 3개 로그인 계정을 생성합니다.
   ```bash
   docker compose -f deploy/compose.local.yml --env-file deploy/.env up -d
   ```
3. 서비스 실행 시 환경변수로 3개 계정을 각각 전달합니다.
   - Gateway: `AI_GATEWAY_DB_URL`, `AI_GATEWAY_MIGRATION_DB_USER`/`PASSWORD`, `AI_GATEWAY_DB_USER`/`PASSWORD`, `AI_GATEWAY_AUDIT_PURGE_DB_USER`/`PASSWORD`
   - Agent: `AI_AGENT_DB_URL`, `AI_AGENT_MIGRATION_DB_USER`/`PASSWORD`, `AI_AGENT_DB_USER`/`PASSWORD`, `AI_AGENT_AUDIT_PURGE_DB_USER`/`PASSWORD`

## 4. 운영 설치 절차

1. **DBA 사전 부트스트랩**: 운영 PostgreSQL 관리자 세션에서 비밀 관리 저장소(Vault/KMS 등)가 생성한 비밀번호를 환경변수로 주입해 `deploy/postgres/init-roles.sh`를 실행하거나 동등한 SQL로 `ai_*_app`, `ai_*_audit_purger` 및 3개 로그인 계정을 생성합니다.
   - **계정 이름 분리 필수**: 서비스별 3개 로그인 계정(마이그레이션 소유자, 런타임 앱 로그인, 감사 정리 로그인) 이름은 서로 모두 달라야 하며, `NOLOGIN` 기능 역할(`ai_*_app`, `ai_*_audit_purger`) 및 동일 클러스터의 타 서비스 로그인 계정과도 겹치지 않아야 합니다(예: 마이그레이션 계정과 감사 정리 계정이 같으면 정리 계정이 감사 테이블 소유자가 됨). `deploy/postgres/init-roles.sh`는 중복이 감지되면 `psql` 실행 전에 즉시 실패합니다.
   - **비밀번호 안전 전달 (`psql -v` 금지)**: `psql -v password=...`처럼 명령행 인자로 비밀번호를 넘기면 `ps` 및 `/proc/<pid>/cmdline`에 노출되므로 사용하지 마세요. 비밀번호는 스코프가 제한된 환경변수(예: `PG_INIT_MIGRATOR_PASSWORD`, `PG_INIT_APP_PASSWORD`, `PG_INIT_PURGER_PASSWORD`) 또는 stdin으로 전달하고, `psql`(PostgreSQL 15+) 내부에서 `\getenv`로 읽은 뒤 `format('... PASSWORD %L', :'migrator_password')`로 인용해 작은따옴표·백슬래시·공백 등이 안전하게 처리되도록 합니다. `deploy/postgres/init-roles.sh`가 이 방식을 기본으로 사용합니다.
     ```bash
     PG_INIT_MIGRATOR_PASSWORD="$AI_GATEWAY_MIGRATION_DB_PASSWORD" \
     psql -v ON_ERROR_STOP=1 --dbname postgres -v migrator_user="$AI_GATEWAY_MIGRATION_DB_USER" <<'SQL'
     \getenv migrator_password PG_INIT_MIGRATOR_PASSWORD
     SELECT format(
       'ALTER ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD %L',
       :'migrator_user', :'migrator_password'
     )\gexec
     SQL
     ```
   - `ai_*_migrator`는 `NOSUPERUSER NOCREATEDB NOCREATEROLE`로 유지하고 해당 서비스 DB 및 `public` 스키마의 소유권만 부여합니다.
   - `REVOKE CREATE ON SCHEMA public FROM PUBLIC`을 유지하여 앱/정리 계정의 DDL 생성을 차단합니다.
2. **스키마 마이그레이션**: `spring.flyway.user`/`password`로 마이그레이션 소유자 자격증명만 연결해 Flyway를 실행합니다(또는 별도 마이그레이션 잡에서 실행하고 앱에서는 `spring.flyway.enabled=false`로 운영).
3. **애플리케이션 런타임**: `spring.datasource.*`에는 최소 권한 앱 로그인(`ai_*_app_login`)만 주입합니다. 소유자나 superuser 자격증명이 잘못 주입되면 기동 시 `AuditDbPrivilegeGuard`가 즉시 차단합니다.
4. **90일 만료 감사 정리**: 정리 전용 로그인(`ai_*_audit_purger_login`) 자격증명을 `AI_*_AUDIT_PURGE_DB_*`로 분리 주입합니다. 미설정 시 정리 작업은 fail-closed로 건너뜁니다.
