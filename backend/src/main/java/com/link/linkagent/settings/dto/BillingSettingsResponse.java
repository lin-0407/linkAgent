package com.link.linkagent.settings.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * 汇率与付费能力参考。
 * <p>
 * source 取值 LIVE / CACHED / CONFIG_FALLBACK；fetchedAt 是本地成功获取时间，不是供应商账单时间。
 * lastError / lastFailureAt 只在刷新失败时有值，用来解释“为什么现在是回退值”，业务计价不读。
 */
public record BillingSettingsResponse(
        BigDecimal usdToCny,
        String source,
        String fetchedAt,
        boolean stale,
        String note,
        String lastError,
        String lastFailureAt,
        List<PriceRangeResponse> ranges
) {
}
