package com.nageoffer.shortlink.aigateway.service;

import com.nageoffer.shortlink.aigateway.adapter.ProviderAdapter;
import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.dto.model.AiCanonicalChatRequest;
import com.nageoffer.shortlink.aigateway.dto.model.AiCanonicalMessage;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionMessage;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayUpstreamException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayUpstreamRateLimitedException;
import com.nageoffer.shortlink.aigateway.governance.AiSafetyGuard;
import com.nageoffer.shortlink.aigateway.governance.ProviderRateLimitService;
import com.nageoffer.shortlink.aigateway.governance.StreamUsageCollector;
import com.nageoffer.shortlink.aigateway.governance.UpstreamCredentialService;
import com.nageoffer.shortlink.aigateway.observability.AiRequestTraceEvent;
import com.nageoffer.shortlink.aigateway.observability.RequestTracePublisher;
import com.nageoffer.shortlink.aigateway.plugin.PluginChainService;
import com.nageoffer.shortlink.aigateway.plugin.PluginRequestContext;
import com.nageoffer.shortlink.aigateway.plugin.PluginResponseContext;
import com.nageoffer.shortlink.aigateway.routing.AiRoutePolicy;
import com.nageoffer.shortlink.aigateway.routing.ProviderRoutingService;
import com.nageoffer.shortlink.aigateway.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreaker;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreakerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * 上游调用执行器：把"请求真正打出去"这件事从编排里分离出来。
 * <p>
 * 负责一件事——给定一组路由目标，按序尝试直到有一个成功，并且把这条链路上的机制都收在这里：
 * <ul>
 *   <li>通道级 RPM 闸门（超限视为通道故障，可回退；不占用也不污染其他通道）；</li>
 *   <li>凭证注入与 Key 池回灌（成功/失败都按具体这把 Key 归因）；</li>
 *   <li>协议适配（请求/响应/SSE 三向转换）、插件前后置、输出安全过滤；</li>
 *   <li>熔断、重试、超时的装配；</li>
 *   <li>失败归因：只有"这条通道本身不行"才回退并计入健康度。</li>
 * </ul>
 * 用量结算、缓存、指标记账仍留在编排侧——那些是"这一次请求怎么结账"，与"怎么把请求打出去"不同层。
 * <p>
 * 非流式与流式刻意放在同一个类里：两者共享上面全部机制，差异只在 {@code exchangeToMono} 与
 * {@code exchangeToFlux}、以及成功终态是 {@code doOnNext} 还是 {@code doOnComplete}。
 * 拆成两个类会让重试/熔断/超时的装配出现第二份拷贝，而这份拷贝一旦不同步就是线上"只有流式会重试"这类事故。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UpstreamCallExecutor {

    /**
     * 回传给客户端的上游错误体长度上限，避免把上游整段响应塞进错误消息与日志。
     */
    private static final int UPSTREAM_ERROR_BODY_LIMIT = 512;

    private final WebClient aiGatewayWebClient;

    private final List<ProviderAdapter> providerAdapters;

    private final ReactiveCircuitBreakerFactory<?, ?> circuitBreakerFactory;

    private final UpstreamCredentialService upstreamCredentialService;

    private final PluginChainService pluginChainService;

    private final AiSafetyGuard aiSafetyGuard;

    private final ProviderRateLimitService providerRateLimitService;

    private final ProviderRoutingService providerRoutingService;

    private final AiGatewayProperties properties;

    private final RequestTracePublisher tracePublisher;

    /**
     * 非流式调用：返回首个成功目标的结果。
     */
    public Mono<AttemptResult> callWithFallback(UpstreamCallContext context) {
        return callWithFallback(context, 0);
    }

    private Mono<AttemptResult> callWithFallback(UpstreamCallContext context, int index) {
        RouteTarget routeTarget = context.target(index);
        return Mono.defer(() -> {
                    publishStage(context, routeTarget, AiRequestTraceEvent.STAGE_UPSTREAM, "ok",
                            routeTarget.upstreamUri(), Boolean.FALSE);
                    return providerRateLimitService.tryAcquire(routeTarget.provider())
                            .flatMap(allowed -> allowed
                                    ? forwardMono(context, routeTarget)
                                    : Mono.error(rateLimited(routeTarget)));
                })
                .onErrorResume(ex -> {
                    boolean channelFault = isProviderChannelFault(ex);
                    if (channelFault) {
                        providerRoutingService.recordProviderOutcome(routeTarget.provider(), routeTarget.providerModel(),
                                Duration.between(context.start(), Instant.now()).toMillis(), false, 0L, 0L);
                    }
                    if (channelFault && context.hasNext(index)) {
                        publishStage(context, routeTarget, AiRequestTraceEvent.STAGE_FALLBACK, "error",
                                ex.getMessage(), Boolean.FALSE);
                        log.warn("route failed, fallback to next provider: requestId={}, provider={}, reason={}",
                                context.requestId(), routeTarget.provider(), ex.getMessage());
                        return callWithFallback(context, index + 1);
                    }
                    if (!context.hasNext(index)) {
                        // 没有下一跳可退：完整上游错误体（含 Key 掩码、上游文档线索）只在日志里留档，
                        // 对外只给 status，否则等于把上游运维细节回传给任意客户端
                        log.warn("upstream call failed with no fallback left: requestId={}, provider={}, reason={}",
                                context.requestId(), routeTarget.provider(), ex.getMessage());
                    }
                    return Mono.error(ex);
                });
    }

    /**
     * 流式调用：与 {@link #callWithFallback} 同一套回退规则，只是终态是流。
     *
     * <p>回退有一条硬边界：<b>只允许发生在首字节之前</b>。一旦本链路已向下游
     * 吐出过任何一个事件（响应头之后客户端已在收 SSE），再切供应商就会让客户端
     * 收到「A 家半截响应 + B 家完整响应」拼接的两段流，SDK 必然解析错乱；
     * 此时即使上游中途断流，也只能以错误帧收场（由编排层的 onErrorResume 统一转换）。
     *
     * @param servingRoute 记录实际服务的那个目标，供调用方在终态结算时归因（回退后与主路由不同）
     */
    public Flux<String> callStreamWithFallback(UpstreamCallContext context,
                                               StreamUsageCollector collector,
                                               AtomicReference<RouteTarget> servingRoute) {
        return callStreamWithFallback(context, 0, collector, servingRoute, new AtomicBoolean(false));
    }

    private Flux<String> callStreamWithFallback(UpstreamCallContext context,
                                                int index,
                                                StreamUsageCollector collector,
                                                AtomicReference<RouteTarget> servingRoute,
                                                AtomicBoolean chunkServed) {
        RouteTarget routeTarget = context.target(index);
        return Flux.defer(() -> {
                    servingRoute.set(routeTarget);
                    publishStage(context, routeTarget, AiRequestTraceEvent.STAGE_UPSTREAM, "ok",
                            routeTarget.upstreamUri(), Boolean.TRUE);
                    return Flux.from(providerRateLimitService.tryAcquire(routeTarget.provider()))
                            .flatMap(allowed -> allowed
                                    ? forwardStream(context, routeTarget, collector, chunkServed)
                                    : Flux.error(rateLimited(routeTarget)));
                })
                .onErrorResume(ex -> {
                    boolean channelFault = isProviderChannelFault(ex);
                    if (channelFault) {
                        providerRoutingService.recordProviderOutcome(routeTarget.provider(), routeTarget.providerModel(),
                                Duration.between(context.start(), Instant.now()).toMillis(), false, 0L, 0L);
                    }
                    if (channelFault && context.hasNext(index) && !chunkServed.get()) {
                        publishStage(context, routeTarget, AiRequestTraceEvent.STAGE_FALLBACK, "error",
                                ex.getMessage(), Boolean.TRUE);
                        log.warn("stream route failed, fallback to next provider: requestId={}, provider={}, reason={}",
                                context.requestId(), routeTarget.provider(), ex.getMessage());
                        return callStreamWithFallback(context, index + 1, collector, servingRoute, chunkServed);
                    }
                    if (channelFault && chunkServed.get()) {
                        // 已经向客户端吐过流：切供应商只会拼出第二段响应，只能以错误帧收场
                        log.warn("stream interrupted after first chunk, fallback disabled: requestId={}, provider={}, reason={}",
                                context.requestId(), routeTarget.provider(), ex.getMessage());
                    }
                    return Flux.error(ex);
                });
    }

    /**
     * 真正把非流式请求打到上游：注入凭证、转换协议，并把结果回灌 Key 池。
     */
    private Mono<AttemptResult> forwardMono(UpstreamCallContext context, RouteTarget routeTarget) {
        ProviderAdapter adapter = resolveAdapter(routeTarget.provider());
        AiCanonicalChatRequest canonicalRequest = buildCanonicalRequest(context.request(), routeTarget.provider(),
                routeTarget.providerModel());
        pluginChainService.executeBeforeRequest(PluginRequestContext.builder()
                .provider(routeTarget.provider())
                .model(routeTarget.providerModel())
                .requestId(context.requestId())
                .request(context.request())
                .headers(context.forwardHeaders())
                .build());
        Object upstreamRequestBody = adapter.toUpstreamRequest(canonicalRequest);
        UpstreamCall upstreamCall = buildUpstreamCall(context.forwardHeaders(), routeTarget.provider(),
                context.tenantContext());
        return aiGatewayWebClient.post()
                .uri(routeTarget.upstreamUri())
                .headers(httpHeaders -> httpHeaders.addAll(upstreamCall.headers()))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(upstreamRequestBody)
                .exchangeToMono(response -> handleUpstreamMonoResponse(response.statusCode(),
                        response.bodyToMono(String.class).defaultIfEmpty(""), routeTarget.routePolicy()))
                .transform(source -> circuitBreaker(routeTarget.provider()).run(source, Mono::error))
                // 包装必须发生在 retryWhen 之前：重试器只认 AiGatewayUpstreamException 判定可重试，
                // 裸的 WebClientRequestException 会在 filter 里被直接放行、不重试也不被包装
                .onErrorMap(this::wrapTransportFailure)
                .transform(source -> applyRetry(source, routeTarget.routePolicy()))
                .timeout(resolveTimeout(routeTarget.routePolicy()))
                .flatMap(upstreamBody -> adapter.fromUpstreamResponse(upstreamBody, canonicalRequest))
                .map(responseBody -> pluginChainService.executeAfterResponse(PluginResponseContext.builder()
                        .provider(routeTarget.provider())
                        .model(routeTarget.providerModel())
                        .requestId(context.requestId())
                        .responseBody(responseBody)
                        .latencyMillis(Duration.between(context.start(), Instant.now()).toMillis())
                        .build()))
                .map(aiSafetyGuard::processOutput)
                .doOnNext(body -> upstreamCredentialService.reportOutcome(upstreamCall.lease(), true, null))
                .doOnError(ex -> upstreamCredentialService.reportOutcome(upstreamCall.lease(), false, ex))
                .map(responseBody -> new AttemptResult(routeTarget.provider(), routeTarget.providerModel(), responseBody));
    }

    /**
     * 流式版本：成功以流正常结束为准，失败按具体异常归因到这把 Key。
     * <p>
     * {@code chunkServed} 在真正向下游吐出事件时置位——它是「禁止再回退」的边界，
     * 取样点放在链路最末端（安全过滤之后），保证与客户端实际收到的事件一一对应。
     */
    private Flux<String> forwardStream(UpstreamCallContext context, RouteTarget routeTarget,
                                       StreamUsageCollector collector, AtomicBoolean chunkServed) {
        ProviderAdapter adapter = resolveAdapter(routeTarget.provider());
        AiCanonicalChatRequest canonicalRequest = buildCanonicalRequest(context.request(), routeTarget.provider(),
                routeTarget.providerModel());
        pluginChainService.executeBeforeRequest(PluginRequestContext.builder()
                .provider(routeTarget.provider())
                .model(routeTarget.providerModel())
                .requestId(context.requestId())
                .request(context.request())
                .headers(context.forwardHeaders())
                .build());
        Object upstreamRequestBody = adapter.toUpstreamRequest(canonicalRequest);
        UpstreamCall upstreamCall = buildUpstreamCall(context.forwardHeaders(), routeTarget.provider(),
                context.tenantContext());
        return aiGatewayWebClient.post()
                .uri(routeTarget.upstreamUri())
                .headers(httpHeaders -> httpHeaders.addAll(upstreamCall.headers()))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(upstreamRequestBody)
                .exchangeToFlux(response -> handleUpstreamFluxResponse(response.statusCode(),
                        response.bodyToFlux(String.class), response.bodyToMono(String.class).defaultIfEmpty(""),
                        routeTarget.routePolicy()))
                .transform(source -> circuitBreaker(routeTarget.provider()).run(source, Flux::error))
                // 与非流式同理：包装要在重试器看到异常之前完成
                .onErrorMap(this::wrapTransportFailure)
                .transform(source -> applyRetry(source, routeTarget.routePolicy()))
                .timeout(resolveTimeout(routeTarget.routePolicy()))
                .transform(upstreamFlux -> adapter.fromUpstreamSse(upstreamFlux, canonicalRequest))
                .doOnNext(collector::accept)
                .map(responseBody -> pluginChainService.executeAfterResponse(PluginResponseContext.builder()
                        .provider(routeTarget.provider())
                        .model(routeTarget.providerModel())
                        .requestId(context.requestId())
                        .responseBody(responseBody)
                        .latencyMillis(Duration.between(context.start(), Instant.now()).toMillis())
                        .build()))
                .map(aiSafetyGuard::processOutput)
                .doOnNext(body -> chunkServed.set(true))
                .doOnComplete(() -> upstreamCredentialService.reportOutcome(upstreamCall.lease(), true, null))
                .doOnError(ex -> upstreamCredentialService.reportOutcome(upstreamCall.lease(), false, ex));
    }

    private void publishStage(UpstreamCallContext context, RouteTarget routeTarget, String stage, String status,
                              String detail, Boolean stream) {
        tracePublisher.publish(context.requestId(), context.tenantContext(), stage, status,
                routeTarget.provider(), routeTarget.providerModel(), detail, context.start(), stream);
    }

    private AiGatewayClientException rateLimited(RouteTarget routeTarget) {
        return new AiGatewayClientException(AiGatewayErrorCode.PROVIDER_RATE_LIMITED,
                "上游渠道已达调用频率上限: " + routeTarget.provider());
    }

    /**
     * 一次上游调用用到的转发头与实际选中的 Key 租约。
     */
    private record UpstreamCall(HttpHeaders headers, UpstreamCredentialService.CredentialLease lease) {
    }

    /**
     * 失败是否归因于该 provider 通道自身。
     * <p>
     * 调用方自身的问题（参数/鉴权/配额）换 provider 也无济于事；
     * 网关配置类问题（缺凭证、缺适配器）恰恰应该换一条可用通道。
     * 该判据同时服务两件事：是否回退、是否计入 provider 健康度——
     * 两者都只在"这条通道本身不行"时才成立。
     */
    private boolean isProviderChannelFault(Throwable throwable) {
        if (throwable instanceof AiGatewayClientException clientException) {
            return switch (clientException.getErrorCode()) {
                case UPSTREAM_CREDENTIAL_MISSING, PROVIDER_NOT_CONFIGURED, PROVIDER_ADAPTER_NOT_FOUND, UPSTREAM_RETRY_EXHAUSTED,
                     PROVIDER_RATE_LIMITED -> true;
                default -> false;
            };
        }
        return true;
    }

    /**
     * 处理非流式上游响应：2xx 直接返回，其余转为统一网关异常。
     */
    private Mono<String> handleUpstreamMonoResponse(HttpStatusCode statusCode, Mono<String> body, AiRoutePolicy routePolicy) {
        if (statusCode.is2xxSuccessful()) {
            return body;
        }
        return body.flatMap(errorBody -> Mono.error(buildUpstreamException(statusCode.value(), errorBody, routePolicy)));
    }

    /**
     * 处理流式上游响应：2xx 继续输出流，其余读取错误体并抛错。
     */
    private Flux<String> handleUpstreamFluxResponse(HttpStatusCode statusCode, Flux<String> fluxBody, Mono<String> monoBody, AiRoutePolicy routePolicy) {
        if (statusCode.is2xxSuccessful()) {
            return fluxBody;
        }
        return monoBody.flatMapMany(errorBody -> Mono.error(buildUpstreamException(statusCode.value(), errorBody, routePolicy)));
    }

    /**
     * 将上游错误包装为可重试/不可重试异常，供重试策略判定。
     * <p>
     * 完整的上游响应体只留在异常 message 里（进日志），对外给出的是不含上游原文的摘要：
     * 上游错误体常带 Key 掩码、账号与文档链接，原样回传等于把上游运维细节交给客户端。
     */
    private RuntimeException buildUpstreamException(int statusCode, String body, AiRoutePolicy routePolicy) {
        boolean retriable = routePolicy.getRetryStatusCodes().contains(statusCode);
        String message = "上游响应异常: status=" + statusCode + ", body=" + truncate(body);
        String clientMessage = "上游响应异常: status=" + statusCode;
        if (statusCode == 429) {
            // 429 单独成类：熔断器按类名把它排除在失败率之外，避免一次瞬时限流摘掉整条渠道
            return new AiGatewayUpstreamRateLimitedException(statusCode, message, retriable,
                    "上游渠道限流: status=" + statusCode);
        }
        return new AiGatewayUpstreamException(statusCode, message, retriable, clientMessage);
    }

    private String truncate(String body) {
        if (body == null) {
            return "";
        }
        return body.length() <= UPSTREAM_ERROR_BODY_LIMIT ? body : body.substring(0, UPSTREAM_ERROR_BODY_LIMIT) + "...(truncated)";
    }

    /**
     * 把连接期失败（DNS 解析不了、连不上、握手失败、读超时）统一成上游异常。
     * <p>
     * 这类异常原本会一路冒到兜底分支，变成 500 {@code internal_error}，并把内部主机名写进响应体：
     * <ul>
     *   <li>500 归错了责任——这是“上游不可达”，不是网关自己坏了，客户端据此会误判可重试性；</li>
     *   <li>回退链路也拦不到它——{@code isProviderChannelFault} 对非客户端异常返回 true 是对的，
     *       但异常类型不对会让健康分/熔断看到的是一个“未知错误”。</li>
     * </ul>
     * 包装后统一是 502（或 429 以外的一律 502），对外只给短消息，主机名只进日志。
     */
    private Throwable wrapTransportFailure(Throwable throwable) {
        if (throwable instanceof AiGatewayUpstreamException || throwable instanceof AiGatewayClientException) {
            return throwable;
        }
        if (throwable instanceof WebClientRequestException
                || throwable instanceof java.util.concurrent.TimeoutException
                || throwable instanceof java.net.UnknownHostException
                || throwable instanceof java.net.ConnectException
                || throwable instanceof io.netty.handler.timeout.ReadTimeoutException) {
            return new AiGatewayUpstreamException(503,
                    "上游不可达: " + throwable.getClass().getSimpleName() + ": " + throwable.getMessage(),
                    true,
                    "上游不可达");
        }
        return throwable;
    }

    /**
     * 基于路由策略构建 Reactor 重试器。
     */
    /**
     * 重试器不存在（不重试）时原样返回，避免让 {@code Retry.max(0)} 把错误再包一层。
     */
    private <T> Mono<T> applyRetry(Mono<T> source, AiRoutePolicy routePolicy) {
        Retry retry = createRetry(routePolicy);
        return retry == null ? source : source.retryWhen(retry);
    }

    private <T> Flux<T> applyRetry(Flux<T> source, AiRoutePolicy routePolicy) {
        Retry retry = createRetry(routePolicy);
        return retry == null ? source : source.retryWhen(retry);
    }

    /**
     * 基于路由策略构建重试器；不重试时返回 null，由调用方跳过整段重试。
     * <p>
     * 不能返回 {@code Retry.max(0)} 了事：它在首个失败时同样会触发
     * {@code onRetryExhaustedThrow}，把已经包装好的上游异常（502）再包一层成
     * "重试耗尽"（504），错误码随之从"上游不可达"退化为"网关超时"。
     */
    private Retry createRetry(AiRoutePolicy routePolicy) {
        Integer maxRetries = routePolicy.getMaxRetries();
        if (maxRetries == null || maxRetries <= 0) {
            return null;
        }
        return Retry.max(maxRetries)
                .filter(retriableExceptionFilter())
                .onRetryExhaustedThrow((retryBackoffSpec, retrySignal) ->
                        retryExhaustedException(retrySignal.failure()));
    }

    /**
     * 重试耗尽后对外抛什么。
     * <p>
     * 上游最后给的是 429 时，不能统一折叠成 504：504 告诉客户端“网关超时”，
     * 官方 SDK 会按超时策略处理（换连接、延长退避），而不是按限流退避，限流语义在出口处就丢了。
     * 429 本身是网关能给出最准确结论的场景，用 {@link AiGatewayErrorCode#PROVIDER_RATE_LIMITED}
     * 原样返回，客户端按 {@code Retry-After} 退避即可。
     * <p>
     * 其余（5xx、连接失败）保持 504：它们对客户端确实是“上游没能在时限内给出可用响应”。
     * <p>
     * 消息里只拼摘要，不拼上游原文：这条消息会出现在响应体的 {@code message} 字段里，
     * 而上游错误体带 Key 掩码与控制台链接，不该回传给调用方（完整原文留在 cause 与日志里）。
     */
    private AiGatewayClientException retryExhaustedException(Throwable failure) {
        String detail = failure instanceof AiGatewayUpstreamException upstreamException
                ? upstreamException.getClientMessage()
                : failure.getClass().getSimpleName();
        if (failure instanceof AiGatewayUpstreamRateLimitedException) {
            return new AiGatewayClientException(AiGatewayErrorCode.PROVIDER_RATE_LIMITED,
                    "上游渠道限流（重试已达上限）: " + detail, failure);
        }
        return new AiGatewayClientException(AiGatewayErrorCode.UPSTREAM_RETRY_EXHAUSTED,
                "上游重试耗尽: " + detail, failure);
    }

    /**
     * 仅对标记为可重试的上游异常执行重试。
     */
    private Predicate<Throwable> retriableExceptionFilter() {
        return throwable -> throwable instanceof AiGatewayUpstreamException upstreamException && upstreamException.isRetriable();
    }

    /**
     * 路由级超时优先；未配置时回退到全局读超时。
     */
    private Duration resolveTimeout(AiRoutePolicy routePolicy) {
        return routePolicy.getRequestTimeout() == null ? properties.getTimeoutRetry().getReadTimeout() : routePolicy.getRequestTimeout();
    }

    /**
     * 依据 provider 名称解析对应适配器。
     */
    private ProviderAdapter resolveAdapter(String provider) {
        return providerAdapters.stream()
                .filter(each -> each.providerName().equals(provider))
                .findFirst()
                .orElseThrow(() -> new AiGatewayClientException(AiGatewayErrorCode.PROVIDER_ADAPTER_NOT_FOUND, "未找到Provider适配器: " + provider));
    }

    /**
     * 将统一请求 DTO 转为网关规范请求模型。
     * <p>
     * 消息里的未知字段与请求级扩展字段一并带走，保证 tools / response_format 等
     * 未显式建模的能力不会被网关吃掉；顺带在转换时做输入侧安全校验，
     * 确保"进上游之前"一定过检。
     */
    private AiCanonicalChatRequest buildCanonicalRequest(AiChatCompletionReqDTO request, String provider, String providerModel) {
        List<AiCanonicalMessage> messages = new ArrayList<>();
        for (AiChatCompletionMessage message : request.getMessages()) {
            aiSafetyGuard.verifyInput(message.getContent());
            // 只把语义固定的字段强类型化，其余原样进 raw，保证透传不被吞。
            Map<String, Object> raw = new LinkedHashMap<>(message.getUnmapped() == null
                    ? Map.of()
                    : message.getUnmapped());
            Object toolCalls = raw.remove("tool_calls");
            Object toolCallId = raw.remove("tool_call_id");
            Object name = raw.remove("name");
            messages.add(AiCanonicalMessage.builder()
                    .role(message.getRole())
                    .content(message.getContent())
                    .name(name == null ? null : String.valueOf(name))
                    .toolCalls(toolCalls instanceof List<?> list ? toToolCallList(list) : null)
                    .toolCallId(toolCallId == null ? null : String.valueOf(toolCallId))
                    .raw(raw)
                    .build());
        }
        Map<String, Object> extra = request.getUnmapped() == null ? Map.of() : request.getUnmapped();
        return AiCanonicalChatRequest.builder()
                .provider(provider)
                .clientModel(request.getModel())
                .providerModel(providerModel)
                .stream(Boolean.TRUE.equals(request.getStream()))
                .temperature(request.getTemperature())
                .maxTokens(request.getMaxTokens())
                .messages(messages)
                .metadata(request.getMetadata())
                .tools(toToolDefinitions(extra.get("tools")))
                .toolChoice(extra.get("tool_choice"))
                .extra(extra)
                .build();
    }

    /**
     * 把客户端的 {@code tools} 归一为 {@code List<Map<String,Object>>}。
     * <p>
     * 只接受 OpenAI 协议里那种对象数组；形态不对时返回 {@code null}，
     * 内容仍留在 {@code extra} 里原样透给上游，不影响透传语义。
     */
    private List<Map<String, Object>> toToolDefinitions(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return null;
        }
        return toToolCallList(list);
    }

    /**
     * 把客户端传来的 {@code tool_calls} 归一为 {@code List<Map<String,Object>>}。
     * <p>
     * 结构不符合 OpenAI 协议时返回 {@code null}，让字段回到「未建模」语义，
     * 由上游决定如何拒绝，网关不在这里替客户端做协议裁剪。
     */
    private List<Map<String, Object>> toToolCallList(List<?> raw) {
        List<Map<String, Object>> normalized = new ArrayList<>(raw.size());
        for (Object each : raw) {
            if (each instanceof Map<?, ?> map) {
                Map<String, Object> converted = new LinkedHashMap<>();
                map.forEach((key, value) -> converted.put(String.valueOf(key), value));
                normalized.add(converted);
            }
        }
        return normalized.isEmpty() ? null : normalized;
    }

    /**
     * 在转发头基础上注入该 provider 的上游凭证。
     */
    private UpstreamCall buildUpstreamCall(HttpHeaders forwardHeaders, String provider, TenantContext tenantContext) {
        HttpHeaders headers = new HttpHeaders();
        headers.addAll(forwardHeaders);
        UpstreamCredentialService.CredentialLease lease =
                upstreamCredentialService.applyCredential(headers, provider, tenantContext.tenantId());
        return new UpstreamCall(headers, lease);
    }

    private ReactiveCircuitBreaker circuitBreaker(String provider) {
        return circuitBreakerFactory.create("provider-" + provider);
    }
}
