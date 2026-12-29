package com.av.contentforge.agents;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record ResearchInput(String topicDescription) {}
