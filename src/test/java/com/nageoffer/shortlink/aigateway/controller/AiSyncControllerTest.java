package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.sync.ModelCatalogSyncService;
import com.nageoffer.shortlink.aigateway.sync.ModelPriceSyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code GET /v1/sync/status} 的响应契约。
 * <p>
 * 这个端点是关掉写入口之后运维唯一能看「同步是否启用 / 上次失败原因」的地方，
 * 字段名被控制台与文档引用，改了就断。这里把两个来源各自透传的字段名锁住。
 */
class AiSyncControllerTest {

    private ModelPriceSyncService priceSyncService;
    private ModelCatalogSyncService catalogSyncService;
    private WebTestClient webTestClient;

    @BeforeEach
    void setUp() {
        priceSyncService = Mockito.mock(ModelPriceSyncService.class);
        catalogSyncService = Mockito.mock(ModelCatalogSyncService.class);
        Map<String, Object> priceStatus = new LinkedHashMap<>();
        priceStatus.put("enabled", true);
        priceStatus.put("lastSuccessAt", "2026-12-03T21:00:00");
        Map<String, Object> modelStatus = new LinkedHashMap<>();
        modelStatus.put("enabled", false);
        modelStatus.put("lastFailureReason", "上游 429");
        Mockito.when(priceSyncService.status()).thenReturn(priceStatus);
        Mockito.when(catalogSyncService.status()).thenReturn(modelStatus);
        webTestClient = GatewayTestClientSupport
                .bindWithGatewayAdvice(new AiSyncController(priceSyncService, catalogSyncService))
                .build();
    }

    @Test
    void shouldNestPriceAndModelStatus() {
        webTestClient.get()
                .uri("/v1/sync/status")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.price.enabled").isEqualTo(true)
                .jsonPath("$.price.lastSuccessAt").isEqualTo("2026-12-03T21:00:00")
                .jsonPath("$.model.enabled").isEqualTo(false)
                .jsonPath("$.model.lastFailureReason").isEqualTo("上游 429");
    }

    @Test
    void shouldDelegateToBothServicesOnce() {
        webTestClient.get().uri("/v1/sync/status").exchange().expectStatus().isOk();

        Mockito.verify(priceSyncService).status();
        Mockito.verify(catalogSyncService).status();
    }

    /**
     * 同步服务没启动时状态可能为空 Map，端点仍须返回 200 + 两个空对象，
     * 而不是 500 或丢掉 key——控制台按 key 取值。
     */
    @Test
    void shouldStillReturnBothKeysWhenServicesReportEmpty() {
        Mockito.when(priceSyncService.status()).thenReturn(Map.of());
        Mockito.when(catalogSyncService.status()).thenReturn(Map.of());

        webTestClient.get()
                .uri("/v1/sync/status")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.price").isMap()
                .jsonPath("$.model").isMap();
    }
}
