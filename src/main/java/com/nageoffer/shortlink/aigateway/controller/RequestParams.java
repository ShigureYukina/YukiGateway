package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;

import java.util.Map;

/**
 * 管理面请求参数的轻量校验工具。
 * <p>
 * 现有 14 个写端点以 {@code Map<String,Object>} 传参，改成强类型 DTO 是较大的重构；
 * 这里先提供统一的必填/类型校验入口，让端点在入口处就能拒绝空值与错误类型，
 * 避免脏参数一路透传到 service 与数据库（审计 A16）。
 */
final class RequestParams {

    private RequestParams() {
    }

    static String requireText(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        String text = value == null ? null : String.valueOf(value).trim();
        if (text == null || text.isEmpty()) {
            throw new AiGatewayClientException(AiGatewayErrorCode.BAD_REQUEST, "缺少或为空: " + key);
        }
        return text;
    }

    static boolean requireBoolean(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        if (value instanceof Boolean bool) {
            return bool;
        }
        // 字符串 "true"/"false" 在运行时配置里是合法写法，管理面同样接受
        if (value instanceof String text && ("true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text))) {
            return Boolean.parseBoolean(text);
        }
        throw new AiGatewayClientException(AiGatewayErrorCode.BAD_REQUEST, key + " 必须是布尔值");
    }
}
