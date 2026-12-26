-- AI impressions of a user (Duet-D05, DL-AI02). Opt-in only; the feature stays off until the retention period is
-- decided (Q-14). Every row hangs off the user's consent, so nothing can be stored without it and withdrawing it
-- physically deletes everything at once. No conversation text is stored anywhere here.

CREATE TABLE ai_impression_consent (
    user_id UUID PRIMARY KEY,
    consented_at TIMESTAMPTZ NOT NULL
);

-- Per-day counts waiting for the daily batch, which deletes them as it applies them. signal_on is the village
-- clock's calendar day (KST by default).
CREATE TABLE ai_impression_signal (
    user_id UUID NOT NULL REFERENCES ai_impression_consent (user_id) ON DELETE CASCADE,
    agent_id UUID NOT NULL REFERENCES ai_agent (id),
    signal_on DATE NOT NULL,
    signal TEXT NOT NULL CHECK (signal IN ('TALKED', 'UNFRIENDLY')),
    occurrences BIGINT NOT NULL CHECK (occurrences > 0),
    PRIMARY KEY (user_id, agent_id, signal_on, signal)
);

CREATE TABLE ai_impression (
    user_id UUID NOT NULL REFERENCES ai_impression_consent (user_id) ON DELETE CASCADE,
    agent_id UUID NOT NULL REFERENCES ai_agent (id),
    score SMALLINT NOT NULL CHECK (score BETWEEN -10 AND 10),
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id, agent_id)
);

GRANT SELECT, INSERT, UPDATE, DELETE ON ai_impression_consent, ai_impression_signal, ai_impression TO ai_agent_app;
