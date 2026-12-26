package com.av.contentforge.orchestrator;

import com.av.contentforge.spi.AgentStep;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class AgentRegistry {
    private final Map<String, AgentStep<?, ?>> steps = new ConcurrentHashMap<>();

    public AgentRegistry(List<AgentStep<?, ?>> discoveredSteps) {
        for (AgentStep<?, ?> step : discoveredSteps) {
            if (steps.putIfAbsent(step.agentName(), step) != null) {
                throw new IllegalStateException("Duplicate AgentStep: " + step.agentName());
            }
        }
    }

    public Optional<AgentStep<?, ?>> find(String agentName) {
        return Optional.ofNullable(steps.get(agentName));
    }
}