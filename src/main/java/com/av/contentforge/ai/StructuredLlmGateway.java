package com.av.contentforge.ai;

import com.av.contentforge.config.LlmRuntimeConfiguration;
import com.av.contentforge.config.LlmSettingsService;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;

@Component
public class StructuredLlmGateway {

    private static final Logger log = LoggerFactory.getLogger(StructuredLlmGateway.class);
    private static final int MAX_TRANSIENT_RETRIES = 1;
    private static final ThreadLocal<StepContext> STEP_CONTEXT = new ThreadLocal<>();

    private final LlmTelemetrySink telemetrySink;
    private final LlmSettingsService settingsService;
    private final LlmRuntimeClientRegistry runtimeClientRegistry;

    public StructuredLlmGateway(
            LlmTelemetrySink telemetrySink,
            LlmSettingsService settingsService,
            LlmRuntimeClientRegistry runtimeClientRegistry
    ) {
        this.telemetrySink = telemetrySink;
        this.settingsService = settingsService;
        this.runtimeClientRegistry = runtimeClientRegistry;
    }

    public record LlmResult<T>(
            T value,
            String model,
            int promptTokens,
            int completionTokens,
            long latencyMs
    ) {}

    public record StepContext(
            UUID runId,
            int revision,
            String stepName,
            String correlationId
    ) {
        public static StepContext of(UUID runId, int revision, String stepName) {
            String shortId = UUID.randomUUID().toString().substring(0, 8);
            String corr = (runId != null ? runId : "no-run")
                    + ":r" + revision
                    + ":" + stepName
                    + ":" + shortId;
            return new StepContext(runId, revision, stepName, corr);
        }

        public String userAttribution() {
            return runId != null ? runId + ":r" + revision + ":" + stepName : stepName;
        }
    }

    public static Optional<StepContext> currentStepContext() {
        return Optional.ofNullable(STEP_CONTEXT.get());
    }

    public static AutoCloseable withStepContext(UUID runId, int revision, String stepName) {
        StepContext previous = STEP_CONTEXT.get();
        StepContext context = StepContext.of(runId, revision, stepName);
        var previousMdc = MDC.getCopyOfContextMap();
        STEP_CONTEXT.set(context);
        MDC.put("correlationId", context.correlationId());
        MDC.put("runId", runId == null ? "" : runId.toString());
        MDC.put("revision", Integer.toString(revision));
        MDC.put("stepName", stepName);
        return () -> {
            if (previous != null) {
                STEP_CONTEXT.set(previous);
            } else {
                STEP_CONTEXT.remove();
            }
            if (previousMdc == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(previousMdc);
            }
        };
    }

    public <T> LlmResult<T> callStructured(
            long configurationVersion,
            LlmRole role,
            String systemPrompt,
            String userPrompt,
            Class<T> responseType
    ) {
        LlmRuntimeConfiguration runtimeConfiguration = settingsService.runtimeConfiguration(configurationVersion);
        String modelName = runtimeClientRegistry.modelFor(runtimeConfiguration.configuration(), role);
        return callStructured(
                runtimeClientRegistry.clientFor(runtimeConfiguration, role),
                systemPrompt,
                userPrompt,
                modelName,
                responseType,
                0
        );
    }

    public <T> LlmResult<T> callStructured(
            ChatClient client,
            String systemPrompt,
            String userPrompt,
            String modelName,
            Class<T> responseType
    ) {
        return callStructured(client, systemPrompt, userPrompt, modelName, responseType, MAX_TRANSIENT_RETRIES);
    }

    private <T> LlmResult<T> callStructured(
            ChatClient client,
            String systemPrompt,
            String userPrompt,
            String modelName,
            Class<T> responseType,
            int maxTransientRetries
    ) {
        StepContext ctx = STEP_CONTEXT.get();
        String corrId = ctx != null ? ctx.correlationId() : "none";
        int attempt = 0;

        while (true) {
            attempt++;
            Instant start = Instant.now();
            log.info("[LLM] start corrId={} runId={} rev={} step={} model={} responseType={} attempt={}/{} systemPromptChars={} userPromptChars={}",
                    corrId,
                    ctx != null ? ctx.runId() : null,
                    ctx != null ? ctx.revision() : null,
                    ctx != null ? ctx.stepName() : null,
                    modelName,
                    responseType.getSimpleName(),
                    attempt,
                    maxTransientRetries + 1,
                    systemPrompt.length(),
                    userPrompt.length());

            try {
                var responseSpec = client.prompt()
                        .system(systemPrompt)
                        .user(userPrompt)
                        .call();

                var chatClientResponse = responseSpec.chatClientResponse();
                ChatResponse rawResponse = chatClientResponse != null
                        ? chatClientResponse.chatResponse()
                        : null;

                T parsed = chatClientResponse != null
                        ? responseSpec.entity(responseType)
                        : null;

                Duration elapsed = Duration.between(start, Instant.now());
                Usage usage = rawResponse != null ? rawResponse.getMetadata().getUsage() : null;
                String genId = (rawResponse != null && rawResponse.getMetadata() != null)
                        ? rawResponse.getMetadata().getId()
                        : null;

                int promptTokens = usage != null && usage.getPromptTokens() != null
                        ? usage.getPromptTokens()
                        : 0;
                int completionTokens = usage != null && usage.getCompletionTokens() != null
                        ? usage.getCompletionTokens()
                        : 0;

                log.info("[LLM] completed corrId={} genId={} runId={} rev={} step={} model={} responseType={} attempt={} elapsedMs={} promptTokens={} completionTokens={}",
                        corrId,
                        genId,
                        ctx != null ? ctx.runId() : null,
                        ctx != null ? ctx.revision() : null,
                        ctx != null ? ctx.stepName() : null,
                        modelName,
                        responseType.getSimpleName(),
                        attempt,
                        elapsed.toMillis(),
                        promptTokens,
                        completionTokens);

                LlmResult<T> result = new LlmResult<>(
                        Objects.requireNonNull(parsed),
                        modelName,
                        promptTokens,
                        completionTokens,
                        elapsed.toMillis()
                );

                recordTelemetryIfPresent(ctx, result, genId);
                return result;

            } catch (Exception ex) {
                Duration elapsed = Duration.between(start, Instant.now());
                boolean retryable = attempt <= maxTransientRetries && isTransientReadReset(ex);

                log.warn("[LLM] failed corrId={} runId={} rev={} step={} model={} attempt={} elapsedMs={} retryable={} error={}: {}",
                        corrId,
                        ctx != null ? ctx.runId() : null,
                        ctx != null ? ctx.revision() : null,
                        ctx != null ? ctx.stepName() : null,
                        modelName,
                        attempt,
                        elapsed.toMillis(),
                        retryable,
                        ex.getClass().getSimpleName(),
                        rootCauseMessage(ex));

                if (retryable) {
                    sleepBackoff(corrId, modelName, attempt);
                    continue;
                }

                String rootMsg = rootCauseMessage(ex);
                throw new TelemetryRecordedException(
                        "LLM call failed for model=" + modelName + " [corrId=" + corrId + "]: " + rootMsg, ex);
            }
        }
    }

    private <T> void recordTelemetryIfPresent(StepContext ctx, LlmResult<T> result, String genId) {
        if (telemetrySink == null || ctx == null || result == null) {
            return;
        }
        telemetrySink.record(ctx.runId(), ctx.revision(), ctx.stepName(), result);
    }

    private boolean isTransientReadReset(Throwable ex) {
        Throwable curr = ex;
        while (curr != null) {
            String name = curr.getClass().getName();
            String msg = curr.getMessage() != null ? curr.getMessage() : "";
            if (curr instanceof InterruptedIOException
                    || curr instanceof SocketTimeoutException
                    || name.contains("OpenAIInvalidDataException")
                    || name.contains("StreamResetException")
                    || msg.contains("CANCEL")
                    || msg.contains("Error reading response")) {
                return true;
            }
            curr = curr.getCause();
        }
        return false;
    }

    private void sleepBackoff(String corrId, String modelName, int attempt) {
        long backoffMs = 1500L * attempt;
        log.info("[LLM] backing off corrId={} model={} backoffMs={}", corrId, modelName, backoffMs);
        try {
            Thread.sleep(backoffMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private String rootCauseMessage(Throwable ex) {
        Throwable curr = ex;
        while (curr.getCause() != null && curr.getCause() != curr) {
            curr = curr.getCause();
        }
        return curr.getMessage() != null ? curr.getMessage() : curr.getClass().getSimpleName();
    }
}