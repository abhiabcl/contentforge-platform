package com.av.contentforge.publishers;

import com.av.contentforge.spi.PublishRequest;
import com.av.contentforge.spi.PublishResult;
import java.util.Map;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.client.RestClientResponseException;

final class PublisherAdapterSupport {
    private static final Parser MARKDOWN_PARSER = Parser.builder().build();
    private static final HtmlRenderer HTML_RENDERER = HtmlRenderer.builder()
            .escapeHtml(true)
            .sanitizeUrls(true)
            .build();
    static final ParameterizedTypeReference<Map<String, Object>> MAP_BODY_TYPE =
            new ParameterizedTypeReference<>() {};

    private PublisherAdapterSupport() {}

    static String requireContent(PublishRequest request) {
        if (request.content() == null || request.content().isBlank()) {
            throw new IllegalArgumentException("The selected platform draft is empty.");
        }
        return request.content();
    }

    static String markdownToHtml(String markdown) {
        return HTML_RENDERER.render(MARKDOWN_PARSER.parse(markdown));
    }

    static String baseUrl(String configured, String fallback) {
        String baseUrl = configured == null || configured.isBlank() ? fallback : configured.trim();
        return baseUrl.replaceAll("/+$", "");
    }

    static PublishResult httpFailure(String platform, RestClientResponseException exception) {
        return new PublishResult(
                false,
                null,
                null,
                platform + " returned HTTP " + exception.getStatusCode().value() + "."
        );
    }

    static String extractJsonText(Map<?, ?> node, String field) {
        if (node == null || node.get(field) == null) {
            return null;
        }
        return String.valueOf(node.get(field));
    }
}
