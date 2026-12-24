-- Info desk shift handoff (Duet-D75, AMC §2). Only item types the user agreed to are stored; the feature stays
-- off until the retention period is decided (Q-14). Rows are deleted, never soft-deleted: on withdrawal, on
-- narrowing consent, on the user's request and after expiry.

CREATE TABLE ai_info_desk_handoff_consent (
    user_id UUID PRIMARY KEY,
    item_types TEXT[] NOT NULL CHECK (
        cardinality(item_types) >= 1
        AND item_types <@ ARRAY['PREFERRED_NAME', 'OPEN_REQUEST', 'GUIDE_PROGRESS']::TEXT[]
    ),
    consented_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

-- One memo per user and item type; a newer handover replaces the older one. A memo lives until the end of the
-- shift it is handed to.
CREATE TABLE ai_info_desk_handoff_memo (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES ai_info_desk_handoff_consent (user_id) ON DELETE CASCADE,
    item_type TEXT NOT NULL CHECK (item_type IN ('PREFERRED_NAME', 'OPEN_REQUEST', 'GUIDE_PROGRESS')),
    content TEXT NOT NULL CHECK (length(content) BETWEEN 1 AND 1000),
    from_role TEXT NOT NULL CHECK (from_role IN ('DAY_KEEPER', 'NIGHT_KEEPER')),
    from_agent_id UUID NOT NULL,
    to_role TEXT NOT NULL CHECK (to_role IN ('DAY_KEEPER', 'NIGHT_KEEPER')),
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    UNIQUE (user_id, item_type),
    CHECK (expires_at > created_at),
    CHECK (from_role <> to_role)
);

CREATE INDEX ai_info_desk_handoff_memo_expiry_idx ON ai_info_desk_handoff_memo (expires_at);

GRANT SELECT, INSERT, UPDATE, DELETE ON ai_info_desk_handoff_consent, ai_info_desk_handoff_memo TO ai_agent_app;
