package com.av.contentforge.web;

import com.av.contentforge.orchestrator.PipelineRunner;
import com.av.contentforge.orchestrator.RevisionService;
import com.av.contentforge.publishers.PublishingService;
import com.av.contentforge.spi.RunState;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/runs")
public class WorkflowController {
    private static final UUID DEFAULT_BRAND_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final List<String> DEFAULT_STEPS = List.of("ResearchAgent", "WriterAgent", "CriticAgent");
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};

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

    public record DecisionRequest(
            String action,
            String actorId,
            String notes,
            String platform,
            Integer expectedRevision
    ) {}

    private record IdempotencyRecord(String requestHash, int statusCode, Map<String, Object> responseBody) {}

    public static class ConflictException extends RuntimeException {
        public ConflictException(String message) {
            super(message);
        }
    }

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
    @Transactional
    public ResponseEntity<?> decide(
            @PathVariable UUID runId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody DecisionRequest request
    ) throws Exception {
        String normalizedKey = (idempotencyKey == null || idempotencyKey.isBlank())
                ? null
                : idempotencyKey.trim();
        String requestHash = normalizedKey == null ? null : hashRequest(request);

        // Lock the run before checking/writing idempotency so concurrent bursts serialize cleanly.
        RunSnapshot snap = lockRun(runId);

        if (normalizedKey != null) {
            Optional<IdempotencyRecord> existing = findIdempotencyRecord(runId, normalizedKey);
            if (existing.isPresent()) {
                return responseFromIdempotency(runId, requestHash, existing.get());
            }
        }

        Map<String, Object> result = executeDecisionLocked(runId, snap, request);
        int statusCode = HttpStatus.OK.value();

        if (normalizedKey != null) {
            try {
                insertIdempotencyRecord(runId, normalizedKey, requestHash, statusCode, result);
            } catch (DataIntegrityViolationException race) {
                IdempotencyRecord winner = findIdempotencyRecord(runId, normalizedKey)
                        .orElseThrow(() -> race);
                return responseFromIdempotency(runId, requestHash, winner);
            }
        }

        return ResponseEntity.status(statusCode).body(result);
    }

    private ResponseEntity<?> responseFromIdempotency(
            UUID runId,
            String requestHash,
            IdempotencyRecord rec
    ) {
        if (!rec.requestHash().equals(requestHash)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of(
                            "error", "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD",
                            "runId", runId.toString()
                    ));
        }
        return ResponseEntity.status(rec.statusCode()).body(rec.responseBody());
    }

    private Map<String, Object> executeDecisionLocked(
            UUID runId,
            RunSnapshot snap,
            DecisionRequest request
    ) {
        String action = request.action() == null
                ? ""
                : request.action().trim().toUpperCase(Locale.ROOT);
        if (action.isBlank()) {
            throw new IllegalArgumentException("Unsupported action: " + request.action());
        }

        if (request.expectedRevision() != null && !request.expectedRevision().equals(snap.activeRevision())) {
            throw new ConflictException(
                    "Stale expectedRevision: expected " + request.expectedRevision()
                            + ", current " + snap.activeRevision()
            );
        }

        boolean isTerminal = snap.state() == RunState.APPROVED
                || snap.state() == RunState.PUBLISHED
                || snap.state() == RunState.REJECTED;

        if ("REQUEST_CHANGES".equals(action) && isTerminal) {
            throw new ConflictException("Cannot REQUEST_CHANGES in terminal state " + snap.state());
        }

        if (("APPROVE".equals(action) || "REJECT".equals(action)) && isTerminal) {
            throw new ConflictException("Cannot " + action + " in terminal state " + snap.state());
        }

        recordApprovalEvent(runId, snap.activeRevision(), action, request);

        return switch (action) {
            case "APPROVE" -> {
                pipelineRunner.transitionState(runId, RunState.APPROVED);
                String target = request.platform() == null ? "MOCK_BLOG" : request.platform();
                publishingService.publishNow(runId, target);
                yield loadRunSummary(runId);
            }
            case "REQUEST_CHANGES" -> {
                RevisionService.RevisionResult result =
                        revisionService.requestChanges(runId, request.actorId(), request.notes());
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("runId", result.runId());
                body.put("activeRevision", result.activeRevision());
                body.put("state", result.state().toString());
                yield body;
            }
            case "REJECT" -> {
                pipelineRunner.transitionState(runId, RunState.REJECTED);
                yield loadRunSummary(runId);
            }
            default -> throw new IllegalArgumentException("Unsupported action: " + request.action());
        };
    }

    @ExceptionHandler(ConflictException.class)
    public ResponseEntity<?> handleConflict(ConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("error", "CONFLICT", "message", ex.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<?> handleIllegalState(IllegalStateException ex) {
        if (ex.getMessage() != null && ex.getMessage().startsWith("Invalid transition:")) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "STATE_CONFLICT", "message", ex.getMessage()));
        }
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "INTERNAL_ERROR", "message", ex.getMessage()));
    }

    private record RunSnapshot(RunState state, int activeRevision) {}

    private RunSnapshot lockRun(UUID runId) {
        return jdbc.sql("""
            SELECT state, active_revision
            FROM workflow_runs
            WHERE id = :id
            FOR UPDATE
            """)
                .param("id", runId)
                .query((rs, rowNum) -> new RunSnapshot(
                        RunState.valueOf(rs.getString("state")),
                        rs.getInt("active_revision")
                ))
                .single();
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
}