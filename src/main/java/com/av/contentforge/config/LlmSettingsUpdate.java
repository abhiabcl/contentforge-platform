package com.av.contentforge.config;

import java.math.BigDecimal;

public record LlmSettingsUpdate(
        String endpointUrl,
        String researchModel,
        String writerModel,
        String criticModel,
        double temperature,
        double topP,
        int maxTokens,
        int requestTimeoutSeconds,
        int maxRetries,
        int maxRevisions,
        BigDecimal maxRunCostUsd,
        String apiKey,
        boolean clearApiKey
) {
    @Override
    public String toString() {
        return "LlmSettingsUpdate[endpointUrl=" + endpointUrl
                + ", researchModel=" + researchModel
                + ", writerModel=" + writerModel
                + ", criticModel=" + criticModel
                + ", temperature=" + temperature
                + ", topP=" + topP
                + ", maxTokens=" + maxTokens
                + ", requestTimeoutSeconds=" + requestTimeoutSeconds
                + ", maxRetries=" + maxRetries
                + ", maxRevisions=" + maxRevisions
                + ", maxRunCostUsd=" + maxRunCostUsd
                + ", apiKey=[redacted]"
                + ", clearApiKey=" + clearApiKey
                + "]";
    }
}
