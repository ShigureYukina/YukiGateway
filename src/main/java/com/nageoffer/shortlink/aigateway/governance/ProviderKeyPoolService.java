package com.nageoffer.shortlink.aigateway.governance;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayUpstreamException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;

/**
 * 渠道 Key 池：同一渠道多把 Key 轮换，并把"打坏的 Key"暂时摘出去。
 * <p>
 * 为什么需要：单 Key 一旦被限流或额度耗尽，整个渠道就只剩等待。
 * 多把 Key + 熔断降级，能把"这个 Key 不行"和"这个渠道不行"区分开——
 * 前者换一把继续，后者才走通道回退。
 * <p>
 * 熔断状态放在本实例内存里（各实例独立计数）。这是刻意的：选 Key 在请求热路径上，
 * 为它引入一次跨实例的同步往返得不偿失；代价是某个 Key 被限流后，
 * 其他实例最多在冷静期结束后、各自重新踩一次坑。
 */
@Slf4j
@Service
public class ProviderKeyPoolService {

    /**
     * 连续失败到该次数就冷却该 Key。
     */
    private static final int FAILURE_THRESHOLD = 2;

    /**
     * 冷却时长：足够让限流窗口过去，又不至于长期少一把 Key。
     */
    private static final long COOLDOWN_MILLIS = 60_000L;

    /**
     * 冷却到期后，每隔多久放一个请求去试探。
     * <p>
     * 冷却到期不等于这把 Key 就好了——限流窗口可能还没真正过去。若到期瞬间把全量流量放回，
     * 刚恢复的 Key 会被立刻打回冷却，池子在"全好"与"全坏"之间来回跳。
     * 这里用「时间闸门」而不是「试探名额」：名额会被消耗，一旦试探请求中途取消
     * （客户端断连、上游超时）名额就白扣了；时间闸门只看上次放行时刻，不依赖请求是否走完。
     */
    private static final long PROBE_INTERVAL_MILLIS = 1_000L;

    private final Map<String, KeyState> keyStates = new ConcurrentHashMap<>();

    /** 时钟：测试可替换，避免靠 sleep 等冷却到期。 */
    private final LongSupplier clock;

    /**
     * 跨实例状态同步。可为 null —— 单实例部署或测试里不需要它，
     * 此时行为与引入同步之前完全一致。
     */
    private final KeyPoolStateSyncService stateSync;

    public ProviderKeyPoolService() {
        this(System::currentTimeMillis, null);
    }

    ProviderKeyPoolService(LongSupplier clock) {
        this(clock, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ProviderKeyPoolService(KeyPoolStateSyncService stateSync) {
        this(System::currentTimeMillis, stateSync);
    }

    ProviderKeyPoolService(LongSupplier clock, KeyPoolStateSyncService stateSync) {
        this.clock = clock;
        this.stateSync = stateSync;
    }

    /**
     * 从候选 Key 中加权随机挑一把。候选分三层，优先级从高到低：
     * <ol>
     *   <li><b>健康</b>：从未失败，或失败后已被成功重置；</li>
     *   <li><b>可试探</b>：冷却已到期，且距上次试探已过一个 {@link #PROBE_INTERVAL_MILLIS}；</li>
     *   <li><b>冷却中</b>：全都在冷却时才退化到这里，避免整个渠道被判死。</li>
     * </ol>
     * 只要存在健康 Key 就绝不会选到后两层——试探只在没有更好选择时发生。
     */
    public AiGatewayProperties.ProviderApiKey select(String tenantId,
                                                     String provider,
                                                     List<AiGatewayProperties.ProviderApiKey> candidates) {
        List<AiGatewayProperties.ProviderApiKey> usable = new ArrayList<>();
        if (candidates != null) {
            for (AiGatewayProperties.ProviderApiKey candidate : candidates) {
                if (candidate != null && candidate.isEnabled() && StringUtils.hasText(candidate.getApiKey())) {
                    usable.add(candidate);
                }
            }
        }
        if (usable.isEmpty()) {
            return null;
        }

        long now = clock.getAsLong();
        List<AiGatewayProperties.ProviderApiKey> healthy = new ArrayList<>();
        List<AiGatewayProperties.ProviderApiKey> probeable = new ArrayList<>();
        for (AiGatewayProperties.ProviderApiKey key : usable) {
            String stateKey = stateKey(tenantId, provider, keyIdOf(key));
            KeyState state = localState(stateKey);
            if (state == null) {
                // 本地与远端都没有这把 Key 的失败记录：健康
                healthy.add(key);
            } else if (state.coolingUntil() == 0L) {
                // 从未失败过，或失败后已被成功重置：真正的健康 Key
                healthy.add(key);
            } else if (state.isCooling(now)) {
                // 仍在冷却期，本轮不放行。但要记一次"被读过"：
                // 冷却中的记录每次 select 都会被读到，不更新这个时刻，
                // 过期的判定就只看最后失败时刻，冷却还没结束就可能被 prune 清掉——
                // 清掉等于把一把已知坏的 Key 当健康的重来一遍。
                state.touch(now);
                continue;
            } else if (tryAcquireProbe(stateKey, state, now)) {
                // 冷却已到期且抢到试探闸门
                probeable.add(key);
            }
        }

        // 试探优先：冷却刚到期的那一把先拿一个请求去验证。
        // 若让健康 Key 绝对优先，试探名额永远轮不到——池里只要还有好 Key，
        // 坏 Key 就再也不会被验证，只能等到全部冷却时才复活。
        if (!probeable.isEmpty()) {
            AiGatewayProperties.ProviderApiKey probed = weightedPick(probeable);
            log.info("provider key probe after cooldown: provider={}, keyId={}",
                    provider, keyIdOf(probed));
            return probed;
        }
        if (!healthy.isEmpty()) {
            return weightedPick(healthy);
        }
        // 全都在冷却：宁可冒险也不返回 null，否则整个渠道被判死，反而放大故障
        return weightedPick(usable);
    }

    /**
     * 一把 Key 的标识：优先用配置里的 keyId，缺省用 Key 的短哈希——
     * 既能在日志里定位，又不会把 Key 本身写进日志。
     */
    public String keyIdOf(AiGatewayProperties.ProviderApiKey key) {
        if (key == null) {
            return null;
        }
        if (StringUtils.hasText(key.getKeyId())) {
            return key.getKeyId().trim();
        }
        String apiKey = key.getApiKey();
        return apiKey == null ? null : "key-" + Integer.toHexString(apiKey.hashCode());
    }

    public void reportSuccess(String tenantId, String provider, String keyId) {
        String stateKey = stateKey(tenantId, provider, keyId);
        KeyState state = keyStates.get(stateKey);
        if (state == null) {
            return;
        }
        // 只有真的清掉了一份坏记录才需要通知别人。
        // 否则每个成功请求都会往 Redis 写一次全零状态——健康路径上白白多一次往返。
        // 远端有记录也要推：本实例可能只拉到过别人的冷却、自己从未计过失败，
        // 不推的话远端那条旧记录会一直留着，这把 Key 就被永久压在每秒一个试探的闸门后面。
        boolean hadRecord = state.failureCount() > 0 || state.coolingUntil() != 0L || remoteOf(stateKey) != null;
        state.reset(clock.getAsLong());
        if (hadRecord) {
            publishState(stateKey, state);
        }
        // 状态已回到"全零"且已通知完，本地这条记录就没有信息量了。
        // 不移除的话，keyStates 会按 (租户 × provider × keyId) 无界增长：
        // Key 是固定的几把，但租户数是外部输入的，一个长跑的网关迟早把它撑爆。
        // 下次再失败会重新 computeIfAbsent 建一条，行为不变。
        keyStates.remove(stateKey, state);
    }

    /**
     * 上报一次失败。只有"换一把 Key 可能就好了"的失败才计数：
     * 参数不对、模型不存在这类问题，换 Key 一样会失败，不该把好 Key 关进冷却。
     */
    public void reportFailure(String tenantId, String provider, String keyId, Throwable error) {
        if (!StringUtils.hasText(keyId) || !isKeyRelated(error)) {
            return;
        }
        String stateKey = stateKey(tenantId, provider, keyId);
        KeyState state = keyStates.computeIfAbsent(stateKey, key -> new KeyState());
        int failures = state.recordFailure(clock.getAsLong());
        if (failures >= FAILURE_THRESHOLD) {
            log.warn("provider key cooling down: provider={}, keyId={}, failures={}, reason={}",
                    provider, keyId, failures, error == null ? null : error.getMessage());
        }
        publishState(stateKey, state);
    }

    /**
     * 把本地状态推给其他实例。同步未启用时是空操作。
     * <p>
     * 失败计数也要推：光推冷却截止时间，其他实例在本地无记录时只能判断"健不健康"，
     * 判断不了"这把 Key 已经在失败路上了"。
     */
    private void publishState(String stateKey, KeyState state) {
        if (stateSync == null) {
            return;
        }
        stateSync.publish(stateKey, state.failureCount(), state.coolingUntil(), state.lastProbeMillis());
    }

    /**
     * 观察用：当前各 Key 的失败次数与冷却截止时间。
     */
    public Map<String, Object> describe() {
        Map<String, Object> result = new LinkedHashMap<>();
        long now = clock.getAsLong();
        keyStates.forEach((key, state) -> {
            if (state.failureCount() == 0) {
                return;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("failures", state.failureCount());
            row.put("cooling", state.isCooling(now));
            row.put("coolingUntil", state.coolingUntil());
            result.put(key, row);
        });
        return result;
    }

    /**
     * 清掉已经没有信息量的记录。
     * <p>
     * 光靠 {@code reportSuccess} 清理不够：一把 Key 失败一两次、没到冷却阈值之后
     * 就再也没被选中过，"成功"永远不会到来，那条记录就会永久留着。
     * keyStates 的键包含租户维度，而租户数是外部输入的，长跑下去必然无界增长。
     * <p>
     * 清理间隔取冷却时长的一半：更密没有收益（记录本来就要留够一个冷却周期），
     * 更疏则残留会多留一会儿。
     */
    @Scheduled(fixedDelayString = "${short-link.ai-gateway.upstream.key-pool-sync.prune-interval:PT30S}")
    public void pruneStaleStates() {
        long now = clock.getAsLong();
        long staleAfter = COOLDOWN_MILLIS * 2;
        int before = keyStates.size();
        keyStates.entrySet().removeIf(entry -> entry.getValue().isStale(now, staleAfter));
        int removed = before - keyStates.size();
        if (removed > 0) {
            log.debug("pruned {} stale provider key states, {} remaining", removed, keyStates.size());
        }
    }

    private AiGatewayProperties.ProviderApiKey weightedPick(List<AiGatewayProperties.ProviderApiKey> keys) {
        int total = keys.stream().mapToInt(key -> Math.max(key.getWeight() == null ? 1 : key.getWeight(), 1)).sum();
        int cursor = ThreadLocalRandom.current().nextInt(total);
        for (AiGatewayProperties.ProviderApiKey key : keys) {
            cursor -= Math.max(key.getWeight() == null ? 1 : key.getWeight(), 1);
            if (cursor < 0) {
                return key;
            }
        }
        return keys.get(keys.size() - 1);
    }

    private String stateKey(String tenantId, String provider, String keyId) {
        return (StringUtils.hasText(tenantId) ? tenantId : "*") + "|" + provider + "|" + keyId;
    }

    private KeyPoolStateSyncService.RemoteKeyState remoteOf(String stateKey) {
        return stateSync == null ? null : stateSync.remoteState(stateKey);
    }

    /**
     * 取一把 Key 的本地状态；沿途把远端记录并进来。
     * <p>
     * 合并只做「冷却结论」这一层，不合并失败次数——原因见 {@link KeyState#escalateFrom}。
     * 合并后所有判断只读本地这一份，{@link KeyState} 的 {@code synchronized}
     * 才能保证「判断冷却 + 扣试探名额」是一个原子动作。
     */
    private KeyState localState(String stateKey) {
        KeyState local = keyStates.get(stateKey);
        KeyPoolStateSyncService.RemoteKeyState remote = remoteOf(stateKey);
        if (remote == null) {
            return local;
        }
        if (local == null) {
            if (remote.failures() == 0 && remote.coolingUntilMillis() == 0L) {
                return null;
            }
            return keyStates.computeIfAbsent(stateKey, key -> KeyState.from(remote));
        }
        local.escalateFrom(remote);
        return local;
    }

    /**
     * 抢一个试探名额。
     * <p>
     * 本地时间闸门只能挡住本实例自己：两台机器各自持有同一把冷却到期的 Key 时，
     * 会各自放一个试探，上游看到的坏请求数量就翻倍。因此真正的闸门放在 Redis 上，
     * 用 SET NX 争一个令牌，谁抢到谁探。
     * <p>
     * 只有冷却到期的 Key 才会走到这里，量极小（每把 Key 每秒至多一次），
     * 一次 Redis 往返是值得的——热路径上的健康 Key 完全不碰 Redis。
     * Redis 不可用时失败放行（{@code tryAcquireProbeToken} 返回 true），
     * 否则一次 Redis 抖动会让所有冷却中的 Key 永远无法复活。
     */
    private boolean tryAcquireProbe(String stateKey, KeyState state, long now) {
        // 先问 Redis 再动本地：本地一旦记下试探时刻就改了状态，
        // 若 Redis 那边令牌没抢到，本地这份"已探过"就成了错的
        if (stateSync != null && !stateSync.tryAcquireProbeToken(stateKey)) {
            return false;
        }
        return state.tryAcquireProbe(now);
    }

    /**
     * 是否属于"这把 Key 的问题"。
     * <p>
     * 通道熔断器 OPEN 后抛出的 {@link CallNotPermittedException} 是网关<b>自己的</b>快速失败，
     * 请求根本没打到上游——它既不能归咎于 Key，也不该把当前选中的 Key 关进冷却。
     * 否则某把 Key 触发的通道熔断会连坐池里其他健康的 Key，几轮之后整个渠道一起被判死。
     */
    private boolean isKeyRelated(Throwable error) {
        if (error instanceof CallNotPermittedException) {
            return false;
        }
        if (error instanceof AiGatewayUpstreamException upstreamException) {
            Integer status = upstreamException.getStatus();
            if (status == null) {
                return true;
            }
            return status == 401 || status == 403 || status == 408 || status == 429 || status >= 500;
        }
        if (error instanceof AiGatewayClientException clientException) {
            AiGatewayErrorCode code = clientException.getErrorCode();
            return code == AiGatewayErrorCode.UPSTREAM_CREDENTIAL_MISSING
                    || code == AiGatewayErrorCode.UPSTREAM_RETRY_EXHAUSTED
                    || code == AiGatewayErrorCode.PROVIDER_RATE_LIMITED;
        }
        return true;
    }

    /**
     * 单把 Key 的运行状态。
     */
    private static final class KeyState {

        private int failureCount;

        private long coolingUntilMillis;

        /** 上次放行试探的时刻；0 表示冷却到期后还没试探过。 */
        private long lastProbeMillis;

        /**
         * 最后一次状态变化的时刻，用于过期清理。
         * <p>
         * 只失败了一两次、没到冷却阈值就再没动静的记录，靠 {@code reportSuccess} 清不掉
         * （那把 Key 可能再也不被选到）。没有这个字段，这类"半残"记录会永久占着内存。
         */
        private long lastTouchedMillis;

        private synchronized int recordFailure(long now) {
            failureCount++;
            lastTouchedMillis = now;
            if (failureCount >= FAILURE_THRESHOLD) {
                coolingUntilMillis = now + COOLDOWN_MILLIS;
                lastProbeMillis = 0L;
            }
            return failureCount;
        }

        private synchronized void reset(long now) {
            // 特意不动 lastTouchedMillis 的语义：它回答的是"这条记录多久没被碰过"，
            // 被成功重置也算碰过一次，从这一刻起重新计时
            failureCount = 0;
            coolingUntilMillis = 0L;
            lastProbeMillis = 0L;
            lastTouchedMillis = now;
        }

        /**
         * 这条记录是否可以删掉了。
         * <p>
         * 判据只有「距最后一次活动是否够久」这一条，不掺计数与冷却：
         * 计数为 0 的记录同样占位（一个租户撞一次 500 就建一条，之后再没被选到），
         * 而"计数非 0 就别删"会让它们永远留着。冷却中的记录会在冷却期内被
         * {@code select} 反复读取，{@code lastTouchedMillis} 自然会跟着更新，不会被误删。
         */
        private synchronized boolean isStale(long now, long staleAfterMillis) {
            return lastTouchedMillis != 0L && now - lastTouchedMillis >= staleAfterMillis;
        }

        /** 记一次"被读过"，避免冷却中的记录在冷却结束前被 prune 清掉。 */
        private synchronized void touch(long now) {
            lastTouchedMillis = now;
        }

        /**
         * 从远端记录恢复一份本地状态。
         * <p>
         * 远端记的是<b>别处</b>看到的失败次数，不是本地看到的。因此这里不搬次数，只搬结论：
         * 远端已经判了冷却，本地就直接从"已到阈值"起步。照搬次数会有两个问题：
         * 一是两个实例各自只失败一次、合起来看起来像失败了很多次；
         * 二是本地在搬来的次数上继续 ++ 再推回去，远端又照着搬，形成无界膨胀。
         */
        private static KeyState from(KeyPoolStateSyncService.RemoteKeyState remote) {
            KeyState state = new KeyState();
            state.failureCount = remote.coolingUntilMillis() == 0L ? 0 : FAILURE_THRESHOLD;
            state.coolingUntilMillis = remote.coolingUntilMillis();
            state.lastProbeMillis = remote.lastProbeMillis();
            // 恢复出来的记录也要有活动时刻，否则 isStale 永远为假、这条记录删不掉。
            // 这里没法用注入的 clock（静态方法），用系统时钟的偏差在"清理迟到片刻"这个量级上无所谓
            state.lastTouchedMillis = System.currentTimeMillis();
            return state;
        }

        /**
         * 只向上合并远端状态：更坏就采纳，更松就无视。
         * <p>
         * <b>失败次数不在这里合并。</b>远端记的是别处看到的次数，搬进本地再 ++ 推回去，
         * 两个实例会互相把对方的计数当作自己的证据，几轮就地涨到很大（实测出现过阈值 2 而
         * Redis 上记着 4）。这里只合并"结论"：远端已判冷却就跟着冷却，远端更晚到期就延到更晚。
         * <p>
         * 代价是两台机器各失败一次、合起来本该触发的冷却不会发生，各自再多失败一次才会。
         * 这个偏差方向是「多打一次坏 Key」，比计数无界膨胀、误伤好 Key 要轻。
         */
        private synchronized void escalateFrom(KeyPoolStateSyncService.RemoteKeyState remote) {
            if (remote.coolingUntilMillis() > coolingUntilMillis) {
                coolingUntilMillis = remote.coolingUntilMillis();
            }
            if (remote.lastProbeMillis() > lastProbeMillis) {
                lastProbeMillis = remote.lastProbeMillis();
            }
        }

        private synchronized boolean isCooling(long now) {
            return coolingUntilMillis > now;
        }

        /**
         * 冷却到期后每隔 {@link #PROBE_INTERVAL_MILLIS} 放一个请求过去。
         * 抢到返回 true 并记下时刻，抢不到返回 false。
         */
        private synchronized boolean tryAcquireProbe(long now) {
            if (coolingUntilMillis == 0L || coolingUntilMillis > now) {
                return false;
            }
            if (lastProbeMillis != 0L && now - lastProbeMillis < PROBE_INTERVAL_MILLIS) {
                return false;
            }
            lastProbeMillis = now;
            return true;
        }

        private synchronized int failureCount() {
            return failureCount;
        }

        private synchronized long coolingUntil() {
            return coolingUntilMillis;
        }

        private synchronized long lastProbeMillis() {
            return lastProbeMillis;
        }
    }
}
