package com.av.contentforge.publishers;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PublisherApiConfigurationRepository {
    private final JdbcClient jdbc;

    public PublisherApiConfigurationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public String requireEnabledBaseUrl(String platform) {
        PublisherApiSettings settings = jdbc.sql("""
                SELECT enabled, api_base_url
                FROM publisher_configs
                WHERE platform = :platform
                """)
                .param("platform", platform)
                .query((rs, rowNum) -> new PublisherApiSettings(
                        rs.getBoolean("enabled"),
                        rs.getString("api_base_url")
                ))
                .optional()
                .orElseThrow(() -> new IllegalStateException(
                        "Publisher is not configured: " + platform));
        if (!settings.enabled()) {
            throw new IllegalStateException("Publisher is disabled: " + platform);
        }
        return settings.baseUrl();
    }

    private record PublisherApiSettings(boolean enabled, String baseUrl) {}
}
