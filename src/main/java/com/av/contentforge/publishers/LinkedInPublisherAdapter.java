package com.av.contentforge.publishers;

import com.av.contentforge.spi.PublishRequest;
import com.av.contentforge.spi.PublishResult;
import com.av.contentforge.spi.PublisherAdapter;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Component
public class LinkedInPublisherAdapter implements PublisherAdapter {
    private static final Logger log = LoggerFactory.getLogger(LinkedInPublisherAdapter.class);

    private final RestClient restClient;
    private final PublisherCredentialStore credentialStore;
    private final PublisherApiConfigurationRepository apiConfigurations;
    private final String apiVersion;

    public LinkedInPublisherAdapter(
            @Qualifier("publisherRestClient") RestClient restClient,
            PublisherCredentialStore credentialStore,
            PublisherApiConfigurationRepository apiConfigurations,
            @Value("${contentforge.publishers.linkedin.api-version:202612}") String apiVersion
    ) {
        this.restClient = restClient;
        this.credentialStore = credentialStore;
        this.apiConfigurations = apiConfigurations;
        this.apiVersion = apiVersion;
    }

    @Override
    public String platform() {
        return "LINKEDIN";
    }

    @Override
    public PublishResult publish(PublishRequest request) {
        String commentary = PublisherAdapterSupport.requireContent(request);
        Map<String, String> credentials = credentialStore.resolve(platform());
        String accessToken = credentials.get("accessToken");
        String authorUrn = credentials.get("authorUrn");
        if (accessToken == null || accessToken.isBlank() || authorUrn == null || authorUrn.isBlank()) {
            throw new IllegalStateException("LinkedIn access token and author URN are required.");
        }
        String baseUrl = PublisherAdapterSupport.baseUrl(
                apiConfigurations.requireEnabledBaseUrl(platform()),
                "https://api.linkedin.com"
        );
        String endpoint = baseUrl.endsWith("/rest") ? baseUrl + "/posts" : baseUrl + "/rest/posts";
        Map<String, Object> payload = Map.of(
                "author", authorUrn,
                "commentary", commentary,
                "visibility", "PUBLIC",
                "distribution", Map.of(
                        "feedDistribution", "MAIN_FEED",
                        "targetEntities", List.of(),
                        "thirdPartyDistributionChannels", List.of()
                ),
                "lifecycleState", "PUBLISHED",
                "isReshareDisabledByAuthor", false
        );

        try {
            ResponseEntity<Map<String, Object>> response = restClient.post()
                    .uri(URI.create(endpoint))
                    .headers(headers -> {
                        headers.setBearerAuth(accessToken);
                        headers.set("LinkedIn-Version", apiVersion);
                        headers.set("X-Restli-Protocol-Version", "2.0.0");
                    })
                    .body(payload)
                    .retrieve()
                    .toEntity(PublisherAdapterSupport.MAP_BODY_TYPE);
            String postId = response.getHeaders().getFirst("x-restli-id");
            if (postId == null || postId.isBlank()) {
                postId = PublisherAdapterSupport.extractJsonText(response.getBody(), "id");
            }
            if (postId == null || postId.isBlank()) {
                throw new IllegalStateException("LinkedIn API response did not contain a post ID.");
            }
            String externalUrl = postId.startsWith("urn:")
                    ? "https://www.linkedin.com/feed/update/" + postId
                    : null;
            return new PublishResult(true, postId, externalUrl, null);
        } catch (RestClientResponseException ex) {
            log.warn("publisher.publish.failed platform=LINKEDIN status={} runId={}",
                    ex.getStatusCode().value(), request.runId());
            return PublisherAdapterSupport.httpFailure(platform(), ex);
        }
    }
}
