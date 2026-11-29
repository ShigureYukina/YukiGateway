package com.nageoffer.shortlink.aigateway;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Anthropic 上游的协议适配，走真实 HTTP。
 * <p>
 * <b>这是 T5「待验：真实 OpenAI / Anthropic 上游下的协议适配」在本机能做到的最接近的一次。</b>
 * 手上没有真实的 Anthropic Key，所以用 MockWebServer 扮演 Anthropic：它按 Messages API 的
 * 线格式返回 {@code content} 块、{@code stop_reason}、{@code input_tokens/output_tokens}，
 * 以及真实的 SSE 事件序列（{@code message_start} / {@code content_block_delta} / {@code message_stop}）。
 * <p>
 * <b>它比 adapter 单测多验什么</b>：{@code ClaudeCompatibleProviderAdapterTest} 直接调
 * {@code fromUpstreamResponse(...)} 传字符串进去，验的是转换函数本身。这里验的是
 * 「整条装配接上之后，网关是否真的按 Anthropic 的方式请求、并按 OpenAI 的方式回应客户端」：
 * <ul>
 *   <li>上游路径是不是 {@code /v1/messages}（由 {@code provider-chat-path} 决定）；</li>
 *   <li>鉴权头是不是 {@code x-api-key} 且没有 {@code Bearer} 前缀（Anthropic 的规矩）；</li>
 *   <li>请求体是不是 Messages API 形状（{@code max_tokens} 必填、{@code system} 被拆出来）；</li>
 *   <li>客户端拿到的仍是 OpenAI 形状（{@code choices[0].message.content} + {@code usage.total_tokens}）；</li>
 *   <li>流式：Anthropic 事件被翻译成 {@code chat.completion.chunk} 并以 {@code [DONE]} 收尾。</li>
 * </ul>
 * <p>
 * 不需要 Redis：这条链路不涉及配额。
 */
@Tag("slow")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "short-link.ai-gateway.tenant.enabled=false",
        "short-link.ai-gateway.tenant.persistence.enabled=false",
        "short-link.ai-gateway.probe.enabled=false",
        "short-link.ai-gateway.runtime-config.enabled=false",
        "short-link.ai-gateway.upstream.key-pool-sync.enabled=false",
        "short-link.ai-gateway.sync.price.enabled=false",
        "short-link.ai-gateway.sync.model.enabled=false",
        "short-link.ai-gateway.rate-limit.enabled=false",
        "short-link.ai-gateway.security.ssrf.allow-private-addresses=true",
        "short-link.ai-gateway.timeout-retry.read-timeout=10s",
        "short-link.ai-gateway.timeout-retry.max-retries=0",
        // 直接指定 claude，绕过优先级选择
        "short-link.ai-gateway.upstream.default-provider=claude",
        "short-link.ai-gateway.routing.provider-priority=claude",
        "short-link.ai-gateway.upstream.provider-credentials.claude.api-key=sk-ant-e2e",
        // Anthropic 的凭证放在 x-api-key 里、不带 scheme；这两项 yml 已有，这里写出来是因为
        // 本类断言的就是它们，改成别的值测试应该失败
        "short-link.ai-gateway.upstream.provider-credentials.claude.auth-header=x-api-key",
        "short-link.ai-gateway.upstream.provider-credentials.claude.auth-scheme=",
        "short-link.ai-gateway.upstream.provider-chat-path.claude=/v1/messages"
})
class AnthropicUpstreamProtocolEndToEndTest {

    /**
     * Anthropic Messages API 的响应形状：content 是块数组，用量字段名与 OpenAI 不同。
     */
    private static final String ANTHROPIC_RESPONSE = """
            {
              "id": "msg_e2e_1",
              "type": "message",
              "role": "assistant",
              "model": "claude-3-5-sonnet-20241022",
              "content": [ { "type": "text", "text": "你好，我是 Claude" } ],
              "stop_reason": "end_turn",
              "usage": { "input_tokens": 14, "output_tokens": 9 }
            }
            """;

    /**
     * Anthropic 的 SSE 序列。与 OpenAI 完全不同：事件有名字，内容在 delta 的 text_delta 里。
     */
    private static final String ANTHROPIC_SSE = """
            event: message_start
            data: {"type":"message_start","message":{"id":"msg_e2e_2","model":"claude-3-5-sonnet-20241022","usage":{"input_tokens":14,"output_tokens":0}}}

            event: content_block_start
            data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"你好"}}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":9}}

            event: message_stop
            data: {"type":"message_stop"}

            """;

    private static final MockWebServer UPSTREAM = new MockWebServer();

    @BeforeAll
    static void startUpstream() throws IOException {
        UPSTREAM.start();
    }

    @AfterAll
    static void stopUpstream() throws IOException {
        UPSTREAM.shutdown();
    }

    @DynamicPropertySource
    static void registerUpstreamBaseUrl(DynamicPropertyRegistry registry) {
        registry.add("short-link.ai-gateway.upstream.provider-base-url.claude",
                () -> UPSTREAM.url("/").toString());
    }

    @Autowired
    private WebTestClient webTestClient;

    @BeforeEach
    void clearQueue() throws InterruptedException {
        UPSTREAM.takeRequest(1, TimeUnit.MILLISECONDS);
    }

    /**
     * 非流式：请求按 Anthropic 规格发出，响应翻成 OpenAI 形状交给客户端。
     */
    @Test
    void shouldSpeakAnthropicUpstreamAndOpenAiToClient() throws InterruptedException {
        UPSTREAM.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(ANTHROPIC_RESPONSE));

        EntityExchangeResult<String> result = webTestClient.mutate()
                .responseTimeout(Duration.ofSeconds(20))
                .build()
                .post()
                .uri("/v1/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"model":"claude-3-5-sonnet-latest","max_tokens":128,
                         "messages":[{"role":"system","content":"你是简洁的助手"},
                                     {"role":"user","content":"打个招呼"}]}
                        """)
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult();

        // ---- 上游一侧：确实用了 Anthropic 的路径与鉴权方式
        RecordedRequest upstreamRequest = UPSTREAM.takeRequest(5, TimeUnit.SECONDS);
        Assertions.assertNotNull(upstreamRequest, "网关没有向 Anthropic 上游发出请求");
        Assertions.assertEquals("/v1/messages", upstreamRequest.getPath(),
                "Anthropic 的补全入口是 /v1/messages，不是 /v1/chat/completions");
        Assertions.assertEquals("sk-ant-e2e", upstreamRequest.getHeader("x-api-key"),
                "Anthropic 用 x-api-key 头携带凭证");
        Assertions.assertNull(upstreamRequest.getHeader("Authorization"),
                "不该同时发 Authorization：Anthropic 不认它，还会把平台 Key 暴露给一个不需要它的上游");
        Assertions.assertEquals("2023-06-01", upstreamRequest.getHeader("anthropic-version"),
                "Anthropic 要求带版本头，缺了会 400");

        String upstreamBody = upstreamRequest.getBody().readUtf8();
        Assertions.assertTrue(upstreamBody.contains("\"max_tokens\":128"),
                "Messages API 的 max_tokens 必填，应原样传下去，实际: " + upstreamBody);
        Assertions.assertTrue(upstreamBody.contains("\"system\""),
                "OpenAI 的 system 角色必须被拆成 Anthropic 的顶层 system 字段，实际: " + upstreamBody);
        Assertions.assertFalse(upstreamBody.contains("\"role\":\"system\""),
                "system 不能留在 messages 数组里：Anthropic 会拒收，实际: " + upstreamBody);

        // ---- 客户端一侧：拿到的是 OpenAI 形状，不是 Anthropic 原始响应
        String body = result.getResponseBody();
        Assertions.assertNotNull(body);
        Assertions.assertTrue(body.contains("\"object\":\"chat.completion\""),
                "客户端应拿到 OpenAI 的 object 类型，实际: " + body);
        Assertions.assertTrue(body.contains("你好，我是 Claude"), "内容应完整转出，实际: " + body);
        Assertions.assertTrue(body.contains("\"finish_reason\":\"stop\""),
                "Anthropic 的 end_turn 应映射为 OpenAI 的 stop，实际: " + body);
        Assertions.assertFalse(body.contains("input_tokens"),
                "用量字段必须翻译成 OpenAI 命名，客户端不该看到 Anthropic 的原字段，实际: " + body);
        // input 14 + output 9
        Assertions.assertTrue(body.contains("\"total_tokens\":23"),
                "usage 应换算成 OpenAI 的 total_tokens（14+9=23），实际: " + body);
    }

    /**
     * 流式：Anthropic 事件序列被翻成 OpenAI chunk 流。
     * <p>
     * 这条覆盖 adapter 里最容易出错的一段：事件类型是 Anthropic 独有的
     * （{@code content_block_delta} 等），不翻译的话客户端拿到的是无法解析的流。
     */
    @Test
    void shouldTranslateAnthropicSseIntoOpenAiChunks() throws InterruptedException {
        UPSTREAM.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(ANTHROPIC_SSE));

        EntityExchangeResult<String> result = webTestClient.mutate()
                .responseTimeout(Duration.ofSeconds(20))
                .build()
                .post()
                .uri("/v1/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"model":"claude-3-5-sonnet-latest","stream":true,"max_tokens":128,
                         "messages":[{"role":"user","content":"打个招呼"}]}
                        """)
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult();

        String body = result.getResponseBody();
        Assertions.assertNotNull(body);
        Assertions.assertTrue(body.contains("chat.completion.chunk"),
                "流里的每个 data 帧应是 OpenAI chunk，实际: " + body);
        Assertions.assertTrue(body.contains("你好"), "文本增量应被翻出来，实际: " + body);
        Assertions.assertTrue(body.contains("[DONE]"),
                "OpenAI 流以 [DONE] 收尾，客户端会一直等到它才认为流结束，实际: " + body);
        Assertions.assertFalse(body.contains("content_block_delta"),
                "Anthropic 的事件类型不该漏给客户端，实际: " + body);

        RecordedRequest upstreamRequest = UPSTREAM.takeRequest(5, TimeUnit.SECONDS);
        Assertions.assertNotNull(upstreamRequest);
        Assertions.assertTrue(upstreamRequest.getBody().readUtf8().contains("\"stream\":true"),
                "流式请求必须向 Anthropic 声明 stream=true");
    }
}
