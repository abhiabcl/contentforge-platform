package com.av.contentforge.web;

import com.av.contentforge.config.LlmConfiguration;
import com.av.contentforge.config.LlmSettingsService;
import com.av.contentforge.config.ContentForgeAiProperties;
import com.av.contentforge.orchestrator.ArtifactStore;
import com.av.contentforge.orchestrator.PipelineRunner;
import com.av.contentforge.orchestrator.RevisionService;
import com.av.contentforge.publishers.PublisherConfigurationService;
import com.av.contentforge.publishers.PublisherConfigurationService.PublisherConfiguration;
import com.av.contentforge.publishers.PublishingService;
import com.av.contentforge.spi.RunState;
import com.av.contentforge.spi.WorkflowContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerMapping;

@RestController
@RequestMapping("/api/runs")
public class WorkflowController {
    private static final Logger log = LoggerFactory.getLogger(WorkflowController.class);
    private static final UUID DEFAULT_BRAND_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final List<String> DEFAULT_STEPS = List.of("ResearchAgent", "WriterAgent", "CriticAgent");
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final ArtifactStore artifactStore;
    private final PipelineRunner pipelineRunner;
    private final PublishingService publishingService;
    private final PublisherConfigurationService publisherConfigurationService;
    private final ObjectMapper mapper;
    private final RevisionService revisionService;
    private final TransactionTemplate txTemplate;
    private final ContentForgeAiProperties aiProperties;
    private final LlmSettingsService llmSettingsService;
    private final Executor workflowTaskExecutor;

    public WorkflowController(
            JdbcClient jdbc,
            ArtifactStore artifactStore,
            PipelineRunner pipelineRunner,
            PublishingService publishingService,
            PublisherConfigurationService publisherConfigurationService,
            ObjectMapper mapper,
            RevisionService revisionService,
            PlatformTransactionManager transactionManager,
            ContentForgeAiProperties aiProperties,
            LlmSettingsService llmSettingsService,
            @Qualifier("workflowTaskExecutor") Executor workflowTaskExecutor
    ) {
        this.jdbc = jdbc;
        this.artifactStore = artifactStore;
        this.pipelineRunner = pipelineRunner;
        this.publishingService = publishingService;
        this.publisherConfigurationService = publisherConfigurationService;
        this.mapper = mapper;
        this.revisionService = revisionService;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.aiProperties = aiProperties;
        this.llmSettingsService = llmSettingsService;
        this.workflowTaskExecutor = workflowTaskExecutor;
    }

    public record CreateRunRequest(
            String topicDescription,
            String contentType,
            List<String> targetPlatforms
    ) {}

    public record DecisionRequest(
            String action,
            String actorId,
            String notes,
            String platform,
            Integer expectedRevision
    ) {}

    private record IdempotencyRecord(String requestHash, int statusCode, Map<String, Object> responseBody) {}

    private record RunSnapshot(RunState state, int activeRevision, int maxRevisions) {}

    private record RunMetadata(
            String tenantId,
            UUID brandProfileId,
            int brandProfileVersion,
            String topicDescription,
            String inputPayloadJson
    ) {}

    private record RevisionClaim(
            UUID runId,
            int previousRevision,
            int nextRevision,
            String tenantId,
            UUID brandProfileId,
            Map<String, Object> inputs,
            WorkflowContext context
    ) {}

    public static class ConflictException extends RuntimeException {
        public ConflictException(String message) {
            super(message);
        }
    }

    public static class BudgetExceededException extends RuntimeException {
        private final String code;
        private final int currentRevision;
        private final int maxRevisions;

        public BudgetExceededException(String code, int currentRevision, int maxRevisions, String message) {
            super(message);
            this.code = code;
            this.currentRevision = currentRevision;
            this.maxRevisions = maxRevisions;
        }

        public String code() { return code; }
        public int currentRevision() { return currentRevision; }
        public int maxRevisions() { return maxRevisions; }
    }

    @PostMapping
    public Map<String, Object> createAndRun(@RequestBody CreateRunRequest req) throws Exception {
        if (req == null || req.topicDescription() == null || req.topicDescription().isBlank()) {
            throw new IllegalArgumentException("Topic description is required.");
        }
        String contentType = req.contentType() == null || req.contentType().isBlank()
                ? "BOTH"
                : req.contentType().trim().toUpperCase(Locale.ROOT);
        if (!List.of("BLOG", "SOCIAL", "BOTH").contains(contentType)) {
            throw new IllegalArgumentException("Content type must be BLOG, SOCIAL, or BOTH.");
        }
        List<PublisherConfiguration> selectedTargets =
                publisherConfigurationService.resolveTargets(req.targetPlatforms());
        List<String> targetPlatforms = selectedTargets.stream()
                .map(PublisherConfiguration::platform)
                .toList();
        Map<String, Object> workflowInputs = new LinkedHashMap<>();
        workflowInputs.put("topicDescription", req.topicDescription().trim());
        workflowInputs.put("contentType", contentType);
        workflowInputs.put("targetPlatforms", targetPlatforms);
        workflowInputs.put("platformProfiles", publisherConfigurationService.generationProfiles(selectedTargets));
        LlmConfiguration activeLlmConfiguration = llmSettingsService.activeConfiguration().orElse(null);
        if (activeLlmConfiguration != null) {
            workflowInputs.put("llmConfigVersion", activeLlmConfiguration.version());
            workflowInputs.put("llmMaxRevisions", activeLlmConfiguration.maxRevisions());
            workflowInputs.put("llmMaxRunCostUsd", activeLlmConfiguration.maxRunCostUsd());
        }

        UUID runId = UUID.randomUUID();
        String inputJson = mapper.writeValueAsString(workflowInputs);
        String targetsJson = mapper.writeValueAsString(targetPlatforms);

        jdbc.sql("""
            INSERT INTO workflow_runs (
                id, tenant_id, brand_profile_id, brand_profile_version, state,
                content_type, target_platforms, input_payload
            ) VALUES (
                :id, 'default', :brandId, 1, 'CREATED', :contentType,
                CAST(:targetPlatforms AS jsonb), CAST(:input AS jsonb)
            )
            """)
                .param("id", runId)
                .param("brandId", DEFAULT_BRAND_ID)
                .param("contentType", contentType)
                .param("targetPlatforms", targetsJson)
                .param("input", inputJson)
                .update();

        pipelineRunner.transitionState(runId, RunState.RUNNING);
        log.info("workflow.run.queued runId={} contentType={} llmConfigVersion={}",
                runId, req.contentType(),
                activeLlmConfiguration == null ? "startup-config" : activeLlmConfiguration.version());
        try {
            workflowTaskExecutor.execute(() -> {
                log.info("workflow.run.worker_started runId={}", runId);
                try {
                    pipelineRunner.runSequence(
                            runId, "default", DEFAULT_BRAND_ID, 1, 1,
                            workflowInputs,
                            DEFAULT_STEPS
                    );
                    log.info("workflow.run.worker_completed runId={}", runId);
                } catch (RuntimeException ex) {
                    log.error("workflow.run.worker_failed runId={} errorType={}",
                            runId, ex.getClass().getSimpleName(), ex);
                    try {
                        pipelineRunner.transitionState(runId, RunState.FAILED_TERMINAL);
                    } catch (RuntimeException stateEx) {
                        log.error("Could not mark failed workflow runId={} as terminal", runId, stateEx);
                    }
                }
            });
        } catch (TaskRejectedException ex) {
            log.error("workflow.run.rejected runId={} reason=executor_capacity_exceeded", runId);
            pipelineRunner.transitionState(runId, RunState.FAILED_TERMINAL);
            throw ex;
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("runId", runId);
        response.put("state", RunState.RUNNING);
        response.put("targetPlatforms", targetPlatforms);
        return response;
    }

    @GetMapping("/{runId}")
    public Map<String, Object> getRun(@PathVariable UUID runId) {
        return loadRunSummary(runId);
    }

    @PostMapping("/{runId}/publish/retry")
    public ResponseEntity<?> retryPublishing(@PathVariable UUID runId) {
        RunState state = loadRunSnapshot(runId).state();
        if (state != RunState.PARTIAL_FAILURE
                && state != RunState.FAILED_PUBLISH
                && state != RunState.PUBLISHING) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Publishing can be retried only for a failed, partial, or expired in-progress publish."));
        }
        Map<String, com.av.contentforge.spi.PublishResult> results =
                publishingService.publishSelectedTargets(runId);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("runId", runId);
        response.put("state", loadRunSnapshot(runId).state().name());
        response.put("platforms", results);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/{runId}/publish/republish")
    public ResponseEntity<?> republishGhostArticle(@PathVariable UUID runId) {
        com.av.contentforge.spi.PublishResult result = publishingService.republishGhostArticle(runId);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("runId", runId);
        response.put("platform", "GHOST");
        response.put("success", result.success());
        response.put("externalId", result.externalId());
        response.put("externalUrl", result.externalUrl());
        response.put("error", result.errorMessage());
        response.put("state", loadRunSnapshot(runId).state().name());
        return ResponseEntity.ok(response);
    }

    @PostMapping("/{runId}/decisions")
    public ResponseEntity<?> recordDecision(
            @PathVariable UUID runId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody Map<String, Object> req,
            Authentication authentication
    ) throws Exception {
        String action = String.valueOf(req.getOrDefault("action", "")).trim().toUpperCase(Locale.ROOT);
        if (action.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Missing action"));
        }

        int expectedRevision = ((Number) req.getOrDefault("expectedRevision", -1)).intValue();
        String actorId = authentication.getName();
        String notes = req.get("notes") == null ? null : String.valueOf(req.get("notes"));
        String platform = req.get("platform") == null ? "MOCK_BLOG" : String.valueOf(req.get("platform"));

        DecisionRequest decisionRequest = new DecisionRequest(action, actorId, notes, platform, expectedRevision);
        String requestHash = hashRequest(decisionRequest);
        String trimmedKey = (idempotencyKey == null || idempotencyKey.isBlank()) ? null : idempotencyKey.trim();

        // Fast-path replay check before locking
        if (trimmedKey != null) {
            var existing = findIdempotencyRecord(runId, trimmedKey);
            if (existing.isPresent()) {
                return responseFromIdempotency(runId, requestHash, existing.get());
            }
        }

        if ("REQUEST_CHANGES".equals(action)) {
            return handleRequestChangesDecoupled(
                    runId, expectedRevision, actorId, notes, decisionRequest, trimmedKey, requestHash
            );
        }

        record DecisionOutcome(ResponseEntity<?> replayOrConflict, Map<String, Object> responseBody) {}

        DecisionOutcome outcome = txTemplate.execute(status -> {
            RunSnapshot snapshot = lockRun(runId);

            if (trimmedKey != null) {
                var existingAfterLock = findIdempotencyRecord(runId, trimmedKey);
                if (existingAfterLock.isPresent()) {
                    return new DecisionOutcome(
                            responseFromIdempotency(runId, requestHash, existingAfterLock.get()),
                            null
                    );
                }
            }

            if (snapshot.state() != RunState.PENDING_APPROVAL || snapshot.activeRevision() != expectedRevision) {
                throw new ConflictException(
                        "Stale revision or invalid state: expectedRev=" + expectedRevision
                                + ", currentRev=" + snapshot.activeRevision()
                                + ", state=" + snapshot.state()
                );
            }

            RunState nextState = switch (action) {
                case "APPROVE" -> {
                    pipelineRunner.transitionState(runId, RunState.APPROVED);
                    yield RunState.APPROVED;
                }
                case "REJECT" -> {
                    pipelineRunner.transitionState(runId, RunState.REJECTED);
                    yield RunState.REJECTED;
                }
                default -> throw new IllegalArgumentException("Unsupported decision action: " + action);
            };

            recordApprovalEvent(runId, snapshot.activeRevision(), action, decisionRequest);

            Map<String, Object> responseBody = new LinkedHashMap<>();
            responseBody.put("runId", runId);
            responseBody.put("action", action);
            responseBody.put("actorId", actorId);
            responseBody.put("notes", notes);
            responseBody.put("platform", "APPROVE".equals(action) ? platform : null);
            responseBody.put("state", nextState.name());

            if (trimmedKey != null) {
                try {
                    insertIdempotencyRecord(runId, trimmedKey, requestHash, 200, responseBody);
                } catch (DataIntegrityViolationException dup) {
                    var winner = findIdempotencyRecord(runId, trimmedKey);
                    if (winner.isPresent()) {
                        return new DecisionOutcome(
                                responseFromIdempotency(runId, requestHash, winner.get()),
                                null
                        );
                    }
                    throw dup;
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to persist idempotency record", e);
                }
            }

            return new DecisionOutcome(null, responseBody);
        });

        if (outcome != null && outcome.replayOrConflict() != null) {
            return outcome.replayOrConflict();
        }

        if (outcome == null || outcome.responseBody() == null) {
            return ResponseEntity.ok(Map.of());
        }
        Map<String, Object> responseBody = outcome.responseBody();
        if ("APPROVE".equals(action)) {
            Map<String, com.av.contentforge.spi.PublishResult> publishResults =
                    publishingService.publishSelectedTargets(runId);
            responseBody.remove("platform");
            responseBody.put("platforms", publishResults);
            responseBody.put("state", loadRunSnapshot(runId).state().name());
            if (trimmedKey != null) {
                updateIdempotencyResponse(runId, trimmedKey, responseBody);
            }
        }
        return ResponseEntity.ok(responseBody);
    }

    private ResponseEntity<?> handleRequestChangesDecoupled(
            UUID runId,
            int expectedRevision,
            String actorId,
            String notes,
            DecisionRequest decisionRequest,
            String trimmedKey,
            String requestHash
    ) {
        Object claimed = txTemplate.execute(status -> {
            if (trimmedKey != null) {
                var existingAfterLock = findIdempotencyRecord(runId, trimmedKey);
                if (existingAfterLock.isPresent()) {
                    return responseFromIdempotency(runId, requestHash, existingAfterLock.get());
                }
            }
            return claimRequestChangesLocked(runId, expectedRevision, actorId, notes, decisionRequest);
        });

        if (claimed instanceof ResponseEntity<?> replayOrConflict) {
            return replayOrConflict;
        }

        RevisionClaim claim = (RevisionClaim) claimed;

        // Executed outside any DB transaction / FOR UPDATE lock so live LLM latency cannot exhaust the pool
        RunState nextState;
        try {
            pipelineRunner.runSequence(
                    runId,
                    claim.nextRevision(),
                    DEFAULT_STEPS,
                    claim.inputs(),
                    claim.context()
            );
            pipelineRunner.transitionState(runId, RunState.PENDING_APPROVAL);
            nextState = loadRunSnapshot(runId).state();
        } catch (RuntimeException pipelineEx) {
            txTemplate.executeWithoutResult(status ->
                    markRevisionFailed(runId, claim.nextRevision(), pipelineEx.getMessage())
            );
            throw pipelineEx;
        }

        Map<String, Object> responseBody = new LinkedHashMap<>();
        responseBody.put("runId", runId);
        responseBody.put("action", "REQUEST_CHANGES");
        responseBody.put("actorId", actorId);
        responseBody.put("notes", notes);
        responseBody.put("platform", null);
        responseBody.put("activeRevision", claim.nextRevision());
        responseBody.put("state", nextState.name());

        if (trimmedKey != null) {
            ResponseEntity<?> replayOrConflict = txTemplate.execute(status -> {
                try {
                    insertIdempotencyRecord(runId, trimmedKey, requestHash, 200, responseBody);
                    return null;
                } catch (DataIntegrityViolationException dup) {
                    return findIdempotencyRecord(runId, trimmedKey)
                            .map(rec -> responseFromIdempotency(runId, requestHash, rec))
                            .orElseThrow(() -> dup);
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to persist idempotency record", e);
                }
            });
            if (replayOrConflict != null) {
                return replayOrConflict;
            }
        }

        return ResponseEntity.ok(responseBody);
    }

    private RevisionClaim claimRequestChangesLocked(
            UUID runId,
            int expectedRevision,
            String actorId,
            String notes,
            DecisionRequest decisionRequest
    ) {
        RunSnapshot snapshot = lockRun(runId);

        if (snapshot.state() != RunState.PENDING_APPROVAL || snapshot.activeRevision() != expectedRevision) {
            throw new ConflictException(
                    "Stale revision or invalid state: expectedRev=" + expectedRevision
                            + ", currentRev=" + snapshot.activeRevision()
                            + ", state=" + snapshot.state()
            );
        }

        int maxRevisions = snapshot.maxRevisions();
        if (maxRevisions > 0 && snapshot.activeRevision() >= maxRevisions) {
            throw new BudgetExceededException(
                    "MAX_REVISIONS_EXCEEDED",
                    snapshot.activeRevision(),
                    maxRevisions,
                    "Revision limit reached (" + snapshot.activeRevision() + "/" + maxRevisions
                            + "). Approve or reject the current revision."
            );
        }

        int nextRevision = snapshot.activeRevision() + 1;

        jdbc.sql("""
                UPDATE workflow_runs
                SET active_revision = :nextRevision, updated_at = NOW()
                WHERE id = :id
                """)
                .param("nextRevision", nextRevision)
                .param("id", runId)
                .update();

        pipelineRunner.transitionState(runId, RunState.RUNNING);
        recordApprovalEvent(runId, snapshot.activeRevision(), "REQUEST_CHANGES", decisionRequest);

        var runMeta = jdbc.sql("""
                SELECT tenant_id, brand_profile_id, brand_profile_version,
                       input_payload->>'topicDescription' AS topic_description,
                       input_payload::text AS input_payload_json
                FROM workflow_runs
                WHERE id = :id
                """)
                .param("id", runId)
                .query((rs, rowNum) -> new RunMetadata(
                        rs.getString("tenant_id"),
                        rs.getObject("brand_profile_id", UUID.class),
                        rs.getInt("brand_profile_version"),
                        rs.getString("topic_description"),
                        rs.getString("input_payload_json")
                ))
                .optional()
                .orElseThrow(() -> new IllegalStateException("Run metadata not found for " + runId));

        Map<String, Object> inputs = readInputPayload(runMeta.inputPayloadJson());
        String topicDescription = runMeta.topicDescription();
        inputs.put("topicDescription",
                topicDescription == null || topicDescription.isBlank() ? "Untitled Topic" : topicDescription);
        if (!(inputs.get("targetPlatforms") instanceof List<?>)) {
            inputs.put("targetPlatforms", List.of("MOCK_BLOG"));
        }
        if (!(inputs.get("platformProfiles") instanceof List<?>)) {
            List<PublisherConfiguration> defaultTargets =
                    publisherConfigurationService.resolveTargets(List.of("MOCK_BLOG"));
            inputs.put("platformProfiles", publisherConfigurationService.generationProfiles(defaultTargets));
        }
        inputs.put("revision", nextRevision);
        inputs.put("previousRevision", snapshot.activeRevision());
        inputs.put("reviewerNotes", notes == null ? "" : notes);
        inputs.put("revisionNotes", notes == null ? "" : notes);
        inputs.put("requestedBy", actorId);

        Map<String, Object> priorArtifacts = artifactStore.loadPriorArtifacts(runId, snapshot.activeRevision());
        inputs.put("previousCriticFeedback", priorArtifacts.getOrDefault("CriticAgent", Map.of()));

        WorkflowContext context = new WorkflowContext(
                runId,
                runMeta.tenantId(),
                runMeta.brandProfileId(),
                runMeta.brandProfileVersion(),
                nextRevision,
                inputs,
                priorArtifacts
        );

        return new RevisionClaim(
                runId,
                snapshot.activeRevision(),
                nextRevision,
                runMeta.tenantId(),
                runMeta.brandProfileId(),
                inputs,
                context
        );
    }

    private void markRevisionFailed(UUID runId, int revision, String errorMessage) {
        jdbc.sql("""
                UPDATE workflow_runs
                SET state = 'FAILED_TERMINAL',
                    row_version = row_version + 1,
                    updated_at = NOW()
                WHERE id = :id AND active_revision = :revision
                """)
                .param("id", runId)
                .param("revision", revision)
                .update();
    }

    @ExceptionHandler(BudgetExceededException.class)
    public ResponseEntity<?> handleBudgetExceeded(BudgetExceededException ex, HttpServletRequest request) {
        UUID runId = extractRunId(request);
        RunSnapshot latest = runId != null ? loadRunSnapshotOrNull(runId) : null;

        if (isUiRequest(request) && runId != null) {
            int activeRev = latest != null ? latest.activeRevision() : ex.currentRevision();
            String state = latest != null ? latest.state().name() : RunState.PENDING_APPROVAL.name();
            String html = """
                <div class='rounded-lg bg-amber-50 border border-amber-300 px-3 py-2 text-xs text-amber-900 flex items-center justify-between gap-3'
                     data-active-revision='%d'
                     data-state='%s'>
                  <div>
                    <strong>Revision cap reached:</strong> %s
                  </div>
                </div>
                """.formatted(activeRev, escapeHtml(state), escapeHtml(ex.getMessage()));

            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .header("HX-Retarget", "#decision-feedback")
                    .header("HX-Reswap", "innerHTML")
                    .contentType(MediaType.TEXT_HTML)
                    .body(html);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ex.code());
        body.put("message", ex.getMessage());
        body.put("currentRevision", ex.currentRevision());
        body.put("maxRevisions", ex.maxRevisions());
        if (runId != null) {
            body.put("runId", runId.toString());
        }
        if (latest != null) {
            body.put("state", latest.state().name());
        }
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    @ExceptionHandler(ConflictException.class)
    public ResponseEntity<?> handleConflict(ConflictException ex, HttpServletRequest request) {
        UUID runId = extractRunId(request);
        if (isUiRequest(request) && runId != null) {
            return conflictHtmlResponse(runId, ex.getMessage(), null, null);
        }
        RunSnapshot latest = runId != null ? loadRunSnapshotOrNull(runId) : null;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "Conflict");
        body.put("message", ex.getMessage());
        if (latest != null) {
            body.put("state", latest.state().name());
            body.put("activeRevision", latest.activeRevision());
        }
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<?> handleIllegalState(IllegalStateException ex, HttpServletRequest request) {
        String msg = ex.getMessage();
        boolean isStateConflict = msg != null && (
                msg.startsWith("Invalid transition:")
                        || msg.startsWith("Run not publishable in state:")
        );
        if (isStateConflict) {
            UUID runId = extractRunId(request);
            if (isUiRequest(request) && runId != null) {
                return conflictHtmlResponse(runId, msg, null, null);
            }
            RunSnapshot latest = runId != null ? loadRunSnapshotOrNull(runId) : null;
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "STATE_CONFLICT");
            body.put("message", msg);
            if (latest != null) {
                body.put("state", latest.state().name());
                body.put("activeRevision", latest.activeRevision());
            }
            return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
        }
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "INTERNAL_ERROR", "message", msg != null ? msg : "Internal server error"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> handleInvalidRequest(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(Map.of(
                "error", "INVALID_REQUEST",
                "message", ex.getMessage() == null ? "Invalid request." : ex.getMessage()
        ));
    }

    private Map<String, Object> readInputPayload(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return mapper.readValue(json, MAP_TYPE);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to parse stored workflow input payload", ex);
        }
    }

    private RunSnapshot loadRunSnapshot(UUID runId) {
        return jdbc.sql("""
            SELECT state, active_revision,
                   COALESCE((input_payload->>'llmMaxRevisions')::int, :defaultMaxRevisions) AS max_revisions
            FROM workflow_runs
            WHERE id = :id
            """)
                .param("id", runId)
                .param("defaultMaxRevisions", aiProperties.budgets().maxRevisions())
                .query((rs, rowNum) -> new RunSnapshot(
                        RunState.fromPersisted(rs.getString("state")),
                        rs.getInt("active_revision"),
                        rs.getInt("max_revisions")
                ))
                .single();
    }

    private RunSnapshot loadRunSnapshotOrNull(UUID runId) {
        return jdbc.sql("""
            SELECT state, active_revision,
                   COALESCE((input_payload->>'llmMaxRevisions')::int, :defaultMaxRevisions) AS max_revisions
            FROM workflow_runs
            WHERE id = :id
            """)
                .param("id", runId)
                .param("defaultMaxRevisions", aiProperties.budgets().maxRevisions())
                .query((rs, rowNum) -> new RunSnapshot(
                        RunState.fromPersisted(rs.getString("state")),
                        rs.getInt("active_revision"),
                        rs.getInt("max_revisions")
                ))
                .optional()
                .orElse(null);
    }

    private Optional<IdempotencyRecord> findIdempotencyRecord(UUID runId, String key) {
        return jdbc.sql("""
            SELECT request_hash, status_code, response_json::text AS response_json
            FROM decision_idempotency
            WHERE run_id = :runId AND idempotency_key = :key
            """)
                .param("runId", runId)
                .param("key", key)
                .query((rs, rowNum) -> {
                    String rawJson = rs.getString("response_json");
                    if (rawJson == null) {
                        throw new IllegalStateException("Idempotency response_json is null for key " + key);
                    }
                    try {
                        Map<String, Object> body = mapper.readValue(rawJson, MAP_TYPE);
                        return new IdempotencyRecord(
                                rs.getString("request_hash"),
                                rs.getInt("status_code"),
                                body
                        );
                    } catch (Exception e) {
                        throw new IllegalStateException("Failed to deserialize idempotency response", e);
                    }
                })
                .optional();
    }

    private void insertIdempotencyRecord(
            UUID runId,
            String key,
            String requestHash,
            int statusCode,
            Map<String, Object> responseBody
    ) throws Exception {
        String json = mapper.writeValueAsString(responseBody);
        jdbc.sql("""
            INSERT INTO decision_idempotency (run_id, idempotency_key, request_hash, status_code, response_json)
            VALUES (:runId, :key, :hash, :status, CAST(:json AS jsonb))
            """)
                .param("runId", runId)
                .param("key", key)
                .param("hash", requestHash)
                .param("status", statusCode)
                .param("json", json)
                .update();
    }

    private void updateIdempotencyResponse(
            UUID runId,
            String key,
            Map<String, Object> responseBody
    ) throws Exception {
        String json = mapper.writeValueAsString(responseBody);
        txTemplate.executeWithoutResult(status -> jdbc.sql("""
                UPDATE decision_idempotency
                SET response_json = CAST(:json AS jsonb)
                WHERE run_id = :runId AND idempotency_key = :key
                """)
                .param("json", json)
                .param("runId", runId)
                .param("key", key)
                .update());
    }

    private String hashRequest(DecisionRequest req) throws Exception {
        String canonical = String.join("|",
                nullToEmpty(req.action()).trim().toUpperCase(Locale.ROOT),
                nullToEmpty(req.actorId()),
                nullToEmpty(req.notes()),
                nullToEmpty(req.platform()),
                req.expectedRevision() == null ? "" : req.expectedRevision().toString()
        );
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hashed = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(hashed);
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private void recordApprovalEvent(UUID runId, int revision, String action, DecisionRequest request) {
        jdbc.sql("""
            INSERT INTO approval_events (run_id, revision, action, actor_id, notes)
            VALUES (:runId, :revision, :action, :actorId, :notes)
            """)
                .param("runId", runId)
                .param("revision", revision)
                .param("action", action)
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
                    row.put("updatedAt", formatInstant(rs.getObject("updated_at")));
                    return row;
                })
                .single();
    }

    private static String formatInstant(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Instant instant) {
            return instant.toString();
        }
        if (raw instanceof OffsetDateTime odt) {
            return odt.toInstant().toString();
        }
        if (raw instanceof Timestamp ts) {
            return ts.toInstant().toString();
        }
        return raw.toString();
    }

    private ResponseEntity<String> conflictHtmlResponse(
            UUID runId,
            String message,
            Integer fallbackRevision,
            String fallbackState
    ) {
        RunSnapshot latest = loadRunSnapshotOrNull(runId);

        int activeRevision = latest != null
                ? latest.activeRevision()
                : (fallbackRevision != null ? fallbackRevision : -1);
        String state = latest != null
                ? latest.state().name()
                : (fallbackState != null ? fallbackState : "UNKNOWN");

        String safeMessage = escapeHtml(message != null ? message : "Conflict detected.");
        String safeState = escapeHtml(state);

        String html = """
            <div class='rounded-lg bg-amber-50 border border-amber-300 px-3 py-2 text-xs text-amber-900 flex items-center justify-between gap-3'
                 data-active-revision='%d'
                 data-state='%s'>
              <div>
                <strong>Revision conflict (409):</strong> %s
                <span>(Latest: rev %d, %s)</span>
              </div>
              <button type='button'
                      id='reload-latest-revision-btn'
                      class='shrink-0 rounded bg-amber-900 px-2.5 py-1 text-white font-medium hover:bg-amber-800'>
                Reload latest
              </button>
            </div>
            """.formatted(activeRevision, safeState, safeMessage, activeRevision, safeState);

        return ResponseEntity.status(HttpStatus.CONFLICT)
                .header("HX-Retarget", "#decision-feedback")
                .header("HX-Reswap", "innerHTML")
                .contentType(MediaType.TEXT_HTML)
                .body(html);
    }

    private static String escapeHtml(String value) {
        if (value == null) return "";
        return value
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private UUID extractRunId(HttpServletRequest request) {
        Object attr = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (attr instanceof Map<?, ?> uriVars) {
            Object rawId = uriVars.get("runId");
            if (rawId != null) {
                try {
                    return UUID.fromString(rawId.toString());
                } catch (IllegalArgumentException ignored) {
                    // Fall through to URI parse
                }
            }
        }

        String uri = request.getRequestURI();
        if (uri != null) {
            String[] parts = uri.split("/");
            for (int i = 0; i < parts.length - 1; i++) {
                if ("runs".equals(parts[i])) {
                    try {
                        return UUID.fromString(parts[i + 1]);
                    } catch (IllegalArgumentException ignored) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private boolean isUiRequest(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri != null && uri.startsWith("/ui/")) {
            return true;
        }
        return "true".equalsIgnoreCase(request.getHeader("HX-Request"));
    }

    private void attachDecisionRecordedTrigger(
            HttpHeaders headers,
            RunSnapshot latest,
            String action
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("state", latest.state().name());
        payload.put("activeRevision", latest.activeRevision());
        payload.put("action", action);

        Map<String, Object> trigger = Map.of("decisionRecorded", payload);
        try {
            headers.set("HX-Trigger", mapper.writeValueAsString(trigger));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize HX-Trigger header", ex);
        }
    }

    private RunSnapshot lockRun(UUID runId) {
        return jdbc.sql("""
            SELECT state, active_revision,
                   COALESCE((input_payload->>'llmMaxRevisions')::int, :defaultMaxRevisions) AS max_revisions
            FROM workflow_runs
            WHERE id = :id
            FOR UPDATE
            """)
                .param("id", runId)
                .param("defaultMaxRevisions", aiProperties.budgets().maxRevisions())
                .query((rs, rowNum) -> new RunSnapshot(
                        RunState.fromPersisted(rs.getString("state")),
                        rs.getInt("active_revision"),
                        rs.getInt("max_revisions")
                ))
                .single();
    }

    private ResponseEntity<?> responseFromIdempotency(
            UUID runId,
            String requestHash,
            IdempotencyRecord record
    ) {
        if (!record.requestHash().equals(requestHash)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of(
                            "error", "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD",
                            "runId", runId.toString()
                    ));
        }
        return ResponseEntity.status(record.statusCode()).body(record.responseBody());
    }
}