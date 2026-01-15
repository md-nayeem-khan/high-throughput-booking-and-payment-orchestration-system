-- One row per message to deliver
CREATE TABLE notifications (
    id         UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    event_id   UUID         NOT NULL,   -- source event
    user_id    VARCHAR(100) NOT NULL,
    booking_id UUID         NOT NULL,
    type       VARCHAR(30)  NOT NULL,
    channel    VARCHAR(10)  NOT NULL,
    recipient  VARCHAR(320) NOT NULL,   -- email address or phone number
    payload    JSONB        NOT NULL,   -- template variables
    status     VARCHAR(20)  NOT NULL DEFAULT 'PENDING',
    version    BIGINT       NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    sent_at    TIMESTAMPTZ,
    UNIQUE (event_id, channel),         -- one message per event and channel
    CONSTRAINT chk_notification_type
        CHECK (type IN ('BOOKING_CONFIRMED', 'BOOKING_CANCELLED', 'PAYMENT_FAILED')),
    CONSTRAINT chk_notification_channel CHECK (channel IN ('EMAIL', 'SMS')),
    CONSTRAINT chk_notification_status CHECK (status IN ('PENDING', 'SENT', 'FAILED'))
);
CREATE INDEX idx_notifications_user_created ON notifications (user_id, created_at DESC);
CREATE INDEX idx_notifications_booking ON notifications (booking_id);
CREATE INDEX idx_notifications_pending ON notifications (created_at) WHERE status = 'PENDING';

-- One row per delivery attempt
CREATE TABLE notification_log (
    id                  BIGSERIAL    PRIMARY KEY,
    notification_id     UUID         NOT NULL REFERENCES notifications (id),
    attempt             SMALLINT     NOT NULL CHECK (attempt > 0),
    outcome             VARCHAR(20)  NOT NULL,
    provider            VARCHAR(50)  NOT NULL,
    provider_message_id VARCHAR(255),
    error_message       VARCHAR(1000),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (notification_id, attempt),
    CONSTRAINT chk_notification_outcome CHECK (outcome IN ('SUCCESS', 'FAILED'))
);
