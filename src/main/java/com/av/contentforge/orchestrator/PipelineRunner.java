package com.av.contentforge.orchestrator;

import com.av.contentforge.agents.CriticInput;
import com.av.contentforge.agents.ResearchInput;
import com.av.contentforge.agents.ResearchOutput;
import com.av.contentforge.agents.WriterInput;
import com.av.contentforge.agents.WriterOutput;
import com.av.contentforge.ai.LlmTelemetrySink;
import com.av.contentforge.ai.StructuredLlmGateway;
import com.av.contentforge.ai.TelemetryRecordedException;
import com.av.contentforge.spi.AgentStep;
import com.av.contentforge.spi.RunState;
import com.av.contentforge.spi.WorkflowContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PipelineRunner {
    private static final Logger log = LoggerFactory.getLogger(PipelineRunner.class);
    private static final String DEFAULT_MODEL = "deterministic-or-spring-ai";
    private static final int DEFAULT_ATTEMPT = 1;

    private final AgentRegistry registry;
    private final ArtifactStore artifactStore;
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final ExecutionTelemetryService telemetryService;
    private final LlmTelemetrySink telemetrySink;
    private final TransactionTemplate transactionTemplate;
    private final MeterRegistry meterRegistry;

    public PipelineRunner(
            AgentRegistry registry,
            ArtifactStore artifactStore,
            JdbcClient jdbc,
            ObjectMapper mapper,
            ExecutionTelemetryService telemetryService,
            LlmTelemetrySink telemetrySink,
            PlatformTransactionManager transactionManager,
            MeterRegistry meterRegistry
    ) {
        this.registry = registry;
        this.artifactStore = artifactStore;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.telemetryService = telemetryService;
        this.telemetrySink = telemetrySink;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.meterRegistry = meterRegistry;
    }

    public <I, O> O runSingleStep(
            UUID runId,
            int revision,
            String stepName,
            AgentStep<I, O> step,
            Map<String, Object> inputPayload,
            WorkflowContext ctx
    ) {
        Object typedInput = resolveStepInput(stepName, step, inputPayload, ctx);
        String corrId = runId + ":r" + revision + ":" + stepName;

        long startNs = System.nanoTime();
        log.info("[STEP] start corrId={} runId={} rev={} step={}", corrId, runId, revision, stepName);

        try {
            telemetryService.recordStarted(runId, revision, DEFAULT_ATTEMPT, stepName, null);
            O output;
            try (var ignored = StructuredLlmGateway.withStepContext(runId, revision, stepName)) {
                corrId = StructuredLlmGateway.currentStepContext()
                        .map(StructuredLlmGateway.StepContext::correlationId)
                        .orElse(corrId);
                output = invokeStepExecute(step, ctx, typedInput);
            }
            long elapsedMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000);

            Integer sourceRevision = revision > 1 ? revision - 1 : null;
            UUID parentArtifactId = sourceRevision == null
                    ? null
                    : artifactStore.findLatestArtifactId(runId, sourceRevision, stepName).orElse(null);
            String feedbackNotes = revision > 1 ? extractFeedbackNotes(inputPayload) : null;

            Optional<LlmTelemetrySink.RecordedTelemetry> recorded =
                    telemetrySink.consume(runId, revision, stepName, corrId);

            if (recorded.isEmpty()) {
                log.warn("[TELEMETRY] missing recorded telemetry corrId={} runId={} rev={} step={}; falling back to {}",
                        corrId, runId, revision, stepName, DEFAULT_MODEL);
            }

            String modelName = recorded
                    .map(LlmTelemetrySink.RecordedTelemetry::modelName)
                    .filter(m -> m != null && !m.isBlank())
                    .orElse(DEFAULT_MODEL);
            int tokensIn = recorded.map(LlmTelemetrySink.RecordedTelemetry::tokensIn).orElse(0);
            int tokensOut = recorded.map(LlmTelemetrySink.RecordedTelemetry::tokensOut).orElse(0);
            BigDecimal costUsd = recorded
                    .map(LlmTelemetrySink.RecordedTelemetry::costUsd)
                    .orElse(BigDecimal.ZERO);
            long latencyMs = recorded
                    .map(LlmTelemetrySink.RecordedTelemetry::latencyMs)
                    .filter(ms -> ms > 0L)
                    .orElse(elapsedMs);

            transactionTemplate.executeWithoutResult(status -> {
                try {
                    artifactStore.saveImmutableWithLineage(
                            runId,
                            stepName,
                            revision,
                            step.schemaVersion(),
                            output,
                            parentArtifactId,
                            sourceRevision,
                            feedbackNotes
                    );
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to persist artifact lineage for step " + stepName, e);
                }

                recordExecution(
                        runId,
                        revision,
                        stepName,
                        DEFAULT_ATTEMPT,
                        truncate(modelName, 120),
                        tokensIn,
                        tokensOut,
                        costUsd,
                        latencyMs,
                        "SUCCESS",
                        null
                );
            });

            log.info("[STEP] completed corrId={} runId={} rev={} step={} model={} tokensIn={} tokensOut={} latencyMs={}",
                    corrId, runId, revision, stepName, modelName, tokensIn, tokensOut, latencyMs);
            recordStepMetrics(stepName, "success", latencyMs);
            return output;
        } catch (TelemetryRecordedException ex) {
            long latencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000);
            Optional<LlmTelemetrySink.RecordedTelemetry> recorded =
                    telemetrySink.consume(runId, revision, stepName, corrId);
            String modelName = recorded
                    .map(LlmTelemetrySink.RecordedTelemetry::modelName)
                    .filter(m -> m != null && !m.isBlank())
                    .orElse(DEFAULT_MODEL);

            log.warn("[STEP] failed corrId={} runId={} rev={} step={} model={} latencyMs={} alreadyRecorded={}",
                    corrId, runId, revision, stepName, modelName, latencyMs, ex.isTelemetryAlreadyRecorded());

            if (!ex.isTelemetryAlreadyRecorded()) {
                recordFailureSafe(runId, revision, DEFAULT_ATTEMPT, stepName, modelName, latencyMs, ex);
            }
            recordStepMetrics(stepName, "failure", latencyMs);
            throw new PipelineStepException(ex);
        } catch (RuntimeException ex) {
            long latencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000);
            Optional<LlmTelemetrySink.RecordedTelemetry> recorded =
                    telemetrySink.consume(runId, revision, stepName, corrId);
            String modelName = recorded
                    .map(LlmTelemetrySink.RecordedTelemetry::modelName)
                    .filter(m -> m != null && !m.isBlank())
                    .orElse(DEFAULT_MODEL);

            log.warn("[STEP] failed(runtime) corrId={} runId={} rev={} step={} model={} latencyMs={}",
                    corrId, runId, revision, stepName, modelName, latencyMs);

            recordFailureSafe(runId, revision, DEFAULT_ATTEMPT, stepName, modelName, latencyMs, ex);
            recordStepMetrics(stepName, "failure", latencyMs);
            throw new PipelineStepException(ex);
        } catch (Exception ex) {
            long latencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000);
            Optional<LlmTelemetrySink.RecordedTelemetry> recorded =
                    telemetrySink.consume(runId, revision, stepName, corrId);
            String modelName = recorded
                    .map(LlmTelemetrySink.RecordedTelemetry::modelName)
                    .filter(m -> m != null && !m.isBlank())
                    .orElse(DEFAULT_MODEL);

            log.warn("[STEP] failed(checked) corrId={} runId={} rev={} step={} model={} latencyMs={}",
                    corrId, runId, revision, stepName, modelName, latencyMs);

            IllegalStateException wrapped =
                    new IllegalStateException("Step execution failed: " + stepName, ex);
            recordFailureSafe(runId, revision, DEFAULT_ATTEMPT, stepName, modelName, latencyMs, wrapped);
            recordStepMetrics(stepName, "failure", latencyMs);
            throw new PipelineStepException(wrapped);
        }
    }

    private void recordStepMetrics(String stepName, String outcome, long latencyMs) {
        meterRegistry.counter("contentforge.workflow.steps", "step", stepName, "outcome", outcome)
                .increment();
        Timer.builder("contentforge.workflow.step.duration")
                .tag("step", stepName)
                .tag("outcome", outcome)
                .register(meterRegistry)
                .record(Math.max(0L, latencyMs), TimeUnit.MILLISECONDS);
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private String extractFeedbackNotes(Map<String, Object> inputPayload) {
        if (inputPayload == null) {
            return null;
        }
        Object raw = inputPayload.get("revisionNotes");
        if (raw == null || raw.toString().isBlank()) {
            raw = inputPayload.get("reviewerNotes");
        }
        if (raw == null) {
            return null;
        }
        String value = raw.toString().trim();
        return value.isEmpty() ? null : value;
    }

    public void runSequence(
            UUID runId,
            int revision,
            List<String> stepNames,
            Map<String, Object> inputPayload,
            WorkflowContext ctx
    ) {
        for (String stepName : stepNames) {
            @SuppressWarnings("unchecked")
            AgentStep<Object, Object> step = (AgentStep<Object, Object>) registry.find(stepName)
                    .orElseThrow(() -> new IllegalStateException("Unknown agent step: " + stepName));
            try {
                Map<String, Object> priorArtifacts = new LinkedHashMap<>();
                if (ctx.priorArtifacts() != null) {
                    priorArtifacts.putAll(ctx.priorArtifacts());
                }
                priorArtifacts.putAll(artifactStore.loadPriorArtifacts(runId, revision));
                WorkflowContext stepContext = new WorkflowContext(
                        ctx.runId(),
                        ctx.tenantId(),
                        ctx.brandProfileId(),
                        ctx.brandProfileVersion(),
                        revision,
                        inputPayload,
                        priorArtifacts
                );
                runSingleStep(runId, revision, stepName, step, inputPayload, stepContext);
            } catch (PipelineStepException ex) {
                throw unwrap(ex);
            }
        }
    }

    @Transactional
    public void transitionState(UUID runId, RunState nextState) {
        String currentRaw = jdbc.sql("SELECT state FROM workflow_runs WHERE id = :id FOR UPDATE")
                .param("id", runId)
                .query(String.class)
                .single();
        RunState current = RunState.fromPersisted(currentRaw);

        if (current == nextState) {
            return;
        }

        if (!current.canTransitionTo(nextState)) {
            throw new IllegalStateException("Invalid transition: " + current + " -> " + nextState);
        }

        jdbc.sql("""
            UPDATE workflow_runs
            SET state = :nextState, row_version = row_version + 1, updated_at = now()
            WHERE id = :id
            """)
                .param("nextState", nextState.name())
                .param("id", runId)
                .update();
    }

    public void runSequence(
            UUID runId,
            String tenantId,
            UUID brandProfileId,
            int brandProfileVersion,
            int revision,
            Map<String, Object> inputPayload,
            List<String> stepNames
    ) {
        log.info("workflow.run.started runId={} revision={} stepCount={}", runId, revision, stepNames.size());
        transitionStateInTransaction(runId, RunState.RUNNING);

        try {
            int priorRevision = Math.max(1, revision - 1);
            for (String stepName : stepNames) {
                @SuppressWarnings("unchecked")
                AgentStep<Object, Object> step = (AgentStep<Object, Object>) registry.find(stepName)
                        .orElseThrow(() -> new IllegalArgumentException("Unknown agent step: " + stepName));

                Map<String, Object> prior = new LinkedHashMap<>();
                if (revision > 1) {
                    prior.putAll(artifactStore.loadPriorArtifacts(runId, priorRevision));
                }
                prior.putAll(artifactStore.loadPriorArtifacts(runId, revision));

                WorkflowContext ctx = new WorkflowContext(
                        runId, tenantId, brandProfileId, brandProfileVersion, revision, inputPayload, prior
                );

                runSingleStep(runId, revision, stepName, step, inputPayload, ctx);
            }
            log.info("workflow.run.completed runId={} revision={} stepCount={}", runId, revision, stepNames.size());
            transitionStateInTransaction(runId, RunState.PENDING_APPROVAL);
        } catch (PipelineStepException ex) {
            throw unwrap(ex);
        } catch (RuntimeException ex) {
            recordFailureSafe(runId, revision, DEFAULT_ATTEMPT, "PIPELINE", DEFAULT_MODEL, 0L, ex);
            throw ex;
        } catch (Exception ex) {
            recordFailureSafe(runId, revision, DEFAULT_ATTEMPT, "PIPELINE", DEFAULT_MODEL, 0L, ex);
            throw new IllegalStateException("Pipeline execution failed for run " + runId, ex);
        }
    }

    private void transitionStateInTransaction(UUID runId, RunState state) {
        transactionTemplate.executeWithoutResult(status -> transitionState(runId, state));
    }

    private void recordFailureSafe(
            UUID runId, int revision, int attempt, String stepName,
            String modelName, long latencyMs, Exception ex
    ) {
        try {
            String errorCode = ex.getClass().getSimpleName();
            telemetryService.recordFailure(runId, revision, attempt, stepName, modelName, latencyMs, errorCode);
        } catch (Exception telemetryEx) {
            log.error("Failed to record telemetry for run={} rev={} step={}", runId, revision, stepName, telemetryEx);
        }
    }

    private <I, O> O invokeStepExecute(AgentStep<I, O> step, WorkflowContext ctx, Object typedInput) {
        try {
            I input = step.inputType().cast(typedInput);
            return step.execute(ctx, input);
        } catch (ClassCastException ex) {
            throw new IllegalArgumentException(
                    "Invalid input type for step " + step.getClass().getSimpleName()
                            + ": expected " + step.inputType().getName()
                            + " but got " + (typedInput == null ? "null" : typedInput.getClass().getName()),
                    ex
            );
        }
    }

    private void recordExecution(
            UUID runId,
            int revision,
            String stepName,
            int attempt,
            String model,
            int tokensIn,
            int tokensOut,
            BigDecimal costUsd,
            long latencyMs,
            String status,
            String errorCode
    ) {
        jdbc.sql("""
            INSERT INTO agent_executions (
                run_id, revision, step_name, attempt, model_name,
                tokens_in, tokens_out, cost_usd, latency_ms, status, error_code
            ) VALUES (
                :runId, :revision, :stepName, :attempt, :model,
                :tokensIn, :tokensOut, :costUsd, :latencyMs, :status, :errorCode
            )
            """)
                .param("runId", runId)
                .param("revision", revision)
                .param("stepName", stepName)
                .param("attempt", attempt)
                .param("model", model)
                .param("tokensIn", tokensIn)
                .param("tokensOut", tokensOut)
                .param("costUsd", costUsd)
                .param("latencyMs", latencyMs)
                .param("status", status)
                .param("errorCode", errorCode)
                .update();
    }

    private Object resolveStepInput(
            String stepName,
            AgentStep<?, ?> step,
            Map<String, Object> inputPayload,
            WorkflowContext ctx
    ) {
        Map<String, Object> safePayload = inputPayload == null ? Map.of() : inputPayload;
        try {
            return switch (stepName) {
                case "ResearchAgent" -> mapper.convertValue(safePayload, ResearchInput.class);
                case "WriterAgent" -> {
                    String topic = String.valueOf(safePayload.getOrDefault("topicDescription", ""));
                    Object rawResearch = ctx.priorArtifacts().get("ResearchAgent");
                    ResearchOutput research = rawResearch == null
                            ? null
                            : mapper.convertValue(rawResearch, ResearchOutput.class);
                    yield new WriterInput(topic, research);
                }
                case "CriticAgent" -> {
                    Object rawDraft = ctx.priorArtifacts().get("WriterAgent");
                    Object rawResearch = ctx.priorArtifacts().get("ResearchAgent");
                    WriterOutput draft = rawDraft == null ? null : mapper.convertValue(rawDraft, WriterOutput.class);
                    ResearchOutput research = rawResearch == null
                            ? null
                            : mapper.convertValue(rawResearch, ResearchOutput.class);
                    yield new CriticInput(draft, research);
                }
                default -> mapper.convertValue(safePayload, step.inputType());
            };
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Failed to map input for step " + stepName, ex);
        }
    }

    private static RuntimeException unwrap(PipelineStepException ex) {
        Throwable cause = ex.getCause();
        if (cause instanceof RuntimeException re) {
            return re;
        }
        return new IllegalStateException("Step execution failed", cause);
    }

    private static final class PipelineStepException extends RuntimeException {
        PipelineStepException(Throwable cause) {
            super(cause);
        }
    }
}