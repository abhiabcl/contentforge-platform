package com.av.contentforge.agents;

import java.util.List;

public record WriterOutput(
        String title,
        String slug,
        String bodyMarkdown,
        String socialCopy,
        List<String> citations
) {}

