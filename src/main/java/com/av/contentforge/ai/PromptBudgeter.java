package com.av.contentforge.ai;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class PromptBudgeter {
    private static final double ESTIMATED_BYTES_PER_TOKEN = 3.5;
    private static final int REQUEST_OVERHEAD_RESERVE = 32;
    private static final String TRUNCATION_MARKER = "\n[context compacted to fit the configured prompt budget]\n";

    public record Section(String name, String content, boolean required, int priority) {
        public Section {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Prompt section name is required.");
            }
            content = content == null ? "" : content;
        }

        public static Section required(String name, String content) {
            return new Section(name, content, true, Integer.MAX_VALUE);
        }

        public static Section optional(String name, String content, int priority) {
            return new Section(name, content, false, priority);
        }
    }

    public record BudgetedPrompt(String systemPrompt, String userPrompt, int estimatedInputTokens, boolean compacted) {}

    public BudgetedPrompt fit(
            String systemPrompt,
            List<Section> sections,
            int maxInputTokens
    ) {
        if (systemPrompt == null || systemPrompt.isBlank()) {
            throw new IllegalArgumentException("A system prompt is required.");
        }
        if (maxInputTokens < 1) {
            throw new IllegalArgumentException("The input token budget must be positive.");
        }

        List<MutableSection> mutableSections = new ArrayList<>();
        for (Section section : sections) {
            mutableSections.add(new MutableSection(section));
        }

        String renderedSystem = systemPrompt.trim();
        String renderedUser = render(mutableSections);
        int estimated = estimateInputTokens(renderedSystem, renderedUser);
        boolean compacted = false;

        while (estimated > maxInputTokens) {
            int currentEstimate = estimated;
            MutableSection candidate = mutableSections.stream()
                    .filter(section -> !section.required && !section.content.isBlank())
                    .min(Comparator.comparingInt((MutableSection section) -> section.priority)
                            .thenComparingInt(section -> -section.content.length()))
                    .orElseThrow(() -> new PromptBudgetExceededException(
                            "Required prompt content is estimated at " + currentEstimate
                                    + " tokens, above the configured limit of " + maxInputTokens
                                    + ". Increase the input budget or shorten the topic/reviewer feedback."));

            int excessTokens = estimated - maxInputTokens;
            int targetBytes = Math.max(0,
                    utf8Length(candidate.content) - (int) Math.ceil(excessTokens * ESTIMATED_BYTES_PER_TOKEN));
            int targetChars = Math.max(0, (int) Math.floor(targetBytes * 0.9));
            String compactedContent = truncate(candidate.content, targetChars);
            if (compactedContent.equals(candidate.content)) {
                compactedContent = "";
            }
            candidate.content = compactedContent;
            compacted = true;
            renderedUser = render(mutableSections);
            estimated = estimateInputTokens(renderedSystem, renderedUser);
        }

        return new BudgetedPrompt(renderedSystem, renderedUser, estimated, compacted);
    }

    public int estimateInputTokens(String systemPrompt, String userPrompt) {
        int promptBytes = utf8Length(systemPrompt) + utf8Length(userPrompt);
        return (int) Math.ceil(promptBytes / ESTIMATED_BYTES_PER_TOKEN) + REQUEST_OVERHEAD_RESERVE;
    }

    private static String render(List<MutableSection> sections) {
        StringBuilder prompt = new StringBuilder();
        for (MutableSection section : sections) {
            if (section.content.isBlank()) {
                continue;
            }
            if (!prompt.isEmpty()) {
                prompt.append("\n\n");
            }
            prompt.append(section.name).append(":\n").append(section.content.trim());
        }
        return prompt.toString();
    }

    private static String truncate(String value, int targetChars) {
        if (targetChars <= TRUNCATION_MARKER.length()) {
            return "";
        }
        if (targetChars >= value.length()) {
            return value;
        }
        int retainedChars = targetChars - TRUNCATION_MARKER.length();
        int headChars = (retainedChars * 2) / 3;
        int tailChars = retainedChars - headChars;
        int headEnd = safeBoundary(value, headChars);
        int tailStart = safeBoundary(value, Math.max(headEnd, value.length() - tailChars));
        return value.substring(0, headEnd) + TRUNCATION_MARKER + value.substring(tailStart);
    }

    private static int safeBoundary(String value, int index) {
        int bounded = Math.max(0, Math.min(index, value.length()));
        if (bounded > 0 && bounded < value.length()
                && Character.isHighSurrogate(value.charAt(bounded - 1))
                && Character.isLowSurrogate(value.charAt(bounded))) {
            return bounded - 1;
        }
        return bounded;
    }

    private static int utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static final class MutableSection {
        private final String name;
        private final boolean required;
        private final int priority;
        private String content;

        private MutableSection(Section section) {
            this.name = section.name();
            this.required = section.required();
            this.priority = section.priority();
            this.content = section.content();
        }
    }

    public static final class PromptBudgetExceededException extends RuntimeException {
        public PromptBudgetExceededException(String message) {
            super(message);
        }
    }
}
