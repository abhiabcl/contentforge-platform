package com.av.contentforge.orchestrator;

import com.av.contentforge.config.ContentForgeAiProperties;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class ResilientLlmStepExecutor {

    public record LlmCallResult<T>(
            T value,
            String provider,
            String model,
            int inputTokens,
            int outputTokens,
            BigDecimal estimatedCostUsd
    ) {}

    private static final Set<String> NON_RETRYABLE_MARKERS = Set.of(
            "400", "401", "403", "404", "invalid_api_key", "context_length_exceeded"
    );

    private final JdbcClient jdbc;
    private final ContentForgeAiProperties aiProperties;
    private final Duration baseBackoff = Duration.ofMillis(500);
    private final Duration maxBackoff = Duration.ofSeconds(8);

    public ResilientLlmStepExecutor(JdbcClient jdbc, ContentForgeAiProperties aiProperties) {
        this.jdbc = jdbc;
        this.aiProperties = aiProperties;
    }

    public <T> T executeStep(
            UUID runId,
            int revision,
            String stepName,
            Callable<LlmCallResult<T>> call
    ) {
        Objects.requireNonNull(call, "call");

        BigDecimal maxRunCostUsd = aiProperties.budgets().maxRunCostUsd();
        BigDecimal spentBefore = sumCostForRun(runId);
        if (maxRunCostUsd != null && spentBefore.compareTo(maxRunCostUsd) >= 0) {
            throw new IllegalStateException(
                    "Run cost budget exceeded for run " + runId
                            + " (" + spentBefore + " >= " + maxRunCostUsd + " USD)"
            );
        }

        String configuredProvider = aiProperties.provider();
        String configuredModel = resolveModelForStep(stepName);
        Duration readTimeout = Duration.ofSeconds(Math.max(1, aiProperties.timeouts().readSeconds()));
        int maxRetries = Math.max(0, aiProperties.timeouts().maxRetries());
        int maxAttempts = maxRetries + 1;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            long startNs = System.nanoTime();
            try {
                LlmCallResult<T> result = runWithTimeout(call, readTimeout);
                long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

                String provider = nonBlankOrDefault(result.provider(), configuredProvider);
                String model = nonBlankOrDefault(result.model(), configuredModel);
                int totalTokens = result.inputTokens() + result.outputTokens();
                BigDecimal cost = result.estimatedCostUsd() != null ? result.estimatedCostUsd() : BigDecimal.ZERO;

                recordAudit(
                        runId, revision, stepName, attempt,
                        provider, model, "SUCCEEDED",
                        result.inputTokens(), result.outputTokens(), totalTokens,
                        cost, latencyMs, null
                );

                BigDecimal totalSpent = sumCostForRun(runId);
                if (maxRunCostUsd != null && totalSpent.compareTo(maxRunCostUsd) > 0) {
                    throw new IllegalStateException(
                            "Run cost budget breached after step " + stepName
                                    + " (" + totalSpent + " > " + maxRunCostUsd + " USD)"
                    );
                }

                return result.value();
            } catch (Exception ex) {
                long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                Throwable root = unwrap(ex);
                boolean isTimeout = root instanceof TimeoutException;
                boolean retryable = attempt < maxAttempts && isRetryable(root);
                String status = isTimeout ? "TIMEOUT" : (retryable ? "RETRYABLE_ERROR" : "FAILED");

                recordAudit(
                        runId, revision, stepName, attempt,
                        configuredProvider, configuredModel, status,
                        0, 0, 0, BigDecimal.ZERO, latencyMs,
                        truncate(root.getMessage(), 1000)
                );

                if (!retryable) {
                    if (root instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IllegalStateException("Step " + stepName + " failed: " + root.getMessage(), root);
                }

                BigDecimal spentNow = sumCostForRun(runId);
                if (maxRunCostUsd != null && spentNow.compareTo(maxRunCostUsd) >= 0) {
                    throw new IllegalStateException(
                            "Run cost budget reached before retry on " + stepName
                                    + " (" + spentNow + " >= " + maxRunCostUsd + " USD)"
                    );
                }

                sleepWithJitter(attempt);
            }
        }

        throw new IllegalStateException("Exhausted attempts for step " + stepName);
    }

    private String resolveModelForStep(String stepName) {
        String normalized = stepName == null ? "" : stepName.toLowerCase(Locale.ROOT);
        ContentForgeAiProperties.Models models = aiProperties.models();
        if (normalized.contains("research")) {
            return models.research();
        }
        if (normalized.contains("writer")) {
            return models.writer();
        }
        if (normalized.contains("critic")) {
            return models.critic();
        }
        return models.writer();
    }

    private BigDecimal sumCostForRun(UUID runId) {
        BigDecimal total = jdbc.sql("""
                SELECT COALESCE(SUM(estimated_cost_usd), 0)
                FROM llm_usage_audit
                WHERE run_id = :runId
                """)
                .param("runId", runId)
                .query(BigDecimal.class)
                .single();
        return total == null ? BigDecimal.ZERO : total;
    }

    private <T> LlmCallResult<T> runWithTimeout(Callable<LlmCallResult<T>> call, Duration timeout) throws Exception {
        CompletableFuture<LlmCallResult<T>> future = CompletableFuture.supplyAsync(() -> {
            try {
                return call.call();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception ex ? ex : new RuntimeException(e.getCause());
        }
    }

    private void recordAudit(
            UUID runId,
            int revision,
            String stepName,
            int attempt,
            String provider,
            String model,
            String status,
            int inputTokens,
            int outputTokens,
            int totalTokens,
            BigDecimal estimatedCostUsd,
            long latencyMs,
            String errorMessage
    ) {
        jdbc.sql("""
                INSERT INTO llm_usage_audit (
                    run_id, revision, step_name, attempt, provider, model, status,
                    input_tokens, output_tokens, total_tokens, estimated_cost_usd,
                    latency_ms, error_message
                ) VALUES (
                    :runId, :revision, :stepName, :attempt, :provider, :model, :status,
                    :inputTokens, :outputTokens, :totalTokens, :cost,
                    :latencyMs, :errorMessage
                )
                """)
                .param("runId", runId)
                .param("revision", revision)
                .param("stepName", stepName)
                .param("attempt", attempt)
                .param("provider", provider)
                .param("model", model)
                .param("status", status)
                .param("inputTokens", inputTokens)
                .param("outputTokens", outputTokens)
                .param("totalTokens", totalTokens)
                .param("cost", estimatedCostUsd)
                .param("latencyMs", latencyMs)
                .param("errorMessage", errorMessage)
                .update();
    }

    private boolean isRetryable(Throwable error) {
        if (error instanceof TimeoutException) {
            return true;
        }
        String msg = error.getMessage();
        if (msg == null) {
            return true;
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        for (String marker : NON_RETRYABLE_MARKERS) {
            if (lower.contains(marker)) {
                return false;
            }
        }
        return lower.contains("429")
                || lower.contains("500")
                || lower.contains("502")
                || lower.contains("503")
                || lower.contains("504")
                || lower.contains("timeout")
                || lower.contains("connection reset")
                || lower.contains("temporarily unavailable");
    }

    private void sleepWithJitter(int attempt) {
        long expMs = Math.min(
                maxBackoff.toMillis(),
                baseBackoff.toMillis() * (1L << Math.min(attempt - 1, 10))
        );
        long jitterMs = ThreadLocalRandom.current().nextLong(0, Math.max(1L, expMs / 2 + 1));
        try {
            Thread.sleep(expMs / 2 + jitterMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during LLM retry backoff", ie);
        }
    }

    private static String nonBlankOrDefault(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while ((cur instanceof CompletionException || cur instanceof ExecutionException) && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    private static String truncate(String s, int maxLen) {
        return (s == null || s.length() <= maxLen) ? s : s.substring(0, maxLen);
    }
}