package com.av.contentforge.config;

import java.math.BigDecimal;

public record LlmConfiguration(
        long version,
        String provider,
        String endpointUrl,
        String researchModel,
        String writerModel,
        String criticModel,
        double temperature,
        double topP,
        int maxTokens,
        int maxInputTokens,
        int requestTimeoutSeconds,
        int maxRetries,
        int maxRevisions,
        BigDecimal maxRunCostUsd,
        boolean credentialConfigured
) {}
