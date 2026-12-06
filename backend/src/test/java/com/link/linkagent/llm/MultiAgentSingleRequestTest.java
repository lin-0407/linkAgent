package com.link.linkagent.llm;

import com.link.linkagent.agent.multi.MultiAgentExecutionContext;
import com.link.linkagent.agent.multi.WorkerPlan;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 本机假供应商返回 503，核对 SDK 和结构化回退不会重发多 Agent 请求。 */
class MultiAgentSingleRequestTest {
    @Test
    void multiAgentRequestsAreNotRetriedBySdkOrStructuredFallback() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"error\":\"local failure\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var api = OpenAiApi.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .completionsPath("/chat").apiKey("local-test-key").build();
            var model = OpenAiChatModel.builder().openAiApi(api)
                    .defaultOptions(OpenAiChatOptions.builder().model("local-model").build())
                    .retryTemplate(RetryTemplate.builder().maxAttempts(3).noBackoff().build()).build();
            var guard = new LlmCallGuardProperties();
            guard.setEnabled(false);
            var service = new LLMService(guard);
            service.configureMultiAgentClient(model, api, RestClient.builder(), 5);
            try (var ignored = MultiAgentExecutionContext.open(new AtomicBoolean())) {
                assertThatThrownBy(() -> service.chat("系统", "用户")).isInstanceOf(RuntimeException.class);
                assertThat(requests).hasValue(1);
                assertThatThrownBy(() -> service.chatStructured("系统", "用户", WorkerPlan.class)).isInstanceOf(RuntimeException.class);
                assertThat(requests).hasValue(2);

                StrictFunctionCallingProperties properties = new StrictFunctionCallingProperties();
                properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
                properties.setCompletionsPath("/chat");
                properties.setApiKey("local-test-key");
                properties.setModel("local-model");
                DeepSeekThinkingOptionsFactory thinking = mock(DeepSeekThinkingOptionsFactory.class);
                when(thinking.optionsForModel("local-model")).thenReturn(OpenAiChatOptions.builder().model("local-model").build());
                var strict = new StrictFunctionCallingClient(properties, thinking);
                var strictService = new LLMService(ChatClient.builder(model), guard, new TokenCounter(), null, null,
                        new ObjectMapper(), null, thinking, strict);
                strictService.configureMultiAgentClient(model, api, RestClient.builder(), 5);
                assertThatThrownBy(() -> strictService.chatStructured("系统", "用户", WorkerPlan.class)).isInstanceOf(RuntimeException.class);
                assertThat(requests).hasValue(3);
            }
        } finally { server.stop(0); }
    }
}
