package com.link.linkagent.common;

import com.link.linkagent.llm.usage.LlmUsageContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 给每个 HTTP 请求建立模型调用上下文。
 * <p>
 * 背景：{@link LlmUsageContext} 是 ThreadLocal，之前只有少数业务服务手动 {@code open()}，
 * 主对话入口（{@code /api/agent/chat}、{@code /api/chat}）完全没有上下文，
 * 于是这些调用在流水表里没有 task/trace/request，无法按任务或会话聚合。
 * <p>
 * 这里只负责「追踪字段」：taskId 从路径取、requestId 从请求头取（没有就生成）。
 * scene 仍然由业务层用 {@code LlmUsageContext.scene(...)} 声明——接口路径不等于业务场景，
 * 在过滤器里猜场景只会得到一堆无意义的标签。
 * <p>
 * Filter 而不是 Interceptor：SSE 端点在 Controller 返回 emitter 之前就要把上下文交出去，
 * Filter 的 finally 也能覆盖到异步分支启动前的线程。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 200)
public class LlmUsageContextFilter extends OncePerRequestFilter {

    /** 创作者任务路由：{@code /api/creator/tasks/{taskId}/...}，taskId 是 UUID 或雪花号，不含斜杠。 */
    private static final Pattern TASK_PATH = Pattern.compile("/api/creator/tasks/([A-Za-z0-9_-]{1,64})(?:/|$)");

    private static final String REQUEST_ID_HEADER = "X-Request-Id";
    private static final String TRACE_ID_HEADER = "X-Trace-Id";

    /** 与 llm_api_call_log 的 VARCHAR(64) 对齐，避免超长头把 insert 打挂。 */
    private static final int ID_MAX_LENGTH = 64;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        // 只处理 API：静态资源、actuator、错误页不需要模型调用归属。
        return uri == null || !uri.startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        try (LlmUsageContext.UsageScope ignored = LlmUsageContext.openRequest(
                extractTaskId(request.getRequestURI()),
                normalize(request.getHeader(TRACE_ID_HEADER)),
                resolveRequestId(request.getHeader(REQUEST_ID_HEADER))
        )) {
            chain.doFilter(request, response);
        }
    }

    /**
     * 从 URI 提取任务 ID。
     * <p>
     * 只认 {@code /api/creator/tasks/{id}} 这一种形态：任务 ID 也可能出现在请求体里，
     * 但全局读 body 会破坏 multipart 上传，代价远大于收益，body 场景交给业务层自己 open。
     */
    static String extractTaskId(String uri) {
        if (uri == null) {
            return null;
        }
        Matcher matcher = TASK_PATH.matcher(uri);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String resolveRequestId(String header) {
        String normalized = normalize(header);
        return normalized == null ? UUID.randomUUID().toString() : normalized;
    }

    private static String normalize(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= ID_MAX_LENGTH ? trimmed : trimmed.substring(0, ID_MAX_LENGTH);
    }
}
