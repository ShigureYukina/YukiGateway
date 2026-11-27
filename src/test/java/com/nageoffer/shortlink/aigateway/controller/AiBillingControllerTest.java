package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.observability.BillingExportService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * 账单控制器测试——锁定 tenantId 必填与响应头。
 * <p>
 * 阻断 A14 的第一道门：请求缺 tenantId 时 Spring 直接返回 400，
 * 不会落到 service 的"默认导出全部"路径。
 */
class AiBillingControllerTest {

    private WebTestClient webTestClient;

    @BeforeEach
    void setUp() {
        BillingExportService service = Mockito.mock(BillingExportService.class);
        Mockito.when(service.exportCsv(Mockito.any(), Mockito.any(), Mockito.eq("tenant-a")))
                .thenReturn("requestId,tenantId,provider\nreq-1,tenant-a,openai\n");
        webTestClient = GatewayTestClientSupport.bindWithGatewayAdvice(new AiBillingController(service)).build();
    }

    @Test
    void shouldExportWithTenantId() {
        webTestClient.get()
                .uri(uriBuilder -> uriBuilder.path("/v1/billing/export")
                        .queryParam("startDate", "2026-11-20")
                        .queryParam("endDate", "2026-11-20")
                        .queryParam("tenantId", "tenant-a")
                        .build())
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("Content-Disposition", "attachment; filename=ai-billing.csv")
                .expectBody(String.class)
                .value(csv -> org.junit.jupiter.api.Assertions.assertTrue(csv.contains("req-1")));
    }

    @Test
    void shouldRejectRequestWithoutTenantId() {
        webTestClient.get()
                .uri(uriBuilder -> uriBuilder.path("/v1/billing/export")
                        .queryParam("startDate", "2026-11-20")
                        .queryParam("endDate", "2026-11-20")
                        .build())
                .exchange()
                .expectStatus().isBadRequest()
                .expectHeader().exists("X-Request-Id")
                .expectBody()
                // 缺参数由 Spring 抛 ServerWebInputException，必须被 advice 翻成网关统一错误体。
                // 只断状态码是不够的：不加 advice 时也是 400，但返回的是框架默认的
                // {timestamp, path, error} 形状，控制台解析不了。
                .jsonPath("$.status").isEqualTo(400)
                .jsonPath("$.error.code").isEqualTo("invalid_request")
                .jsonPath("$.error.type").exists();
    }
}
