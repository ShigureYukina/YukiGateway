package com.nageoffer.shortlink.aigateway.service;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.config.AiGatewayTracer;
import com.nageoffer.shortlink.aigateway.config.AiGatewayTracer.Span;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;
import com.nageoffer.shortlink.aigateway.governance.AiCacheControlService;
import com.nageoffer.shortlink.aigateway.governance.AiCacheKeyService;
import com.nageoffer.shortlink.aigateway.governance.AiCacheStatsService;
import com.nageoffer.shortlink.aigateway.governance.RedisResponseCacheService;
import com.nageoffer.shortlink.aigateway.governance.SemanticCacheService;
import com.nageoffer.shortlink.aigateway.observability.AiCallRecord;
import com.nageoffer.shortlink.aigateway.observability.AiGatewayMetricsRecorder;
import com.nageoffer.shortlink.aigateway.observability.AiRequestTraceEvent;
import com.nageoffer.shortlink.aigateway.observability.RequestTracePublisher;
import com.nageoffer.shortlink.aigateway.routing.AiRoutingResult;
import com.nageoffer.shortlink.aigateway.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 缓存关注点的唯一入口：开关判定、缓存键、精确读取、语义读取、写入与命中记账。
 * <p>
 * 抽出来的原因是 {@link AiGatewayService} 之前直接注入了 5 个缓存协作者
 * （控制、键、统计、精确缓存、语义缓存），让它同时是编排者和缓存实现细节的持有者。
 * 缓存对外只暴露「能不能用、命中与否」两件事，其余是它的内部结构。
 * <p>
 * 命中记账（进程内统计 + 租户聚合 + 调用明细）刻意收在这里：这三处必须给出一致结论，
 * 分散回编排层就会重演「租户 cacheHit 记到了、调用列表里却找不到这次请求」。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiCacheFacade {

    private final AiCacheControlService aiCacheControlService;

    private final AiCacheKeyService aiCacheKeyService;

    private final AiCacheStatsService aiCacheStatsService;

    private final RedisResponseCacheService redisResponseCacheService;

    private final SemanticCacheService semanticCacheService;

    private final AiGatewayProperties properties;

    private final AiGatewayTracer aiGatewayTracer;

    private final RequestTracePublisher tracePublisher;

    private final AiGatewayMetricsRecorder metricsRecorder;

    /**
     * 本次请求是否走缓存（含请求头覆盖）。
     */
    public boolean enabled(HttpHeaders headers) {
        return aiCacheControlService.enabledForRequest(headers, false);
    }

    public String key(TenantContext tenantContext, AiRoutingResult routing, AiChatCompletionReqDTO request) {
        return aiCacheKeyService.build(tenantContext, routing.getProvider(), routing.getProviderModel(), request);
    }

    /**
     * 精确缓存 + 语义缓存读取：命中则结束 span 并返回缓存体，未命中记录 miss 统计后返回空 Mono。
     * <p>
     * 精确缓存走响应式 Redis；语义缓存实现目前仍是同步客户端，因此放到弹性线程池执行，
     * 避免在 Netty 事件循环上阻塞。
     */
    public Mono<String> load(String cacheKey, Span span, AiRoutingResult routing,
                              AiChatCompletionReqDTO request, TenantContext tenantContext, String requestId) {
        return redisResponseCacheService.get(cacheKey)
                // 缓存是加速手段：Redis 慢就当作没命中直接走上游，
                // 不能让一次 GET 把整个请求拖住（Lettuce 连不上时是 5s x 3 重试）。
                .timeout(properties.getCache().getLookupTimeout())
                .onErrorResume(ex -> {
                    log.warn("cache lookup failed, fallback to upstream: requestId={}, reason={}",
                            requestId, ex.getClass().getSimpleName());
                    return Mono.empty();
                })
                .flatMap(cached -> {
                    recordHit(CacheHitKind.EXACT, span, routing, tenantContext, requestId);
                    return Mono.just(cached);
                })
                .switchIfEmpty(Mono.defer(() -> findSemanticCached(routing, request, tenantContext)
                        .flatMap(semanticCached -> {
                            recordHit(CacheHitKind.SEMANTIC, span, routing, tenantContext, requestId);
                            return Mono.just(semanticCached);
                        })
                        .switchIfEmpty(Mono.defer(() -> {
                            tracePublisher.publish(requestId, tenantContext, AiRequestTraceEvent.STAGE_CACHE, "miss",
                                    routing.getProvider(), routing.getProviderModel(), null, null, Boolean.FALSE);
                            aiCacheStatsService.recordMiss();
                            metricsRecorder.recordTenantCacheEvent(tenantContext.tenantId(), "miss");
                            return Mono.empty();
                        }))));
    }

    /**
     * 写入响应缓存与语义缓存。
     * <p>
     * 缓存写失败只降级为「本次未缓存」，不能影响已经成功的响应。
     */
    public void write(String cacheKey, String body, AiRoutingResult routing,
                      AiChatCompletionReqDTO request, TenantContext tenantContext, String requestId) {
        redisResponseCacheService.put(cacheKey, body, properties.getCache().getTtl())
                .subscribe(ignored -> {
                }, ex -> log.warn("failed to write response cache: requestId={}", requestId, ex));
        Mono.fromRunnable(() -> semanticCacheService.put(routing.getProvider(), routing.getProviderModel(),
                        tenantContext.tenantId(), request, body))
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(ignored -> {
                }, ex -> log.warn("failed to write semantic cache: requestId={}", requestId, ex));
        aiCacheStatsService.recordWrite();
        metricsRecorder.recordTenantCacheEvent(tenantContext.tenantId(), "write");
    }

    /**
     * 缓存命中的统一记录点。
     * <p>
     * 精确命中与语义命中是同一类事实——这次请求没有打到上游，因此它必须在三处统计上给出一致的结论：
     * <ul>
     *   <li>{@link AiCacheStatsService} 快照：按命中类型分别计数，供 {@code /v1/cache/stats} 看进程内趋势；</li>
     *   <li>Redis 租户聚合：两类命中都计入 {@code cacheHit}；</li>
     *   <li>调用明细 {@link AiCallRecord}：账单导出与调用列表的数据源。</li>
     * </ul>
     * 语义命中原先漏写调用明细，于是出现"租户 cacheHit 记到了、调用列表里却找不到这次请求"，
     * 两个数字天然对不上。两类命中的写入收进这一个方法，就不会再各写一半。
     */
    private void recordHit(CacheHitKind kind, Span span, AiRoutingResult routing,
                           TenantContext tenantContext, String requestId) {
        aiGatewayTracer.tag(span, "cache.hit", kind.tracerTag());
        tracePublisher.publish(requestId, tenantContext, AiRequestTraceEvent.STAGE_CACHE, "hit",
                routing.getProvider(), routing.getProviderModel(), kind.traceDetail(), null, Boolean.FALSE);
        if (kind == CacheHitKind.EXACT) {
            aiCacheStatsService.recordHit();
        } else {
            aiCacheStatsService.recordSemanticHit();
        }
        metricsRecorder.recordTenantCacheEvent(tenantContext.tenantId(), "hit");
        metricsRecorder.recordCall(AiCallRecord.builder()
                .requestId(requestId)
                .provider(routing.getProvider())
                .model(routing.getProviderModel())
                .tenantId(tenantContext.tenantId())
                .appId(tenantContext.appId())
                .keyId(tenantContext.keyId())
                .tokenIn(0L)
                .tokenOut(0L)
                // 命中没走上游，"无上游耗时"记 0，不要与真实上游延迟混进同一个分布
                .latencyMillis(0L)
                .status(200)
                .cacheHit(true)
                .build());
        aiGatewayTracer.end(span);
    }

    private Mono<String> findSemanticCached(AiRoutingResult routing, AiChatCompletionReqDTO request,
                                            TenantContext tenantContext) {
        return Mono.fromCallable(() -> semanticCacheService.find(routing.getProvider(), routing.getProviderModel(),
                        tenantContext.tenantId(), request))
                .subscribeOn(Schedulers.boundedElastic())
                // 语义缓存是同步客户端：Redis 挂住时阻塞的是弹性线程池里的任务，
                // 外层没有超时的话 Mono 永不完成，请求会一直停在这里。
                // 超时后取消订阅，任务随线程中断结束，请求按未命中走上游。
                .timeout(properties.getCache().getLookupTimeout())
                .flatMap(optional -> optional.map(Mono::just).orElseGet(Mono::empty))
                .onErrorResume(ex -> {
                    log.warn("semantic cache lookup failed, fallback to upstream: {}", ex.getMessage());
                    return Mono.empty();
                });
    }

    /**
     * 缓存命中类型。两类命中在"有没有打到上游"上完全一样，只在统计归属与链路文案上不同。
     */
    private enum CacheHitKind {

        EXACT("true", "精确缓存命中"),
        SEMANTIC("semantic", "语义缓存命中");

        private final String tracerTag;

        private final String traceDetail;

        CacheHitKind(String tracerTag, String traceDetail) {
            this.tracerTag = tracerTag;
            this.traceDetail = traceDetail;
        }

        String tracerTag() {
            return tracerTag;
        }

        String traceDetail() {
            return traceDetail;
        }
    }
}
