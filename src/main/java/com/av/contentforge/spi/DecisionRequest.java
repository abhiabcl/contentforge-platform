package com.av.contentforge.spi;

public record DecisionRequest(
        String action,
        String actorId,
        String notes,
        String platform,
        Integer expectedRevision
) {}