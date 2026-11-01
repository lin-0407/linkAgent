package com.link.linkagent.creator.creation.billing;

import com.fasterxml.jackson.databind.JsonNode;
import com.link.linkagent.creator.creation.service.CreationBillingProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 公开参考汇率客户端。
 * <p>
 * 业务路径只读缓存，避免在数据库事务里等待外部网络；缓存过期时异步刷新，
 * 首次启动尚未取到值时使用部署配置的折算率，并在设置页明确标为回退值。
 * <p>
 * 刷新失败会记下可读原因和失败时间，并进入一段静默期：否则设置页每次读状态都会重打外部接口，
 * 上游越慢越容易把重试打满。手动刷新（设置页按钮）不受静默期限制。
 */
@Service
public class LiveBillingExchangeRate implements BillingExchangeRate {

    private static final Logger log = LoggerFactory.getLogger(LiveBillingExchangeRate.class);
    private static final BigDecimal MIN_RATE = new BigDecimal("2");
    private static final BigDecimal MAX_RATE = new BigDecimal("20");

    private final BillingExchangeRateProperties properties;
    private final CreationBillingProperties fallback;
    private final RestClient client;
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private volatile Rate cached;
    private volatile String lastError;
    private volatile Instant lastFailureAt;
    private volatile Instant retryNotBefore;

    public LiveBillingExchangeRate(BillingExchangeRateProperties properties, CreationBillingProperties fallback) {
        this.properties = properties;
        this.fallback = fallback;
        this.client = RestClient.builder().requestFactory(factory(properties)).build();
    }

    @Override
    public Rate current() {
        if (!properties.isEnabled()) return fallback();
        Rate snapshot = cached;
        if (snapshot == null) {
            triggerRefresh();
            return fallback();
        }
        if (expired(snapshot)) {
            triggerRefresh();
            return new Rate(snapshot.usdToCny(), snapshot.fetchedAt(), Source.CACHED);
        }
        return snapshot;
    }

    @Override
    public Rate refresh() {
        if (!properties.isEnabled()) return fallback();
        if (!refreshing.compareAndSet(false, true)) return lastKnown();
        long startedAt = System.nanoTime();
        try {
            JsonNode root = client.get().uri(properties.getUrl()).retrieve().body(JsonNode.class);
            BigDecimal rate = parse(root);
            Rate next = new Rate(rate, Instant.now(), Source.LIVE);
            cached = next;
            clearFailure();
            return next;
        } catch (RuntimeException exception) {
            String reason = reasonOf(exception);
            Instant now = Instant.now();
            lastError = reason;
            lastFailureAt = now;
            retryNotBefore = now.plus(retryAfterFailure());
            log.warn("汇率获取失败 url={} 耗时={}ms 原因={}", properties.getUrl(),
                    (System.nanoTime() - startedAt) / 1_000_000, reason);
            log.debug("汇率获取异常明细", exception);
            return lastKnown();
        } finally {
            refreshing.set(false);
        }
    }

    @Override
    public String lastError() {
        return lastError;
    }

    @Override
    public Instant lastFailureAt() {
        return lastFailureAt;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warm() {
        triggerRefresh();
    }

    /** 兜底定时刷新；真正的新鲜度由 current() 发现过期后触发，配置的刷新间隔仍然生效。 */
    @Scheduled(fixedDelay = 30 * 60 * 1000L)
    public void scheduledRefresh() {
        refresh();
    }

    private void triggerRefresh() {
        if (!properties.isEnabled()) return;
        Rate snapshot = cached;
        if (snapshot != null && !expired(snapshot)) return;
        Instant blockedUntil = retryNotBefore;
        if (blockedUntil != null && Instant.now().isBefore(blockedUntil)) return;
        CompletableFuture.runAsync(this::refresh);
    }

    private boolean expired(Rate rate) {
        if (rate.fetchedAt() == null) return true;
        var interval = properties.getRefreshInterval() == null
                ? Duration.ofMinutes(30) : properties.getRefreshInterval();
        return Instant.now().isAfter(rate.fetchedAt().plus(interval));
    }

    private Rate lastKnown() {
        Rate snapshot = cached;
        return snapshot == null ? fallback()
                : new Rate(snapshot.usdToCny(), snapshot.fetchedAt(), Source.CACHED);
    }

    private Rate fallback() {
        return new Rate(fallback.getUsdToCny(), null, Source.CONFIG_FALLBACK);
    }

    private void clearFailure() {
        lastError = null;
        lastFailureAt = null;
        retryNotBefore = null;
    }

    private Duration retryAfterFailure() {
        Duration configured = properties.getRetryAfterFailure();
        return configured == null || configured.isNegative() ? Duration.ofSeconds(60) : configured;
    }

    /**
     * 把异常翻译成设置页能直接显示的一句话。
     * 只记类名会让人分不清是连接超时、读取超时还是上游直接报错，排查时等于没有信息。
     */
    private String reasonOf(RuntimeException exception) {
        if (exception instanceof RestClientResponseException response) {
            return "HTTP " + response.getStatusCode().value();
        }
        if (exception instanceof IllegalArgumentException) {
            return exception.getMessage();
        }
        Throwable cause = exception.getCause();
        if (cause instanceof SocketTimeoutException timeout) {
            String message = timeout.getMessage() == null ? "" : timeout.getMessage().toLowerCase(Locale.ROOT);
            if (message.contains("connect")) return "连接超时（" + label(properties.getConnectTimeout(), 5) + "）";
            return "读取超时（" + label(properties.getReadTimeout(), 8) + "）";
        }
        if (cause instanceof UnknownHostException) return "域名解析失败";
        if (cause instanceof ConnectException) return "连接被拒绝或不可达";
        String message = exception.getMessage();
        return message == null || message.isBlank() ? exception.getClass().getSimpleName() : message;
    }

    private String label(Duration duration, long defaultSeconds) {
        long seconds = duration == null ? defaultSeconds : duration.toSeconds();
        return Math.max(seconds, 1) + "s";
    }

    private BigDecimal parse(JsonNode root) {
        if (root == null) throw new IllegalArgumentException("汇率响应为空");
        String result = root.path("result").asText("");
        if (!result.isBlank() && !"success".equalsIgnoreCase(result))
            throw new IllegalArgumentException("汇率接口返回失败");
        JsonNode rates = root.path("rates");
        if (!rates.path("CNY").isNumber()) rates = root.path("conversion_rates");
        JsonNode cny = rates.path("CNY");
        if (!cny.isNumber()) throw new IllegalArgumentException("汇率响应缺少 CNY");
        BigDecimal rate = cny.decimalValue();
        if (rate.compareTo(MIN_RATE) < 0 || rate.compareTo(MAX_RATE) > 0)
            throw new IllegalArgumentException("汇率超出合理范围");
        return rate;
    }

    private static SimpleClientHttpRequestFactory factory(BillingExchangeRateProperties properties) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(millis(properties.getConnectTimeout()));
        factory.setReadTimeout(millis(properties.getReadTimeout()));
        return factory;
    }

    private static int millis(Duration duration) {
        long value = duration == null ? 5000 : duration.toMillis();
        return (int) Math.max(500, Math.min(30_000, value));
    }
}
