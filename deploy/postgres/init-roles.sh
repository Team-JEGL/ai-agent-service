#!/usr/bin/env bash
# Provisions separated PostgreSQL databases, NOLOGIN functional roles, and three least-privilege
# LOGIN accounts per service (migration owner, runtime app login, audit purger login).
#
# All passwords MUST be supplied via environment variables; no credentials are hardcoded.
# Usable both as a Docker PostgreSQL entrypoint script (/docker-entrypoint-initdb.d/01-init-roles.sh)
# and as a standalone DBA bootstrap script against an existing PostgreSQL instance.
set -euo pipefail

require_env() {
  local name="$1"
  if [[ -z "${!name:-}" ]]; then
    echo "ERROR: required environment variable '$name' is not set or empty." >&2
    exit 1
  fi
}

require_env AI_GATEWAY_MIGRATION_DB_PASSWORD
require_env AI_GATEWAY_DB_PASSWORD
require_env AI_GATEWAY_AUDIT_PURGE_DB_PASSWORD
require_env AI_AGENT_MIGRATION_DB_PASSWORD
require_env AI_AGENT_DB_PASSWORD
require_env AI_AGENT_AUDIT_PURGE_DB_PASSWORD

AI_GATEWAY_DB_NAME="${AI_GATEWAY_DB_NAME:-ai_gateway}"
AI_GATEWAY_MIGRATION_DB_USER="${AI_GATEWAY_MIGRATION_DB_USER:-ai_gateway_migrator}"
AI_GATEWAY_DB_USER="${AI_GATEWAY_DB_USER:-ai_gateway_app_login}"
AI_GATEWAY_AUDIT_PURGE_DB_USER="${AI_GATEWAY_AUDIT_PURGE_DB_USER:-ai_gateway_audit_purger_login}"

AI_AGENT_DB_NAME="${AI_AGENT_DB_NAME:-ai_agent}"
AI_AGENT_MIGRATION_DB_USER="${AI_AGENT_MIGRATION_DB_USER:-ai_agent_migrator}"
AI_AGENT_DB_USER="${AI_AGENT_DB_USER:-ai_agent_app_login}"
AI_AGENT_AUDIT_PURGE_DB_USER="${AI_AGENT_AUDIT_PURGE_DB_USER:-ai_agent_audit_purger_login}"

PSQL_BIN="${PSQL_BIN:-psql}"
PSQL_ADMIN_ARGS=(-v ON_ERROR_STOP=1)
if [[ -n "${POSTGRES_USER:-}" ]]; then
  PSQL_ADMIN_ARGS+=(--username "$POSTGRES_USER")
fi

provision_service() {
  local db_name="$1"
  local app_role="$2"
  local purger_role="$3"
  local migrator_user="$4"
  local migrator_password="$5"
  local app_user="$6"
  local app_password="$7"
  local purger_user="$8"
  local purger_password="$9"

  "$PSQL_BIN" "${PSQL_ADMIN_ARGS[@]}" --dbname postgres \
    -v db_name="$db_name" \
    -v app_role="$app_role" \
    -v purger_role="$purger_role" \
    -v migrator_user="$migrator_user" \
    -v migrator_password="$migrator_password" \
    -v app_user="$app_user" \
    -v app_password="$app_password" \
    -v purger_user="$purger_user" \
    -v purger_password="$purger_password" <<'SQL'
SELECT format('CREATE ROLE %I NOLOGIN', :'app_role')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'app_role')\gexec

SELECT format('CREATE ROLE %I NOLOGIN', :'purger_role')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'purger_role')\gexec

SELECT format(
    'CREATE ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD %L',
    :'migrator_user', :'migrator_password'
)
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'migrator_user')\gexec

SELECT format(
    'ALTER ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD %L',
    :'migrator_user', :'migrator_password'
)\gexec

SELECT format(
    'CREATE ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT PASSWORD %L',
    :'app_user', :'app_password'
)
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'app_user')\gexec

SELECT format(
    'ALTER ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT PASSWORD %L',
    :'app_user', :'app_password'
)\gexec

SELECT format(
    'CREATE ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT PASSWORD %L',
    :'purger_user', :'purger_password'
)
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'purger_user')\gexec

SELECT format(
    'ALTER ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT PASSWORD %L',
    :'purger_user', :'purger_password'
)\gexec

SELECT format('GRANT %I TO %I', :'app_role', :'app_user')\gexec
SELECT format('GRANT %I TO %I', :'purger_role', :'purger_user')\gexec
SELECT format('REVOKE %I FROM %I', :'purger_role', :'app_user')\gexec
SELECT format('REVOKE %I FROM %I', :'app_role', :'purger_user')\gexec

SELECT format('CREATE DATABASE %I OWNER %I', :'db_name', :'migrator_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'db_name')\gexec
SQL

  "$PSQL_BIN" "${PSQL_ADMIN_ARGS[@]}" --dbname "$db_name" \
    -v db_name="$db_name" \
    -v app_role="$app_role" \
    -v purger_role="$purger_role" \
    -v migrator_user="$migrator_user" \
    -v app_user="$app_user" \
    -v purger_user="$purger_user" <<'SQL'
SELECT format('ALTER DATABASE %I OWNER TO %I', :'db_name', :'migrator_user')\gexec
SELECT format('REVOKE CONNECT ON DATABASE %I FROM PUBLIC', :'db_name')\gexec
SELECT format('GRANT CONNECT ON DATABASE %I TO %I, %I, %I', :'db_name', :'migrator_user', :'app_user', :'purger_user')\gexec
SELECT format('ALTER SCHEMA public OWNER TO %I', :'migrator_user')\gexec
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
SELECT format('GRANT USAGE ON SCHEMA public TO %I, %I', :'app_role', :'purger_role')\gexec
SQL
}

provision_service \
  "$AI_GATEWAY_DB_NAME" \
  "ai_gateway_app" \
  "ai_gateway_audit_purger" \
  "$AI_GATEWAY_MIGRATION_DB_USER" \
  "$AI_GATEWAY_MIGRATION_DB_PASSWORD" \
  "$AI_GATEWAY_DB_USER" \
  "$AI_GATEWAY_DB_PASSWORD" \
  "$AI_GATEWAY_AUDIT_PURGE_DB_USER" \
  "$AI_GATEWAY_AUDIT_PURGE_DB_PASSWORD"

provision_service \
  "$AI_AGENT_DB_NAME" \
  "ai_agent_app" \
  "ai_agent_audit_purger" \
  "$AI_AGENT_MIGRATION_DB_USER" \
  "$AI_AGENT_MIGRATION_DB_PASSWORD" \
  "$AI_AGENT_DB_USER" \
  "$AI_AGENT_DB_PASSWORD" \
  "$AI_AGENT_AUDIT_PURGE_DB_USER" \
  "$AI_AGENT_AUDIT_PURGE_DB_PASSWORD"
