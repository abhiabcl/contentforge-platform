package com.av.contentforge.agents;

import com.av.contentforge.ai.LlmTelemetrySink;
import com.av.contentforge.ai.LlmRole;
import com.av.contentforge.ai.LlmRunConfigurationSnapshot;
import com.av.contentforge.ai.PromptBudgeter;
import com.av.contentforge.ai.StructuredLlmGateway;
import com.av.contentforge.config.ContentForgeAiProperties;
import com.av.contentforge.spi.AgentStep;
import com.av.contentforge.spi.WorkflowContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

@Component
public class CriticAgent implements AgentStep<CriticInput, CriticOutput> {

    private static final Logger log = LoggerFactory.getLogger(CriticAgent.class);

    private static final String SYSTEM_PROMPT = """
            You are CriticAgent. Review the drafted content against the research sources
            and return structured CriticOutput with passed (boolean), score (0.0 to 1.0),
            and issues (list of concrete grounding, accuracy, or formatting problems).
            """;

    private final StructuredLlmGateway gateway;
    private final ContentForgeAiProperties aiProps;
    private final LlmTelemetrySink telemetrySink;
    private final ChatClient criticChatClient;

    public CriticAgent(
            StructuredLlmGateway gateway,
            ContentForgeAiProperties aiProps,
            LlmTelemetrySink telemetrySink,
            @Qualifier("criticChatClient") ObjectProvider<ChatClient> criticChatClientProvider
    ) {
        this.gateway = gateway;
        this.aiProps = aiProps;
        this.telemetrySink = telemetrySink;
        this.criticChatClient = criticChatClientProvider.getIfAvailable();
    }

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
        WriterOutput draft = input != null ? input.draft() : null;
        ResearchOutput research = input != null ? input.research() : null;
        var configVersion = LlmRunConfigurationSnapshot.versionFrom(context);

        log.info("[AGENT] start name={} runId={} revision={} configVersion={} bootstrapProvider={} bootstrapModel={} draftChars={} researchSources={}",
                agentName(),
                context != null ? context.runId() : null,
                context != null ? context.activeRevision() : null,
                configVersion.orElse(null),
                configVersion.isPresent() ? null : (aiProps != null ? aiProps.provider() : null),
                configVersion.isPresent() ? null : (aiProps != null ? aiProps.models().critic() : null),
                draft != null && draft.bodyMarkdown() != null ? draft.bodyMarkdown().length() : 0,
                research != null && research.sources() != null ? research.sources().size() : 0);

        if (configVersion.isPresent() || (isLiveProvider() && criticChatClient != null)) {
            List<PromptBudgeter.Section> userSections = List.of(
                    PromptBudgeter.Section.optional("Draft to review", AgentPromptContextFormatter.draft(draft), 20),
                    PromptBudgeter.Section.optional("Research sources", AgentPromptContextFormatter.research(research), 10)
            );

            StructuredLlmGateway.LlmResult<CriticOutput> result = configVersion.isPresent()
                    ? gateway.callStructured(
                            configVersion.get(),
                            LlmRole.CRITIC,
                            SYSTEM_PROMPT,
                            userSections,
                            CriticOutput.class
                    )
                    : gateway.callStructured(
                            criticChatClient,
                            SYSTEM_PROMPT,
                            userSections,
                            aiProps.models().critic(),
                            CriticOutput.class
                    );

            if (context != null) {
                telemetrySink.record(context.runId(), context.activeRevision(), agentName(), result);
            }
            CriticOutput output = result.value();
            log.info("[AGENT] completed name={} runId={} revision={} passed={} score={} issues={}",
                    agentName(),
                    context != null ? context.runId() : null,
                    context != null ? context.activeRevision() : null,
                    output.passed(),
                    output.groundednessScore(),
                    output.issues() != null ? output.issues().size() : 0);
            return output;
        }

        List<String> issues = new ArrayList<>();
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

        CriticOutput output = new CriticOutput(passed, score, List.copyOf(issues));
        log.info("[AGENT] fallback name={} runId={} revision={} passed={} issues={} reason={}",
                agentName(),
                context != null ? context.runId() : null,
                context != null ? context.activeRevision() : null,
                passed,
                issues.size(),
                criticChatClient == null ? "chat_client_unavailable" : "non_live_provider");
        return output;
    }

    private boolean isLiveProvider() {
        return aiProps != null && "openai".equalsIgnoreCase(aiProps.provider());
    }

}