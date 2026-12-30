package com.av.contentforge.ai;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class LlmTelemetrySink {

    public record RecordedTelemetry(
            String modelName,
            int tokensIn,
            int tokensOut,
            BigDecimal costUsd,
            long latencyMs
    ) {
        public RecordedTelemetry {
            modelName = (modelName == null || modelName.isBlank()) ? "unknown" : modelName;
            tokensIn = Math.max(0, tokensIn);
            tokensOut = Math.max(0, tokensOut);
            costUsd = costUsd == null ? BigDecimal.ZERO : costUsd;
            latencyMs = Math.max(0L, latencyMs);
        }
    }

    private record Key(UUID runId, int revision, String stepName, String correlationId) {}

    private final Map<Key, RecordedTelemetry> latest = new ConcurrentHashMap<>();

    public void record(UUID runId, int revision, String stepName, StructuredLlmGateway.LlmResult<?> result) {
        if (runId == null || stepName == null || stepName.isBlank() || result == null) {
            return;
        }
        int promptTokens = result.promptTokens();
        int completionTokens = result.completionTokens();

        String correlationId = StructuredLlmGateway.currentStepContext()
                .map(StructuredLlmGateway.StepContext::correlationId)
                .orElse(null);
        Key key = new Key(runId, revision, stepName, correlationId);
        latest.put(key, new RecordedTelemetry(
                result.model(),
                promptTokens,
                completionTokens,
                BigDecimal.ZERO,
                result.latencyMs()
        ));
    }

    public Optional<RecordedTelemetry> consume(UUID runId, int revision, String stepName) {
        return consume(runId, revision, stepName, null);
    }

    public Optional<RecordedTelemetry> consume(
            UUID runId,
            int revision,
            String stepName,
            String correlationId
    ) {
        if (runId == null || stepName == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(latest.remove(new Key(runId, revision, stepName, correlationId)));
    }

    public void clearRun(UUID runId) {
        if (runId == null) {
            return;
        }
        latest.keySet().removeIf(k -> Objects.equals(k.runId(), runId));
    }
}