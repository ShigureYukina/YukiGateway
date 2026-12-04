package com.nageoffer.shortlink.aigateway.adapter;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.nageoffer.shortlink.aigateway.dto.model.AiCanonicalChatRequest;
import com.nageoffer.shortlink.aigateway.dto.model.AiCanonicalMessage;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

class ClaudeCompatibleProviderAdapterTest {

    @Test
    void shouldNormalizeClaudeResponseToOpenAiShape() {
        ClaudeCompatibleProviderAdapter adapter = new ClaudeCompatibleProviderAdapter();
        AiCanonicalChatRequest request = AiCanonicalChatRequest.builder()
                .clientModel("claude-3-5-sonnet-compatible")
                .providerModel("claude-3-5-sonnet-latest")
                .messages(List.of(AiCanonicalMessage.builder().role("user").content("hello").build()))
                .stream(false)
                .build();

        String upstream = "{\"id\":\"msg_1\",\"content\":[{\"text\":\"world\"}]}";
        String normalized = adapter.fromUpstreamResponse(upstream, request).block();
        JSONObject jsonObject = JSON.parseObject(normalized);
        Assertions.assertEquals("chat.completion", jsonObject.getString("object"));
        Assertions.assertEquals("claude-3-5-sonnet-compatible", jsonObject.getString("model"));
        Assertions.assertEquals("world", jsonObject.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content"));
    }

    @Test
    void shouldMapClaudeUsageToOpenAiUsage() {
        ClaudeCompatibleProviderAdapter adapter = new ClaudeCompatibleProviderAdapter();
        AiCanonicalChatRequest request = request(false);

        String upstream = """
                {"id":"msg_1","content":[{"type":"text","text":"hi"}],
                 "stop_reason":"end_turn",
                 "usage":{"input_tokens":11,"output_tokens":7}}
                """;
        JSONObject normalized = JSON.parseObject(adapter.fromUpstreamResponse(upstream, request).block());

        JSONObject usage = normalized.getJSONObject("usage");
        Assertions.assertEquals(11L, usage.getLong("prompt_tokens"));
        Assertions.assertEquals(7L, usage.getLong("completion_tokens"));
        Assertions.assertEquals(18L, usage.getLong("total_tokens"));
        Assertions.assertEquals("stop", normalized.getJSONArray("choices").getJSONObject(0).getString("finish_reason"));
    }

    @Test
    void shouldSplitSystemMessageAndConvertTools() {
        ClaudeCompatibleProviderAdapter adapter = new ClaudeCompatibleProviderAdapter();
        AiCanonicalChatRequest request = AiCanonicalChatRequest.builder()
                .clientModel("claude-3-5-sonnet-compatible")
                .providerModel("claude-3-5-sonnet-latest")
                .stream(false)
                .maxTokens(64)
                .messages(List.of(
                        AiCanonicalMessage.builder().role("system").content("be brief").build(),
                        AiCanonicalMessage.builder().role("user").content("weather?").build()))
                .extra(Map.of(
                        "tools", List.of(Map.of(
                                "type", "function",
                                "function", Map.of(
                                        "name", "get_weather",
                                        "description", "lookup",
                                        "parameters", Map.of("type", "object")))),
                        "tool_choice", "auto",
                        "response_format", Map.of("type", "json_object")))
                .build();

        JSONObject payload = JSON.parseObject(JSON.toJSONString(adapter.toUpstreamRequest(request)));

        Assertions.assertEquals("be brief", payload.getString("system"));
        Assertions.assertEquals(64, payload.getIntValue("max_tokens"));
        Assertions.assertEquals(1, payload.getJSONArray("messages").size());
        JSONObject tool = payload.getJSONArray("tools").getJSONObject(0);
        Assertions.assertEquals("get_weather", tool.getString("name"));
        Assertions.assertNotNull(tool.getJSONObject("input_schema"));
        Assertions.assertEquals("auto", payload.getJSONObject("tool_choice").getString("type"));
        // 上游不认识 OpenAI 专有字段，必须被裁剪掉
        Assertions.assertFalse(payload.containsKey("response_format"));
    }

    @Test
    void shouldConvertAnthropicEventsToOpenAiChunks() {
        ClaudeCompatibleProviderAdapter adapter = new ClaudeCompatibleProviderAdapter();
        Flux<String> events = Flux.just(
                "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"model\":\"claude-3-5-sonnet-latest\",\"usage\":{\"input_tokens\":9}}}",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"hello\"}}",
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":3}}",
                "{\"type\":\"message_stop\"}");

        List<String> chunks = adapter.fromUpstreamSse(events, request(true)).collectList().block();

        Assertions.assertNotNull(chunks);
        Assertions.assertEquals(4, chunks.size());
        JSONObject roleChunk = JSON.parseObject(chunks.get(0));
        Assertions.assertEquals("assistant", roleChunk.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("delta").getString("role"));
        JSONObject textChunk = JSON.parseObject(chunks.get(1));
        Assertions.assertEquals("hello", textChunk.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("delta").getString("content"));
        JSONObject finalChunk = JSON.parseObject(chunks.get(2));
        Assertions.assertEquals("stop", finalChunk.getJSONArray("choices").getJSONObject(0).getString("finish_reason"));
        Assertions.assertEquals(12L, finalChunk.getJSONObject("usage").getLong("total_tokens"));
        Assertions.assertEquals("[DONE]", chunks.get(3));
    }

    /**
     * {@code tools} 从 {@code extra} 提升为显式字段后，Anthropic 侧仍必须拿到同一份工具定义。
     * <p>
     * 这条守的是「提升为字段不等于收窄白名单」：extra 里同时存在同名键时，
     * 映射结果不应因为多了一个 typed 字段而变化。
     */
    @Test
    void shouldMapTypedToolsToAnthropicPayload() {
        ClaudeCompatibleProviderAdapter adapter = new ClaudeCompatibleProviderAdapter();
        List<Map<String, Object>> tools = List.of(Map.of(
                "type", "function",
                "function", Map.of(
                        "name", "get_weather",
                        "description", "lookup",
                        "parameters", Map.of("type", "object"))));
        AiCanonicalChatRequest request = AiCanonicalChatRequest.builder()
                .providerModel("claude-3-5-sonnet-latest")
                .stream(false)
                .messages(List.of(AiCanonicalMessage.builder().role("user").content("weather?").build()))
                .tools(tools)
                .extra(Map.of("tools", tools))
                .build();

        JSONObject payload = JSON.parseObject(JSON.toJSONString(adapter.toUpstreamRequest(request)));

        JSONObject tool = payload.getJSONArray("tools").getJSONObject(0);
        Assertions.assertEquals("get_weather", tool.getString("name"));
        Assertions.assertNotNull(tool.getJSONObject("input_schema"));
    }

    /**
     * 上游返回非 JSON（网关、负载均衡或供应商的 HTML 错误页）时，适配器必须直接抛错。
     * <p>
     * 这条守的是「不要在畸形响应上做局部容错」：{@code JSON.parseObject} 抛出后由上层
     * {@code AiGatewayExceptionHandler} 归类为上游失败并触发回退。若这里悄悄返回空壳，
     * 客户端会拿到 200 但内容为空，比 502 更难排查。
     */
    @Test
    void shouldRejectNonJsonUpstreamBody() {
        ClaudeCompatibleProviderAdapter adapter = new ClaudeCompatibleProviderAdapter();

        Assertions.assertThrows(com.alibaba.fastjson2.JSONException.class,
                () -> adapter.fromUpstreamResponse("not-json", request(false)).block());
    }

    private AiCanonicalChatRequest request(boolean stream) {
        return AiCanonicalChatRequest.builder()
                .clientModel("claude-3-5-sonnet-compatible")
                .providerModel("claude-3-5-sonnet-latest")
                .messages(List.of(AiCanonicalMessage.builder().role("user").content("hello").build()))
                .stream(stream)
                .build();
    }
}
