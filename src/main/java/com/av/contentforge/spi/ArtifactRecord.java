package com.av.contentforge.spi;

import java.util.Map;
import java.util.UUID;

public record ArtifactRecord(
        UUID id,
        UUID runId,
        int revision,
        String stepName,
        String schemaVersion,
        UUID parentArtifactId,
        Integer sourceRevision,
        String feedbackNotes,
        Map<String, Object> payload
) {}