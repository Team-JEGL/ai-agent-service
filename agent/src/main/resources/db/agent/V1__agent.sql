-- Dedicated roles for append-only admin audit separation (Blocking 1 / D-V41-28).
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ai_agent_audit_purger') THEN
        CREATE ROLE ai_agent_audit_purger NOLOGIN;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ai_agent_app') THEN
        CREATE ROLE ai_agent_app NOLOGIN;
    END IF;
END
$$;

-- AI agent aggregate. version is the E1-D09 style data.version of ai.agent.events (monotonic per agent).
CREATE TABLE ai_agent (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL UNIQUE,
    config_version INT NOT NULL CHECK (config_version >= 1),
    status TEXT NOT NULL CHECK (status IN ('ACTIVE', 'OFFLINE')),
    active_from TIMESTAMPTZ NOT NULL,
    active_until TIMESTAMPTZ NOT NULL,
    kill_switch_engaged BOOLEAN NOT NULL DEFAULT FALSE,
    kill_switch_reason TEXT,
    kill_switch_generation BIGINT NOT NULL DEFAULT 0 CHECK (kill_switch_generation >= 0),
    kill_switch_changed_by UUID,
    kill_switch_changed_at TIMESTAMPTZ,
    version BIGINT NOT NULL CHECK (version >= 1),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (active_until > active_from)
);

CREATE INDEX ai_agent_expiry_idx ON ai_agent (active_until) WHERE status = 'ACTIVE';

-- Global Kill Switch (D-V41-28). Exactly one row.
CREATE TABLE ai_kill_switch (
    id BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (id),
    engaged BOOLEAN NOT NULL DEFAULT FALSE,
    reason TEXT,
    generation BIGINT NOT NULL DEFAULT 0 CHECK (generation >= 0),
    changed_by UUID,
    changed_at TIMESTAMPTZ
);

INSERT INTO ai_kill_switch (id, engaged, generation) VALUES (TRUE, FALSE, 0);

-- Kill Switch release approvals (AMC §2: separate requester and approver, bound to generation, single-use).
CREATE TABLE ai_kill_switch_release_approval (
    id UUID PRIMARY KEY,
    scope_type TEXT NOT NULL CHECK (scope_type IN ('GLOBAL', 'AGENT')),
    agent_id UUID REFERENCES ai_agent (id),
    generation BIGINT NOT NULL CHECK (generation >= 1),
    reason_code TEXT NOT NULL,
    requested_by UUID NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    approved_by UUID,
    approved_at TIMESTAMPTZ,
    status TEXT NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'CONSUMED', 'REVOKED')),
    consumed_by UUID,
    consumed_at TIMESTAMPTZ,
    CHECK ((scope_type = 'GLOBAL' AND agent_id IS NULL) OR (scope_type = 'AGENT' AND agent_id IS NOT NULL)),
    CHECK (approved_by IS NULL OR approved_by <> requested_by)
);

CREATE INDEX ai_kill_switch_release_approval_scope_idx
    ON ai_kill_switch_release_approval (scope_type, agent_id, generation)
    WHERE status IN ('PENDING', 'APPROVED');

-- Execution tasks. The Gateway checks inference permission against these rows.
CREATE TABLE ai_task (
    id UUID PRIMARY KEY,
    agent_id UUID NOT NULL REFERENCES ai_agent (id),
    feature_key TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    deadline TIMESTAMPTZ NOT NULL
);

-- Transactional outbox for ai.agent.events.
CREATE TABLE ai_agent_outbox (
    id UUID PRIMARY KEY,
    sequence_number BIGINT GENERATED ALWAYS AS IDENTITY,
    partition_key UUID NOT NULL,
    event_type TEXT NOT NULL,
    aggregate_version BIGINT NOT NULL,
    payload TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    published_at TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (partition_key, aggregate_version)
);

CREATE INDEX ai_agent_outbox_pending_idx
    ON ai_agent_outbox (sequence_number)
    WHERE published_at IS NULL;

-- Append-only admin audit (V41-C2 / D-V41-28: 90-day retention, dedicated purger role only, TRUNCATE blocked).
CREATE TABLE ai_admin_audit (
    id UUID PRIMARY KEY,
    occurred_at TIMESTAMPTZ NOT NULL,
    actor_type TEXT NOT NULL,
    actor_id UUID NOT NULL,
    action TEXT NOT NULL,
    target_namespace TEXT NOT NULL,
    target_type TEXT NOT NULL,
    target_id TEXT NOT NULL,
    reason_code TEXT NOT NULL,
    before_state TEXT,
    after_state TEXT,
    approval_ref UUID,
    requested_by UUID,
    approved_by UUID,
    generation BIGINT,
    request_id UUID NOT NULL,
    correlation_id UUID NOT NULL
);

CREATE INDEX ai_admin_audit_time_idx ON ai_admin_audit (occurred_at);

-- Least-privilege runtime grants for ai_agent_app (non-owner, non-superuser).
GRANT SELECT, INSERT, UPDATE ON ai_agent, ai_kill_switch_release_approval, ai_agent_outbox TO ai_agent_app;
GRANT SELECT, UPDATE ON ai_kill_switch TO ai_agent_app;
GRANT SELECT, INSERT ON ai_task TO ai_agent_app;
GRANT USAGE, SELECT ON SEQUENCE ai_agent_outbox_sequence_number_seq TO ai_agent_app;

REVOKE ALL ON ai_admin_audit FROM PUBLIC;
GRANT SELECT, INSERT ON ai_admin_audit TO ai_agent_app;
REVOKE UPDATE, DELETE, TRUNCATE ON ai_admin_audit FROM ai_agent_app;
GRANT SELECT, DELETE ON ai_admin_audit TO ai_agent_audit_purger;
REVOKE INSERT, UPDATE, TRUNCATE ON ai_admin_audit FROM ai_agent_audit_purger;

CREATE FUNCTION ai_admin_audit_append_only() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE'
        AND current_user = 'ai_agent_audit_purger'
        AND OLD.occurred_at < CURRENT_TIMESTAMP - INTERVAL '90 days' THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'ai_admin_audit is append-only; delete requires ai_agent_audit_purger on rows older than 90 days';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER ai_admin_audit_append_only
    BEFORE UPDATE OR DELETE ON ai_admin_audit
    FOR EACH ROW EXECUTE FUNCTION ai_admin_audit_append_only();

CREATE FUNCTION ai_admin_audit_block_truncate() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'TRUNCATE is forbidden on ai_admin_audit';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER ai_admin_audit_block_truncate
    BEFORE TRUNCATE ON ai_admin_audit
    FOR EACH STATEMENT EXECUTE FUNCTION ai_admin_audit_block_truncate();
