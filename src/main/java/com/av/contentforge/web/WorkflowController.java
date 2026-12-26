package com.av.contentforge.web;

import com.av.contentforge.orchestrator.PipelineRunner;
import com.av.contentforge.orchestrator.RevisionService;
import com.av.contentforge.publishers.PublishingService;
import com.av.contentforge.spi.RunState;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/runs")
public class WorkflowController {
    private static final UUID DEFAULT_BRAND_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final List<String> DEFAULT_STEPS = List.of("ResearchAgent", "WriterAgent", "CriticAgent");

    private final JdbcClient jdbc;
    private final PipelineRunner pipelineRunner;
    private final PublishingService publishingService;
    private final ObjectMapper mapper;
    private final RevisionService revisionService;

    public WorkflowController(
            JdbcClient jdbc,
            PipelineRunner pipelineRunner,
            PublishingService publishingService,
            ObjectMapper mapper,
            RevisionService revisionService
    ) {
        this.jdbc = jdbc;
        this.pipelineRunner = pipelineRunner;
        this.publishingService = publishingService;
        this.mapper = mapper;
        this.revisionService = revisionService;
    }

    public record CreateRunRequest(String topicDescription, String contentType) {}

    public record DecisionRequest(String action, String actorId, String notes, String platform) {}

    @PostMapping
    public Map<String, Object> createAndRun(@RequestBody CreateRunRequest req) throws Exception {
        UUID runId = UUID.randomUUID();
        String inputJson = mapper.writeValueAsString(Map.of("topicDescription", req.topicDescription()));

        jdbc.sql("""
            INSERT INTO workflow_runs (
                id, tenant_id, brand_profile_id, brand_profile_version, state, content_type, input_payload
            ) VALUES (
                :id, 'default', :brandId, 1, 'CREATED', :contentType, CAST(:input AS jsonb)
            )
            """)
                .param("id", runId)
                .param("brandId", DEFAULT_BRAND_ID)
                .param("contentType", req.contentType() == null ? "BOTH" : req.contentType())
                .param("input", inputJson)
                .update();

        pipelineRunner.runSequence(
                runId, "default", DEFAULT_BRAND_ID, 1, 1,
                Map.of("topicDescription", req.topicDescription()),
                DEFAULT_STEPS
        );

        return Map.of("runId", runId, "state", RunState.PENDING_APPROVAL);
    }

    @GetMapping("/{runId}")
    public Map<String, Object> getRun(@PathVariable UUID runId) {
        return loadRunSummary(runId);
    }

    @PostMapping("/{runId}/decision")
    public ResponseEntity<?> decide(
            @PathVariable UUID runId,
            @RequestBody DecisionRequest request
    ) {
        int currentRevision = loadActiveRevision(runId);
        recordApprovalEvent(runId, currentRevision, request);

        return switch (request.action()) {
            case "APPROVE" -> {
                pipelineRunner.transitionState(runId, RunState.APPROVED);
                String target = request.platform() == null ? "MOCK_BLOG" : request.platform();
                publishingService.publishNow(runId, target);
                yield ResponseEntity.ok(loadRunSummary(runId));
            }
            case "REQUEST_CHANGES" -> {
                RevisionService.RevisionResult result =
                        revisionService.requestChanges(runId, request.actorId(), request.notes());
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("runId", result.runId());
                body.put("activeRevision", result.activeRevision());
                body.put("state", result.state());
                yield ResponseEntity.ok(body);
            }
            case "REJECT" -> {
                pipelineRunner.transitionState(runId, RunState.REJECTED);
                yield ResponseEntity.ok(loadRunSummary(runId));
            }
            default -> throw new IllegalArgumentException("Unsupported action: " + request.action());
        };
    }

    private int loadActiveRevision(UUID runId) {
        return jdbc.sql("SELECT active_revision FROM workflow_runs WHERE id = :id")
                .param("id", runId)
                .query(Integer.class)
                .single();
    }

    private void recordApprovalEvent(UUID runId, int revision, DecisionRequest request) {
        jdbc.sql("""
            INSERT INTO approval_events (run_id, revision, action, actor_id, notes)
            VALUES (:runId, :revision, :action, :actorId, :notes)
            """)
                .param("runId", runId)
                .param("revision", revision)
                .param("action", request.action())
                .param("actorId", request.actorId())
                .param("notes", request.notes())
                .update();
    }

    private Map<String, Object> loadRunSummary(UUID runId) {
        return jdbc.sql("""
            SELECT id, state, active_revision, updated_at
            FROM workflow_runs
            WHERE id = :id
            """)
                .param("id", runId)
                .query((rs, rowNum) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("runId", rs.getObject("id", UUID.class));
                    row.put("state", rs.getString("state"));
                    row.put("activeRevision", rs.getInt("active_revision"));
                    row.put("updatedAt", rs.getObject("updated_at"));
                    return row;
                })
                .single();
    }
}