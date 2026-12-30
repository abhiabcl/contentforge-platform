ALTER TABLE workflow_artifacts
    ADD COLUMN IF NOT EXISTS parent_artifact_id UUID NULL,
    ADD COLUMN IF NOT EXISTS source_revision INT NULL,
    ADD COLUMN IF NOT EXISTS feedback_notes TEXT NULL;

CREATE INDEX IF NOT EXISTS idx_artifacts_run_rev
    ON workflow_artifacts (run_id, revision, step_name);



CREATE TABLE IF NOT EXISTS llm_usage_audit (
                                               id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    run_id          UUID NOT NULL,
    revision        INT NOT NULL,
    step_name       VARCHAR(128) NOT NULL,
    attempt         INT NOT NULL,
    provider        VARCHAR(64) NOT NULL,
    model           VARCHAR(128) NOT NULL,
    status          VARCHAR(32) NOT NULL, -- SUCCEEDED | RETRYABLE_ERROR | TIMEOUT | FAILED
    input_tokens    INT NOT NULL DEFAULT 0,
    output_tokens   INT NOT NULL DEFAULT 0,
    total_tokens    INT NOT NULL DEFAULT 0,
    estimated_cost_usd NUMERIC(12, 6) NOT NULL DEFAULT 0,
    latency_ms      BIGINT NOT NULL,
    error_message   TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
    );

CREATE INDEX IF NOT EXISTS idx_llm_usage_audit_run_rev
    ON llm_usage_audit (run_id, revision);