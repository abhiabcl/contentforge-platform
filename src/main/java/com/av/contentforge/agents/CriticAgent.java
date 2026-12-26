package com.av.contentforge.agents;

import com.av.contentforge.spi.AgentStep;
import com.av.contentforge.spi.WorkflowContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class CriticAgent implements AgentStep<CriticInput, CriticOutput> {

    @Override
    public String agentName() {
        return "CriticAgent";
    }

    @Override
    public String schemaVersion() {
        return "1.0";
    }

    @Override
    public Class<CriticInput> inputType() {
        return CriticInput.class;
    }

    @Override
    public Class<CriticOutput> outputType() {
        return CriticOutput.class;
    }

    @Override
    public Set<String> allowedTools() {
        return Set.of();
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(30);
    }

    @Override
    public CriticOutput execute(WorkflowContext context, CriticInput input) {
        List<String> issues = new ArrayList<>();

        WriterOutput draft = input != null ? input.draft() : null;
        ResearchOutput research = input != null ? input.research() : null;

        if (draft == null || draft.bodyMarkdown() == null || draft.bodyMarkdown().isBlank()) {
            issues.add("Missing or empty WriterAgent draft");
        }
        if (research == null || research.sources() == null || research.sources().isEmpty()) {
            issues.add("Missing ResearchAgent sources for grounding");
        } else if (draft != null && (draft.citations() == null || draft.citations().isEmpty())) {
            issues.add("Draft has no citations matching research sources");
        }

        boolean passed = issues.isEmpty();
        double score = passed ? 0.95 : 0.0;

        return new CriticOutput(passed, score, List.copyOf(issues));
    }
}