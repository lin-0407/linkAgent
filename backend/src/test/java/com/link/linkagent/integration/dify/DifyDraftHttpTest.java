package com.link.linkagent.integration.dify;

import com.link.linkagent.common.web.GlobalExceptionHandler;
import com.link.linkagent.creator.creation.draft.DraftModels;
import com.link.linkagent.creator.creation.draft.DraftService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.*;
import org.springframework.web.server.ResponseStatusException;
import org.yaml.snakeyaml.Yaml;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 通过随机端口验证无密钥调用和制作参数；制作服务为替身，不调用付费供应商。 */
@SpringBootTest(classes = DifyDraftHttpTest.HttpApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"linkagent.integrations.dify.enabled=true",
                "creator.media.enabled=true"})
class DifyDraftHttpTest {
    private static final String ROOT = "/api/integrations/dify/tasks/task-1/drafts";
    private static final String INPUT = """
        {"expectedWorkspaceRevision":-1,"baseDraftId":null,"instruction":"保留原话，字幕大一点",
         "budgetLimitCny":5,"targetDurationMs":30000,"assetIds":[]}
        """;

    @Autowired TestRestTemplate http;
    @Autowired DraftService service;

    @BeforeEach void resetService() { reset(service); }

    @Test void workspaceCanBeReadWithoutAnIntegrationKey() {
        when(service.workspace("task-1", "default")).thenReturn(new DraftModels.Workspace(List.of(), null, null));
        var response = http.getForEntity(ROOT, DraftModels.Workspace.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody().versions()).isEmpty();
        verify(service).workspace("task-1", "default");
    }

    @Test void creatingADraftKeepsTheExplicitBudgetRevisionAndStableRequestKey() {
        when(service.start(eq("task-1"), eq("default"), eq("request-1"), any())).thenReturn(view("PREPARING"));
        var headers = headers();
        headers.set("Idempotency-Key", "request-1");
        var request = new HttpEntity<>(INPUT, headers);
        var first = http.exchange(ROOT, HttpMethod.POST, request, DraftModels.View.class);
        var replay = http.exchange(ROOT, HttpMethod.POST, request, DraftModels.View.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(first.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(first.getBody().status()).isEqualTo("PREPARING");
        assertThat(replay.getBody().draftId()).isEqualTo(first.getBody().draftId());
        verify(service, times(2)).start(eq("task-1"), eq("default"), eq("request-1"),
                argThat(input -> input.expectedWorkspaceRevision() == -1
                        && input.budgetLimitCny().compareTo(new BigDecimal("5")) == 0
                        && input.instruction().equals("保留原话，字幕大一点")));
    }

    @Test void missingOrInvalidBudgetOrRequestKeyCannotStartProduction() {
        var headers = headers();
        assertThat(http.exchange(ROOT, HttpMethod.POST, new HttpEntity<>(INPUT, headers), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        headers.set("Idempotency-Key", "request-1");
        for (String body : List.of(INPUT.replace("\"budgetLimitCny\":5,", ""),
                INPUT.replace("\"budgetLimitCny\":5", "\"budgetLimitCny\":0"),
                INPUT.replace("\"expectedWorkspaceRevision\":-1,", ""),
                INPUT.replace("\"targetDurationMs\":30000", "\"targetDurationMs\":7200001"))) {
            assertThat(http.exchange(ROOT, HttpMethod.POST, new HttpEntity<>(body, headers), String.class)
                    .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        verifyNoInteractions(service);
    }

    @Test void statusQueriesAndCancellationDoNotStartAnotherDraft() {
        when(service.workspace("task-1", "default")).thenReturn(new DraftModels.Workspace(List.of(), null, null));
        when(service.get("task-1", "default", "draft-1")).thenReturn(view("WAITING_USER"));
        when(service.cancel("task-1", "default", "draft-1")).thenReturn(view("CANCEL_REQUESTED"));
        var request = new HttpEntity<Void>(headers());
        assertThat(http.exchange(ROOT, HttpMethod.GET, request, DraftModels.Workspace.class).getBody().versions()).isEmpty();
        var waiting = http.exchange(ROOT + "/draft-1", HttpMethod.GET, request, DraftModels.View.class);
        assertThat(waiting.getBody().status()).isEqualTo("WAITING_USER");
        assertThat(waiting.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(http.exchange(ROOT + "/draft-1:cancel", HttpMethod.POST, request, DraftModels.View.class)
                .getBody().status()).isEqualTo("CANCEL_REQUESTED");
        verify(service, never()).start(anyString(), anyString(), anyString(), any());
    }

    @Test void businessConflictsAndTaskOwnershipAreNotHiddenByTheBridge() {
        when(service.get("other-task", "default", "draft-1"))
                .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "视频版本不存在"));
        var response = http.exchange(ROOT.replace("task-1", "other-task") + "/draft-1", HttpMethod.GET,
                new HttpEntity<Void>(headers()), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).contains("视频版本不存在");
        verify(service).get("other-task", "default", "draft-1");
    }

    @Test void encodedPathsAndMatrixParametersUseTheSameUnkeyedRoute() {
        when(service.workspace("task-1", "default")).thenReturn(new DraftModels.Workspace(List.of(), null, null));
        for (String path : List.of(ROOT.replace("/api/", "/%61pi/"),
                ROOT.replace("/integrations/", "/%69ntegrations/"), ROOT.replace("/dify/", "/dify;v=1/"))) {
            var uri = URI.create(http.getRootUri() + path);
            assertThat(http.getForEntity(uri, String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        verify(service, times(3)).workspace("task-1", "default");
    }

    @Test void integrationIsOptInAndCanBeEnabledWithoutAKey() {
        var runner = new WebApplicationContextRunner().withUserConfiguration(HttpApp.class);
        runner.run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(DifyDraftController.class);
        });
        runner.withPropertyValues("linkagent.integrations.dify.enabled=true", "creator.media.enabled=true")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(DifyDraftController.class));
        runner.withPropertyValues("linkagent.integrations.dify.enabled=true", "creator.media.enabled=false")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(DifyDraftController.class));
    }

    @Test void workflowUsesOnlyTheServiceAddressAndKeepsTheRequestKey() throws Exception {
        Path path = Path.of("integrations/dify/video-draft.yml");
        if (!Files.isRegularFile(path)) path = Path.of("../integrations/dify/video-draft.yml");
        Map<?, ?> root;
        try (var reader = Files.newBufferedReader(path)) {
            root = new Yaml().load(reader);
        }
        var workflow = (Map<?, ?>) root.get("workflow");
        var variables = (List<?>) workflow.get("environment_variables");
        assertThat(variables.stream().map(item -> String.valueOf(((Map<?, ?>) item).get("name"))).toList())
                .containsExactly("LINKAGENT_BASE_URL");
        var graph = (Map<?, ?>) workflow.get("graph");
        var nodes = (List<?>) graph.get("nodes");
        var requests = nodes.stream().map(item -> (Map<?, ?>) item)
                .filter(node -> "http-request".equals(((Map<?, ?>) node.get("data")).get("type")))
                .toList();
        assertThat(requests).hasSize(4);
        assertThat(requests.stream().map(node -> String.valueOf(node.get("id"))).toList())
                .containsExactlyInAnyOrder("http_start", "http_status", "http_cancel", "http_workspace");
        for (var node : requests) {
            String headers = ((Map<?, ?>) node.get("data")).get("headers").toString();
            assertThat(headers).doesNotContain("X-LinkAgent-Dify-Key", "LINKAGENT_API_KEY");
            if ("http_start".equals(node.get("id"))) {
                assertThat(headers).contains("Idempotency-Key:{{#prepare.request_key#}}");
            }
        }
    }

    private static HttpHeaders headers() {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static DraftModels.View view(String status) {
        return new DraftModels.View("draft-1", 1, null, "request-1", "保留原话，字幕大一点", status, 30000,
                null, null, List.of(), List.of("正式发布前还需完整试映"), null, null);
    }

    @Configuration(proxyBeanMethods = false)
    @Import({DifyDraftController.class, GlobalExceptionHandler.class})
    @ImportAutoConfiguration({ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, ValidationAutoConfiguration.class, JacksonAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class})
    static class HttpApp {
        @Bean DraftService draftService() { return mock(DraftService.class); }
    }
}
