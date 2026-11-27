package com.nageoffer.shortlink.aigateway.config;

import lombok.RequiredArgsConstructor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 网关链路追踪辅助类。
 * <p>
 * 只做进程内记账，不导出到任何外部系统：项目没有接 OTLP collector，
 * 之前挂着的 exporter 每个请求都在构造并丢弃 span，属于纯粹的空转。
 * <p>
 * 保留这层抽象的两个理由：
 * <ul>
 *   <li>调用方（{@code AiGatewayService}）有二十余处 {@code tag/end} 调用，
 *       它们表达的是「这一步值得留痕」这个业务意图，不该因为换追踪实现而改动；</li>
 *   <li>将来真接 exporter 时只改本类内部，调用方零改动。</li>
 * </ul>
 * <p>
 * {@code tracingEnabled=false} 时 {@link #startSpan} 返回 {@code null}，
 * 后续 tag/end 全部退化成空操作——调用方不必判空。
 */
@RequiredArgsConstructor
public class AiGatewayTracer {

    private final AiGatewayProperties properties;

    /**
     * 创建并启动一个 span。追踪关闭时返回 {@code null}。
     */
    public Span startSpan(String name) {
        if (!properties.getObservability().isTracingEnabled()) {
            return null;
        }
        return new Span(name);
    }

    /**
     * 为 span 添加标签。span 或值缺失时静默跳过。
     */
    public void tag(Span span, String key, String value) {
        if (span != null && key != null && value != null) {
            span.tags().put(key, value);
        }
    }

    /**
     * 标记 span 出错并结束。
     */
    public void endWithError(Span span, Throwable error) {
        if (span != null) {
            span.markError(error);
            span.markEnded();
        }
    }

    /**
     * 正常结束 span。
     */
    public void end(Span span) {
        if (span != null) {
            span.markEnded();
        }
    }

    /**
     * 一次调用的留痕。字段只增不减，供本地排障与测试断言。
     * <p>
     * 不做线程安全包装：span 在单个请求的响应式链路上流转，正常路径不跨线程改写；
     * 真要并发写，标签也只会互相覆盖，不影响主流程。
     */
    public static final class Span {

        private final String name;

        private final Map<String, String> tags = new LinkedHashMap<>();

        private Throwable error;

        private boolean ended;

        Span(String name) {
            this.name = name;
        }

        public String name() {
            return name;
        }

        public Map<String, String> tags() {
            return tags;
        }

        public Throwable error() {
            return error;
        }

        public boolean isEnded() {
            return ended;
        }

        void markError(Throwable error) {
            this.error = error;
        }

        void markEnded() {
            this.ended = true;
        }
    }
}
