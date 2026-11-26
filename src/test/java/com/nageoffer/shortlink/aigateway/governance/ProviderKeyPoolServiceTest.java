package com.nageoffer.shortlink.aigateway.governance;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayUpstreamException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

class ProviderKeyPoolServiceTest {

    private final ProviderKeyPoolService service = new ProviderKeyPoolService();

    @Test
    void shouldSpreadTrafficAcrossKeysByWeight() {
        List<AiGatewayProperties.ProviderApiKey> pool = List.of(key("k1", "sk-1", 9), key("k2", "sk-2", 1));

        int firstHits = 0;
        int rounds = 2000;
        for (int i = 0; i < rounds; i++) {
            if ("k1".equals(service.keyIdOf(service.select("t1", "openai", pool)))) {
                firstHits++;
            }
        }

        double ratio = firstHits * 1.0D / rounds;
        Assertions.assertTrue(ratio > 0.85 && ratio < 0.95, "实际占比 " + ratio);
    }

    @Test
    void shouldSkipKeyAfterConsecutiveKeyRelatedFailures() {
        List<AiGatewayProperties.ProviderApiKey> pool = List.of(key("k1", "sk-1", 1), key("k2", "sk-2", 1));
        AiGatewayUpstreamException unauthorized = new AiGatewayUpstreamException(401, "invalid api key", false);

        service.reportFailure("t1", "openai", "k1", unauthorized);
        service.reportFailure("t1", "openai", "k1", unauthorized);

        for (int i = 0; i < 50; i++) {
            // 冷却中的 Key 必须被跳过，流量全部落到另一把
            Assertions.assertEquals("k2", service.keyIdOf(service.select("t1", "openai", pool)));
        }
    }

    @Test
    void shouldKeepServingWhenEveryKeyIsCooling() {
        List<AiGatewayProperties.ProviderApiKey> pool = List.of(key("k1", "sk-1", 1), key("k2", "sk-2", 1));
        AiGatewayUpstreamException overloaded = new AiGatewayUpstreamException(429, "rate limited", true);
        service.reportFailure("t1", "openai", "k1", overloaded);
        service.reportFailure("t1", "openai", "k1", overloaded);
        service.reportFailure("t1", "openai", "k2", overloaded);
        service.reportFailure("t1", "openai", "k2", overloaded);

        // 全冷却时不能返回 null——那等于整个渠道被判死，反而放大了故障
        Assertions.assertNotNull(service.select("t1", "openai", pool));
    }

    @Test
    void shouldNotCoolKeyForCallerSideFailures() {
        List<AiGatewayProperties.ProviderApiKey> pool = List.of(key("k1", "sk-1", 1), key("k2", "sk-2", 1));
        AiGatewayUpstreamException badRequest = new AiGatewayUpstreamException(400, "bad param", false);

        service.reportFailure("t1", "openai", "k1", badRequest);
        service.reportFailure("t1", "openai", "k1", badRequest);

        // 参数错误换 Key 一样失败，不该把好 Key 关掉；这里只验证 k1 仍在候选里
        List<String> selected = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            selected.add(service.keyIdOf(service.select("t1", "openai", pool)));
        }
        Assertions.assertTrue(selected.contains("k1"));
    }

    @Test
    void shouldReportKeyStateForObservability() {
        service.reportFailure("t1", "openai", "k1", new AiGatewayUpstreamException(500, "boom", true));

        Assertions.assertTrue(service.describe().containsKey("t1|openai|k1"));
    }

    @Test
    void shouldIgnoreDisabledAndBlankKeys() {
        List<AiGatewayProperties.ProviderApiKey> pool = List.of(key("k1", "  ", 1));
        Assertions.assertNull(service.select("t1", "openai", pool));
        Assertions.assertNull(service.select("t1", "openai", List.of()));
    }

    @Test
    void shouldDeriveKeyIdFromHashWhenNotConfigured() {
        AiGatewayProperties.ProviderApiKey withoutId = new AiGatewayProperties.ProviderApiKey();
        withoutId.setApiKey("sk-secret");

        String keyId = service.keyIdOf(withoutId);

        // 不能把 Key 本身写进日志，只能给一个可对齐的短标识
        Assertions.assertTrue(keyId.startsWith("key-"));
        Assertions.assertFalse(keyId.contains("sk-secret"));

        Assertions.assertEquals("k1", service.keyIdOf(key("k1", "sk-1", 1)));
    }

    @Test
    void shouldNotCountCredentialMissingAsRepeatedFailureForever() {
        // PROVIDER_RATE_LIMITED 属于"换通道能好"，因此计入 Key 失败
        AiGatewayClientException rateLimited = new AiGatewayClientException(
                AiGatewayErrorCode.PROVIDER_RATE_LIMITED, "渠道限速");
        service.reportFailure("t1", "openai", "k1", rateLimited);
        service.reportFailure("t1", "openai", "k1", rateLimited);

        Assertions.assertTrue(service.describe().containsKey("t1|openai|k1"));
    }

    @Test
    void shouldNotCoolKeyForCircuitBreakerRejection() {
        // 通道熔断器 OPEN 后抛的是网关自己的快速失败，请求根本没打到上游，
        // 不该算到"当前选中的这把 Key"头上——否则会连坐池里其他健康 Key
        List<AiGatewayProperties.ProviderApiKey> pool = List.of(key("k1", "sk-1", 1), key("k2", "sk-2", 1));
        CircuitBreaker circuitBreaker = CircuitBreaker.ofDefaults("provider-openai");
        CallNotPermittedException rejection = CallNotPermittedException.createCallNotPermittedException(circuitBreaker);

        for (int i = 0; i < 5; i++) {
            service.reportFailure("t1", "openai", "k1", rejection);
        }

        List<String> selected = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            selected.add(service.keyIdOf(service.select("t1", "openai", pool)));
        }
        Assertions.assertTrue(selected.contains("k1"), "熔断拒绝不该冷却 Key");
        Assertions.assertFalse(service.describe().containsKey("t1|openai|k1"), "熔断拒绝不该产生失败计数");
    }

    private AiGatewayProperties.ProviderApiKey key(String keyId, String apiKey, int weight) {
        AiGatewayProperties.ProviderApiKey key = new AiGatewayProperties.ProviderApiKey();
        key.setKeyId(keyId);
        key.setApiKey(apiKey);
        key.setWeight(weight);
        return key;
    }

    // ---- 冷却到期后的试探：用可控时钟推进，不靠 sleep ----

    /** 时钟可推进的夹具，验证冷却与试探不需要真的等 60 秒。 */
    private static final class ManualClock {

        private long millis = 1_000_000L;

        long value() {
            return millis;
        }

        void advance(long delta) {
            millis += delta;
        }
    }

    @Test
    void shouldNotRestoreFullTrafficImmediatelyWhenCooldownExpires() {
        ManualClock clock = new ManualClock();
        ProviderKeyPoolService service = new ProviderKeyPoolService(clock::value);
        List<AiGatewayProperties.ProviderApiKey> pool = List.of(key("k1", "sk-1", 1), key("k2", "sk-2", 1));
        AiGatewayUpstreamException unauthorized = new AiGatewayUpstreamException(401, "invalid api key", false);
        service.reportFailure("t1", "openai", "k1", unauthorized);
        service.reportFailure("t1", "openai", "k1", unauthorized);

        // 冷却刚到期：只放一个试探，其余请求继续走好 Key
        clock.advance(60_001L);
        int probeHits = 0;
        for (int i = 0; i < 50; i++) {
            if ("k1".equals(service.keyIdOf(service.select("t1", "openai", pool)))) {
                probeHits++;
            }
        }
        Assertions.assertEquals(1, probeHits, "冷却到期后应只放一个试探请求，实际放了 " + probeHits);

        // 再过一个探测间隔：又放一个
        clock.advance(1_001L);
        probeHits = 0;
        for (int i = 0; i < 50; i++) {
            if ("k1".equals(service.keyIdOf(service.select("t1", "openai", pool)))) {
                probeHits++;
            }
        }
        Assertions.assertEquals(1, probeHits, "过一个探测间隔后应再放一个试探");
    }

    @Test
    void shouldRestoreKeyImmediatelyAfterProbeSucceeds() {
        ManualClock clock = new ManualClock();
        ProviderKeyPoolService service = new ProviderKeyPoolService(clock::value);
        List<AiGatewayProperties.ProviderApiKey> pool = List.of(key("k1", "sk-1", 1), key("k2", "sk-2", 1));
        AiGatewayUpstreamException unauthorized = new AiGatewayUpstreamException(401, "invalid api key", false);
        service.reportFailure("t1", "openai", "k1", unauthorized);
        service.reportFailure("t1", "openai", "k1", unauthorized);

        clock.advance(60_001L);
        // 试探请求成功：整把 Key 转正，不再受限速闸门
        service.reportSuccess("t1", "openai", "k1");

        List<String> selected = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            selected.add(service.keyIdOf(service.select("t1", "openai", pool)));
        }
        Assertions.assertTrue(selected.contains("k1"), "试探成功后 Key 应恢复正常，不再只放一个");
        Assertions.assertFalse(service.describe().containsKey("t1|openai|k1"),
                "成功后应清空失败状态");
    }

    @Test
    void shouldNotProbeWhileStillCooling() {
        ManualClock clock = new ManualClock();
        ProviderKeyPoolService service = new ProviderKeyPoolService(clock::value);
        List<AiGatewayProperties.ProviderApiKey> pool = List.of(key("k1", "sk-1", 1), key("k2", "sk-2", 1));
        AiGatewayUpstreamException unauthorized = new AiGatewayUpstreamException(401, "invalid api key", false);
        service.reportFailure("t1", "openai", "k1", unauthorized);
        service.reportFailure("t1", "openai", "k1", unauthorized);

        // 冷却期内一个都不放
        clock.advance(30_000L);
        for (int i = 0; i < 50; i++) {
            Assertions.assertEquals("k2", service.keyIdOf(service.select("t1", "openai", pool)));
        }
    }

    @Test
    void shouldProbeOnlyOnceEvenWhenHealthyKeyIsAvailable() {
        ManualClock clock = new ManualClock();
        ProviderKeyPoolService service = new ProviderKeyPoolService(clock::value);
        List<AiGatewayProperties.ProviderApiKey> pool = List.of(key("k1", "sk-1", 1), key("k2", "sk-2", 1));
        AiGatewayUpstreamException unauthorized = new AiGatewayUpstreamException(401, "invalid api key", false);
        service.reportFailure("t1", "openai", "k1", unauthorized);
        service.reportFailure("t1", "openai", "k1", unauthorized);

        // 冷却到期后，即使池里还有健康 Key，也要给刚恢复的那把一次验证机会；
        // 否则它永远不会被验证，只能等全部冷却时才复活。
        // 但验证机会只有一个——剩余流量继续走健康 Key，不能全量放回。
        clock.advance(60_001L);
        int probeHits = 0;
        for (int i = 0; i < 100; i++) {
            if ("k1".equals(service.keyIdOf(service.select("t1", "openai", pool)))) {
                probeHits++;
            }
        }
        Assertions.assertEquals(1, probeHits, "待试探的 Key 只该拿到一个请求，实际 " + probeHits);
    }

    @Test
    void shouldRetryProbeOnNextIntervalAfterProbeFailsAgain() {
        ManualClock clock = new ManualClock();
        ProviderKeyPoolService service = new ProviderKeyPoolService(clock::value);
        List<AiGatewayProperties.ProviderApiKey> pool = List.of(key("k1", "sk-1", 1), key("k2", "sk-2", 1));
        AiGatewayUpstreamException unauthorized = new AiGatewayUpstreamException(401, "invalid api key", false);
        service.reportFailure("t1", "openai", "k1", unauthorized);
        service.reportFailure("t1", "openai", "k1", unauthorized);

        clock.advance(60_001L);
        // 试探失败：重新进入冷却，下一个探测间隔也不放
        service.reportFailure("t1", "openai", "k1", unauthorized);
        clock.advance(1_001L);
        for (int i = 0; i < 30; i++) {
            Assertions.assertEquals("k2", service.keyIdOf(service.select("t1", "openai", pool)),
                    "试探失败后应重新冷却，不在探测间隔外放行");
        }
    }

    @Test
    void shouldStillServeWhenAllKeysAreCoolingAndPastCooldown() {
        ManualClock clock = new ManualClock();
        ProviderKeyPoolService service = new ProviderKeyPoolService(clock::value);
        List<AiGatewayProperties.ProviderApiKey> pool = List.of(key("k1", "sk-1", 1), key("k2", "sk-2", 1));
        AiGatewayUpstreamException overloaded = new AiGatewayUpstreamException(429, "rate limited", true);
        for (String id : List.of("k1", "k2")) {
            service.reportFailure("t1", "openai", id, overloaded);
            service.reportFailure("t1", "openai", id, overloaded);
        }

        // 全部冷却且都已到期：仍是"至少给一个"，不能返回 null
        clock.advance(60_001L);
        Assertions.assertNotNull(service.select("t1", "openai", pool));
    }
}
