package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.reactive.server.WebTestClient.ControllerSpec;
import org.springframework.util.unit.DataSize;

/**
 * 控制器单测的装配助手。
 * <p>
 * <b>为什么需要它</b>：项目里 20 多个控制器测试都用 {@code WebTestClient.bindToController(...)}，
 * 这种装配<b>默认不加载 {@code @RestControllerAdvice}</b>。于是测试里断言 400/404 时，
 * 拿到的是 Spring 框架的默认错误体（{@code {timestamp, path, status, error}}），
 * 而不是网关统一的 {@code {status, message, error:{type, code, message, param}}}。
 * 状态码碰巧一样，所以测试一直是绿的——但线上真正返回的形状从来没被验证过。
 * <p>
 * 这里把 advice 补上，一行换掉 {@code .build()} 之前的空档。
 */
final class GatewayTestClientSupport {

    /**
     * 默认入站请求体上限，与 yml 里的 {@code spring.codec.max-in-memory-size} 一致。
     */
    private static final DataSize DEFAULT_MAX_IN_MEMORY_SIZE = DataSize.ofKilobytes(256);

    private GatewayTestClientSupport() {
    }

    /**
     * 真实生效的异常处理器。每个测试都要一个独立实例，但内容相同。
     */
    static AiGatewayExceptionHandler gatewayAdvice() {
        return new AiGatewayExceptionHandler(new AiGatewayProperties(), DEFAULT_MAX_IN_MEMORY_SIZE);
    }

    /**
     * 绑定单个控制器，并挂上网关统一异常处理。
     * <p>
     * 返回的还是 {@link ControllerSpec}，调用方继续链式写 {@code .validator(...)} 等配置，
     * 最后照旧 {@code .build()}。
     */
    static ControllerSpec bindWithGatewayAdvice(Object... controllers) {
        return WebTestClient.bindToController(controllers).controllerAdvice(gatewayAdvice());
    }
}
