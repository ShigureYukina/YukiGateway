package com.nageoffer.shortlink.aigateway.governance;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionMessage;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.observability.AiGatewayMetricsRecorder;
import com.nageoffer.shortlink.aigateway.tenant.TenantContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 配额的三个 Lua 脚本在<b>真实 Redis</b> 上跑一遍。
 * <p>
 * <b>为什么必须真跑</b>：{@code RedisTokenQuotaServiceTest} 与 {@code RedisTokenQuotaConsistencyTest}
 * 都把 {@code ReactiveStringRedisTemplate} 打成 Mockito 桩，并在桩里用 Java 重写了一遍配额逻辑。
 * 那测的是「我理解的脚本行为」，不是脚本本身。脚本体写错（键拼错、TTL 没设、返回下标错位），
 * 桩照样通过——因为桩根本不读脚本文本。整个项目里 {@link RedisTokenQuotaService} 的三段
 * Lua 此前<b>一次都没被 Redis 执行过</b>。
 * <p>
 * 这里验四类只有真 Redis 才能验的事：
 * <ol>
 *   <li>脚本语法本身能否被 Redis 接受（写错直接 {@code ERR Error compiling script}）；</li>
 *   <li>返回值的形状与下标是否与服务层的解析一致（{@code [allowed, minuteUsed, dayUsed]}）；</li>
 *   <li>TTL 是否只在新键上设、结算与返还时是否保留；</li>
 *   <li>并发下原子性是否成立——桩里的 {@code synchronized} 块是假原子性，
 *       真 Redis 单线程执行 Lua 才是真原子性。</li>
 * </ol>
 * <p>
 * 无 Docker 时整类自动跳过（{@code disabledWithoutDocker = true}），不会把 CI 拖红。
 */
@Testcontainers(disabledWithoutDocker = true)
class RedisTokenQuotaLuaIntegrationTest {

    private static final int REDIS_PORT = 6379;

    private static final String TENANT = "tenant-lua";

    private static final String KEY_ID = "key-lua";

    private static final String APP_ID = "app-lua";

    /**
     * 用固定偏移的远端地址，让 {@code ip} 维度可预期。
     */
    private static final ServerHttpRequest HTTP_REQUEST = MockServerHttpRequest.post("/v1/chat/completions")
            .remoteAddress(new InetSocketAddress("127.0.0.1", 50000))
            .build();

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine"))
            .withExposedPorts(REDIS_PORT)
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));

    private static LettuceConnectionFactory connectionFactory;

    private static ReactiveStringRedisTemplate template;

    /**
     * 同步模板，只用来读原始 TTL。响应式模板把 -1 折成 0，区分不了「无 TTL」与「TTL 为 0」。
     */
    private static org.springframework.data.redis.core.StringRedisTemplate syncTemplate;

    private RedisTokenQuotaService service;

    private QuotaKeyGenerator quotaKeyGenerator;

    private AiGatewayProperties properties;

    @BeforeAll
    static void setUpRedis() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(REDIS_PORT));
        connectionFactory.afterPropertiesSet();
        template = new ReactiveStringRedisTemplate(connectionFactory);
        syncTemplate = new org.springframework.data.redis.core.StringRedisTemplate(connectionFactory);
        syncTemplate.afterPropertiesSet();
    }

    @AfterAll
    static void tearDownRedis() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void setUp() {
        template.execute(connection -> connection.serverCommands().flushDb()).blockLast();

        properties = new AiGatewayProperties();
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setDefaultTokenQuotaPerMinute(1000L);
        properties.getRateLimit().setDefaultTokenQuotaPerDay(10_000L);
        properties.getRateLimit().setMinTokenReserve(100L);

        quotaKeyGenerator = new QuotaKeyGenerator(properties);
        service = new RedisTokenQuotaService(template, new TokenEstimator(properties),
                quotaKeyGenerator, properties, Mockito.mock(AiGatewayMetricsRecorder.class));
    }

    /**
     * 常规预检：扣减三个窗口，回传预扣后的分钟与天用量，并给新键设上 TTL。
     * <p>
     * 断言返回值下标尤其重要：服务层按 {@code [0]=allowed / [1]=minute / [2]=day} 解析，
     * 脚本若改了返回顺序，限流响应头会把「剩余量」报成别的数字，而桩测完全看不出来。
     */
    @Test
    void preCheckShouldReserveAndReportAfterReserveUsage() {
        QuotaPreCheckContext context = service.preCheck(tenantContext(), HTTP_REQUEST,
                "openai", "gpt-4o-mini", request(90)).block();

        Assertions.assertNotNull(context);
        long reserved = context.getReservedTokens();
        Assertions.assertTrue(reserved > 0, "预扣量应大于 0");

        Assertions.assertEquals(reserved, context.getMinuteUsedAfterReserve(),
                "首次预扣后分钟用量应等于预扣量");
        Assertions.assertEquals(reserved, context.getDayUsedAfterReserve(),
                "首次预扣后天用量应等于预扣量");

        Assertions.assertEquals(String.valueOf(reserved), rawGet(context.getMinuteKey()));
        Assertions.assertEquals(String.valueOf(reserved), rawGet(context.getDayKey()));
        Assertions.assertEquals(String.valueOf(reserved), rawGet(context.getMonthKey()));

        // 新键必须带 TTL，否则配额永远不清零，租户用满一次就永久被限
        Assertions.assertTrue(ttlSeconds(context.getMinuteKey()) > 0, "分钟键必须带 TTL");
        Assertions.assertTrue(ttlSeconds(context.getDayKey()) > 86_400, "天键 TTL 应在一到两天之间");
        Assertions.assertTrue(ttlSeconds(context.getMonthKey()) > 86_400 * 30, "月键 TTL 应在 30 天以上");
    }

    /**
     * 第二次预检只累加，<b>不能</b>重置 TTL。
     * <p>
     * 脚本里那句 {@code if minuteNew == delta then EXPIRE} 就是干这个的。写成无条件 EXPIRE，
     * 窗口会随着每次请求往后滑动，变成「滑动窗口」——一直有流量的租户永远等不到配额重置。
     */
    @Test
    void repeatedPreCheckShouldAccumulateWithoutResettingTtl() {
        QuotaPreCheckContext first = service.preCheck(tenantContext(), HTTP_REQUEST,
                "openai", "gpt-4o-mini", request(90)).block();
        Assertions.assertNotNull(first);
        long reserved = first.getReservedTokens();

        long ttlBefore = ttlSeconds(first.getMinuteKey());
        Assertions.assertTrue(ttlBefore > 0);

        service.preCheck(tenantContext(), HTTP_REQUEST, "openai", "gpt-4o-mini", request(90)).block();

        Assertions.assertEquals(String.valueOf(reserved * 2), rawGet(first.getMinuteKey()),
                "第二次预检应累加到两倍预扣量");
        long ttlAfter = ttlSeconds(first.getMinuteKey());
        Assertions.assertTrue(ttlAfter <= ttlBefore,
                "TTL 必须单调递减，不能被第二次预检重置，实际 " + ttlBefore + " -> " + ttlAfter);
    }

    /**
     * 超额时拒绝，且<b>一点都不扣</b>。
     * <p>
     * 「拒绝但误扣」是最坏的一种：客户端拿到 429，配额还被吃掉一部分，
     * 重试几次就把租户彻底锁死。
     */
    @Test
    void preCheckShouldRejectWithoutDeductingWhenQuotaWouldExceed() {
        // 分钟配额 1000，每请求预扣 = maxTokens 900 + 最小预留，先打满一次
        properties.getRateLimit().setDefaultTokenQuotaPerMinute(1000L);
        QuotaPreCheckContext filled = service.preCheck(tenantContext(), HTTP_REQUEST,
                "openai", "gpt-4o-mini", request(800)).block();
        Assertions.assertNotNull(filled);
        String minuteKey = filled.getMinuteKey();
        String before = rawGet(minuteKey);

        AiGatewayClientException error = Assertions.assertThrows(AiGatewayClientException.class,
                () -> service.preCheck(tenantContext(), HTTP_REQUEST, "openai", "gpt-4o-mini", request(800)).block());

        Assertions.assertTrue(error.getMessage().contains("配额"),
                "拒绝原因应是配额不足，实际: " + error.getMessage());
        Assertions.assertEquals(before, rawGet(minuteKey),
                "被拒绝的请求不得扣减配额");
    }

    /**
     * 结算差值：实际用量高于预扣要补扣，低于预扣要返还，并回传结算后用量。
     */
    @Test
    void settleShouldApplyPositiveAndNegativeDelta() {
        QuotaPreCheckContext context = service.preCheck(tenantContext(), HTTP_REQUEST,
                "openai", "gpt-4o-mini", request(90)).block();
        Assertions.assertNotNull(context);
        long reserved = context.getReservedTokens();

        // 实际用得比预扣多：补扣
        RedisTokenQuotaService.QuotaSettleResult more = service
                .adjustByActualUsage(context, reserved + 500).block();
        Assertions.assertNotNull(more);
        Assertions.assertEquals(reserved + 500, more.minuteUsed(), "补扣后分钟用量应等于实际用量");
        Assertions.assertEquals(String.valueOf(reserved + 500), rawGet(context.getMinuteKey()));

        // 再来一次，实际用得比预扣少：返还
        QuotaPreCheckContext second = service.preCheck(tenantContext(), HTTP_REQUEST,
                "openai", "gpt-4o-mini", request(90)).block();
        Assertions.assertNotNull(second);
        long beforeSecond = Long.parseLong(rawGet(second.getMinuteKey()));

        RedisTokenQuotaService.QuotaSettleResult less = service.adjustByActualUsage(second, 10L).block();
        Assertions.assertNotNull(less);
        long refunded = beforeSecond - (second.getReservedTokens() - 10L);
        Assertions.assertEquals(refunded, less.minuteUsed(),
                "返还后分钟用量应为扣掉差额的结果");
    }

    /**
     * 结算时差值虽为正，但键已过期（分钟窗口只有 60 秒，慢请求会跨过窗口边界）。
     * <p>
     * 这里锁的是<b>当前实际行为</b>：键不存在时 TTL 为 -2，脚本走 {@code elseif updated > 0}
     * 分支，用 {@code SET} 建键但<b>不带过期时间</b>。结果是留下一个永不过期的分钟键。
     * 这个分支在桩测里完全不可见。断言保留它是为了让行为变更时能被发现，
     * 而不是宣称这是正确行为。
     */
    @Test
    void settleOnExpiredKeyShouldRecreateKeyWithoutTtl() {
        QuotaPreCheckContext context = service.preCheck(tenantContext(), HTTP_REQUEST,
                "openai", "gpt-4o-mini", request(90)).block();
        Assertions.assertNotNull(context);
        long reserved = context.getReservedTokens();

        // 手动删掉分钟键，模拟窗口过期
        template.delete(context.getMinuteKey()).block();
        Assertions.assertEquals(-2, ttlSeconds(context.getMinuteKey()), "删掉后 TTL 应为 -2（键不存在）");

        long actualUsage = reserved + 99;
        RedisTokenQuotaService.QuotaSettleResult result = service.adjustByActualUsage(context, actualUsage).block();
        Assertions.assertNotNull(result);

        Assertions.assertEquals(-1, ttlSeconds(context.getMinuteKey()),
                "键已过期时补扣会重建一个无 TTL 的键：当前实现如此，变更时须显式确认");
        Assertions.assertEquals(String.valueOf(actualUsage - reserved), rawGet(context.getMinuteKey()));
    }

    /**
     * 失败请求释放预扣：额度要还回去，且原 TTL 必须保留。
     * <p>
     * 不保留 TTL 会留下永不过期的键；不还回去则失败请求永久吃额度。
     */
    @Test
    void releaseShouldRefundAndKeepTtl() {
        QuotaPreCheckContext context = service.preCheck(tenantContext(), HTTP_REQUEST,
                "openai", "gpt-4o-mini", request(90)).block();
        Assertions.assertNotNull(context);
        long ttlBefore = ttlSeconds(context.getMinuteKey());

        service.release(context).block();

        Assertions.assertEquals("0", rawGet(context.getMinuteKey()), "释放后分钟用量应归零");
        Assertions.assertEquals("0", rawGet(context.getDayKey()));
        Assertions.assertEquals("0", rawGet(context.getMonthKey()));

        long ttlAfter = ttlSeconds(context.getMinuteKey());
        Assertions.assertTrue(ttlAfter > 0 && ttlAfter <= ttlBefore,
                "释放必须保留 TTL，实际 " + ttlBefore + " -> " + ttlAfter);
    }

    /**
     * 释放量大于当前值时夹到 0，不能出现负配额。
     * <p>
     * 负值会让后续预检永远通过，等于关掉了这个租户的限流。
     */
    @Test
    void releaseShouldClampAtZeroWhenRefundExceedsCurrent() {
        QuotaPreCheckContext context = service.preCheck(tenantContext(), HTTP_REQUEST,
                "openai", "gpt-4o-mini", request(90)).block();
        Assertions.assertNotNull(context);

        // 先把用量改小，再释放全量
        template.opsForValue().set(context.getMinuteKey(), "1").block();
        service.release(context).block();

        Assertions.assertEquals("0", rawGet(context.getMinuteKey()), "不得出现负配额");
    }

    /**
     * 真并发下的原子性。
     * <p>
     * 这一条是 Mockito 桩测<b>原理上无法覆盖</b>的：桩里那个 {@code synchronized} 块是测试自己
     * 编的原子性，而线上靠的是 Redis 单线程执行 Lua。这里 30 个线程同时预检，
     * 成功次数乘预扣量不得超过配额上限。
     */
    @Test
    void concurrentPreCheckShouldNeverOverReserve() throws Exception {
        // 每请求预扣多少由 TokenEstimator 决定（输入估算 + 最大输出），先实测一次拿到确切值，
        // 不靠猜：猜错了这条测试会因为「上限写错」而不是「并发出问题」变红
        long reservedPerRequest = service.preCheck(tenantContext(), HTTP_REQUEST,
                "openai", "gpt-4o-mini", request(100)).block().getReservedTokens();
        Assertions.assertTrue(reservedPerRequest > 0);

        long minuteQuota = 1000L;
        properties.getRateLimit().setDefaultTokenQuotaPerMinute(minuteQuota);
        template.execute(connection -> connection.serverCommands().flushDb()).blockLast();
        long maxSuccess = minuteQuota / reservedPerRequest;

        AiChatCompletionReqDTO tiny = request(100);

        int attempts = 30;
        ThreadPoolExecutor executor = (ThreadPoolExecutor) Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < attempts; i++) {
            futures.add(executor.submit(() -> {
                try {
                    start.await(5, TimeUnit.SECONDS);
                    service.preCheck(tenantContext(), HTTP_REQUEST, "openai", "gpt-4o-mini", tiny).block();
                    succeeded.incrementAndGet();
                } catch (AiGatewayClientException expectedOnOverQuota) {
                    // 超配额被拒属预期
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> future : futures) {
            future.get(30, TimeUnit.SECONDS);
        }
        executor.shutdown();

        Assertions.assertTrue(succeeded.get() > 0, "至少应有请求成功");
        Assertions.assertTrue(succeeded.get() <= maxSuccess,
                "成功次数 " + succeeded.get() + " 超过配额允许的 " + maxSuccess + " 次，说明预检不是原子的");
        Assertions.assertEquals(String.valueOf(succeeded.get() * reservedPerRequest), rawGet(minuteKeyOf()),
                "Redis 记录的总用量必须与成功次数一致");
    }

    // ---------------------------------------------------------------- 辅助

    /**
     * 与 {@link RedisTokenQuotaService} 同规则拼出分钟键。
     * <p>
     * 拼接规则在服务里是私有的，这里复制一份用于断言 Redis 里的真实值——
     * 拼错的话断言会红，等于顺带守住了键前缀。
     */
    private String minuteKeyOf() {
        String quotaKey = quotaKeyGenerator.build(tenantContext(), HTTP_REQUEST, "openai", "gpt-4o-mini");
        return "short-link:ai-gateway:quota:minute:" + quotaKey;
    }

    private TenantContext tenantContext() {
        return new TenantContext(TENANT, APP_ID, KEY_ID);
    }

    private AiChatCompletionReqDTO request(int maxTokens) {
        AiChatCompletionReqDTO request = new AiChatCompletionReqDTO();
        request.setModel("gpt-4o-mini");
        request.setMaxTokens(maxTokens);
        AiChatCompletionMessage message = new AiChatCompletionMessage();
        message.setRole("user");
        message.setContent("hello");
        request.setMessages(List.of(message));
        return request;
    }

    private String rawGet(String key) {
        return template.opsForValue().get(key).block();
    }

    /**
     * 原始 {@code TTL} 秒数，沿用 Redis 语义：-2 键不存在，-1 键存在但无过期时间。
     * <p>
     * 不用响应式的 {@code ReactiveRedisTemplate.getExpire}：它把结果折成 {@link Duration}，
     * 「没有 TTL」（原生 -1）和「TTL 为 0」在转换后分不开——实测这里返回的是 0。
     * 本条测试正是要区分这两种情况，所以另起一个同步模板直接拿原始整数。
     */
    private long ttlSeconds(String key) {
        Long ttl = syncTemplate.getExpire(key, TimeUnit.SECONDS);
        return ttl == null ? -2L : ttl;
    }
}
