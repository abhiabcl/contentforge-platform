package com.av.contentforge.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.av.contentforge.spi.WorkflowContext;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LlmRunConfigurationSnapshotTest {

    @Test
    void readsPersistedVersionFromRunInputs() {
        WorkflowContext context = new WorkflowContext(
                UUID.randomUUID(), "default", UUID.randomUUID(), 1, 1, Map.of("llmConfigVersion", 42L), Map.of());

        assertEquals(Optional.of(42L), LlmRunConfigurationSnapshot.versionFrom(context));
    }

    @Test
    void rejectsMalformedPersistedVersionInsteadOfSilentlyUsingCurrentSettings() {
        WorkflowContext context = new WorkflowContext(
                UUID.randomUUID(), "default", UUID.randomUUID(), 1, 1, Map.of("llmConfigVersion", "invalid"), Map.of());

        assertThrows(
                IllegalStateException.class,
                () -> LlmRunConfigurationSnapshot.versionFrom(context)
        );
    }
}
