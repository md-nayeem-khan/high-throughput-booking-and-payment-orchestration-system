-- Where a job that walks through a list stopped, so its next run, on any pod, goes on from there
-- instead of starting over. The payment reconciliation keeps here the last captured payment it has
-- settled or found settled (docs/performance.md).
CREATE TABLE job_cursors (
    job         VARCHAR(64) PRIMARY KEY,
    position_at TIMESTAMPTZ NOT NULL,
    position_id UUID        NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
