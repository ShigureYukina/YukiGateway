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
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 一条真正的成功路径：客户端 → 网关 → 假上游 → 网关 → 客户端。
 * <p>
 * <b>与 {@code GatewayHttpEndToEndSmokeTest} 的分工</b>：那个类只验证「失败也要失败得有结构」，
 * 因为环境里没有可用的上游和 Redis。于是项目里此前没有任何一条测试跑通过完整的成功链路——
 * 从鉴权、路由、配额预扣、协议适配、真实 HTTP 出站、用量结算，到响应头回填，
 * 每一环都只有单测（用桩）覆盖，从没有一次「都接上之后还能通」。
 * <p>
 * 这里把两个外部依赖都换成真的：
 * <ul>
 *   <li><b>假上游</b>用 MockWebServer：真起一个 HTTP 服务，返回可控的 OpenAI 响应。
 *       它的价值在于网关必须<b>真的发一个 HTTP 请求出去</b>——地址拼接、请求头注入、
 *       请求体序列化都在真网络上被验证，而不是在桩的返回值里被假设；</li>
 *   <li><b>Redis</b> 用 Testcontainers：配额的三段 Lua 脚本真跑，配额键真的写进去。</li>
 * </ul>
 * <p>
 * 无 Docker 时整类跳过（{@code disabledWithoutDocker = true}）。
 */
@Tag("slow")
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // 关掉所有会主动出网或依赖外部数据库的后台组件
        "short-link.ai-gateway.tenant.enabled=false",
        "short-link.ai-gateway.tenant.persistence.enabled=false",
        "short-link.ai-gateway.probe.enabled=false",
        "short-link.ai-gateway.runtime-config.enabled=false",
        "short-link.ai-gateway.upstream.key-pool-sync.enabled=false",
        "short-link.ai-gateway.sync.price.enabled=false",
        "short-link.ai-gateway.sync.model.enabled=false",
        // 打开配额，让三段 Lua 真跑
        "short-link.ai-gateway.rate-limit.enabled=true",
        "short-link.ai-gateway.rate-limit.default-token-quota-per-minute=100000",
        "short-link.ai-gateway.rate-limit.default-token-quota-per-day=1000000",
        // 假上游在 127.0.0.1 上，属于私网地址
        "short-link.ai-gateway.security.ssrf.allow-private-addresses=true",
        // 换成一眼能认出的假凭证：断言里要验证「上游收到的 Authorization 是网关注入的这把」
        "short-link.ai-gateway.upstream.provider-credentials.openai.api-key=sk-e2e-upstream",
        // 单次调用不要因为读超时等太久
        "short-link.ai-gateway.timeout-retry.read-timeout=10s",
        "short-link.ai-gateway.timeout-retry.max-retries=0"
})
class GatewaySuccessPathEndToEndTest {

    private static final int REDIS_PORT = 6379;

    private static final String OPENAI_RESPONSE = """
            {
              "id": "chatcmpl-e2e-1",
              "object": "chat.completion",
              "model": "gpt-4o-mini",
              "choices": [
                { "index": 0, "finish_reason": "stop",
                  "message": { "role": "assistant", "content": "你好，我是假上游" } }
              ],
              "usage": { "prompt_tokens": 12, "completion_tokens": 8, "total_tokens": 20 }
            }
            """;

    /**
     * SSE 三段：一个内容增量、一个带 usage 的收尾、一个终止帧。
     * <p>
     * 收尾帧的 {@code usage} 是流式配额结算的唯一依据——上游不发它，网关只能回退到
     * 「保持预扣值」，配额就会偏高。
     */
    private static final String OPENAI_SSE = """
            data: {"id":"chatcmpl-e2e-2","model":"gpt-4o-mini","choices":[{"index":0,"delta":{"role":"assistant","content":"你好"}}]}

            data: {"id":"chatcmpl-e2e-2","model":"gpt-4o-mini","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":12,"completion_tokens":8,"total_tokens":20}}

            data """;

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine"))
            .withExposedPorts(REDIS_PORT)
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));

    /**
     * 假上游。整个类共用一个实例，每个用例前清空已记录的请求。
     */
    private static final MockWebServer UPSTREAM = new MockWebServer();

    @BeforeAll
    static void startUpstream() throws IOException {
        UPSTREAM.start();
    }

    @AfterAll
    static void stopUpstream() throws IOException {
        UPSTREAM.shutdown();
    }

    /**
     * 运行期才知道端口的两个依赖必须走动态属性；{@code @SpringBootTest(properties=...)} 里写不了。
     */
    @DynamicPropertySource
    static void registerEndpointProperties(DynamicPropertyRegistry registry) {
        String baseUrl = UPSTREAM.url("/").toString();
        // 这里改的是「上游地址」，不是数据面客户端地址：网关据此把请求打到假上游。
        registry.add("short-link.ai-gateway.upstream.provider-base-url.openai", () -> baseUrl);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(REDIS_PORT));
    }

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private ReactiveStringRedisTemplate redisTemplate;

    @BeforeEach
    void resetState() throws InterruptedException {
        // 清空假上游的记录与待发响应，避免用例之间互相污染
        UPSTREAM.takeRequest(1, TimeUnit.MILLISECONDS);
        redisTemplate.execute(connection -> connection.serverCommands().flushDb()).blockLast();
    }

    /**
     * 非流式成功路径。
     * <p>
     * 一条用例串起七件事，每一件此前都只在单测里被桩验证过：
     * <ol>
     *   <li>请求经真实 HTTP 到达网关，鉴权开关关闭时按默认租户放行；</li>
     *   <li>路由解析出 openai 通道，按 yml 里的 baseUrl 拼出上游地址；</li>
     *   <li>配额预检真跑 Lua，扣掉预扣量；</li>
     *   <li>网关<b>真的发了一个 HTTP 请求</b>到假上游，路径与鉴权头都正确；</li>
     *   <li>上游响应原样返回给客户端（OpenAI 兼容协议透传）；</li>
     *   <li>按上游上报的 usage 结算配额，Redis 里的值从预扣量调整到实际用量；</li>
     *   <li>限流响应头在响应提交前回填。</li>
     * </ol>
     */
    @Test
    void shouldServeChatCompletionThroughRealUpstreamAndRealRedis() throws InterruptedException {
        UPSTREAM.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(OPENAI_RESPONSE));

        EntityExchangeResult<String> result = webTestClient.mutate()
                .responseTimeout(Duration.ofSeconds(20))
                .build()
                .post()
                .uri("/v1/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Request-Id", "e2e-success-1")
                .bodyValue("""
                        {"model":"gpt-4o-mini","max_tokens":64,
                         "messages":[{"role":"user","content":"打个招呼"}]}
                        """)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Request-Id", "e2e-success-1")
                .expectBody(String.class)
                .returnResult();

        String body = result.getResponseBody();
        Assertions.assertNotNull(body);
        Assertions.assertTrue(body.contains("你好，我是假上游"), "客户端拿到的应是上游内容，实际: " + body);
        Assertions.assertTrue(body.contains("chatcmpl-e2e-1"), "响应体应保留上游 id，实际: " + body);

        // ---- 网关真的向假上游发了请求，且发对了地方
        RecordedRequest upstreamRequest = UPSTREAM.takeRequest(5, TimeUnit.SECONDS);
        Assertions.assertNotNull(upstreamRequest, "网关没有向上游发出任何请求");
        Assertions.assertEquals("POST", upstreamRequest.getMethod());
        Assertions.assertEquals("/v1/chat/completions", upstreamRequest.getPath());
        Assertions.assertEquals("Bearer sk-e2e-upstream", upstreamRequest.getHeader("Authorization"),
                "平台凭证必须由网关注入，而不是透传客户端的 Authorization");

        String upstreamBody = upstreamRequest.getBody().readUtf8();
        Assertions.assertTrue(upstreamBody.contains("\"model\":\"gpt-4o-mini\""),
                "上游收到的请求体应含解析后的模型名，实际: " + upstreamBody);
        Assertions.assertTrue(upstreamBody.contains("打个招呼"),
                "上游收到的请求体应含用户消息，实际: " + upstreamBody);

        // ---- 配额：预扣发生过，且按 usage 结算成了实际用量
        Assertions.assertTrue(result.getResponseHeaders().containsKey("x-ratelimit-limit-tokens"),
                "开启限流时响应必须带限流头，实际响应头: " + result.getResponseHeaders());
        long minuteUsed = totalQuotaUsedFromRedis();
        Assertions.assertEquals(20L, minuteUsed,
                "结算后 Redis 里的用量应等于上游上报的 total_tokens；"
                        + "若不等于 20，说明预扣没有被正确结算（可能仍停在预扣值）");
    }

    /**
     * 流式成功路径。
     * <p>
     * 与非流式共享大部分装配，差异在 SSE 解析与用量结算的时机（流结束才结算）。
     * 单独一条的理由：流式链路的结算走 {@code doOnComplete}，
     * 与同步路径完全是两段代码，同步路径绿不代表流式绿。
     */
    @Test
    void shouldServeSseStreamThroughRealUpstream() throws InterruptedException {
        UPSTREAM.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(OPENAI_SSE));

        EntityExchangeResult<String> result = webTestClient.mutate()
                .responseTimeout(Duration.ofSeconds(20))
                .build()
                .post()
                .uri("/v1/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Request-Id", "e2e-success-stream")
                .bodyValue("""
                        {"model":"gpt-4o-mini","stream":true,"max_tokens":64,
                         "messages":[{"role":"user","content":"打个招呼"}]}
                        """)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Request-Id", "e2e-success-stream")
                .expectBody(String.class)
                .returnResult();

        String body = result.getResponseBody();
        Assertions.assertNotNull(body);
        Assertions.assertTrue(body.contains("你好") || body.contains("[DONE]"),
                "客户端应收到 SSE 数据帧，实际: " + body);

        RecordedRequest upstreamRequest = UPSTREAM.takeRequest(5, TimeUnit.SECONDS);
        Assertions.assertNotNull(upstreamRequest, "网关没有向上游发出流式请求");
        String upstreamBody = upstreamRequest.getBody().readUtf8();
        Assertions.assertTrue(upstreamBody.contains("\"stream\":true"),
                "上游收到的请求体应带 stream=true，实际: " + upstreamBody);
        Assertions.assertTrue(upstreamBody.contains("stream_options"),
                "流式请求必须带上 stream_options.include_usage，否则上游不回 usage，配额无从结算");
    }

    /**
     * 从 Redis 读出三个窗口里实际记下的用量。
     * <p>
     * 直接扫键而不是拼键：拼键要把租户、IP、模型全按服务内部的规则复现一遍，
     * 规则一改测试就假红。这里只关心「有没有一条配额记录，且值对不对」。
     */
    private long totalQuotaUsedFromRedis() {
        List<String> keys = redisTemplate.keys("short-link:ai-gateway:quota:minute:*")
                .collectList()
                .block(Duration.ofSeconds(5));
        Assertions.assertNotNull(keys, "读取配额键超时");
        Assertions.assertFalse(keys.isEmpty(), "配额开启但 Redis 里没有任何分钟窗口键，说明预检根本没跑");

        long total = 0L;
        for (String key : keys) {
            String value = redisTemplate.opsForValue().get(key).block(Duration.ofSeconds(5));
            Assertions.assertNotNull(value, "配额键 " + key + " 读取超时");
            total += Long.parseLong(value);
        }
        return total;
    }
}
