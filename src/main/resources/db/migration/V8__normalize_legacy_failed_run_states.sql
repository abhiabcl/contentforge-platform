UPDATE workflow_runs
SET state = 'FAILED_TERMINAL',
    row_version = row_version + 1,
    updated_at = NOW()
WHERE state = 'FAILED';
