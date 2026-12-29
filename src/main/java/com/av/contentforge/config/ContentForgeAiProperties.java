package com.av.contentforge.config;

import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "contentforge.ai")
public record ContentForgeAiProperties(
        String provider, // mock | openai | anthropic | ollama
        Models models,
        Budgets budgets,
        Timeouts timeouts
) {
    public ContentForgeAiProperties {
        provider = (provider == null || provider.isBlank()) ? "mock" : provider.trim().toLowerCase();
        models = models == null ? Models.defaults() : models;
        budgets = budgets == null ? Budgets.defaults() : budgets;
        timeouts = timeouts == null ? Timeouts.defaults() : timeouts;
    }

    public record Models(String research, String writer, String critic) {
        static Models defaults() {
            return new Models("gpt-4o-mini", "gpt-4o", "gpt-4o-mini");
        }
    }

    public record Budgets(int maxRevisions, BigDecimal maxRunCostUsd) {
        static Budgets defaults() {
            return new Budgets(3, new BigDecimal("1.00"));
        }
    }

    public record Timeouts(int connectSeconds, int readSeconds, int maxRetries) {
        static Timeouts defaults() {
            return new Timeouts(10, 60, 2);
        }
    }
}