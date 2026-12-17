-- Idempotency records. A key belongs to the authenticated caller and the operation (D-C09 retention).
CREATE TABLE inference_idempotency (
    caller_client_id TEXT NOT NULL,
    operation TEXT NOT NULL,
    idempotency_key UUID NOT NULL,
    request_hash TEXT NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('IN_PROGRESS', 'COMPLETED')),
    response_status INT,
    response_body TEXT,
    inference_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (caller_client_id, operation, idempotency_key),
    CHECK ((state = 'COMPLETED') = (response_status IS NOT NULL AND response_body IS NOT NULL))
);

CREATE INDEX inference_idempotency_expiry_idx ON inference_idempotency (expires_at);

-- Concurrency slots per agent (D-V41-28). A crashed holder's slot is reusable after its lease.
CREATE TABLE inference_slot (
    agent_id UUID NOT NULL,
    slot INT NOT NULL CHECK (slot >= 0),
    holder UUID NOT NULL,
    lease_expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (agent_id, slot)
);

-- Fixed one-minute call windows per bucket (agent, caller service, feature).
CREATE TABLE inference_rate_window (
    bucket TEXT NOT NULL,
    window_start TIMESTAMPTZ NOT NULL,
    calls INT NOT NULL CHECK (calls >= 0),
    PRIMARY KEY (bucket, window_start)
);

-- One row per provider attempt: usage and cost metering. Cost columns can express estimated,
-- reserved, confirmed and unconfirmed amounts with currency and price version; the mock records 0
-- with no currency and never creates a reservation.
CREATE TABLE inference_attempt (
    attempt_id UUID PRIMARY KEY,
    inference_id UUID,
    caller_client_id TEXT NOT NULL,
    agent_id UUID NOT NULL,
    task_id UUID NOT NULL,
    feature_key TEXT NOT NULL,
    provider TEXT NOT NULL,
    model_id TEXT NOT NULL,
    outcome TEXT NOT NULL CHECK (outcome IN ('SUCCEEDED', 'PROVIDER_UNAVAILABLE', 'TIMED_OUT')),
    started_at TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ NOT NULL,
    input_tokens INT NOT NULL DEFAULT 0,
    output_tokens INT NOT NULL DEFAULT 0,
    cached_input_tokens INT NOT NULL DEFAULT 0,
    reasoning_tokens INT NOT NULL DEFAULT 0,
    cost_state TEXT NOT NULL CHECK (cost_state IN ('NONE', 'ESTIMATED', 'RESERVED', 'CONFIRMED', 'UNCONFIRMED')),
    cost_amount_minor BIGINT NOT NULL DEFAULT 0,
    cost_currency TEXT,
    price_version TEXT
);

CREATE INDEX inference_attempt_agent_idx ON inference_attempt (agent_id, started_at);

-- Append-only inference audit (D-V41-28: 90-day retention). No input/output text, prompts or tokens.
CREATE TABLE inference_audit (
    id UUID PRIMARY KEY,
    occurred_at TIMESTAMPTZ NOT NULL,
    caller_client_id TEXT,
    task_id UUID,
    agent_id UUID,
    feature_key TEXT,
    model_id TEXT,
    inference_id UUID,
    trace_id TEXT NOT NULL,
    outcome TEXT NOT NULL,
    reason_code TEXT,
    http_status INT NOT NULL,
    duration_ms BIGINT,
    input_tokens INT,
    output_tokens INT,
    cached_input_tokens INT,
    reasoning_tokens INT,
    cost_amount_minor BIGINT
);

CREATE INDEX inference_audit_time_idx ON inference_audit (occurred_at);

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ai_gateway_audit_purger') THEN
        CREATE ROLE ai_gateway_audit_purger NOLOGIN;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ai_gateway_app') THEN
        CREATE ROLE ai_gateway_app NOLOGIN;
    END IF;
END
$$;

GRANT SELECT, INSERT, UPDATE, DELETE ON inference_idempotency, inference_slot, inference_rate_window TO ai_gateway_app;
GRANT SELECT, INSERT ON inference_attempt TO ai_gateway_app;

REVOKE ALL ON inference_audit FROM PUBLIC;
GRANT SELECT, INSERT ON inference_audit TO ai_gateway_app;
REVOKE UPDATE, DELETE, TRUNCATE ON inference_audit FROM ai_gateway_app;
GRANT SELECT, DELETE ON inference_audit TO ai_gateway_audit_purger;
REVOKE INSERT, UPDATE, TRUNCATE ON inference_audit FROM ai_gateway_audit_purger;

CREATE FUNCTION inference_audit_append_only() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE'
        AND current_user = 'ai_gateway_audit_purger'
        AND OLD.occurred_at < CURRENT_TIMESTAMP - INTERVAL '90 days' THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'inference_audit is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER inference_audit_append_only
    BEFORE UPDATE OR DELETE ON inference_audit
    FOR EACH ROW EXECUTE FUNCTION inference_audit_append_only();

CREATE FUNCTION inference_audit_block_truncate() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'inference_audit cannot be truncated';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER inference_audit_block_truncate
    BEFORE TRUNCATE ON inference_audit
    FOR EACH STATEMENT EXECUTE FUNCTION inference_audit_block_truncate();
