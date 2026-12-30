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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

@Component
public class WriterAgent implements AgentStep<WriterInput, WriterOutput> {

    private static final Logger log = LoggerFactory.getLogger(WriterAgent.class);

    private static final String SYSTEM_PROMPT = """
            You are WriterAgent. Given a topic description, optional research findings,
            and optional reviewer feedback, produce a clear technical article and concise
            social copy as structured output matching WriterOutput. Keep slug URL-safe
            (lowercase letters, numbers, and hyphens). When revising, update the previous
            draft in place: preserve correct content not addressed by the reviewer, keep
            the original topic, and do not replace it with an unrelated article.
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
            Object previousDraft = revision > 1 ? priorArtifacts.get("WriterAgent") : null;

            log.info("[AGENT] start name={} runId={} revision={} provider={} model={} topicChars={} researchPresent={}",
                    agentName(),
                    ctx != null ? ctx.runId() : null,
                    revision,
                    aiProps.provider(),
                    aiProps.models().writer(),
                    topic.length(),
                    researchContext != null);

            StringBuilder userPrompt = new StringBuilder();
            userPrompt.append("Topic: ").append(topic).append("\n");
            userPrompt.append("Revision: ").append(revision).append("\n");
            if (researchContext != null) {
                userPrompt.append("Research context: ").append(researchContext).append("\n");
            }
            if (previousDraft != null) {
                userPrompt.append("Previous draft to revise:\n").append(previousDraft).append("\n");
            }
            if (!feedbackInstruction.isBlank()) {
                userPrompt.append(feedbackInstruction.trim()).append("\n");
            }

            StructuredLlmGateway.LlmResult<WriterOutput> result = gateway.callStructured(
                    writerChatClient,
                    SYSTEM_PROMPT,
                    userPrompt.toString(),
                    aiProps.models().writer(),
                    WriterOutput.class
            );

            telemetrySink.record(ctx.runId(), revision, agentName(), result);
            WriterOutput output = result.value();
            log.info("[AGENT] completed name={} runId={} revision={} titleChars={} bodyChars={} citations={}",
                    agentName(),
                    ctx != null ? ctx.runId() : null,
                    revision,
                    output.title() != null ? output.title().length() : 0,
                    output.bodyMarkdown() != null ? output.bodyMarkdown().length() : 0,
                    output.citations() != null ? output.citations().size() : 0);
            return output;
        }

        log.info("[AGENT] fallback name={} runId={} revision={} provider={} reason={}",
                agentName(),
                ctx != null ? ctx.runId() : null,
                revision,
                aiProps != null ? aiProps.provider() : null,
                writerChatClient == null ? "chat_client_unavailable" : "non_live_provider");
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
        Object previousDraft = revision > 1 ? priorArtifacts.get("WriterAgent") : null;
        String previousBody = artifactBody(previousDraft);
        if (previousBody != null && !previousBody.isBlank()) {
            body.append(updateDraftHeading(previousBody.trim(), title)).append("\n\n");
        } else {
            body.append("# ").append(title).append("\n\n");
            body.append("Draft generated for revision ").append(revision).append(".\n");

            if (input != null && input.research() != null) {
                body.append("\n## Research Summary\n");
                body.append(input.research()).append("\n");
            } else if (priorArtifacts.containsKey("ResearchAgent")) {
                body.append("\n## Research Context\n");
                body.append(priorArtifacts.get("ResearchAgent")).append("\n");
            }
        }

        if (!feedbackInstruction.isBlank()) {
            body.append("\n## Revisions Applied\n").append(feedbackInstruction.trim()).append("\n");
        }

        String socialCopy = revision > 1
                ? "Updated post (Rev " + revision + "): " + title
                : "New post: " + title;

        List<String> citations = artifactCitations(previousDraft);
        return new WriterOutput(title, slug, body.toString(), socialCopy, citations);
    }

    private String artifactBody(Object artifact) {
        if (artifact instanceof WriterOutput output) {
            return output.bodyMarkdown();
        }
        if (artifact instanceof Map<?, ?> values) {
            Object value = values.get("bodyMarkdown");
            return value != null ? value.toString() : null;
        }
        return null;
    }

    private List<String> artifactCitations(Object artifact) {
        if (artifact instanceof WriterOutput output) {
            return output.citations() != null ? output.citations() : List.of();
        }
        if (artifact instanceof Map<?, ?> values && values.get("citations") instanceof List<?> citations) {
            return citations.stream().filter(String.class::isInstance).map(String.class::cast).toList();
        }
        return List.of();
    }

    private String updateDraftHeading(String previousBody, String title) {
        if (!previousBody.startsWith("# ")) {
            return previousBody;
        }
        int headingEnd = previousBody.indexOf('\n');
        return "# " + title + (headingEnd >= 0 ? previousBody.substring(headingEnd) : "");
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