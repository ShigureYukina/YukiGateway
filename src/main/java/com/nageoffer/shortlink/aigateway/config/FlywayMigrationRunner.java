package com.nageoffer.shortlink.aigateway.config;

import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;

/**
 * 数据库迁移：在任何 Bean 创建之前把 {@code db/migration} 下的脚本跑到最新。
 * <p>
 * <b>为什么挂在事件上，而不是做成普通的 Bean</b>：本项目里已有在 {@code @PostConstruct}
 * 里同步查库的组件（如 {@code TenantConfigQueryService.refreshFromDatabase()}，
 * 它调 {@code Mono.block()}）。这类组件只要排在前面，就会在表还没建出来的时候开始查询，
 * 空库上直接永久等待——启动卡死，迁移永远轮不到。当场实测就是这个现象：
 * 主线程停在 {@code Mono.block()} 上，Flyway 一行日志都没有。
 * <p>
 * 用 {@link ApplicationEnvironmentPreparedEvent} 的理由：这个事件的时机在配置加载完成之后、
 * 容器刷新之前，此时连接参数已经可读，而所有 Bean 都还没创建。
 * Bean 级的 {@code @Bean(initMethod)} 或 {@code @DependsOn} 都做不到这一点——
 * 它们只能约束彼此之间的顺序，管不住别人家的 {@code @PostConstruct}。
 * <p>
 * <b>为什么手写这个而不是用 Spring Boot 自带的 Flyway 自动配置</b>：本项目的数据访问全走 R2DBC，
 * 容器里没有 {@code DataSource}，自动配置不会生效（它要求有 DataSource）。
 * 为了迁移引入 spring-boot-starter-jdbc 会带进一整套用不上的 JDBC 事务体系；
 * {@link Flyway#configure()} 的 {@code dataSource(url, user, password)} 重载能自建连接，
 * 几行代码就够。
 * <p>
 * <b>为什么给老库开 baselineOnMigrate</b>：本项目上线时没有 Flyway 版本表，
 * 存量库都是手工跑 {@code sql/} 下脚本建起来的。若直接让 Flyway 从 V1 跑起，
 * V1 里的 {@code CREATE TABLE IF NOT EXISTS} 会对已有表静默跳过，
 * 迁移显示成功、schema 却停在旧版本——这比直接报错更危险。
 * 开 baselineOnMigrate 后，非空且无版本表的库被标记为「V1 已完成」，从 V2 接着跑；
 * 空库仍从 V1 建起。两种情况都对。
 * <p>
 * 只在启用 DB 持久化时生效：默认的纯 Redis 部署不该因为连不上 MySQL 而起不来。
 */
public class FlywayMigrationRunner implements ApplicationListener<ApplicationEnvironmentPreparedEvent> {

    private static final Logger log = LoggerFactory.getLogger(FlywayMigrationRunner.class);

    private static final String PERSISTENCE_ENABLED = "short-link.ai-gateway.tenant.persistence.enabled";

    /**
     * 迁移失败时是否放行启动。默认放行——见
     * {@link AiGatewayTenantProperties.Persistence#isContinueOnMigrationError()}。
     */
    private static final String CONTINUE_ON_ERROR =
            "short-link.ai-gateway.tenant.persistence.continue-on-migration-error";

    @Override
    public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        Environment environment = event.getEnvironment();
        if (!Boolean.parseBoolean(environment.getProperty(PERSISTENCE_ENABLED, "false"))) {
            return;
        }
        String r2dbcUrl = environment.getProperty("spring.r2dbc.url");
        String username = environment.getProperty("spring.r2dbc.username", "root");
        String password = environment.getProperty("spring.r2dbc.password", "");
        String jdbcUrl = toJdbcUrl(r2dbcUrl);
        boolean continueOnError = Boolean.parseBoolean(environment.getProperty(CONTINUE_ON_ERROR, "true"));
        log.info("flyway migrating schema: {}", jdbcUrl);
        try {
            Flyway.configure()
                    .dataSource(jdbcUrl, username, password)
                    // 空库正常从 V1 建起；非空且无版本表的老库标记为「已在 V1」，从 V2 接着跑。
                    // 版本号写成字符串 "1" —— 写成数字会被当成 "1.0"，与 V1 对不上。
                    .baselineOnMigrate(true)
                    .baselineVersion("1")
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();
        } catch (RuntimeException ex) {
            if (!continueOnError) {
                throw ex;
            }
            // 放行启动：数据面核心只依赖 yml 兜底配置，库连不上不该把整个网关拖死。
            // 后续快照加载会走 TenantConfigQueryService 的 onErrorResume 分支，
            // 打 warn、清空快照、按 yml 服务，且该路径已有测试覆盖。
            // 这里必须把原因打全：静默降级会让「配置没生效」变成一个查不到的谜。
            log.error("flyway migration failed, starting anyway with yml fallback configuration. "
                    + "Tenant config from database will be unavailable until the next successful startup. "
                    + "Set {}=false to fail fast instead. Cause: {}",
                    CONTINUE_ON_ERROR, ex.toString());
            log.debug("flyway migration failure detail", ex);
        }
    }

    /**
     * {@code r2dbc:pool:mysql://host:port/db} → {@code jdbc:mysql://host:port/db}。
     * <p>
     * 只做这一个方向、这一种驱动：迁移只针对 MySQL，其他数据库没有需要兼容的历史。
     * 前缀不认识就直接抛出，让问题在启动时暴露，而不是等 Flyway 报一个更绕的错。
     */
    static String toJdbcUrl(String r2dbcUrl) {
        if (r2dbcUrl == null || r2dbcUrl.isBlank()) {
            throw new IllegalStateException("spring.r2dbc.url is required when tenant.persistence.enabled=true");
        }
        String stripped = r2dbcUrl
                .replaceFirst("^r2dbc:pool:", "")
                .replaceFirst("^r2dbc:", "");
        if (!stripped.startsWith("mysql://")) {
            throw new IllegalStateException("flyway 目前只支持 MySQL，收到: " + r2dbcUrl);
        }
        return "jdbc:" + stripped;
    }
}
