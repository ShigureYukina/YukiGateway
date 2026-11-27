package com.nageoffer.shortlink.aigateway.persistence.repository;

import com.nageoffer.shortlink.aigateway.persistence.entity.RuntimeConfigEntity;
import org.springframework.data.r2dbc.repository.Modifying;
import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.repository.reactive.ReactiveCrudRepository;
import reactor.core.publisher.Mono;

/**
 * 运行时配置仓库。
 * <p>
 * 只在 {@code short-link.ai-gateway.tenant.persistence.enabled=true} 时才注册成 Bean
 * （见 {@code config.TenantR2dbcConfiguration}），消费方一律通过 {@code ObjectProvider} 取，
 * 拿不到就退化为"只改本实例内存"。
 * <p>
 * <b>为什么写入口是 upsert 而不是 {@code save()}</b>：
 * 本表用业务键 {@code domain} 做主键 —— 这是"一行 = 一个域的快照"的自然表达，不该为迁就框架
 * 再补一个自增列。但 Spring Data R2DBC 判断"新记录还是旧记录"只看主键是否为 null：
 * 主键是自增 {@code Long} 时才区分得出来，而 {@code domain} 在对象创建时就已经赋值。
 * 于是 {@code save()} 对新行一律走 UPDATE，撞在不存在的行上抛
 * {@code Row with Id [routing] does not exist} —— 空库上第一次保存任何域的配置必然失败。
 * <p>
 * 让数据库用 {@code ON DUPLICATE KEY UPDATE} 一次判定，既避开了客户端的"新不新"猜测，
 * 也把"存在就覆盖、不存在就插入"做成单条原子语句。写法与 {@code ProviderHealthRepository} 一致。
 */
public interface RuntimeConfigRepository extends ReactiveCrudRepository<RuntimeConfigEntity, String> {

    Mono<RuntimeConfigEntity> findByDomain(String domain);

    /**
     * 写入或覆盖某个域的快照。
     * <p>
     * {@code updated_at} 交给表上的 {@code ON UPDATE CURRENT_TIMESTAMP}，不在这里显式赋值。
     *
     * @return 受影响行数，1 表示成功
     */
    @Modifying
    @Query("INSERT INTO runtime_config (domain, config_json, version)"
            + " VALUES (:domain, :configJson, :version)"
            + " ON DUPLICATE KEY UPDATE config_json = :configJson, version = :version")
    Mono<Integer> upsert(@Param("domain") String domain,
                         @Param("configJson") String configJson,
                         @Param("version") Long version);
}
