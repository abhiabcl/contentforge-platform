package com.av.contentforge.orchestrator;

import com.av.contentforge.spi.RunState;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class RunDeletionService {

    private static final Logger log = LoggerFactory.getLogger(RunDeletionService.class);
    private static final Set<RunState> ACTIVE_STATES = EnumSet.of(
            RunState.CREATED,
            RunState.RUNNING,
            RunState.SCHEDULED,
            RunState.PUBLISHING
    );

    private final JdbcClient jdbc;
    private final TransactionTemplate transactionTemplate;

    public RunDeletionService(JdbcClient jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public boolean deleteRun(UUID runId) {
        return Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            String stateValue = jdbc.sql("""
                    SELECT state
                    FROM workflow_runs
                    WHERE id = :runId
                    FOR UPDATE
                    """)
                    .param("runId", runId)
                    .query(String.class)
                    .optional()
                    .orElse(null);

            if (stateValue == null) {
                log.info("workflow.run.delete_not_found runId={}", runId);
                return false;
            }

            RunState state = RunState.fromPersisted(stateValue);
            if (ACTIVE_STATES.contains(state)) {
                throw new RunDeletionNotAllowedException(runId, state);
            }

            jdbc.sql("DELETE FROM llm_usage_audit WHERE run_id = :runId")
                    .param("runId", runId)
                    .update();

            int deletedRows = jdbc.sql("DELETE FROM workflow_runs WHERE id = :runId")
                    .param("runId", runId)
                    .update();
            if (deletedRows != 1) {
                throw new IllegalStateException(
                        "Expected to delete one workflow run, deleted " + deletedRows + " for " + runId);
            }

            log.info("workflow.run.deleted runId={} state={}", runId, state);
            return true;
        }));
    }

    public static final class RunDeletionNotAllowedException extends RuntimeException {
        private final UUID runId;
        private final RunState state;

        public RunDeletionNotAllowedException(UUID runId, RunState state) {
            super("Run " + runId + " cannot be deleted while in state " + state);
            this.runId = runId;
            this.state = state;
        }

        public UUID runId() {
            return runId;
        }

        public RunState state() {
            return state;
        }
    }
}
