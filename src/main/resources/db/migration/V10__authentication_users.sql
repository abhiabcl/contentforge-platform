CREATE TABLE app_users (
    username VARCHAR(120) PRIMARY KEY,
    password_hash VARCHAR(100) NOT NULL,
    role VARCHAR(16) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT ck_app_users_username_lowercase CHECK (username = lower(username)),
    CONSTRAINT ck_app_users_role CHECK (role IN ('ADMIN', 'EDITOR', 'REVIEWER'))
);

CREATE TABLE security_user_admin_guard (
    id SMALLINT PRIMARY KEY CHECK (id = 1)
);

INSERT INTO security_user_admin_guard (id) VALUES (1);
