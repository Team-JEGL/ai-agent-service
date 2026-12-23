-- AMC-U1 AI user provisioning (auth-service account → user-service profile). One row per provisioningKey.
-- Each remote step is idempotent on the same key, so an interrupted row resumes from its recorded step.
CREATE TABLE ai_user_provisioning (
    provisioning_key TEXT PRIMARY KEY CHECK (provisioning_key ~ '^[A-Za-z0-9._:@/-]{1,128}$'),
    approved_config_version BIGINT NOT NULL CHECK (approved_config_version >= 1),
    nickname TEXT NOT NULL,
    bio TEXT,
    status TEXT NOT NULL CHECK (status IN ('ACCOUNT_PENDING', 'PROFILE_PENDING', 'READY', 'FAILED')),
    account_id UUID UNIQUE,
    attempts INT NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    -- Consecutive 403 answers for the current step; at the configured limit the resume worker stops retrying.
    forbidden_streak INT NOT NULL DEFAULT 0 CHECK (forbidden_streak >= 0),
    -- The step a FAILED row ended in. PROFILE means auth-service holds an AI account without a profile.
    failed_step TEXT CHECK (failed_step IN ('ACCOUNT', 'PROFILE')),
    last_error_code TEXT,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    ready_at TIMESTAMPTZ,
    CHECK (status <> 'ACCOUNT_PENDING' OR account_id IS NULL),
    CHECK (status NOT IN ('PROFILE_PENDING', 'READY') OR account_id IS NOT NULL),
    CHECK ((status = 'READY') = (ready_at IS NOT NULL)),
    CHECK ((status = 'FAILED') = (failed_step IS NOT NULL))
);

CREATE INDEX ai_user_provisioning_due_idx
    ON ai_user_provisioning (next_attempt_at)
    WHERE status IN ('ACCOUNT_PENDING', 'PROFILE_PENDING');

GRANT SELECT, INSERT, UPDATE ON ai_user_provisioning TO ai_agent_app;
