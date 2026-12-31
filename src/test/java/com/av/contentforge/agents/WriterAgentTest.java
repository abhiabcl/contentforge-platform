package com.av.contentforge.agents;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.av.contentforge.ai.LlmRole;
import com.av.contentforge.ai.LlmTelemetrySink;
import com.av.contentforge.ai.PromptBudgeter;
import com.av.contentforge.ai.StructuredLlmGateway;
import com.av.contentforge.spi.WorkflowContext;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.mockito.ArgumentMatchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.ai.chat.client.ChatClient;

class WriterAgentTest {

    @Test
    void routesNewRunThroughItsSnapshottedLlmConfigurationVersion() {
        StructuredLlmGateway gateway = mock(StructuredLlmGateway.class);
        LlmTelemetrySink telemetrySink = mock(LlmTelemetrySink.class);
        WriterOutput expected = new WriterOutput("Versioned", "versioned", "# Versioned", "Post", List.of());
        when(gateway.callStructured(
                eq(7L),
                eq(LlmRole.WRITER),
                anyString(),
                anyList(),
                eq(WriterOutput.class)
        )).thenReturn(new StructuredLlmGateway.LlmResult<>(expected, "writer-v7", 1, 1, 5));

        WriterAgent agent = new WriterAgent(
                gateway,
                null,
                telemetrySink,
                new StaticListableBeanFactory().getBeanProvider(ChatClient.class)
        );
        WorkflowContext context = new WorkflowContext(
                UUID.randomUUID(),
                "default",
                UUID.randomUUID(),
                1,
                1,
                Map.of("llmConfigVersion", 7L),
                Map.of()
        );

        WriterOutput output = agent.execute(context, new WriterInput("Versioned", null));

        assertEquals(expected, output);
        verify(gateway).callStructured(
                eq(7L),
                eq(LlmRole.WRITER),
                anyString(),
                anyList(),
                eq(WriterOutput.class)
        );
    }

    @Test
    void includesReviewerCommentsAsProtectedRevisionAcceptanceCriteria() {
        StructuredLlmGateway gateway = mock(StructuredLlmGateway.class);
        LlmTelemetrySink telemetrySink = mock(LlmTelemetrySink.class);
        WriterOutput expected = new WriterOutput("Versioned", "versioned", "# Versioned", "Post", List.of());
        when(gateway.callStructured(
                eq(7L),
                eq(LlmRole.WRITER),
                anyString(),
                anyList(),
                eq(WriterOutput.class)
        )).thenReturn(new StructuredLlmGateway.LlmResult<>(expected, "writer-v7", 1, 1, 5));

        WriterAgent agent = new WriterAgent(
                gateway,
                null,
                telemetrySink,
                new StaticListableBeanFactory().getBeanProvider(ChatClient.class)
        );
        String reviewerNote = "Add a practical example and preserve the source citations.";
        WorkflowContext context = new WorkflowContext(
                UUID.randomUUID(),
                "default",
                UUID.randomUUID(),
                1,
                2,
                Map.of("llmConfigVersion", 7L, "reviewerNotes", reviewerNote),
                Map.of(
                        "WriterAgent", Map.of(
                                "title", "Versioned",
                                "bodyMarkdown", "Existing accurate body.",
                                "citations", List.of("https://example.com/source")
                        ),
                        "ResearchAgent", Map.of("sources", List.of("source summary"))
                )
        );

        agent.execute(context, new WriterInput("Versioned", null));

        verify(gateway).callStructured(
                eq(7L),
                eq(LlmRole.WRITER),
                argThat(systemPrompt -> systemPrompt.contains("acceptance")),
                ArgumentMatchers.<List<PromptBudgeter.Section>>argThat(sections -> sections.stream().anyMatch(section ->
                        section.required()
                                && section.name().contains("Reviewer feedback")
                                && section.content().equals(reviewerNote))),
                eq(WriterOutput.class)
        );
    }

    @Test
    void revisionWithoutLiveProviderPreservesPreviousDraftAndCitations() {
        WriterAgent agent = new WriterAgent(
                null,
                null,
                null,
                new StaticListableBeanFactory().getBeanProvider(ChatClient.class)
        );
        Map<String, Object> inputPayload = Map.of("reviewerNotes", "Add a practical example.");
        Map<String, Object> previousDraft = Map.of(
                "title", "Spring AI",
                "bodyMarkdown", "# Spring AI\n\nExisting architecture details stay in the revised draft.",
                "citations", List.of("https://spring.io/projects/spring-ai")
        );
        WorkflowContext context = new WorkflowContext(
                UUID.randomUUID(),
                "default",
                UUID.randomUUID(),
                1,
                2,
                inputPayload,
                Map.of("WriterAgent", previousDraft)
        );

        WriterOutput revised = agent.execute(context, new WriterInput("Spring AI", null));

        assertTrue(revised.bodyMarkdown().contains("# Spring AI (Rev 2)"));
        assertTrue(revised.bodyMarkdown().contains("Existing architecture details stay in the revised draft."));
        assertTrue(revised.bodyMarkdown().contains("Add a practical example."));
        assertTrue(revised.citations().contains("https://spring.io/projects/spring-ai"));
    }

    @Test
    void createsPlatformSpecificDraftsAndEnforcesConfiguredCharacterLimits() {
        WriterAgent agent = new WriterAgent(
                null,
                null,
                null,
                new StaticListableBeanFactory().getBeanProvider(ChatClient.class)
        );
        Map<String, Object> inputPayload = Map.of(
                "platformProfiles",
                List.of(
                        Map.of(
                                "platform", "X",
                                "displayName", "X / Twitter",
                                "maxCharacters", 8,
                                "contentType", "SOCIAL",
                                "generationInstructions", "Use a concise hook."
                        ),
                        Map.of(
                                "platform", "WORDPRESS",
                                "displayName", "WordPress",
                                "maxCharacters", 0,
                                "contentType", "BLOG",
                                "generationInstructions", ""
                        )
                )
        );
        WorkflowContext context = new WorkflowContext(
                UUID.randomUUID(),
                "default",
                UUID.randomUUID(),
                1,
                1,
                inputPayload,
                Map.of()
        );

        WriterOutput output = agent.execute(context, new WriterInput("Platform publishing", null));

        assertEquals(2, output.platformPosts().size());
        assertTrue(output.platformPosts().get("X").codePointCount(
                0, output.platformPosts().get("X").length()) <= 8);
        assertEquals(output.bodyMarkdown(), output.platformPosts().get("WORDPRESS"));
    }
}
