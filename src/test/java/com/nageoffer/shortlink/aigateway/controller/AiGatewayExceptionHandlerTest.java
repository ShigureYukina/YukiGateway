package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.dto.req.ConsoleLoginReqDTO;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayUpstreamException;
import jakarta.validation.Valid;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

class AiGatewayExceptionHandlerTest {

    private WebTestClient webTestClient;

    @BeforeEach
    void setUp() {
        webTestClient = WebTestClient.bindToController(new ThrowingTestController())
                .controllerAdvice(new AiGatewayExceptionHandler(new AiGatewayProperties(), org.springframework.util.unit.DataSize.ofBytes(262144)))
                .build();
    }

    @Test
    void shouldKeepNotFoundAsNotFoundInsteadOfServerError() {
        // 路径写错是请求侧问题，必须能和服务内部故障区分开
        webTestClient.get()
                .uri("/no-such-path")
                .exchange()
                .expectStatus().isNotFound();
    }

    @Test
    void shouldRejectMissingRequiredQueryParameterAsBadRequest() {
        webTestClient.get()
                .uri("/test/needs-param")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.status").isEqualTo(400)
                .jsonPath("$.error.code").isEqualTo("invalid_request");
    }

    @Test
    void shouldExposeRetryAfterForProviderRateLimit() {
        webTestClient.post()
                .uri("/test/provider-rate-limited")
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().exists("Retry-After")
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("provider_rate_limited")
                .jsonPath("$.error.type").isEqualTo("rate_limit_error");
    }

    @Test
    void shouldReturn503WithRetryAfterWhenCircuitIsOpen() {
        // 熔断是保护机制生效，不是网关内部故障：此前落进兜底 handler 回 500，
        // 客户端会当成网关 bug 去重试，而熔断窗口内重试必然还是失败。
        webTestClient.post()
                .uri("/test/circuit-open")
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().exists("Retry-After")
                .expectBody()
                .jsonPath("$.status").isEqualTo(503)
                .jsonPath("$.error.code").isEqualTo("upstream_temporarily_unavailable")
                .jsonPath("$.error.type").isEqualTo("api_error");
    }

    @Test
    void shouldHandleValidationException() {
        webTestClient.post()
                .uri("/test/validate")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.status").isEqualTo(400)
                .jsonPath("$.message").exists();
    }

    @Test
    void shouldHandleClientException() {
        webTestClient.post()
                .uri("/test/client")
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectBody()
                .jsonPath("$.status").isEqualTo(429)
                .jsonPath("$.message").isEqualTo("quota exceeded");
    }

    @Test
    void shouldHandleUpstreamException() {
        webTestClient.post()
                .uri("/test/upstream")
                .exchange()
                .expectStatus().isEqualTo(502)
                .expectBody()
                .jsonPath("$.status").isEqualTo(502)
                .jsonPath("$.message").isEqualTo("upstream failed");
    }

    @Test
    void shouldHandleGenericException() {
        webTestClient.post()
                .uri("/test/generic")
                .exchange()
                .expectStatus().is5xxServerError()
                .expectBody()
                .jsonPath("$.status").isEqualTo(500)
                .jsonPath("$.message").isEqualTo("boom");
    }

    @Test
    void shouldReturn413InsteadOf500WhenRequestBodyExceedsBufferLimit() {
        // 请求体过大是调用方的问题，不是网关故障。
        // 回 500 会让客户端误以为服务端坏了而重试，而重试一次还是同样大。
        webTestClient.post()
                .uri("/test/too-large")
                .exchange()
                .expectStatus().isEqualTo(413)
                .expectBody()
                .jsonPath("$.status").isEqualTo(413)
                .jsonPath("$.error.code").isEqualTo("request_too_large")
                .jsonPath("$.error.type").isEqualTo("invalid_request_error")
                .jsonPath("$.message").value(org.hamcrest.Matchers.containsString("262144"));
    }

    @RestController
    @RequestMapping("/test")
    static class ThrowingTestController {

        @PostMapping("/validate")
        Mono<String> validate(@Valid @RequestBody ConsoleLoginReqDTO request) {
            return Mono.just("ok");
        }

        @PostMapping("/client")
        Mono<String> client() {
            return Mono.error(new AiGatewayClientException(AiGatewayErrorCode.QUOTA_EXCEEDED, "quota exceeded"));
        }

        @PostMapping("/upstream")
        Mono<String> upstream() {
            return Mono.error(new AiGatewayUpstreamException(503, "upstream failed", true));
        }

        @PostMapping("/generic")
        Mono<String> generic() {
            return Mono.error(new IllegalStateException("boom"));
        }

        /** 模拟解码阶段撞上 max-in-memory 上限：真实场景由 @RequestBody 在超限时抛出。 */
        @PostMapping("/too-large")
        Mono<String> tooLarge() {
            return Mono.error(new org.springframework.core.io.buffer.DataBufferLimitException(
                    "Exceeded limit on max bytes to buffer : 262144"));
        }

        @GetMapping("/needs-param")
        Mono<String> needsParam(@RequestParam("provider") String provider) {
            return Mono.just(provider);
        }

        @PostMapping("/provider-rate-limited")
        Mono<String> providerRateLimited() {
            return Mono.error(new AiGatewayClientException(
                    AiGatewayErrorCode.PROVIDER_RATE_LIMITED, "上游渠道限流（重试已达上限）"));
        }

        @PostMapping("/circuit-open")
        Mono<String> circuitOpen() {
            io.github.resilience4j.circuitbreaker.CircuitBreaker breaker =
                    io.github.resilience4j.circuitbreaker.CircuitBreaker.ofDefaults("provider-openai");
            return Mono.error(io.github.resilience4j.circuitbreaker.CallNotPermittedException
                    .createCallNotPermittedException(breaker));
        }
    }
}
