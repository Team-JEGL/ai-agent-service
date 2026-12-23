-- Ownership of a provisioning row while its remote steps run. The resume worker and an admin request both take
-- the lease before calling auth/user, renew it before each step, and every state change is conditional on still
-- holding it. So one key is never worked on by two callers at once, and a caller whose lease ran out cannot
-- overwrite the state written by the next owner.
-- next_attempt_at keeps its meaning as the retry schedule; the lease is separate so an operator's repeated
-- request is not held back by the backoff, only by a caller that is working on the key right now.
ALTER TABLE ai_user_provisioning
    ADD COLUMN lease_token UUID,
    ADD COLUMN leased_until TIMESTAMPTZ,
    ADD CONSTRAINT ai_user_provisioning_lease_pair CHECK ((lease_token IS NULL) = (leased_until IS NULL));
