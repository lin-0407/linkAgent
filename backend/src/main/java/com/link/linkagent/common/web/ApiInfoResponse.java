package com.link.linkagent.common.web;

/** API 根地址返回的服务说明。 */
public record ApiInfoResponse(
        String name,
        String status,
        String statusUrl
) {
}
