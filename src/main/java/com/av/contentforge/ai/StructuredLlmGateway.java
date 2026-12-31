package com.av.contentforge.ai;

import com.av.contentforge.config.LlmRuntimeConfiguration;
import com.av.contentforge.config.LlmSettingsService;
import com.av.contentforge.ai.GeminiInteractionsClient.InteractionResponse;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class StructuredLlmGateway {

    private static final Logger log = LoggerFactory.getLogger(StructuredLlmGateway.class);
    private static final int MAX_TRANSIENT_RETRIES = 1;
    private static final ThreadLocal<StepContext> STEP_CONTEXT = new ThreadLocal<>();

    private final LlmTelemetrySink telemetrySink;
    private final LlmSettingsService settingsService;
    private final LlmRuntimeClientRegistry runtimeClientRegistry;
    private final GeminiInteractionsClient geminiInteractionsClient;
    private final PromptBudgeter promptBudgeter;
    private final int defaultMaxInputTokens;

    public StructuredLlmGateway(
            LlmTelemetrySink telemetrySink,
            LlmSettingsService settingsService,
            LlmRuntimeClientRegistry runtimeClientRegistry,
            GeminiInteractionsClient geminiInteractionsClient,
            PromptBudgeter promptBudgeter,
            @Value("${contentforge.llm.max-input-tokens:500}") int defaultMaxInputTokens
    ) {
        this.telemetrySink = telemetrySink;
        this.settingsService = settingsService;
        this.runtimeClientRegistry = runtimeClientRegistry;
        this.geminiInteractionsClient = geminiInteractionsClient;
        this.promptBudgeter = promptBudgeter;
        this.defaultMaxInputTokens = defaultMaxInputTokens;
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
        return callStructured(
                configurationVersion,
                role,
                systemPrompt,
                List.of(PromptBudgeter.Section.required("User request", userPrompt)),
                responseType
        );
    }

    public <T> LlmResult<T> callStructured(
            long configurationVersion,
            LlmRole role,
            String systemPrompt,
            List<PromptBudgeter.Section> userSections,
            Class<T> responseType
    ) {
        LlmRuntimeConfiguration runtimeConfiguration = settingsService.runtimeConfiguration(configurationVersion);
        String modelName = runtimeClientRegistry.modelFor(runtimeConfiguration.configuration(), role);
        ChatClient client = "openai-compatible".equals(runtimeConfiguration.configuration().provider())
                ? runtimeClientRegistry.clientFor(runtimeConfiguration, role)
                : null;
        int transientRetries = "gemini-interactions".equals(runtimeConfiguration.configuration().provider())
                ? runtimeConfiguration.configuration().maxRetries()
                : 0;
        return callStructured(
                runtimeConfiguration,
                role,
                client,
                systemPrompt,
                userSections,
                modelName,
                responseType,
                transientRetries
        );
    }

    public <T> LlmResult<T> callStructured(
            ChatClient client,
            String systemPrompt,
            String userPrompt,
            String modelName,
            Class<T> responseType
    ) {
        return callStructured(
                client,
                systemPrompt,
                List.of(PromptBudgeter.Section.required("User request", userPrompt)),
                modelName,
                responseType
        );
    }

    public <T> LlmResult<T> callStructured(
            ChatClient client,
            String systemPrompt,
            List<PromptBudgeter.Section> userSections,
            String modelName,
            Class<T> responseType
    ) {
        return callStructured(
                null,
                null,
                client,
                systemPrompt,
                userSections,
                modelName,
                responseType,
                MAX_TRANSIENT_RETRIES
        );
    }

    private <T> LlmResult<T> callStructured(
            LlmRuntimeConfiguration runtimeConfiguration,
            LlmRole role,
            ChatClient client,
            String systemPrompt,
            List<PromptBudgeter.Section> userSections,
            String modelName,
            Class<T> responseType,
            int maxTransientRetries
    ) {
        return callStructured(
                runtimeConfiguration,
                role,
                client,
                systemPrompt,
                userSections,
                modelName,
                responseType,
                maxTransientRetries,
                defaultMaxInputTokens
        );
    }

    private <T> LlmResult<T> callStructured(
            LlmRuntimeConfiguration runtimeConfiguration,
            LlmRole role,
            ChatClient client,
            String systemPrompt,
            List<PromptBudgeter.Section> userSections,
            String modelName,
            Class<T> responseType,
            int maxTransientRetries,
            int fallbackMaxInputTokens
    ) {
        BeanOutputConverter<T> converter = new BeanOutputConverter<>(responseType);
        String structuredSystemPrompt = systemPrompt + "\n\nOutput format:\n" + converter.getFormat();
        int maxInputTokens = runtimeConfiguration == null
                ? fallbackMaxInputTokens
                : runtimeConfiguration.configuration().maxInputTokens();
        PromptBudgeter.BudgetedPrompt prompt = promptBudgeter.fit(
                structuredSystemPrompt,
                userSections,
                maxInputTokens
        );

        StepContext ctx = STEP_CONTEXT.get();
        String corrId = ctx != null ? ctx.correlationId() : "none";
        String provider = runtimeConfiguration == null
                ? "openai-compatible"
                : runtimeConfiguration.configuration().provider();
        Long configurationVersion = runtimeConfiguration == null
                ? null
                : runtimeConfiguration.configuration().version();
        int attempt = 0;

        while (true) {
            attempt++;
            Instant start = Instant.now();
            log.info("[LLM] start corrId={} runId={} rev={} step={} provider={} configVersion={} model={} responseType={} attempt={}/{} systemPromptChars={} userPromptChars={} estimatedInputTokens={} promptCompacted={}",
                    corrId,
                    ctx != null ? ctx.runId() : null,
                    ctx != null ? ctx.revision() : null,
                    ctx != null ? ctx.stepName() : null,
                    provider,
                    configurationVersion,
                    modelName,
                    responseType.getSimpleName(),
                    attempt,
                    maxTransientRetries + 1,
                    prompt.systemPrompt().length(),
                    prompt.userPrompt().length(),
                    prompt.estimatedInputTokens(),
                    prompt.compacted());

            String genId = null;
            int promptTokens = 0;
            int completionTokens = 0;
            String responseStatus = "unknown";
            int maxOutputTokens = runtimeConfiguration == null
                    ? 0
                    : runtimeConfiguration.configuration().maxTokens();
            try {
                ChatResponse rawResponse = null;
                T parsed;
                if (runtimeConfiguration != null
                        && "gemini-interactions".equals(runtimeConfiguration.configuration().provider())) {
                    InteractionResponse response = geminiInteractionsClient.complete(
                            runtimeConfiguration,
                            modelName,
                            prompt.systemPrompt(),
                            prompt.userPrompt(),
                            runtimeConfiguration.configuration().temperature(),
                            runtimeConfiguration.configuration().topP(),
                            runtimeConfiguration.configuration().maxTokens(),
                            runtimeConfiguration.configuration().requestTimeoutSeconds(),
                            responseType
                    );
                    genId = response.generationId();
                    promptTokens = response.inputTokens();
                    completionTokens = response.outputTokens();
                    responseStatus = response.status();
                    log.info("[LLM] provider_response corrId={} genId={} model={} interactionStatus={} promptTokens={} completionTokens={}",
                            corrId, genId, modelName, responseStatus, promptTokens, completionTokens);
                    parsed = converter.convert(response.text());
                } else {
                    var responseSpec = client.prompt()
                            .system(prompt.systemPrompt())
                            .user(prompt.userPrompt())
                            .call();
                    var chatClientResponse = responseSpec.chatClientResponse();
                    rawResponse = chatClientResponse != null
                            ? chatClientResponse.chatResponse()
                            : null;
                    parsed = chatClientResponse == null ? null : converter.convert(responseSpec.content());
                    Usage usage = rawResponse != null ? rawResponse.getMetadata().getUsage() : null;
                    genId = (rawResponse != null && rawResponse.getMetadata() != null)
                            ? rawResponse.getMetadata().getId()
                            : null;
                    promptTokens = usage != null && usage.getPromptTokens() != null
                            ? usage.getPromptTokens()
                            : 0;
                    completionTokens = usage != null && usage.getCompletionTokens() != null
                            ? usage.getCompletionTokens()
                            : 0;
                }

                Duration elapsed = Duration.between(start, Instant.now());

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
                boolean outputLimitReached = maxOutputTokens > 0 && completionTokens >= maxOutputTokens;

                log.warn("[LLM] failed corrId={} runId={} rev={} step={} provider={} configVersion={} model={} genId={} responseStatus={} promptTokens={} completionTokens={} maxOutputTokens={} outputLimitReached={} attempt={} elapsedMs={} retryable={} error={}: {}",
                        corrId,
                        ctx != null ? ctx.runId() : null,
                        ctx != null ? ctx.revision() : null,
                        ctx != null ? ctx.stepName() : null,
                        provider,
                        configurationVersion,
                        modelName,
                        genId,
                        responseStatus,
                        promptTokens,
                        completionTokens,
                        maxOutputTokens > 0 ? maxOutputTokens : null,
                        outputLimitReached,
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
                    || msg.contains("Error reading response")
                    || msg.contains("HTTP 429")
                    || msg.contains("HTTP 500")
                    || msg.contains("HTTP 502")
                    || msg.contains("HTTP 503")
                    || msg.contains("HTTP 504")) {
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