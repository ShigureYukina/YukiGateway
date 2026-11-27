package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.observability.BillingExportService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

@RestController
@RequiredArgsConstructor
@RequestMapping("/v1/billing")
@Tag(name = "账单导出", description = "AI 调用账单与成本导出")
public class AiBillingController {

    private final BillingExportService billingExportService;

    /**
     * 按租户与日期范围导出账单 CSV。
     * <p>
     * tenantId 必填：调用记录键是全局共享的，缺失时若默认导出全部，会让任意持有 viewer
     * 令牌的人拿到全平台明细（审计 A14）。阻塞的 Redis 读必须切到 boundedElastic，
     * 不能占用 WebFlux 事件循环。
     */
    @Operation(summary = "导出账单 CSV", description = "按租户与日期范围导出调用账单")
    @GetMapping("/export")
    public Mono<ResponseEntity<String>> export(@RequestParam("startDate") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
                                               @RequestParam("endDate") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
                                               @RequestParam("tenantId") String tenantId) {
        return Mono.fromCallable(() -> billingExportService.exportCsv(startDate, endDate, tenantId))
                .subscribeOn(Schedulers.boundedElastic())
                .map(csv -> ResponseEntity.ok()
                        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=ai-billing.csv")
                        .contentType(MediaType.TEXT_PLAIN)
                        .body(csv));
    }
}
