package com.av.contentforge.security;

import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcUserAccountRepository implements UserAccountRepository {
    private final JdbcClient jdbc;

    public JdbcUserAccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<UserAccount> findForAuthentication(String username) {
        return jdbc.sql("""
                SELECT username, password_hash, role, enabled, created_at
                FROM app_users
                WHERE username = :username
                """)
                .param("username", username)
                .query((rs, rowNum) -> new UserAccount(
                        rs.getString("username"),
                        rs.getString("password_hash"),
                        UserRole.valueOf(rs.getString("role")),
                        rs.getBoolean("enabled"),
                        rs.getTimestamp("created_at").toInstant()
                ))
                .optional();
    }

    @Override
    public List<UserAccountSummary> findAll() {
        return jdbc.sql("""
                SELECT username, role, enabled, created_at
                FROM app_users
                ORDER BY username
                """)
                .query((rs, rowNum) -> new UserAccountSummary(
                        rs.getString("username"),
                        UserRole.valueOf(rs.getString("role")),
                        rs.getBoolean("enabled"),
                        rs.getTimestamp("created_at").toInstant()
                ))
                .list();
    }

    @Override
    public Optional<UserAccountSummary> findSummaryByUsername(String username) {
        return jdbc.sql("""
                SELECT username, role, enabled, created_at
                FROM app_users
                WHERE username = :username
                """)
                .param("username", username)
                .query((rs, rowNum) -> new UserAccountSummary(
                        rs.getString("username"),
                        UserRole.valueOf(rs.getString("role")),
                        rs.getBoolean("enabled"),
                        rs.getTimestamp("created_at").toInstant()
                ))
                .optional();
    }

    @Override
    public boolean existsByUsername(String username) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM app_users WHERE username = :username)")
                .param("username", username)
                .query(Boolean.class)
                .single();
    }

    @Override
    public boolean existsAny() {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM app_users)")
                .query(Boolean.class)
                .single();
    }

    @Override
    public void insert(String username, String passwordHash, UserRole role) {
        jdbc.sql("""
                INSERT INTO app_users (username, password_hash, role)
                VALUES (:username, :passwordHash, :role)
                """)
                .param("username", username)
                .param("passwordHash", passwordHash)
                .param("role", role.name())
                .update();
    }

    @Override
    public Optional<UserAccount> findByUsernameForUpdate(String username) {
        return jdbc.sql("""
                SELECT username, password_hash, role, enabled, created_at
                FROM app_users
                WHERE username = :username
                FOR UPDATE
                """)
                .param("username", username)
                .query((rs, rowNum) -> new UserAccount(
                        rs.getString("username"),
                        rs.getString("password_hash"),
                        UserRole.valueOf(rs.getString("role")),
                        rs.getBoolean("enabled"),
                        rs.getTimestamp("created_at").toInstant()
                ))
                .optional();
    }

    @Override
    public void lockAdminMutationGuard() {
        jdbc.sql("SELECT id FROM security_user_admin_guard WHERE id = 1 FOR UPDATE")
                .query(Integer.class)
                .single();
    }

    @Override
    public long countEnabledAdmins() {
        return jdbc.sql("SELECT COUNT(*) FROM app_users WHERE role = 'ADMIN' AND enabled = TRUE")
                .query(Long.class)
                .single();
    }

    @Override
    public void update(String username, String passwordHash, UserRole role, Boolean enabled) {
        jdbc.sql("""
                UPDATE app_users
                SET password_hash = COALESCE(:passwordHash, password_hash),
                    role = COALESCE(:role, role),
                    enabled = COALESCE(:enabled, enabled),
                    updated_at = now()
                WHERE username = :username
                """)
                .param("username", username)
                .param("passwordHash", passwordHash)
                .param("role", role == null ? null : role.name())
                .param("enabled", enabled)
                .update();
    }
}
