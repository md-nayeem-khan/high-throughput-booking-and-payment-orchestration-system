-- Indexes found missing under production-like volumes (docs/performance.md, with the plans before
-- and after). On a large table, build them ahead of the release without blocking writes, and these
-- statements find them and do nothing:
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_bookings_user_page
--       ON bookings (user_id, created_at DESC, id DESC);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_idempotency_created ON idempotency_keys (created_at);
--   DROP INDEX CONCURRENTLY IF EXISTS idx_bookings_user_created;
-- (Not here: CONCURRENTLY waits for every open transaction, Flyway's own included.)

-- A user's bookings, newest first, in the order the API pages them (created_at, id): the page is
-- read from the index and stops at `limit`, with no sort. It replaces (user_id, created_at DESC),
-- which also serves the hold-limit check, so the table keeps the same number of indexes.
CREATE INDEX IF NOT EXISTS idx_bookings_user_page ON bookings (user_id, created_at DESC, id DESC);
DROP INDEX IF EXISTS idx_bookings_user_created;

-- The hourly purge of keys older than seven days scanned the whole table (3 million rows: over a
-- minute, in one transaction). With the index each batch reads only the rows it deletes.
CREATE INDEX IF NOT EXISTS idx_idempotency_created ON idempotency_keys (created_at);
