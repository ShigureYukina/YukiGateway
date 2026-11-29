package com.nageoffer.shortlink.aigateway.service;

import com.nageoffer.shortlink.aigateway.service.AiCacheFacade;
import com.nageoffer.shortlink.aigateway.adapter.ProviderAdapter;
import com.nageoffer.shortlink.aigateway.support.ChatRequestFixtures;
import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.config.AiGatewayTracer;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionMessage;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;
import com.nageoffer.shortlink.aigateway.governance.AiCacheControlService;
import com.nageoffer.shortlink.aigateway.governance.AiCacheKeyService;
import com.nageoffer.shortlink.aigateway.governance.AiCacheStatsService;
import com.nageoffer.shortlink.aigateway.governance.AiSafetyGuard;
import com.nageoffer.shortlink.aigateway.governance.ProviderKeyPoolService;
import com.nageoffer.shortlink.aigateway.governance.ProviderRateLimitService;
import com.nageoffer.shortlink.aigateway.governance.QuotaPreCheckContext;
import com.nageoffer.shortlink.aigateway.governance.RateLimitHeaderService;
import com.nageoffer.shortlink.aigateway.governance.RedisResponseCacheService;
import com.nageoffer.shortlink.aigateway.governance.RedisTokenQuotaService;
import com.nageoffer.shortlink.aigateway.governance.SemanticCacheService;
import com.nageoffer.shortlink.aigateway.governance.UpstreamCredentialService;
import com.nageoffer.shortlink.aigateway.governance.UsageExtractor;
import com.nageoffer.shortlink.aigateway.observability.AiGatewayMetricsRecorder;
import com.nageoffer.shortlink.aigateway.observability.AiRequestTraceBus;
import com.nageoffer.shortlink.aigateway.observability.RequestTracePublisher;
import com.nageoffer.shortlink.aigateway.persistence.service.TenantConfigQueryService;
import com.nageoffer.shortlink.aigateway.plugin.PluginChainService;
import com.nageoffer.shortlink.aigateway.routing.AiRoutePolicy;
import com.nageoffer.shortlink.aigateway.routing.AiRoutingResult;
import com.nageoffer.shortlink.aigateway.routing.ProviderRoutingService;
import com.nageoffer.shortlink.aigateway.routing.RoutingPlanResolver;
import com.nageoffer.shortlink.aigateway.tenant.TenantContext;
import com.nageoffer.shortlink.aigateway.tenant.TenantModelPolicyService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreaker;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreakerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 上游持续 429 时的对外错误语义。
 * <p>
 * 重试耗尽本身不是错误结论，真正的结论来自最后一次失败的类型：
 * 上游说 429，对外就该是 429（带 Retry-After），不能折叠成 504。
 * 504 会让客户端按“网关超时”处理——换连接、拉长退避，而不是按限流退避，
 * 于是它在限流窗口里继续打，把一次上游限流放大成持续压力。
 */
class UpstreamRateLimitExhaustionTest {

    private static final String REQUEST_ID = "req-rate-limit";

    private AiGatewayProperties properties;

    private RedisTokenQuotaService quotaService;

    private ProviderAdapter providerAdapter;

    private AtomicInteger upstreamCalls;

    private AiGatewayService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        properties = new AiGatewayProperties();
        properties.getUpstream().getProviderCredentials().put("openai", credential());
        quotaService = Mockito.mock(RedisTokenQuotaService.class);
        Mockito.when(quotaService.preCheck(Mockito.any(), Mockito.any(), Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenReturn(Mono.just(QuotaPreCheckContext.builder().reservedTokens(0L).build()));
        Mockito.when(quotaService.release(Mockito.any())).thenReturn(Mono.empty());
        Mockito.when(quotaService.adjustByActualUsage(Mockito.any(), Mockito.anyLong())).thenReturn(Mono.empty());

        ProviderRoutingService providerRoutingService = Mockito.mock(ProviderRoutingService.class);
        Mockito.when(providerRoutingService.resolve(Mockito.anyString(), Mockito.any())).thenReturn(AiRoutingResult.builder()
                .provider("openai")
                .providerModel("gpt-4o-mini")
                .upstreamUri("http://upstream/v1/chat/completions")
                // 允许重试 2 次、把 429 标记为可重试状态码，模拟默认路由策略
                .routePolicy(AiRoutePolicy.builder()
                        .requestTimeout(Duration.ofSeconds(5))
                        .maxRetries(2)
                        .retryStatusCodes(java.util.Set.of(429, 500, 502, 503, 504))
                        .build())
                .build());
        TenantModelPolicyService tenantModelPolicyService = Mockito.mock(TenantModelPolicyService.class);
        Mockito.when(tenantModelPolicyService.resolveModel(Mockito.any(), Mockito.anyString())).thenReturn("gpt-4o-mini");

        providerAdapter = Mockito.mock(ProviderAdapter.class);
        Mockito.when(providerAdapter.providerName()).thenReturn("openai");
        Mockito.when(providerAdapter.toUpstreamRequest(Mockito.any())).thenReturn(Map.of("model", "gpt-4o-mini"));

        PluginChainService pluginChainService = Mockito.mock(PluginChainService.class);
        RequestTracePublisher tracePublisher = new RequestTracePublisher(Mockito.mock(AiRequestTraceBus.class));
        ReactiveCircuitBreakerFactory<?, ?> circuitBreakerFactory = Mockito.mock(ReactiveCircuitBreakerFactory.class);
        ReactiveCircuitBreaker circuitBreaker = Mockito.mock(ReactiveCircuitBreaker.class);
        Mockito.when(circuitBreakerFactory.create(Mockito.anyString())).thenReturn(circuitBreaker);
        Mockito.when(circuitBreaker.run(Mockito.any(Mono.class), Mockito.any()))
                .thenAnswer(invocation -> invocation.getArgument(0));

        upstreamCalls = new AtomicInteger();
        UpstreamCallExecutor executor = new UpstreamCallExecutor(
                alwaysTooManyRequestsWebClient(),
                List.of(providerAdapter),
                circuitBreakerFactory,
                new UpstreamCredentialService(TenantConfigQueryService.fallbackOnly(properties), new ProviderKeyPoolService()),
                pluginChainService,
                new AiSafetyGuard(properties),
                new ProviderRateLimitService(properties),
                providerRoutingService,
                properties,
                tracePublisher
        );
        service = new AiGatewayService(
                new RoutingPlanResolver(properties, providerRoutingService, tenantModelPolicyService),
                Mockito.mock(AiGatewayMetricsRecorder.class),
                quotaService,
                new UsageExtractor(),
                new AiCacheFacade(
                        Mockito.mock(AiCacheControlService.class),
                        new AiCacheKeyService(),
                        new AiCacheStatsService(),
                        Mockito.mock(RedisResponseCacheService.class),
                        Mockito.mock(SemanticCacheService.class),
                        properties,
                        Mockito.mock(AiGatewayTracer.class),
                        tracePublisher,
                        Mockito.mock(AiGatewayMetricsRecorder.class)),
                properties,
                Mockito.mock(AiGatewayTracer.class),
                new RateLimitHeaderService(),
                tracePublisher,
                executor
        );
    }

    @Test
    void shouldSurfaceProviderRateLimitedInsteadOfGatewayTimeout() {
        AiGatewayClientException exception = Assertions.assertThrows(AiGatewayClientException.class,
                () -> service.chatCompletion(ChatRequestFixtures.simpleRequest(), httpRequest(), tenantContext()).block());

        Assertions.assertEquals(AiGatewayErrorCode.PROVIDER_RATE_LIMITED, exception.getErrorCode(),
                "上游一直 429 时应对外报限流，而不是 504 网关超时");
        Assertions.assertEquals(429, exception.getErrorCode().getStatus());
        // 重试策略要真的生效过：1 次首发 + 2 次重试
        Assertions.assertEquals(3, upstreamCalls.get(), "应按路由策略重试到上限");
    }

    private WebClient alwaysTooManyRequestsWebClient() {
        return WebClient.builder().exchangeFunction(request -> {
            upstreamCalls.incrementAndGet();
            return Mono.just(ClientResponse.create(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.CONTENT_TYPE, "application/json")
                    .body("{\"error\":{\"message\":\"rate limited\"}}")
                    .build());
        }).build();
    }

    private AiGatewayProperties.ProviderCredential credential() {
        AiGatewayProperties.ProviderCredential credential = new AiGatewayProperties.ProviderCredential();
        credential.setApiKey("sk-platform");
        return credential;
    }

    private ServerHttpRequest httpRequest() {
        return MockServerHttpRequest.post("/v1/chat/completions")
                .header("X-Request-Id", REQUEST_ID)
                .build();
    }

    private TenantContext tenantContext() {
        return new TenantContext("tenant-a", "app-a", "key-a");
    }
}
