CREATE TABLE bookings (
    id                  UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             VARCHAR(100) NOT NULL,
    inventory_item_id   VARCHAR(100) NOT NULL,
    quantity            INTEGER      NOT NULL CHECK (quantity > 0),
    status              VARCHAR(30)  NOT NULL,
    status_reason       VARCHAR(50),
    amount_minor        BIGINT       NOT NULL CHECK (amount_minor > 0),   -- integer cents (ADR-012)
    currency            CHAR(3)      NOT NULL DEFAULT 'USD',
    payment_id          UUID,
    payment_attempts    SMALLINT     NOT NULL DEFAULT 0,
    payment_in_flight   BOOLEAN      NOT NULL DEFAULT false,
    expires_at          TIMESTAMPTZ  NOT NULL,
    version             BIGINT       NOT NULL DEFAULT 0,                  -- CAS guard
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_booking_status
        CHECK (status IN ('PENDING_PAYMENT', 'CONFIRMED', 'COMPLETED', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT chk_booking_payment_attempts CHECK (payment_attempts BETWEEN 0 AND 3)
);
CREATE INDEX idx_bookings_user_created ON bookings (user_id, created_at DESC);
CREATE INDEX idx_bookings_expiry ON bookings (expires_at) WHERE status = 'PENDING_PAYMENT';
CREATE INDEX idx_bookings_item ON bookings (inventory_item_id, status);

-- Append-only audit trail: one row per status change, written with the change itself
CREATE TABLE booking_history (
    id              BIGSERIAL   PRIMARY KEY,
    booking_id      UUID        NOT NULL REFERENCES bookings (id),
    from_status     VARCHAR(30),              -- NULL for the row written at creation
    to_status       VARCHAR(30) NOT NULL,
    reason          VARCHAR(50),
    booking_version BIGINT      NOT NULL,     -- bookings.version after the change
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (booking_id, booking_version)
);
