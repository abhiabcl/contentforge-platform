CREATE TABLE IF NOT EXISTS decision_idempotency (
                                                    run_id          UUID        NOT NULL REFERENCES workflow_runs(id) ON DELETE CASCADE,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash    VARCHAR(64)  NOT NULL,
    status_code     INT          NOT NULL,
    response_json   JSONB        NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (run_id, idempotency_key)
    );