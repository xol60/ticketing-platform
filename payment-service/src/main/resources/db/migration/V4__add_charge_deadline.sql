-- V4: the charge deadline, and the watchdog also finishing cancelled payments.
--
-- status was VARCHAR(20), but 'CANCELLATION_REQUESTED' has 22 characters: V2 let
-- the CHECK accept it without widening the column, so every cancel of a PENDING
-- payment failed on UPDATE. PaymentCommandConsumer logs and acks on error, so the
-- cancel was lost; the watchdog then charged and the saga refunded.
ALTER TABLE payments
    ALTER COLUMN status TYPE VARCHAR(32);
--
-- charge_deadline: end of the ticket's hold (PaymentChargeCommand.chargeDeadline).
--   The watchdog starts no charge attempt after it and fails the payment instead
--   (TICKET_HOLD_EXPIRED), so nobody is charged for a ticket that was released.
--   NULL = no deadline (commands sent before this column existed).
ALTER TABLE payments
    ADD COLUMN IF NOT EXISTS charge_deadline TIMESTAMPTZ;

-- The watchdog now also picks up CANCELLATION_REQUESTED rows: a cancel that
-- arrives while no gateway call is in flight is finished by the watchdog (no
-- charge, FAILED). Before, such a row was never picked up again and stayed
-- CANCELLATION_REQUESTED for good. The partial index follows the new query.
DROP INDEX IF EXISTS idx_payments_retry_due;
CREATE INDEX idx_payments_retry_due
    ON payments (next_retry_at)
    WHERE status IN ('PENDING', 'CANCELLATION_REQUESTED');
