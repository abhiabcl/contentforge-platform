package com.av.contentforge.agents;

import com.av.contentforge.ai.LlmTelemetrySink;
import com.av.contentforge.ai.StructuredLlmGateway;
import com.av.contentforge.config.ContentForgeAiProperties;
import com.av.contentforge.spi.AgentStep;
import com.av.contentforge.spi.WorkflowContext;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

@Component
public class ResearchAgent implements AgentStep<ResearchInput, ResearchOutput> {

    private static final Logger log = LoggerFactory.getLogger(ResearchAgent.class);

    private static final String SYSTEM_PROMPT = """
            You are ResearchAgent. Given a topic description, produce concise, accurate
            research findings as structured output with a clear topic and credible source
            summaries. Do not invent external URLs unless grounded in the prompt; use
            descriptive titles and concise notes.
            """;

    private final StructuredLlmGateway gateway;
    private final ContentForgeAiProperties aiProps;
    private final LlmTelemetrySink telemetrySink;
    private final ChatClient researchChatClient;

    public ResearchAgent(
            StructuredLlmGateway gateway,
            ContentForgeAiProperties aiProps,
            LlmTelemetrySink telemetrySink,
            @Qualifier("researchChatClient") ObjectProvider<ChatClient> researchChatClientProvider
    ) {
        this.gateway = gateway;
        this.aiProps = aiProps;
        this.telemetrySink = telemetrySink;
        this.researchChatClient = researchChatClientProvider.getIfAvailable();
    }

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
                ? input.topicDescription().trim()
                : "Distributed workflows";

        log.info("[AGENT] start name={} runId={} revision={} provider={} model={} topicChars={}",
                agentName(),
                context != null ? context.runId() : null,
                context != null ? context.activeRevision() : null,
                aiProps != null ? aiProps.provider() : null,
                aiProps != null ? aiProps.models().research() : null,
                topic.length());

        if (isLiveProvider() && researchChatClient != null) {
            String modelName = aiProps.models().research();
            String userPrompt = "Research topic: " + topic
                    + "\nBrand profile version: " + (context != null ? context.brandProfileVersion() : 1);

            StructuredLlmGateway.LlmResult<ResearchOutput> result = gateway.callStructured(
                    researchChatClient,
                    SYSTEM_PROMPT,
                    userPrompt,
                    modelName,
                    ResearchOutput.class
            );

            if (context != null) {
                telemetrySink.record(context.runId(), context.activeRevision(), agentName(), result);
            }
            ResearchOutput output = result.value();
            log.info("[AGENT] completed name={} runId={} revision={} resultTopicChars={} sources={}",
                    agentName(),
                    context != null ? context.runId() : null,
                    context != null ? context.activeRevision() : null,
                    output.topic() != null ? output.topic().length() : 0,
                    output.sources() != null ? output.sources().size() : 0);
            return output;
        }

        List<SourceItem> sources = List.of(
                new SourceItem(1, "https://example.local/sources/1", "Key facts for " + topic)
        );
        ResearchOutput output = new ResearchOutput(topic, sources);
        log.info("[AGENT] fallback name={} runId={} revision={} sources={} reason={}",
                agentName(),
                context != null ? context.runId() : null,
                context != null ? context.activeRevision() : null,
                sources.size(),
                researchChatClient == null ? "chat_client_unavailable" : "non_live_provider");
        return output;
    }

    private boolean isLiveProvider() {
        return aiProps != null && "openai".equalsIgnoreCase(aiProps.provider());
    }
}