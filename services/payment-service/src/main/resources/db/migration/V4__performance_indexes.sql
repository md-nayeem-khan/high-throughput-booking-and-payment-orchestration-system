-- Indexes found missing under production-like volumes (docs/performance.md, with the plans before
-- and after). On a large table, build them ahead of the release without blocking writes, and these
-- statements find them and do nothing:
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_payments_captured
--       ON payments (updated_at, id) WHERE status = 'CAPTURED';
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_idempotency_created ON idempotency_keys (created_at);
-- (Not here: CONCURRENTLY waits for every open transaction, Flyway's own included.)

-- The reconciliation reads captured payments in (updated_at, id) order, a page after its cursor.
-- Without it every run scanned and sorted the whole table (1.5 million rows: about a second).
-- Partial: only captured payments, the ones the reconciliation asks about.
CREATE INDEX IF NOT EXISTS idx_payments_captured ON payments (updated_at, id) WHERE status = 'CAPTURED';

-- The hourly purge of keys older than seven days scanned the whole table; with the index each
-- batch reads only the rows it deletes.
CREATE INDEX IF NOT EXISTS idx_idempotency_created ON idempotency_keys (created_at);
