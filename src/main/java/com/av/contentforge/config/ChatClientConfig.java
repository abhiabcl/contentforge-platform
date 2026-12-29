package com.av.contentforge.config;

import com.av.contentforge.ai.StructuredLlmGateway;
import java.time.Duration;
import java.util.List;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration
public class ChatClientConfig {

    private static final Logger log = LoggerFactory.getLogger(ChatClientConfig.class);

    @Bean
    @Profile("local")
    @ConditionalOnMissingBean(ChatModel.class)
    ChatModel localChatModel() {
        return prompt -> new ChatResponse(List.of(
                new Generation(
                        new AssistantMessage("{\"topic\":\"local-stub\",\"summary\":\"offline\"}"),
                        ChatGenerationMetadata.NULL
                )
        ));
    }

    @Bean("researchChatClient")
    @Profile("!local")
    @ConditionalOnProperty(name = "contentforge.ai.provider", havingValue = "openai")
    ChatClient researchChatClient(ChatClient.Builder chatClientBuilder, ContentForgeAiProperties aiProps) {
        return buildAgentChatClient(chatClientBuilder, aiProps.models().research());
    }

    @Bean("writerChatClient")
    @Profile("!local")
    @ConditionalOnProperty(name = "contentforge.ai.provider", havingValue = "openai")
    ChatClient writerChatClient(ChatClient.Builder chatClientBuilder, ContentForgeAiProperties aiProps) {
        return buildAgentChatClient(chatClientBuilder, aiProps.models().writer());
    }

    @Bean("criticChatClient")
    @Profile("!local")
    @ConditionalOnProperty(name = "contentforge.ai.provider", havingValue = "openai")
    ChatClient criticChatClient(ChatClient.Builder chatClientBuilder, ContentForgeAiProperties aiProps) {
        return buildAgentChatClient(chatClientBuilder, aiProps.models().critic());
    }

    private ChatClient buildAgentChatClient(ChatClient.Builder chatClientBuilder, String modelName) {
        OpenAiChatOptions.Builder optionsBuilder = OpenAiChatOptions.builder()
                .model(modelName);
        return chatClientBuilder
                .clone()
                .defaultOptions(optionsBuilder)
                .build();
    }

    @Bean
    OkHttpClient openRouterOkHttpClient(
            @Value("${contentforge.ai.connect-timeout:15s}") Duration connectTimeout,
            @Value("${contentforge.ai.read-timeout:180s}") Duration readTimeout,
            @Value("${contentforge.ai.call-timeout:240s}") Duration callTimeout,
            @Value("${contentforge.ai.force-http1:true}") boolean forceHttp1
    ) {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(connectTimeout)
                .readTimeout(readTimeout)
                .writeTimeout(readTimeout)
                .callTimeout(callTimeout)
                .retryOnConnectionFailure(true)
                .addInterceptor(chain -> {
                    Request original = chain.request();
                    Request.Builder req = original.newBuilder();

                    String corrId = StructuredLlmGateway.currentStepContext()
                            .map(ctx -> {
                                req.header("X-Correlation-Id", ctx.correlationId());
                                req.header("X-Request-Id", ctx.correlationId());
                                if (ctx.runId() != null) {
                                    req.header("X-Run-Id", ctx.runId().toString());
                                }
                                req.header("X-Step-Name", ctx.stepName());
                                return ctx.correlationId();
                            })
                            .orElse("none");

                    Response response = chain.proceed(req.build());
                    String upstreamReqId = response.header("x-request-id");
                    if (upstreamReqId != null) {
                        log.info("[HTTP] corrId={} status={} upstreamRequestId={}",
                                corrId, response.code(), upstreamReqId);
                    }
                    return response;
                });

        if (forceHttp1) {
            builder.protocols(List.of(Protocol.HTTP_1_1));
        }
        return builder.build();
    }

    @Bean
    ApplicationRunner logLlmClientConfig(
            ContentForgeAiProperties aiProps,
            @Value("${spring.ai.openai.base-url:}") String baseUrl,
            @Value("${contentforge.ai.read-timeout:180s}") Duration readTimeout,
            @Value("${contentforge.ai.force-http1:true}") boolean forceHttp1,
            @Qualifier("researchChatClient") ObjectProvider<ChatClient> researchClient,
            @Qualifier("writerChatClient") ObjectProvider<ChatClient> writerClient,
            @Qualifier("criticChatClient") ObjectProvider<ChatClient> criticClient
    ) {
        return args -> log.info(
                "[LLM-CFG] provider={} baseUrl={} readTimeout={} forceHttp1={} clients=[research={},writer={},critic={}]",
                aiProps != null ? aiProps.provider() : null,
                baseUrl,
                readTimeout,
                forceHttp1,
                researchClient.getIfAvailable() != null,
                writerClient.getIfAvailable() != null,
                criticClient.getIfAvailable() != null
        );
    }

    @Bean
    org.springframework.boot.restclient.RestClientCustomizer openRouterHttp1Customizer(
            @Value("${contentforge.ai.force-http1:true}") boolean forceHttp1,
            @Value("${contentforge.ai.read-timeout:180s}") Duration readTimeout
    ) {
        return builder -> {
            if (forceHttp1) {
                var httpClient = java.net.http.HttpClient.newBuilder()
                        .version(java.net.http.HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(15))
                        .build();
                var factory = new org.springframework.http.client.JdkClientHttpRequestFactory(httpClient);
                factory.setReadTimeout(readTimeout);
                builder.requestFactory(factory);
            }
            builder.requestInterceptor((request, body, execution) -> {
                StructuredLlmGateway.currentStepContext().ifPresent(ctx -> {
                    request.getHeaders().set("X-Correlation-Id", ctx.correlationId());
                    request.getHeaders().set("X-Request-Id", ctx.correlationId());
                    if (ctx.runId() != null) {
                        request.getHeaders().set("X-Run-Id", ctx.runId().toString());
                    }
                    request.getHeaders().set("X-Step-Name", ctx.stepName());
                });
                var response = execution.execute(request, body);
                String upstreamReqId = response.getHeaders().getFirst("x-request-id");
                if (upstreamReqId != null) {
                    log.info("[HTTP] status={} upstreamRequestId={}", response.getStatusCode(), upstreamReqId);
                }
                return response;
            });
        };
    }
}