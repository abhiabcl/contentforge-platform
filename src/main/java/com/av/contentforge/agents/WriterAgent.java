package com.av.contentforge.agents;

import com.av.contentforge.spi.AgentStep;
import com.av.contentforge.spi.WorkflowContext;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class WriterAgent implements AgentStep<WriterInput, WriterOutput> {

    @Override
    public String agentName() {
        return "WriterAgent";
    }

    @Override
    public String schemaVersion() {
        return "1.0";
    }

    @Override
    public Class<WriterInput> inputType() {
        return WriterInput.class;
    }

    @Override
    public Class<WriterOutput> outputType() {
        return WriterOutput.class;
    }

    @Override
    public Set<String> allowedTools() {
        return Set.of();
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(60);
    }

    @Override
    public WriterOutput execute(WorkflowContext context, WriterInput input) {
        String topic = input.topicDescription() != null && !input.topicDescription().isBlank()
                ? input.topicDescription()
                : "Distributed workflows";

        String title = "Practical Guide: " + topic;
        List<String> citations = input.research() != null && input.research().sources() != null
                ? input.research().sources().stream().map(s -> "[" + s.id() + "]").toList()
                : List.of();

        String citationSuffix = citations.isEmpty() ? "" : " " + String.join(", ", citations);

        return new WriterOutput(
                title,
                "practical-guide-draft",
                "# " + title + "\n\nGrounded draft for revision " + context.activeRevision() + citationSuffix + ".",
                "New post: " + title + citationSuffix + " #java #architecture",
                citations
        );
    }
}