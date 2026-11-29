package com.nageoffer.shortlink.aigateway.governance;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.controller.AiSafetyController;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.runtime.RuntimeConfigPublisher;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

class SafetyHotReloadVerificationTest {

    @Test
    void shouldTakeEffectImmediatelyAfterSafetyConfigUpdated() {
        AiGatewayProperties properties = new AiGatewayProperties();
        AiSafetyGuard guard = new AiSafetyGuard(properties);
        // 注入无持久化发布器：本用例只验证"写完内存立即生效"，不涉及落库
        AiSafetyController controller = new AiSafetyController(properties, RuntimeConfigPublisher.noPersistence());

        controller.update(Map.of(
                "enabled", true,
                "outputStrategy", "intercept",
                "blockedWords", List.of("forbidden")
        ));

        Assertions.assertThrows(AiGatewayClientException.class, () -> guard.verifyInput("contains forbidden text"));

        controller.update(Map.of(
                "enabled", true,
                "outputStrategy", "replace",
                "blockedWords", List.of("forbidden")
        ));

        String processed = guard.processOutput("reply with forbidden token");
        Assertions.assertEquals("reply with *** token", processed);
    }
}
