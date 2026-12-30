package com.av.contentforge.publishers;

import com.av.contentforge.spi.PublishRequest;
import com.av.contentforge.spi.PublishResult;
import com.av.contentforge.spi.PublisherAdapter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Component
public class WordPressPublisherAdapter implements PublisherAdapter {
    private static final Logger log = LoggerFactory.getLogger(WordPressPublisherAdapter.class);

    private final RestClient restClient;
    private final PublisherCredentialStore credentialStore;
    private final PublisherApiConfigurationRepository apiConfigurations;

    public WordPressPublisherAdapter(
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
        return "WORDPRESS";
    }

    @Override
    public PublishResult publish(PublishRequest request) {
        String content = PublisherAdapterSupport.markdownToHtml(
                PublisherAdapterSupport.requireContent(request));
        Map<String, String> credentials = credentialStore.resolve(platform());
        String username = credentials.get("username");
        String password = credentials.get("applicationPassword");
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new IllegalStateException("WordPress username and application password are required.");
        }
        String baseUrl = PublisherAdapterSupport.baseUrl(
                apiConfigurations.requireEnabledBaseUrl(platform()),
                ""
        );
        if (baseUrl.isBlank()) {
            throw new IllegalStateException("WordPress site URL is required.");
        }
        URI endpoint = URI.create(baseUrl + "/wp-json/wp/v2/posts");
        try {
            Map<String, Object> response = restClient.post()
                    .uri(endpoint)
                    .headers(headers -> headers.setBasicAuth(
                            username,
                            password.replace(" ", ""),
                            StandardCharsets.UTF_8))
                    .body(Map.of(
                            "title", request.title() == null || request.title().isBlank()
                                    ? "Untitled"
                                    : request.title(),
                            "content", content,
                            "status", "publish"
                    ))
                    .retrieve()
                    .body(PublisherAdapterSupport.MAP_BODY_TYPE);
            String postId = PublisherAdapterSupport.extractJsonText(response, "id");
            String externalUrl = PublisherAdapterSupport.extractJsonText(response, "link");
            if (postId == null || postId.isBlank()) {
                throw new IllegalStateException("WordPress API response did not contain a post ID.");
            }
            return new PublishResult(true, postId, externalUrl, null);
        } catch (RestClientResponseException ex) {
            log.warn("publisher.publish.failed platform=WORDPRESS status={} runId={}",
                    ex.getStatusCode().value(), request.runId());
            return PublisherAdapterSupport.httpFailure(platform(), ex);
        }
    }
}
