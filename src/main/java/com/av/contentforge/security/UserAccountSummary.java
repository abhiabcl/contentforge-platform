package com.av.contentforge.security;

import java.time.Instant;

public record UserAccountSummary(
        String username,
        UserRole role,
        boolean enabled,
        Instant createdAt
) {}
