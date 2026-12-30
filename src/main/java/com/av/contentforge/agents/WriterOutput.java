package com.av.contentforge.agents;

import java.util.List;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record WriterOutput(
        String title,
        String slug,
        String bodyMarkdown,
        String socialCopy,
        List<String> citations,
        Map<String, String> platformPosts
) {
    public WriterOutput {
        citations = citations == null ? List.of() : List.copyOf(citations);
        platformPosts = platformPosts == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(platformPosts));
    }

    public WriterOutput(
            String title,
            String slug,
            String bodyMarkdown,
            String socialCopy,
            List<String> citations
    ) {
        this(title, slug, bodyMarkdown, socialCopy, citations, Map.of());
    }
}

