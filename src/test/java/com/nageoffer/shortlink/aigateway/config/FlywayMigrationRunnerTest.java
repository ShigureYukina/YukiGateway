package com.nageoffer.shortlink.aigateway.config;

import com.nageoffer.shortlink.aigateway.AiGatewayApplication;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultBootstrapContext;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.mock.env.MockEnvironment;

class FlywayMigrationRunnerTest {

    @Test
    void shouldConvertPooledR2dbcUrlToJdbc() {
        Assertions.assertEquals(
                "jdbc:mysql://127.0.0.1:3306/ai_gateway",
                FlywayMigrationRunner.toJdbcUrl("r2dbc:pool:mysql://127.0.0.1:3306/ai_gateway"));
    }

    @Test
    void shouldConvertPlainR2dbcUrlToJdbc() {
        Assertions.assertEquals(
                "jdbc:mysql://127.0.0.1:3306/ai_gateway",
                FlywayMigrationRunner.toJdbcUrl("r2dbc:mysql://127.0.0.1:3306/ai_gateway"));
    }

    @Test
    void shouldRejectNonMysqlUrl() {
        // 迁移只针对 MySQL：别的库没有需要兼容的历史，与其静默生成一个跑不通的 JDBC 串，不如启动即失败
        IllegalStateException error = Assertions.assertThrows(IllegalStateException.class,
                () -> FlywayMigrationRunner.toJdbcUrl("r2dbc:postgresql://127.0.0.1:5432/gateway"));
        Assertions.assertTrue(error.getMessage().contains("MySQL"));
    }

    @Test
    void shouldRejectMissingUrl() {
        Assertions.assertThrows(IllegalStateException.class,
                () -> FlywayMigrationRunner.toJdbcUrl(null));
        Assertions.assertThrows(IllegalStateException.class,
                () -> FlywayMigrationRunner.toJdbcUrl("  "));
    }

    @Test
    void shouldPreserveQueryParameters() {
        // 连接串上的参数（时区、字符集）必须原样带过去，否则迁移会话与运行时行为不一致
        Assertions.assertEquals(
                "jdbc:mysql://127.0.0.1:3306/ai_gateway?serverTimezone=Asia/Shanghai",
                FlywayMigrationRunner.toJdbcUrl(
                        "r2dbc:pool:mysql://127.0.0.1:3306/ai_gateway?serverTimezone=Asia/Shanghai"));
    }

    /**
     * 默认行为：迁移连不上库时放行启动。
     * <p>
     * 这是「隔离非核心内容、不阻塞核心功能」的核心约定：数据面只依赖 yml 兜底配置，
     * 库不可达不该把整个网关拖死。用一个必然拒绝连接的端口复现真实故障，
     * 断言事件处理不抛异常（抛了就等于启动失败）。
     */
    @Test
    void shouldSwallowMigrationFailureByDefault() {
        MockEnvironment environment = unreachableDatabaseEnvironment();
        FlywayMigrationRunner runner = new FlywayMigrationRunner();

        Assertions.assertDoesNotThrow(() -> runner.onApplicationEvent(eventOf(environment)),
                "默认配置下迁移失败必须放行启动，否则库不可达时连健康检查都拿不到");
    }

    /**
     * 显式要求 fail-fast 时，异常必须抛出去让启动终止。
     * <p>
     * 生产环境可能要这条：「库没迁好就不许上线」。
     */
    @Test
    void shouldPropagateMigrationFailureWhenFailFastRequested() {
        MockEnvironment environment = unreachableDatabaseEnvironment();
        environment.setProperty("short-link.ai-gateway.tenant.persistence.continue-on-migration-error", "false");
        FlywayMigrationRunner runner = new FlywayMigrationRunner();

        Assertions.assertThrows(RuntimeException.class,
                () -> runner.onApplicationEvent(eventOf(environment)),
                "显式要求 fail-fast 时必须抛出，不能静默降级");
    }

    /**
     * 持久化没开时完全不碰数据库——本地纯 Redis 部署不该因为没 MySQL 而起不来。
     */
    @Test
    void shouldSkipMigrationWhenPersistenceDisabled() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("short-link.ai-gateway.tenant.persistence.enabled", "false");
        // 故意给一个连不上的地址：没开持久化就不该读到它
        environment.setProperty("spring.r2dbc.url", "r2dbc:pool:mysql://127.0.0.1:1/never");
        FlywayMigrationRunner runner = new FlywayMigrationRunner();

        Assertions.assertDoesNotThrow(() -> runner.onApplicationEvent(eventOf(environment)));
    }

    /**
     * 指向一个必然拒绝连接的端口，用来稳定复现「库不可达」。
     */
    private MockEnvironment unreachableDatabaseEnvironment() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("short-link.ai-gateway.tenant.persistence.enabled", "true");
        environment.setProperty("spring.r2dbc.url", "r2dbc:pool:mysql://127.0.0.1:1/ai_gateway");
        environment.setProperty("spring.r2dbc.username", "root");
        environment.setProperty("spring.r2dbc.password", "x");
        return environment;
    }

    private ApplicationEnvironmentPreparedEvent eventOf(MockEnvironment environment) {
        return new ApplicationEnvironmentPreparedEvent(
                new DefaultBootstrapContext(), new SpringApplication(AiGatewayApplication.class), new String[0], environment);
    }
}
