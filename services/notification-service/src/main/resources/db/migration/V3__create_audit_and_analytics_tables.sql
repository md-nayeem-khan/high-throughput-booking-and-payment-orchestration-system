-- Append-only trail of every domain event, for explaining what happened to a booking
CREATE TABLE audit_log (
    id          BIGSERIAL    PRIMARY KEY,
    event_id    UUID         NOT NULL UNIQUE,       -- a repeated delivery finds its row here
    topic       VARCHAR(100) NOT NULL,
    record_key  VARCHAR(100),                       -- booking id, or the inventory item id
    event_type  VARCHAR(100) NOT NULL,
    payload     JSONB        NOT NULL,
    occurred_at TIMESTAMPTZ  NOT NULL,
    recorded_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_audit_log_key ON audit_log (record_key, occurred_at);
CREATE INDEX idx_audit_log_type ON audit_log (event_type, occurred_at);

-- Daily counts and money per event type
CREATE TABLE event_stats (
    day          DATE         NOT NULL,
    event_type   VARCHAR(100) NOT NULL,
    events       BIGINT       NOT NULL DEFAULT 0,
    amount_minor BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (day, event_type)
);
