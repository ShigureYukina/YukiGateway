package com.nageoffer.shortlink.aigateway.config;

import com.nageoffer.shortlink.aigateway.controller.AiSafetySandboxController;
import com.nageoffer.shortlink.aigateway.controller.AiSyncController;
import com.nageoffer.shortlink.aigateway.sync.ModelCatalogSyncService;
import com.nageoffer.shortlink.aigateway.sync.ModelPriceSyncService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * 端点级开关是否真的让端点消失。
 * <p>
 * <b>为什么不能只测配置绑定</b>：{@code NonCoreFeatureSwitchContractTest} 只验「值能绑上」，
 * 但关掉之后端点是否真的不注册，是另一件事。{@code @ConditionalOnProperty} 写在
 * {@code @RequestMapping} 处理方法上<b>不生效</b>——它是 Bean 级条件，处理器方法不经过条件求值。
 * 本项目在 {@code AiSyncController} 上踩过这个坑：三个 POST 挂了注解，测试里照样能通。
 * <p>
 * <b>为什么不用 {@code @SpringBootTest}</b>：那就得起完整 Web 容器，开关三种组合要三套上下文。
 * 这里直接把控制器类当成配置类注册进 {@code ApplicationContextRunner}，
 * 条件照样会被 {@code ConditionEvaluator} 求值，毫秒级出结果。
 * <p>
 * 通道组与运行时配置两个控制器已随控制面精简删除（见 {@code docs/NOW.md}），
 * 对应的开关断言一并移除；{@code sync.manual-trigger-enabled} 不再是「端点是否注册」的开关，
 * 但仍保留在 {@code NonCoreFeatureSwitchContractTest} 的绑定断言里。
 */
class NonCoreEndpointSwitchTest {

    private static final String SANDBOX_SWITCH = "short-link.ai-gateway.safety.sandbox-enabled";

    /**
     * 只做属性绑定，不启动任何组件。
     */
    @Configuration
    @EnableConfigurationProperties(AiGatewayProperties.class)
    static class PropertiesOnly {
    }

    private ApplicationContextRunner runnerFor(Class<?> controller) {
        return new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnly.class, controller)
                // 控制器构造依赖，全部打桩，本类只关心「这个 Bean 在不在」
                .withBean(ModelPriceSyncService.class, () -> Mockito.mock(ModelPriceSyncService.class))
                .withBean(ModelCatalogSyncService.class, () -> Mockito.mock(ModelCatalogSyncService.class));
    }

    /**
     * 只读的 {@code /v1/sync/status} 必须<b>始终</b>注册。
     * <p>
     * 它不出网、不写状态，是关掉写入口之后运维唯一能看「同步是否启用 / 上次失败原因」的地方。
     * 一起关掉等于排障没有入口。
     */
    @Test
    void syncStatusEndpointStaysRegardlessOfTriggerSwitch() {
        runnerFor(AiSyncController.class).run(context ->
                Assertions.assertEquals(1, context.getBeanNamesForType(AiSyncController.class).length,
                        "/v1/sync/status 是只读观测，必须无条件注册"));
        runnerFor(AiSyncController.class)
                .withPropertyValues("short-link.ai-gateway.sync.manual-trigger-enabled=false")
                .run(context -> Assertions.assertEquals(1,
                        context.getBeanNamesForType(AiSyncController.class).length));
    }

    @Test
    void safetySandboxIsAbsentByDefault() {
        runnerFor(AiSafetySandboxController.class).run(context ->
                Assertions.assertEquals(0, context.getBeanNamesForType(AiSafetySandboxController.class).length,
                        "沙箱会把生效中的规则集原样返回，默认必须不注册"));
    }

    @Test
    void safetySandboxAppearsWhenSwitchOn() {
        runnerFor(AiSafetySandboxController.class)
                .withPropertyValues(SANDBOX_SWITCH + "=true")
                .run(context -> Assertions.assertEquals(1,
                        context.getBeanNamesForType(AiSafetySandboxController.class).length));
    }

    /**
     * 沙箱开关与安全过滤总开关相互独立。
     * <p>
     * 安全过滤开着是常态；沙箱是「调规则时临时开、调完关」的调试工具。
     * 若两者耦合，线上要么为了用沙箱而把规则全暴露，要么为了藏沙箱而关掉防护。
     */
    @Test
    void sandboxSwitchIsIndependentOfSafetyEnabled() {
        runnerFor(AiSafetySandboxController.class)
                .withPropertyValues("short-link.ai-gateway.safety.enabled=true")
                .run(context -> Assertions.assertEquals(0,
                        context.getBeanNamesForType(AiSafetySandboxController.class).length,
                        "安全过滤开着不代表沙箱要开"));
    }
}
