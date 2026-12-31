package com.av.contentforge.security;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.core.session.SessionInformation;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserAccountService {
    private static final int MIN_PASSWORD_LENGTH = 12;
    private static final int MAX_BCRYPT_PASSWORD_BYTES = 72;

    private final UserAccountRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final SessionRegistry sessionRegistry;

    public UserAccountService(
            UserAccountRepository repository,
            PasswordEncoder passwordEncoder,
            SessionRegistry sessionRegistry
    ) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.sessionRegistry = sessionRegistry;
    }

    public List<UserAccountSummary> listUsers() {
        return repository.findAll();
    }

    @Transactional
    public UserAccountSummary createUser(String username, String rawPassword, UserRole role) {
        String normalizedUsername = normalizeUsername(username);
        validatePassword(rawPassword);
        if (role == null) {
            throw new IllegalArgumentException("A user role is required.");
        }

        String passwordHash = passwordEncoder.encode(rawPassword);
        try {
            repository.insert(normalizedUsername, passwordHash, role);
        } catch (DuplicateKeyException ex) {
            throw new UserAlreadyExistsException(normalizedUsername);
        }
        return repository.findSummaryByUsername(normalizedUsername)
                .orElseThrow(() -> new IllegalStateException("Created user could not be loaded."));
    }

    @Transactional
    public UserAccountSummary updateUser(
            String username,
            UserRole requestedRole,
            Boolean requestedEnabled,
            String newPassword
    ) {
        String normalizedUsername = normalizeUsername(username);
        if (requestedRole == null && requestedEnabled == null
                && (newPassword == null || newPassword.isBlank())) {
            throw new IllegalArgumentException("Provide at least one account field to update.");
        }

        String passwordHash = null;
        if (newPassword != null && !newPassword.isBlank()) {
            validatePassword(newPassword);
            passwordHash = passwordEncoder.encode(newPassword);
        }

        repository.lockAdminMutationGuard();
        UserAccount existing = repository.findByUsernameForUpdate(normalizedUsername)
                .orElseThrow(() -> new UserNotFoundException(normalizedUsername));
        UserRole resultingRole = requestedRole == null ? existing.role() : requestedRole;
        boolean resultingEnabled = requestedEnabled == null ? existing.enabled() : requestedEnabled;
        boolean removingActiveAdmin = existing.role() == UserRole.ADMIN
                && existing.enabled()
                && (resultingRole != UserRole.ADMIN || !resultingEnabled);
        if (removingActiveAdmin && repository.countEnabledAdmins() <= 1) {
            throw new LastAdministratorException();
        }

        repository.update(normalizedUsername, passwordHash, requestedRole, requestedEnabled);
        expireUserSessions(normalizedUsername);
        return new UserAccountSummary(
                existing.username(),
                resultingRole,
                resultingEnabled,
                existing.createdAt()
        );
    }

    @Transactional
    public boolean bootstrapInitialAdministrator(String username, String rawPassword) {
        if ((username == null || username.isBlank()) && (rawPassword == null || rawPassword.isBlank())) {
            return false;
        }
        if (username == null || username.isBlank() || rawPassword == null || rawPassword.isBlank()) {
            throw new IllegalStateException(
                    "Set both AUTH_BOOTSTRAP_ADMIN_USERNAME and AUTH_BOOTSTRAP_ADMIN_PASSWORD, or neither.");
        }

        String normalizedUsername = normalizeUsername(username);
        validatePassword(rawPassword);
        String passwordHash = passwordEncoder.encode(rawPassword);
        repository.lockAdminMutationGuard();
        if (repository.existsAny()) {
            return false;
        }
        try {
            repository.insert(normalizedUsername, passwordHash, UserRole.ADMIN);
        } catch (DuplicateKeyException ex) {
            throw new IllegalStateException("Could not provision the initial administrator.", ex);
        }
        return true;
    }

    private static String normalizeUsername(String username) {
        if (username == null) {
            throw new IllegalArgumentException("A username is required.");
        }
        String normalized = username.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() < 3 || normalized.length() > 120
                || !normalized.matches("[a-z0-9._@+-]+")) {
            throw new IllegalArgumentException(
                    "Username must be 3-120 characters and use letters, numbers, '.', '_', '@', '+', or '-'.");
        }
        return normalized;
    }

    private static void validatePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("Passwords must contain at least 12 characters.");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_PASSWORD_BYTES) {
            throw new IllegalArgumentException("Passwords must not exceed 72 UTF-8 bytes.");
        }
    }

    private void expireUserSessions(String username) {
        for (Object principal : sessionRegistry.getAllPrincipals()) {
            if (principal instanceof org.springframework.security.core.userdetails.UserDetails userDetails
                    && username.equals(userDetails.getUsername())) {
                for (SessionInformation session : sessionRegistry.getAllSessions(principal, false)) {
                    session.expireNow();
                }
            }
        }
    }

    public static class UserAlreadyExistsException extends RuntimeException {
        public UserAlreadyExistsException(String username) {
            super("A user with username '" + username + "' already exists.");
        }
    }

    public static class UserNotFoundException extends RuntimeException {
        public UserNotFoundException(String username) {
            super("No user exists with username '" + username + "'.");
        }
    }

    public static class LastAdministratorException extends RuntimeException {
        public LastAdministratorException() {
            super("The last enabled administrator cannot be demoted or disabled.");
        }
    }
}
