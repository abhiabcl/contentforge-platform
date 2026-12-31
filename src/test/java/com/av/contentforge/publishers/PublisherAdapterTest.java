package com.av.contentforge.publishers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.av.contentforge.spi.PublishRequest;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class PublisherAdapterTest {

    @Test
    void createsXPostUsingUserBearerToken() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        PublisherCredentialStore credentials = credentials("X", Map.of("accessToken", "x-access-token"));
        PublisherApiConfigurationRepository configs = configs(null);
        XPublisherAdapter adapter = new XPublisherAdapter(builder.build(), credentials, configs);
        server.expect(requestTo("https://api.x.com/2/tweets"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer x-access-token"))
                .andExpect(content().json("{\"text\":\"Hello from X\"}"))
                .andRespond(withSuccess("{\"data\":{\"id\":\"post-1\"}}", MediaType.APPLICATION_JSON));

        var result = adapter.publish(request("X", "Hello from X"));

        assertTrue(result.success());
        assertEquals("post-1", result.externalId());
        server.verify();
    }

    @Test
    void createsLinkedInPostWithAuthorAndVersionHeaders() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        PublisherCredentialStore credentials = credentials("LINKEDIN", Map.of(
                "accessToken", "li-access-token",
                "authorUrn", "urn:li:person:123"
        ));
        LinkedInPublisherAdapter adapter = new LinkedInPublisherAdapter(
                builder.build(), credentials, configs(null), "202612");
        server.expect(requestTo("https://api.linkedin.com/rest/posts"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer li-access-token"))
                .andExpect(header("LinkedIn-Version", "202612"))
                .andExpect(content().json("""
                        {
                          "author":"urn:li:person:123",
                          "commentary":"LinkedIn draft",
                          "visibility":"PUBLIC",
                          "lifecycleState":"PUBLISHED"
                        }
                        """, false))
                .andRespond(request -> {
                    var response = withSuccess("{}", MediaType.APPLICATION_JSON).createResponse(request);
                    response.getHeaders().set("x-restli-id", "urn:li:share:post-2");
                    return response;
                });

        var result = adapter.publish(request("LINKEDIN", "LinkedIn draft"));

        assertTrue(result.success());
        assertEquals("urn:li:share:post-2", result.externalId());
        server.verify();
    }

    @Test
    void createsWordPressPostWithApplicationPasswordAndRenderedMarkdown() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        PublisherCredentialStore credentials = credentials("WORDPRESS", Map.of(
                "username", "publisher",
                "applicationPassword", "abcd efgh"
        ));
        WordPressPublisherAdapter adapter = new WordPressPublisherAdapter(
                builder.build(), credentials, configs("https://blog.example"));
        server.expect(requestTo("https://blog.example/wp-json/wp/v2/posts"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Basic cHVibGlzaGVyOmFiY2RlZmdo"))
                .andExpect(content().json("""
                        {
                          "title":"Test title",
                          "status":"publish",
                          "content":"<h1>Body</h1>\\n"
                        }
                        """, false))
                .andRespond(withSuccess(
                        "{\"id\":44,\"link\":\"https://blog.example/post/44\"}",
                        MediaType.APPLICATION_JSON));

        var result = adapter.publish(request("WORDPRESS", "# Body"));

        assertTrue(result.success());
        assertEquals("44", result.externalId());
        assertEquals("https://blog.example/post/44", result.externalUrl());
        server.verify();
    }

    @Test
    void createsGhostPostWithSignedAdminToken() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        PublisherCredentialStore credentials = credentials(
                "GHOST",
                Map.of("adminApiKey", "key-id:" + "a".repeat(64))
        );
        GhostPublisherAdapter adapter = new GhostPublisherAdapter(
                builder.build(),
                new com.fasterxml.jackson.databind.ObjectMapper(),
                credentials,
                configs("https://ghost.example"),
                "https://ghost.example"
        );
        server.expect(requestTo("https://ghost.example/ghost/api/admin/posts/?source=html"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", org.hamcrest.Matchers.matchesPattern("Ghost [A-Za-z0-9._-]+")))
                .andExpect(header("Accept-Version", "v5.0"))
                .andExpect(content().json("""
                        {
                          "posts": [{
                            "title":"Test title",
                            "status":"published",
                            "html":"<h1>Body</h1>\\n"
                          }]
                        }
                        """, false))
                .andRespond(withSuccess(
                        "{\"posts\":[{\"id\":\"ghost-post-3\",\"url\":\"https://ghost.example/post/3/\"}]}",
                        MediaType.APPLICATION_JSON));

        var result = adapter.publish(request("GHOST", "# Body"));

        assertTrue(result.success());
        assertEquals("ghost-post-3", result.externalId());
        server.verify();
    }

    @Test
    void updatesExistingGhostPostWithFullArticleAndFreshUpdatedAt() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        PublisherCredentialStore credentials = credentials(
                "GHOST",
                Map.of("adminApiKey", "key-id:" + "a".repeat(64))
        );
        GhostPublisherAdapter adapter = new GhostPublisherAdapter(
                builder.build(),
                new com.fasterxml.jackson.databind.ObjectMapper(),
                credentials,
                configs("https://ghost.example"),
                "https://ghost.example"
        );
        server.expect(requestTo("https://ghost.example/ghost/api/admin/posts/ghost-post-3/"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Accept-Version", "v5.0"))
                .andRespond(withSuccess("""
                        {"posts":[{"id":"ghost-post-3","updated_at":"2026-12-31T12:00:00.000Z","url":"https://ghost.example/post/3/"}]}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://ghost.example/ghost/api/admin/posts/ghost-post-3/?source=html"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(content().json("""
                        {
                          "posts": [{
                            "title":"Test title",
                            "html":"<h1>Full article</h1>\\n<p>Complete body.</p>\\n",
                            "updated_at":"2026-12-31T12:00:00.000Z"
                          }]
                        }
                        """, false))
                .andRespond(withSuccess(
                        "{\"posts\":[{\"id\":\"ghost-post-3\",\"url\":\"https://ghost.example/post/3/\"}]}",
                        MediaType.APPLICATION_JSON));

        var result = adapter.republish(
                request("GHOST", "# Full article\n\nComplete body."),
                "ghost-post-3"
        );

        assertTrue(result.success());
        assertEquals("ghost-post-3", result.externalId());
        assertEquals("https://ghost.example/post/3/", result.externalUrl());
        server.verify();
    }

    private static PublishRequest request(String platform, String content) {
        return new PublishRequest(
                java.util.UUID.randomUUID(),
                platform,
                "run-id:" + platform,
                "Test title",
                content
        );
    }

    private static PublisherCredentialStore credentials(String platform, Map<String, String> values) {
        PublisherCredentialStore store = mock(PublisherCredentialStore.class);
        when(store.resolve(platform)).thenReturn(values);
        return store;
    }

    private static PublisherApiConfigurationRepository configs(String baseUrl) {
        PublisherApiConfigurationRepository repository = mock(PublisherApiConfigurationRepository.class);
        when(repository.requireEnabledBaseUrl(org.mockito.ArgumentMatchers.anyString())).thenReturn(baseUrl);
        return repository;
    }
}
