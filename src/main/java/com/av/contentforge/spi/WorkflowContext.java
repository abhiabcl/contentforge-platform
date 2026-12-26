package com.av.contentforge.spi;

import java.util.Map;
import java.util.UUID;

public record WorkflowContext(
        UUID runId,
        String tenantId,
        UUID brandProfileId,
        int brandProfileVersion,
        int activeRevision,
        Map<String, Object> inputPayload,
        Map<String, Object> priorArtifacts
) {}

