package com.av.contentforge.ai;

import com.av.contentforge.spi.WorkflowContext;
import java.util.Optional;

public final class LlmRunConfigurationSnapshot {
    private LlmRunConfigurationSnapshot() {}

    public static Optional<Long> versionFrom(WorkflowContext context) {
        if (context == null || context.inputPayload() == null) {
            return Optional.empty();
        }
        Object value = context.inputPayload().get("llmConfigVersion");
        if (value == null) {
            return Optional.empty();
        }
        if (value instanceof Number number && number.longValue() > 0) {
            return Optional.of(number.longValue());
        }
        throw new IllegalStateException("The run contains an invalid LLM configuration version.");
    }
}
