package com.av.contentforge.agents;

import com.av.contentforge.spi.AgentStep;
import com.av.contentforge.spi.WorkflowContext;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class ResearchAgent implements AgentStep<ResearchInput, ResearchOutput> {

    @Override
    public String agentName() {
        return "ResearchAgent";
    }

    @Override
    public String schemaVersion() {
        return "1.0";
    }

    @Override
    public Class<ResearchInput> inputType() {
        return ResearchInput.class;
    }

    @Override
    public Class<ResearchOutput> outputType() {
        return ResearchOutput.class;
    }

    @Override
    public Set<String> allowedTools() {
        return Set.of("http_fetch_safe");
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(30);
    }

    @Override
    public ResearchOutput execute(WorkflowContext context, ResearchInput input) {
        String topic = (input != null && input.topicDescription() != null && !input.topicDescription().isBlank())
                ? input.topicDescription()
                : "Distributed workflows";

        List<SourceItem> sources = List.of(
                new SourceItem(1, "https://example.local/sources/1", "Key facts for " + topic)
        );

        return new ResearchOutput(topic, sources);
    }
}