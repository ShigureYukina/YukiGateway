package com.nageoffer.shortlink.aigateway.governance;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Set;

class AiSafetyGuardTest {

    @Test
    void shouldBlockInputWhenHitRule() {
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.getSafety().setEnabled(true);
        properties.getSafety().setBlockedWords(Set.of("forbidden"));
        AiSafetyGuard guard = new AiSafetyGuard(properties);

        Assertions.assertThrows(AiGatewayClientException.class, () -> guard.verifyInput("this is forbidden content"));
    }

    @Test
    void shouldReplaceOutputWhenStrategyIsReplace() {
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.getSafety().setEnabled(true);
        properties.getSafety().setOutputStrategy("replace");
        properties.getSafety().setBlockedWords(Set.of("secret"));
        AiSafetyGuard guard = new AiSafetyGuard(properties);

        String output = guard.processOutput("contains secret message");
        Assertions.assertEquals("contains *** message", output);
    }

    /**
     * A8 回归：非法正则不得让整个安全校验崩溃，也不得吞掉后续合法规则。
     * 修复前两处 catch 完全静默；现在至少 log.warn 留下痕迹。
     */
    @Test
    void shouldKeepValidRulesWorkingWhenOneRegexIsIllegal() {
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.getSafety().setEnabled(true);
        properties.getSafety().setOutputStrategy("redact");
        // 第一条非法，第二条合法手机号规则——后者必须仍然生效
        properties.getSafety().setPiiPatterns(java.util.List.of("[unclosed", "\\b1\\d{10}\\b"));

        AiSafetyGuard guard = new AiSafetyGuard(properties);

        Assertions.assertDoesNotThrow(() -> guard.processOutput("contact 13812345678 now"));
        Assertions.assertEquals("contact *** now", guard.processOutput("contact 13812345678 now"));
    }

    /**
     * 检测边界说明（非缺陷断言）：PII 正则只匹配连续 11 位手机号，
     * 带空格/分隔符的写法当前检测不到。此用例把已知边界固化成文档，避免误以为全覆盖。
     */
    @Test
    void shouldDocumentCurrentPiiDetectionBoundary() {
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.getSafety().setEnabled(true);
        properties.getSafety().setOutputStrategy("redact");
        properties.getSafety().setPiiPatterns(java.util.List.of("\\b1\\d{10}\\b"));
        AiSafetyGuard guard = new AiSafetyGuard(properties);

        Assertions.assertEquals("contact *** now", guard.processOutput("contact 13812345678 now"),
                "连续 11 位应命中");
        String spaced = "contact 138 1234 5678 now";
        Assertions.assertEquals(spaced, guard.processOutput(spaced),
                "带空格写法当前检测不到——这是已知边界，不是期望行为");
    }
}
