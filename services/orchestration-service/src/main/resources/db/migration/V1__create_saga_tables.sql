CREATE TABLE saga_instances (
    id               UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    saga_type        VARCHAR(50) NOT NULL DEFAULT 'booking_payment',
    booking_id       UUID        NOT NULL,
    payment_id       UUID        NOT NULL,
    status           VARCHAR(30) NOT NULL,
    expiry_requested BOOLEAN     NOT NULL DEFAULT false,
    payload          JSONB       NOT NULL,
    version          BIGINT      NOT NULL DEFAULT 0,   -- CAS guard: stale replies no-op
    next_action_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at     TIMESTAMPTZ,
    CONSTRAINT chk_saga_status CHECK (status IN (
        'STARTED', 'AUTHORIZING', 'CONFIRMING_INVENTORY', 'CONFIRMING_BOOKING', 'CAPTURING',
        'COMPLETED', 'AUTH_FAILED', 'COMPENSATING', 'COMPENSATED', 'MANUAL_REVIEW'))
);
-- At most one active saga per booking; MANUAL_REVIEW stays active to block new attempts
CREATE UNIQUE INDEX uq_saga_active_booking ON saga_instances (booking_id)
    WHERE status NOT IN ('COMPLETED', 'COMPENSATED', 'AUTH_FAILED');
-- Recovery sweep
CREATE INDEX idx_saga_stuck ON saga_instances (next_action_at)
    WHERE status NOT IN ('COMPLETED', 'COMPENSATED', 'AUTH_FAILED', 'MANUAL_REVIEW');

CREATE TABLE saga_steps (
    id            UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    saga_id       UUID        NOT NULL REFERENCES saga_instances (id),
    step_name     VARCHAR(50) NOT NULL,
    status        VARCHAR(20) NOT NULL,
    command_id    UUID        NOT NULL,   -- outbox event_id of the issued command
    reply_payload JSONB,
    retry_count   INTEGER     NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    issued_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at  TIMESTAMPTZ,
    UNIQUE (saga_id, step_name, retry_count),
    CONSTRAINT chk_saga_step_status
        CHECK (status IN ('ISSUED', 'COMPLETED', 'FAILED', 'COMPENSATED'))
);
