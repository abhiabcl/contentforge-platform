package com.av.contentforge.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class JdbcUserAccountRepositoryTest {
    private UserAccountRepository repository;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:auth-repository-" + System.nanoTime()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        JdbcClient jdbc = JdbcClient.create(dataSource);
        jdbc.sql("""
                CREATE TABLE app_users (
                    username VARCHAR(120) PRIMARY KEY,
                    password_hash VARCHAR(100) NOT NULL,
                    role VARCHAR(16) NOT NULL,
                    enabled BOOLEAN NOT NULL DEFAULT TRUE,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """).update();
        jdbc.sql("""
                CREATE TABLE security_user_admin_guard (
                    id SMALLINT PRIMARY KEY
                )
                """).update();
        jdbc.sql("INSERT INTO security_user_admin_guard (id) VALUES (1)").update();
        repository = new JdbcUserAccountRepository(jdbc);
    }

    @Test
    void persistsAccountsWithoutReturningPasswordHashesInSummaries() {
        repository.insert("reviewer.one", "$2a$12$hash", UserRole.REVIEWER);

        UserAccount account = repository.findForAuthentication("reviewer.one").orElseThrow();
        UserAccountSummary summary = repository.findSummaryByUsername("reviewer.one").orElseThrow();

        assertEquals("$2a$12$hash", account.passwordHash());
        assertEquals(UserRole.REVIEWER, summary.role());
        assertTrue(summary.enabled());
        assertFalse(summary.toString().contains("$2a$12$hash"));
        assertTrue(repository.existsAny());
    }

    @Test
    void serializesAdminChangesAndUpdatesAccountState() {
        repository.insert("admin.one", "$2a$12$hash", UserRole.ADMIN);

        repository.lockAdminMutationGuard();
        assertEquals(1L, repository.countEnabledAdmins());
        repository.update("admin.one", null, UserRole.EDITOR, false);

        UserAccount changed = repository.findForAuthentication("admin.one").orElseThrow();
        assertEquals(UserRole.EDITOR, changed.role());
        assertFalse(changed.enabled());
        assertEquals(0L, repository.countEnabledAdmins());
    }
}
