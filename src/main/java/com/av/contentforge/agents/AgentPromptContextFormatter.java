package com.av.contentforge.agents;

import java.util.List;
import java.util.Map;
import java.util.Objects;

final class AgentPromptContextFormatter {
    private AgentPromptContextFormatter() {}

    static String research(Object value) {
        if (value instanceof ResearchOutput output) {
            return formatResearch(output.topic(), output.sources());
        }
        if (value instanceof Map<?, ?> map) {
            Object rawSources = map.get("sources");
            List<?> sources = rawSources instanceof List<?> list ? list : List.of();
            return formatResearch(text(map.get("topic")), sources);
        }
        return value == null ? "" : value.toString();
    }

    static String draft(Object value) {
        if (value instanceof WriterOutput output) {
            return formatDraft(
                    output.title(),
                    output.bodyMarkdown(),
                    output.citations(),
                    output.platformPosts()
            );
        }
        if (value instanceof Map<?, ?> map) {
            return formatDraft(
                    text(map.get("title")),
                    text(map.get("bodyMarkdown")),
                    map.get("citations"),
                    map.get("platformPosts")
            );
        }
        return value == null ? "" : value.toString();
    }

    private static String formatResearch(String topic, List<?> sources) {
        StringBuilder text = new StringBuilder();
        append(text, "Topic", topic);
        for (Object source : sources) {
            if (source instanceof SourceItem item) {
                appendSource(text, item.id(), item.summary(), item.url());
            } else if (source instanceof Map<?, ?> map) {
                appendSource(text, text(map.get("id")), text(map.get("summary")), text(map.get("url")));
            } else if (source != null) {
                append(text, "Source", source.toString());
            }
        }
        return text.toString();
    }

    private static void appendSource(StringBuilder target, Object id, String summary, String url) {
        if ((summary == null || summary.isBlank()) && (url == null || url.isBlank())) {
            return;
        }
        if (!target.isEmpty()) {
            target.append('\n');
        }
        target.append("- ");
        if (id != null) {
            target.append(id).append(": ");
        }
        target.append(Objects.toString(summary, ""));
        if (url != null && !url.isBlank()) {
            target.append(" (").append(url).append(')');
        }
    }

    private static String formatDraft(String title, String body, Object citations, Object platformPosts) {
        StringBuilder text = new StringBuilder();
        append(text, "Title", title);
        append(text, "Body", body);
        if (citations instanceof List<?> list && !list.isEmpty()) {
            append(text, "Citations", String.join(", ", list.stream()
                    .filter(Objects::nonNull)
                    .map(Object::toString)
                    .toList()));
        }
        if (platformPosts instanceof Map<?, ?> map && !map.isEmpty()) {
            append(text, "Platform posts", map.toString());
        }
        return text.toString();
    }

    private static void append(StringBuilder target, String label, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (!target.isEmpty()) {
            target.append('\n');
        }
        target.append(label).append(": ").append(value.trim());
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }
}
