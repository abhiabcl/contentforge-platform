package com.av.contentforge.config;

public final class LlmRuntimeConfiguration {
    private final LlmConfiguration configuration;
    private final String apiKey;

    LlmRuntimeConfiguration(LlmConfiguration configuration, String apiKey) {
        this.configuration = configuration;
        this.apiKey = apiKey;
    }

    public LlmConfiguration configuration() {
        return configuration;
    }

    public String apiKey() {
        return apiKey;
    }

    @Override
    public String toString() {
        return "LlmRuntimeConfiguration[configuration=" + configuration + ", apiKey=[redacted]]";
    }
}
