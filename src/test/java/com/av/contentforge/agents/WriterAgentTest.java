package com.av.contentforge.agents;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.av.contentforge.spi.WorkflowContext;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.ai.chat.client.ChatClient;

class WriterAgentTest {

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
}
