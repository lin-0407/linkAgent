package com.link.linkagent.settings.dto;

/**
 * 可动态修改的数值型运行期设置。
 * <p>
 * 与枚举值分开：前端据此渲染滑块，min/max/step 由服务端给，不在页面里写死，
 * 避免两边范围不一致。value 是当前生效值（DB 覆盖值或配置默认值）。
 */
public record RuntimeNumberResponse(
        String key,
        String name,
        int value,
        int min,
        int max,
        int step,
        String unit,
        String description
) {
}
