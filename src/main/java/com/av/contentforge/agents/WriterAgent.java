package com.av.contentforge.agents;

import com.av.contentforge.ai.LlmTelemetrySink;
import com.av.contentforge.ai.StructuredLlmGateway;
import com.av.contentforge.config.ContentForgeAiProperties;
import com.av.contentforge.spi.AgentStep;
import com.av.contentforge.spi.WorkflowContext;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

@Component
public class WriterAgent implements AgentStep<WriterInput, WriterOutput> {

    private static final String SYSTEM_PROMPT = """
            You are WriterAgent. Given a topic description, optional research findings,
            and optional reviewer feedback, produce a clear technical article and concise
            social copy as structured output matching WriterOutput. Keep slug URL-safe
            (lowercase letters, numbers, and hyphens).
            """;

    private final StructuredLlmGateway gateway;
    private final ContentForgeAiProperties aiProps;
    private final LlmTelemetrySink telemetrySink;
    private final ChatClient writerChatClient;

    public WriterAgent(
            StructuredLlmGateway gateway,
            ContentForgeAiProperties aiProps,
            LlmTelemetrySink telemetrySink,
            @Qualifier("writerChatClient") ObjectProvider<ChatClient> writerChatClientProvider
    ) {
        this.gateway = gateway;
        this.aiProps = aiProps;
        this.telemetrySink = telemetrySink;
        this.writerChatClient = writerChatClientProvider.getIfAvailable();
    }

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
    public WriterOutput execute(WorkflowContext ctx, WriterInput input) {
        Map<String, Object> payload = ctx.inputPayload() != null ? ctx.inputPayload() : Map.of();
        Map<String, Object> priorArtifacts = ctx.priorArtifacts() != null ? ctx.priorArtifacts() : Map.of();
        int revision = ctx.activeRevision();

        String reviewerNotes = Objects.toString(payload.getOrDefault("reviewerNotes", ""), "").trim();
        String feedbackInstruction = revision > 1 && !reviewerNotes.isBlank()
                ? "\n\nReviewer feedback (revision " + revision + "): " + reviewerNotes
                : "";

        if (isLiveProvider() && writerChatClient != null) {
            String topic = (input != null && input.topicDescription() != null && !input.topicDescription().isBlank())
                    ? input.topicDescription().trim()
                    : "Untitled Topic";
            Object researchContext = (input != null && input.research() != null)
                    ? input.research()
                    : priorArtifacts.get("ResearchAgent");

            StringBuilder userPrompt = new StringBuilder();
            userPrompt.append("Topic: ").append(topic).append("\n");
            userPrompt.append("Revision: ").append(revision).append("\n");
            if (researchContext != null) {
                userPrompt.append("Research context: ").append(researchContext).append("\n");
            }
            if (!feedbackInstruction.isBlank()) {
                userPrompt.append(feedbackInstruction.trim()).append("\n");
            }

            StructuredLlmGateway.LlmResult<WriterOutput> result = gateway.callStructured(
                    writerChatClient,
                    aiProps.models().writer(),
                    SYSTEM_PROMPT,
                    userPrompt.toString(),
                    WriterOutput.class
            );

            telemetrySink.record(ctx.runId(), revision, agentName(), result);
            return result.value();
        }

        return draftContent(input, priorArtifacts, feedbackInstruction, revision);
    }

    private WriterOutput draftContent(
            WriterInput input,
            Map<String, Object> priorArtifacts,
            String feedbackInstruction,
            int revision) {
        String topic = input != null && input.topicDescription() != null && !input.topicDescription().isBlank()
                ? input.topicDescription().trim()
                : "Untitled Topic";

        String title = revision > 1 ? topic + " (Rev " + revision + ")" : topic;
        String slug = toSlug(revision > 1 ? topic + "-rev-" + revision : topic);

        StringBuilder body = new StringBuilder();
        body.append("# ").append(title).append("\n\n");
        body.append("Draft generated for revision ").append(revision).append(".\n");

        if (input != null && input.research() != null) {
            body.append("\n## Research Summary\n");
            body.append(input.research()).append("\n");
        } else if (priorArtifacts.containsKey("ResearchAgent")) {
            body.append("\n## Research Context\n");
            body.append(priorArtifacts.get("ResearchAgent")).append("\n");
        }

        if (!feedbackInstruction.isBlank()) {
            body.append("\n## Revisions Applied").append(feedbackInstruction).append("\n");
        }

        String socialCopy = revision > 1
                ? "Updated post (Rev " + revision + "): " + title
                : "New post: " + title;

        return new WriterOutput(title, slug, body.toString(), socialCopy, List.of());
    }

    private String toSlug(String value) {
        String normalized = value.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-|-$", "");
        return normalized.isBlank() ? "draft" : normalized;
    }

    private boolean isLiveProvider() {
        return aiProps != null && "openai".equalsIgnoreCase(aiProps.provider());
    }
}