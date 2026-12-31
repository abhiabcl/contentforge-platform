package com.av.contentforge.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.av.contentforge.ai.GeminiInteractionsClient;
import com.av.contentforge.agents.ResearchOutput;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class GeminiInteractionsClientTest {

    @Test
    void sendsNativeInteractionsRequestAndParsesTextAndUsage() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        AtomicReference<String> apiKeyHeader = new AtomicReference<>();
        AtomicReference<String> requestPath = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/interactions", exchange -> {
            requestPath.set(exchange.getRequestURI().getPath());
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            apiKeyHeader.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            byte[] response = """
                    {"id":"interaction-test-1","status":"completed","steps":[{"type":"model_output","content":[{"type":"text","text":"{\\"title\\":\\"Test\\"}"}]}],"usage":{"total_input_tokens":23,"total_output_tokens":17}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) {
                body.write(response);
            }
        });
        server.start();

        try {
            LlmConfiguration configuration = new LlmConfiguration(
                    1,
                    "gemini-interactions",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta/interactions",
                    "gemini-4-hydrogen",
                    "gemini-4-hydrogen",
                    "gemini-4-hydrogen",
                    0.2,
                    1.0,
                    8192,
                    500,
                    30,
                    0,
                    2,
                    null,
                    true
            );
            GeminiInteractionsClient client = new GeminiInteractionsClient();
            GeminiInteractionsClient.InteractionResponse result = client.complete(
                    new LlmRuntimeConfiguration(configuration, "test-api-key"),
                    "gemini-4-hydrogen",
                    "System prompt",
                    "User prompt",
                    0.2,
                    1.0,
                    8192,
                    30,
                    ResearchOutput.class
            );

            var sentRequest = new ObjectMapper().readTree(requestBody.get());
            assertEquals("test-api-key", apiKeyHeader.get());
            assertEquals("/v1beta/interactions", requestPath.get());
            assertEquals("gemini-4-hydrogen", sentRequest.path("model").asText());
            assertEquals("User prompt", sentRequest.path("input").asText());
            assertEquals("System prompt", sentRequest.path("system_instruction").asText());
            assertEquals(8192, sentRequest.path("generation_config").path("max_output_tokens").asInt());
            assertEquals(
                    "application/json",
                    sentRequest.path("response_format").path("mime_type").asText()
            );
            assertEquals("object", sentRequest.path("response_format").path("schema").path("type").asText());
            assertEquals(
                    "string",
                    sentRequest.path("response_format").path("schema")
                            .path("properties").path("sources").path("items")
                            .path("properties").path("summary").path("type").asText()
            );
            assertEquals("{\"title\":\"Test\"}", result.text());
            assertEquals("interaction-test-1", result.generationId());
            assertEquals(23, result.inputTokens());
            assertEquals(17, result.outputTokens());
            assertEquals("completed", result.status());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reportsInteractionStatusWhenSuccessfulHttpResponseHasNoTextOutput() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/interactions", exchange -> {
            byte[] response = """
                    {"id":"interaction-empty-1","status":"in_progress","steps":[]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) {
                body.write(response);
            }
        });
        server.start();

        try {
            LlmConfiguration configuration = new LlmConfiguration(
                    1,
                    "gemini-interactions",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta/interactions",
                    "gemini-4-hydrogen",
                    "gemini-4-hydrogen",
                    "gemini-4-hydrogen",
                    0.2,
                    1.0,
                    32,
                    500,
                    30,
                    0,
                    2,
                    null,
                    true
            );
            GeminiInteractionsClient client = new GeminiInteractionsClient();
            var exception = assertThrows(
                    GeminiInteractionsClient.GeminiInteractionException.class,
                    () -> client.complete(
                            new LlmRuntimeConfiguration(configuration, "test-api-key"),
                            "gemini-4-hydrogen",
                            "System prompt",
                            "",
                            0.2,
                            1.0,
                            32,
                            30,
                            ResearchOutput.class
                    )
            );

            assertTrue(exception.getMessage().contains("status=in_progress"));
            assertTrue(exception.getMessage().contains("interactionId=interaction-empty-1"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void omitsJsonSchemaForPlainTextConnectionChecks() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/interactions", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = """
                    {"id":"interaction-test-plain","status":"completed","steps":[{"type":"model_output","content":[{"type":"text","text":"OK"}]}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) {
                body.write(response);
            }
        });
        server.start();

        try {
            LlmConfiguration configuration = new LlmConfiguration(
                    1,
                    "gemini-interactions",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta/interactions",
                    "gemini-4-hydrogen",
                    "gemini-4-hydrogen",
                    "gemini-4-hydrogen",
                    0.2,
                    1.0,
                    32,
                    500,
                    30,
                    0,
                    2,
                    null,
                    true
            );
            GeminiInteractionsClient client = new GeminiInteractionsClient();
            var result = client.complete(
                    new LlmRuntimeConfiguration(configuration, "test-api-key"),
                    "gemini-4-hydrogen",
                    "Connectivity check",
                    "Reply OK",
                    0.2,
                    1.0,
                    32,
                    30,
                    String.class
            );

            assertEquals("OK", result.text());
            assertFalse(new ObjectMapper().readTree(requestBody.get()).has("response_format"));
        } finally {
            server.stop(0);
        }
    }
}
