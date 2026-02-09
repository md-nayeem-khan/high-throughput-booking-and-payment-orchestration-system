-- How much each item is booked, for the cache warm-up (docs/performance.md). Counting every
-- reservation on each start read the whole reservations table: 3 million rows, 2 to 10 seconds of
-- a database core, on every pod that starts. The view is computed once and refreshed by a job
-- (ItemPopularity, every 10 minutes), so the warm-up reads at most an index's worth of rows.
CREATE MATERIALIZED VIEW IF NOT EXISTS item_popularity AS
SELECT item_id,
       count(*)                                                     AS bookings,
       count(*) FILTER (WHERE created_at > now() - interval '7 days') AS recent_bookings,
       max(created_at)                                              AS last_booked_at
FROM inventory_reservations
GROUP BY item_id;

-- REFRESH ... CONCURRENTLY (which lets reads go on during the refresh) needs a unique index
CREATE UNIQUE INDEX IF NOT EXISTS uq_item_popularity ON item_popularity (item_id);
