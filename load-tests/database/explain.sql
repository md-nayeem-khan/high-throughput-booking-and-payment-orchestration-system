-- The queries the services send on their hot paths and in their jobs, as EXPLAIN (ANALYZE, BUFFERS).
-- Each runs twice; docs/performance.md reports the second (warm cache) and notes the first.
-- Run per database with -v db_<name>=1 (run.sh does). Deletes are rolled back.
\set ON_ERROR_STOP on
\pset pager off
\if :{?db_booking}
\echo '### B1 hold limits, on every booking: BookingRepository.findHeldItemIds'
EXPLAIN (ANALYZE, BUFFERS) SELECT b.inventory_item_id FROM bookings b WHERE b.user_id = 'user-4242'
  AND (b.status = 'QUEUED' OR (b.status = 'PENDING_PAYMENT' AND (b.expires_at > now() OR b.payment_in_flight = true)));
EXPLAIN (ANALYZE, BUFFERS) SELECT b.inventory_item_id FROM bookings b WHERE b.user_id = 'user-4242'
  AND (b.status = 'QUEUED' OR (b.status = 'PENDING_PAYMENT' AND (b.expires_at > now() OR b.payment_in_flight = true)));
\echo '### B2 expiry sweep, every minute: findExpiredIds'
EXPLAIN (ANALYZE, BUFFERS) SELECT b.id FROM bookings b WHERE b.status = 'PENDING_PAYMENT' AND b.payment_in_flight = false
  AND (b.expires_at <= now() OR b.created_at <= now() - interval '5 minutes') ORDER BY b.created_at FETCH FIRST 100 ROWS ONLY;
EXPLAIN (ANALYZE, BUFFERS) SELECT b.id FROM bookings b WHERE b.status = 'PENDING_PAYMENT' AND b.payment_in_flight = false
  AND (b.expires_at <= now() OR b.created_at <= now() - interval '5 minutes') ORDER BY b.created_at FETCH FIRST 100 ROWS ONLY;
\echo '### B3 a partner page'
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM bookings WHERE created_by = 'partner-7' ORDER BY created_at DESC, id DESC LIMIT 50;
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM bookings WHERE created_by = 'partner-7' ORDER BY created_at DESC, id DESC LIMIT 50;
\echo '### B4 a user page'
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM bookings WHERE user_id = 'user-4242' ORDER BY created_at DESC, id DESC LIMIT 50;
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM bookings WHERE user_id = 'user-4242' ORDER BY created_at DESC, id DESC LIMIT 50;
\echo '### B5 idempotency cleanup, one batch (rolled back): IdempotencyStore.purge'
BEGIN;
EXPLAIN (ANALYZE, BUFFERS) DELETE FROM idempotency_keys WHERE ctid = ANY (ARRAY(SELECT ctid FROM idempotency_keys
  WHERE created_at < now() - interval '7 days' ORDER BY created_at LIMIT 5000));
ROLLBACK;
\endif

\if :{?db_payment}
\echo '### P1 reconciliation, first page: PaymentRepository.findCapturedAfter'
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM payments WHERE status = 'CAPTURED' AND updated_at < now() - interval '2 minutes'
  AND (updated_at, id) > ('1970-01-01T00:00:00Z', '00000000-0000-0000-0000-000000000000') ORDER BY updated_at, id LIMIT 100;
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM payments WHERE status = 'CAPTURED' AND updated_at < now() - interval '2 minutes'
  AND (updated_at, id) > ('1970-01-01T00:00:00Z', '00000000-0000-0000-0000-000000000000') ORDER BY updated_at, id LIMIT 100;
\echo '### P2 reconciliation, the page after its cursor'
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM payments WHERE status = 'CAPTURED' AND updated_at < now() - interval '2 minutes'
  AND (updated_at, id) > (now() - interval '1 hour', '00000000-0000-0000-0000-000000000000') ORDER BY updated_at, id LIMIT 100;
\echo '### P3 idempotency cleanup, one batch (rolled back)'
BEGIN;
EXPLAIN (ANALYZE, BUFFERS) DELETE FROM idempotency_keys WHERE ctid = ANY (ARRAY(SELECT ctid FROM idempotency_keys
  WHERE created_at < now() - interval '7 days' ORDER BY created_at LIMIT 5000));
ROLLBACK;
\endif

\if :{?db_saga}
\echo '### S1 saga metrics, every 15 s: waiting for a person'
EXPLAIN (ANALYZE, BUFFERS) SELECT count(*) FROM saga_instances WHERE status = 'MANUAL_REVIEW';
EXPLAIN (ANALYZE, BUFFERS) SELECT count(*) FROM saga_instances WHERE status = 'MANUAL_REVIEW';
\echo '### S2 saga metrics, every 15 s: in progress'
EXPLAIN (ANALYZE, BUFFERS) SELECT count(*) FROM saga_instances WHERE status NOT IN ('COMPLETED', 'COMPENSATED', 'AUTH_FAILED');
EXPLAIN (ANALYZE, BUFFERS) SELECT count(*) FROM saga_instances WHERE status NOT IN ('COMPLETED', 'COMPENSATED', 'AUTH_FAILED');
\echo '### S3 recovery sweep, every 15 s'
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM saga_instances WHERE status IN ('STARTED', 'AUTHORIZING', 'CONFIRMING_INVENTORY',
  'CONFIRMING_BOOKING', 'CAPTURING', 'COMPENSATING') AND next_action_at <= now() ORDER BY next_action_at LIMIT 50;
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM saga_instances WHERE status IN ('STARTED', 'AUTHORIZING', 'CONFIRMING_INVENTORY',
  'CONFIRMING_BOOKING', 'CAPTURING', 'COMPENSATING') AND next_action_at <= now() ORDER BY next_action_at LIMIT 50;
\echo '### S4 the active saga of a booking (saga start, reconciliation)'
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM saga_instances WHERE booking_id = (SELECT booking_id FROM saga_instances
  WHERE status = 'CAPTURING' LIMIT 1) AND status NOT IN ('COMPLETED', 'AUTH_FAILED', 'COMPENSATED', 'MANUAL_REVIEW') LIMIT 1;
\endif

\if :{?db_inventory}
\echo '### I1 cache warm-up: InventoryRepository.mostBooked(1000)'
EXPLAIN (ANALYZE, BUFFERS) SELECT i.* FROM inventory i LEFT JOIN item_popularity p ON p.item_id = i.item_id
  ORDER BY coalesce(p.recent_bookings, 0) DESC, coalesce(p.bookings, 0) DESC, i.item_id LIMIT 1000;
EXPLAIN (ANALYZE, BUFFERS) SELECT i.* FROM inventory i LEFT JOIN item_popularity p ON p.item_id = i.item_id
  ORDER BY coalesce(p.recent_bookings, 0) DESC, coalesce(p.bookings, 0) DESC, i.item_id LIMIT 1000;
\echo '### I2 the view refresh, every 10 minutes: ItemPopularity'
\timing on
REFRESH MATERIALIZED VIEW CONCURRENTLY item_popularity;
\endif
