package com.nageoffer.shortlink.aigateway.observability;

import lombok.Builder;
import lombok.Getter;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.MDC;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 访问日志的字段集合。
 * <p>
 * 单独一个类而不是往 exchange 里塞 5 个 attribute：字段要能被序列化成一整组
 * （logstash encoder 的 {@code kv("access", obj)} 会把对象展开成嵌套 JSON），
 * 也方便测试直接断言字段值而不去解析字符串。
 * <p>
 * 只放「排障时真的会查」的字段。刻意没放请求体、响应体、客户端 IP 全量：
 * 前者体量大且含用户内容，后者涉及隐私，需要时再单独开开关。
 */
@Getter
@Builder
public class AccessLogFields {

    /** 租户标识；鉴权失败时为 null。 */
    private final String tenantId;

    /** 应用标识。 */
    private final String appId;

    /** 平台 API Key 标识（不是 Key 本身）。 */
    private final String keyId;

    /** 客户端请求的模型名（映射前的原始值）。 */
    private final String requestedModel;

    /** 实际路由到的上游供应商，如 openai / claude。 */
    private final String provider;

    /** 实际使用的模型名（别名映射后）。 */
    private final String model;

    /**
     * 转成 structured argument 给 logstash encoder 用。
     * <p>
     * 返回的是 {@code kv("access", map)}：encoder 会把 map 展开成 {@code access.tenantId} 这样的
     * 嵌套字段，而不是整坨 JSON 塞进一个字符串字段 —— 后者在 Loki/ELK 里没法按字段过滤。
     */
    public Object asStructuredArgument() {
        Map<String, Object> values = new LinkedHashMap<>();
        putIfPresent(values, "tenantId", tenantId);
        putIfPresent(values, "appId", appId);
        putIfPresent(values, "keyId", keyId);
        putIfPresent(values, "requestedModel", requestedModel);
        putIfPresent(values, "provider", provider);
        putIfPresent(values, "model", model);
        return StructuredArguments.kv("access", values);
    }

    private static void putIfPresent(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }
}
