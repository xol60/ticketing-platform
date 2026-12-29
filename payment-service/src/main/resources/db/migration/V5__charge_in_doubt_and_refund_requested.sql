-- V5: never lose track of money when a gateway call and our commit do not both succeed.
--
-- charge_in_doubt: set in the commit before a charge is sent, cleared in the one
--   that records the answer. Still set when a worker takes the row again: the
--   charge may have been made, so the worker finds out before anything else.
ALTER TABLE payments
    ADD COLUMN IF NOT EXISTS charge_in_doubt BOOLEAN NOT NULL DEFAULT FALSE;

-- REFUND_REQUESTED: we owe the buyer a refund that the gateway has not confirmed.
--   The workers keep asking until it does; only then is the payment REFUNDED.
ALTER TABLE payments
    DROP CONSTRAINT IF EXISTS chk_payment_status;
ALTER TABLE payments
    ADD CONSTRAINT chk_payment_status
        CHECK (status IN (
            'PENDING',
            'SUCCESS',
            'FAILED',
            'CANCELLATION_REQUESTED',
            'REFUND_REQUESTED',
            'REFUNDED'
        ));

-- The workers' query now also takes REFUND_REQUESTED rows. A partial index serves
-- a query only if it covers all its statuses; without this every idle poll would
-- read the whole table.
DROP INDEX IF EXISTS idx_payments_retry_due;
CREATE INDEX idx_payments_retry_due
    ON payments (next_retry_at)
    WHERE status IN ('PENDING', 'CANCELLATION_REQUESTED', 'REFUND_REQUESTED');
