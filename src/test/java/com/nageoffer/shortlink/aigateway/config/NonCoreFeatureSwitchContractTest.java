package com.nageoffer.shortlink.aigateway.config;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * 非核心功能的开关契约。
 * <p>
 * <b>这个类回答一个问题</b>：把「非核心」关掉，核心数据面还能不能跑。
 * 每一项都必须做到「能单独关闭、关闭后不报错、不影响其他项」，否则就不能称之为可隔离。
 * <p>
 * 用 {@link ApplicationContextRunner} 而不是 {@code @SpringBootTest}：后者每个用例都要
 * 起一个完整容器，十几个开关跑下来要好几分钟；前者只装配配置绑定，毫秒级，且能精确控制
 * 每一个 property 的取值。
 */
class NonCoreFeatureSwitchContractTest {

    /**
     * 只做配置绑定，不启动任何组件。
     * <p>
     * 只注册 {@link AiGatewayProperties}：{@code AiGatewayTenantProperties} 是它的嵌套字段，
     * 通过 {@code tenant.*} 前缀绑定，本身没有 {@code @ConfigurationProperties}，不能单独注册。
     */
    @Configuration
    @EnableConfigurationProperties(AiGatewayProperties.class)
    static class PropertiesOnly {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesOnly.class);

    /**
     * 所有非核心功能默认值清单。
     * <p>
     * 判定「非核心」的标准：关掉它，网关仍能收请求、鉴权、路由、回错误码。
     * 所以下面不包含 security（鉴权是核心）与域名路由。
     * <p>
     * 默认值本身是有意选择：凡是会拖慢或干扰核心路径的，默认关。
     */
    @Test
    void everyNonCoreFeatureDefaultsToDisabled() {
        runner.run(context -> {
            AiGatewayProperties p = context.getBean(AiGatewayProperties.class);

            Assertions.assertFalse(p.getRateLimit().isEnabled(), "限流默认关：无 Redis 时不该拖累数据面");
            Assertions.assertFalse(p.getCache().isEnabled(), "响应缓存默认关");
            Assertions.assertFalse(p.getCache().isSemanticCacheEnabled(), "语义缓存默认关：需要向量索引");
            Assertions.assertFalse(p.getSafety().isEnabled(), "安全过滤默认关：正则开销与误杀风险");
            Assertions.assertFalse(p.getRouting().isFallbackEnabled(), "跨供应商回退默认关");
            Assertions.assertFalse(p.getRouting().isAbEnabled(), "A/B 分流默认关");
            Assertions.assertFalse(p.getTenant().getPersistence().isEnabled(), "数据库持久化默认关");
            Assertions.assertFalse(p.getUpstream().getKeyPoolSync().isEnabled(), "跨实例 Key 池同步默认关");
            Assertions.assertFalse(p.getRouting().getGroups().isEnabled(), "通道组在线管理端点默认关");
            Assertions.assertFalse(p.getSync().isManualTriggerEnabled(), "同步手动触发端点默认关");
            Assertions.assertFalse(p.getSafety().isSandboxEnabled(), "安全规则沙箱端点默认关");
        });
    }

    /**
     * 反过来验一遍：每一项独立打开时，配置能正确绑定，不会因为相互依赖而绑不上。
     * <p>
     * 逐个单独打开而不是全开，是为了定位失败项——全开时一个报错分不清是谁的问题。
     */
    @Test
    void eachSwitchBindsIndependently() {
        bindAndCheck("short-link.ai-gateway.rate-limit.enabled", true,
                p -> p.getRateLimit().isEnabled());
        bindAndCheck("short-link.ai-gateway.cache.enabled", true,
                p -> p.getCache().isEnabled());
        bindAndCheck("short-link.ai-gateway.cache.semantic-cache-enabled", true,
                p -> p.getCache().isSemanticCacheEnabled());
        bindAndCheck("short-link.ai-gateway.safety.enabled", true,
                p -> p.getSafety().isEnabled());
        bindAndCheck("short-link.ai-gateway.routing.fallback-enabled", true,
                p -> p.getRouting().isFallbackEnabled());
        bindAndCheck("short-link.ai-gateway.routing.ab-enabled", true,
                p -> p.getRouting().isAbEnabled());
        bindAndCheck("short-link.ai-gateway.tenant.persistence.enabled", true,
                p -> p.getTenant().getPersistence().isEnabled());
        bindAndCheck("short-link.ai-gateway.upstream.key-pool-sync.enabled", true,
                p -> p.getUpstream().getKeyPoolSync().isEnabled());
        bindAndCheck("short-link.ai-gateway.plugin.enabled", false,
                p -> p.getPlugin().isEnabled());
        bindAndCheck("short-link.ai-gateway.probe.enabled", false,
                p -> p.getProbe().isEnabled());
        bindAndCheck("short-link.ai-gateway.sync.price.enabled", false,
                p -> p.getSync().getPrice().isEnabled());
        bindAndCheck("short-link.ai-gateway.sync.model.enabled", false,
                p -> p.getSync().getModel().isEnabled());
        bindAndCheck("short-link.ai-gateway.runtime-config.enabled", false,
                p -> p.getRuntimeConfig().isEnabled());
        bindAndCheck("short-link.ai-gateway.routing.groups.enabled", false,
                p -> p.getRouting().getGroups().isEnabled());
        bindAndCheck("short-link.ai-gateway.sync.manual-trigger-enabled", false,
                p -> p.getSync().isManualTriggerEnabled());
        bindAndCheck("short-link.ai-gateway.safety.sandbox-enabled", false,
                p -> p.getSafety().isSandboxEnabled());
        bindAndCheck("short-link.ai-gateway.sync.scheduled-enabled", false,
                p -> p.getSync().isScheduledEnabled());
    }

    /**
     * 迁移失败放行开关默认必须是 true——SQL 连不上不能把整个网关拖死。
     * <p>
     * 与 {@code FlywayMigrationRunnerTest} 里那两条行为测试配合：这里锁默认值，
     * 那里锁开关的实际效果。
     */
    @Test
    void migrationFailureDefaultsToNonBlocking() {
        runner.run(context -> Assertions.assertTrue(
                context.getBean(AiGatewayProperties.class).getTenant().getPersistence()
                        .isContinueOnMigrationError(),
                "迁移失败默认必须放行启动，否则库不可达时连健康检查都拿不到"));
    }

    private void bindAndCheck(String key, boolean value, java.util.function.Predicate<AiGatewayProperties> reader) {
        runner.withPropertyValues(key + "=" + value).run(context -> {
            if (context.getStartupFailure() != null) {
                Assertions.fail("单独设置 " + key + " 时配置绑定失败: " + context.getStartupFailure().getMessage());
            }
            Assertions.assertEquals(value, reader.test(context.getBean(AiGatewayProperties.class)),
                    key + " 未能正确绑定");
        });
    }
}
