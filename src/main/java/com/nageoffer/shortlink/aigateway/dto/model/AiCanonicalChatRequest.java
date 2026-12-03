package com.nageoffer.shortlink.aigateway.dto.model;

import lombok.Builder;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 网关规范化聊天请求。
 * <p>
 * 适配器只依赖这一层：{@code messages} 已归一为强类型的 {@link AiCanonicalMessage}，
 * {@code extra} 承载请求级未显式建模的透传字段。
 * <p>
 * 消息级未建模字段由 {@link AiCanonicalMessage#getRaw()} 承接，
 * 经 {@link AiCanonicalMessage#toMap()} 展开时补齐——强类型化不吞字段。
 */
@Data
@Builder
public class AiCanonicalChatRequest {

    private String provider;

    private String clientModel;

    private String providerModel;

    private Boolean stream;

    private Double temperature;

    private Integer maxTokens;

    private List<AiCanonicalMessage> messages;

    private Map<String, Object> metadata;

    /**
     * 客户端原始扩展字段，由适配器按上游协议决定合并或裁剪。
     */
    private Map<String, Object> extra;
}
