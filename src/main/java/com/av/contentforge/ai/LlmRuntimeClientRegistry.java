package com.av.contentforge.ai;

import com.av.contentforge.config.LlmConfiguration;
import com.av.contentforge.config.LlmRuntimeConfiguration;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import io.micrometer.observation.ObservationRegistry;
import okhttp3.Request;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

@Component
public class LlmRuntimeClientRegistry {
    private static final Logger log = LoggerFactory.getLogger(LlmRuntimeClientRegistry.class);
    private static final int MAX_CACHED_VERSIONS = 32;

    private final ObservationRegistry observationRegistry;
    private final GeminiInteractionsClient geminiInteractionsClient;
    private final Map<ClientKey, ChatClient> clients = new LinkedHashMap<>(16, 0.75f, true);

    public LlmRuntimeClientRegistry(
            ObservationRegistry observationRegistry,
            GeminiInteractionsClient geminiInteractionsClient
    ) {
        this.observationRegistry = observationRegistry;
        this.geminiInteractionsClient = geminiInteractionsClient;
    }

    public ChatClient clientFor(LlmRuntimeConfiguration runtimeConfiguration, LlmRole role) {
        long version = runtimeConfiguration.configuration().version();
        synchronized (clients) {
            ClientKey key = new ClientKey(version, role);
            ChatClient client = clients.computeIfAbsent(key, ignored -> buildClient(runtimeConfiguration, role));
            while (clients.size() > MAX_CACHED_VERSIONS * LlmRole.values().length) {
                clients.remove(clients.keySet().iterator().next());
            }
            return client;
        }
    }

    public String modelFor(LlmConfiguration configuration, LlmRole role) {
        return switch (role) {
            case RESEARCH -> configuration.researchModel();
            case WRITER -> configuration.writerModel();
            case CRITIC -> configuration.criticModel();
        };
    }

    public void testConnection(LlmRuntimeConfiguration runtimeConfiguration) {
        LlmConfiguration configuration = runtimeConfiguration.configuration();
        log.info("llm.settings.connection_test_started version={} provider={} model={} timeoutSeconds={} endpoint={}",
                configuration.version(),
                configuration.provider(),
                configuration.writerModel(),
                configuration.requestTimeoutSeconds(),
                configuration.endpointUrl());
        try {
            String content;
            if ("gemini-interactions".equals(configuration.provider())) {
                content = geminiInteractionsClient.complete(
                        runtimeConfiguration,
                        configuration.writerModel(),
                        "You are checking model connectivity.",
                        "Reply with the single word OK.",
                        configuration.temperature(),
                        configuration.topP(),
                        Math.min(configuration.maxTokens(), 32),
                        configuration.requestTimeoutSeconds(),
                        String.class
                ).text();
            } else {
                ChatClient client = clientFor(runtimeConfiguration, LlmRole.WRITER);
                content = client.prompt()
                        .user("Reply with the single word OK.")
                        .call()
                        .content();
            }
            if (content == null || content.isBlank()) {
                throw new IllegalStateException("The provider returned an empty response.");
            }
            log.info("llm.settings.connection_test_succeeded version={} model={}",
                    configuration.version(), configuration.writerModel());
        } catch (RuntimeException ex) {
            String reason = connectionFailureReason(ex);
            Throwable rootCause = rootCause(ex);
            log.warn("llm.settings.connection_test_failed version={} errorType={} rootCauseType={} reason={}",
                    configuration.version(),
                    ex.getClass().getSimpleName(),
                    rootCause.getClass().getSimpleName(),
                    reason);
            throw new LlmConnectionTestException(
                    "Connection test failed: " + reason + " Check the endpoint, model, and API credential.",
                    ex
            );
        }
    }

    private static String connectionFailureReason(RuntimeException exception) {
        Throwable cause = exception;
        while (cause != null) {
            if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) {
                return "The provider request timed out.";
            }
            cause = cause.getCause();
        }
        if (exception instanceof GeminiInteractionsClient.GeminiInteractionException
                || exception instanceof RestClientResponseException) {
            return safeDetail(exception.getMessage());
        }
        return "The provider request failed (" + rootCause(exception).getClass().getSimpleName() + ").";
    }

    private static String safeDetail(String message) {
        if (message == null || message.isBlank()) {
            return "The provider returned an unexpected response.";
        }
        String singleLine = message.replaceAll("[\\r\\n\\t]", " ").trim();
        return singleLine.length() <= 240 ? singleLine : singleLine.substring(0, 240);
    }

    private static Throwable rootCause(Throwable exception) {
        Throwable cause = exception;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }

    private ChatClient buildClient(LlmRuntimeConfiguration runtimeConfiguration, LlmRole role) {
        LlmConfiguration configuration = runtimeConfiguration.configuration();
        if (!"openai-compatible".equals(configuration.provider())) {
            throw new IllegalStateException("The selected provider does not use OpenAI-compatible chat completions.");
        }
        OpenAiChatOptions.Builder options = OpenAiChatOptions.builder()
                .baseUrl(configuration.endpointUrl())
                .model(modelFor(configuration, role))
                .temperature(configuration.temperature())
                .topP(configuration.topP())
                .maxTokens(configuration.maxTokens())
                .maxRetries(configuration.maxRetries())
                .timeout(Duration.ofSeconds(configuration.requestTimeoutSeconds()));
        if (runtimeConfiguration.apiKey() != null && !runtimeConfiguration.apiKey().isBlank()) {
            options.apiKey(runtimeConfiguration.apiKey());
        }

        OpenAiHttpClientBuilderCustomizer httpCustomizer = builder -> {
            builder.timeout(Duration.ofSeconds(configuration.requestTimeoutSeconds()));
            builder.interceptor(chain -> {
                Request.Builder request = chain.request().newBuilder();
                String correlationId = StructuredLlmGateway.currentStepContext()
                        .map(context -> {
                            request.header("X-Correlation-Id", context.correlationId());
                            request.header("X-Request-Id", context.correlationId());
                            if (context.runId() != null) {
                                request.header("X-Run-Id", context.runId().toString());
                            }
                            request.header("X-Step-Name", context.stepName());
                            return context.correlationId();
                        })
                        .orElse("none");
                Response response = chain.proceed(request.build());
                String upstreamRequestId = response.header("x-request-id");
                if (upstreamRequestId != null) {
                    log.info("llm.http_response version={} corrId={} status={} upstreamRequestId={}",
                            configuration.version(), correlationId, response.code(), upstreamRequestId);
                }
                return response;
            });
        };

        OpenAiChatModel chatModel = OpenAiChatModel.builder()
                .options(options.build())
                .observationRegistry(observationRegistry)
                .httpClientBuilderCustomizer(httpCustomizer)
                .build();
        log.info("llm.runtime_client.created version={} provider={} endpoint={} models=[research={},writer={},critic={}]",
                configuration.version(),
                configuration.provider(),
                configuration.endpointUrl(),
                configuration.researchModel(),
                configuration.writerModel(),
                configuration.criticModel());
        return ChatClient.builder(chatModel).build();
    }

    private record ClientKey(long version, LlmRole role) {}

    public static final class LlmConnectionTestException extends RuntimeException {
        public LlmConnectionTestException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
