-- A partner books for its customers: user_id is the customer, created_by the partner. Null when
-- the customer booked for themselves. Nullable without a default, so adding it rewrites nothing.
ALTER TABLE bookings ADD COLUMN IF NOT EXISTS created_by VARCHAR(100);

-- A partner's bookings, newest first. Partial: only partner bookings are in it.
-- Building it here locks writes to bookings while it is built. On a large table, build it ahead
-- of the release without blocking writes, and this statement finds it and does nothing:
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_bookings_created_by
--       ON bookings (created_by, created_at DESC, id DESC) WHERE created_by IS NOT NULL;
-- (Not here: CONCURRENTLY waits for every open transaction, Flyway's own included.)
CREATE INDEX IF NOT EXISTS idx_bookings_created_by
    ON bookings (created_by, created_at DESC, id DESC) WHERE created_by IS NOT NULL;
