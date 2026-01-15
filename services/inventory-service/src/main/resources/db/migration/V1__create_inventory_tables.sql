CREATE TABLE inventory (
    item_id         VARCHAR(100) PRIMARY KEY,
    name            VARCHAR(255) NOT NULL,
    total_capacity  INTEGER      NOT NULL CHECK (total_capacity >= 0),
    reserved        INTEGER      NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    sold            INTEGER      NOT NULL DEFAULT 0 CHECK (sold >= 0),
    price_minor     BIGINT       NOT NULL CHECK (price_minor >= 0),
    currency        CHAR(3)      NOT NULL DEFAULT 'USD',
    event_date      TIMESTAMPTZ  NOT NULL,
    version         BIGINT       NOT NULL DEFAULT 0,   -- optimistic lock for admin edits (ADR-004)
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_no_oversell CHECK (reserved + sold <= total_capacity)
);

CREATE TABLE inventory_reservations (
    id          UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    item_id     VARCHAR(100) NOT NULL REFERENCES inventory (item_id),
    booking_id  UUID         NOT NULL UNIQUE,   -- one hold per booking
    quantity    INTEGER      NOT NULL CHECK (quantity > 0),
    status      VARCHAR(20)  NOT NULL,
    expires_at  TIMESTAMPTZ  NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_reservation_status
        CHECK (status IN ('RESERVED', 'CONFIRMED', 'RELEASED', 'EXPIRED'))
);
CREATE INDEX idx_reservations_sweep ON inventory_reservations (expires_at) WHERE status = 'RESERVED';
CREATE INDEX idx_reservations_item ON inventory_reservations (item_id, status);
