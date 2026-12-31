package com.av.contentforge.publishers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class PublisherConfigurationServiceTest {

    private PublisherConfigurationService configurationService;
    private PublisherCredentialStore credentialStore;
    private JdbcClient jdbc;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:publisher-config-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        jdbc = JdbcClient.create(dataSource);
        jdbc.sql("""
                CREATE TABLE publisher_configs (
                    platform VARCHAR(40) PRIMARY KEY,
                    display_name VARCHAR(100) NOT NULL,
                    enabled BOOLEAN NOT NULL,
                    max_characters INT NOT NULL,
                    content_type VARCHAR(16) NOT NULL,
                    auth_type VARCHAR(24) NOT NULL DEFAULT 'NONE',
                    required_scopes VARCHAR(500),
                    api_base_url VARCHAR(1000),
                    credential_secret_ref VARCHAR(500),
                    generation_instructions VARCHAR(2000),
                    credential_ciphertext TEXT,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """).update();
        jdbc.sql("""
                INSERT INTO publisher_configs
                    (platform, display_name, enabled, max_characters, content_type, auth_type)
                VALUES ('X', 'X / Twitter', FALSE, 280, 'SOCIAL', 'OAUTH2')
                """).update();
        credentialStore = new EncryptedDatabasePublisherCredentialStore(
                jdbc,
                new ObjectMapper(),
                Base64.getEncoder().encodeToString(new byte[32])
        );
        configurationService = new PublisherConfigurationService(jdbc, List.of(), credentialStore);
    }

    @Test
    void doesNotTreatUnresolvedSecretReferencesAsConnectedCredentials() {
        var saved = configurationService.update(
                "x",
                true,
                280,
                "social",
                "OAUTH2",
                "tweet.write",
                "https://api.x.com",
                "vault://contentforge/publishers/x",
                "Write concise posts.",
                Map.of(),
                false
        );

        assertTrue(saved.enabled());
        assertFalse(saved.adapterAvailable());
        assertFalse(saved.credentialConfigured());
        assertEquals("vault://contentforge/publishers/x", saved.credentialSecretRef());
        Map<String, Object> profile = configurationService.generationProfiles(List.of(saved)).getFirst();
        assertEquals("X", profile.get("platform"));
        assertFalse(profile.containsKey("credentialSecretRef"));
        assertFalse(profile.containsKey("apiBaseUrl"));
    }

    @Test
    void rejectsRawCredentialValuesAndUnsafeApiUrls() {
        assertThrows(IllegalArgumentException.class, () -> configurationService.update(
                "X", true, 280, "SOCIAL", "OAUTH2", null, "https://api.x.com", "raw-api-key", null, Map.of(), false));
        assertThrows(IllegalArgumentException.class, () -> configurationService.update(
                "X", true, 280, "SOCIAL", "OAUTH2", null, "http://api.x.com", null, null, Map.of(), false));
    }

    @Test
    void onlyEnabledConfiguredPlatformsCanBeSelected() {
        assertThrows(IllegalArgumentException.class,
                () -> configurationService.resolveTargets(List.of("X")));
        configurationService.update("X", true, 280, "SOCIAL", "OAUTH2", null, null, null, null, Map.of(), false);
        assertEquals("X", configurationService.resolveTargets(List.of("x")).getFirst().platform());
    }

    @Test
    void encryptsPublisherCredentialsAndDoesNotReturnTheSecretInConfiguration() {
        var saved = configurationService.update(
                "X", true, 280, "SOCIAL", "OAUTH2", "tweet.write", "https://api.x.com",
                null, null, Map.of("accessToken", "test-token-value"), false);

        assertTrue(saved.credentialConfigured());
        assertFalse(saved.toString().contains("test-token-value"));
        assertEquals("test-token-value", credentialStore.resolve("X").get("accessToken"));
        String ciphertext = jdbc.sql("""
                SELECT credential_ciphertext FROM publisher_configs WHERE platform = 'X'
                """)
                .query(String.class)
                .single();
        assertFalse(ciphertext.contains("test-token-value"));
    }

    @Test
    void rejectsIncompleteProviderCredentials() {
        assertThrows(IllegalArgumentException.class, () -> configurationService.update(
                "LINKEDIN", true, 3000, "SOCIAL", "OAUTH2", "w_member_social",
                "https://api.linkedin.com", null, null, Map.of("accessToken", "only-token"), false));
    }

    @Test
    void requiresGhostToUseFullBlogArticleFormat() {
        assertThrows(IllegalArgumentException.class, () -> configurationService.update(
                "GHOST", true, 0, "SOCIAL", "API_KEY", null, null,
                null, null, Map.of(), false));
    }

    @Test
    void rejectsWrongAuthenticationTypeAndUntrustedFixedProviderHosts() {
        assertThrows(IllegalArgumentException.class, () -> configurationService.update(
                "X", true, 280, "SOCIAL", "API_KEY", null, "https://api.x.com",
                null, null, Map.of(), false));
        assertThrows(IllegalArgumentException.class, () -> configurationService.update(
                "X", true, 280, "SOCIAL", "OAUTH2", null, "https://attacker.example",
                null, null, Map.of(), false));
    }
}
