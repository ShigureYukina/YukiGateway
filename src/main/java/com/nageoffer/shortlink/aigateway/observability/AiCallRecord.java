package com.nageoffer.shortlink.aigateway.observability;

import com.nageoffer.shortlink.aigateway.tenant.TenantContext;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class AiCallRecord {

    private String requestId;

    private String provider;

    private String model;

    private String tenantId;

    private String appId;

    private String keyId;

    private Long tokenIn;

    private Long tokenOut;

    private Long latencyMillis;

    private Integer status;

    private Double cost;

    private Boolean cacheHit;

    private Long timestamp;

    /**
     * 请求身份（requestId + 租户三元组）的唯一填写点。
     * <p>
     * 这五个字段每次记账都必须原样带上，此前在三个记账点各写一遍 builder 链，
     * 任何一处漏填都会让账单导出与调用列表对不上号。
     */
    public static AiCallRecordBuilder forRequest(String requestId, TenantContext tenantContext) {
        return builder()
                .requestId(requestId)
                .tenantId(tenantContext.tenantId())
                .appId(tenantContext.appId())
                .keyId(tenantContext.keyId());
    }

    /**
     * 同样的身份，但 provider/model 取实际打中的那一路（fallback 之后与路由声明可能不同）。
     */
    public static AiCallRecordBuilder forRequest(String requestId, TenantContext tenantContext,
                                                String provider, String model) {
        return forRequest(requestId, tenantContext).provider(provider).model(model);
    }
}
