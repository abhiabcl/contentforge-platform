package com.av.contentforge.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.core.session.SessionRegistryImpl;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

class UserAccountServiceTest {
    private UserAccountRepository repository;
    private UserAccountService service;
    private SessionRegistry sessionRegistry;

    @BeforeEach
    void setUp() {
        repository = org.mockito.Mockito.mock(UserAccountRepository.class);
        sessionRegistry = new SessionRegistryImpl();
        service = new UserAccountService(repository, new BCryptPasswordEncoder(4), sessionRegistry);
    }

    @Test
    void createsNormalizedAccountWithEncodedPassword() {
        Instant createdAt = Instant.parse("2026-01-01T00:00:00Z");
        when(repository.findSummaryByUsername("editor.one"))
                .thenReturn(Optional.of(new UserAccountSummary("editor.one", UserRole.EDITOR, true, createdAt)));

        UserAccountSummary created = service.createUser(
                "Editor.One", "correct horse battery staple", UserRole.EDITOR);

        assertEquals("editor.one", created.username());
        assertEquals(UserRole.EDITOR, created.role());
        verify(repository).insert(
                org.mockito.ArgumentMatchers.eq("editor.one"),
                org.mockito.ArgumentMatchers.argThat(hash ->
                        hash != null && new BCryptPasswordEncoder(4).matches(
                                "correct horse battery staple", hash)),
                org.mockito.ArgumentMatchers.eq(UserRole.EDITOR)
        );
    }

    @Test
    void rejectsShortAndOverlongUtf8PasswordsBeforePersistence() {
        assertThrows(IllegalArgumentException.class,
                () -> service.createUser("editor.one", "short", UserRole.EDITOR));
        assertThrows(IllegalArgumentException.class,
                () -> service.createUser("editor.one", "😀".repeat(25), UserRole.EDITOR));
        verify(repository, never()).insert(any(), any(), any());
    }

    @Test
    void preventsDisablingTheLastEnabledAdministrator() {
        when(repository.findByUsernameForUpdate("admin.one"))
                .thenReturn(Optional.of(new UserAccount(
                        "admin.one", "unused-hash", UserRole.ADMIN, true, Instant.now())));
        when(repository.countEnabledAdmins()).thenReturn(1L);

        assertThrows(
                UserAccountService.LastAdministratorException.class,
                () -> service.updateUser("admin.one", null, false, null)
        );
        verify(repository, never()).update(any(), any(), any(), any());
    }

    @Test
    void expiresActiveSessionsAfterChangingAnAccount() {
        when(repository.findByUsernameForUpdate("editor.one"))
                .thenReturn(Optional.of(new UserAccount(
                        "editor.one", "unused-hash", UserRole.EDITOR, true, Instant.now())));
        var principal = User.withUsername("editor.one").password("unused-hash").roles("EDITOR").build();
        sessionRegistry.registerNewSession("session-1", principal);

        service.updateUser("editor.one", null, false, null);

        assertTrue(sessionRegistry.getSessionInformation("session-1").isExpired());
        verify(repository).update("editor.one", null, null, false);
    }

    @Test
    void bootstrapsOnlyWhenNoAccountsExist() {
        when(repository.existsAny()).thenReturn(false);

        assertTrue(service.bootstrapInitialAdministrator(
                "First.Admin", "correct horse battery staple"));

        verify(repository).lockAdminMutationGuard();
        verify(repository).insert(
                org.mockito.ArgumentMatchers.eq("first.admin"),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq(UserRole.ADMIN)
        );
    }

    @Test
    void doesNotResetOrReplaceAnExistingAccountDuringBootstrap() {
        when(repository.existsAny()).thenReturn(true);

        assertFalse(service.bootstrapInitialAdministrator(
                "First.Admin", "correct horse battery staple"));

        verify(repository, never()).insert(any(), any(), any());
    }
}
