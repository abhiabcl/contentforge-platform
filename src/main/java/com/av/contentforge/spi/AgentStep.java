package com.av.contentforge.spi;

import java.time.Duration;
import java.util.Set;


public interface AgentStep<I, O> {
    String agentName();
    String schemaVersion();
    Class<I> inputType();
    Class<O> outputType();
    Set<String> allowedTools();
    Duration timeout();
    O execute(WorkflowContext context, I input);
}
