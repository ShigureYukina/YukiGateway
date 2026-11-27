package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.governance.RedisTokenQuotaService;
import com.nageoffer.shortlink.aigateway.runtime.RuntimeConfigDomain;
import com.nageoffer.shortlink.aigateway.runtime.RuntimeConfigPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

class AiRateLimitControllerTest {

    private AiGatewayProperties properties;
    private RedisTokenQuotaService redisTokenQuotaService;
    private RuntimeConfigPublisher runtimeConfigPublisher;
    private WebTestClient webTestClient;

    @BeforeEach
    void setUp() {
        properties = new AiGatewayProperties();
        redisTokenQuotaService = Mockito.mock(RedisTokenQuotaService.class);
        runtimeConfigPublisher = Mockito.mock(RuntimeConfigPublisher.class);
        // 原样回吐 view：这样"响应里能看到刚改的值"这条断言仍然只验证 controller 自己
        Mockito.when(runtimeConfigPublisher.save(any(), any())).thenAnswer(invocation -> Mono.just(invocation.getArgument(1)));
        webTestClient = GatewayTestClientSupport.bindWithGatewayAdvice(
                new AiRateLimitController(properties, redisTokenQuotaService, runtimeConfigPublisher)).build();
    }

    @Test
    void shouldReturnAndUpdateRateLimitConfig() {
        webTestClient.get()
                .uri("/v1/rate-limit/config")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.enabled").isEqualTo(false)
                .jsonPath("$.minTokenReserve").isEqualTo(128);

        webTestClient.post()
                .uri("/v1/rate-limit/config")
                .bodyValue(Map.of(
                        "enabled", true,
                        "defaultTokenQuotaPerMinute", 321,
                        "defaultTokenQuotaPerDay", 654,
                        "minTokenReserve", 99,
                        "keyDimensions", List.of("userId", "ip", "ip")
                ))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.enabled").isEqualTo(true)
                .jsonPath("$.defaultTokenQuotaPerMinute").isEqualTo(321)
                .jsonPath("$.defaultTokenQuotaPerDay").isEqualTo(654)
                .jsonPath("$.minTokenReserve").isEqualTo(99)
                .jsonPath("$.keyDimensions.length()").isEqualTo(2);

        // 改内存之后必须交给配置中心收尾（落库 + 通知其他实例）
        Mockito.verify(runtimeConfigPublisher).save(eq(RuntimeConfigDomain.RATE_LIMIT), any());
    }

    @Test
    void shouldReturnGatewayErrorBodyWhenUsageQueryMissesRequiredParam() {
        // 缺 provider/model 是调用方写错了，必须回 400 且是网关统一错误体。
        // 这条靠 @ControllerAdvice：不挂 advice 时状态码也是 400，
        // 但消息是框架默认的英文提示，控制台拿不到 error.code 无法分类展示。
        webTestClient.get()
                .uri("/v1/rate-limit/usage")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.status").isEqualTo(400)
                .jsonPath("$.error.code").isEqualTo("invalid_request");
    }

    @Test
    void shouldReturnUsageWithHeaderPreview() {
        Mockito.when(redisTokenQuotaService.currentUsage(any(), eq("openai"), eq("gpt-4o-mini")))
                .thenReturn(Mono.just(Map.of("minuteUsed", 10L, "dayUsed", 20L)));

        webTestClient.get()
                .uri("/v1/rate-limit/usage?provider=openai&model=gpt-4o-mini")
                .header("userId", "u-1")
                .header("X-Forwarded-For", "127.0.0.1")
                .header("X-Consumer", "demo")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.minuteUsed").isEqualTo(10)
                .jsonPath("$.dayUsed").isEqualTo(20)
                .jsonPath("$.headerPreview.userId").isEqualTo("u-1")
                .jsonPath("$.headerPreview.xForwardedFor").isEqualTo("127.0.0.1")
                .jsonPath("$.headerPreview.xConsumer").isEqualTo("demo");
    }
}
