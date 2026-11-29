package com.nageoffer.shortlink.aigateway.service;

import com.nageoffer.shortlink.aigateway.service.AiCacheFacade;
import com.nageoffer.shortlink.aigateway.adapter.ProviderAdapter;
import com.nageoffer.shortlink.aigateway.support.ChatRequestFixtures;
import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.config.AiGatewayTracer;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionMessage;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorMapper;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayUpstreamException;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreaker;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreakerFactory;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.http.HttpMethod;
import reactor.core.publisher.Mono;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * 连接期失败的对外错误语义。
 * <p>
 * {@code UpstreamCallExecutor.wrapTransportFailure} 把 DNS 失败、连接拒绝、读超时这类
 * "根本没拿到 HTTP 响应"的异常统一成上游异常。此前只有 DNS 一种被端到端验证过，
 * 剩下几类分支没有覆盖——这些分支恰好决定了客户端看到 502 还是 500：
 * <ul>
 *   <li>500 {@code internal_error} 会让客户端以为是网关自身故障，与"上游不可达"是两回事；</li>
 *   <li>异常原文里带内部主机名，直接回传等于泄露拓扑。</li>
 * </ul>
 * 每个用例断言两件事：错误码是上游类（502），且消息里不含内部地址。
 */
class UpstreamTransportFailureTest {

    private static final String REQUEST_ID = "req-transport";

    private static final String INTERNAL_HOST = "internal-secret-host.example";

    @Test
    void shouldMapUnknownHostToUpstreamErrorWithoutLeakingHostName() {
        assertTransportFailureMapped(new UnknownHostException(INTERNAL_HOST));
    }

    @Test
    void shouldMapConnectionRefusedToUpstreamError() {
        assertTransportFailureMapped(new ConnectException("Connection refused"));
    }

    @Test
    void shouldMapReadTimeoutToUpstreamError() {
        assertTransportFailureMapped(new TimeoutException("Read timed out"));
    }

    @Test
    void shouldMapGenericRequestExceptionToUpstreamError() {
        assertTransportFailureMapped(new IllegalStateException("connection reset"));
    }

    /**
     * 四种传输失败走同一条断言：都必须是 502 + 上游错误码，且不泄露内部主机名。
     */
    private void assertTransportFailureMapped(Throwable transportFailure) {
        AiGatewayUpstreamException exception = Assertions.assertThrows(AiGatewayUpstreamException.class,
                () -> buildService(transportFailure).chatCompletion(ChatRequestFixtures.simpleRequest(), httpRequest(), tenantContext()).block());

        // 包装成上游异常后，AiGatewayErrorMapper 会把它映射为 502：
        // 500 会被误解成网关自己坏了，504 会被当成"网关超时"（本该按连接问题处理）
        Assertions.assertEquals(502, AiGatewayErrorMapper.statusOf(exception),
                "传输失败应折叠为 502，实际 " + AiGatewayErrorMapper.statusOf(exception));
        // 对外摘要不含内部细节，完整原因只留在 message 里进日志
        Assertions.assertEquals("上游不可达", exception.getClientMessage());

        // 对外摘要完全固定，不含任何上游细节；原始原因只在 getMessage() 里进日志
        Assertions.assertFalse(exception.getClientMessage().contains(INTERNAL_HOST),
                "对外错误消息不得回传内部主机名: " + exception.getClientMessage());
        Assertions.assertTrue(exception.getMessage().contains(transportFailure.getMessage()),
                "日志侧仍要保留可定位的原始原因，实际: " + exception.getMessage());
    }

    private AiGatewayService buildService(Throwable transportFailure) {
        AiGatewayProperties properties = new AiGatewayProperties();
        AiGatewayProperties.ProviderCredential credential = new AiGatewayProperties.ProviderCredential();
        credential.setApiKey("sk-platform");
        properties.getUpstream().getProviderCredentials().put("openai", credential);

        RedisTokenQuotaService quotaService = Mockito.mock(RedisTokenQuotaService.class);
        Mockito.when(quotaService.preCheck(Mockito.any(), Mockito.any(), Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenReturn(Mono.just(QuotaPreCheckContext.builder().reservedTokens(0L).build()));
        Mockito.when(quotaService.release(Mockito.any())).thenReturn(Mono.empty());

        ProviderRoutingService routingService = Mockito.mock(ProviderRoutingService.class);
        Mockito.when(routingService.resolve(Mockito.anyString(), Mockito.any())).thenReturn(AiRoutingResult.builder()
                .provider("openai")
                .providerModel("gpt-4o-mini")
                .upstreamUri("http://" + INTERNAL_HOST + "/v1/chat/completions")
                .routePolicy(AiRoutePolicy.builder()
                        .requestTimeout(Duration.ofSeconds(5))
                        // 不重试：直接观察单次传输失败怎么被包装
                        .maxRetries(0)
                        .retryStatusCodes(Set.of())
                        .build())
                .build());

        TenantModelPolicyService tenantModelPolicyService = Mockito.mock(TenantModelPolicyService.class);
        Mockito.when(tenantModelPolicyService.resolveModel(Mockito.any(), Mockito.anyString())).thenReturn("gpt-4o-mini");

        ProviderAdapter adapter = Mockito.mock(ProviderAdapter.class);
        Mockito.when(adapter.providerName()).thenReturn("openai");
        Mockito.when(adapter.toUpstreamRequest(Mockito.any())).thenReturn(Map.of("model", "gpt-4o-mini"));

        @SuppressWarnings("unchecked")
        ReactiveCircuitBreakerFactory<?, ?> factory = Mockito.mock(ReactiveCircuitBreakerFactory.class);
        ReactiveCircuitBreaker breaker = Mockito.mock(ReactiveCircuitBreaker.class);
        Mockito.when(factory.create(Mockito.anyString())).thenReturn(breaker);
        Mockito.when(breaker.run(Mockito.any(Mono.class), Mockito.any())).thenAnswer(invocation -> invocation.getArgument(0));

        RequestTracePublisher tracePublisher = new RequestTracePublisher(Mockito.mock(AiRequestTraceBus.class));
        UpstreamCallExecutor executor = new UpstreamCallExecutor(
                failingWebClient(transportFailure),
                List.of(adapter),
                factory,
                new UpstreamCredentialService(TenantConfigQueryService.fallbackOnly(properties), new ProviderKeyPoolService()),
                Mockito.mock(PluginChainService.class),
                new AiSafetyGuard(properties),
                new ProviderRateLimitService(properties),
                routingService,
                properties,
                tracePublisher
        );
        return new AiGatewayService(
                new RoutingPlanResolver(properties, routingService, tenantModelPolicyService),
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

    /**
     * 模拟连接阶段就失败：WebClient 直接抛 {@link WebClientRequestException}，
     * 与真实 DNS 解析失败/连接拒绝的形态一致（都没有 HTTP 响应）。
     */
    private WebClient failingWebClient(Throwable transportFailure) {
        return WebClient.builder().exchangeFunction(request -> Mono.error(
                new WebClientRequestException(transportFailure, HttpMethod.POST, request.url(),
                        org.springframework.http.HttpHeaders.EMPTY))).build();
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
