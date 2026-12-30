package com.av.contentforge.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class LlmTelemetrySinkTest {

    @Test
    void concurrentCallsForSameStepKeepTelemetryAssociatedWithCorrelationId() throws Exception {
        LlmTelemetrySink sink = new LlmTelemetrySink();
        UUID runId = UUID.randomUUID();
        CountDownLatch bothRecorded = new CountDownLatch(2);
        CountDownLatch allowConsume = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> recordThenConsume(
                    sink, runId, "model-a", bothRecorded, allowConsume));
            var second = executor.submit(() -> recordThenConsume(
                    sink, runId, "model-b", bothRecorded, allowConsume));

            assertTrue(bothRecorded.await(5, TimeUnit.SECONDS));
            allowConsume.countDown();

            assertEquals("model-a", first.get(5, TimeUnit.SECONDS).modelName());
            assertEquals("model-b", second.get(5, TimeUnit.SECONDS).modelName());
        }
    }

    private LlmTelemetrySink.RecordedTelemetry recordThenConsume(
            LlmTelemetrySink sink,
            UUID runId,
            String model,
            CountDownLatch bothRecorded,
            CountDownLatch allowConsume
    ) throws Exception {
        try (var ignored = StructuredLlmGateway.withStepContext(runId, 1, "WriterAgent")) {
            String correlationId = StructuredLlmGateway.currentStepContext()
                    .orElseThrow()
                    .correlationId();
            sink.record(runId, 1, "WriterAgent",
                    new StructuredLlmGateway.LlmResult<>("result", model, 1, 2, 3));
            bothRecorded.countDown();
            assertTrue(allowConsume.await(5, TimeUnit.SECONDS));
            return sink.consume(runId, 1, "WriterAgent", correlationId).orElseThrow();
        }
    }
}
