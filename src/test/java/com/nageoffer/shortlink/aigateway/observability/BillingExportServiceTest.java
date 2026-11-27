package com.nageoffer.shortlink.aigateway.observability;

import com.alibaba.fastjson2.JSON;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

/**
 * 账单导出测试——补齐 A14「跨租户全量导出」缺口。
 * <p>
 * 锁定三件事：按 tenantId 过滤（viewer 不能拿全平台明细）、必填校验、区间与条数上限。
 * 这些断言在修复前会失败，正是缺口要锁定的正确行为。
 */
class BillingExportServiceTest {

    private StringRedisTemplate redisTemplate;
    private ListOperations<String, String> listOperations;
    private BillingExportService service;

    private static final LocalDate DAY = LocalDate.of(2026, 11, 20);
    private static final long DAY_MILLIS = DAY.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() + 1000L;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = Mockito.mock(StringRedisTemplate.class);
        listOperations = Mockito.mock(ListOperations.class);
        Mockito.when(redisTemplate.opsForList()).thenReturn(listOperations);
        service = new BillingExportService(redisTemplate);
    }

    @Test
    void shouldExportOnlyRequestedTenant() {
        String tenantA = record("req-a", "tenant-a", DAY_MILLIS);
        String tenantB = record("req-b", "tenant-b", DAY_MILLIS);
        stubRows(tenantA, tenantB);

        String csv = service.exportCsv(DAY, DAY, "tenant-a");

        Assertions.assertTrue(csv.contains("req-a"), "本租户记录应导出");
        Assertions.assertFalse(csv.contains("req-b"), "不得导出其他租户的记录");
        Assertions.assertTrue(csv.startsWith("requestId,tenantId,"));
    }

    @Test
    void shouldRejectBlankTenantId() {
        Assertions.assertThrows(AiGatewayClientException.class,
                () -> service.exportCsv(DAY, DAY, ""));
        Assertions.assertThrows(AiGatewayClientException.class,
                () -> service.exportCsv(DAY, DAY, null));
    }

    @Test
    void shouldRejectEndDateBeforeStartDate() {
        Assertions.assertThrows(AiGatewayClientException.class,
                () -> service.exportCsv(DAY, DAY.minusDays(1), "tenant-a"));
    }

    @Test
    void shouldRejectRangeLongerThanMaxDays() {
        Assertions.assertThrows(AiGatewayClientException.class,
                () -> service.exportCsv(DAY, DAY.plusDays(BillingExportService.MAX_EXPORT_DAYS), "tenant-a"));
    }

    @Test
    void shouldCapRangeReadToBoundedNumberOfRows() {
        stubRows(record("req-a", "tenant-a", DAY_MILLIS));

        service.exportCsv(DAY, DAY, "tenant-a");

        // 关键回归：必须是 range(key, 0, MAX-1)，不能是 range(key, 0, -1)
        Mockito.verify(listOperations).range(Mockito.anyString(),
                Mockito.eq(0L), Mockito.eq((long) BillingExportService.MAX_EXPORT_ROWS - 1));
    }

    @Test
    void shouldIgnoreMalformedAndNullRows() {
        stubRows(null, "{invalid json}", record("req-ok", "tenant-a", DAY_MILLIS));

        String csv = service.exportCsv(DAY, DAY, "tenant-a");

        Assertions.assertTrue(csv.contains("req-ok"));
        // 表头 + 1 条记录 = 2 行，坏行与 null 都被跳过
        Assertions.assertEquals(2, csv.strip().split("\n").length);
    }

    private String record(String requestId, String tenantId, long timestamp) {
        return JSON.toJSONString(AiCallRecord.builder()
                .requestId(requestId)
                .tenantId(tenantId)
                .provider("openai")
                .model("gpt-4o-mini")
                .timestamp(timestamp)
                .build());
    }

    private void stubRows(String... rows) {
        Mockito.when(listOperations.range(Mockito.anyString(), Mockito.anyLong(), Mockito.anyLong()))
                .thenReturn(Arrays.asList(rows));
    }
}
