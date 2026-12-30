package com.av.contentforge.orchestrator;

import com.av.contentforge.spi.AgentStep;
import com.av.contentforge.spi.RunState;
import com.av.contentforge.spi.WorkflowContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RevisionService {

    private static final List<String> REVISION_STEPS = List.of("WriterAgent", "CriticAgent");

    private final JdbcClient jdbcClient;
    private final PipelineRunner pipelineRunner;
    private final AgentRegistry agentRegistry;
    private final ArtifactStore artifactStore;
    private final ObjectMapper objectMapper;

    public RevisionService(
            JdbcClient jdbcClient,
            PipelineRunner pipelineRunner,
            AgentRegistry agentRegistry,
            ArtifactStore artifactStore,
            ObjectMapper objectMapper) {
        this.jdbcClient = jdbcClient;
        this.pipelineRunner = pipelineRunner;
        this.agentRegistry = agentRegistry;
        this.artifactStore = artifactStore;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public RevisionResult requestChanges(UUID runId, String actorId, String feedbackNotes) {
        RunRow run = lockAndLoadRun(runId);
        RunState currentState = RunState.fromPersisted(run.state());

        if (currentState != RunState.PENDING_APPROVAL
                || !currentState.canTransitionTo(RunState.RUNNING)) {
            throw new IllegalStateException(
                    "Cannot request changes from state " + currentState + " for run " + runId);
        }

        int currentRevision = run.activeRevision();
        int nextRevision = currentRevision + 1;

        jdbcClient.sql("""
                UPDATE workflow_runs
                SET state = :state,
                    active_revision = :nextRevision,
                    row_version = row_version + 1,
                    updated_at = now()
                WHERE id = :runId
                """)
                .param("state", RunState.RUNNING.name())
                .param("nextRevision", nextRevision)
                .param("runId", runId)
                .update();

        Map<String, Object> basePayload = parseJsonMap(run.inputPayloadJson());
        Map<String, Object> priorArtifacts = artifactStore.loadPriorArtifacts(runId, currentRevision);
        Object priorCritic = priorArtifacts.get("CriticAgent");
        String normalizedNotes = feedbackNotes == null ? "" : feedbackNotes;

        Map<String, Object> revisionInputPayload = new LinkedHashMap<>(basePayload);
        revisionInputPayload.put("revision", nextRevision);
        revisionInputPayload.put("previousRevision", currentRevision);
        revisionInputPayload.put("reviewerNotes", normalizedNotes);
        revisionInputPayload.put("revisionNotes", normalizedNotes);
        revisionInputPayload.put("requestedBy", actorId);
        revisionInputPayload.put("previousCriticFeedback", priorCritic == null ? Map.of() : priorCritic);

        WorkflowContext ctx = buildContext(run, nextRevision, revisionInputPayload, priorArtifacts);

        for (String stepName : REVISION_STEPS) {
            AgentStep<?, ?> step = agentRegistry.find(stepName)
                    .orElseThrow(() -> new IllegalStateException("Unknown agent step: " + stepName));
            pipelineRunner.runSingleStep(runId, nextRevision, stepName, step, revisionInputPayload, ctx);
        }

        if (!RunState.RUNNING.canTransitionTo(RunState.PENDING_APPROVAL)) {
            throw new IllegalStateException("Invalid transition from RUNNING to PENDING_APPROVAL");
        }

        jdbcClient.sql("""
                UPDATE workflow_runs
                SET state = :state,
                    row_version = row_version + 1,
                    updated_at = now()
                WHERE id = :runId
                """)
                .param("state", RunState.PENDING_APPROVAL.name())
                .param("runId", runId)
                .update();

        return new RevisionResult(runId, nextRevision, RunState.PENDING_APPROVAL.name());
    }

    private RunRow lockAndLoadRun(UUID runId) {
        return jdbcClient.sql("""
                SELECT id, tenant_id, brand_profile_id, brand_profile_version,
                       state, content_type, active_revision, input_payload::text AS payload_json
                FROM workflow_runs
                WHERE id = :runId
                FOR UPDATE
                """)
                .param("runId", runId)
                .query((rs, rowNum) -> new RunRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("tenant_id"),
                        rs.getObject("brand_profile_id", UUID.class),
                        rs.getInt("brand_profile_version"),
                        rs.getString("state"),
                        rs.getString("content_type"),
                        rs.getInt("active_revision"),
                        rs.getString("payload_json")))
                .single();
    }

    private Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse workflow_runs.input_payload", e);
        }
    }

    private WorkflowContext buildContext(
            RunRow run,
            int nextRevision,
            Map<String, Object> inputPayload,
            Map<String, Object> priorArtifacts) {
        return new WorkflowContext(
                run.id(),
                run.tenantId(),
                run.brandProfileId(),
                run.brandProfileVersion(),
                nextRevision,
                inputPayload,
                priorArtifacts);
    }

    public record RunRow(
            UUID id,
            String tenantId,
            UUID brandProfileId,
            int brandProfileVersion,
            String state,
            String contentType,
            int activeRevision,
            String inputPayloadJson) {}

    public record RevisionResult(UUID runId, int activeRevision, String state) {}
}