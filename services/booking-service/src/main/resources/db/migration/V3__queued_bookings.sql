-- A booking accepted while inventory is unreachable is QUEUED: it has no hold, so no price and no
-- deadline yet. A sweep reserves it later, which prices it and moves it to PENDING_PAYMENT.
ALTER TABLE bookings ALTER COLUMN amount_minor DROP NOT NULL;
ALTER TABLE bookings ALTER COLUMN currency DROP NOT NULL;
ALTER TABLE bookings ALTER COLUMN expires_at DROP NOT NULL;

ALTER TABLE bookings DROP CONSTRAINT chk_booking_status;
ALTER TABLE bookings ADD CONSTRAINT chk_booking_status
    CHECK (status IN ('QUEUED', 'PENDING_PAYMENT', 'CONFIRMED', 'COMPLETED', 'CANCELLED', 'EXPIRED'));

-- Only a queued booking may lack a price and a deadline
ALTER TABLE bookings ADD CONSTRAINT chk_booking_priced
    CHECK (status IN ('QUEUED', 'CANCELLED', 'EXPIRED')
           OR (amount_minor IS NOT NULL AND currency IS NOT NULL AND expires_at IS NOT NULL));

CREATE INDEX idx_bookings_queued ON bookings (created_at) WHERE status = 'QUEUED';
