package com.nageoffer.shortlink.aigateway.web;

import ch.qos.logback.classic.Logger;
import com.nageoffer.shortlink.aigateway.observability.AccessLogFields;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 访问日志「真的会打」的端到端断言。
 * <p>
 * 用 logback 的 {@link ListAppender} 直接挂到 {@code access} 这个 logger 上抓事件，
 * 比读 stdout 稳（不受其他 logger 干扰、不需要解析输出）。
 * <p>
 * <b>这条测试守的是「零日志」那个缺口</b>：改动前正常请求一行不留，
 * 如果这个过滤器哪天被删掉或被条件化关掉，这条会立刻红。
 */
class AccessLogWebFilterTest {

    private final AccessLogWebFilter filter = new AccessLogWebFilter();

    private Logger accessLogger;

    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void attachAppender() {
        accessLogger = (Logger) LoggerFactory.getLogger("access");
        appender = new ListAppender<>();
        appender.start();
        accessLogger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        accessLogger.detachAppender(appender);
        appender.stop();
    }

    @Test
    void shouldEmitOneLineForSuccessfulRequest() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions")
                        .header("X-Request-Id", "req-abc")
                        .build());
        exchange.getAttributes().put(AccessLogWebFilter.ACCESS_FIELDS_ATTRIBUTE,
                AccessLogFields.builder().tenantId("demo-tenant").requestedModel("gpt-4o-mini").build());

        filter.filter(exchange, okChain()).block();

        Assertions.assertEquals(1, appender.list.size(), "一个请求必须留一行访问日志");
        ILoggingEvent event = appender.list.get(0);
        Assertions.assertEquals("access", event.getLoggerName());

        // 结构化参数不走 getFormattedMessage（那只是「http request」这个模板），
        // 必须从实参数组里取 —— 这也正是 encoder 实际消费的东西
        String rendered = renderArguments(event);
        Assertions.assertTrue(rendered.contains("POST"), "应记录方法：" + rendered);
        Assertions.assertTrue(rendered.contains("/v1/chat/completions"), "应记录路径：" + rendered);
        Assertions.assertTrue(rendered.contains("demo-tenant"), "应记录租户：" + rendered);
    }

    @Test
    void shouldStillEmitWhenChainFails() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions").build());
        WebFilterChain failing = ex -> Mono.error(new IllegalStateException("boom"));

        filter.filter(exchange, failing).onErrorResume(ex -> Mono.empty()).block();

        Assertions.assertEquals(1, appender.list.size(),
                "请求失败也必须留痕 —— 这正是排障时最需要的一类");
    }

    @Test
    void shouldSkipConsoleStaticAssets() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/gateway-console/main.js").build());

        filter.filter(exchange, okChain()).block();

        Assertions.assertTrue(appender.list.isEmpty(),
                "控制台静态资源不该进访问日志，否则每开一页就多十几条噪音");
    }

    @Test
    void shouldRecordStatusFromResponse() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions").build());
        WebFilterChain unauthorized = ex -> {
            ex.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return ex.getResponse().setComplete();
        };

        filter.filter(exchange, unauthorized).block();

        ILoggingEvent event = appender.list.get(0);
        String rendered = renderArguments(event);
        Assertions.assertTrue(rendered.contains("401"),
                "被鉴权拦下的请求要能看出状态码，实际：" + rendered);
    }

    /**
     * 把结构化参数拼成可读字符串。
     * <p>
     * {@code getFormattedMessage()} 只回消息模板本身（「http request」），
     * {@code kv(...)} 的值都在实参数组里、由 encoder 负责展开。测试要断言的是后者。
     */
    private String renderArguments(ILoggingEvent event) {
        Object[] arguments = event.getArgumentArray();
        if (arguments == null) {
            return event.getFormattedMessage();
        }
        StringBuilder builder = new StringBuilder(event.getFormattedMessage());
        for (Object each : arguments) {
            // StructuredArgument 的 toString 就是 "key=value" 形式，值里的嵌套 Map 也会展开
            builder.append(' ').append(String.valueOf(each));
        }
        return builder.toString();
    }

    private WebFilterChain okChain() {
        return ex -> {
            ex.getResponse().setStatusCode(HttpStatus.OK);
            return ex.getResponse().setComplete();
        };
    }
}