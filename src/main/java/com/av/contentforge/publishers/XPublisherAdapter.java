package com.av.contentforge.publishers;

import com.av.contentforge.spi.PublishRequest;
import com.av.contentforge.spi.PublishResult;
import com.av.contentforge.spi.PublisherAdapter;
import java.net.URI;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Component
public class XPublisherAdapter implements PublisherAdapter {
    private static final Logger log = LoggerFactory.getLogger(XPublisherAdapter.class);

    private final RestClient restClient;
    private final PublisherCredentialStore credentialStore;
    private final PublisherApiConfigurationRepository apiConfigurations;

    public XPublisherAdapter(
            @Qualifier("publisherRestClient") RestClient restClient,
            PublisherCredentialStore credentialStore,
            PublisherApiConfigurationRepository apiConfigurations
    ) {
        this.restClient = restClient;
        this.credentialStore = credentialStore;
        this.apiConfigurations = apiConfigurations;
    }

    @Override
    public String platform() {
        return "X";
    }

    @Override
    public PublishResult publish(PublishRequest request) {
        String text = PublisherAdapterSupport.requireContent(request);
        String accessToken = credentialStore.resolve(platform()).get("accessToken");
        if (accessToken == null || accessToken.isBlank()) {
            throw new IllegalStateException("X OAuth access token is missing.");
        }
        String baseUrl = PublisherAdapterSupport.baseUrl(
                apiConfigurations.requireEnabledBaseUrl(platform()),
                "https://api.x.com"
        );
        if (!baseUrl.endsWith("/2")) {
            baseUrl += "/2";
        }

        try {
            Map<String, Object> response = restClient.post()
                    .uri(URI.create(baseUrl + "/tweets"))
                    .headers(headers -> headers.setBearerAuth(accessToken))
                    .body(Map.of("text", text))
                    .retrieve()
                    .body(PublisherAdapterSupport.MAP_BODY_TYPE);
            Object rawData = response == null ? null : response.get("data");
            String postId = PublisherAdapterSupport.extractJsonText(
                    rawData instanceof Map<?, ?> data ? data : null, "id");
            if (postId == null || postId.isBlank()) {
                throw new IllegalStateException("X API response did not contain a post ID.");
            }
            return new PublishResult(true, postId, "https://x.com/i/web/status/" + postId, null);
        } catch (RestClientResponseException ex) {
            log.warn("publisher.publish.failed platform=X status={} runId={}",
                    ex.getStatusCode().value(), request.runId());
            return PublisherAdapterSupport.httpFailure(platform(), ex);
        }
    }
}
