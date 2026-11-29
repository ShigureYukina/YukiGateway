package com.nageoffer.shortlink.aigateway.config;

import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 管理面请求参数的轻量校验工具。
 * <p>
 * 现有 14 个写端点以 {@code Map<String,Object>} 传参，改成强类型 DTO 是较大的重构；
 * 这里先提供统一的必填/类型校验入口，让端点在入口处就能拒绝空值与错误类型，
 * 避免脏参数一路透传到 service 与数据库（审计 A16）。
 */
public final class RequestParams {

    private RequestParams() {
    }

    public static String requireText(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        String text = value == null ? null : String.valueOf(value).trim();
        if (text == null || text.isEmpty()) {
            throw new AiGatewayClientException(AiGatewayErrorCode.BAD_REQUEST, "缺少或为空: " + key);
        }
        return text;
    }

    public static boolean requireBoolean(Map<String, Object> request, String key) {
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

    /**
     * 布尔或布尔字符串（控制台表单提交过来的是字符串）。
     * <p>
     * 无法识别时返回 {@code null}，语义是「本次不改这个字段」，而不是「设成 false」。
     */
    public static Boolean optionalBooleanText(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof String text) {
            if ("true".equalsIgnoreCase(text)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(text)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    public static Boolean optionalBoolean(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        return value instanceof Boolean bool ? bool : null;
    }

    /** 原样保留字符串（不 trim），用于策略名这类「空串也合法」的字段。 */
    public static String optionalString(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        return value instanceof String text ? text : null;
    }

    /**
     * trim 后的非空字符串；缺失、空白串与错误类型都返回 {@code null}（= 本次不修改该字段）。
     * <p>
     * 必须 trim：路由配置里的 provider 名与策略名会直接和枚举、{@code providerBaseUrl} 的键对齐，
     * 从控制台粘贴进来的 " claude " 不 trim 就匹配不上。
     */
    public static String optionalNonBlankString(Map<String, Object> request, String key) {
        String text = optionalString(request, key);
        return text == null || text.isBlank() ? null : text.trim();
    }

    /** 任意可解析的长整数（含 0 与负数），解析失败返回 {@code null}。 */
    public static Long optionalLong(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** 必须能解析成正整数；0、负数与非数字都返回 {@code null}。 */
    public static Long optionalPositiveLong(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        if (value == null) {
            return null;
        }
        try {
            long parsed = Long.parseLong(String.valueOf(value));
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** 键值都 trim、丢掉任一侧为空的条目；非 Map 返回 null。 */
    public static Map<String, String> optionalNonBlankMap(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        map.forEach((k, v) -> {
            String entryKey = k == null ? null : String.valueOf(k).trim();
            String entryValue = v == null ? "" : String.valueOf(v).trim();
            if (entryKey != null && !entryKey.isEmpty() && !entryValue.isEmpty()) {
                normalized.put(entryKey, entryValue);
            }
        });
        return normalized;
    }

    /** 原样保留（不 trim、不去重），用于黑名单词这类字面量。 */
    public static Set<String> optionalStringSet(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        if (!(value instanceof List<?> list)) {
            return null;
        }
        return list.stream().map(String::valueOf).collect(Collectors.toSet());
    }

    /** trim、丢空串、去重；空列表原样返回，由调用方决定要不要落库。 */
    public static List<String> optionalStringList(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        if (!(value instanceof List<?> list)) {
            return null;
        }
        return list.stream()
                .map(String::valueOf)
                .map(String::trim)
                .filter(each -> !each.isBlank())
                .distinct()
                .toList();
    }
}