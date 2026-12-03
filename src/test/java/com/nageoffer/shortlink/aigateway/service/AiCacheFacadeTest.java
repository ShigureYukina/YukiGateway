package com.nageoffer.shortlink.aigateway.service;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.config.AiGatewayTracer;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;
import com.nageoffer.shortlink.aigateway.governance.AiCacheControlService;
import com.nageoffer.shortlink.aigateway.governance.AiCacheKeyService;
import com.nageoffer.shortlink.aigateway.governance.AiCacheStatsService;
import com.nageoffer.shortlink.aigateway.governance.RedisResponseCacheService;
import com.nageoffer.shortlink.aigateway.governance.SemanticCacheService;
import com.nageoffer.shortlink.aigateway.observability.AiGatewayMetricsRecorder;
import com.nageoffer.shortlink.aigateway.observability.RequestTracePublisher;
import com.nageoffer.shortlink.aigateway.routing.AiRoutingResult;
import com.nageoffer.shortlink.aigateway.support.ChatRequestFixtures;
import com.nageoffer.shortlink.aigateway.tenant.TenantContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpHeaders;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.Optional;

/**
 * 缓存查询超时的降级行为。
 * <p>
 * 缓存是加速手段，不是正确性依赖：Redis 慢或挂着时，正确结果是"当作未命中、走上游"，
 * 而不是让请求等 Lettuce 的 5s x 3 次重试。这里锁住三条：精确缓存挂起、精确缓存报错、
 * 语义缓存挂起——都必须返回空 Mono 并在配置时限内完成。
 */
class AiCacheFacadeTest {

    private RedisResponseCacheService redisResponseCacheService;
    private SemanticCacheService semanticCacheService;
    private AiCacheFacade facade;

    @BeforeEach
    void setUp() {
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.getCache().setEnabled(true);
        properties.getCache().setLookupTimeout(Duration.ofMillis(80));

        redisResponseCacheService = Mockito.mock(RedisResponseCacheService.class);
        semanticCacheService = Mockito.mock(SemanticCacheService.class);
        AiCacheKeyService keyService = Mockito.mock(AiCacheKeyService.class);
        Mockito.when(keyService.build(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenReturn("cache-key");

        facade = new AiCacheFacade(
                Mockito.mock(AiCacheControlService.class),
                keyService,
                Mockito.mock(AiCacheStatsService.class),
                redisResponseCacheService,
                semanticCacheService,
                properties,
                Mockito.mock(AiGatewayTracer.class),
                Mockito.mock(RequestTracePublisher.class),
                Mockito.mock(AiGatewayMetricsRecorder.class));
    }

    private AiRoutingResult routing() {
        return AiRoutingResult.builder().provider("openai").providerModel("gpt-4o-mini").build();
    }

    private TenantContext tenant() {
        return TenantContext.global("tenant-1", "app-1", "key-1");
    }

    private AiChatCompletionReqDTO request() {
        return ChatRequestFixtures.simpleRequest();
    }

    @Test
    void shouldFallThroughWhenExactCacheHangs() {
        Mockito.when(redisResponseCacheService.get("cache-key")).thenReturn(Mono.never());

        long startedAt = System.currentTimeMillis();
        StepVerifier.create(facade.load("cache-key", null, routing(), request(), tenant(), "req-1"))
                .expectComplete()
                .verify(Duration.ofSeconds(2));
        long elapsed = System.currentTimeMillis() - startedAt;

        Assertions.assertTrue(elapsed < 1_500, "缓存查询超时未生效，实际等了 " + elapsed + "ms");
    }

    @Test
    void shouldFallThroughWhenExactCacheErrors() {
        Mockito.when(redisResponseCacheService.get("cache-key"))
                .thenReturn(Mono.error(new IllegalStateException("redis down")));

        StepVerifier.create(facade.load("cache-key", null, routing(), request(), tenant(), "req-2"))
                .expectComplete()
                .verify(Duration.ofSeconds(2));
    }

    @Test
    void shouldFallThroughWhenSemanticCacheHangs() {
        Mockito.when(redisResponseCacheService.get("cache-key")).thenReturn(Mono.empty());
        // 语义缓存是同步客户端，挂住时由弹性线程池里的任务阻塞；外层超时仍须生效
        Mockito.when(semanticCacheService.find(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenAnswer(invocation -> {
                    Thread.sleep(5_000L);
                    return Optional.empty();
                });

        StepVerifier.create(facade.load("cache-key", null, routing(), request(), tenant(), "req-3"))
                .expectComplete()
                .verify(Duration.ofSeconds(3));
    }
}
