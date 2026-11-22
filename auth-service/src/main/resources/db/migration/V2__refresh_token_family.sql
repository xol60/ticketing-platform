-- Refresh-token families and revoke reasons.
--
-- family_id      Every token minted by rotating from one login shares the login's
--                family. Theft revokes one family (one device), not every session.
-- revoke_reason  Why the row was revoked. Reuse of a ROTATED or SUPERSEDED token is
--                suspicious; reuse of a LOGOUT / LOGOUT_ALL token is not. NULL on
--                rows revoked before this migration: their reason is unknown, so
--                reuse of them is refused without an alarm.
-- replaced_by_id The token this one was rotated into. Lets refresh tell "the
--                successor was never used" (lost response) from "the successor is in
--                use" (two holders).

ALTER TABLE refresh_tokens ADD COLUMN family_id      VARCHAR(36);
ALTER TABLE refresh_tokens ADD COLUMN revoke_reason  VARCHAR(20);
ALTER TABLE refresh_tokens ADD COLUMN replaced_by_id VARCHAR(36);

-- Existing rows: each is its own family.
UPDATE refresh_tokens SET family_id = id WHERE family_id IS NULL;
ALTER TABLE refresh_tokens ALTER COLUMN family_id SET NOT NULL;

CREATE INDEX IF NOT EXISTS idx_rt_family_id ON refresh_tokens (family_id);
