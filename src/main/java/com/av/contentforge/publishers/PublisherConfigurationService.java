package com.av.contentforge.publishers;

import com.av.contentforge.spi.PublisherAdapter;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PublisherConfigurationService {

    private static final List<String> DEFAULT_TARGETS = List.of("MOCK_BLOG");
    private static final int MAX_INSTRUCTION_LENGTH = 2_000;
    private static final int MAX_ALLOWED_CHARACTERS = 1_000_000;

    private final JdbcClient jdbc;
    private final Set<String> adapterPlatforms;
    private final PublisherCredentialStore credentialStore;

    public PublisherConfigurationService(
            JdbcClient jdbc,
            List<PublisherAdapter> adapters,
            PublisherCredentialStore credentialStore
    ) {
        this.jdbc = jdbc;
        this.credentialStore = credentialStore;
        this.adapterPlatforms = adapters.stream()
                .map(adapter -> normalizePlatform(adapter.platform()))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    public record PublisherConfiguration(
            String platform,
            String displayName,
            boolean enabled,
            int maxCharacters,
            String contentType,
            String authType,
            String requiredScopes,
            String apiBaseUrl,
            String credentialSecretRef,
            String generationInstructions,
            boolean credentialConfigured,
            boolean adapterAvailable
    ) {}

    public List<PublisherConfiguration> listAll() {
        return jdbc.sql("""
                SELECT platform, display_name, enabled, max_characters, content_type,
                       auth_type, required_scopes,
                       api_base_url, credential_secret_ref, generation_instructions,
                       (credential_ciphertext IS NOT NULL AND credential_ciphertext <> '') AS credentials_stored
                FROM publisher_configs
                ORDER BY display_name
                """)
                .query((rs, rowNum) -> {
                    String platform = rs.getString("platform");
                    return new PublisherConfiguration(
                            platform,
                            rs.getString("display_name"),
                            rs.getBoolean("enabled"),
                            rs.getInt("max_characters"),
                            rs.getString("content_type"),
                            rs.getString("auth_type"),
                            rs.getString("required_scopes"),
                            rs.getString("api_base_url"),
                            rs.getString("credential_secret_ref"),
                            rs.getString("generation_instructions"),
                            rs.getBoolean("credentials_stored")
                                    || "NONE".equals(rs.getString("auth_type")),
                            adapterPlatforms.contains(normalizePlatform(platform))
                    );
                })
                .list();
    }

    public List<PublisherConfiguration> listEnabledForGeneration() {
        return listAll().stream().filter(PublisherConfiguration::enabled).toList();
    }

    public List<PublisherConfiguration> resolveTargets(List<String> requestedPlatforms) {
        List<String> requested = requestedPlatforms == null || requestedPlatforms.isEmpty()
                ? DEFAULT_TARGETS
                : requestedPlatforms.stream()
                        .map(PublisherConfigurationService::normalizePlatform)
                        .distinct()
                        .toList();

        Map<String, PublisherConfiguration> enabled = new LinkedHashMap<>();
        for (PublisherConfiguration configuration : listEnabledForGeneration()) {
            enabled.put(normalizePlatform(configuration.platform()), configuration);
        }

        List<PublisherConfiguration> resolved = new ArrayList<>();
        for (String platform : requested) {
            PublisherConfiguration configuration = enabled.get(platform);
            if (configuration == null) {
                throw new IllegalArgumentException(
                        "Publisher is unknown or not enabled for content generation: " + platform);
            }
            resolved.add(configuration);
        }
        return List.copyOf(resolved);
    }

    public List<Map<String, Object>> generationProfiles(List<PublisherConfiguration> configurations) {
        return configurations.stream().map(configuration -> {
            Map<String, Object> profile = new LinkedHashMap<>();
            profile.put("platform", configuration.platform());
            profile.put("displayName", configuration.displayName());
            profile.put("maxCharacters", configuration.maxCharacters());
            profile.put("contentType", configuration.contentType());
            profile.put("generationInstructions", configuration.generationInstructions());
            return profile;
        }).toList();
    }

    @Transactional
    public PublisherConfiguration update(
            String platform,
            boolean enabled,
            int maxCharacters,
            String contentType,
            String authType,
            String requiredScopes,
            String apiBaseUrl,
            String credentialSecretRef,
            String generationInstructions,
            Map<String, String> newCredentials,
            boolean clearCredentials
    ) {
        String normalizedPlatform = normalizePlatform(platform);
        if (maxCharacters < 0 || maxCharacters > MAX_ALLOWED_CHARACTERS) {
            throw new IllegalArgumentException("Character limit must be between 0 and 1,000,000.");
        }

        String normalizedContentType = contentType == null
                ? ""
                : contentType.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("BLOG", "SOCIAL", "BOTH").contains(normalizedContentType)) {
            throw new IllegalArgumentException("Content type must be BLOG, SOCIAL, or BOTH.");
        }
        if ("GHOST".equals(normalizedPlatform) && !"BLOG".equals(normalizedContentType)) {
            throw new IllegalArgumentException("Ghost publication requires the full BLOG article format.");
        }
        String normalizedAuthType = authType == null
                ? ""
                : authType.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("NONE", "API_KEY", "OAUTH2", "APPLICATION_PASSWORD").contains(normalizedAuthType)) {
            throw new IllegalArgumentException("Authentication type must be NONE, API_KEY, OAUTH2, or APPLICATION_PASSWORD.");
        }
        validatePublisherAuthType(normalizedPlatform, normalizedAuthType);

        String normalizedApiBaseUrl = blankToNull(apiBaseUrl);
        validateApiBaseUrl(normalizedPlatform, normalizedApiBaseUrl);
        String normalizedSecretRef = blankToNull(credentialSecretRef);
        validateSecretReference(normalizedSecretRef);
        String normalizedScopes = blankToNull(requiredScopes);
        if (normalizedScopes != null && normalizedScopes.length() > 500) {
            throw new IllegalArgumentException("Required scopes cannot exceed 500 characters.");
        }
        String normalizedInstructions = blankToNull(generationInstructions);
        if (normalizedInstructions != null && normalizedInstructions.length() > MAX_INSTRUCTION_LENGTH) {
            throw new IllegalArgumentException(
                    "Generation instructions cannot exceed " + MAX_INSTRUCTION_LENGTH + " characters.");
        }

        int updated = jdbc.sql("""
                UPDATE publisher_configs
                SET enabled = :enabled,
                    max_characters = :maxCharacters,
                    content_type = :contentType,
                    auth_type = :authType,
                    required_scopes = :requiredScopes,
                    api_base_url = :apiBaseUrl,
                    credential_secret_ref = :secretRef,
                    generation_instructions = :instructions,
                    updated_at = now()
                WHERE platform = :platform
                """)
                .param("enabled", enabled)
                .param("maxCharacters", maxCharacters)
                .param("contentType", normalizedContentType)
                .param("authType", normalizedAuthType)
                .param("requiredScopes", normalizedScopes)
                .param("apiBaseUrl", normalizedApiBaseUrl)
                .param("secretRef", normalizedSecretRef)
                .param("instructions", normalizedInstructions)
                .param("platform", normalizedPlatform)
                .update();
        if (updated != 1) {
            throw new IllegalArgumentException("Unknown publisher configuration: " + normalizedPlatform);
        }
        if (clearCredentials) {
            credentialStore.clear(normalizedPlatform);
        } else if (newCredentials != null && !newCredentials.isEmpty()) {
            validateCredentials(normalizedPlatform, newCredentials);
            credentialStore.save(normalizedPlatform, newCredentials);
        }

        return listAll().stream()
                .filter(configuration -> configuration.platform().equals(normalizedPlatform))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Publisher configuration disappeared after update: " + normalizedPlatform));
    }

    private static void validateCredentials(String platform, Map<String, String> credentials) {
        Set<String> required = switch (platform) {
            case "X" -> Set.of("accessToken");
            case "LINKEDIN" -> Set.of("accessToken", "authorUrn");
            case "WORDPRESS" -> Set.of("username", "applicationPassword");
            case "GHOST" -> Set.of("adminApiKey");
            default -> throw new IllegalArgumentException(
                    "Encrypted credentials are not supported for publisher " + platform + ".");
        };
        if (!credentials.keySet().equals(required)
                || credentials.values().stream().anyMatch(value -> value == null || value.isBlank())) {
            throw new IllegalArgumentException(
                    "Provide all required credential fields for publisher " + platform + ".");
        }
        if ("GHOST".equals(platform) && !credentials.get("adminApiKey").matches("^[A-Za-z0-9_-]+:[A-Fa-f0-9]{64}$")) {
            throw new IllegalArgumentException("Ghost Admin API key must use the key-id:64-character-hex-secret format.");
        }
        if ("LINKEDIN".equals(platform)
                && !credentials.get("authorUrn").matches("^urn:li:(person|organization):[A-Za-z0-9-]+$")) {
            throw new IllegalArgumentException("LinkedIn author must be a person or organization URN.");
        }
    }

    private static String normalizePlatform(String platform) {
        if (platform == null || platform.isBlank()) {
            throw new IllegalArgumentException("Publisher platform is required.");
        }
        return platform.trim().toUpperCase(Locale.ROOT);
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static void validatePublisherAuthType(String platform, String authType) {
        String expectedAuthType = switch (platform) {
            case "X", "LINKEDIN" -> "OAUTH2";
            case "WORDPRESS" -> "APPLICATION_PASSWORD";
            case "GHOST" -> "API_KEY";
            case "MOCK_BLOG" -> "NONE";
            default -> authType;
        };
        if (!expectedAuthType.equals(authType)) {
            throw new IllegalArgumentException(
                    platform + " requires the " + expectedAuthType + " authentication method.");
        }
    }

    private static void validateApiBaseUrl(String platform, String value) {
        if (value == null) {
            return;
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("API base URL must be a valid absolute URL.", ex);
        }
        String scheme = uri.getScheme();
        if (!uri.isAbsolute()
                || uri.getHost() == null
                || !("https".equalsIgnoreCase(scheme)
                        || ("http".equalsIgnoreCase(scheme)
                                && ("localhost".equalsIgnoreCase(uri.getHost())
                                        || "127.0.0.1".equals(uri.getHost()))))
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "API base URL must be HTTPS (HTTP is allowed only for localhost) and cannot include credentials, query, or fragment.");
        }
        String expectedHost = switch (platform) {
            case "X" -> "api.x.com";
            case "LINKEDIN" -> "api.linkedin.com";
            default -> null;
        };
        if (expectedHost != null && !expectedHost.equalsIgnoreCase(uri.getHost())) {
            throw new IllegalArgumentException(platform + " API base URL must use " + expectedHost + ".");
        }
    }

    private static void validateSecretReference(String value) {
        if (value == null) {
            return;
        }
        if (!value.matches("(?i)^(vault|aws-secretsmanager|gcp-secret-manager|azure-keyvault)://.+")) {
            throw new IllegalArgumentException(
                    "Use a vault://, aws-secretsmanager://, gcp-secret-manager://, or azure-keyvault:// reference; never enter a secret value.");
        }
    }
}
