package com.link.linkagent.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.llm.usage.LlmApiCallRecord;
import com.link.linkagent.llm.usage.LlmApiUsageMapper;
import com.link.linkagent.llm.usage.LlmApiUsageService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** HTTP 响应与真实统计服务一起验证，解析失败仍记录 FAILED 和已返回的 token。 */
class LlmStructuredFailureUsageTest {
    @ParameterizedTest
    @CsvSource({"TEXT,true,3", "MESSAGES,true,3", "STRICT,true,6", "TEXT,false,3"})
    void unusableContentRetainsEveryReportedUsage(String mode, boolean reportedUsage, int attempts) throws Exception {
        ObjectMapper json = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String message = exchange.getRequestURI().getPath().contains("beta")
                    ? "\"tool_calls\":[{\"id\":\"call\",\"type\":\"function\",\"function\":{\"name\":\"return_structured_result\",\"arguments\":\"not-json\"}}]"
                    : "\"content\":\"not-json\"";
            String usage = reportedUsage ? ",\"usage\":{\"prompt_tokens\":41,\"completion_tokens\":17,\"total_tokens\":58,\"prompt_tokens_details\":{\"cached_tokens\":9}}" : "";
            byte[] response = ("{\"id\":\"local\",\"model\":\"usage-model\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\"," + message
                    + "},\"finish_reason\":\"stop\"}]" + usage + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var api = OpenAiApi.builder().baseUrl(base).apiKey("local-only").build();
            var model = OpenAiChatModel.builder().openAiApi(api)
                    .defaultOptions(OpenAiChatOptions.builder().model("usage-model").build()).build();
            var thinkingProperties = new DeepSeekThinkingProperties();
            thinkingProperties.setDefaultModel("usage-model");
            var thinking = new DeepSeekThinkingOptionsFactory(thinkingProperties, null);
            var strictProperties = new StrictFunctionCallingProperties();
            strictProperties.setBaseUrl(base);
            strictProperties.setApiKey("local-only");
            strictProperties.setModel("usage-model");
            var mapper = mock(LlmApiUsageMapper.class);
            var guard = new LlmCallGuardProperties();
            guard.setEnabled(false);
            var llm = new LLMService(ChatClient.builder(model), guard, null, null,
                    new LlmApiUsageService(mapper), json, null, thinking,
                    "STRICT".equals(mode) ? new StrictFunctionCallingClient(strictProperties, thinking) : null);

            assertThatThrownBy(() -> {
                if ("MESSAGES".equals(mode)) llm.chatStructuredWithUsage("系统", List.of(new UserMessage("输入")), Answer.class, false, 200);
                else llm.chatStructuredWithUsage("系统", "输入", Answer.class);
            }).isInstanceOf(RuntimeException.class);

            var records = ArgumentCaptor.forClass(LlmApiCallRecord.class);
            verify(mapper, times(attempts)).insert(records.capture());
            assertThat(records.getAllValues()).allSatisfy(record -> {
                assertThat(record.getStatus()).isEqualTo("FAILED");
                assertThat(record.getModelName()).isEqualTo("usage-model");
                assertThat(record.getPromptTokens()).isEqualTo(reportedUsage ? 41 : null);
                assertThat(record.getCompletionTokens()).isEqualTo(reportedUsage ? 17 : null);
                assertThat(record.getTotalTokens()).isEqualTo(reportedUsage ? 58 : null);
                assertThat(record.getCachedPromptTokens()).isEqualTo(reportedUsage ? 9 : null);
            });
        } finally {
            server.stop(0);
        }
    }

    record Answer(String answer) { }
}
