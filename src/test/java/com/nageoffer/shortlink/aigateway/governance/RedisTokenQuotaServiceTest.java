package com.nageoffer.shortlink.aigateway.governance;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.support.ChatRequestFixtures;
import com.nageoffer.shortlink.aigateway.config.AiGatewayTenantProperties;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionMessage;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;
import com.nageoffer.shortlink.aigateway.observability.AiGatewayMetricsRecorder;
import com.nageoffer.shortlink.aigateway.tenant.TenantContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequest;
import java.net.InetSocketAddress;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;

class RedisTokenQuotaServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void shouldIncrementWhenActualUsageIsHigherThanReserved() {
        AiGatewayProperties properties = buildProperties();
        ReactiveStringRedisTemplate redisTemplate = Mockito.mock(ReactiveStringRedisTemplate.class);
        Mockito.when(redisTemplate.execute(ArgumentMatchers.<RedisScript<List>>any(), anyList(), anyList()))
                .thenReturn(Flux.just(List.of(130L, 130L, 130L)));

        RedisTokenQuotaService service = buildService(redisTemplate, properties);
        QuotaPreCheckContext context = QuotaPreCheckContext.builder()
                .reservedTokens(100L)
                .minuteKey("short-link:ai-gateway:quota:minute:k")
                .dayKey("short-link:ai-gateway:quota:day:2026-01-01:k")
                .monthKey("short-link:ai-gateway:quota:month:2026-01:k")
                .build();

        // 补扣与回传结算后用量合并到同一次往返，避免每请求多发三条 INCRBY
        StepVerifier.create(service.adjustByActualUsage(context, 130L))
                .expectNextMatches(settleResult -> settleResult.minuteUsed() == 130L
                        && settleResult.dayUsed() == 130L
                        && settleResult.monthUsed() == 130L)
                .verifyComplete();

        Mockito.verify(redisTemplate).execute(ArgumentMatchers.<RedisScript<List>>any(),
                eq(List.of(context.getMinuteKey(), context.getDayKey(), context.getMonthKey())),
                eq(List.of("30")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldCompensateWhenActualUsageIsLowerThanReserved() {
        AiGatewayProperties properties = buildProperties();
        ReactiveStringRedisTemplate redisTemplate = Mockito.mock(ReactiveStringRedisTemplate.class);
        ReactiveValueOperations<String, String> valueOperations = Mockito.mock(ReactiveValueOperations.class);
        Mockito.when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        Mockito.when(redisTemplate.execute(ArgumentMatchers.<RedisScript<List>>any(), anyList(), anyList()))
                .thenReturn(Flux.just(List.of(80L, 80L, 80L)));

        RedisTokenQuotaService service = buildService(redisTemplate, properties);
        QuotaPreCheckContext context = QuotaPreCheckContext.builder()
                .reservedTokens(120L)
                .minuteKey("short-link:ai-gateway:quota:minute:k")
                .dayKey("short-link:ai-gateway:quota:day:2026-01-01:k")
                .monthKey("short-link:ai-gateway:quota:month:2026-01:k")
                .build();

        StepVerifier.create(service.adjustByActualUsage(context, 80L))
                .expectNextMatches(settleResult -> settleResult.minuteUsed() == 80L)
                .verifyComplete();

        Mockito.verify(redisTemplate).execute(ArgumentMatchers.<RedisScript<List>>any(),
                eq(List.of(context.getMinuteKey(), context.getDayKey(), context.getMonthKey())),
                eq(List.of("-40")));
        Mockito.verify(valueOperations, Mockito.never()).increment(anyString(), anyLong());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldIgnoreInvalidAdjustInputs() {
        AiGatewayProperties properties = buildProperties();
        ReactiveStringRedisTemplate redisTemplate = Mockito.mock(ReactiveStringRedisTemplate.class);
        ReactiveValueOperations<String, String> valueOperations = Mockito.mock(ReactiveValueOperations.class);
        Mockito.when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        RedisTokenQuotaService service = buildService(redisTemplate, properties);

        StepVerifier.create(service.adjustByActualUsage(null, 100L)).verifyComplete();
        StepVerifier.create(service.adjustByActualUsage(QuotaPreCheckContext.builder().reservedTokens(0L).build(), 100L)).verifyComplete();
        StepVerifier.create(service.adjustByActualUsage(QuotaPreCheckContext.builder().reservedTokens(100L).build(), 0L)).verifyComplete();

        Mockito.verify(redisTemplate, Mockito.never()).execute(ArgumentMatchers.<RedisScript<List>>any(), anyList(), anyList());
        Mockito.verify(valueOperations, Mockito.never()).increment(anyString(), anyLong());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldReturnCurrentUsageAndParseInvalidRedisValueAsZero() {
        AiGatewayProperties properties = buildProperties();
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setDefaultTokenQuotaPerMinute(1000L);
        properties.getRateLimit().setDefaultTokenQuotaPerDay(5000L);

        ReactiveStringRedisTemplate redisTemplate = Mockito.mock(ReactiveStringRedisTemplate.class);
        ReactiveValueOperations<String, String> valueOperations = Mockito.mock(ReactiveValueOperations.class);
        Mockito.when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        Mockito.when(valueOperations.get(startsWith("short-link:ai-gateway:quota:minute:"))).thenReturn(Mono.just("abc"));
        Mockito.when(valueOperations.get(startsWith("short-link:ai-gateway:quota:day:"))).thenReturn(Mono.just("300"));
        Mockito.when(valueOperations.get(startsWith("short-link:ai-gateway:quota:month:"))).thenReturn(Mono.just("1200"));

        RedisTokenQuotaService service = buildService(redisTemplate, properties);

        ServerHttpRequest httpRequest = MockServerHttpRequest.get("/v1/rate-limit/usage")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 50000))
                .build();

        Map<String, Object> usage = service.currentUsage(httpRequest, "openai", "gpt-4o-mini").block();

        Assertions.assertNotNull(usage);
        Assertions.assertEquals(Boolean.TRUE, usage.get("enabled"));
        Assertions.assertEquals("openai", usage.get("provider"));
        Assertions.assertEquals("gpt-4o-mini", usage.get("model"));
        Assertions.assertEquals(1000L, usage.get("minuteQuota"));
        Assertions.assertEquals(0L, usage.get("minuteUsed"));
        Assertions.assertEquals(1000L, usage.get("minuteRemaining"));
        Assertions.assertEquals(5000L, usage.get("dayQuota"));
        Assertions.assertEquals(300L, usage.get("dayUsed"));
        Assertions.assertEquals(4700L, usage.get("dayRemaining"));
        Assertions.assertEquals(150000L, usage.get("monthQuota"));
        Assertions.assertEquals(1200L, usage.get("monthUsed"));
        Assertions.assertEquals(148800L, usage.get("monthRemaining"));
    }

    @Test
    void shouldRunPreCheckAsPassWhenRateLimitDisabled() {
        AiGatewayProperties properties = buildProperties();
        properties.getRateLimit().setEnabled(false);
        ReactiveStringRedisTemplate redisTemplate = Mockito.mock(ReactiveStringRedisTemplate.class);

        RedisTokenQuotaService service = buildService(redisTemplate, properties);

        AiChatCompletionReqDTO request = new AiChatCompletionReqDTO();
        request.setModel("gpt-4o-mini");
        AiChatCompletionMessage message = new AiChatCompletionMessage();
        message.setRole("user");
        message.setContent("hello");
        request.setMessages(List.of(message));

        QuotaPreCheckContext context = service.preCheck(new TenantContext("tenant-a", "app-a", "key-a"), usageRequest(), "openai", "gpt-4o-mini", request).block();

        Assertions.assertNotNull(context);
        Assertions.assertEquals(0L, context.getReservedTokens());
        Mockito.verifyNoInteractions(redisTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldUseTenantScopedQuotaAndQuotaKey() {
        AiGatewayProperties properties = buildProperties();
        AiGatewayTenantProperties.TenantQuotaPolicy quotaPolicy = new AiGatewayTenantProperties.TenantQuotaPolicy();
        quotaPolicy.setTokenQuotaPerMinute(200L);
        quotaPolicy.setTokenQuotaPerDay(1000L);
        quotaPolicy.setTokenQuotaPerMonth(20000L);
        properties.getTenant().getQuotaPolicies().put("tenant-a", quotaPolicy);

        ReactiveStringRedisTemplate redisTemplate = Mockito.mock(ReactiveStringRedisTemplate.class);
        Mockito.when(redisTemplate.execute(ArgumentMatchers.<RedisScript<List>>any(), anyList(), anyList()))
                .thenReturn(Flux.just(List.of(1L, 30L, 300L)));

        RedisTokenQuotaService service = buildService(redisTemplate, properties);

        QuotaPreCheckContext context = service.preCheck(new TenantContext("tenant-a", "app-a", "key-a"), usageRequest(), "openai", "gpt-4o-mini", ChatRequestFixtures.simpleRequest()).block();

        Assertions.assertNotNull(context);
        Assertions.assertEquals(200L, context.getMinuteQuota());
        Assertions.assertEquals(1000L, context.getDayQuota());
        Assertions.assertEquals(20000L, context.getMonthQuota());
        Assertions.assertTrue(context.getQuotaKey().contains("tenantId=tenant-a"));
        Assertions.assertTrue(context.getQuotaKey().contains("appId=app-a"));
        Assertions.assertTrue(context.getQuotaKey().contains("keyId=key-a"));

        ArgumentCaptor<List<String>> argsCaptor = ArgumentCaptor.forClass(List.class);
        Mockito.verify(redisTemplate).execute(ArgumentMatchers.<RedisScript<List>>any(), anyList(), argsCaptor.capture());
        List<String> args = argsCaptor.getValue();
        Assertions.assertEquals("200", args.get(1));
        Assertions.assertEquals("1000", args.get(2));
        Assertions.assertEquals("20000", args.get(3));

        Mockito.verify(serviceMetricsRecorder(service)).recordTenantQuotaEvent("tenant-a", "app-a", "openai", "gpt-4o-mini", "reserve", context.getReservedTokens());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldRejectWhenTenantMonthQuotaExceeded() {
        AiGatewayProperties properties = buildProperties();
        AiGatewayTenantProperties.TenantQuotaPolicy quotaPolicy = new AiGatewayTenantProperties.TenantQuotaPolicy();
        quotaPolicy.setTokenQuotaPerMinute(1000L);
        quotaPolicy.setTokenQuotaPerDay(10000L);
        quotaPolicy.setTokenQuotaPerMonth(10L);
        properties.getTenant().getQuotaPolicies().put("tenant-a", quotaPolicy);

        ReactiveStringRedisTemplate redisTemplate = Mockito.mock(ReactiveStringRedisTemplate.class);
        Mockito.when(redisTemplate.execute(ArgumentMatchers.<RedisScript<List>>any(), anyList(), anyList()))
                .thenReturn(Flux.just(List.of(0L, 0L, 0L)));

        RedisTokenQuotaService service = buildService(redisTemplate, properties);

        StepVerifier.create(service.preCheck(new TenantContext("tenant-a", "app-a", "key-a"), usageRequest(), "openai", "gpt-4o-mini", ChatRequestFixtures.simpleRequest()))
                .expectError(com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException.class)
                .verify();

        Mockito.verify(serviceMetricsRecorder(service)).recordTenantQuotaEvent("tenant-a", "app-a", "openai", "gpt-4o-mini", "reject", 65L);
    }

    /**
     * Redis 挂住不回时，预检必须按超时放行，而不是让请求等 Lettuce 的 5s x 3 重试。
     * <p>
     * 这里用 {@code Mono.never()} 模拟"连接没断、响应不来"——那正是 Lettuce 在 Redis 不可达
     * 时的真实形态（重试期间不会抛错，只是不返回）。断言往返耗时接近配置值，而不是默认的 15 秒。
     */
    @Test
    @SuppressWarnings("unchecked")
    void shouldFailOpenWhenQuotaCheckHangs() {
        AiGatewayProperties properties = buildProperties();
        properties.getRateLimit().setQuotaCheckTimeout(java.time.Duration.ofMillis(80));
        ReactiveStringRedisTemplate redisTemplate = Mockito.mock(ReactiveStringRedisTemplate.class);
        Mockito.when(redisTemplate.execute(ArgumentMatchers.<RedisScript<List>>any(), anyList(), anyList()))
                .thenReturn(Flux.never());

        RedisTokenQuotaService service = buildService(redisTemplate, properties);
        AiChatCompletionReqDTO request = ChatRequestFixtures.simpleRequest();

        long startedAt = System.currentTimeMillis();
        // verify(Duration) 而不是 verifyComplete()：没有超时保护时这个 Mono 永不完成，
        // 裸 verify 会让整个测试挂死而不是失败——挂死比失败更难看懂。
        StepVerifier.create(service.preCheck(null, usageRequest(), "openai", "gpt-4o-mini", request))
                .expectComplete()
                .verify(java.time.Duration.ofSeconds(2));
        long elapsed = System.currentTimeMillis() - startedAt;

        Assertions.assertTrue(elapsed < 2_000,
                "配额预检超时未生效，实际等了 " + elapsed + "ms");
    }

    private RedisTokenQuotaService buildService(ReactiveStringRedisTemplate redisTemplate, AiGatewayProperties properties) {
        TokenEstimator tokenEstimator = new TokenEstimator(properties);
        QuotaKeyGenerator quotaKeyGenerator = new QuotaKeyGenerator(properties);
        return new RedisTokenQuotaService(redisTemplate, tokenEstimator, quotaKeyGenerator, properties, Mockito.mock(AiGatewayMetricsRecorder.class));
    }

    private AiGatewayMetricsRecorder serviceMetricsRecorder(RedisTokenQuotaService service) {
        try {
            java.lang.reflect.Field field = RedisTokenQuotaService.class.getDeclaredField("metricsRecorder");
            field.setAccessible(true);
            return (AiGatewayMetricsRecorder) field.get(service);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private AiGatewayProperties buildProperties() {
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setDefaultTokenQuotaPerMinute(1000L);
        properties.getRateLimit().setDefaultTokenQuotaPerDay(10000L);
        properties.getRateLimit().setMinTokenReserve(64L);
        return properties;
    }

    private ServerHttpRequest usageRequest() {
        return MockServerHttpRequest.get("/v1/rate-limit/usage")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 50000))
                .build();
    }
}