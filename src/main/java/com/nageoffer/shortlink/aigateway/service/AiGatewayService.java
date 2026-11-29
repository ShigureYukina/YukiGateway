package com.nageoffer.shortlink.aigateway.service;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.config.AiGatewayTracer;
import com.nageoffer.shortlink.aigateway.config.AiGatewayTracer.Span;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorMapper;
import com.nageoffer.shortlink.aigateway.governance.QuotaPreCheckContext;
import com.nageoffer.shortlink.aigateway.governance.RateLimitHeaderService;
import com.nageoffer.shortlink.aigateway.governance.RedisTokenQuotaService;
import com.nageoffer.shortlink.aigateway.governance.StreamUsageCollector;
import com.nageoffer.shortlink.aigateway.governance.UsageDetail;
import com.nageoffer.shortlink.aigateway.governance.UsageExtractor;
import com.nageoffer.shortlink.aigateway.observability.AiCallRecord;
import com.nageoffer.shortlink.aigateway.observability.AiGatewayMetricsRecorder;
import com.nageoffer.shortlink.aigateway.observability.AiRequestTraceEvent;
import com.nageoffer.shortlink.aigateway.observability.RequestTracePublisher;
import com.nageoffer.shortlink.aigateway.routing.AiRoutingResult;
import com.nageoffer.shortlink.aigateway.routing.RoutingPlanResolver;
import com.nageoffer.shortlink.aigateway.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AI 网关核心编排服务。
 * <p>
 * 职责：路由解析、配额预检与结算、缓存命中、重试超时、
 * 安全过滤、插件扩展与可观测埋点。
 * <p>
 * 边界：真正"把请求打出去"的部分（协议转换、凭证注入、熔断重试超时、回退归因）在
 * {@link UpstreamCallExecutor}；链路事件装配在 {@link RequestTracePublisher}。
 * 本类只决定"这次请求该怎么走、怎么结账"。
 * <p>
 * 构造参数顺序由字段声明顺序决定（{@code @RequiredArgsConstructor}），测试按位置构造。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class AiGatewayService {

    private static final String DONE_PAYLOAD = "[DONE]";

    /**
     * 允许透传给上游的客户端头白名单。
     * <p>
     * 采用白名单而非黑名单：Authorization 承载的是平台身份，绝不能再外流；
     * 其余未知头也可能携带内部信息，默认丢弃更安全。
     */
    private static final Set<String> FORWARDED_CLIENT_HEADERS = Set.of(
            "OpenAI-Beta",
            "OpenAI-Organization",
            "Idempotency-Key"
    );

    private final RoutingPlanResolver routingPlanResolver;

    private final AiGatewayMetricsRecorder metricsRecorder;

    private final RedisTokenQuotaService redisTokenQuotaService;

    private final UsageExtractor usageExtractor;

    private final AiCacheFacade aiCacheFacade;

    private final AiGatewayProperties properties;

    private final AiGatewayTracer aiGatewayTracer;

    private final RateLimitHeaderService rateLimitHeaderService;

    private final RequestTracePublisher tracePublisher;

    private final UpstreamCallExecutor upstreamCallExecutor;

    /**
     * 非流式聊天补全链路。
     * <p>
     * 主要阶段：路由 -> 缓存 -> 配额 -> 适配转换 -> 上游调用 -> 输出治理 -> 结算与指标。
     */
    public Mono<String> chatCompletion(AiChatCompletionReqDTO request, ServerHttpRequest httpRequest, TenantContext tenantContext) {
        HttpHeaders headers = httpRequest.getHeaders();
        Span span = aiGatewayTracer.startSpan("ai-gateway.chat-completion");
        RoutingPlanResolver.RoutingPlan plan = routingPlanResolver.resolve(tenantContext, request.getModel(), headers);
        // 生效模型必须回写：租户映射后的名字才是真正要发的，也是缓存键的依据
        request.setModel(plan.effectiveModel());
        AiRoutingResult routing = plan.routing();
        String requestId = resolveRequestId(headers);
        aiGatewayTracer.tag(span, "request.id", requestId);
        aiGatewayTracer.tag(span, "provider", routing.getProvider());
        aiGatewayTracer.tag(span, "model", routing.getProviderModel());
        aiGatewayTracer.tag(span, "tenant.id", tenantContext.tenantId());
        aiGatewayTracer.tag(span, "route.source", routing.getRouteSource());
        tracePublisher.publish(requestId, tenantContext, AiRequestTraceEvent.STAGE_ROUTING, "ok",
                routing.getProvider(), routing.getProviderModel(), "routeSource=" + routing.getRouteSource(), null, Boolean.FALSE);
        HttpHeaders forwardHeaders = buildForwardHeaders(headers, requestId);
        boolean cacheEnabled = aiCacheFacade.enabled(headers);
        String cacheKey = cacheEnabled ? aiCacheFacade.key(tenantContext, routing, request) : null;
        List<RouteTarget> routeTargets = RouteTarget.from(routing);

        Mono<String> cachedResponse = cacheEnabled
                ? aiCacheFacade.load(cacheKey, span, routing, request, tenantContext, requestId)
                : Mono.empty();

        return cachedResponse.switchIfEmpty(Mono.defer(() -> {
            // start 必须在缓存未命中之后取：把它提前会把缓存查找耗时算进上游延迟，
            // 直接污染 provider 健康分与调用明细里的 latency。
            Instant start = Instant.now();
            UpstreamCallContext callContext = new UpstreamCallContext(
                    routeTargets, request, forwardHeaders, requestId, tenantContext, start);
            return redisTokenQuotaService.preCheck(tenantContext, httpRequest, routing.getProvider(), routing.getProviderModel(), request)
                    // 限流响应头必须在预检时刻落快照：结算（尤其 SSE 的流结束）发生在响应提交之后，
                    // 那时再 record，beforeCommit 的 consume 永远扑空，还会在快照表里留下永不清理的条目
                    .doOnNext(quotaContext -> {
                        rateLimitHeaderService.record(requestId, rateLimitHeaderService.buildTokenHeaders(
                                quotaContext.getMinuteQuota(), quotaContext.getMinuteUsedAfterReserve(),
                                quotaContext.getDayQuota(), quotaContext.getDayUsedAfterReserve()));
                        tracePublisher.publish(requestId, tenantContext, AiRequestTraceEvent.STAGE_QUOTA, "ok",
                                routing.getProvider(), routing.getProviderModel(),
                                "reservedTokens=" + quotaContext.getReservedTokens(), start, Boolean.FALSE);
                    })
                    .flatMap(quotaContext -> upstreamCallExecutor.callWithFallback(callContext)
                            .doOnSuccess(attemptResult -> {
                                String body = attemptResult.body();
                                UsageDetail usageDetail = usageExtractor.extractUsage(body);
                                Long totalTokens = usageDetail == null ? null : usageDetail.getTotalTokens();
                                if (totalTokens != null) {
                                    settleQuota(quotaContext, totalTokens, requestId);
                                } else {
                                    log.warn("usage missing from upstream response, quota stays at reserved value: requestId={}", requestId);
                                }
                                if (cacheEnabled) {
                                    aiCacheFacade.write(cacheKey, body, routing, request, tenantContext, requestId);
                                }
                                long tokenIn = usageDetail == null ? 0L : safeLong(usageDetail.getPromptTokens());
                                long tokenOut = usageDetail == null ? 0L : safeLong(usageDetail.getCompletionTokens());
                                long latencyMillis = Duration.between(start, Instant.now()).toMillis();
                                aiGatewayTracer.tag(span, "actual.provider", attemptResult.provider());
                                aiGatewayTracer.tag(span, "actual.model", attemptResult.providerModel());
                                tracePublisher.publish(requestId, tenantContext, AiRequestTraceEvent.STAGE_COMPLETED, "ok",
                                        attemptResult.provider(), attemptResult.providerModel(), null, start, Boolean.FALSE);
                                routingPlanResolver.recordOutcome(attemptResult.provider(), attemptResult.providerModel(),
                                        latencyMillis, true, tokenIn, tokenOut);
                                metricsRecorder.recordCall(AiCallRecord
                                        .forRequest(requestId, tenantContext, attemptResult.provider(), attemptResult.providerModel())
                                        .tokenIn(tokenIn)
                                        .tokenOut(tokenOut)
                                        .latencyMillis(latencyMillis)
                                        .status(200)
                                        .cacheHit(false)
                                        .build());
                                aiGatewayTracer.end(span);
                            })
                            .doOnError(ex -> {
                                releaseQuota(quotaContext, requestId);
                                tracePublisher.publish(requestId, tenantContext, AiRequestTraceEvent.STAGE_FAILED, "error",
                                        routing.getProvider(), routing.getProviderModel(), ex.getMessage(), start, Boolean.FALSE);
                                aiGatewayTracer.tag(span, "error", ex.getMessage());
                                aiGatewayTracer.endWithError(span, ex);
                                metricsRecorder.recordCall(AiCallRecord
                                        .forRequest(requestId, tenantContext, routing.getProvider(), routing.getProviderModel())
                                        .tokenIn(0L)
                                        .tokenOut(0L)
                                        .latencyMillis(Duration.between(start, Instant.now()).toMillis())
                                        .status(resolveStatus(ex))
                                        .cacheHit(false)
                                        .build());
                            })
                            .map(AttemptResult::body));
        }));
    }

    /**
     * 流式聊天补全链路（SSE）。
     * <p>
     * 与非流式链路共用路由与治理逻辑，差异在于：
     * <ul>
     *   <li>用量只能在 chunk 经过时增量收集，结束时按实际用量结算；</li>
     *   <li>流中途失败不能再改 HTTP 状态码，改为下发一个 OpenAI 兼容错误帧并补 [DONE]；</li>
     *   <li>客户端取消要退还预扣配额，否则断开的流会持续占用额度。</li>
     * </ul>
     */
    public Flux<String> streamChatCompletion(AiChatCompletionReqDTO request, ServerHttpRequest httpRequest, TenantContext tenantContext) {
        HttpHeaders headers = httpRequest.getHeaders();
        Span span = aiGatewayTracer.startSpan("ai-gateway.stream-chat-completion");
        RoutingPlanResolver.RoutingPlan plan = routingPlanResolver.resolve(tenantContext, request.getModel(), headers);
        request.setModel(plan.effectiveModel());
        AiRoutingResult routing = plan.routing();
        String requestId = resolveRequestId(headers);
        aiGatewayTracer.tag(span, "request.id", requestId);
        aiGatewayTracer.tag(span, "provider", routing.getProvider());
        aiGatewayTracer.tag(span, "model", routing.getProviderModel());
        aiGatewayTracer.tag(span, "tenant.id", tenantContext.tenantId());
        aiGatewayTracer.tag(span, "stream", "true");
        tracePublisher.publish(requestId, tenantContext, AiRequestTraceEvent.STAGE_ROUTING, "ok",
                routing.getProvider(), routing.getProviderModel(), "routeSource=" + routing.getRouteSource(), null, Boolean.TRUE);
        HttpHeaders forwardHeaders = buildForwardHeaders(headers, requestId);
        List<RouteTarget> routeTargets = RouteTarget.from(routing);
        Instant start = Instant.now();
        StreamUsageCollector collector = new StreamUsageCollector(usageExtractor);
        AtomicReference<RouteTarget> servingRoute = new AtomicReference<>(routeTargets.get(0));
        UpstreamCallContext callContext = new UpstreamCallContext(
                routeTargets, request, forwardHeaders, requestId, tenantContext, start);

        return redisTokenQuotaService.preCheck(tenantContext, httpRequest, routing.getProvider(), routing.getProviderModel(), request)
                .doOnNext(quotaContext -> {
                    rateLimitHeaderService.record(requestId, rateLimitHeaderService.buildTokenHeaders(
                            quotaContext.getMinuteQuota(), quotaContext.getMinuteUsedAfterReserve(),
                            quotaContext.getDayQuota(), quotaContext.getDayUsedAfterReserve()));
                    tracePublisher.publish(requestId, tenantContext, AiRequestTraceEvent.STAGE_QUOTA, "ok",
                            routing.getProvider(), routing.getProviderModel(),
                            "reservedTokens=" + quotaContext.getReservedTokens(), start, Boolean.TRUE);
                })
                .flatMapMany(quotaContext -> {
                    AtomicBoolean finalized = new AtomicBoolean(false);
                    AtomicBoolean firstTokenSeen = new AtomicBoolean(false);
                    return upstreamCallExecutor.callStreamWithFallback(callContext, collector, servingRoute)
                            .doOnNext(chunk -> {
                                if (firstTokenSeen.compareAndSet(false, true)) {
                                    tracePublisher.publish(requestId, tenantContext, AiRequestTraceEvent.STAGE_FIRST_TOKEN, "ok",
                                            servingRoute.get().provider(), servingRoute.get().providerModel(),
                                            null, start, Boolean.TRUE);
                                }
                            })
                            .doOnComplete(() -> finalizeStream(StreamOutcome.COMPLETED, finalized, quotaContext, collector,
                                    span, servingRoute.get(), tenantContext, requestId, start))
                            .doOnError(ex -> finalizeStream(StreamOutcome.FAILED, finalized, quotaContext, collector,
                                    span, servingRoute.get(), tenantContext, requestId, start))
                            .doOnCancel(() -> finalizeStream(StreamOutcome.CANCELLED, finalized, quotaContext, collector,
                                    span, servingRoute.get(), tenantContext, requestId, start))
                            .concatWith(Flux.defer(() -> collector.doneSeen() ? Flux.empty() : Flux.just(DONE_PAYLOAD)))
                            .onErrorResume(ex -> Flux.just(AiGatewayErrorMapper.toErrorFramePayload(ex), DONE_PAYLOAD));
                });
    }

    /**
     * 流式终态统一处理：结算用量、记录指标、收尾 span。
     * <p>
     * 三个终态回调理论上互斥，但取消与完成可能在竞态下同时触发，因此用 {@code finalized} 兜底。
     */
    private void finalizeStream(StreamOutcome outcome,
                                AtomicBoolean finalized,
                                QuotaPreCheckContext quotaContext,
                                StreamUsageCollector collector,
                                Span span,
                                RouteTarget servingRoute,
                                TenantContext tenantContext,
                                String requestId,
                                Instant start) {
        if (!finalized.compareAndSet(false, true)) {
            return;
        }
        UsageDetail usage = collector.usage();
        Long totalTokens = usage == null ? null : usage.getTotalTokens();
        if (totalTokens != null && totalTokens > 0) {
            settleQuota(quotaContext, totalTokens, requestId);
        } else if (outcome == StreamOutcome.COMPLETED) {
            log.warn("stream finished without usage, quota stays at reserved value: requestId={}", requestId);
        } else {
            releaseQuota(quotaContext, requestId);
        }

        Integer status = switch (outcome) {
            case COMPLETED -> 200;
            case CANCELLED -> 499;
            case FAILED -> 502;
        };
        long tokenIn = usage == null ? 0L : safeLong(usage.getPromptTokens());
        long tokenOut = usage == null ? 0L : safeLong(usage.getCompletionTokens());
        long latencyMillis = Duration.between(start, Instant.now()).toMillis();
        if (outcome == StreamOutcome.COMPLETED) {
            aiGatewayTracer.tag(span, "actual.provider", servingRoute.provider());
            aiGatewayTracer.tag(span, "actual.model", servingRoute.providerModel());
            aiGatewayTracer.end(span);
            routingPlanResolver.recordOutcome(servingRoute.provider(), servingRoute.providerModel(),
                    latencyMillis, true, tokenIn, tokenOut);
            tracePublisher.publish(requestId, tenantContext, AiRequestTraceEvent.STAGE_COMPLETED, "ok",
                    servingRoute.provider(), servingRoute.providerModel(), null, start, Boolean.TRUE);
        } else {
            aiGatewayTracer.tag(span, "stream.outcome", outcome.name().toLowerCase());
            // 客户端取消不等于上游故障，状态上要分得清
            tracePublisher.publish(requestId, tenantContext, AiRequestTraceEvent.STAGE_FAILED,
                    outcome == StreamOutcome.CANCELLED ? "cancelled" : "error",
                    servingRoute.provider(), servingRoute.providerModel(),
                    "stream " + outcome.name().toLowerCase(), start, Boolean.TRUE);
            aiGatewayTracer.endWithError(span, new IllegalStateException("stream " + outcome.name().toLowerCase()));
        }
        metricsRecorder.recordCall(AiCallRecord
                .forRequest(requestId, tenantContext, servingRoute.provider(), servingRoute.providerModel())
                .tokenIn(tokenIn)
                .tokenOut(tokenOut)
                .latencyMillis(latencyMillis)
                .status(status)
                .cacheHit(false)
                .build());
    }

    /**
     * 按实际用量结算配额，并把结算后的剩余量写进响应头快照。
     */
    private void settleQuota(QuotaPreCheckContext quotaContext, long actualTokens, String requestId) {
        redisTokenQuotaService.adjustByActualUsage(quotaContext, actualTokens)
                .subscribe(ignored -> {
                }, ex -> log.warn("failed to settle token quota: requestId={}", requestId, ex));
    }

    private void releaseQuota(QuotaPreCheckContext quotaContext, String requestId) {
        redisTokenQuotaService.release(quotaContext)
                .subscribe(ignored -> {
                }, ex -> log.warn("failed to release reserved token quota: requestId={}", requestId, ex));
    }

    /**
     * 流式终态。
     */
    private enum StreamOutcome {
        COMPLETED,
        FAILED,
        CANCELLED
    }

    /**
     * 组装透传到上游的请求头。
     * <p>
     * 只搬运白名单内的客户端头 + 链路 ID；上游凭证由 {@link UpstreamCallExecutor} 注入。
     */
    private HttpHeaders buildForwardHeaders(HttpHeaders source, String requestId) {
        HttpHeaders target = new HttpHeaders();
        target.set("X-Request-Id", requestId);
        for (String headerName : FORWARDED_CLIENT_HEADERS) {
            String value = source.getFirst(headerName);
            if (StringUtils.hasText(value)) {
                target.set(headerName, value);
            }
        }
        return target;
    }

    /**
     * 优先复用客户端传入的 X-Request-Id；若无则网关生成。
     */
    private String resolveRequestId(HttpHeaders headers) {
        String requestId = headers.getFirst("X-Request-Id");
        return requestId == null ? UUID.randomUUID().toString() : requestId;
    }

    /**
     * 将不同异常类型统一映射为可观测状态码。
     */
    private Integer resolveStatus(Throwable throwable) {
        return AiGatewayErrorMapper.statusOf(throwable);
    }

    /**
     * 安全处理可空 Long，避免空指针。
     */
    private long safeLong(Long value) {
        return value == null ? 0L : value;
    }
}
