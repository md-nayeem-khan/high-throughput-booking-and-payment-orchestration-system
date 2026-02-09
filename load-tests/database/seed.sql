-- Production-like volumes for EXPLAIN ANALYZE. Run per database after its migrations.
\set ON_ERROR_STOP on
\if :{?db_booking}
-- 2,000,000 bookings of 200,000 users over 90 days; 10 % made by 50 partners; a few hundred live holds
INSERT INTO bookings (id, user_id, inventory_item_id, quantity, status, status_reason, amount_minor, currency,
                      payment_attempts, payment_in_flight, expires_at, version, created_at, updated_at, created_by)
SELECT gen_random_uuid(),
       'user-' || (g % 200000),
       'item-' || (g % 10000),
       1 + g % 3,
       CASE WHEN g % 100 < 70 THEN 'CONFIRMED' WHEN g % 100 < 90 THEN 'EXPIRED' ELSE 'CANCELLED' END,
       NULL, 12900, 'USD', 1, false,
       now() - (g % 7776000) * interval '1 second' + interval '10 minutes',
       2,
       now() - (g % 7776000) * interval '1 second',
       now() - (g % 7776000) * interval '1 second',
       CASE WHEN g % 10 = 0 THEN 'partner-' || (g % 50) END
FROM generate_series(1, 2000000) g;
-- Live: 600 holds created in the last 5 minutes, 30 of them being paid, 20 queued
INSERT INTO bookings (id, user_id, inventory_item_id, quantity, status, amount_minor, currency, payment_in_flight,
                      expires_at, created_at, updated_at)
SELECT gen_random_uuid(), 'user-' || (g * 331 % 200000), 'item-' || (g % 10000), 1, 'PENDING_PAYMENT', 12900, 'USD',
       g % 20 = 0, now() + interval '10 minutes' - (g % 300) * interval '1 second',
       now() - (g % 300) * interval '1 second', now()
FROM generate_series(1, 600) g;
INSERT INTO bookings (id, user_id, inventory_item_id, quantity, status, created_at, updated_at)
SELECT gen_random_uuid(), 'user-' || (g * 7 % 200000), 'item-' || g, 1, 'QUEUED', now(), now()
FROM generate_series(1, 20) g;
-- 10 days of idempotency keys: 3,000,000, about 30 % older than 7 days (what the cleanup deletes)
INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, state, resource_id, lease_expires_at,
                              response_status, response_body, created_at)
SELECT 'user-' || (g % 200000), gen_random_uuid()::text, repeat('a', 64), 'COMPLETED', gen_random_uuid(), now(),
       201, '{"bookingId":"x"}', now() - (g % 864000) * interval '1 second'
FROM generate_series(1, 3000000) g;
ANALYZE;
\endif

\if :{?db_payment}
-- 1,500,000 payments, 85 % captured, over 90 days
INSERT INTO payments (id, booking_id, user_id, amount_minor, currency, status, version, created_at, updated_at)
SELECT gen_random_uuid(), gen_random_uuid(), 'user-' || (g % 200000), 12900, 'USD',
       CASE WHEN g % 100 < 85 THEN 'CAPTURED' WHEN g % 100 < 95 THEN 'DECLINED' ELSE 'REFUNDED' END, 3,
       now() - (g % 7776000) * interval '1 second', now() - (g % 7776000) * interval '1 second'
FROM generate_series(1, 1500000) g;
INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, state, resource_id, lease_expires_at,
                              response_status, response_body, created_at)
SELECT 'orchestrator', gen_random_uuid()::text, repeat('a', 64), 'COMPLETED', gen_random_uuid(), now(),
       201, '{"paymentId":"x"}', now() - (g % 864000) * interval '1 second'
FROM generate_series(1, 3000000) g;
ANALYZE;
\endif

\if :{?db_saga}
-- 1,500,000 sagas, all but a few hundred finished; 12 waiting for a person
INSERT INTO saga_instances (id, saga_type, booking_id, status, payload, version, next_action_at, created_at,
                            updated_at, completed_at, step_attempts)
SELECT gen_random_uuid(), 'BOOKING_PAYMENT', gen_random_uuid(),
       CASE WHEN g % 100 < 90 THEN 'COMPLETED' WHEN g % 100 < 97 THEN 'AUTH_FAILED' ELSE 'COMPENSATED' END,
       '{}', 5, now() - (g % 7776000) * interval '1 second', now() - (g % 7776000) * interval '1 second',
       now() - (g % 7776000) * interval '1 second',
       now() - (g % 7776000) * interval '1 second', 0
FROM generate_series(1, 1500000) g;
INSERT INTO saga_instances (id, saga_type, booking_id, status, payload, version, next_action_at, created_at,
                            updated_at, step_attempts)
SELECT gen_random_uuid(), 'BOOKING_PAYMENT', gen_random_uuid(),
       CASE WHEN g <= 12 THEN 'MANUAL_REVIEW' ELSE 'CAPTURING' END, '{}', 2,
       now() + (g % 60) * interval '1 second', now() - (g % 600) * interval '1 second',
       now() - (g % 600) * interval '1 second', 1
FROM generate_series(1, 400) g;
ANALYZE;
\endif

\if :{?db_inventory}
-- 10,000 items, 3,000,000 reservations, skewed: a few items are very popular
INSERT INTO inventory (item_id, name, total_capacity, reserved, sold, price_minor, currency, event_date)
SELECT 'item-' || g, 'Item ' || g, 1000000, 0, 0, 12900, 'USD', now() + interval '30 days'
FROM generate_series(0, 9999) g;
INSERT INTO inventory_reservations (id, item_id, booking_id, quantity, status, expires_at, created_at, updated_at)
SELECT gen_random_uuid(), 'item-' || (floor(10000 * power(random(), 3)))::int, gen_random_uuid(), 1,
       CASE WHEN g % 100 < 70 THEN 'CONFIRMED' ELSE 'RELEASED' END,
       now() - (g % 7776000) * interval '1 second', now() - (g % 7776000) * interval '1 second', now()
FROM generate_series(1, 3000000) g;
ANALYZE;
\endif
