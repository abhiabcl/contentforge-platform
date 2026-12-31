package com.av.contentforge.ui;

import com.av.contentforge.config.ContentForgeAiProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class UiRunQueryService {

    private static final List<String> PIPELINE_STEPS = List.of(
            "ResearchAgent", "WriterAgent", "CriticAgent"
    );

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;
    private final int maxRevisions;

    public UiRunQueryService(
            JdbcClient jdbcClient,
            ObjectMapper objectMapper,
            ContentForgeAiProperties aiProperties
    ) {
        this.jdbcClient = jdbcClient;
        this.objectMapper = objectMapper;
        this.maxRevisions = aiProperties.budgets().maxRevisions();
    }

    public record RunSummaryView(
            UUID runId,
            String topicDescription,
            String contentType,
            String state,
            int activeRevision,
            Instant updatedAt
    ) {}

    public record StepStatusView(
            String stepName,
            String status,
            String modelName,
            Integer revision,
            Long latencyMs,
            String correlationId,
            String errorCode
    ) {}

    public record RunStatusView(
            UUID runId,
            String state,
            int activeRevision,
            Instant createdAt,
            Instant updatedAt,
            long elapsedSeconds,
            long secondsSinceHeartbeat,
            boolean isRunning,
            boolean showSlowHint,
            List<StepStatusView> steps
    ) {}

    public record ThreadMessageView(
            String role,        // USER | ASSISTANT | SYSTEM
            String title,
            String meta,
            String bodyMarkdown,
            String socialCopy,
            String footerNote,
            Instant timestamp,
            int sortOrder,
            Map<String, String> platformPosts
    ) {
        public ThreadMessageView {
            platformPosts = platformPosts == null ? Map.of() : Map.copyOf(platformPosts);
        }

        public ThreadMessageView(
                String role,
                String title,
                String meta,
                String bodyMarkdown,
                String socialCopy,
                String footerNote,
                Instant timestamp,
                int sortOrder
        ) {
            this(role, title, meta, bodyMarkdown, socialCopy, footerNote, timestamp, sortOrder, Map.of());
        }
    }

    public record RunThreadView(
            UUID runId,
            String topicDescription,
            String contentType,
            String state,
            int activeRevision,
            int maxRevisions,
            boolean revisionLimitReached,
            boolean ghostPostPublished,
            List<ThreadMessageView> messages
    ) {}

    public List<RunSummaryView> listRecentRuns(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        return jdbcClient.sql("""
                SELECT id,
                       COALESCE(input_payload->>'topicDescription', '(untitled topic)') AS topic_description,
                       COALESCE(input_payload->>'contentType', 'BLOG') AS content_type,
                       state,
                       active_revision,
                       updated_at
                FROM workflow_runs
                ORDER BY updated_at DESC NULLS LAST
                LIMIT :limit
                """)
                .param("limit", safeLimit)
                .query((rs, rowNum) -> new RunSummaryView(
                        rs.getObject("id", UUID.class),
                        rs.getString("topic_description"),
                        rs.getString("content_type"),
                        safeTrim(rs.getString("state")),
                        rs.getInt("active_revision"),
                        toInstantOrEpoch(rs.getTimestamp("updated_at"))
                ))
                .list();
    }

    public Optional<RunStatusView> getRunStatus(UUID runId) {
        var runOpt = jdbcClient.sql("""
                SELECT id, state, active_revision, created_at, updated_at
                FROM workflow_runs
                WHERE id = :runId
                """)
                .param("runId", runId)
                .query((rs, rowNum) -> new Object[] {
                        rs.getObject("id", UUID.class),
                        safeTrim(rs.getString("state")),
                        rs.getInt("active_revision"),
                        toInstantOrEpoch(rs.getTimestamp("created_at")),
                        toInstantOrEpoch(rs.getTimestamp("updated_at"))
                })
                .optional();

        if (runOpt.isEmpty()) {
            return Optional.empty();
        }

        Object[] run = runOpt.get();
        String state = (String) run[1];
        int activeRevision = (int) run[2];
        Instant createdAt = (Instant) run[3];
        Instant updatedAt = (Instant) run[4];

        var executions = jdbcClient.sql("""
                SELECT DISTINCT ON (step_name)
                       step_name, status, model_name, revision::integer AS revision, latency_ms, error_code
                FROM agent_executions
                WHERE run_id = :runId
                  AND revision::integer <= :rev
                ORDER BY step_name, revision::integer DESC, created_at DESC NULLS LAST
                """)
                .param("runId", runId)
                .param("rev", activeRevision)
                .query((rs, rowNum) -> new StepStatusView(
                        rs.getString("step_name"),
                        safeTrim(rs.getString("status")),
                        rs.getString("model_name"),
                        rs.getInt("revision"),
                        (Long) rs.getObject("latency_ms"),
                        null,
                        rs.getString("error_code")
                ))
                .list();

        List<StepStatusView> orderedSteps = PIPELINE_STEPS.stream()
                .map(step -> executions.stream()
                        .filter(e -> step.equals(e.stepName()))
                        .findFirst()
                        .orElseGet(() -> new StepStatusView(
                                step,
                                "RUNNING".equals(state) ? "WAITING" : "PENDING",
                                null,
                                activeRevision,
                                null,
                                null,
                                null
                        )))
                .toList();

        Instant now = Instant.now();
        long elapsedSeconds = Math.max(0, Duration.between(createdAt, now).getSeconds());
        long heartbeatSeconds = Math.max(0, Duration.between(updatedAt, now).getSeconds());
        boolean isRunning = "RUNNING".equals(state) || "CREATED".equals(state);
        boolean showSlowHint = isRunning && heartbeatSeconds >= 60;

        return Optional.of(new RunStatusView(
                runId,
                state,
                activeRevision,
                createdAt,
                updatedAt,
                elapsedSeconds,
                heartbeatSeconds,
                isRunning,
                showSlowHint,
                orderedSteps
        ));
    }

    public Optional<RunThreadView> getRunThread(UUID runId) {
        var runOpt = jdbcClient.sql("""
                SELECT id,
                       COALESCE(input_payload->>'topicDescription', '(untitled topic)') AS topic_description,
                       COALESCE(input_payload->>'contentType', 'BLOG') AS content_type,
                       state,
                       active_revision,
                       COALESCE((input_payload->>'llmMaxRevisions')::int, :defaultMaxRevisions) AS max_revisions,
                       created_at,
                       EXISTS (
                           SELECT 1
                           FROM publish_attempts
                           WHERE publish_attempts.run_id = workflow_runs.id
                             AND publish_attempts.platform = 'GHOST'
                             AND publish_attempts.status = 'PUBLISHED'
                             AND publish_attempts.external_id IS NOT NULL
                       ) AS ghost_post_published
                FROM workflow_runs
                WHERE id = :runId
                """)
                .param("runId", runId)
                .param("defaultMaxRevisions", maxRevisions)
                .query((rs, rowNum) -> new Object[] {
                        rs.getObject("id", UUID.class),
                        rs.getString("topic_description"),
                        rs.getString("content_type"),
                        safeTrim(rs.getString("state")),
                        rs.getInt("active_revision"),
                        rs.getInt("max_revisions"),
                        toInstantOrEpoch(rs.getTimestamp("created_at")),
                        rs.getBoolean("ghost_post_published")
                })
                .optional();

        if (runOpt.isEmpty()) {
            return Optional.empty();
        }

        Object[] run = runOpt.get();
        String topic = (String) run[1];
        String contentType = (String) run[2];
        String state = (String) run[3];
        int activeRevision = (int) run[4];
        int runMaxRevisions = (int) run[5];
        Instant createdAt = (Instant) run[6];
        boolean ghostPostPublished = (boolean) run[7];

        List<ThreadMessageView> messages = new ArrayList<>();
        messages.add(new ThreadMessageView(
                "USER",
                "Topic Request",
                contentType + " · Rev 1",
                topic,
                null,
                null,
                createdAt,
                0
        ));

        var artifacts = jdbcClient.sql("""
                SELECT step_name, revision, source_revision, payload::text AS payload_json, created_at
                FROM workflow_artifacts
                WHERE run_id = :runId
                ORDER BY revision ASC, created_at ASC NULLS LAST
                """)
                .param("runId", runId)
                .query((rs, rowNum) -> new Object[] {
                        rs.getString("step_name"),
                        rs.getInt("revision"),
                        (Integer) rs.getObject("source_revision"),
                        rs.getString("payload_json"),
                        toInstantOrEpoch(rs.getTimestamp("created_at"))
                })
                .list();

        for (Object[] row : artifacts) {
            String step = (String) row[0];
            int rev = (int) row[1];
            Integer srcRev = (Integer) row[2];
            String payloadJson = (String) row[3];
            Instant ts = (Instant) row[4];

            JsonNode node = parseJsonSafe(payloadJson);
            if ("WriterAgent".equals(step)) {
                String title = textOrNull(node, "title");
                String body = textOrNull(node, "bodyMarkdown");
                String social = textOrNull(node, "socialCopy");
                String heading = title != null ? "Draft — " + title : "Draft";
                String meta = "Rev " + rev + (srcRev != null ? " (from Rev " + srcRev + ")" : "");
                messages.add(new ThreadMessageView(
                        "ASSISTANT",
                        heading,
                        meta,
                        body != null ? body : payloadJson,
                        social,
                        "Artifact: WriterAgent",
                        ts,
                        rev * 100 + 10,
                        platformPosts(node)
                ));
            } else if ("CriticAgent".equals(step)) {
                String summary = firstNonBlank(
                        textOrNull(node, "summary"),
                        textOrNull(node, "feedback"),
                        textOrNull(node, "notes"),
                        textOrNull(node, "verdict"),
                        payloadJson
                );
                messages.add(new ThreadMessageView(
                        "ASSISTANT",
                        "Critic Review",
                        "Rev " + rev,
                        summary,
                        null,
                        "Artifact: CriticAgent",
                        ts,
                        rev * 100 + 20
                ));
            }
        }

        var approvals = jdbcClient.sql("""
                SELECT action, actor_id, revision, notes, created_at
                FROM approval_events
                WHERE run_id = :runId
                ORDER BY created_at ASC NULLS LAST
                """)
                .param("runId", runId)
                .query((rs, rowNum) -> {
                    int rev = rs.getInt("revision");
                    String action = safeTrim(rs.getString("action"));
                    String actor = firstNonBlank(safeTrim(rs.getString("actor_id")), "reviewer");
                    String notes = rs.getString("notes");
                    return new ThreadMessageView(
                            "USER",
                            "Reviewer Decision: " + action,
                            "Rev " + rev + " · " + actor,
                            notes != null && !notes.isBlank() ? notes : "(no notes)",
                            null,
                            null,
                            toInstantOrEpoch(rs.getTimestamp("created_at")),
                            20_000 + rev
                    );
                })
                .list();
        messages.addAll(approvals);

        var publishes = jdbcClient.sql("""
                SELECT platform, status, external_id, external_url, attempt_count, last_error, updated_at
                FROM publish_attempts
                WHERE run_id = :runId
                ORDER BY updated_at ASC NULLS LAST
                """)
                .param("runId", runId)
                .query((rs, rowNum) -> {
                    String platform = firstNonBlank(safeTrim(rs.getString("platform")), "UNKNOWN");
                    String externalId = rs.getString("external_id");
                    String externalUrl = rs.getString("external_url");
                    String lastError = rs.getString("last_error");
                    int attemptCount = rs.getInt("attempt_count");
                    String status = safeTrim(rs.getString("status"));

                    String body;
                    if (lastError != null && !lastError.isBlank()) {
                        body = "Latest update error: " + lastError
                                + (externalId != null && !externalId.isBlank()
                                        ? " · Existing external ID: " + externalId
                                        : "");
                    } else if (externalId != null && !externalId.isBlank()) {
                        body = "External ID: " + externalId
                                + (externalUrl != null && !externalUrl.isBlank() ? " · URL: " + externalUrl : "");
                    } else {
                        body = "Status: " + status;
                    }

                    return new ThreadMessageView(
                            "SYSTEM",
                            "Publish Attempt: " + status,
                            platform + " · Attempt #" + attemptCount,
                            body,
                            null,
                            null,
                            toInstantOrEpoch(rs.getTimestamp("updated_at")),
                            30_000 + attemptCount
                    );
                })
                .list();
        messages.addAll(publishes);

        messages.sort(Comparator.comparing(ThreadMessageView::timestamp)
                .thenComparingInt(ThreadMessageView::sortOrder));

        return Optional.of(new RunThreadView(
                runId,
                topic,
                contentType,
                state,
                activeRevision,
                runMaxRevisions,
                runMaxRevisions > 0 && activeRevision >= runMaxRevisions,
                ghostPostPublished,
                messages
        ));
    }

    private static Instant toInstantOrEpoch(Timestamp ts) {
        return ts != null ? ts.toInstant() : Instant.EPOCH;
    }

    private static String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    private JsonNode parseJsonSafe(String json) {
        if (json == null || json.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        String value = node.get(field).asText();
        return value.isBlank() ? null : value;
    }

    private static Map<String, String> platformPosts(JsonNode node) {
        JsonNode posts = node == null ? null : node.get("platformPosts");
        if (posts == null || !posts.isObject()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        posts.fields().forEachRemaining(entry -> {
            if (entry.getValue() != null && !entry.getValue().isNull()) {
                result.put(entry.getKey(), entry.getValue().asText());
            }
        });
        return Map.copyOf(result);
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return "";
    }
}