package com.nageoffer.shortlink.aigateway.config;

import com.nageoffer.shortlink.aigateway.governance.RateLimitHeaderService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.UUID;

/**
 * 响应头统一注入。
 * <p>
 * 两件事都必须在响应提交前完成，因此用 {@code beforeCommit} 而不是在过滤器里直接写：
 * <ul>
 *   <li>{@code X-Request-Id}：请求入口即归一化，保证网关日志、响应头、上游透传是同一个 ID；</li>
 *   <li>限流响应头：由服务层在结算后写入快照，这里取出并落到响应上。</li>
 * </ul>
 * <p>
 * <b>顺序固定在最高优先级</b>：它要在所有需要 requestId 的消费者之前跑完，
 * 否则下游拿到的还是一个没有 ID 的请求。访问日志过滤器排在它之后（{@code HIGHEST_PRECEDENCE + 100}）。
 */
@Configuration
@RequiredArgsConstructor
public class GatewayResponseHeaderWebFilter {

    private static final String REQUEST_ID_HEADER = "X-Request-Id";

    /**
     * 归一化后的 requestId 存放位置。
     * <p>
     * 写 attribute 而不只是写请求头，是因为下游过滤器（如访问日志）拿到的可能是
     * mutate 之前的 exchange：本类会 {@code exchange.mutate().request(...)} 造一个新对象向下传，
     * 排在更早位置的过滤器看不到这个新对象上的头。
     * 写 attribute 让「一个请求一个 ID」这件事有唯一来源，不必让每个消费者各自去猜。
     */
    public static final String REQUEST_ID_ATTRIBUTE = GatewayResponseHeaderWebFilter.class.getName() + ".requestId";

    private final RateLimitHeaderService rateLimitHeaderService;

    /**
     * 返回的 {@link WebFilter} 同时实现 {@link Ordered}。
     * <p>
     * <b>为什么不用 {@code @Order} 注解</b>：注解加在 {@code @Configuration} 类上只影响配置类本身，
     * 加在 {@code @Bean} 方法上 Spring 也不会读 —— 判断过滤器顺序看的是<b>返回对象</b>有没有实现
     * {@link Ordered}。实测过这个坑：注解照写、日志里 requestId 依然是 {@code "-"}。
     * <p>
     * 顺序必须是最高：它负责生成 requestId，访问日志等消费者排在后面才有 ID 可读。
     */
    @Bean
    public WebFilter gatewayResponseHeadersWebFilter() {
        return new OrderedWebFilter((exchange, chain) -> {
            String requestId = resolveRequestId(exchange);
            exchange.getAttributes().put(REQUEST_ID_ATTRIBUTE, requestId);
            ServerHttpRequest mutatedRequest = exchange.getRequest().mutate()
                    .headers(headers -> headers.set(REQUEST_ID_HEADER, requestId))
                    .build();
            ServerWebExchange mutatedExchange = exchange.mutate().request(mutatedRequest).build();
            mutatedExchange.getResponse().beforeCommit(() -> {
                HttpHeaders responseHeaders = mutatedExchange.getResponse().getHeaders();
                responseHeaders.set(REQUEST_ID_HEADER, requestId);
                for (Map.Entry<String, String> entry : rateLimitHeaderService.consume(requestId).entrySet()) {
                    if (!responseHeaders.containsKey(entry.getKey())) {
                        responseHeaders.set(entry.getKey(), entry.getValue());
                    }
                }
                return Mono.empty();
            });
            return chain.filter(mutatedExchange);
        }, Ordered.HIGHEST_PRECEDENCE);
    }

    /**
     * 给 lambda 形式的 {@link WebFilter} 挂一个顺序。
     * <p>
     * lambda 无法同时实现两个接口，所以套一层。
     */
    @RequiredArgsConstructor
    private static final class OrderedWebFilter implements WebFilter, Ordered {

        private final WebFilter delegate;

        private final int order;

        @Override
        public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
            return delegate.filter(exchange, chain);
        }

        @Override
        public int getOrder() {
            return order;
        }
    }

    private String resolveRequestId(ServerWebExchange exchange) {
        String requestId = exchange.getRequest().getHeaders().getFirst(REQUEST_ID_HEADER);
        if (requestId == null || requestId.isBlank()) {
            return UUID.randomUUID().toString();
        }
        return requestId.trim();
    }
}
