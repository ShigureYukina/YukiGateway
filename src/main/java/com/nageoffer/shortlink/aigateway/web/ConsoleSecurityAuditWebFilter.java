package com.nageoffer.shortlink.aigateway.web;

import com.alibaba.fastjson2.JSON;
import com.nageoffer.shortlink.aigateway.audit.AuditLogService;
import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.dto.resp.AiGatewayErrorRespDTO;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorMapper;
import com.nageoffer.shortlink.aigateway.security.ConsoleAuthService;
import com.nageoffer.shortlink.aigateway.security.ConsoleRequestPaths;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Configuration
@RequiredArgsConstructor
public class ConsoleSecurityAuditWebFilter {

    private final AiGatewayProperties properties;

    private final ConsoleAuthService consoleAuthService;

    private final AuditLogService auditLogService;

    @Bean
    public WebFilter consoleSecurityWebFilter() {
        return (exchange, chain) -> {
            String path = exchange.getRequest().getPath().value();
            if (!path.startsWith("/v1/") || ConsoleRequestPaths.isDataPlane(path) || ConsoleRequestPaths.isLogin(path)) {
                return chain.filter(exchange);
            }
            if (!properties.getSecurity().isEnabled()) {
                return chain.filter(exchange);
            }

            ConsoleAuthService.AuthPrincipal principal;
            try {
                principal = consoleAuthService.authenticate(exchange.getRequest().getHeaders());
                if (isWriteMethod(exchange.getRequest().getMethod()) && !"/v1/security/logout".equals(path)) {
                    consoleAuthService.assertWriteAllowed(principal);
                }
            } catch (AiGatewayClientException ex) {
                // 过滤器在 handler 之前执行，@RestControllerAdvice 接不到这里的异常。
                // 不自己写响应，客户端拿到的是 Spring 默认错误页（status/error/path），
                // 既不是 OpenAI 兼容错误体，状态码也会被兜成 500 —— 缺令牌必须明确是 401。
                auditLogService.record("anonymous", "unknown", "HTTP_" + exchange.getRequest().getMethod(), path, false, ex.getMessage());
                return writeError(exchange, ex);
            }

            return chain.filter(exchange)
                    .doOnSuccess(unused -> auditLogService.record(
                            principal.username(),
                            principal.role(),
                            "HTTP_" + exchange.getRequest().getMethod(),
                            path,
                            true,
                            "status=" + (exchange.getResponse().getStatusCode() == null ? 200 : exchange.getResponse().getStatusCode().value())
                    ))
                    .doOnError(ex -> {
                        String detail = ex instanceof AiGatewayClientException clientException
                                ? clientException.getMessage()
                                : ex.getMessage();
                        auditLogService.record(principal.username(), principal.role(), "HTTP_" + exchange.getRequest().getMethod(), path, false, detail);
                    });
        };
    }

    /**
     * 用网关统一错误体写回鉴权失败，状态码取错误码自身（401/403）。
     */
    private Mono<Void> writeError(ServerWebExchange exchange, AiGatewayClientException ex) {
        AiGatewayErrorRespDTO body = AiGatewayErrorMapper.toResponse(ex);
        HttpStatus status = HttpStatus.resolve(body.getStatus() == null ? 401 : body.getStatus());
        exchange.getResponse().setStatusCode(status == null ? HttpStatus.UNAUTHORIZED : status);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String requestId = exchange.getRequest().getHeaders().getFirst("X-Request-Id");
        exchange.getResponse().getHeaders().set("X-Request-Id",
                requestId == null || requestId.isBlank() ? UUID.randomUUID().toString() : requestId);
        byte[] bytes = JSON.toJSONString(body).getBytes(StandardCharsets.UTF_8);
        return exchange.getResponse().writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(bytes)));
    }

    private boolean isWriteMethod(HttpMethod httpMethod) {
        return httpMethod == HttpMethod.POST || httpMethod == HttpMethod.PUT || httpMethod == HttpMethod.PATCH || httpMethod == HttpMethod.DELETE;
    }
}