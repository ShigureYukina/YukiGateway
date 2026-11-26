package com.nageoffer.shortlink.aigateway.governance;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayUpstreamException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import lombok.extern.slf4j.Slf4j;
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

    public ProviderKeyPoolService() {
        this(System::currentTimeMillis);
    }

    ProviderKeyPoolService(LongSupplier clock) {
        this.clock = clock;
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
            KeyState state = keyStates.get(stateKey(tenantId, provider, keyIdOf(key)));
            if (state == null || state.coolingUntil() == 0L) {
                // 从未失败过，或失败后已被成功重置：真正的健康 Key
                healthy.add(key);
            } else if (state.isCooling(now)) {
                // 仍在冷却期，本轮不放行
                continue;
            } else if (state.tryAcquireProbe(now)) {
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
        KeyState state = keyStates.get(stateKey(tenantId, provider, keyId));
        if (state != null) {
            state.reset();
        }
    }

    /**
     * 上报一次失败。只有"换一把 Key 可能就好了"的失败才计数：
     * 参数不对、模型不存在这类问题，换 Key 一样会失败，不该把好 Key 关进冷却。
     */
    public void reportFailure(String tenantId, String provider, String keyId, Throwable error) {
        if (!StringUtils.hasText(keyId) || !isKeyRelated(error)) {
            return;
        }
        KeyState state = keyStates.computeIfAbsent(stateKey(tenantId, provider, keyId), key -> new KeyState());
        int failures = state.recordFailure(clock.getAsLong());
        if (failures >= FAILURE_THRESHOLD) {
            log.warn("provider key cooling down: provider={}, keyId={}, failures={}, reason={}",
                    provider, keyId, failures, error == null ? null : error.getMessage());
        }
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

        private synchronized int recordFailure(long now) {
            failureCount++;
            if (failureCount >= FAILURE_THRESHOLD) {
                coolingUntilMillis = now + COOLDOWN_MILLIS;
                lastProbeMillis = 0L;
            }
            return failureCount;
        }

        private synchronized void reset() {
            failureCount = 0;
            coolingUntilMillis = 0L;
            lastProbeMillis = 0L;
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
    }
}
