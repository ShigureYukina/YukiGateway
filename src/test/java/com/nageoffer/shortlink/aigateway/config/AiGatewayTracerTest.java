package com.nageoffer.shortlink.aigateway.config;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 链路追踪辅助类的行为契约。
 * <p>
 * 这里刻意不依赖 Micrometer 的 Tracer / Span：网关自身不导出 span
 * （没有接任何 OTLP collector），追踪能力退回成「进程内的一层轻量记账」。
 * 保留这层是为了让调用方（AiGatewayService）不必知道追踪是否真的在跑，
 * 也为了将来接回 exporter 时只改这一个类的内部实现。
 */
class AiGatewayTracerTest {

    private AiGatewayProperties properties = new AiGatewayProperties();

    @Test
    void shouldReturnNoSpanWhenTracingDisabled() {
        properties.getObservability().setTracingEnabled(false);
        AiGatewayTracer tracer = new AiGatewayTracer(properties);

        Assertions.assertNull(tracer.startSpan("test-span"));
    }

    @Test
    void shouldReturnSpanWhenTracingEnabled() {
        properties.getObservability().setTracingEnabled(true);
        AiGatewayTracer tracer = new AiGatewayTracer(properties);

        AiGatewayTracer.Span span = tracer.startSpan("test-span");

        Assertions.assertNotNull(span);
        Assertions.assertEquals("test-span", span.name());
    }

    @Test
    void shouldTolerateNullsEverywhere() {
        properties.getObservability().setTracingEnabled(true);
        AiGatewayTracer tracer = new AiGatewayTracer(properties);

        // 调用方会在各种分支里无条件调用这几个方法，包括 span 为 null 的情况
        Assertions.assertDoesNotThrow(() -> tracer.tag(null, "k", "v"));
        Assertions.assertDoesNotThrow(() -> tracer.end(null));
        Assertions.assertDoesNotThrow(() -> tracer.endWithError(null, new RuntimeException("x")));

        AiGatewayTracer.Span span = tracer.startSpan("s");
        Assertions.assertDoesNotThrow(() -> tracer.tag(span, "k", null));
    }

    @Test
    void shouldRecordTagsOnSpan() {
        properties.getObservability().setTracingEnabled(true);
        AiGatewayTracer tracer = new AiGatewayTracer(properties);

        AiGatewayTracer.Span span = tracer.startSpan("chat");
        tracer.tag(span, "provider", "openai");
        tracer.tag(span, "model", "gpt-4o");

        // tag 只为排障留痕，读回来确认没有丢
        Assertions.assertEquals("openai", span.tags().get("provider"));
        Assertions.assertEquals("gpt-4o", span.tags().get("model"));
    }

    @Test
    void shouldMarkErrorAndEnd() {
        properties.getObservability().setTracingEnabled(true);
        AiGatewayTracer tracer = new AiGatewayTracer(properties);
        RuntimeException boom = new RuntimeException("timeout");

        AiGatewayTracer.Span span = tracer.startSpan("chat");
        tracer.endWithError(span, boom);

        Assertions.assertTrue(span.isEnded());
        Assertions.assertSame(boom, span.error());
    }

    @Test
    void shouldEndNormally() {
        properties.getObservability().setTracingEnabled(true);
        AiGatewayTracer tracer = new AiGatewayTracer(properties);

        AiGatewayTracer.Span span = tracer.startSpan("chat");
        tracer.end(span);

        Assertions.assertTrue(span.isEnded());
        Assertions.assertNull(span.error());
    }
}
