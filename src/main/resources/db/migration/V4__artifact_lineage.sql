ALTER TABLE workflow_artifacts
    ADD COLUMN IF NOT EXISTS parent_artifact_id UUID NULL,
    ADD COLUMN IF NOT EXISTS source_revision INT NULL,
    ADD COLUMN IF NOT EXISTS feedback_notes TEXT NULL;

CREATE INDEX IF NOT EXISTS idx_artifacts_run_rev
    ON workflow_artifacts (run_id, revision, step_name);