package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.sync.ModelCatalogSyncService;
import com.nageoffer.shortlink.aigateway.sync.ModelPriceSyncService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 元数据同步的<b>手动触发</b>入口：三个 {@code POST}，全部会主动出网。
 * <p>
 * 受 {@code short-link.ai-gateway.sync.manual-trigger-enabled} 控制，默认关闭。
 * 价格同步打 models.dev，模型发现打各上游渠道——暴露一个能对外发请求的端点，
 * 等于给匿名者一个出网跳板。定时同步（{@code sync.price.enabled} /
 * {@code sync.model.enabled}）不受这个开关影响，照旧跑。
 * <p>
 * 只读的 {@code /v1/sync/status} 留在 {@link AiSyncController}，始终可用。
 * <p>
 * <b>为什么单独一个类</b>：{@code @ConditionalOnProperty} 是 Bean 级条件，写在
 * {@code @RequestMapping} 处理方法上不生效；要给同一路径前缀下的部分端点加开关，
 * 只能拆成两个 Bean。
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/v1/sync")
@ConditionalOnProperty(prefix = "short-link.ai-gateway.sync", name = "manual-trigger-enabled",
        havingValue = "true")
@Tag(name = "元数据同步", description = "模型清单与价格的自动同步状态与手动触发")
public class AiSyncTriggerController {

    private final ModelPriceSyncService modelPriceSyncService;

    private final ModelCatalogSyncService modelCatalogSyncService;

    @Operation(summary = "手动同步价格", description = "立即从 models.dev 拉取一次价格")
    @PostMapping("/prices")
    public Mono<Map<String, Object>> syncPrices() {
        return modelPriceSyncService.syncNow();
    }

    @Operation(summary = "手动发现模型", description = "立即向各渠道拉取一次模型清单")
    @PostMapping("/models")
    public Mono<Map<String, Object>> syncModels() {
        return modelCatalogSyncService.syncNow();
    }

    @Operation(summary = "手动同步全部", description = "依次执行价格同步与模型发现")
    @PostMapping("/all")
    public Mono<Map<String, Object>> syncAll() {
        return modelPriceSyncService.syncNow()
                .flatMap(priceStatus -> modelCatalogSyncService.syncNow().map(modelStatus -> {
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("price", priceStatus);
                    result.put("model", modelStatus);
                    return result;
                }));
    }
}
