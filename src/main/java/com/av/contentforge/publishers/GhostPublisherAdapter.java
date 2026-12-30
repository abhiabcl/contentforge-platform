package com.av.contentforge.publishers;

import com.av.contentforge.spi.PublishRequest;
import com.av.contentforge.spi.PublishResult;
import com.av.contentforge.spi.PublisherAdapter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Component
public class GhostPublisherAdapter implements PublisherAdapter {
    private static final Logger log = LoggerFactory.getLogger(GhostPublisherAdapter.class);

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final PublisherCredentialStore credentialStore;
    private final PublisherApiConfigurationRepository apiConfigurations;
    private final String fallbackBaseUrl;

    public GhostPublisherAdapter(
            @Qualifier("publisherRestClient") RestClient restClient,
            ObjectMapper objectMapper,
            PublisherCredentialStore credentialStore,
            PublisherApiConfigurationRepository apiConfigurations,
            @Value("${contentforge.ghost.base-url:https://example.com}") String fallbackBaseUrl
    ) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.credentialStore = credentialStore;
        this.apiConfigurations = apiConfigurations;
        this.fallbackBaseUrl = fallbackBaseUrl;
    }

    @Override
    public String platform() {
        return "GHOST";
    }

    @Override
    public PublishResult publish(PublishRequest request) {
        String html = PublisherAdapterSupport.markdownToHtml(
                PublisherAdapterSupport.requireContent(request));
        String adminApiKey = credentialStore.resolve(platform()).get("adminApiKey");
        String baseUrl = PublisherAdapterSupport.baseUrl(
                apiConfigurations.requireEnabledBaseUrl(platform()),
                fallbackBaseUrl
        );
        String authorization = "Ghost " + createToken(adminApiKey);
        Map<String, Object> payload = Map.of(
                "posts", new Object[] {Map.of(
                        "title", request.title() == null || request.title().isBlank()
                                ? "Untitled"
                                : request.title(),
                        "html", html,
                        "status", "published"
                )}
        );

        try {
            Map<String, Object> response = restClient.post()
                    .uri(URI.create(baseUrl + "/ghost/api/admin/posts/?source=html"))
                    .headers(headers -> {
                        headers.set("Authorization", authorization);
                        headers.set("Accept-Version", "v5.0");
                    })
                    .body(payload)
                    .retrieve()
                    .body(PublisherAdapterSupport.MAP_BODY_TYPE);
            Object rawPosts = response == null ? null : response.get("posts");
            Object rawPost = rawPosts instanceof java.util.List<?> posts && !posts.isEmpty()
                    ? posts.get(0)
                    : null;
            Map<?, ?> post = rawPost instanceof Map<?, ?> postMap ? postMap : null;
            String postId = PublisherAdapterSupport.extractJsonText(post, "id");
            String externalUrl = PublisherAdapterSupport.extractJsonText(post, "url");
            if (postId == null || postId.isBlank()) {
                throw new IllegalStateException("Ghost API response did not contain a post ID.");
            }
            return new PublishResult(true, postId, externalUrl, null);
        } catch (RestClientResponseException ex) {
            log.warn("publisher.publish.failed platform=GHOST status={} runId={}",
                    ex.getStatusCode().value(), request.runId());
            return PublisherAdapterSupport.httpFailure(platform(), ex);
        }
    }

    private String createToken(String adminApiKey) {
        if (adminApiKey == null || !adminApiKey.matches("^[A-Za-z0-9_-]+:[A-Fa-f0-9]{64}$")) {
            throw new IllegalStateException("Ghost Admin API key must use the key-id:64-character-hex-secret format.");
        }
        String[] parts = adminApiKey.split(":", 2);
        String header = encodeJson(Map.of("alg", "HS256", "kid", parts[0], "typ", "JWT"));
        long issuedAt = Instant.now().getEpochSecond();
        String claims = encodeJson(Map.of(
                "iat", issuedAt,
                "exp", issuedAt + 300,
                "aud", "/admin/"
        ));
        String unsignedToken = header + "." + claims;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(HexFormat.of().parseHex(parts[1]), "HmacSHA256"));
            String signature = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(unsignedToken.getBytes(StandardCharsets.UTF_8)));
            return unsignedToken + "." + signature;
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException("Could not sign Ghost Admin API token.", ex);
        }
    }

    private String encodeJson(Map<String, Object> value) {
        try {
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(objectMapper.writeValueAsBytes(value));
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("Could not serialize Ghost Admin API token.", ex);
        }
    }
}
