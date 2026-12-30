CREATE TABLE llm_configuration_versions (
    version BIGSERIAL PRIMARY KEY,
    provider VARCHAR(40) NOT NULL,
    endpoint_url VARCHAR(1000) NOT NULL,
    encrypted_api_key TEXT,
    research_model VARCHAR(160) NOT NULL,
    writer_model VARCHAR(160) NOT NULL,
    critic_model VARCHAR(160) NOT NULL,
    temperature DOUBLE PRECISION NOT NULL,
    top_p DOUBLE PRECISION NOT NULL,
    max_tokens INT NOT NULL,
    request_timeout_seconds INT NOT NULL,
    max_retries INT NOT NULL,
    max_revisions INT NOT NULL,
    max_run_cost_usd NUMERIC(12, 4),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT ck_llm_config_temperature CHECK (temperature BETWEEN 0 AND 2),
    CONSTRAINT ck_llm_config_top_p CHECK (top_p BETWEEN 0 AND 1),
    CONSTRAINT ck_llm_config_max_tokens CHECK (max_tokens BETWEEN 1 AND 100000),
    CONSTRAINT ck_llm_config_timeout CHECK (request_timeout_seconds BETWEEN 5 AND 600),
    CONSTRAINT ck_llm_config_retries CHECK (max_retries BETWEEN 0 AND 5),
    CONSTRAINT ck_llm_config_revisions CHECK (max_revisions BETWEEN 0 AND 20),
    CONSTRAINT ck_llm_config_cost CHECK (max_run_cost_usd IS NULL OR max_run_cost_usd >= 0)
);

CREATE TABLE llm_configuration_state (
    singleton_id SMALLINT PRIMARY KEY CHECK (singleton_id = 1),
    active_version BIGINT REFERENCES llm_configuration_versions(version)
);

INSERT INTO llm_configuration_state(singleton_id, active_version) VALUES (1, NULL);
