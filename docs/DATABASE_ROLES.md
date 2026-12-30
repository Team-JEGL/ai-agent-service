# 감사 로그 DB 역할 분리 및 설치 가이드

`ai-gateway`와 `ai-agent-service`는 D-V41-22·D-V41-28(append-only 감사 로그, 권한 분리, 90일 보존)을 충족하기 위해 서비스마다 PostgreSQL 로그인 계정을 **셋으로 분리**합니다.

## 1. 계정 및 권한 매트릭스

| 구분 | Gateway 계정(예시) | Agent 계정(예시) | 속성 | 감사 테이블 권한 | 비고 |
| --- | --- | --- | --- | --- | --- |
| 마이그레이션 소유자 | `ai_gateway_migrator` | `ai_agent_migrator` (`r19_workflow` `ADMIN` 전용) | `NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT` | 테이블·스키마 소유 (`spring.flyway.*`) | Flyway 스키마 마이그레이션 전용. 앱 런타임 사용 금지 |
| 최소 권한 앱 로그인 | `ai_gateway_app_login` (`ai_gateway_app` 멤버) | `ai_agent_app_login` (`ai_agent_app`, `r19_runtime` 멤버) | `NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT` | `SELECT, INSERT` 전용 (`UPDATE`/`DELETE`/`TRUNCATE` 불가) | `spring.datasource.*` 런타임 전용. `public` 스키마 `CREATE` 없음 |
| 감사 정리 전용 로그인 | `ai_gateway_audit_purger_login` (`ai_gateway_audit_purger` 멤버) | `ai_agent_audit_purger_login` (`ai_agent_audit_purger` 멤버) | `NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT` | `SELECT, DELETE` 전용(90일 초과 만료 행만 트리거 통과, `INSERT`/`UPDATE`/`TRUNCATE` 불가) | `ai.*.audit.purge.*` 배치 정리 전용 |

> `ai_*_app`과 `ai_*_audit_purger`는 `NOLOGIN` 기능 역할이며, 사전 프로비저닝된 상태에서 Flyway(`V1__gateway.sql`, `V1__agent.sql`)가 실행되면 마이그레이션 소유자에게 `CREATEROLE` 권한이 필요하지 않습니다.

### 1-1. Agent 전용 추가 `NOLOGIN` 기능 역할

`deploy/postgres/init-roles.sh`는 `ai_agent` 데이터베이스에 한해 다음 네 개의 `NOLOGIN` 기능 역할을 추가로 사전 프로비저닝합니다. 이 역할들과 관련 권한은 `ai_agent` 쪽에만 부여되며, Gateway 계정(`ai_gateway_*`)에는 부여되지 않습니다.

| 역할 | 속성 | `ai_agent_migrator` | `ai_agent_app_login` | `ai_agent_audit_purger_login` | `ai_agent` DB `CONNECT` 및 `public` 스키마 `USAGE` |
| --- | --- | --- | --- | --- | --- |
| `r19_editor` | `NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS` | `REVOKE` | `REVOKE` | `REVOKE` | `CONNECT` + `public` `USAGE` (`CREATE` 없음) |
| `r19_workflow` | `NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS` | `ADMIN TRUE, INHERIT FALSE, SET FALSE` | `REVOKE` | `REVOKE` | `CONNECT` + `public` `USAGE` (`CREATE` 없음) |
| `r19_auditor` | `NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS` | `REVOKE` | `REVOKE` | `REVOKE` | `CONNECT` + `public` `USAGE` (`CREATE` 없음) |
| `r19_runtime` | `NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS` | `REVOKE` | `ADMIN FALSE, INHERIT TRUE, SET FALSE` | `REVOKE` | `public` `USAGE`만 (`CONNECT`는 서비스 로그인이 이미 보유) |

- 네 역할 중 이미 존재하는 역할에 `LOGIN`이나 상승된 속성이 켜져 있더라도, 스크립트를 다시 실행하면 `NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS`로 되돌립니다.
- `ai_agent_migrator`는 `r19_workflow`에 대해 `ADMIN TRUE, INHERIT FALSE, SET FALSE`만 가집니다(권한 상속이나 `SET ROLE` 전환 없이 역할 부여·회수 관리만 가능).
- `ai_agent_app_login`에는 `r19_runtime`만 `WITH ADMIN FALSE, INHERIT TRUE, SET FALSE`로 부여합니다. 잘못 부여된 역할 소속은 `pg_auth_members`의 부여자(`grantor`)별로 `REVOKE ... GRANTED BY ...`로 회수(`CASCADE` 미사용)한 뒤, 마지막에 금지된 멤버십(간접 소속 포함)이 남지 않았는지와 `ai_agent_migrator`의 `r19_workflow` `ADMIN OPTION` 보유 여부를 검증해 위반 시 실패합니다.
- `r19_editor`, `r19_workflow`, `r19_auditor`는 `ai_agent` DB의 `CONNECT`와 `public` 스키마 `USAGE` 권한을 가지며(`ai_gateway` DB에는 부여하지 않음), 서비스 로그인에는 부여하지 않고 후속 단계의 전용 로그인 계정에 할당합니다.

후속 마이그레이션 배포 전, `ai_agent_migrator` 계정에서 아래 점검 질의가 `true`이고 네 역할이 모두 `rolcanlogin = false`인지 확인할 수 있습니다.

```sql
SELECT pg_has_role(current_user, 'r19_workflow', 'MEMBER WITH ADMIN OPTION');

SELECT rolname, rolcanlogin
FROM pg_roles
WHERE rolname IN ('r19_editor', 'r19_workflow', 'r19_runtime', 'r19_auditor')
ORDER BY rolname;
```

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
   - 서비스별 3개 로그인 계정(마이그레이션 소유자, 앱 로그인, 감사 정리 로그인) 이름은 서로 모두 달라야 하며, `NOLOGIN` 기능 역할(`ai_*_app`, `ai_*_audit_purger`, `r19_editor`, `r19_workflow`, `r19_runtime`, `r19_auditor`) 및 같은 클러스터의 다른 서비스 로그인 계정과도 중복되면 안 됩니다.
2. PostgreSQL을 기동하면 `deploy/postgres/init-roles.sh`가 자동으로 DB(`ai_gateway`, `ai_agent`), `NOLOGIN` 기능 역할, 서비스별 3개 로그인 계정을 생성합니다.
   ```bash
   docker compose -f deploy/compose.local.yml --env-file deploy/.env up -d
   ```
   - 이미 초기화한 로컬 PostgreSQL 볼륨이 있으면 `/docker-entrypoint-initdb.d/01-init-roles.sh`가 자동으로 다시 실행되지 않습니다. 기존 볼륨을 유지한 채 후속 버전을 실행하려면 아래 명령으로 역할 준비 스크립트를 한 번 다시 실행하세요.
     ```bash
     docker compose -f deploy/compose.local.yml --env-file deploy/.env exec postgres bash /docker-entrypoint-initdb.d/01-init-roles.sh
     ```
3. 서비스 실행 시 환경변수로 3개 계정을 각각 전달합니다.
   - Gateway: `AI_GATEWAY_DB_URL`, `AI_GATEWAY_MIGRATION_DB_USER`/`PASSWORD`, `AI_GATEWAY_DB_USER`/`PASSWORD`, `AI_GATEWAY_AUDIT_PURGE_DB_USER`/`PASSWORD`
   - Agent: `AI_AGENT_DB_URL`, `AI_AGENT_MIGRATION_DB_USER`/`PASSWORD`, `AI_AGENT_DB_USER`/`PASSWORD`, `AI_AGENT_AUDIT_PURGE_DB_USER`/`PASSWORD`

## 4. 운영 설치 절차

1. **DBA 사전 부트스트랩**: 운영 PostgreSQL 관리자 세션에서 비밀 관리 저장소(Vault/KMS 등)가 생성한 비밀번호를 환경변수로 주입해 `deploy/postgres/init-roles.sh`를 실행하거나 동등한 SQL로 `ai_*_app`, `ai_*_audit_purger`, `r19_*` 기능 역할 및 3개 로그인 계정을 생성합니다.
   - **기존 환경 재실행 안내 (멱등성·비밀번호·데이터 보존)**: 이미 운영 중인 환경에서는 이 역할을 필요로 하는 다음 버전을 배포하기 전에 `deploy/postgres/init-roles.sh`를 먼저 다시 실행해야 합니다. 스크립트는 멱등하게 동작하며 기존 데이터베이스·스키마·테이블·데이터를 삭제하거나 변경하지 않습니다. 다만 실행할 때마다 각 로그인 계정의 비밀번호를 환경변수(`*_DB_PASSWORD`) 값으로 다시 설정(`ALTER ROLE ... PASSWORD ...`)하므로, 기존 환경에서 재실행할 때는 비밀 관리 저장소의 **현재 비밀번호 값을 그대로** 주입해야 실행 중인 서비스 연결이 끊기지 않습니다.
   - **계정 이름 분리 필수**: 서비스별 3개 로그인 계정(마이그레이션 소유자, 런타임 앱 로그인, 감사 정리 로그인) 이름은 서로 모두 달라야 하며, `NOLOGIN` 기능 역할(`ai_*_app`, `ai_*_audit_purger`, `r19_editor`, `r19_workflow`, `r19_runtime`, `r19_auditor`) 및 동일 클러스터의 타 서비스 로그인 계정과도 겹치지 않아야 합니다(예: 마이그레이션 계정과 감사 정리 계정이 같으면 정리 계정이 감사 테이블 소유자가 됨). `deploy/postgres/init-roles.sh`는 중복이 감지되면 `psql` 실행 전에 즉시 실패합니다.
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
