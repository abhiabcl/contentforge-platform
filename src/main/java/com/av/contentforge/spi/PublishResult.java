package com.av.contentforge.spi;

public record PublishResult(
        boolean success,
        String externalId,
        String externalUrl,
        String errorMessage
) {}
