package com.av.contentforge.config;

import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "contentforge.ai")
public record AiProperties(
        String provider,
        Models models,
        Budgets budgets,
        Timeouts timeouts
) {
    public record Models(String research, String writer, String critic) {}
    public record Budgets(int maxRevisions, BigDecimal maxRunCostUsd) {}
    public record Timeouts(int connectSeconds, int readSeconds, int maxRetries) {}
}