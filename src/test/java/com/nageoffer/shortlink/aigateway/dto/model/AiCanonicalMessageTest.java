package com.nageoffer.shortlink.aigateway.dto.model;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * 强类型消息的展开语义。
 * <p>
 * 这里守的是一条边界：把 {@code messages} 从 Map 换成强类型，不能让客户端字段在网关里消失。
 * 未建模字段必须经由 {@code raw} 原样回到上游 payload。
 */
class AiCanonicalMessageTest {

    @Test
    void shouldCarryUnmodeledFieldsThroughRaw() {
        AiCanonicalMessage message = AiCanonicalMessage.builder()
                .role("user")
                .content("hi")
                .rawField("reasoning_content", "chain of thought")
                .rawField("cache_control", Map.of("type", "ephemeral"))
                .build();

        Map<String, Object> expanded = message.toMap();

        Assertions.assertEquals("user", expanded.get("role"));
        Assertions.assertEquals("hi", expanded.get("content"));
        Assertions.assertEquals("chain of thought", expanded.get("reasoning_content"));
        Assertions.assertEquals(Map.of("type", "ephemeral"), expanded.get("cache_control"));
    }

    @Test
    void shouldKeepExplicitFieldsOverRawOnConflict() {
        AiCanonicalMessage message = AiCanonicalMessage.builder()
                .role("assistant")
                .content("normalized")
                .rawField("content", "client-supplied")
                .rawField("role", "system")
                .build();

        Map<String, Object> expanded = message.toMap();

        // 显式字段是网关归一的结果，透传值不得覆盖它
        Assertions.assertEquals("assistant", expanded.get("role"));
        Assertions.assertEquals("normalized", expanded.get("content"));
    }

    @Test
    void shouldModelToolCallFieldsExplicitly() {
        List<Map<String, Object>> toolCalls = List.of(Map.of(
                "id", "call_1",
                "type", "function",
                "function", Map.of("name", "get_weather", "arguments", "{}")));
        AiCanonicalMessage message = AiCanonicalMessage.builder()
                .role("assistant")
                .toolCalls(toolCalls)
                .build();

        Map<String, Object> expanded = message.toMap();

        Assertions.assertEquals(toolCalls, expanded.get("tool_calls"));
        Assertions.assertFalse(expanded.containsKey("content"));
    }

    @Test
    void shouldOmitAbsentOptionalFields() {
        AiCanonicalMessage message = AiCanonicalMessage.builder()
                .role("tool")
                .content("result")
                .toolCallId("call_1")
                .build();

        Map<String, Object> expanded = message.toMap();

        Assertions.assertEquals("call_1", expanded.get("tool_call_id"));
        Assertions.assertFalse(expanded.containsKey("name"));
        Assertions.assertFalse(expanded.containsKey("tool_calls"));
    }
}
