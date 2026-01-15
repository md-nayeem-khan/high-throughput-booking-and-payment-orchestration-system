-- One row per payment attempt
CREATE TABLE payments (
    id               UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    booking_id       UUID         NOT NULL,
    user_id          VARCHAR(100) NOT NULL,
    amount_minor     BIGINT       NOT NULL CHECK (amount_minor > 0),
    currency         CHAR(3)      NOT NULL DEFAULT 'USD',
    status           VARCHAR(20)  NOT NULL,
    gateway_ref      VARCHAR(255),
    version          BIGINT       NOT NULL DEFAULT 0,   -- CAS guard
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_payment_status CHECK (status IN (
        'CREATED', 'AUTHORIZING', 'AUTHORIZED', 'AUTH_UNKNOWN', 'DECLINED', 'FAILED',
        'CAPTURING', 'CAPTURED', 'VOIDED', 'REFUNDED'))
);
CREATE INDEX idx_payments_booking ON payments (booking_id, created_at DESC);
-- At most one live attempt per booking
CREATE UNIQUE INDEX uq_payments_active ON payments (booking_id)
    WHERE status NOT IN ('DECLINED', 'FAILED', 'VOIDED', 'REFUNDED', 'CAPTURED');

CREATE TABLE payment_transactions (
    id               UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    payment_id       UUID         NOT NULL REFERENCES payments (id),
    type             VARCHAR(20)  NOT NULL,
    status           VARCHAR(20)  NOT NULL,
    amount_minor     BIGINT       NOT NULL CHECK (amount_minor > 0),
    currency         CHAR(3)      NOT NULL,
    gateway_idem_key VARCHAR(100) NOT NULL,   -- persisted before the gateway call
    request_payload  JSONB,                   -- field-whitelisted, never raw PAN/CVV (PCI)
    response_payload JSONB,                   -- field-whitelisted before persist
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at     TIMESTAMPTZ,
    UNIQUE (payment_id, type),
    CONSTRAINT chk_transaction_type CHECK (type IN ('AUTHORIZE', 'CAPTURE', 'VOID', 'REFUND')),
    CONSTRAINT chk_transaction_status CHECK (status IN ('PENDING', 'SUCCESS', 'FAILED'))
);
CREATE UNIQUE INDEX uq_txn_idem_key ON payment_transactions (gateway_idem_key);

-- Webhook delivery dedup
CREATE TABLE webhook_events (
    gateway_event_id VARCHAR(255) PRIMARY KEY,
    event_type       VARCHAR(100) NOT NULL,
    payload          JSONB        NOT NULL,   -- sanitized
    received_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    processed_at     TIMESTAMPTZ
);

-- Append-only double-entry ledger (ADR-013)
CREATE TABLE ledger_entries (
    id           BIGSERIAL   PRIMARY KEY,
    txn_group    UUID        NOT NULL,   -- SUM(debit) = SUM(credit) within a group
    account      VARCHAR(50) NOT NULL,
    direction    CHAR(1)     NOT NULL CHECK (direction IN ('D', 'C')),
    amount_minor BIGINT      NOT NULL CHECK (amount_minor > 0),
    currency     CHAR(3)     NOT NULL,
    payment_id   UUID        NOT NULL,
    booking_id   UUID        NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_ledger_group ON ledger_entries (txn_group);
CREATE INDEX idx_ledger_payment ON ledger_entries (payment_id);

-- A trigger, not REVOKE: the service role owns the table and could grant itself the right back
CREATE FUNCTION reject_ledger_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'ledger_entries is append-only';
END;
$$;
CREATE TRIGGER trg_ledger_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
