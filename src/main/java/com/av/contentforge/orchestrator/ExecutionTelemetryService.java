package com.av.contentforge.orchestrator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class ExecutionTelemetryService {
    private static final Logger log = LoggerFactory.getLogger(ExecutionTelemetryService.class);
    private static final int MAX_ERROR_CODE_LENGTH = 80;

    private final JdbcClient jdbc;

    public ExecutionTelemetryService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordStarted(UUID runId, int revision, int attempt, String stepName, String modelName) {
        jdbc.sql("""
                INSERT INTO agent_executions (
                    run_id, revision, attempt, step_name, model_name, status
                ) VALUES (
                    :runId, :revision, :attempt, :stepName, :modelName, 'RUNNING'
                )
                """)
                .param("runId", runId)
                .param("revision", Math.max(1, revision))
                .param("attempt", Math.max(1, attempt))
                .param("stepName", truncate(stepName, 80))
                .param("modelName", truncate(modelName, 120))
                .update();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(
            UUID runId,
            int revision,
            int attempt,
            String stepName,
            String modelName,
            long latencyMs,
            String errorCode
    ) {
        if (runId == null) {
            log.warn("Skipping execution failure telemetry: runId is null (step={})", stepName);
            return;
        }
        try {
            jdbc.sql("""
                INSERT INTO agent_executions (
                    run_id, revision, attempt, step_name, model_name, status, latency_ms, error_code
                ) VALUES (
                    :runId, :revision, :attempt, :stepName, :modelName, 'FAILED', :latencyMs, :errorCode
                )
                """)
                    .param("runId", runId)
                    .param("revision", revision)
                    .param("attempt", Math.max(1, attempt))
                    .param("stepName", truncate(stepName, 80))
                    .param("modelName", truncate(modelName, 120))
                    .param("latencyMs", Math.max(0L, latencyMs))
                    .param("errorCode", truncate(errorCode, MAX_ERROR_CODE_LENGTH))
                    .update();
        } catch (Exception ex) {
            log.error(
                    "Failed to persist execution failure telemetry for runId={} revision={} attempt={} step={}",
                    runId, revision, attempt, stepName, ex
            );
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}