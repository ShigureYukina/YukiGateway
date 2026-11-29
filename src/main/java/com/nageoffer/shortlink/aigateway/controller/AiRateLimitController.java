package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.config.RequestParams;
import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.governance.RedisTokenQuotaService;
import com.nageoffer.shortlink.aigateway.runtime.RuntimeConfigDomain;
import com.nageoffer.shortlink.aigateway.runtime.RuntimeConfigPublisher;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/v1/rate-limit")
@Tag(name = "限流配额", description = "Token 级限流与配额运行时管理")
public class AiRateLimitController {

    private final AiGatewayProperties properties;

    private final RedisTokenQuotaService redisTokenQuotaService;

    private final RuntimeConfigPublisher runtimeConfigPublisher;

    @Autowired
    public AiRateLimitController(AiGatewayProperties properties,
                                 RedisTokenQuotaService redisTokenQuotaService,
                                 RuntimeConfigPublisher runtimeConfigPublisher) {
        this.properties = properties;
        this.redisTokenQuotaService = redisTokenQuotaService;
        this.runtimeConfigPublisher = runtimeConfigPublisher;
    }

    @Operation(summary = "查询限流配置", description = "返回 enabled/quota/keyDimensions 等运行时配置")
    @GetMapping("/config")
    public Map<String, Object> config() {
        return Map.of(
                "enabled", properties.getRateLimit().isEnabled(),
                "defaultTokenQuotaPerMinute", properties.getRateLimit().getDefaultTokenQuotaPerMinute(),
                "defaultTokenQuotaPerDay", properties.getRateLimit().getDefaultTokenQuotaPerDay(),
                "minTokenReserve", properties.getRateLimit().getMinTokenReserve(),
                "keyDimensions", properties.getRateLimit().getKeyDimensions()
        );
    }

    @Operation(summary = "更新限流配置",
            description = "运行时更新 enabled/default quotas/min reserve/keyDimensions；响应里的 persisted=false 表示仅本实例生效")
    @PostMapping("/config")
    public Mono<Map<String, Object>> update(@RequestBody Map<String, Object> requestParam) {
        Boolean enabled = RequestParams.optionalBoolean(requestParam, "enabled");
        if (enabled != null) {
            properties.getRateLimit().setEnabled(enabled);
        }

        Long minuteQuota = RequestParams.optionalPositiveLong(requestParam, "defaultTokenQuotaPerMinute");
        if (minuteQuota != null) {
            properties.getRateLimit().setDefaultTokenQuotaPerMinute(minuteQuota);
        }

        Long dayQuota = RequestParams.optionalPositiveLong(requestParam, "defaultTokenQuotaPerDay");
        if (dayQuota != null) {
            properties.getRateLimit().setDefaultTokenQuotaPerDay(dayQuota);
        }

        Long minTokenReserve = RequestParams.optionalPositiveLong(requestParam, "minTokenReserve");
        if (minTokenReserve != null) {
            properties.getRateLimit().setMinTokenReserve(minTokenReserve);
        }

        List<String> keyDimensions = RequestParams.optionalStringList(requestParam, "keyDimensions");
        if (keyDimensions != null && !keyDimensions.isEmpty()) {
            properties.getRateLimit().setKeyDimensions(keyDimensions);
        }

        return runtimeConfigPublisher.save(RuntimeConfigDomain.RATE_LIMIT, config());
    }

    @Operation(summary = "查询当前配额用量", description = "按当前请求头维度计算 quotaKey 并返回 minute/day 用量")
    @GetMapping("/usage")
    public Mono<Map<String, Object>> usage(@RequestParam("provider") String provider,
                                           @RequestParam("model") String model,
                                           ServerWebExchange exchange) {

        // 这些头不再参与配额身份（服务端身份取 keyId/appId/远端地址），仅作排查预览展示
        HttpHeaders headers = exchange.getRequest().getHeaders();
        Map<String, Object> headerPreview = new LinkedHashMap<>();
        headerPreview.put("userId", headers.getFirst("userId"));
        headerPreview.put("xForwardedFor", headers.getFirst("X-Forwarded-For"));
        headerPreview.put("xRealIp", headers.getFirst("X-Real-IP"));
        headerPreview.put("xConsumer", headers.getFirst("X-Consumer"));
        return redisTokenQuotaService.currentUsage(exchange.getRequest(), provider, model)
                .map(usage -> {
                    Map<String, Object> response = new LinkedHashMap<>(usage);
                    response.put("headerPreview", headerPreview);
                    return response;
                });
    }

}
