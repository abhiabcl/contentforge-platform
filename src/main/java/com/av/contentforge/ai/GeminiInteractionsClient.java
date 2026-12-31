package com.av.contentforge.ai;

import com.av.contentforge.config.LlmConfiguration;
import com.av.contentforge.config.LlmRuntimeConfiguration;
import com.google.genai.Client;
import com.google.genai.gaos.models.interactions.CreateModelInteraction;
import com.google.genai.gaos.models.interactions.CreateModelInteractionResponseFormat;
import com.google.genai.gaos.models.interactions.GenerationConfig;
import com.google.genai.gaos.models.interactions.Interaction;
import com.google.genai.gaos.models.interactions.InteractionsInput;
import com.google.genai.gaos.models.interactions.Model;
import com.google.genai.gaos.models.interactions.ResponseFormat;
import com.google.genai.gaos.models.interactions.TextResponseFormat;
import com.google.genai.gaos.models.interactions.TextResponseFormatMimeType;
import com.google.genai.gaos.models.operations.CreateInteractionRequest;
import com.google.genai.gaos.models.operations.CreateInteractionRequestBody;
import com.google.genai.errors.ApiException;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import java.net.URI;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class GeminiInteractionsClient {
    public InteractionResponse complete(
            LlmRuntimeConfiguration runtimeConfiguration,
            String model,
            String systemPrompt,
            String userPrompt,
            double temperature,
            double topP,
            int maxOutputTokens,
            int timeoutSeconds,
            Class<?> responseType
    ) {
        if (runtimeConfiguration.apiKey() == null || runtimeConfiguration.apiKey().isBlank()) {
            throw new IllegalStateException("A Google AI Studio API key is required for Gemini Interactions.");
        }

        LlmConfiguration configuration = runtimeConfiguration.configuration();
        CreateModelInteraction.Builder requestBuilder = CreateModelInteraction.builder()
                .model(Model.of(model))
                .input(InteractionsInput.of(userPrompt))
                .systemInstruction(systemPrompt)
                .generationConfig(GenerationConfig.builder()
                        .maxOutputTokens(maxOutputTokens)
                        .temperature((float) temperature)
                        .topP((float) topP)
                        .build());
        if (responseType != String.class) {
            requestBuilder.responseFormat(CreateModelInteractionResponseFormat.of(
                        ResponseFormat.of(TextResponseFormat.builder()
                                .mimeType(TextResponseFormatMimeType.APPLICATION_JSON)
                                .schema(jsonSchema(responseType))
                                .build())));
        }
        CreateModelInteraction request = requestBuilder.build();

        try (Client client = Client.builder()
                .apiKey(runtimeConfiguration.apiKey())
                .httpOptions(httpOptions(configuration.endpointUrl(), timeoutSeconds))
                .build()) {
            Interaction interaction = client.interactions.create(
                            CreateInteractionRequest.builder()
                                    .body(CreateInteractionRequestBody.of(request))
                                    .build())
                    .interaction()
                    .orElseThrow(() -> new GeminiInteractionException(
                            "Google Gemini Interactions response did not contain an interaction."));
            String text = interaction.outputText().orElse("");
            String status = interaction.status()
                    .map(statusValue -> statusValue.value())
                    .orElse("unknown")
                    .toLowerCase(Locale.ROOT);
            if (text.isBlank()) {
                String interactionId = interaction.id().orElse("unknown");
                throw new GeminiInteractionException(
                        "Google Gemini Interactions returned no text (status=" + status
                                + ", interactionId=" + interactionId + ").");
            }
            return new InteractionResponse(
                    text,
                    interaction.id().orElse(null),
                    interaction.usage().flatMap(usage -> usage.totalInputTokens()).orElse(0),
                    interaction.usage().flatMap(usage -> usage.totalOutputTokens()).orElse(0),
                    status
            );
        } catch (GeminiInteractionException ex) {
            throw ex;
        } catch (ApiException ex) {
            String message = ex.code() >= 400
                    ? "Google Gemini Interactions returned HTTP " + ex.code() + "."
                    : "Google Gemini Interactions SDK could not read the provider response.";
            throw new GeminiInteractionException(message, ex);
        } catch (RuntimeException ex) {
            throw new GeminiInteractionException("Google Gemini Interactions SDK request failed.", ex);
        }
    }

    private static HttpOptions httpOptions(String endpointUrl, int timeoutSeconds) {
        URI endpoint = URI.create(endpointUrl);
        String path = endpoint.getPath();
        String interactionsSuffix = "/interactions";
        if (path == null || !path.endsWith(interactionsSuffix)) {
            throw new IllegalArgumentException("Gemini endpoint URL must end with /interactions.");
        }

        String versionedPath = path.substring(0, path.length() - interactionsSuffix.length());
        int versionSeparator = versionedPath.lastIndexOf('/');
        if (versionSeparator < 0 || versionSeparator == versionedPath.length() - 1) {
            throw new IllegalArgumentException("Gemini endpoint URL must include an API version before /interactions.");
        }

        String apiVersion = versionedPath.substring(versionSeparator + 1);
        if (!apiVersion.matches("v[0-9]+(?:beta[0-9]*|alpha[0-9]*)?")) {
            throw new IllegalArgumentException("Gemini endpoint URL must include a supported version path.");
        }
        String basePath = versionedPath.substring(0, versionSeparator);
        String baseUrl = endpoint.getScheme() + "://" + endpoint.getRawAuthority() + basePath;
        Map<String, String> headers = new LinkedHashMap<>();
        StructuredLlmGateway.currentStepContext().ifPresent(context -> {
            headers.put("X-Correlation-Id", context.correlationId());
            if (context.runId() != null) {
                headers.put("X-Run-Id", context.runId().toString());
            }
            headers.put("X-Step-Name", context.stepName());
        });

        HttpOptions.Builder options = HttpOptions.builder()
                .baseUrl(baseUrl)
                .apiVersion(apiVersion)
                .timeout(Math.multiplyExact(timeoutSeconds, 1000))
                .retryOptions(HttpRetryOptions.builder().attempts(1).build());
        if (!headers.isEmpty()) {
            options.headers(headers);
        }
        return options.build();
    }

    private static Map<String, Object> jsonSchema(Class<?> type) {
        if (!type.isRecord()) {
            throw new IllegalArgumentException("Gemini structured output requires a record response type.");
        }
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (RecordComponent component : type.getRecordComponents()) {
            properties.put(component.getName(), jsonSchema(component.getGenericType()));
            required.add(component.getName());
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return schema;
    }

    private static Map<String, Object> jsonSchema(Type type) {
        if (type instanceof Class<?> javaType) {
            if (javaType.isRecord()) {
                return jsonSchema(javaType);
            }
            if (javaType == String.class || javaType == Character.class || javaType == char.class) {
                return Map.of("type", "string");
            }
            if (javaType == Boolean.class || javaType == boolean.class) {
                return Map.of("type", "boolean");
            }
            if (javaType == Byte.class || javaType == byte.class
                    || javaType == Short.class || javaType == short.class
                    || javaType == Integer.class || javaType == int.class
                    || javaType == Long.class || javaType == long.class) {
                return Map.of("type", "integer");
            }
            if (Number.class.isAssignableFrom(javaType)
                    || javaType == float.class || javaType == double.class) {
                return Map.of("type", "number");
            }
            if (javaType.isEnum()) {
                return Map.of(
                        "type", "string",
                        "enum", java.util.Arrays.stream(javaType.getEnumConstants())
                                .map(value -> ((Enum<?>) value).name())
                                .toList()
                );
            }
        }
        if (type instanceof ParameterizedType parameterizedType
                && parameterizedType.getRawType() instanceof Class<?> rawType) {
            Type[] arguments = parameterizedType.getActualTypeArguments();
            if (List.class.isAssignableFrom(rawType) && arguments.length == 1) {
                return Map.of("type", "array", "items", jsonSchema(arguments[0]));
            }
            if (Map.class.isAssignableFrom(rawType) && arguments.length == 2) {
                return Map.of("type", "object", "additionalProperties", jsonSchema(arguments[1]));
            }
        }
        throw new IllegalArgumentException("Unsupported Gemini structured-output field type: " + type.getTypeName());
    }

    public record InteractionResponse(
            String text,
            String generationId,
            int inputTokens,
            int outputTokens,
            String status
    ) {}

    public static final class GeminiInteractionException extends RuntimeException {
        public GeminiInteractionException(String message) {
            super(message);
        }

        public GeminiInteractionException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
