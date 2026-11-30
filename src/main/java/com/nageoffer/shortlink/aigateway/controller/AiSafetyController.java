package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.runtime.RuntimeConfigDomain;
import com.nageoffer.shortlink.aigateway.runtime.RuntimeConfigPublisher;
import com.nageoffer.shortlink.aigateway.runtime.RuntimeConfigSupport;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@RequestMapping("/v1/safety")
@Tag(name = "安全策略", description = "输入/输出安全过滤配置")
public class AiSafetyController {

    private final AiGatewayProperties properties;

    private final RuntimeConfigPublisher runtimeConfigPublisher;

    @Autowired
    public AiSafetyController(AiGatewayProperties properties, RuntimeConfigPublisher runtimeConfigPublisher) {
        this.properties = properties;
        this.runtimeConfigPublisher = runtimeConfigPublisher;
    }

    @Operation(summary = "更新安全配置",
            description = "运行时更新 enabled/outputStrategy/blockedWords 等；响应里的 persisted=false 表示仅本实例生效")
    @PostMapping("/config")
    public Mono<Map<String, Object>> update(@RequestBody Map<String, Object> requestParam) {
        // 与落库快照共用同一套字段解析：此前这里漏了 redactMask 之外的若干字段，
        // 控制台改得进、重启后却随快照一起消失。
        RuntimeConfigSupport.applyRequest(RuntimeConfigDomain.SAFETY, properties, requestParam);
        return runtimeConfigPublisher.save(RuntimeConfigDomain.SAFETY, current());
    }
    @GetMapping("/config")
    public Map<String, Object> current() {
        return Map.of(
                "enabled", properties.getSafety().isEnabled(),
                // 沙箱端点默认不注册，控制台据此决定是否显示「沙箱检测」按钮，
                // 否则按钮点下去只会拿到 404
                "sandboxEnabled", properties.getSafety().isSandboxEnabled(),
                "inputStrategy", properties.getSafety().getInputStrategy(),
                "outputStrategy", properties.getSafety().getOutputStrategy(),
                "blockedWords", properties.getSafety().getBlockedWords(),
                "promptInjectionPatterns", properties.getSafety().getPromptInjectionPatterns(),
                "piiPatterns", properties.getSafety().getPiiPatterns(),
                "redactMask", properties.getSafety().getRedactMask()
        );
    }
}
