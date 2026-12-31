package com.av.contentforge.config;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class LlmSettingsService {
    private static final Logger log = LoggerFactory.getLogger(LlmSettingsService.class);
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final String CIPHERTEXT_VERSION = "v1:";
    private static final String AAD = "contentforge.llm.api-key";
    private static final int NONCE_SIZE_BYTES = 12;
    private static final int TAG_SIZE_BITS = 128;
    private static final int MAX_MODEL_LENGTH = 160;

    private final JdbcClient jdbc;
    private final ContentForgeAiProperties aiProperties;
    private final SecureRandom secureRandom = new SecureRandom();
    private final String encryptionKey;
    private final String bootstrapProvider;
    private final String bootstrapApiKey;
    private final String bootstrapEndpoint;
    private final String legacyBootstrapEndpoint;
    private final String bootstrapModel;
    private final String bootstrapResearchModel;
    private final String bootstrapWriterModel;
    private final String bootstrapCriticModel;
    private final int bootstrapMaxInputTokens;
    private final int bootstrapMaxOutputTokens;
    private final int bootstrapTimeoutSeconds;

    public LlmSettingsService(
            JdbcClient jdbc,
            ContentForgeAiProperties aiProperties,
            @Value("${contentforge.llm.credentials.encryption-key:}") String encryptionKey,
            @Value("${contentforge.llm.provider:openai-compatible}") String bootstrapProvider,
            @Value("${contentforge.llm.api-key:${spring.ai.openai.api-key:}}") String bootstrapApiKey,
            @Value("${contentforge.llm.endpoint-url:}") String bootstrapEndpoint,
            @Value("${spring.ai.openai.base-url:}") String legacyBootstrapEndpoint,
            @Value("${contentforge.llm.model:gpt-4o-mini}") String bootstrapModel,
            @Value("${contentforge.llm.research-model:${contentforge.llm.model:gpt-4o-mini}}")
            String bootstrapResearchModel,
            @Value("${contentforge.llm.writer-model:${contentforge.llm.model:gpt-4o-mini}}")
            String bootstrapWriterModel,
            @Value("${contentforge.llm.critic-model:${contentforge.llm.model:gpt-4o-mini}}")
            String bootstrapCriticModel,
            @Value("${contentforge.llm.max-input-tokens:500}") int bootstrapMaxInputTokens,
            @Value("${contentforge.llm.max-output-tokens:4096}") int bootstrapMaxOutputTokens,
            @Value("${contentforge.ai.call-timeout:240s}") Duration bootstrapTimeout
    ) {
        this.jdbc = jdbc;
        this.aiProperties = aiProperties;
        this.encryptionKey = encryptionKey;
        this.bootstrapProvider = bootstrapProvider;
        this.bootstrapApiKey = bootstrapApiKey;
        this.bootstrapEndpoint = bootstrapEndpoint;
        this.legacyBootstrapEndpoint = legacyBootstrapEndpoint;
        this.bootstrapModel = bootstrapModel;
        this.bootstrapResearchModel = bootstrapResearchModel;
        this.bootstrapWriterModel = bootstrapWriterModel;
        this.bootstrapCriticModel = bootstrapCriticModel;
        this.bootstrapMaxInputTokens = bootstrapMaxInputTokens;
        this.bootstrapMaxOutputTokens = bootstrapMaxOutputTokens;
        this.bootstrapTimeoutSeconds = Math.toIntExact(Math.max(5, Math.min(600, bootstrapTimeout.toSeconds())));
    }

    public LlmConfiguration currentForDisplay() {
        return activeConfiguration().orElseGet(this::defaultConfiguration);
    }

    public Optional<LlmConfiguration> activeConfiguration() {
        return activeVersion().map(this::configurationForVersion);
    }

    public LlmConfiguration configurationForProvider(String provider) {
        String normalizedProvider = normalizeProvider(provider);
        return latestVersionForProvider(normalizedProvider)
                .map(this::configurationForVersion)
                .orElseGet(() -> defaultConfiguration(normalizedProvider));
    }

    public LlmRuntimeConfiguration runtimeConfiguration(long version) {
        StoredConfiguration stored = loadVersion(version);
        return new LlmRuntimeConfiguration(stored.configuration(), decrypt(stored.encryptedApiKey()));
    }

    public boolean bootstrapCredentialConfigured() {
        return bootstrapApiKey != null && !bootstrapApiKey.isBlank();
    }

    @Transactional
    public LlmConfiguration save(LlmSettingsUpdate update) {
        validate(update);
        jdbc.sql("""
                SELECT COALESCE(active_version, 0)
                FROM llm_configuration_state
                WHERE singleton_id = 1
                FOR UPDATE
                """)
                .query(Long.class)
                .single();

        String provider = normalizeProvider(update.provider());
        Long providerVersion = latestVersionForProvider(provider).orElse(null);
        String oldCiphertext = providerVersion == null ? null : encryptedApiKey(providerVersion);
        if (oldCiphertext != null) {
            decrypt(oldCiphertext);
        }
        String normalizedApiKey = trimToNull(update.apiKey());
        if (normalizedApiKey != null && update.clearApiKey()) {
            throw new IllegalArgumentException("Enter a new API key or request credential removal, not both.");
        }

        String ciphertext;
        if (normalizedApiKey != null) {
            ciphertext = encrypt(normalizedApiKey);
        } else if (update.clearApiKey()) {
            ciphertext = null;
        } else if (providerVersion != null) {
            ciphertext = oldCiphertext;
        } else if (!provider.equals(normalizeProvider(bootstrapProvider))) {
            ciphertext = null;
        } else {
            ciphertext = trimToNull(bootstrapApiKey) == null ? null : encrypt(bootstrapApiKey.trim());
        }

        GeneratedKeyHolder keyHolder = new GeneratedKeyHolder();
        int inserted = jdbc.sql("""
                INSERT INTO llm_configuration_versions (
                    provider, endpoint_url, encrypted_api_key,
                    research_model, writer_model, critic_model,
                    temperature, top_p, max_tokens, max_input_tokens, request_timeout_seconds,
                    max_retries, max_revisions, max_run_cost_usd
                ) VALUES (
                    :provider, :endpointUrl, :encryptedApiKey,
                    :researchModel, :writerModel, :criticModel,
                    :temperature, :topP, :maxTokens, :maxInputTokens, :requestTimeoutSeconds,
                    :maxRetries, :maxRevisions, :maxRunCostUsd
                )
                """)
                .param("provider", provider)
                .param("endpointUrl", normalizeEndpoint(update.endpointUrl()))
                .param("encryptedApiKey", ciphertext)
                .param("researchModel", update.researchModel().trim())
                .param("writerModel", update.writerModel().trim())
                .param("criticModel", update.criticModel().trim())
                .param("temperature", update.temperature())
                .param("topP", update.topP())
                .param("maxTokens", update.maxTokens())
                .param("maxInputTokens", update.maxInputTokens())
                .param("requestTimeoutSeconds", update.requestTimeoutSeconds())
                .param("maxRetries", update.maxRetries())
                .param("maxRevisions", update.maxRevisions())
                .param("maxRunCostUsd", update.maxRunCostUsd())
                .update(keyHolder, "version");
        if (inserted != 1 || keyHolder.getKey() == null) {
            throw new IllegalStateException("Could not determine the new LLM configuration version.");
        }
        long version = keyHolder.getKey().longValue();

        jdbc.sql("""
                UPDATE llm_configuration_state
                SET active_version = :version
                WHERE singleton_id = 1
                """)
                .param("version", version)
                .update();

        LlmConfiguration saved = configurationForVersion(version);
        Runnable logSave = () -> log.info(
                "llm.settings.saved version={} provider={} endpoint={} models=[research={},writer={},critic={}] credentialConfigured={}",
                saved.version(),
                saved.provider(),
                saved.endpointUrl(),
                saved.researchModel(),
                saved.writerModel(),
                saved.criticModel(),
                saved.credentialConfigured());
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    logSave.run();
                }
            });
        } else {
            logSave.run();
        }
        return saved;
    }

    private Optional<Long> activeVersion() {
        return jdbc.sql("""
                SELECT COALESCE(active_version, 0)
                FROM llm_configuration_state
                WHERE singleton_id = 1
                """)
                .query(Long.class)
                .optional()
                .filter(version -> version > 0);
    }

    private Optional<Long> latestVersionForProvider(String provider) {
        return jdbc.sql("""
                SELECT version
                FROM llm_configuration_versions
                WHERE provider = :provider
                ORDER BY version DESC
                LIMIT 1
                """)
                .param("provider", provider)
                .query(Long.class)
                .optional();
    }

    private LlmConfiguration configurationForVersion(long version) {
        return loadVersion(version).configuration();
    }

    private StoredConfiguration loadVersion(long version) {
        return jdbc.sql("""
                SELECT version, provider, endpoint_url, encrypted_api_key,
                       research_model, writer_model, critic_model,
                       temperature, top_p, max_tokens, max_input_tokens, request_timeout_seconds,
                       max_retries, max_revisions, max_run_cost_usd
                FROM llm_configuration_versions
                WHERE version = :version
                """)
                .param("version", version)
                .query((rs, rowNum) -> {
                    String ciphertext = rs.getString("encrypted_api_key");
                    return new StoredConfiguration(
                            new LlmConfiguration(
                                    rs.getLong("version"),
                                    rs.getString("provider"),
                                    rs.getString("endpoint_url"),
                                    rs.getString("research_model"),
                                    rs.getString("writer_model"),
                                    rs.getString("critic_model"),
                                    rs.getDouble("temperature"),
                                    rs.getDouble("top_p"),
                                    rs.getInt("max_tokens"),
                                    rs.getInt("max_input_tokens"),
                                    rs.getInt("request_timeout_seconds"),
                                    rs.getInt("max_retries"),
                                    rs.getInt("max_revisions"),
                                    rs.getBigDecimal("max_run_cost_usd"),
                                    ciphertext != null && !ciphertext.isBlank()
                            ),
                            ciphertext
                    );
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("LLM configuration version not found: " + version));
    }

    private String encryptedApiKey(long version) {
        return jdbc.sql("""
                SELECT encrypted_api_key
                FROM llm_configuration_versions
                WHERE version = :version
                """)
                .param("version", version)
                .query(String.class)
                .optional()
                .orElse(null);
    }

    private LlmConfiguration defaultConfiguration() {
        return defaultConfiguration(normalizeProvider(bootstrapProvider));
    }

    private LlmConfiguration defaultConfiguration(String provider) {
        ContentForgeAiProperties.Budgets budgets = aiProperties.budgets();
        ContentForgeAiProperties.Timeouts timeouts = aiProperties.timeouts();
        boolean usesBootstrapDefaults = provider.equals(normalizeProvider(bootstrapProvider));
        String endpoint = usesBootstrapDefaults ? trimToNull(bootstrapEndpoint) : null;
        if (endpoint == null && "gemini-interactions".equals(provider)) {
            endpoint = "https://generativelanguage.googleapis.com/v1beta/interactions";
        }
        if (endpoint == null && usesBootstrapDefaults) {
            endpoint = trimToNull(legacyBootstrapEndpoint);
        }
        String defaultModel = usesBootstrapDefaults ? trimToNull(bootstrapModel) : null;
        if (defaultModel == null) {
            defaultModel = "gemini-interactions".equals(provider) ? "gemini-4-hydrogen" : "gpt-4o-mini";
        }
        String researchModel = usesBootstrapDefaults ? trimToNull(bootstrapResearchModel) : null;
        String writerModel = usesBootstrapDefaults ? trimToNull(bootstrapWriterModel) : null;
        String criticModel = usesBootstrapDefaults ? trimToNull(bootstrapCriticModel) : null;
        return new LlmConfiguration(
                0,
                provider,
                endpoint == null
                        ? ("gemini-interactions".equals(provider)
                                ? "https://generativelanguage.googleapis.com/v1beta/interactions"
                                : "https://api.openai.com/v1")
                        : endpoint,
                researchModel == null ? defaultModel : researchModel,
                writerModel == null ? defaultModel : writerModel,
                criticModel == null ? defaultModel : criticModel,
                0.2,
                1.0,
                bootstrapMaxOutputTokens,
                bootstrapMaxInputTokens,
                bootstrapTimeoutSeconds,
                Math.max(0, Math.min(5, timeouts.maxRetries())),
                Math.max(0, Math.min(20, budgets.maxRevisions())),
                budgets.maxRunCostUsd(),
                usesBootstrapDefaults && bootstrapCredentialConfigured()
        );
    }

    private void validate(LlmSettingsUpdate update) {
        if (update == null) {
            throw new IllegalArgumentException("LLM settings are required.");
        }
        normalizeProvider(update.provider());
        normalizeEndpoint(update.endpointUrl());
        validateModel(update.researchModel(), "Research");
        validateModel(update.writerModel(), "Writer");
        validateModel(update.criticModel(), "Critic");
        if (!Double.isFinite(update.temperature()) || update.temperature() < 0 || update.temperature() > 2) {
            throw new IllegalArgumentException("Temperature must be between 0 and 2.");
        }
        if (!Double.isFinite(update.topP()) || update.topP() < 0 || update.topP() > 1) {
            throw new IllegalArgumentException("Top-p must be between 0 and 1.");
        }
        if (update.maxTokens() < 1 || update.maxTokens() > 100_000) {
            throw new IllegalArgumentException("Maximum response tokens must be between 1 and 100,000.");
        }
        if (update.maxInputTokens() < 1 || update.maxInputTokens() > 100_000) {
            throw new IllegalArgumentException("Maximum estimated input tokens must be between 1 and 100,000.");
        }
        if (update.requestTimeoutSeconds() < 5 || update.requestTimeoutSeconds() > 600) {
            throw new IllegalArgumentException("Request timeout must be between 5 and 600 seconds.");
        }
        if (update.maxRetries() < 0 || update.maxRetries() > 5) {
            throw new IllegalArgumentException("Retries must be between 0 and 5.");
        }
        if (update.maxRevisions() < 0 || update.maxRevisions() > 20) {
            throw new IllegalArgumentException("Maximum revisions must be between 0 and 20.");
        }
        if (update.maxRunCostUsd() != null
                && (update.maxRunCostUsd().compareTo(BigDecimal.ZERO) < 0
                        || update.maxRunCostUsd().compareTo(new BigDecimal("10000")) > 0)) {
            throw new IllegalArgumentException("Maximum run cost must be between 0 and 10,000 USD.");
        }
        if (update.apiKey() != null && update.apiKey().length() > 4000) {
            throw new IllegalArgumentException("API key cannot exceed 4,000 characters.");
        }
    }

    private static void validateModel(String model, String role) {
        if (model == null || model.isBlank() || model.trim().length() > MAX_MODEL_LENGTH
                || model.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(role + " model name is required and must be at most 160 characters.");
        }
    }

    private static String normalizeProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            throw new IllegalArgumentException("Select an LLM provider.");
        }
        String normalized = provider.trim().toLowerCase(java.util.Locale.ROOT);
        if (!normalized.equals("openai-compatible") && !normalized.equals("gemini-interactions")) {
            throw new IllegalArgumentException("Provider must be openai-compatible or gemini-interactions.");
        }
        return normalized;
    }

    private static String normalizeEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank() || endpoint.trim().length() > 1000) {
            throw new IllegalArgumentException("An LLM provider endpoint URL is required.");
        }
        String normalized = endpoint.trim().replaceAll("/+$", "");
        URI uri;
        try {
            uri = URI.create(normalized);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Endpoint URL must be a valid absolute URL.", ex);
        }
        String scheme = uri.getScheme();
        boolean localHttp = "http".equalsIgnoreCase(scheme)
                && uri.getHost() != null
                && ("localhost".equalsIgnoreCase(uri.getHost()) || "127.0.0.1".equals(uri.getHost()));
        if (!uri.isAbsolute()
                || uri.getHost() == null
                || !("https".equalsIgnoreCase(scheme) || localHttp)
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "Endpoint URL must use HTTPS (HTTP is allowed only for localhost) and cannot include credentials, query, or fragment.");
        }
        return normalized;
    }

    private String encrypt(String plaintext) {
        try {
            byte[] nonce = new byte[NONCE_SIZE_BYTES];
            secureRandom.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey(), new GCMParameterSpec(TAG_SIZE_BITS, nonce));
            cipher.updateAAD(AAD.getBytes(StandardCharsets.UTF_8));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] payload = ByteBuffer.allocate(nonce.length + encrypted.length)
                    .put(nonce)
                    .put(encrypted)
                    .array();
            return CIPHERTEXT_VERSION + Base64.getEncoder().encodeToString(payload);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Could not encrypt the LLM API credential.", ex);
        }
    }

    private String decrypt(String ciphertext) {
        if (ciphertext == null || ciphertext.isBlank()) {
            return null;
        }
        if (!ciphertext.startsWith(CIPHERTEXT_VERSION)) {
            throw new IllegalStateException("Unsupported encrypted LLM credential format.");
        }
        try {
            byte[] payload = Base64.getDecoder().decode(ciphertext.substring(CIPHERTEXT_VERSION.length()));
            if (payload.length <= NONCE_SIZE_BYTES) {
                throw new IllegalStateException("Encrypted LLM credential is invalid.");
            }
            ByteBuffer buffer = ByteBuffer.wrap(payload);
            byte[] nonce = new byte[NONCE_SIZE_BYTES];
            buffer.get(nonce);
            byte[] encrypted = new byte[buffer.remaining()];
            buffer.get(encrypted);
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, encryptionKey(), new GCMParameterSpec(TAG_SIZE_BITS, nonce));
            cipher.updateAAD(AAD.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "Could not decrypt the LLM API credential; verify the configured encryption key.", ex);
        }
    }

    private SecretKeySpec encryptionKey() {
        if (encryptionKey == null || encryptionKey.isBlank()) {
            throw new IllegalStateException(
                    "Set LLM_CREDENTIALS_ENCRYPTION_KEY to a base64-encoded 32-byte key before saving an API credential.");
        }
        try {
            byte[] key = Base64.getDecoder().decode(encryptionKey.trim());
            if (key.length != 32) {
                throw new IllegalStateException(
                        "LLM_CREDENTIALS_ENCRYPTION_KEY must decode to exactly 32 bytes.");
            }
            return new SecretKeySpec(key, "AES");
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("LLM_CREDENTIALS_ENCRYPTION_KEY must be valid base64.", ex);
        }
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private record StoredConfiguration(LlmConfiguration configuration, String encryptedApiKey) {}
}
