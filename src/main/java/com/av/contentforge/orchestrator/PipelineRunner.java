package com.av.contentforge.orchestrator;

import com.av.contentforge.agents.*;
import com.av.contentforge.spi.AgentStep;
import com.av.contentforge.spi.RunState;
import com.av.contentforge.spi.WorkflowContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PipelineRunner {
    private final AgentRegistry registry;
    private final ArtifactStore artifactStore;
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final AgentRegistry agentRegistry;

    public PipelineRunner(AgentRegistry registry, ArtifactStore artifactStore, JdbcClient jdbc, ObjectMapper mapper, AgentRegistry agentRegistry) {
        this.registry = registry;
        this.artifactStore = artifactStore;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.agentRegistry = agentRegistry;
    }

    @Transactional
    public <I, O> O runSingleStep(
            UUID runId,
            int revision,
            String stepName,
            AgentStep<I, O> step,
            Map<String, Object> inputPayload,
            WorkflowContext ctx) {

        Object typedInput = resolveStepInput(stepName, step, inputPayload, ctx);

        long startNs = System.nanoTime();
        try {
            O output = invokeStepExecute(step, ctx, typedInput);
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000;

            artifactStore.saveImmutable(runId, stepName, revision, step.schemaVersion(), output);
            recordExecution(runId, stepName, revision, "deterministic-or-spring-ai", latencyMs, "SUCCESS", null);
            return output;
        } catch (Exception ex) {
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000;
            recordExecution(runId, stepName, revision, "deterministic-or-spring-ai", latencyMs, "FAILED", ex.getMessage());
            throw ex;
        }
    }

    public void runSequence(
            UUID runId,
            int revision,
            List<String> stepNames,
            Map<String, Object> inputPayload,
            WorkflowContext ctx) {
        for (String stepName : stepNames) {
            AgentStep<?, ?> step = agentRegistry.find(stepName)
                    .orElseThrow(() -> new IllegalStateException("Unknown agent step: " + stepName));
            runSingleStep(runId, revision, stepName, step, inputPayload, ctx);
        }
    }

    @Transactional
    public void transitionState(UUID runId, RunState nextState) {
        RunState current = jdbc.sql("SELECT state FROM workflow_runs WHERE id = :id FOR UPDATE")
                .param("id", runId)
                .query(String.class)
                .single()
                .transform(RunState::valueOf);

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
        transitionState(runId, RunState.RUNNING);

        try {
            for (String stepName : stepNames) {
                @SuppressWarnings("unchecked")
                AgentStep<Object, Object> step = (AgentStep<Object, Object>) registry.find(stepName)
                        .orElseThrow(() -> new IllegalArgumentException("Unknown agent step: " + stepName));

                Map<String, Object> prior = artifactStore.loadPriorArtifacts(runId, revision);
                WorkflowContext ctx = new WorkflowContext(
                        runId, tenantId, brandProfileId, brandProfileVersion, revision, inputPayload, prior
                );

                Object typedInput = resolveStepInput(stepName, step, inputPayload, ctx);

                long startNs = System.nanoTime();
                Object output = invokeStepExecute(step, ctx, typedInput);
                long latencyMs = (System.nanoTime() - startNs) / 1_000_000;

                artifactStore.saveImmutable(runId, stepName, revision, step.schemaVersion(), output);
                recordExecution(runId, stepName, 1, "deterministic-or-spring-ai", latencyMs, "SUCCESS", null);
            }

            transitionState(runId, RunState.PENDING_APPROVAL);
        } catch (Exception ex) {
            recordExecution(runId, "PIPELINE", 1, null, 0, "FAILED", ex.getClass().getSimpleName());
            transitionState(runId, RunState.FAILED_RETRYABLE);
            throw ex;
        }
    }

    @SuppressWarnings("unchecked")
    private <I, O> O invokeStepExecute(AgentStep<I, O> step, WorkflowContext ctx, Object typedInput) {
        I input = step.inputType().cast(typedInput);
        return step.execute(ctx, input);
    }
    private void recordExecution(
            UUID runId, String stepName, int attempt, String model, long latencyMs, String status, String errorCode
    ) {
        jdbc.sql("""
            INSERT INTO agent_executions (run_id, step_name, attempt, model_name, latency_ms, status, error_code)
            VALUES (:runId, :stepName, :attempt, :model, :latencyMs, :status, :errorCode)
            """)
                .param("runId", runId)
                .param("stepName", stepName)
                .param("attempt", attempt)
                .param("model", model)
                .param("latencyMs", latencyMs)
                .param("status", status)
                .param("errorCode", errorCode)
                .update();
    }

    private Object resolveStepInput(String stepName, AgentStep<?, ?> step, Map<String, Object> inputPayload, WorkflowContext ctx) {
        return switch (stepName) {
            case "ResearchAgent" -> mapper.convertValue(inputPayload, ResearchInput.class);
            case "WriterAgent" -> {
                String topic = String.valueOf(inputPayload.getOrDefault("topicDescription", ""));
                Object rawResearch = ctx.priorArtifacts().get("ResearchAgent");
                ResearchOutput research = rawResearch == null ? null : mapper.convertValue(rawResearch, ResearchOutput.class);
                yield new WriterInput(topic, research);
            }
            case "CriticAgent" -> {
                Object rawDraft = ctx.priorArtifacts().get("WriterAgent");
                Object rawResearch = ctx.priorArtifacts().get("ResearchAgent");
                WriterOutput draft = rawDraft == null ? null : mapper.convertValue(rawDraft, WriterOutput.class);
                ResearchOutput research = rawResearch == null ? null : mapper.convertValue(rawResearch, ResearchOutput.class);
                yield new CriticInput(draft, research);
            }
            default -> mapper.convertValue(inputPayload, step.inputType());
        };
    }
}