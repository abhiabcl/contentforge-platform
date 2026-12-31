package com.av.contentforge.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class PromptBudgeterTest {

    private final PromptBudgeter budgeter = new PromptBudgeter();

    @Test
    void compactsOptionalContextAndPreservesRequiredReviewerFeedback() {
        String reviewerFeedback = "Add a practical example and preserve the original citations.";
        PromptBudgeter.BudgetedPrompt prompt = budgeter.fit(
                "System instructions.",
                List.of(
                        PromptBudgeter.Section.required("Topic", "Workflow observability"),
                        PromptBudgeter.Section.optional("Research context", "Research fact. ".repeat(300), 10),
                        PromptBudgeter.Section.required("Reviewer feedback", reviewerFeedback)
                ),
                100
        );

        assertTrue(prompt.compacted());
        assertTrue(prompt.userPrompt().contains("Workflow observability"));
        assertTrue(prompt.userPrompt().contains(reviewerFeedback));
        assertTrue(prompt.estimatedInputTokens() <= 100);
    }

    @Test
    void rejectsPromptsWhoseRequiredContentExceedsTheBudget() {
        PromptBudgeter.PromptBudgetExceededException exception = assertThrows(
                PromptBudgeter.PromptBudgetExceededException.class,
                () -> budgeter.fit(
                        "System instructions.",
                        List.of(PromptBudgeter.Section.required("Review comments", "Important. ".repeat(100))),
                        40
                )
        );

        assertTrue(exception.getMessage().contains("Increase the input budget"));
    }
}
