package com.av.contentforge.security;

import java.util.List;
import java.util.Optional;

public interface UserAccountRepository {
    Optional<UserAccount> findForAuthentication(String username);

    List<UserAccountSummary> findAll();

    Optional<UserAccountSummary> findSummaryByUsername(String username);

    boolean existsByUsername(String username);

    boolean existsAny();

    void insert(String username, String passwordHash, UserRole role);

    Optional<UserAccount> findByUsernameForUpdate(String username);

    void lockAdminMutationGuard();

    long countEnabledAdmins();

    void update(
            String username,
            String passwordHash,
            UserRole role,
            Boolean enabled
    );
}
