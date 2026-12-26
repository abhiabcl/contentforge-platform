package com.av.contentforge.spi;

import java.util.UUID;

public record PublishRequest(
        UUID runId,
        String platform,
        String idempotencyKey,
        String title,
        String markdown,
        String socialCopy
) {}
