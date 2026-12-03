package com.nageoffer.shortlink.aigateway.dto.model;

import lombok.Builder;
import lombok.Data;
import lombok.Singular;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网关规范化消息。
 * <p>
 * 只把 OpenAI 对话协议里语义固定的字段显式建模：{@code role}、{@code content}、
 * {@code name}、{@code tool_calls}、{@code tool_call_id}。
 * <p>
 * 其余字段（{@code reasoning_content}、多模态扩展、各上游私有字段）收进
 * {@link #raw}，序列化时按「显式字段优先、raw 补齐」的顺序合并回去。
 * 这样强类型化不会让任何客户端字段在网关里消失——这是本类型存在的边界。
 */
@Data
@Builder
public class AiCanonicalMessage {

    private String role;

    /** 字符串或多模态内容块数组，与 OpenAI 协议一致。 */
    private Object content;

    private String name;

    private List<Map<String, Object>> toolCalls;

    private String toolCallId;

    /** 未显式建模的字段，序列化时补齐到消息对象末尾。 */
    @Singular("rawField")
    private Map<String, Object> raw;

    /**
     * 展开为上游可直接发送的消息 Map。
     * <p>
     * 显式建模的字段先写，{@code raw} 用 {@code putIfAbsent} 补齐：
     * 同名键以显式字段为准，避免透传值覆盖网关的归一结果。
     */
    public Map<String, Object> toMap() {
        Map<String, Object> message = new LinkedHashMap<>();
        if (role != null) {
            message.put("role", role);
        }
        if (content != null) {
            message.put("content", content);
        }
        if (name != null) {
            message.put("name", name);
        }
        if (toolCalls != null && !toolCalls.isEmpty()) {
            message.put("tool_calls", toolCalls);
        }
        if (toolCallId != null) {
            message.put("tool_call_id", toolCallId);
        }
        if (raw != null) {
            raw.forEach(message::putIfAbsent);
        }
        return message;
    }
}
