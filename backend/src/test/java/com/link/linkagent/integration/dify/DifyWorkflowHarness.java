package com.link.linkagent.integration.dify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.common.web.GlobalExceptionHandler;
import com.link.linkagent.creator.creation.draft.DraftService;
import com.sun.net.httpserver.HttpServer;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 可选的真实 Dify 联调夹具：对外提供 HTTP，业务服务和 SQL 由调用测试提供。 */
public final class DifyWorkflowHarness implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final JsonNode config;

    public DifyWorkflowHarness(DraftService service, Path configPath) throws IOException {
        config = JSON.readTree(Files.readString(configPath));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new DifyDraftController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        server = HttpServer.create(new InetSocketAddress("0.0.0.0", config.path("bridge_port").asInt()), 0);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try {
                var request = MockMvcRequestBuilders.request(HttpMethod.valueOf(exchange.getRequestMethod()), exchange.getRequestURI())
                        .content(exchange.getRequestBody().readAllBytes());
                exchange.getRequestHeaders().forEach((name, values) -> request.header(name, values.toArray()));
                var response = mvc.perform(request).andReturn().getResponse();
                for (String name : response.getHeaderNames()) exchange.getResponseHeaders().put(name, response.getHeaders(name).stream().toList());
                byte[] body = response.getContentAsByteArray();
                exchange.sendResponseHeaders(response.getStatus(), body.length);
                exchange.getResponseBody().write(body);
            } catch (Exception failure) {
                exchange.sendResponseHeaders(500, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    public Result run(JsonNode inputs) throws Exception {
        var payload = JSON.createObjectNode();
        payload.set("inputs", inputs);
        payload.put("response_mode", "blocking").put("user", "linkagent-isolated-integration-test");
        var request = HttpRequest.newBuilder(URI.create(config.path("dify_url").asText() + "/v1/workflows/run"))
                .header("Authorization", "Bearer " + config.path("app_api_key").asText())
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(90)).POST(HttpRequest.BodyPublishers.ofString(payload.toString())).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new AssertionError("Dify API 返回 " + response.statusCode());
        var data = JSON.readTree(response.body()).path("data");
        if (!"succeeded".equals(data.path("status").asText()))
            throw new AssertionError("Dify 工作流未成功：" + data.path("error").asText());
        var outputs = data.path("outputs");
        return new Result(outputs.path("http_status").asInt(), JSON.readTree(outputs.path("response").asText()));
    }

    public record Result(int httpStatus, JsonNode body) { }

    @Override public void close() {
        server.stop(0);
        executor.close();
        client.close();
    }
}
