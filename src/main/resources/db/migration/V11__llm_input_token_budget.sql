ALTER TABLE llm_configuration_versions
    ADD COLUMN max_input_tokens INT NOT NULL DEFAULT 500;

ALTER TABLE llm_configuration_versions
    ADD CONSTRAINT ck_llm_config_max_input_tokens
    CHECK (max_input_tokens BETWEEN 1 AND 100000);
