package com.nageoffer.shortlink.aigateway.adapter;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.nageoffer.shortlink.aigateway.dto.model.AiCanonicalChatRequest;
import com.nageoffer.shortlink.aigateway.dto.model.AiCanonicalMessage;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;

class OpenAiCompatibleProviderAdapterTest {

    @Test
    void shouldMapCanonicalRequestToOpenAiPayload() {
        OpenAiCompatibleProviderAdapter adapter = new OpenAiCompatibleProviderAdapter();
        AiCanonicalChatRequest request = AiCanonicalChatRequest.builder()
                .providerModel("gpt-4o-mini")
                .messages(List.of(AiCanonicalMessage.builder().role("user").content("hello").build()))
                .stream(false)
                .temperature(0.2)
                .maxTokens(128)
                .build();

        Object payload = adapter.toUpstreamRequest(request);
        String json = JSON.toJSONString(payload);
        Assertions.assertTrue(json.contains("\"model\":\"gpt-4o-mini\""));
        Assertions.assertTrue(json.contains("\"max_tokens\":128"));
    }

    @Test
    void shouldPassThroughUnknownOpenAiFields() {
        OpenAiCompatibleProviderAdapter adapter = new OpenAiCompatibleProviderAdapter();
        AiCanonicalChatRequest request = AiCanonicalChatRequest.builder()
                .providerModel("gpt-4o-mini")
                .messages(List.of(AiCanonicalMessage.builder().role("user").content("hello").build()))
                .stream(false)
                .extra(Map.of("top_p", 0.9, "seed", 7, "response_format", Map.of("type", "json_object")))
                .build();

        JSONObject payload = JSON.parseObject(JSON.toJSONString(adapter.toUpstreamRequest(request)));

        Assertions.assertEquals(0.9D, payload.getDoubleValue("top_p"));
        Assertions.assertEquals(7, payload.getIntValue("seed"));
        Assertions.assertEquals("json_object", payload.getJSONObject("response_format").getString("type"));
    }

    @Test
    void shouldForceIncludeUsageForStreamingRequests() {
        OpenAiCompatibleProviderAdapter adapter = new OpenAiCompatibleProviderAdapter();
        AiCanonicalChatRequest request = AiCanonicalChatRequest.builder()
                .providerModel("gpt-4o-mini")
                .messages(List.of(AiCanonicalMessage.builder().role("user").content("hello").build()))
                .stream(true)
                .build();

        JSONObject payload = JSON.parseObject(JSON.toJSONString(adapter.toUpstreamRequest(request)));

        // 关掉 usage 回传，流式链路就只能按预估值结算配额
        Assertions.assertTrue(payload.getJSONObject("stream_options").getBooleanValue("include_usage"));
    }

    @Test
    void shouldKeepExplicitFieldsOverExtraFields() {
        OpenAiCompatibleProviderAdapter adapter = new OpenAiCompatibleProviderAdapter();
        AiCanonicalChatRequest request = AiCanonicalChatRequest.builder()
                .providerModel("gpt-4o-mini")
                .messages(List.of(AiCanonicalMessage.builder().role("user").content("hello").build()))
                .stream(false)
                .maxTokens(64)
                .extra(Map.of("max_tokens", 999))
                .build();

        JSONObject payload = JSON.parseObject(JSON.toJSONString(adapter.toUpstreamRequest(request)));

        Assertions.assertEquals(64, payload.getIntValue("max_tokens"));
    }

    @Test
    void shouldPassThroughUnmodeledMessageFields() {
        OpenAiCompatibleProviderAdapter adapter = new OpenAiCompatibleProviderAdapter();
        // 消息级未建模字段（reasoning_content 等）强类型化后仍必须原样到达上游
        AiCanonicalChatRequest request = AiCanonicalChatRequest.builder()
                .providerModel("gpt-4o-mini")
                .messages(List.of(AiCanonicalMessage.builder()
                        .role("assistant")
                        .content("hi")
                        .rawField("reasoning_content", "thought")
                        .build()))
                .stream(false)
                .build();

        JSONObject payload = JSON.parseObject(JSON.toJSONString(adapter.toUpstreamRequest(request)));
        JSONObject message = payload.getJSONArray("messages").getJSONObject(0);

        Assertions.assertEquals("thought", message.getString("reasoning_content"));
        Assertions.assertEquals("hi", message.getString("content"));
    }

    /**
     * 请求级字段必须全量透传，<b>不设白名单</b>。
     * <p>
     * 这是 2026-12-03 定下的产品决定：{@code capabilities.md} §1 把「字段透传」写成对外能力，
     * 收窄成白名单会让实现与文档承诺矛盾——客户端升级后新增的参数会被静默丢弃，
     * 表现为「网关支持 OpenAI 兼容」但某些新特性就是不生效，且没有任何报错。
     * <p>
     * 这条用例故意用一组谁都不会去白名单里列的字段名：若日后有人加了白名单，
     * 这里会直接失败，而不是等到线上才发现。
     */
    @Test
    void shouldPassThroughEveryRequestLevelFieldWithoutWhitelist() {
        OpenAiCompatibleProviderAdapter adapter = new OpenAiCompatibleProviderAdapter();
        Map<String, Object> futureParams = Map.of(
                "logprobs", true,
                "top_logprobs", 3,
                "parallel_tool_calls", false,
                "service_tier", "flex",
                "some_upstream_specific_param", "x");
        AiCanonicalChatRequest request = AiCanonicalChatRequest.builder()
                .providerModel("gpt-4o-mini")
                .messages(List.of(AiCanonicalMessage.builder().role("user").content("hi").build()))
                .stream(false)
                .extra(futureParams)
                .build();

        JSONObject payload = JSON.parseObject(JSON.toJSONString(adapter.toUpstreamRequest(request)));

        futureParams.forEach((key, value) ->
                Assertions.assertEquals(value, payload.get(key), "字段 " + key + " 被白名单吞掉了"));
    }

    /**
     * OpenAI 协议在网关里是<b>纯透传</b>：{@code fromUpstreamSse} 直接返回上游 Flux。
     * <p>
     * 这条断言短得像废话，但它锁的是一个协议假设：网关不做 OpenAI 流式改写，
     * 上游 chunk 到达客户端时逐字不变（含 {@code data: [DONE]} 这一帧）。
     * 谁日后在 OpenAI 路径上加了改写，这里会立刻失败。
     */
    @Test
    void shouldPassThroughOpenAiSseChunksVerbatim() {
        OpenAiCompatibleProviderAdapter adapter = new OpenAiCompatibleProviderAdapter();
        AiCanonicalChatRequest request = AiCanonicalChatRequest.builder()
                .providerModel("gpt-4o-mini")
                .messages(List.of(AiCanonicalMessage.builder().role("user").content("hello").build()))
                .stream(true)
                .build();

        Flux<String> upstream = Flux.just("data: hello\n\n", "data: [DONE]\n\n");
        StepVerifier.create(adapter.fromUpstreamSse(upstream, request))
                .expectNext("data: hello\n\n")
                .expectNext("data: [DONE]\n\n")
                .verifyComplete();
    }
}
