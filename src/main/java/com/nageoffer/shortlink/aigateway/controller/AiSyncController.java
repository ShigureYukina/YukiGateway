package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.sync.ModelCatalogSyncService;
import com.nageoffer.shortlink.aigateway.sync.ModelPriceSyncService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 上游元数据同步的<b>只读观测</b>。
 * <p>
 * 这里刻意只留 {@code /status}：它不出网、不写状态，关掉写入口之后运维仍然要能看见
 * 「同步是否启用 / 上次失败原因」，否则排障没有入口。
 * <p>
 * 三个会主动出网的 {@code POST} 在 {@link AiSyncTriggerController}，由独立开关控制。
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/v1/sync")
@Tag(name = "元数据同步", description = "模型清单与价格的自动同步状态与手动触发")
public class AiSyncController {

    private final ModelPriceSyncService modelPriceSyncService;

    private final ModelCatalogSyncService modelCatalogSyncService;

    @Operation(summary = "同步状态", description = "返回价格同步与模型发现的开关、上次成功时间与失败原因")
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("price", modelPriceSyncService.status());
        result.put("model", modelCatalogSyncService.status());
        return result;
    }
}
