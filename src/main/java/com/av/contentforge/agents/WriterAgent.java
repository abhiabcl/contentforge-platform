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
import java.util.LinkedHashMap;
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
    private record PlatformSpec(
            String platform,
            String displayName,
            int maxCharacters,
            String contentType,
            String generationInstructions
    ) {}

    private static final String SYSTEM_PROMPT = """
            You are WriterAgent. Given a topic description, optional research findings,
            and optional reviewer feedback, produce a clear technical article and concise
            social copy as structured output matching WriterOutput. Create a tailored
            platformPosts entry for each requested destination, following its format,
            character limit, and generation instructions. Keep slug URL-safe
            (lowercase letters, numbers, and hyphens). When revising, update the previous
            draft in place. Treat every actionable reviewer comment as an acceptance
            criterion; address it explicitly while preserving accurate, correct material
            that the reviewer did not ask to change. Keep the original topic and citations,
            do not invent review comments, and do not replace the draft with an unrelated
            article. Return only the requested structured output.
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
        List<PlatformSpec> platformSpecs = platformSpecs(payload.get("platformProfiles"));
        String feedbackInstruction = revision > 1 && !reviewerNotes.isBlank()
                ? "\n\nReviewer feedback (revision " + revision + "): " + reviewerNotes
                : "";

        var configVersion = LlmRunConfigurationSnapshot.versionFrom(ctx);
        if (configVersion.isPresent() || (isLiveProvider() && writerChatClient != null)) {
            String topic = (input != null && input.topicDescription() != null && !input.topicDescription().isBlank())
                    ? input.topicDescription().trim()
                    : "Untitled Topic";
            Object researchContext = (input != null && input.research() != null)
                    ? input.research()
                    : priorArtifacts.get("ResearchAgent");
            Object previousDraft = revision > 1 ? priorArtifacts.get("WriterAgent") : null;

            log.info("[AGENT] start name={} runId={} revision={} configVersion={} bootstrapProvider={} bootstrapModel={} topicChars={} researchPresent={}",
                    agentName(),
                    ctx != null ? ctx.runId() : null,
                    revision,
                    configVersion.orElse(null),
                    configVersion.isPresent() ? null : (aiProps != null ? aiProps.provider() : null),
                    configVersion.isPresent() ? null : (aiProps != null ? aiProps.models().writer() : null),
                    topic.length(),
                    researchContext != null);

            List<PromptBudgeter.Section> userSections = new ArrayList<>();
            userSections.add(PromptBudgeter.Section.required("Topic", topic));
            userSections.add(PromptBudgeter.Section.required("Revision", Integer.toString(revision)));
            if (!feedbackInstruction.isBlank()) {
                userSections.add(PromptBudgeter.Section.required(
                        "Reviewer feedback acceptance criteria",
                        reviewerNotes
                ));
            }
            if (researchContext != null) {
                userSections.add(PromptBudgeter.Section.optional(
                        "Research context",
                        AgentPromptContextFormatter.research(researchContext),
                        10
                ));
            }
            if (previousDraft != null) {
                userSections.add(PromptBudgeter.Section.optional(
                        "Previous draft to revise; preserve correct unaddressed content",
                        AgentPromptContextFormatter.draft(previousDraft),
                        20
                ));
            }
            if (!platformSpecs.isEmpty()) {
                StringBuilder platformRequirements = new StringBuilder();
                StringBuilder editorialGuidance = new StringBuilder();
                for (PlatformSpec spec : platformSpecs) {
                    platformRequirements.append("- ").append(spec.platform())
                            .append(" (").append(spec.displayName()).append("), format=")
                            .append(spec.contentType())
                            .append(", maxCharacters=")
                            .append(spec.maxCharacters() == 0 ? "unlimited" : spec.maxCharacters());
                    if (spec.generationInstructions() != null) {
                        editorialGuidance.append("- ").append(spec.platform())
                                .append(": ").append(spec.generationInstructions()).append("\n");
                    }
                    platformRequirements.append("\n");
                }
                platformRequirements.append("Return platformPosts keyed by the exact platform codes above. ")
                        .append("Respect each character limit; do not include API credentials or endpoint data.");
                userSections.add(PromptBudgeter.Section.required(
                        "Requested platform destinations",
                        platformRequirements.toString()
                ));
                if (!editorialGuidance.isEmpty()) {
                    userSections.add(PromptBudgeter.Section.optional(
                            "Optional editorial guidance",
                            editorialGuidance.toString(),
                            5
                    ));
                }
            }

            StructuredLlmGateway.LlmResult<WriterOutput> result = configVersion.isPresent()
                    ? gateway.callStructured(
                            configVersion.get(),
                            LlmRole.WRITER,
                            SYSTEM_PROMPT,
                            userSections,
                            WriterOutput.class
                    )
                    : gateway.callStructured(
                            writerChatClient,
                            SYSTEM_PROMPT,
                            userSections,
                            aiProps.models().writer(),
                            WriterOutput.class
                    );

            telemetrySink.record(ctx.runId(), revision, agentName(), result);
            WriterOutput output = withPlatformPosts(result.value(), platformSpecs);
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
        return withPlatformPosts(
                draftContent(input, priorArtifacts, feedbackInstruction, revision),
                platformSpecs
        );
    }

    private WriterOutput withPlatformPosts(WriterOutput output, List<PlatformSpec> platformSpecs) {
        if (output == null || platformSpecs.isEmpty()) {
            return output;
        }

        Map<String, String> generatedPosts = new LinkedHashMap<>();
        for (PlatformSpec spec : platformSpecs) {
            String content = output.platformPosts().get(spec.platform());
            if (content == null || content.isBlank()) {
                content = "SOCIAL".equals(spec.contentType())
                        ? output.socialCopy()
                        : output.bodyMarkdown();
            }
            generatedPosts.put(spec.platform(), enforceCharacterLimit(content, spec.maxCharacters()));
        }
        return new WriterOutput(
                output.title(),
                output.slug(),
                output.bodyMarkdown(),
                output.socialCopy(),
                output.citations(),
                generatedPosts
        );
    }

    private List<PlatformSpec> platformSpecs(Object rawProfiles) {
        if (!(rawProfiles instanceof List<?> profiles)) {
            return List.of();
        }
        List<PlatformSpec> result = new ArrayList<>();
        for (Object rawProfile : profiles) {
            if (!(rawProfile instanceof Map<?, ?> profile)) {
                continue;
            }
            String platform = textValue(profile.get("platform"));
            if (platform == null) {
                continue;
            }
            Object rawLimit = profile.get("maxCharacters");
            int maxCharacters = rawLimit instanceof Number number ? Math.max(0, number.intValue()) : 0;
            result.add(new PlatformSpec(
                    platform,
                    Objects.toString(profile.get("displayName"), platform),
                    maxCharacters,
                    Objects.toString(profile.get("contentType"), "BOTH").toUpperCase(Locale.ROOT),
                    textValue(profile.get("generationInstructions"))
            ));
        }
        return List.copyOf(result);
    }

    private static String textValue(Object value) {
        if (value == null || value.toString().isBlank()) {
            return null;
        }
        return value.toString().trim();
    }

    private static String enforceCharacterLimit(String content, int maxCharacters) {
        if (content == null || maxCharacters == 0) {
            return content;
        }
        int codePointCount = content.codePointCount(0, content.length());
        if (codePointCount <= maxCharacters) {
            return content;
        }
        int endIndex = content.offsetByCodePoints(0, maxCharacters);
        return content.substring(0, endIndex).stripTrailing();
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