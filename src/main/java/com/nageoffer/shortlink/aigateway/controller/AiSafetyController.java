package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.config.RequestParams;
import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.runtime.RuntimeConfigDomain;
import com.nageoffer.shortlink.aigateway.runtime.RuntimeConfigPublisher;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.Set;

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
        Boolean enabled = RequestParams.optionalBoolean(requestParam, "enabled");
        if (enabled != null) {
            properties.getSafety().setEnabled(enabled);
        }
        String inputStrategy = RequestParams.optionalString(requestParam, "inputStrategy");
        if (inputStrategy != null) {
            properties.getSafety().setInputStrategy(inputStrategy);
        }
        String outputStrategy = RequestParams.optionalString(requestParam, "outputStrategy");
        if (outputStrategy != null) {
            properties.getSafety().setOutputStrategy(outputStrategy);
        }
        Set<String> blockedWords = RequestParams.optionalStringSet(requestParam, "blockedWords");
        if (blockedWords != null) {
            properties.getSafety().setBlockedWords(blockedWords);
        }
        List<String> promptInjectionPatterns = RequestParams.optionalStringList(requestParam, "promptInjectionPatterns");
        if (promptInjectionPatterns != null) {
            properties.getSafety().setPromptInjectionPatterns(promptInjectionPatterns);
        }
        List<String> piiPatterns = RequestParams.optionalStringList(requestParam, "piiPatterns");
        if (piiPatterns != null) {
            properties.getSafety().setPiiPatterns(piiPatterns);
        }
        String redactMask = RequestParams.optionalNonBlankString(requestParam, "redactMask");
        if (redactMask != null) {
            properties.getSafety().setRedactMask(redactMask);
        }
        return runtimeConfigPublisher.save(RuntimeConfigDomain.SAFETY, current());
    }

    @Operation(summary = "查询安全配置", description = "获取当前安全策略配置")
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
