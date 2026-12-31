package com.av.contentforge.security;

import java.time.Instant;

public record UserAccount(
        String username,
        String passwordHash,
        UserRole role,
        boolean enabled,
        Instant createdAt
) {}
