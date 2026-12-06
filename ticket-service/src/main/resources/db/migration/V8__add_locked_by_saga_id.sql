-- The saga that holds the ticket. order-service gives every order two separate
-- UUIDs (orderId, sagaId), so the watchdog cannot derive the saga from
-- locked_by_order_id: its TicketReleasedEvent has to carry this one, or the
-- saga finds no state for it and ignores the release.
ALTER TABLE tickets ADD COLUMN locked_by_saga_id VARCHAR(36);
