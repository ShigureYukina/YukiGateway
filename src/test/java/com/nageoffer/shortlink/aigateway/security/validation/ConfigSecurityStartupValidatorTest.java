package com.nageoffer.shortlink.aigateway.security.validation;

import org.junit.jupiter.api.Assertions;
import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * 启动期数据面鉴权校验测试——补齐「默认租户鉴权旁路」缺口。
 * <p>
 * 生产上 {@code tenant.enabled=false} 会让 {@code ApiKeyAuthService} 直接返回全局租户上下文，
 * 任何调用方都无需 API Key。这条测试锁定代码已有的防线：prod profile 下必须拒绝启动，
 * 非 prod 只告警。属性门面默认 base-url 为空，因此唯一会触发的分支就是数据面裸奔校验。
 */
class ConfigSecurityStartupValidatorTest {

    @Test
    void shouldRejectWhenDataPlaneAuthDisabledInProd() {
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.getTenant().setEnabled(false);
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");

        ConfigSecurityStartupValidator validator = new ConfigSecurityStartupValidator(properties, environment);

        IllegalStateException ex = Assertions.assertThrows(IllegalStateException.class, validator::validate);
        Assertions.assertTrue(ex.getMessage().contains("prod 环境不允许数据面裸奔"));
    }

    @Test
    void shouldAllowDataPlaneAuthDisabledOutsideProd() {
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.getTenant().setEnabled(false);
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("local");

        ConfigSecurityStartupValidator validator = new ConfigSecurityStartupValidator(properties, environment);

        Assertions.assertDoesNotThrow(validator::validate,
                "本地调试默认允许数据面裸奔，仅告警不拒绝启动");
    }

    @Test
    void shouldNotWarnWhenDataPlaneAuthEnabled() {
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.getTenant().setEnabled(true);
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");

        ConfigSecurityStartupValidator validator = new ConfigSecurityStartupValidator(properties, environment);

        Assertions.assertDoesNotThrow(validator::validate,
                "prod 且开启租户鉴权时，不应触发数据面裸奔校验");
    }
}