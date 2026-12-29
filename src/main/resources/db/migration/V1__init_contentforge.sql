-- CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- ShedLock (Apache 2.0 distributed lock table)
CREATE TABLE shedlock (
                          name VARCHAR(64) NOT NULL PRIMARY KEY,
                          lock_until TIMESTAMP WITH TIME ZONE NOT NULL,
                          locked_at TIMESTAMP WITH TIME ZONE NOT NULL,
                          locked_by VARCHAR(255) NOT NULL
);

CREATE TABLE brand_profiles (
                                id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                                tenant_id VARCHAR(64) NOT NULL DEFAULT 'default',
                                slug VARCHAR(120) NOT NULL,
                                name VARCHAR(200) NOT NULL,
                                active_version INT NOT NULL DEFAULT 1,
                                created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
                                UNIQUE (tenant_id, slug)
);

CREATE TABLE brand_profile_versions (
                                        id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                                        brand_profile_id UUID NOT NULL REFERENCES brand_profiles(id) ON DELETE CASCADE,
                                        version INT NOT NULL,
                                        tone TEXT NOT NULL,
                                        audience TEXT NOT NULL,
                                        forbidden_words JSONB NOT NULL DEFAULT '[]'::jsonb,
                                        formatting_rules JSONB NOT NULL DEFAULT '{}'::jsonb,
                                        created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
                                        UNIQUE (brand_profile_id, version)
);

CREATE TABLE workflow_runs (
                               id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                               tenant_id VARCHAR(64) NOT NULL DEFAULT 'default',
                               brand_profile_id UUID NOT NULL REFERENCES brand_profiles(id),
                               brand_profile_version INT NOT NULL,
                               state VARCHAR(32) NOT NULL,
                               content_type VARCHAR(16) NOT NULL, -- BLOG, SOCIAL, BOTH
                               target_platforms JSONB NOT NULL DEFAULT '[]'::jsonb,
                               input_payload JSONB NOT NULL,
                               active_revision INT NOT NULL DEFAULT 1,
                               publish_mode VARCHAR(16) NOT NULL DEFAULT 'MANUAL', -- MANUAL, SCHEDULED
                               scheduled_at TIMESTAMP WITH TIME ZONE,
                               timezone VARCHAR(64) NOT NULL DEFAULT 'UTC',
                               idempotency_key VARCHAR(160),
                               row_version BIGINT NOT NULL DEFAULT 0,
                               created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
                               updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX uq_workflow_runs_tenant_idempotency
    ON workflow_runs (tenant_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE INDEX idx_workflow_runs_state_schedule
    ON workflow_runs (state, scheduled_at);

CREATE TABLE workflow_artifacts (
                                    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                                    run_id UUID NOT NULL REFERENCES workflow_runs(id) ON DELETE CASCADE,
                                    step_name VARCHAR(80) NOT NULL,
                                    revision INT NOT NULL,
                                    schema_version VARCHAR(32) NOT NULL,
                                    payload JSONB NOT NULL,
                                    sha256 CHAR(64) NOT NULL,
                                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
                                    UNIQUE (run_id, step_name, revision)
);

CREATE TABLE approval_events (
                                 id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                                 run_id UUID NOT NULL REFERENCES workflow_runs(id) ON DELETE CASCADE,
                                 revision INT NOT NULL,
                                 action VARCHAR(32) NOT NULL, -- APPROVE, EDIT_AND_APPROVE, REGENERATE_WITH_FEEDBACK, REJECT
                                 actor_id VARCHAR(120) NOT NULL,
                                 notes TEXT,
                                 edited_payload JSONB,
                                 created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE TABLE agent_executions (
                                  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                                  run_id UUID NOT NULL REFERENCES workflow_runs(id) ON DELETE CASCADE,
                                  step_name VARCHAR(80) NOT NULL,
                                  revision VARCHAR(80) NOT NULL,
                                  attempt INT NOT NULL,
                                  model_name VARCHAR(120),
                                  tokens_in INT NOT NULL DEFAULT 0,
                                  tokens_out INT NOT NULL DEFAULT 0,
                                  cost_usd NUMERIC(12, 6) NOT NULL DEFAULT 0,
                                  latency_ms BIGINT NOT NULL DEFAULT 0,
                                  status VARCHAR(24) NOT NULL,
                                  error_code VARCHAR(80),
                                  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE TABLE publish_attempts (
                                  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                                  run_id UUID NOT NULL REFERENCES workflow_runs(id) ON DELETE CASCADE,
                                  platform VARCHAR(40) NOT NULL,
                                  idempotency_key VARCHAR(200) NOT NULL UNIQUE,
                                  status VARCHAR(24) NOT NULL, -- PENDING, LEASED, PUBLISHED, FAILED
                                  external_id VARCHAR(255),
                                  external_url TEXT,
                                  attempt_count INT NOT NULL DEFAULT 0,
                                  lease_expires_at TIMESTAMP WITH TIME ZONE,
                                  last_error TEXT,
                                  updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE INDEX idx_publish_attempts_due
    ON publish_attempts (status, lease_expires_at);