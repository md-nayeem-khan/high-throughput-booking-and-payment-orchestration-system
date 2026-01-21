-- The payment id exists only once the Payment Service has answered the first step
ALTER TABLE saga_instances ALTER COLUMN payment_id DROP NOT NULL;

-- Why the saga is where it is, and how often the current step was tried
ALTER TABLE saga_instances ADD COLUMN failure_reason VARCHAR(500);
ALTER TABLE saga_instances ADD COLUMN step_attempts INTEGER NOT NULL DEFAULT 0 CHECK (step_attempts >= 0);

-- The recovery sweep orders by when a saga is due, regardless of status
DROP INDEX idx_saga_stuck;
CREATE INDEX idx_saga_stuck ON saga_instances (next_action_at)
    WHERE status NOT IN ('COMPLETED', 'COMPENSATED', 'AUTH_FAILED', 'MANUAL_REVIEW');

-- A step's reply is its error text too
ALTER TABLE saga_steps ADD COLUMN error VARCHAR(500);
