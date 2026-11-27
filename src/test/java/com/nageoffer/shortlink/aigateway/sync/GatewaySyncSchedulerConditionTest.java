package com.nageoffer.shortlink.aigateway.sync;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 定时同步器的注册条件。
 * <p>
 * <b>这个类回答一个问题</b>：把自动同步关掉之后，那个每 PT60S / PT12H 醒一次的定时器
 * 还在不在。此前它无条件注册——两个开关都关掉，它照样醒来跑空，
 * service 里判开关直接返回。功能上不算错，但一个明确「不出网」的部署不该留空转定时器。
 * <p>
 * 用 {@link ApplicationContextRunner} 而不是完整容器：本类只关心 Bean 在不在，
 * 起一整个 Web 容器纯属浪费，而且每种开关组合都要一套上下文。
 */
class GatewaySyncSchedulerConditionTest {

    /**
     * 只提供两个桩依赖，<b>不</b>在这里手写 {@code @Bean GatewaySyncScheduler}。
     * <p>
     * 用一个 {@code @Bean} 方法手工 new 出来，类级条件根本不会被求值——
     * 条件注解只对「由容器处理的候选 Bean」生效，{@code @Bean} 方法里 new 出来的对象
     * 是既成事实。必须把 {@link GatewaySyncScheduler} <b>类本身</b>交给容器当配置源，
     * {@code ConditionEvaluator} 才会读 {@code @ConditionalOnExpression}。
     */
    @Configuration
    static class StubDependencies {

        @Bean
        ModelPriceSyncService modelPriceSyncService() {
            return Mockito.mock(ModelPriceSyncService.class);
        }

        @Bean
        ModelCatalogSyncService modelCatalogSyncService() {
            return Mockito.mock(ModelCatalogSyncService.class);
        }
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        ConfigurationPropertiesAutoConfiguration.class,
                        PropertyPlaceholderAutoConfiguration.class))
                .withUserConfiguration(StubDependencies.class, GatewaySyncScheduler.class);
    }

    /**
     * 默认：两个子开关都是 true，定时器注册。
     */
    @Test
    void schedulerIsRegisteredByDefault() {
        runner().run(context -> Assertions.assertEquals(1,
                context.getBeansOfType(GatewaySyncScheduler.class).size(),
                "两个自动同步默认开启，定时器就该在"));
    }

    @Test
    void schedulerIsAbsentWhenMasterSwitchOff() {
        runner().withPropertyValues("short-link.ai-gateway.sync.scheduled-enabled=false")
                .run(context -> Assertions.assertEquals(0,
                        context.getBeansOfType(GatewaySyncScheduler.class).size(),
                        "总开关关掉后定时器不该再注册"));
    }

    @Test
    void schedulerIsAbsentWhenBothSubSwitchesOff() {
        runner().withPropertyValues(
                        "short-link.ai-gateway.sync.price.enabled=false",
                        "short-link.ai-gateway.sync.model.enabled=false")
                .run(context -> Assertions.assertEquals(0,
                        context.getBeansOfType(GatewaySyncScheduler.class).size(),
                        "两个子开关都关时没有要跑的活，定时器不该注册"));
    }

    /**
     * 只留一个子开关也必须注册：条件表达式用 or 而不是 and，
     * 否则「只同步价格、不做模型发现」这种常见配置会把定时器一起关掉。
     */
    @Test
    void schedulerStaysWhenOnlyOneSubSwitchRemainsOn() {
        runner().withPropertyValues("short-link.ai-gateway.sync.model.enabled=false")
                .run(context -> Assertions.assertEquals(1,
                        context.getBeansOfType(GatewaySyncScheduler.class).size(),
                        "只关掉模型发现时，价格同步的定时器必须还在"));

        runner().withPropertyValues("short-link.ai-gateway.sync.price.enabled=false")
                .run(context -> Assertions.assertEquals(1,
                        context.getBeansOfType(GatewaySyncScheduler.class).size(),
                        "只关掉价格同步时，模型发现的定时器必须还在"));
    }

    /**
     * 开关默认值必须能绑定，且与条件表达式里的默认值一致。
     * <p>
     * 表达式里写 {@code :true}、字段默认写 {@code false} 是最容易出的错：
     * 配置缺失时条件与实体各判一套，行为取决于谁先读。
     */
    @Test
    void defaultValueMatchesConditionExpression() {
        Assertions.assertTrue(new AiGatewayProperties().getSync().isScheduledEnabled(),
                "字段默认值必须与条件表达式里的 :true 保持一致");
    }
}
