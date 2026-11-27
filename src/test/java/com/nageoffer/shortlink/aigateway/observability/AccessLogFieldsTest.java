package com.nageoffer.shortlink.aigateway.observability;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 访问日志字段的组装规则。
 * <p>
 * 这里不测「日志有没有真的打出去」—— 那需要抓 appender，测起来脆且价值低。
 * 测的是两件容易被改坏的事：
 * <ol>
 *   <li>空字段不该出现在输出里（否则每条日志都带一堆 {@code "tenantId":null}）；</li>
 *   <li>结构化参数的类型正确 —— 必须是 logstash 的 {@code kv}，而不是一个普通 Map。
 *       写成普通 Map 的话 encoder 会把它当字符串塞进 message，外采侧就按字段过滤不了了。</li>
 * </ol>
 */
class AccessLogFieldsTest {

    @Test
    void shouldDropBlankFieldsInsteadOfEmittingNulls() {
        AccessLogFields fields = AccessLogFields.builder()
                .tenantId("demo-tenant")
                .appId(null)
                .keyId("")
                .requestedModel("gpt-4o-mini-compatible")
                .build();

        Object argument = fields.asStructuredArgument();

        // kv 的 toString 形如 "access={tenantId=demo-tenant, requestedModel=...}"
        String rendered = String.valueOf(argument);
        Assertions.assertTrue(rendered.contains("demo-tenant"), "租户应出现在结构里：" + rendered);
        Assertions.assertTrue(rendered.contains("gpt-4o-mini-compatible"), "模型应出现在结构里：" + rendered);
        Assertions.assertFalse(rendered.contains("null"), "空字段不该渲染成 null：" + rendered);
        Assertions.assertFalse(rendered.contains("keyId"), "空字符串字段应被整个丢掉：" + rendered);
    }

    @Test
    void shouldUseStructuredArgumentNotPlainString() {
        AccessLogFields fields = AccessLogFields.builder().tenantId("t1").build();

        Object argument = fields.asStructuredArgument();

        Assertions.assertInstanceOf(net.logstash.logback.argument.StructuredArgument.class, argument,
                "必须是 StructuredArgument，否则 encoder 会把它当普通字符串塞进 message");
    }

    @Test
    void shouldRenderEmptyObjectWhenNoFieldsAvailable() {
        AccessLogFields fields = AccessLogFields.builder().build();

        String rendered = String.valueOf(fields.asStructuredArgument());

        Assertions.assertTrue(rendered.contains("access={}"),
                "全部为空时应是空对象，而不是带一堆 null 的对象：" + rendered);
    }
}
