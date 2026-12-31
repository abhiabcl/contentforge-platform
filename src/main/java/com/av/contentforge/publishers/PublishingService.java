package com.av.contentforge.publishers;

import com.av.contentforge.orchestrator.ArtifactStore;
import com.av.contentforge.orchestrator.PipelineRunner;
import com.av.contentforge.spi.PublishRequest;
import com.av.contentforge.spi.PublishResult;
import com.av.contentforge.spi.PublisherAdapter;
import com.av.contentforge.spi.RunState;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;

@Service
public class PublishingService {
    private static final Logger log = LoggerFactory.getLogger(PublishingService.class);
    private static final Duration PUBLISH_LEASE = Duration.ofMinutes(2);
    private static final TypeReference<List<String>> PLATFORM_LIST_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final ArtifactStore artifactStore;
    private final PipelineRunner pipelineRunner;
    private final List<PublisherAdapter> adapters;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final Executor publisherExecutor;

    public PublishingService(
            JdbcClient jdbc,
            ArtifactStore artifactStore,
            PipelineRunner pipelineRunner,
            List<PublisherAdapter> adapters,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager,
            @Qualifier("publisherTaskExecutor") Executor publisherExecutor
    ) {
        this.jdbc = jdbc;
        this.artifactStore = artifactStore;
        this.pipelineRunner = pipelineRunner;
        this.adapters = adapters;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.publisherExecutor = publisherExecutor;
    }

    public Map<String, PublishResult> publishSelectedTargets(UUID runId) {
        PublishWork work = transactionTemplate.execute(status -> preparePublish(runId));
        if (work == null) {
            throw new IllegalStateException("Could not prepare publishing for run " + runId);
        }

        Map<String, CompletableFuture<PublishResult>> pending = new LinkedHashMap<>();
        for (String platform : work.platforms()) {
            pending.put(platform, CompletableFuture.supplyAsync(
                    () -> publishTarget(runId, platform, work),
                    publisherExecutor
            ));
        }
        CompletableFuture.allOf(pending.values().toArray(CompletableFuture[]::new)).join();

        Map<String, PublishResult> results = new LinkedHashMap<>();
        pending.forEach((platform, future) -> {
            PublishResult result = future.join();
            if (result != null) {
                results.put(platform, result);
            }
        });

        transactionTemplate.executeWithoutResult(status -> finalizeRunState(runId));
        return Map.copyOf(results);
    }

    public PublishResult republishGhostArticle(UUID runId) {
        GhostRepublishWork work = transactionTemplate.execute(status -> prepareGhostRepublish(runId));
        if (work == null) {
            throw new IllegalStateException("Could not prepare Ghost republishing for run " + runId);
        }

        RepublishablePublisherAdapter adapter = adapters.stream()
                .filter(RepublishablePublisherAdapter.class::isInstance)
                .map(RepublishablePublisherAdapter.class::cast)
                .filter(candidate -> candidate.platform().equalsIgnoreCase("GHOST"))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No republish-capable Ghost adapter is installed."));

        PublishResult result;
        try {
            result = adapter.republish(work.request(), work.externalId());
        } catch (RestClientException | IllegalArgumentException | IllegalStateException ex) {
            result = new PublishResult(false, work.externalId(), work.externalUrl(), safeErrorMessage(ex));
        }

        PublishResult finalResult = result;
        transactionTemplate.executeWithoutResult(status -> {
            int updated = jdbc.sql("""
                    UPDATE publish_attempts
                    SET external_url = COALESCE(CAST(:externalUrl AS TEXT), external_url),
                        last_error = :error,
                        attempt_count = attempt_count + 1,
                        updated_at = now()
                    WHERE run_id = :runId
                      AND platform = 'GHOST'
                      AND status = 'PUBLISHED'
                      AND external_id = :externalId
                    """)
                    .param("externalUrl", finalResult.externalUrl())
                    .param("error", finalResult.success() ? null : finalResult.errorMessage())
                    .param("runId", runId)
                    .param("externalId", work.externalId())
                    .update();
            if (updated != 1) {
                throw new IllegalStateException("Published Ghost post changed while its content was being updated.");
            }
        });
        log.info("publisher.republish.completed platform=GHOST runId={} success={} externalId={}",
                runId, result.success(), work.externalId());
        return result;
    }

    private PublishResult publishTarget(UUID runId, String platform, PublishWork work) {
        PublisherAdapter adapter = adapters.stream()
                .filter(candidate -> candidate.platform().equalsIgnoreCase(platform))
                .findFirst()
                .orElse(null);
        String adapterPlatform = adapter == null ? platform : adapter.platform();
        String idempotencyKey = work.idempotencyKey(adapterPlatform);
        AttemptClaim claim = transactionTemplate.execute(status ->
                claimAttempt(runId, adapterPlatform, idempotencyKey));
        if (claim == null || !claim.claimed()) {
            return claim != null && "PUBLISHED".equals(claim.status())
                    ? new PublishResult(true, claim.externalId(), claim.externalUrl(), null)
                    : null;
        }

        PublishResult result;
        if (adapter == null) {
            result = new PublishResult(
                    false, null, null, "No publishing adapter is installed for " + platform + ".");
        } else {
            try {
                Map<String, Object> draft = work.draft();
                String platformContent = contentForPlatform(platform, draft);
                if (platformContent == null || platformContent.isBlank()) {
                    throw new IllegalStateException("No generated draft is available for platform " + platform + ".");
                }
                result = adapter.publish(new PublishRequest(
                        runId,
                        adapter.platform(),
                        idempotencyKey,
                        stringValue(draft.get("title")),
                        platformContent
                ));
            } catch (RestClientException | IllegalArgumentException | IllegalStateException ex) {
                log.warn("publisher.publish.failed platform={} runId={} error={}",
                        platform, runId, ex.getClass().getSimpleName());
                result = new PublishResult(false, null, null, safeErrorMessage(ex));
            }
        }

        recordResult(runId, adapterPlatform, idempotencyKey, result);
        return result;
    }

    private PublishWork preparePublish(UUID runId) {
        Map<String, Object> run = jdbc.sql("""
                SELECT state, active_revision, target_platforms::text AS target_platforms
                FROM workflow_runs
                WHERE id = :id
                FOR UPDATE
                """)
                .param("id", runId)
                .query((rs, rowNum) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("state", rs.getString("state"));
                    row.put("active_revision", rs.getInt("active_revision"));
                    row.put("target_platforms", rs.getString("target_platforms"));
                    return row;
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));

        RunState state = RunState.fromPersisted((String) run.get("state"));
        if (state != RunState.APPROVED
                && state != RunState.SCHEDULED
                && state != RunState.PARTIAL_FAILURE
                && state != RunState.FAILED_PUBLISH
                && state != RunState.PUBLISHING) {
            throw new IllegalStateException("Run not publishable in state: " + state);
        }

        List<String> platforms = readPlatforms((String) run.get("target_platforms"));
        if (platforms.isEmpty()) {
            throw new IllegalStateException("Run has no selected publishing destinations: " + runId);
        }
        if (state != RunState.PUBLISHING) {
            pipelineRunner.transitionState(runId, RunState.PUBLISHING);
        }

        int revision = ((Number) run.get("active_revision")).intValue();
        Map<String, Object> prior = artifactStore.loadPriorArtifacts(runId, revision);
        Object rawDraft = prior.get("WriterAgent");
        if (!(rawDraft instanceof Map<?, ?> rawMap)) {
            throw new IllegalStateException("WriterAgent draft is missing for run " + runId + ".");
        }
        Map<String, Object> draft = new LinkedHashMap<>();
        rawMap.forEach((key, value) -> {
            if (key instanceof String stringKey) {
                draft.put(stringKey, value);
            }
        });
        return new PublishWork(runId, List.copyOf(platforms), draft);
    }

    private GhostRepublishWork prepareGhostRepublish(UUID runId) {
        Map<String, Object> run = jdbc.sql("""
                SELECT state, active_revision
                FROM workflow_runs
                WHERE id = :id
                """)
                .param("id", runId)
                .query((rs, rowNum) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("state", rs.getString("state"));
                    row.put("active_revision", rs.getInt("active_revision"));
                    return row;
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));
        RunState state = RunState.fromPersisted((String) run.get("state"));
        if (state != RunState.PUBLISHED && state != RunState.PARTIAL_FAILURE) {
            throw new IllegalStateException("Ghost content can be updated only for a published run.");
        }

        GhostPublication publication = jdbc.sql("""
                SELECT external_id, external_url
                FROM publish_attempts
                WHERE run_id = :runId
                  AND platform = 'GHOST'
                  AND status = 'PUBLISHED'
                  AND external_id IS NOT NULL
                """)
                .param("runId", runId)
                .query((rs, rowNum) -> new GhostPublication(
                        rs.getString("external_id"),
                        rs.getString("external_url")
                ))
                .optional()
                .orElseThrow(() -> new IllegalStateException("This run has no successfully published Ghost post to update."));

        int revision = ((Number) run.get("active_revision")).intValue();
        Object rawDraft = artifactStore.loadPriorArtifacts(runId, revision).get("WriterAgent");
        if (!(rawDraft instanceof Map<?, ?> draft)) {
            throw new IllegalStateException("WriterAgent draft is missing for run " + runId + ".");
        }
        String article = stringValue(draft.get("bodyMarkdown"));
        if (article == null || article.isBlank()) {
            throw new IllegalStateException("The saved WriterAgent article is empty for run " + runId + ".");
        }
        PublishRequest request = new PublishRequest(
                runId,
                "GHOST",
                runId + ":GHOST",
                stringValue(draft.get("title")),
                article
        );
        return new GhostRepublishWork(request, publication.externalId(), publication.externalUrl());
    }

    private AttemptClaim claimAttempt(UUID runId, String platform, String idempotencyKey) {
        jdbc.sql("""
                INSERT INTO publish_attempts (run_id, platform, idempotency_key, status, attempt_count)
                VALUES (:runId, :platform, :key, 'PENDING', 0)
                ON CONFLICT (idempotency_key) DO NOTHING
                """)
                .param("runId", runId)
                .param("platform", platform)
                .param("key", idempotencyKey)
                .update();

        Map<String, Object> attempt = jdbc.sql("""
                SELECT status, external_id, external_url, (lease_expires_at > now()) AS lease_active
                FROM publish_attempts
                WHERE idempotency_key = :key
                FOR UPDATE
                """)
                .param("key", idempotencyKey)
                .query()
                .singleRow();
        String currentStatus = (String) attempt.get("status");
        if ("PUBLISHED".equals(currentStatus)) {
            return new AttemptClaim(false, currentStatus,
                    stringValue(attempt.get("external_id")),
                    stringValue(attempt.get("external_url")));
        }
        if ("LEASED".equals(currentStatus) && Boolean.TRUE.equals(attempt.get("lease_active"))) {
            return new AttemptClaim(false, currentStatus, null, null);
        }

        jdbc.sql("""
                UPDATE publish_attempts
                SET status = 'LEASED',
                    attempt_count = attempt_count + 1,
                    lease_expires_at = now() + (:leaseSeconds * INTERVAL '1 second'),
                    updated_at = now(),
                    last_error = NULL
                WHERE idempotency_key = :key
                """)
                .param("leaseSeconds", PUBLISH_LEASE.toSeconds())
                .param("key", idempotencyKey)
                .update();
        return new AttemptClaim(true, "LEASED", null, null);
    }

    private void recordResult(
            UUID runId,
            String platform,
            String idempotencyKey,
            PublishResult result
    ) {
        transactionTemplate.executeWithoutResult(status -> {
            String finalStatus = result.success() ? "PUBLISHED" : "FAILED";
            int updated = jdbc.sql("""
                    UPDATE publish_attempts
                    SET status = :status,
                        external_id = :externalId,
                        external_url = :externalUrl,
                        last_error = :error,
                        lease_expires_at = NULL,
                        updated_at = now()
                    WHERE idempotency_key = :key AND status = 'LEASED'
                    """)
                    .param("status", finalStatus)
                    .param("externalId", result.externalId())
                    .param("externalUrl", result.externalUrl())
                    .param("error", result.errorMessage())
                    .param("key", idempotencyKey)
                    .update();
            if (updated != 1) {
                throw new IllegalStateException("Publishing lease was lost for " + platform + " on run " + runId);
            }
            log.info("publisher.publish.completed platform={} runId={} success={} externalId={}",
                    platform, runId, result.success(), result.externalId());
        });
    }

    private void finalizeRunState(UUID runId) {
        List<String> statuses = jdbc.sql("""
                SELECT status
                FROM publish_attempts
                WHERE run_id = :runId
                """)
                .param("runId", runId)
                .query(String.class)
                .list();
        if (statuses.isEmpty() || statuses.stream().anyMatch("LEASED"::equals)
                || statuses.stream().anyMatch("PENDING"::equals)) {
            return;
        }

        boolean anyPublished = statuses.stream().anyMatch("PUBLISHED"::equals);
        boolean allPublished = statuses.stream().allMatch("PUBLISHED"::equals);
        RunState nextState = allPublished
                ? RunState.PUBLISHED
                : anyPublished ? RunState.PARTIAL_FAILURE : RunState.FAILED_PUBLISH;
        pipelineRunner.transitionState(runId, nextState);
    }

    private List<String> readPlatforms(String rawPlatforms) {
        if (rawPlatforms == null || rawPlatforms.isBlank()) {
            return List.of("MOCK_BLOG");
        }
        try {
            List<String> platforms = objectMapper.readValue(rawPlatforms, PLATFORM_LIST_TYPE);
            return platforms.stream()
                    .filter(platform -> platform != null && !platform.isBlank())
                    .distinct()
                    .toList();
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("Could not read selected publishing destinations.", ex);
        }
    }

    private static String safeErrorMessage(RuntimeException exception) {
        String message = exception.getMessage();
        if (message == null || message.isBlank()) {
            return "Publishing failed: " + exception.getClass().getSimpleName();
        }
        return message.length() <= 500 ? message : message.substring(0, 500);
    }

    private static String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    static String contentForPlatform(String platform, Map<String, Object> draft) {
        if ("GHOST".equalsIgnoreCase(platform)) {
            return stringValue(draft.get("bodyMarkdown"));
        }
        Object rawPosts = draft.get("platformPosts");
        String platformContent = rawPosts instanceof Map<?, ?> posts
                ? stringValue(posts.get(platform))
                : null;
        if ((platformContent == null || platformContent.isBlank()) && "MOCK_BLOG".equals(platform)) {
            return stringValue(draft.get("bodyMarkdown"));
        }
        return platformContent;
    }

    private record PublishWork(UUID runId, List<String> platforms, Map<String, Object> draft) {
        String idempotencyKey(String platform) {
            return runId + ":" + platform;
        }
    }

    private record GhostPublication(String externalId, String externalUrl) {}

    private record GhostRepublishWork(PublishRequest request, String externalId, String externalUrl) {}

    private record AttemptClaim(
            boolean claimed,
            String status,
            String externalId,
            String externalUrl
    ) {}
}
