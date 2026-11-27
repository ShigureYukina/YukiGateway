package com.nageoffer.shortlink.aigateway.config;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 控制台 SPA 回退规则的边界锁。
 * <p>
 * {@link GatewayHttpEndToEndSmokeTest} 已经从真实 HTTP 栈验了两条主路径（子路径回退、
 * 带扩展名不回退）。这里补的是它在真实栈里不好构造的边界：路径前缀的相似性陷阱。
 * <p>
 * 过滤器用 {@code path.startsWith("/gateway-console")} 判断，没有结尾斜杠。这意味着
 * {@code /gateway-consolefoo} 也会被当成控制台路径吞进回退逻辑。这不是本次要修的行为
 * （控制台资源都在这个前缀下，实际不冲突），但需要用测试把现状钉住：
 * 将来若要收紧成精确前缀，改这里就会立刻红，而不是等用户发现某个接口被吞。
 */
class GatewayConsoleSpaFallbackFilterTest {

    private WebFilter filter;
    private AtomicReference<ServerWebExchange> forwarded;

    @BeforeEach
    void setUp() {
        filter = new GatewayConsoleSpaFallbackFilter().gatewayConsoleSpaFallbackWebFilter();
        forwarded = new AtomicReference<>();
    }

    /** 记录过滤器往下游传了什么请求，用来判断它有没有改写路径。 */
    private WebFilterChain capturingChain() {
        return exchange -> {
            forwarded.set(exchange);
            return Mono.empty();
        };
    }

    private String forwardedPath() {
        return forwarded.get().getRequest().getPath().value();
    }

    @Test
    void shouldForwardBareConsolePathToIndex() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/gateway-console").build());

        filter.filter(exchange, capturingChain()).block();

        Assertions.assertEquals("/gateway-console/index.html", forwardedPath(),
                "/gateway-console 必须落到首页，不能 404");
    }

    @Test
    void shouldForwardConsolePathWithTrailingSlashToIndex() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/gateway-console/").build());

        filter.filter(exchange, capturingChain()).block();

        Assertions.assertEquals("/gateway-console/index.html", forwardedPath());
    }

    @ParameterizedTest(name = "/gateway-console{0}")
    @ValueSource(strings = {"/tenants", "/audit/logs", "/rate-limit", "/routing/channels"})
    void shouldForwardExtensionlessSubPathToIndex(String suffix) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/gateway-console" + suffix).build());

        filter.filter(exchange, capturingChain()).block();

        Assertions.assertEquals("/gateway-console/index.html", forwardedPath(),
                "无扩展名子路径必须回退，否则用户刷新页面会 404");
    }

    /**
     * 带扩展名的请求原样放过。若被重写成 HTML，浏览器会把 index.html 当脚本执行，
     * 控制台整页白屏。
     */
    @ParameterizedTest(name = "/gateway-console{0}")
    @ValueSource(strings = {"/main.js", "/style.css", "/logo.png", "/favicon.ico", "/vendor/x.min.js"})
    void shouldPassThroughConsoleAssetWithExtension(String suffix) {
        String original = "/gateway-console" + suffix;
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get(original).build());

        filter.filter(exchange, capturingChain()).block();

        Assertions.assertEquals(original, forwardedPath(),
                "静态资源路径不得被改写");
    }

    @Test
    void shouldNotTouchNonConsolePaths() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/v1/chat/completions").build());

        filter.filter(exchange, capturingChain()).block();

        Assertions.assertEquals("/v1/chat/completions", forwardedPath(),
                "数据面请求与过滤器无关，必须原样通过");
    }

    @Test
    void shouldNotTouchManagementApiEvenWithDotsInPath() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/v1/tenant-config/tenants/a.b").build());

        filter.filter(exchange, capturingChain()).block();

        Assertions.assertEquals("/v1/tenant-config/tenants/a.b", forwardedPath(),
                "只有 /gateway-console 前缀才归本过滤器管");
    }
}
