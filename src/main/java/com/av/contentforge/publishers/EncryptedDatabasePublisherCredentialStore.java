package com.av.contentforge.publishers;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class EncryptedDatabasePublisherCredentialStore implements PublisherCredentialStore {
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final String CIPHERTEXT_VERSION = "v1:";
    private static final int NONCE_SIZE_BYTES = 12;
    private static final int TAG_SIZE_BITS = 128;
    private static final TypeReference<Map<String, String>> CREDENTIALS_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final SecureRandom secureRandom = new SecureRandom();
    private final String encodedEncryptionKey;

    public EncryptedDatabasePublisherCredentialStore(
            JdbcClient jdbc,
            ObjectMapper objectMapper,
            @Value("${contentforge.publishers.credentials.encryption-key:}") String encodedEncryptionKey
    ) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.encodedEncryptionKey = encodedEncryptionKey;
    }

    @Override
    public void save(String platform, Map<String, String> credentials) {
        if (credentials == null || credentials.isEmpty()
                || credentials.values().stream().anyMatch(value -> value == null || value.isBlank())) {
            throw new IllegalArgumentException("Complete publisher credentials are required.");
        }
        try {
            byte[] plaintext = objectMapper.writeValueAsBytes(new LinkedHashMap<>(credentials));
            byte[] nonce = new byte[NONCE_SIZE_BYTES];
            secureRandom.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey(), new GCMParameterSpec(TAG_SIZE_BITS, nonce));
            cipher.updateAAD(platform.getBytes(StandardCharsets.UTF_8));
            byte[] encrypted = cipher.doFinal(plaintext);
            byte[] payload = ByteBuffer.allocate(nonce.length + encrypted.length)
                    .put(nonce)
                    .put(encrypted)
                    .array();
            int updated = jdbc.sql("""
                    UPDATE publisher_configs
                    SET credential_ciphertext = :ciphertext, updated_at = now()
                    WHERE platform = :platform
                    """)
                    .param("ciphertext", CIPHERTEXT_VERSION + Base64.getEncoder().encodeToString(payload))
                    .param("platform", platform)
                    .update();
            if (updated != 1) {
                throw new IllegalArgumentException("Unknown publisher configuration: " + platform);
            }
        } catch (GeneralSecurityException | java.io.IOException ex) {
            throw new IllegalStateException("Could not encrypt publisher credentials.", ex);
        }
    }

    @Override
    public Map<String, String> resolve(String platform) {
        String ciphertext = jdbc.sql("""
                SELECT credential_ciphertext
                FROM publisher_configs
                WHERE platform = :platform
                """)
                .param("platform", platform)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Unknown publisher configuration: " + platform));
        if (ciphertext == null || ciphertext.isBlank()) {
            throw new IllegalStateException("Credentials are not configured for publisher " + platform + ".");
        }
        if (!ciphertext.startsWith(CIPHERTEXT_VERSION)) {
            throw new IllegalStateException("Unsupported encrypted credential format for publisher " + platform + ".");
        }

        try {
            byte[] payload = Base64.getDecoder().decode(ciphertext.substring(CIPHERTEXT_VERSION.length()));
            if (payload.length <= NONCE_SIZE_BYTES) {
                throw new IllegalStateException("Encrypted credentials are invalid for publisher " + platform + ".");
            }
            ByteBuffer buffer = ByteBuffer.wrap(payload);
            byte[] nonce = new byte[NONCE_SIZE_BYTES];
            buffer.get(nonce);
            byte[] encrypted = new byte[buffer.remaining()];
            buffer.get(encrypted);

            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, encryptionKey(), new GCMParameterSpec(TAG_SIZE_BITS, nonce));
            cipher.updateAAD(platform.getBytes(StandardCharsets.UTF_8));
            byte[] plaintext = cipher.doFinal(encrypted);
            return Map.copyOf(objectMapper.readValue(plaintext, CREDENTIALS_TYPE));
        } catch (GeneralSecurityException | java.io.IOException | IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "Could not decrypt publisher credentials; verify the configured encryption key.", ex);
        }
    }

    @Override
    public boolean hasCredentials(String platform) {
        return jdbc.sql("""
                SELECT credential_ciphertext
                FROM publisher_configs
                WHERE platform = :platform
                """)
                .param("platform", platform)
                .query(String.class)
                .optional()
                .map(value -> value != null && !value.isBlank())
                .orElse(false);
    }

    @Override
    public void clear(String platform) {
        int updated = jdbc.sql("""
                UPDATE publisher_configs
                SET credential_ciphertext = NULL, updated_at = now()
                WHERE platform = :platform
                """)
                .param("platform", platform)
                .update();
        if (updated != 1) {
            throw new IllegalArgumentException("Unknown publisher configuration: " + platform);
        }
    }

    private SecretKeySpec encryptionKey() {
        if (encodedEncryptionKey == null || encodedEncryptionKey.isBlank()) {
            throw new IllegalStateException(
                    "Set PUBLISHER_CREDENTIALS_ENCRYPTION_KEY to a base64-encoded 32-byte key.");
        }
        try {
            byte[] key = Base64.getDecoder().decode(encodedEncryptionKey.trim());
            if (key.length != 32) {
                throw new IllegalStateException(
                        "PUBLISHER_CREDENTIALS_ENCRYPTION_KEY must decode to exactly 32 bytes.");
            }
            return new SecretKeySpec(key, "AES");
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "PUBLISHER_CREDENTIALS_ENCRYPTION_KEY must be valid base64.", ex);
        }
    }
}
