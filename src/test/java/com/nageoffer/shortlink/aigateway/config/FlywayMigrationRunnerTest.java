package com.nageoffer.shortlink.aigateway.config;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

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
}
