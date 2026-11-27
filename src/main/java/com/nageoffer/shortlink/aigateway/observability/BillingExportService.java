package com.nageoffer.shortlink.aigateway.observability;

import com.alibaba.fastjson2.JSON;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
public class BillingExportService {

    /** 单次导出允许的最大天数，防止一次请求把整个历史账单读进内存。 */
    static final int MAX_EXPORT_DAYS = 31;

    /** 单次导出允许返回的最大记录数，防止 range(0,-1) 无界拉取。 */
    static final int MAX_EXPORT_ROWS = 10_000;

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 按租户导出调用账单 CSV。
     * <p>
     * 调用记录键（{@link AiGatewayMetricsKeys#callKey}）是全局共享的，但每条记录自带
     * {@code tenantId}。导出必须显式指定租户并按记录字段过滤——否则 viewer 账号就能
     * 拿到全平台明细（审计 A14）。租户缺失时直接拒绝，不做"默认导出全部"的兜底。
     */
    public String exportCsv(LocalDate startDate, LocalDate endDate, String tenantId) {
        if (!StringUtils.hasText(tenantId)) {
            throw new AiGatewayClientException(AiGatewayErrorCode.BAD_REQUEST, "导出账单必须指定 tenantId");
        }
        if (startDate == null || endDate == null) {
            throw new AiGatewayClientException(AiGatewayErrorCode.BAD_REQUEST, "导出账单必须指定日期范围");
        }
        if (endDate.isBefore(startDate)) {
            throw new AiGatewayClientException(AiGatewayErrorCode.BAD_REQUEST, "结束日期不能早于开始日期");
        }
        long days = java.time.temporal.ChronoUnit.DAYS.between(startDate, endDate) + 1;
        if (days > MAX_EXPORT_DAYS) {
            throw new AiGatewayClientException(AiGatewayErrorCode.BAD_REQUEST,
                    "单次导出最多 " + MAX_EXPORT_DAYS + " 天");
        }

        long startMillis = startDate.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        long endMillis = endDate.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();

        List<AiCallRecord> records = new ArrayList<>();
        LocalDate cursor = startDate;
        while (!cursor.isAfter(endDate) && records.size() < MAX_EXPORT_ROWS) {
            String key = AiGatewayMetricsKeys.callKey(cursor);
            // 只取有界的一段，避免 range(0,-1) 把某一天的全部明细拉进内存
            List<String> rows = stringRedisTemplate.opsForList().range(key, 0, MAX_EXPORT_ROWS - 1);
            if (rows != null) {
                for (String row : rows) {
                    AiCallRecord record;
                    try {
                        record = JSON.parseObject(row, AiCallRecord.class);
                    } catch (RuntimeException ex) {
                        // 单条坏记录不应让整份账单导出失败：跳过并继续，
                        // 否则一处脏数据就让所有租户都拿不到账单。
                        continue;
                    }
                    if (record == null || !tenantId.equals(record.getTenantId())) {
                        continue;
                    }
                    long timestamp = record.getTimestamp() == null ? 0L : record.getTimestamp();
                    if (timestamp >= startMillis && timestamp < endMillis) {
                        records.add(record);
                        if (records.size() >= MAX_EXPORT_ROWS) {
                            break;
                        }
                    }
                }
            }
            cursor = cursor.plusDays(1);
        }

        StringBuilder csv = new StringBuilder();
        csv.append("requestId,tenantId,provider,model,tokenIn,tokenOut,latencyMillis,status,cost,timestamp\n");
        for (AiCallRecord each : records) {
            csv.append(nvl(each.getRequestId())).append(',')
                    .append(nvl(each.getTenantId())).append(',')
                    .append(nvl(each.getProvider())).append(',')
                    .append(nvl(each.getModel())).append(',')
                    .append(nvl(each.getTokenIn())).append(',')
                    .append(nvl(each.getTokenOut())).append(',')
                    .append(nvl(each.getLatencyMillis())).append(',')
                    .append(nvl(each.getStatus())).append(',')
                    .append(nvl(each.getCost())).append(',')
                    .append(nvl(each.getTimestamp()))
                    .append('\n');
        }
        return csv.toString();
    }

    private Object nvl(Object value) {
        return value == null ? "" : value;
    }
}
