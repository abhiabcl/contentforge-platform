package com.av.contentforge.orchestrator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class RunDeletionServiceTest {

    private static final List<String> CASCADE_TABLES = List.of(
            "workflow_artifacts",
            "agent_executions",
            "approval_events",
            "publish_attempts",
            "decision_idempotency"
    );

    private JdbcClient jdbc;
    private RunDeletionService deletionService;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:delete-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        jdbc = JdbcClient.create(dataSource);
        createTestSchema();
        deletionService = new RunDeletionService(jdbc, new DataSourceTransactionManager(dataSource));
    }

    @Test
    void deletesRunAndAllRelatedRows() {
        UUID runId = insertRun("PUBLISHED");
        insertRelatedRows(runId);

        assertTrue(deletionService.deleteRun(runId));
        assertEquals(0, countRows("workflow_runs", runId));
        assertEquals(0, countRows("llm_usage_audit", runId));
        for (String table : CASCADE_TABLES) {
            assertEquals(0, countRows(table, runId), table + " should cascade with the run");
        }
    }

    @Test
    void deletesLegacyFailedStateAsTerminal() {
        UUID runId = insertRun("FAILED");

        assertTrue(deletionService.deleteRun(runId));
        assertEquals(0, countRows("workflow_runs", runId));
    }

    @Test
    void refusesToDeleteAWorkflowWhileItIsActive() {
        UUID runId = insertRun("RUNNING");
        insertRelatedRows(runId);

        assertThrows(
                RunDeletionService.RunDeletionNotAllowedException.class,
                () -> deletionService.deleteRun(runId)
        );
        assertEquals(1, countRows("workflow_runs", runId));
        assertEquals(1, countRows("llm_usage_audit", runId));
    }

    @Test
    void returnsFalseWhenTheRunNoLongerExists() {
        assertFalse(deletionService.deleteRun(UUID.randomUUID()));
    }

    private void createTestSchema() {
        jdbc.sql("CREATE TABLE workflow_runs (id UUID PRIMARY KEY, state VARCHAR(32) NOT NULL)").update();
        for (String table : CASCADE_TABLES) {
            jdbc.sql("""
                    CREATE TABLE %s (
                        run_id UUID NOT NULL REFERENCES workflow_runs(id) ON DELETE CASCADE
                    )
                    """.formatted(table))
                    .update();
        }
        jdbc.sql("CREATE TABLE llm_usage_audit (run_id UUID NOT NULL)").update();
    }

    private UUID insertRun(String state) {
        UUID runId = UUID.randomUUID();
        jdbc.sql("INSERT INTO workflow_runs (id, state) VALUES (:id, :state)")
                .param("id", runId)
                .param("state", state)
                .update();
        return runId;
    }

    private void insertRelatedRows(UUID runId) {
        for (String table : CASCADE_TABLES) {
            jdbc.sql("INSERT INTO " + table + " (run_id) VALUES (:runId)")
                    .param("runId", runId)
                    .update();
        }
        jdbc.sql("INSERT INTO llm_usage_audit (run_id) VALUES (:runId)")
                .param("runId", runId)
                .update();
    }

    private long countRows(String table, UUID runId) {
        String keyColumn = "workflow_runs".equals(table) ? "id" : "run_id";
        return jdbc.sql("SELECT COUNT(*) FROM " + table + " WHERE " + keyColumn + " = :runId")
                .param("runId", runId)
                .query(Long.class)
                .single();
    }
}
