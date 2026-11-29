package com.nageoffer.shortlink.aigateway.config;

import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * 管理面参数校验工具测试——补齐 A16「写端点零校验」的第一步。
 * <p>
 * 锁定必填文本与布尔类型校验：空值、空白、错误类型必须在入口被拒，
 * 不能让脏参数透传到 service 与数据库。
 */
class RequestParamsTest {

    @Test
    void shouldRequireTextPassForValidValue() {
        Assertions.assertEquals("tenant-a", RequestParams.requireText(Map.of("tenantId", " tenant-a "), "tenantId"));
    }

    @Test
    void shouldRejectMissingBlankAndNullText() {
        Assertions.assertEquals(AiGatewayErrorCode.BAD_REQUEST,
                Assertions.assertThrows(AiGatewayClientException.class,
                        () -> RequestParams.requireText(Map.of(), "tenantId")).getErrorCode());
        Assertions.assertThrows(AiGatewayClientException.class,
                () -> RequestParams.requireText(Map.of("tenantId", "   "), "tenantId"));
        Assertions.assertThrows(AiGatewayClientException.class,
                () -> RequestParams.requireText(null, "tenantId"));
    }

    @Test
    void shouldAcceptBooleanAndBooleanString() {
        Assertions.assertTrue(RequestParams.requireBoolean(Map.of("enabled", true), "enabled"));
        Assertions.assertFalse(RequestParams.requireBoolean(Map.of("enabled", "false"), "enabled"));
    }

    @Test
    void shouldTrimOptionalNonBlankString() {
        // 控制台粘贴 " claude " 必须落成 "claude"：provider 名要与枚举和 baseUrl 的键对齐
        Assertions.assertEquals("claude",
                RequestParams.optionalNonBlankString(Map.of("abProvider", " claude "), "abProvider"));
        Assertions.assertNull(RequestParams.optionalNonBlankString(Map.of("abProvider", "   "), "abProvider"));
        Assertions.assertNull(RequestParams.optionalNonBlankString(Map.of(), "abProvider"));
    }

    @Test
    void shouldRejectWrongBooleanType() {
        Assertions.assertEquals(AiGatewayErrorCode.BAD_REQUEST,
                Assertions.assertThrows(AiGatewayClientException.class,
                        () -> RequestParams.requireBoolean(Map.of("enabled", "yes"), "enabled")).getErrorCode());
    }
}
