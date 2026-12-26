package com.av.contentforge.web;

import com.av.contentforge.orchestrator.PipelineRunner;
import com.av.contentforge.publishers.PublishingService;
import com.av.contentforge.spi.RunState;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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

    public WorkflowController(
            JdbcClient jdbc,
            PipelineRunner pipelineRunner,
            PublishingService publishingService,
            ObjectMapper mapper
    ) {
        this.jdbc = jdbc;
        this.pipelineRunner = pipelineRunner;
        this.publishingService = publishingService;
        this.mapper = mapper;
    }

    public record CreateRunRequest(String topicDescription, String contentType) {}
    public record ApprovalRequest(String action, String actorId, String notes, String platform) {}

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
        return jdbc.sql("SELECT id, state, active_revision, updated_at FROM workflow_runs WHERE id = :id")
                .param("id", runId)
                .query()
                .singleRow();
    }

    @PostMapping("/{runId}/decision")
    public Map<String, Object> decide(@PathVariable UUID runId, @RequestBody ApprovalRequest req) {
        jdbc.sql("""
            INSERT INTO approval_events (run_id, revision, action, actor_id, notes)
            VALUES (:runId, 1, :action, :actorId, :notes)
            """)
                .param("runId", runId)
                .param("action", req.action())
                .param("actorId", req.actorId())
                .param("notes", req.notes())
                .update();

        switch (req.action()) {
            case "APPROVE" -> {
                pipelineRunner.transitionState(runId, RunState.APPROVED);
                String target = req.platform() == null ? "MOCK_BLOG" : req.platform();
                publishingService.publishNow(runId, target);
            }
            case "REJECT" -> pipelineRunner.transitionState(runId, RunState.REJECTED);
            default -> throw new IllegalArgumentException("Unsupported action in v1 slice: " + req.action());
        }

        return getRun(runId);
    }
}