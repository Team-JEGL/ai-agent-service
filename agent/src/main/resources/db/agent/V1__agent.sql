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
    changed_by UUID,
    changed_at TIMESTAMPTZ
);

INSERT INTO ai_kill_switch (id, engaged) VALUES (TRUE, FALSE);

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
