package com.nageoffer.shortlink.aigateway.web;

import com.nageoffer.shortlink.aigateway.observability.AccessLogFields;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.concurrent.TimeUnit;

/**
 * 每请求一行的访问日志。
 * <p>
 * <b>为什么必须有它</b>：此前网关只在失败时打日志（上游异常、熔断、未处理异常），
 * 正常请求一行不留。实测 5 个成功请求日志行数零增长，发 401 / 403 也一样。
 * 后果是排障时无法回答最基础的两个问题：「这个 requestId 到底有没有进来过」、
 * 「10 点半那阵子有多少请求、成色如何」。Redis 里的调用明细是运营口径（按租户/模型聚合、
 * 只留 7 天），不是面向单次请求的排障线索。
 * <p>
 * <b>为什么用 WebFilter 而不是在 controller 里打</b>：
 * <ul>
 *   <li>过滤器能看到<b>所有</b>请求，包括被鉴权层 401 拦下、根本没进 controller 的那些 ——
 *       而这恰恰是最需要留痕的一类；</li>
 *   <li>在 controller 里打拿不到最终状态码：异常由 {@code @ControllerAdvice} 转换成响应，
 *       controller 自身是正常返回的。</li>
 * </ul>
 * 用 {@code doFinally} 而不是 {@code beforeCommit}：前者覆盖「响应没提交就断开」的情况
 * （客户端取消、超时），那类请求排障时同样重要，而 {@code beforeCommit} 不会触发。
 * <p>
 * <b>为什么 logger 叫 access</b>：不挂在业务包下，方便在 logback 里单独控制它的级别与去向
 * （需要时可只留它、关掉框架的 INFO 噪音）。
 * <p>
 * <b>MDC 显式清理</b>：Reactor 的线程会复用，MDC 若泄漏到下一个任务，会把 A 请求的 requestId
 * 打到 B 的日志上。这里 put/remove 成对出现，不依赖框架自动清理。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class AccessLogWebFilter implements WebFilter {

    /**
     * 业务侧回填的补充字段（租户、模型、上游渠道）。
     * <p>
     * 由 {@code AiGatewayController} 在鉴权并解析模型后写入。访问日志不主动解析请求体 ——
     * 读 body 会消费掉它，controller 就拿不到了。
     */
    public static final String ACCESS_FIELDS_ATTRIBUTE = AccessLogWebFilter.class.getName() + ".fields";

    private static final org.slf4j.Logger ACCESS_LOG =
            org.slf4j.LoggerFactory.getLogger("access");

    private static final String MDC_REQUEST_ID = "requestId";

    private static final String REQUEST_ID_HEADER = "X-Request-Id";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();

        // 静态资源不记：控制台每页要拉十几个 js/css/图标，记了只是噪音，
        // 排障时也从不需要「这个 png 是谁请求的」。
        if (isStaticAsset(request)) {
            return chain.filter(exchange);
        }

        long startNanos = System.nanoTime();
        String method = request.getMethod().name();
        String path = request.getURI().getPath();

        return chain.filter(exchange)
                .doFinally(signal -> emit(exchange, startNanos, method, path, signal.name()));
    }

    private void emit(ServerWebExchange exchange,
                      long startNanos,
                      String method,
                      String path,
                      String signal) {
        long elapsedMicros = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - startNanos);
        HttpStatusCode status = exchange.getResponse().getStatusCode();
        AccessLogFields fields = exchange.getAttribute(ACCESS_FIELDS_ATTRIBUTE);

        // requestId 只从 attribute 读，不去读请求头。
        // 原因：GatewayResponseHeaderWebFilter 会 mutate 出一个带 X-Request-Id 的新 exchange 往下传，
        // 本过滤器排得更早，手里这个 exchange 的请求头上根本没有那个头（实测一直是 "-"）。
        // attribute 是在原始 exchange 上写的，两层都看得到。
        Object requestIdAttribute = exchange.getAttribute(
                com.nageoffer.shortlink.aigateway.web.GatewayResponseHeaderWebFilter.REQUEST_ID_ATTRIBUTE);
        String requestId = requestIdAttribute == null ? "-" : String.valueOf(requestIdAttribute);

        MDC.put(MDC_REQUEST_ID, requestId);
        try {
            ACCESS_LOG.info("http request",
                    StructuredArguments.kv("method", method),
                    StructuredArguments.kv("path", path),
                    StructuredArguments.kv("status", status == null ? 0 : status.value()),
                    StructuredArguments.kv("elapsedMicros", elapsedMicros),
                    StructuredArguments.kv("signal", signal),
                    fields == null ? StructuredArguments.kv("access", java.util.Map.of())
                            : fields.asStructuredArgument());
        } finally {
            MDC.remove(MDC_REQUEST_ID);
        }
    }

    private boolean isStaticAsset(ServerHttpRequest request) {
        String path = request.getURI().getPath();
        if (!path.startsWith("/gateway-console/")) {
            return false;
        }
        return path.endsWith(".js") || path.endsWith(".css") || path.endsWith(".ico")
                || path.endsWith(".png") || path.endsWith(".svg") || path.endsWith(".woff")
                || path.endsWith(".woff2");
    }
}