CREATE TABLE publisher_configs (
    platform VARCHAR(40) PRIMARY KEY,
    display_name VARCHAR(100) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    max_characters INT NOT NULL DEFAULT 0 CHECK (max_characters >= 0),
    content_type VARCHAR(16) NOT NULL CHECK (content_type IN ('BLOG', 'SOCIAL', 'BOTH')),
    auth_type VARCHAR(24) NOT NULL DEFAULT 'NONE'
        CHECK (auth_type IN ('NONE', 'API_KEY', 'OAUTH2', 'APPLICATION_PASSWORD')),
    required_scopes VARCHAR(500),
    api_base_url TEXT,
    credential_secret_ref VARCHAR(500),
    generation_instructions VARCHAR(2000),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

INSERT INTO publisher_configs (
    platform, display_name, enabled, max_characters, content_type, auth_type, required_scopes
) VALUES
    ('MOCK_BLOG', 'Mock publisher', TRUE, 10000, 'BOTH', 'NONE', NULL),
    ('X', 'X / Twitter', FALSE, 280, 'SOCIAL', 'OAUTH2', 'tweet.read tweet.write users.read offline.access'),
    ('LINKEDIN', 'LinkedIn', FALSE, 3000, 'SOCIAL', 'OAUTH2', 'w_member_social'),
    ('WORDPRESS', 'WordPress', FALSE, 0, 'BLOG', 'APPLICATION_PASSWORD', NULL),
    ('GHOST', 'Ghost', FALSE, 0, 'BLOG', 'API_KEY', NULL);
