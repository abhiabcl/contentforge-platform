package com.av.contentforge.publishers;

import com.av.contentforge.orchestrator.ArtifactStore;
import com.av.contentforge.orchestrator.PipelineRunner;
import com.av.contentforge.spi.PublishRequest;
import com.av.contentforge.spi.PublishResult;
import com.av.contentforge.spi.PublisherAdapter;
import com.av.contentforge.spi.RunState;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PublishingService {
    private final JdbcClient jdbc;
    private final ArtifactStore artifactStore;
    private final PipelineRunner pipelineRunner;
    private final List<PublisherAdapter> adapters;

    public PublishingService(
            JdbcClient jdbc,
            ArtifactStore artifactStore,
            PipelineRunner pipelineRunner,
            List<PublisherAdapter> adapters
    ) {
        this.jdbc = jdbc;
        this.artifactStore = artifactStore;
        this.pipelineRunner = pipelineRunner;
        this.adapters = adapters;
    }

    @Transactional
    public void publishNow(UUID runId, String platform) {
        PublisherAdapter adapter = adapters.stream()
                .filter(a -> a.platform().equalsIgnoreCase(platform))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No PublisherAdapter for platform: " + platform));

        Map<String, Object> run = jdbc.sql("SELECT state, active_revision FROM workflow_runs WHERE id = :id FOR UPDATE")
                .param("id", runId)
                .query()
                .singleRow();

        RunState state = RunState.valueOf((String) run.get("state"));
        int revision = ((Number) run.get("active_revision")).intValue();

        if (state != RunState.APPROVED && state != RunState.SCHEDULED && state != RunState.PARTIAL_FAILURE) {
            throw new IllegalStateException("Run not publishable in state: " + state);
        }

        pipelineRunner.transitionState(runId, RunState.PUBLISHING);

        String idempotencyKey = runId + ":" + adapter.platform();
        jdbc.sql("""
            INSERT INTO publish_attempts (run_id, platform, idempotency_key, status, attempt_count)
            VALUES (:runId, :platform, :key, 'LEASED', 1)
            ON CONFLICT (idempotency_key) DO UPDATE
                SET status = 'LEASED', attempt_count = publish_attempts.attempt_count + 1, updated_at = now()
                WHERE publish_attempts.status <> 'PUBLISHED'
            """)
                .param("runId", runId)
                .param("platform", adapter.platform())
                .param("key", idempotencyKey)
                .update();

        Map<String, Object> prior = artifactStore.loadPriorArtifacts(runId, revision);
        @SuppressWarnings("unchecked")
        Map<String, Object> draft = (Map<String, Object>) prior.getOrDefault("WriterAgent", Map.of());

        PublishResult res = adapter.publish(new PublishRequest(
                runId,
                adapter.platform(),
                idempotencyKey,
                String.valueOf(draft.getOrDefault("title", "Untitled")),
                String.valueOf(draft.getOrDefault("bodyMarkdown", "")),
                String.valueOf(draft.getOrDefault("socialCopy", ""))
        ));

        if (res.success()) {
            jdbc.sql("""
                UPDATE publish_attempts
                SET status = 'PUBLISHED', external_id = :extId, external_url = :extUrl, updated_at = now()
                WHERE idempotency_key = :key
                """)
                    .param("extId", res.externalId())
                    .param("extUrl", res.externalUrl())
                    .param("key", idempotencyKey)
                    .update();
            pipelineRunner.transitionState(runId, RunState.PUBLISHED);
        } else {
            jdbc.sql("""
                UPDATE publish_attempts
                SET status = 'FAILED', last_error = :err, updated_at = now()
                WHERE idempotency_key = :key
                """)
                    .param("err", res.errorMessage())
                    .param("key", idempotencyKey)
                    .update();
            pipelineRunner.transitionState(runId, RunState.FAILED_PUBLISH);
        }
    }
}