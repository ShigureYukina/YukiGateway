package com.nageoffer.shortlink.aigateway;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * 真实 HTTP 栈的端到端冒烟。
 * <p>
 * <b>为什么要有这个类</b>：项目里其余 20 个控制器测试都用 {@code WebTestClient.bindToController(...)}，
 * 只装配 Controller 这一个 bean。过滤器链、{@code @ControllerAdvice}、真实端口绑定、Spring 的
 * 请求解码与序列化——这些都在它们视野之外。断在那些地方的问题，597 条测试一条都看不出来。
 * <p>
 * 这类只跑 {@code RANDOM_PORT} 的真实容器，验三件单测很难验的事：
 * <ol>
 *   <li>{@code X-Request-Id} 是否真的在响应上出现（由 {@code GatewayResponseHeaderWebFilter} 在 beforeCommit 写入）；</li>
 *   <li>业务异常能否经由 {@code AiGatewayExceptionHandler} 映射成约定的状态码与统一错误体，而不是 500；</li>
 *   <li>{@code gateway-console} 的 SPA 回退是否真的把无扩展名路径重写到 index.html。</li>
 * </ol>
 * <p>
 * <b>边界</b>：不连真实 Redis / MySQL（本机与 CI 都没有），因此这里不覆盖配额、缓存、持久化的真实读写。
 * 数据面请求会因为缺少上游凭证或 Redis 不可达而失败，但<b>失败也得是「有结构的失败」</b>——
 * 这正是本类要盯的：任何情况下都不能变成框架默认的 500 白页，也不能丢掉 X-Request-Id。
 */
@Tag("slow")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "short-link.ai-gateway.tenant.persistence.enabled=false",
        // 关掉定时任务类后台线程，避免它们在没有 Redis 时刷日志干扰断言
        "short-link.ai-gateway.probe.enabled=false",
        "short-link.ai-gateway.runtime-config.enabled=false",
        "short-link.ai-gateway.key-pool.sync.enabled=false"
})
class GatewayHttpEndToEndSmokeTest {

    private static final String REQUEST_ID_HEADER = "X-Request-Id";

    @Autowired
    private WebTestClient webTestClient;

    /**
     * 过滤器链必须给每个响应打上 X-Request-Id。
     * <p>
     * 这条只有真实容器能验：{@code GatewayResponseHeaderWebFilter} 是 {@code WebFilter}，
     * {@code bindToController} 根本不加载它。它此前零测试。
     */
    @Test
    void shouldEchoRequestIdOnEveryResponse() {
        webTestClient.get()
                .uri("/actuator/health")
                .exchange()
                .expectHeader().exists(REQUEST_ID_HEADER);
    }

    /**
     * 客户端传了的 requestId 必须原样保留，不能被网关重新生成——
     * 否则客户端日志与服务端日志对不上，J14 的排障链条就断了。
     */
    @Test
    void shouldPreserveClientSuppliedRequestId() {
        webTestClient.get()
                .uri("/actuator/health")
                .header(REQUEST_ID_HEADER, "client-trace-abc")
                .exchange()
                .expectHeader().valueEquals(REQUEST_ID_HEADER, "client-trace-abc");
    }

    /**
     * 不存在的路径必须是 404，且返回网关统一错误体（带 traceId），不是 Spring 默认错误页。
     * <p>
     * 这对应 T3 里记的那条已修缺陷：{@code NoResourceFoundException} 曾落进兜底 handler 变成 500。
     * 那条修复当时只有手工实测，没有自动化守卫。
     */
    @Test
    void shouldReturnStructuredNotFoundInsteadOfFrameworkErrorPage() {
        EntityExchangeResult<String> result = webTestClient.get()
                .uri("/definitely-not-a-real-path")
                .exchange()
                .expectStatus().isNotFound()
                .expectHeader().exists(REQUEST_ID_HEADER)
                .expectBody(String.class)
                .returnResult();

        String body = result.getResponseBody();
        Assertions.assertNotNull(body);
        Assertions.assertTrue(body.contains("\"status\"") || body.contains("\"code\""),
                "404 也必须走网关统一错误体，实际响应: " + body);
    }

    /**
     * 数据面在配置齐全（yml 里有占位凭证）时会真的去连上游；网络不可达时必须是
     * <b>结构化的上游错误</b>，不能是 500 白页，也不能把上游主机名漏给客户端。
     * <p>
     * 这条测试的触发条件是「连不上上游」而非「缺凭证」：{@code application.yml:141} 给 openai
     * 配了占位 Key {@code sk-local-dev-placeholder}，所以缺凭证分支根本不会走到。
     * 在无外网环境里，这恰好等价于一次可控的上游不可达场景，T9 记录的「DNS 失败返回 502
     * 且不泄露内部主机名」修复正好由它守。
     * <p>
     * 超时给到 30 秒：真实 DNS 失败在部分网络环境下会先解析再超时。
     */
    @Test
    void shouldFailDataPlaneWithStructuredErrorWhenUpstreamUnreachable() {
        EntityExchangeResult<String> result = webTestClient.mutate()
                .responseTimeout(java.time.Duration.ofSeconds(30))
                .build()
                .post()
                .uri("/v1/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .header(REQUEST_ID_HEADER, "e2e-upstream-unreachable")
                .bodyValue("""
                        {"model":"gpt-4o-mini","messages":[{"role":"user","content":"ping"}]}
                        """)
                .exchange()
                .expectHeader().valueEquals(REQUEST_ID_HEADER, "e2e-upstream-unreachable")
                .expectBody(String.class)
                .returnResult();

        int status = result.getStatus().value();
        Assertions.assertNotEquals(500, status,
                "上游不可达属预期内故障，必须映射成 502/503/504，不能落到 500 兜底");

        String body = result.getResponseBody();
        Assertions.assertNotNull(body);
        Assertions.assertTrue(body.trim().startsWith("{"),
                "错误体必须是 JSON，实际: " + body);
        Assertions.assertFalse(body.contains("api.openai.com"),
                "错误体不得泄露上游真实主机名，实际: " + body);
    }

    /**
     * gateway-console 的无扩展名子路径必须回退到 index.html。
     * <p>
     * {@code GatewayConsoleSpaFallbackFilter} 此前零测试。SPA 路由打不开是 J8 的第一道坎：
     * 用户点控制台任意一个子页面都走这条路。
     */
    @Test
    void shouldServeConsoleIndexForExtensionlessConsolePath() {
        EntityExchangeResult<String> result = webTestClient.get()
                .uri("/gateway-console/tenants")
                .exchange()
                .expectBody(String.class)
                .returnResult();

        Assertions.assertEquals(200, result.getStatus().value(),
                "控制台子路径应回退到 index.html 而不是 404");
        String body = result.getResponseBody();
        Assertions.assertNotNull(body);
        Assertions.assertTrue(body.toLowerCase().contains("<html") || body.contains("<!DOCTYPE"),
                "回退目标应是控制台首页 HTML");
    }

    /**
     * 带扩展名的静态资源不能走回退，否则 index.html 会把 js/css 的请求一并吞掉，
     * 导致控制台加载出一堆 HTML 冒充脚本。
     */
    @Test
    void shouldNotFallBackForConsoleAssetWithExtension() {
        webTestClient.get()
                .uri("/gateway-console/main.js")
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .value(body -> Assertions.assertFalse(body.trim().toLowerCase().startsWith("<!doctype"),
                        "静态资源请求不应被重写成 index.html"));
    }

    /**
     * 管理端点未登录必须 401，且带网关统一错误体。
     * <p>
     * 这对应 T3 记录的缺陷：管理端点未鉴权曾返回 500 并带 Spring 默认错误页。
     * 现在由 {@code ConsoleSecurityAuditWebFilter} 自己写 401。
     */
    @Test
    void shouldRejectUnauthenticatedConsoleRequestWith401() {
        EntityExchangeResult<String> result = webTestClient.get()
                .uri("/v1/tenant-config/tenants")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody(String.class)
                .returnResult();

        String body = result.getResponseBody();
        Assertions.assertNotNull(body);
        Assertions.assertTrue(body.trim().startsWith("{"),
                "401 必须是网关统一错误体，实际: " + body);
    }

    /**
     * 关掉 DB 持久化时，健康端点不该把 MySQL 当依赖。
     * <p>
     * T2 记录过「无 MySQL 时恒 DOWN 会让探针误杀正常服务」这条缺陷，修法是
     * {@code management.health.r2dbc.enabled=${AI_GATEWAY_TENANT_DB_ENABLED:false}}。
     * 这里守住那条修复：DB 关着的时候，健康详情里不该出现 r2dbc 这一项。
     * <p>
     * <b>为什么不直接断言总状态 UP</b>：总状态含 redis 指标，宿主机上碰巧开着 6379 的 Redis 就绿、
     * 没有就 503 —— 同一份代码在不同机器上结论相反，那测的是运气不是代码。
     * （也不能简单关掉 redis 指标：readiness 分组的 include 里写死了 redis，
     * 指标一旦不存在，Spring Boot 会以 NoSuchHealthContributorException 拒绝启动。）
     * 所以拆成两条与环境无关的断言：liveness 只含 ping 必为 UP；r2dbc 必须不在场。
     */
    @Test
    void shouldNotTreatDatabaseAsHealthDependencyWhenPersistenceDisabled() {
        // 一、liveness 只含 ping，与任何外部依赖无关
        webTestClient.get()
                .uri("/actuator/health/liveness")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("UP");

        // 二、r2dbc 指标必须不存在 —— 存在就说明 persistence.enabled 的口子没接对
        EntityExchangeResult<String> result = webTestClient.get()
                .uri("/actuator/health")
                .exchange()
                .expectBody(String.class)
                .returnResult();

        String body = result.getResponseBody();
        Assertions.assertNotNull(body);
        Assertions.assertFalse(body.contains("\"r2dbc\""),
                "DB 持久化关闭时健康端点不应包含 r2dbc 指标，实际: " + body);
    }
}
