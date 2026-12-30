ALTER TABLE llm_usage_audit
    ADD CONSTRAINT fk_llm_usage_audit_workflow_run
    FOREIGN KEY (run_id)
    REFERENCES workflow_runs(id)
    ON DELETE CASCADE
    NOT VALID;
