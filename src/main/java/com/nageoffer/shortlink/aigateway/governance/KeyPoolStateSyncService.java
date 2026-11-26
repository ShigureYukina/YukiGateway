package com.nageoffer.shortlink.aigateway.governance;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Key 池状态的跨实例同步。
 * <p>
 * 解决的问题：{@link ProviderKeyPoolService} 的冷却状态本来只在实例内存里，多实例部署时
 * 每个实例都要自己撞一遍同一把坏 Key 才会把它关进冷却——N 个实例就是 N 倍的失败请求，
 * 而且只要有一个实例在冷却到期后放试探，别处并不知道。
 * <p>
 * <b>为什么不直接在 select() 里读 Redis</b>：选 Key 在每次上游调用的热路径上，
 * 为它加一次网络往返等于给每个请求加几毫秒，还让 Redis 抖动直接变成数据面故障。
 * 因此这里做的是「本地状态为真、Redis 只做同步」：
 * <ul>
 *   <li>写：本地立即生效（请求不受影响），随后把该 Key 的状态推给 Redis；</li>
 *   <li>读：定时把 Redis 上的状态拉下来，与本地的取「更严格」的一方合并。</li>
 * </ul>
 * 代价是最多一个 {@code pullInterval} 的窗口内，本实例仍可能选中别的实例已判坏的 Key。
 * 这个窗口内多失败一次可以接受，真正要避免的是「永远不知道」。
 * <p>
 * 合并规则是「更严格者胜」而不是「远端覆盖本地」：本地刚刚失败的记录比远端旧数据更新，
 * 直接覆盖会让本实例刚学到的失败被冲掉。
 */
@Slf4j
@Component
public class KeyPoolStateSyncService {

    private static final String KEY_PREFIX = "short-link:ai-gateway:key-pool:";

    private static final String PROBE_TOKEN_PREFIX = "short-link:ai-gateway:key-pool-probe:";

    private static final String FIELD_FAILURES = "failures";

    private static final String FIELD_COOLING_UNTIL = "coolingUntil";

    private static final String FIELD_LAST_PROBE = "lastProbe";

    /**
     * 试探令牌的存活时长。略大于一个探测间隔即可——令牌只是用来在同一时刻挡住其他实例，
     * 过了这个间隔本来就该允许下一次试探，留着反而让刚恢复的 Key 多等一轮。
     */
    private static final Duration PROBE_TOKEN_TTL = Duration.ofSeconds(1);

    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;

    private final AiGatewayProperties properties;

    /** 远端拉取到的状态，按 stateKey 索引。null 表示同步未启用或 Redis 不可用。 */
    private final Map<String, RemoteKeyState> remoteStates = new ConcurrentHashMap<>();

    private volatile boolean warnedOnFailure;

    public KeyPoolStateSyncService(ObjectProvider<StringRedisTemplate> redisTemplateProvider,
                                   AiGatewayProperties properties) {
        this.redisTemplateProvider = redisTemplateProvider;
        this.properties = properties;
    }

    public boolean enabled() {
        return properties.getUpstream().getKeyPoolSync().isEnabled();
    }

    /**
     * 把一把 Key 的当前状态推给 Redis。同步未启用时直接返回。
     * <p>
     * 刻意同步调用而不是丢给线程池：一次 HSET 是一毫秒量级，且发生在请求结束之后，
     * 不会拖慢正在返回的响应。换成异步反而要处理队列积压与关停丢失。
     */
    public void publish(String stateKey, int failures, long coolingUntilMillis, long lastProbeMillis) {
        boolean allClear = failures == 0 && coolingUntilMillis == 0L && lastProbeMillis == 0L;
        if (allClear) {
            // 本地刚确认这把 Key 是好的，这条路自己说了算：先把本地镜像清掉，
            // 不受 Redis 是否可用影响。否则 Redis 一抖，这条陈旧记录会永远把好 Key 压在闸门后面。
            remoteStates.remove(stateKey);
        }
        if (!enabled()) {
            return;
        }
        StringRedisTemplate template = redisTemplateProvider.getIfAvailable();
        if (template == null) {
            return;
        }
        String redisKey = KEY_PREFIX + stateKey;
        // 全零状态表示这把 Key 已经好了，直接把远端记录删掉而不是写一份零值：
        // 写零值会让每个实例都保留一条"有记录但没冷却"的条目，还得额外判断它是否过期。
        if (allClear) {
            try {
                template.delete(redisKey);
            } catch (RuntimeException ex) {
                warnOnce("failed to clear key pool state", ex);
            }
            return;
        }
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put(FIELD_FAILURES, String.valueOf(failures));
        payload.put(FIELD_COOLING_UNTIL, String.valueOf(coolingUntilMillis));
        payload.put(FIELD_LAST_PROBE, String.valueOf(lastProbeMillis));
        try {
            template.opsForHash().putAll(redisKey, payload);
            Duration ttl = properties.getUpstream().getKeyPoolSync().getStateTtl();
            if (ttl != null && !ttl.isZero() && !ttl.isNegative()) {
                template.expire(redisKey, ttl);
            }
        } catch (RuntimeException ex) {
            warnOnce("failed to publish key pool state, cooldown is now instance-local", ex);
        }
    }

    /**
     * 定时把远端状态拉下来。
     * <p>
     * 用 {@code @Scheduled} 而不是让 select() 自己去拉：拉取是批量操作（一次 SCAN + 多次 HGETALL），
     * 放在请求路径上会变成"每请求一次批量查询"。
     */
    @Scheduled(initialDelayString = "${short-link.ai-gateway.upstream.key-pool-sync.pull-interval:PT2S}",
            fixedDelayString = "${short-link.ai-gateway.upstream.key-pool-sync.pull-interval:PT2S}")
    public void pull() {
        if (!enabled()) {
            return;
        }
        StringRedisTemplate template = redisTemplateProvider.getIfAvailable();
        if (template == null) {
            return;
        }
        try {
            Map<String, RemoteKeyState> pulled = new LinkedHashMap<>();
            // 用 SCAN 而不是 KEYS：KEYS 会阻塞整个 Redis 实例，键一多就是一次全库停摆。
            // 这段代码每两秒跑一次，用 KEYS 等于定时给生产 Redis 来一下。
            try (Cursor<String> cursor = template.scan(
                    ScanOptions.scanOptions().match(KEY_PREFIX + "*").count(500).build())) {
                while (cursor.hasNext()) {
                    String redisKey = cursor.next();
                    Map<Object, Object> raw = template.opsForHash().entries(redisKey);
                    if (raw == null || raw.isEmpty()) {
                        continue;
                    }
                    pulled.put(redisKey.substring(KEY_PREFIX.length()), new RemoteKeyState(
                            parseInt(raw.get(FIELD_FAILURES)),
                            parseLong(raw.get(FIELD_COOLING_UNTIL)),
                            parseLong(raw.get(FIELD_LAST_PROBE))));
                }
            }
            // 整体替换而不是 putAll 叠加：远程删掉一条记录（某把 Key 恢复正常）后，
            // 只叠加的话本地会永远留着那条陈旧冷却，把好 Key 一直压在试探闸门后面。
            remoteStates.keySet().retainAll(pulled.keySet());
            remoteStates.putAll(pulled);
            warnedOnFailure = false;
        } catch (RuntimeException ex) {
            // 拉取失败时保留上一次的快照：清空会让所有远端冷却瞬间失效
            warnOnce("failed to pull key pool state, other instances' cooldowns are invisible", ex);
        }
    }

    /**
     * 争一个跨实例的试探令牌。
     * <p>
     * 每个实例都有自己的本地时间闸门，但闸门挡不住彼此：两台机器同时持有一把冷却到期的 Key，
     * 会各自放一个试探，上游看到的坏请求就翻倍。真正需要「全局只有一个」的地方只有这一处，
     * 用 SET NX 就够了，不必上分布式锁。
     * <p>
     * <b>失败放行</b>：Redis 不可用时返回 true。这里判错的方向必须是「允许试探」——
     * 若返回 false，一次 Redis 抖动会让所有冷却中的 Key 永远等不到复活。
     */
    public boolean tryAcquireProbeToken(String stateKey) {
        if (!enabled()) {
            return true;
        }
        StringRedisTemplate template = redisTemplateProvider.getIfAvailable();
        if (template == null) {
            return true;
        }
        try {
            Boolean acquired = template.opsForValue().setIfAbsent(
                    PROBE_TOKEN_PREFIX + stateKey, "1", PROBE_TOKEN_TTL);
            return Boolean.TRUE.equals(acquired);
        } catch (RuntimeException ex) {
            warnOnce("failed to acquire probe token, falling back to local-only probing", ex);
            return true;
        }
    }

    private void warnOnce(String action, RuntimeException ex) {
        if (!warnedOnFailure) {
            // 只告警一次：Redis 挂掉时每个请求都写失败，逐条打日志会把日志刷爆
            warnedOnFailure = true;
            log.warn("{}: {}", action, ex.getMessage());
        }
    }

    /**
     * 远端看到的状态；没有则返回 null。
     * <p>
     * 供 {@link ProviderKeyPoolService} 在本地状态不存在时兜底——
     * 本实例还没见过这把 Key 的失败，但别的实例已经见过了。
     */
    public RemoteKeyState remoteState(String stateKey) {
        return remoteStates.get(stateKey);
    }

    /**
     * 测试用：直接注入远端状态，不依赖真实 Redis。
     */
    void putRemoteState(String stateKey, int failures, long coolingUntilMillis, long lastProbeMillis) {
        remoteStates.put(stateKey, new RemoteKeyState(failures, coolingUntilMillis, lastProbeMillis));
    }

    void clearRemoteStates() {
        remoteStates.clear();
    }

    private int parseInt(Object value) {
        try {
            return value == null ? 0 : Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private long parseLong(Object value) {
        try {
            return value == null ? 0L : Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    /**
     * 一个 Key 在其他实例上的运行状态快照。
     */
    public record RemoteKeyState(int failures, long coolingUntilMillis, long lastProbeMillis) {
    }
}
