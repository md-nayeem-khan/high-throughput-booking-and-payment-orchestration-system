-- The warehouse's tables over s3://booking-platform-warehouse (Athena / Glue; any engine that reads
-- Hive-partitioned Parquet). Partitions are found by projection: no crawler, no MSCK REPAIR.
-- docs/observability-production.md

CREATE EXTERNAL TABLE IF NOT EXISTS booking_platform.business_events (
  id          BIGINT,
  event_id    STRING,
  topic       STRING,
  record_key  STRING,
  event_type  STRING,     -- BookingCreated, PaymentCaptured, ...
  payload     STRING,     -- the event, as JSON
  occurred_at TIMESTAMP,
  recorded_at TIMESTAMP
)
PARTITIONED BY (dt STRING)
STORED AS PARQUET
LOCATION 's3://booking-platform-warehouse/events/warehouse.business-events/'
TBLPROPERTIES (
  'projection.enabled' = 'true',
  'projection.dt.type' = 'date',
  'projection.dt.format' = 'yyyy-MM-dd',
  'projection.dt.range' = '2026-01-01,NOW',
  'storage.location.template' = 's3://booking-platform-warehouse/events/warehouse.business-events/dt=${dt}/'
);

-- A redelivered event can be exported twice (at-least-once): count each event_id once
CREATE OR REPLACE VIEW booking_platform.events AS
SELECT * FROM (
  SELECT e.*, row_number() OVER (PARTITION BY event_id ORDER BY id) AS copy
  FROM booking_platform.business_events e
) WHERE copy = 1;

-- The business metrics per day: bookings, confirmations, cancellations, money taken and refunded
CREATE OR REPLACE VIEW booking_platform.daily_metrics AS
SELECT
  date(occurred_at) AS day,
  count_if(event_type = 'BookingCreated')   AS bookings_created,
  count_if(event_type = 'BookingConfirmed') AS bookings_confirmed,
  count_if(event_type = 'BookingCancelled') AS bookings_cancelled,
  CAST(count_if(event_type = 'BookingConfirmed') AS DOUBLE)
    / nullif(count_if(event_type = 'BookingCreated'), 0) AS conversion,
  sum(IF(event_type = 'PaymentCaptured', CAST(json_extract_scalar(payload, '$.amountMinor') AS BIGINT), 0))
    / 100.0 AS captured,
  sum(IF(event_type = 'PaymentRefunded', CAST(json_extract_scalar(payload, '$.amountMinor') AS BIGINT), 0))
    / 100.0 AS refunded,
  count(DISTINCT IF(event_type = 'BookingCreated', json_extract_scalar(payload, '$.userId'))) AS booking_users
FROM booking_platform.events
GROUP BY date(occurred_at);

-- The items booked most, per day
CREATE OR REPLACE VIEW booking_platform.daily_items AS
SELECT
  date(occurred_at) AS day,
  json_extract_scalar(payload, '$.itemId') AS item_id,
  count_if(event_type = 'BookingConfirmed') AS confirmed,
  sum(IF(event_type = 'BookingConfirmed', CAST(json_extract_scalar(payload, '$.quantity') AS BIGINT), 0)) AS units
FROM booking_platform.events
WHERE event_type IN ('BookingCreated', 'BookingConfirmed')
GROUP BY 1, 2;
