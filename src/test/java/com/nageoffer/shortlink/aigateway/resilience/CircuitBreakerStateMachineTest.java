package com.nageoffer.shortlink.aigateway.resilience;

import com.nageoffer.shortlink.aigateway.exception.AiGatewayUpstreamRateLimitedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 熔断状态机行为测试——补齐「所有测试把 ReactiveCircuitBreaker mock 掉」留下的缺口。
 * <p>
 * 用自建的 {@link CircuitBreakerRegistry} 而非 mock：只有真实状态机才能验证
 * CLOSED → OPEN → HALF_OPEN → CLOSED 的翻转，以及 429 被 {@code ignore-exceptions} 排除。
 * 参数按 {@code application.yml:100-119} 的比例缩放，wait-duration 从 10s 缩到 100ms
 * 让测试在毫秒级完成，其余阈值与生产配置一致。
 * <p>
 * 这不是压测，也不是对 resilience4j 库的单元测试；它锁定的是本项目对熔断器的
 * <b>配置口径</b>：连续失败达到阈值必须摘除通道，429 不能计入失败率。
 */
class CircuitBreakerStateMachineTest {

    private static final int WINDOW = 20;
    private static final int MIN_CALLS = 10;
    private static final float FAILURE_RATE = 50f;
    private static final int HALF_OPEN_CALLS = 5;
    private static final Duration WAIT = Duration.ofMillis(100);

    @Test
    void shouldOpenAfterFailureRateExceeded() {
        CircuitBreaker breaker = newBreaker();
        Assertions.assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());

        // 窗口内连续失败，达到 minimum-number-of-calls(10) 且失败率超过阈值(50%) → OPEN
        for (int i = 0; i < MIN_CALLS; i++) {
            breaker.onError(0L, TimeUnit.MILLISECONDS, upstreamFailure());
        }
        Assertions.assertEquals(CircuitBreaker.State.OPEN, breaker.getState(),
                "连续失败达到阈值后必须打开熔断，避免继续打爆已经不健康的通道");
    }

    @Test
    void shouldGoHalfOpenThenCloseAfterWaitAndSuccesses() throws InterruptedException {
        CircuitBreaker breaker = newBreaker();
        for (int i = 0; i < MIN_CALLS; i++) {
            breaker.onError(0L, TimeUnit.MILLISECONDS, upstreamFailure());
        }
        Assertions.assertEquals(CircuitBreaker.State.OPEN, breaker.getState());

        // 开态经过 wait-duration 后，首次申请许可会把状态推进到 HALF_OPEN
        // （resilience4j 的状态翻转是懒触发的，必须经 tryAcquirePermission 推进）
        Thread.sleep(WAIT.toMillis() + 30);
        Assertions.assertTrue(breaker.tryAcquirePermission(),
                "wait-duration 到期后应放通一次探测调用");
        Assertions.assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.getState());

        // 半开态连续成功达到 permitted-number-of-calls(5) → 回到 CLOSED
        breaker.onSuccess(0L, TimeUnit.MILLISECONDS);
        for (int i = 1; i < HALF_OPEN_CALLS; i++) {
            Assertions.assertTrue(breaker.tryAcquirePermission());
            breaker.onSuccess(0L, TimeUnit.MILLISECONDS);
        }
        Assertions.assertEquals(CircuitBreaker.State.CLOSED, breaker.getState(),
                "半开态全部成功后应恢复闭合，让通道重新承接流量");
    }

    @Test
    void shouldNotCountRateLimitedExceptionAsFailure() {
        CircuitBreaker breaker = newBreaker();

        // 429 被 ignore-exceptions 排除：即便连续打满窗口，也不该摘掉整条渠道
        for (int i = 0; i < WINDOW; i++) {
            breaker.onError(0L, TimeUnit.MILLISECONDS, new AiGatewayUpstreamRateLimitedException(429,
                    "上游限流: status=429", true));
        }
        Assertions.assertEquals(CircuitBreaker.State.CLOSED, breaker.getState(),
                "429 是上游按配额临时踩刹车，不能像 5xx 那样计入熔断失败率");
    }

    @Test
    void shouldIgnoreBelowMinimumCallCount() {
        CircuitBreaker breaker = newBreaker();

        // 未达到 minimum-number-of-calls 之前，100% 失败率也不打开
        for (int i = 0; i < MIN_CALLS - 1; i++) {
            breaker.onError(0L, TimeUnit.MILLISECONDS, upstreamFailure());
        }
        Assertions.assertEquals(CircuitBreaker.State.CLOSED, breaker.getState(),
                "样本不足时失败率不具统计意义，不能因个别失败摘掉通道");
    }

    private CircuitBreaker newBreaker() {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(WINDOW)
                .minimumNumberOfCalls(MIN_CALLS)
                .failureRateThreshold(FAILURE_RATE)
                .waitDurationInOpenState(WAIT)
                .permittedNumberOfCallsInHalfOpenState(HALF_OPEN_CALLS)
                .ignoreExceptions(AiGatewayUpstreamRateLimitedException.class)
                .build();
        return CircuitBreakerRegistry.of(config).circuitBreaker("provider-openai");
    }

    private RuntimeException upstreamFailure() {
        return new IllegalStateException("上游 5xx / 连接失败");
    }
}
