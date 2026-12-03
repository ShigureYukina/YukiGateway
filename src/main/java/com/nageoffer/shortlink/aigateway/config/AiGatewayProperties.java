package com.nageoffer.shortlink.aigateway.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AI 网关配置门面：{@code short-link.ai-gateway.*} 的唯一绑定入口。
 * <p>
 * 四个体量较大的域（tenant / security / routing / sync）已拆到各自的属性组类，
 * 本类只保留字段声明与 yml 键位，键名逐字未变，注入点与调用方均不受影响。
 *
 * @see AiGatewayTenantProperties
 * @see AiGatewaySecurityProperties
 * @see AiGatewayRoutingProperties
 * @see AiGatewaySyncProperties
 * @see AiGatewayRuntimeConfigProperties
 */
@Data
@ConfigurationProperties(prefix = "short-link.ai-gateway")
public class AiGatewayProperties {

    @Valid
    private Upstream upstream = new Upstream();

    @Valid
    private TimeoutRetry timeoutRetry = new TimeoutRetry();

    @Valid
    private Plugin plugin = new Plugin();

    @Valid
    private RateLimit rateLimit = new RateLimit();

    @Valid
    private Cache cache = new Cache();

    @Valid
    private Safety safety = new Safety();

    @Valid
    private Observability observability = new Observability();

    @Valid
    private AiGatewayRoutingProperties routing = new AiGatewayRoutingProperties();

    @Valid
    private AiGatewaySecurityProperties security = new AiGatewaySecurityProperties();

    @Valid
    private AiGatewayTenantProperties tenant = new AiGatewayTenantProperties();

    /**
     * 上游元数据同步：模型价格与模型清单。
     */
    @Valid
    private AiGatewaySyncProperties sync = new AiGatewaySyncProperties();

    /**
     * 运行时配置中心：把控制台能改的那几个域落库并同步到所有实例。
     */
    @Valid
    private AiGatewayRuntimeConfigProperties runtimeConfig = new AiGatewayRuntimeConfigProperties();

    /**
     * 主动探测：定时探活各渠道，连续失败自动禁用、恢复后自动放回候选集。
     */
    @Valid
    private AiGatewayProbeProperties probe = new AiGatewayProbeProperties();

    @Data
    public static class Upstream {

        @NotBlank
        private String defaultProvider = "openai";

        private Map<String, String> providerBaseUrl = new HashMap<>();

        /**
         * 各 provider 的聊天补全路径。缺省回退到 /v1/chat/completions；
         * Claude 等非 OpenAI 协议的上游需要显式配置（如 /v1/messages）。
         */
        private Map<String, String> providerChatPath = new HashMap<>();

        /**
         * 平台级上游凭证，key 为 provider。租户级 BYOK 未命中时回退到此处。
         */
        private Map<String, ProviderCredential> providerCredentials = new HashMap<>();

        private Map<String, String> modelAlias = new HashMap<>();

        /**
         * Key 池运行状态的跨实例同步。
         * <p>
         * 默认关闭：单实例部署不需要它，开着只会白多一次 Redis 往返。
         * 多实例部署时打开，各实例才能知道"别的实例已经把这把 Key 关进冷却了"，
         * 否则 N 个实例会各自撞一遍同一把坏 Key，代价是 N 倍的失败请求。
         */
        @Valid
        private KeyPoolSync keyPoolSync = new KeyPoolSync();

        /**
         * 出站连接池上限（每实例）。
         * <p>
         * 不配时用的是 Reactor Netty 的默认值 {@code max(CPU 核数 * 2, 16)}——两核容器只有 16 个，
         * 并发稍微一过就排队，排队超时会被熔断器记成上游失败。上游是 LLM，
         * 一次调用占住连接几十秒，这个数必须按<b>并发调用数</b>估算，不能按核数。
         * <p>
         * 估算方式：峰值并发 × 1.2（留余量）。256 覆盖单实例 200 并发的 LLM 调用场景。
         */
        private int maxConnections = 256;

        /**
         * 从连接池取连接的最长等待。超过即快速失败，而不是无限排队。
         * <p>
         * 这个值要明显小于 read-timeout（60s）：等到 60 秒才放弃，客户端早已超时，
         * 期间还白占着一条下游连接。
         */
        private long pendingAcquireTimeoutMillis = 10_000L;

        /**
         * 限速检查（渠道 RPM）的最长等待，超过即放行。
         * <p>
         * 为什么必须有这个超时：限速是保护手段，它自己不能变成故障源。Redis 不可达时，
         * Lettuce 每次连接尝试要 5s、重试三次就是 15s——实测冷启动后前三个请求分别
         * 等 15s / 10s / 5s 才失败放行，期间客户端一直挂着。
         * <p>
         * 取 500ms：正常 Redis INCR 是亚毫秒级，500ms 已宽松两个数量级；
         * 它只判断"这一分钟还能不能调"，判不出来时放行比让用户等 15s 更合适。
         */
        private Duration rateLimitCheckTimeout = Duration.ofMillis(500);
    }

    /**
     * Key 池状态的跨实例同步配置。
     */
    @Data
    public static class KeyPoolSync {

        private boolean enabled = false;

        /**
         * 从 Redis 拉取远端状态的间隔。
         * <p>
         * 这个值直接决定"别的实例刚冷却了这把 Key，本实例多久之后才知道"。
         * 取 2 秒是折中：再短就变成给 Redis 打心跳，再长则一致窗口太宽，
         * 期间本实例仍可能选中那把坏 Key。窗口内多撞一次是可以接受的——
         * 真正要避免的是"永远不知道"。
         */
        private Duration pullInterval = Duration.ofSeconds(2);

        /**
         * 本地状态写入 Redis 的保留时长，需明显大于冷却时长（60s），
         * 否则键先过期、远端仍以为没事。
         */
        private Duration stateTtl = Duration.ofMinutes(10);
    }

    /**
     * 渠道 Key 池里的一把 Key。
     */
    @Data
    public static class ProviderApiKey {

        /**
         * 可选标识，缺省按序号生成；只用于日志与熔断状态追踪，不会发给上游。
         */
        private String keyId;

        private String apiKey;

        /**
         * 权重，越大被选中的概率越高。
         */
        private Integer weight = 1;

        private boolean enabled = true;
    }

    /**
     * 上游凭证与鉴权方式。网关据此替换请求头，客户端传入的 Authorization 不再透传给上游。
     */
    @Data
    public static class ProviderCredential {

        /**
         * 上游 API Key。
         */
        private String apiKey;

        /**
         * 承载凭证的请求头，例如 Authorization / x-api-key。
         */
        private String authHeader = "Authorization";

        /**
         * 认证 scheme，例如 Bearer；留空表示直接放置原始 Key。
         */
        private String authScheme = "Bearer";

        /**
         * 上游要求的附加请求头，例如 anthropic-version。
         */
        private Map<String, String> extraHeaders = new HashMap<>();

        private boolean enabled = true;

        /**
         * Key 池：同一渠道可以配多把 Key 轮换使用。
         * <p>
         * 留空时继续用上面的 {@code apiKey}（保持单 Key 配置兼容）；
         * 一旦配置了池，就以池为准——两处都写只会让人分不清哪把真正生效。
         */
        private List<ProviderApiKey> apiKeys = new ArrayList<>();

        /**
         * 渠道级每分钟请求上限（RPM），null 或 &le;0 表示不限。
         * <p>
         * 超限按"该通道暂时不可用"处理：回退链会换一条通道继续，
         * 所有通道都被限住才把 429 返回给客户端。
         */
        private Integer rpmLimit;
    }

    @Data
    public static class TimeoutRetry {

        private Duration connectTimeout = Duration.ofSeconds(5);

        private Duration readTimeout = Duration.ofSeconds(60);

        private Integer maxRetries = 1;

        private Set<Integer> retryStatusCodes = new HashSet<>(Set.of(429, 500, 502, 503, 504));

        private Map<String, RoutePolicy> routePolicy = new HashMap<>();
    }

    @Data
    public static class RoutePolicy {

        private Duration requestTimeout;

        private Integer maxRetries;

        private Set<Integer> retryStatusCodes = new HashSet<>();
    }

    @Data
    public static class Plugin {

        private boolean enabled = true;

        private Map<String, Boolean> pluginEnabledMap = new HashMap<>();

        /**
         * 全局插件启用列表，按声明顺序
         */
        private List<String> globalPlugins = new ArrayList<>();

        /**
         * 路由级插件：key 可为 provider 或 provider:model
         */
        private Map<String, List<String>> routePlugins = new HashMap<>();
    }

    @Data
    public static class RateLimit {

        private boolean enabled = false;

        private Long defaultTokenQuotaPerMinute = 60000L;

        private Long defaultTokenQuotaPerDay = 1000000L;

        private Long minTokenReserve = 128L;

        /**
         * 配额超限时返回给客户端的 Retry-After 秒数。
         */
        private Long quotaRetryAfterSeconds = 60L;

        // 默认只留 ip：userId/consumer 维度已改取服务端身份（keyId/appId，本就在键前缀里），
        // 客户端头里的同名维度是可伪造的，不再默认参与配额身份
        private List<String> keyDimensions = new ArrayList<>(List.of("ip"));

        /**
         * Token 配额预检的最长等待，超过即<b>按放行处理</b>。
         * <p>
         * 与 {@code upstream.rate-limit-check-timeout} 同一个理由：配额预检在请求主链路上，
         * 它自己不能变成故障源。Redis 不可达时 Lettuce 每次连接尝试 5s、重试三次 15s，
         * 期间请求一直挂着，客户端先超时。预检判不出来时放行，事后结算仍会按实际用量回写。
         * <p>
         * 取 800ms：比渠道限速的 500ms 略宽——预检是一条 Lua 脚本（三键三配额），
         * 比单次 INCR 重，但仍远小于任何用户可感知的等待。
         */
        private Duration quotaCheckTimeout = Duration.ofMillis(800);
    }

    @Data
    public static class Cache {

        private boolean enabled = false;

        private Duration ttl = Duration.ofMinutes(2);

        private boolean semanticCacheEnabled = false;

        /**
         * 语义缓存相似度阈值，使用 trigram Jaccard 计算。
         */
        private Double semanticSimilarityThreshold = 0.85D;

        /**
         * 语义缓存索引最大条目数，超出后按写入时间裁剪最旧条目，避免 ZSet 无界增长。
         */
        private Integer semanticIndexMaxEntries = 1000;

        /**
         * 参与语义索引的单条文本最大字符数，超长截断。
         */
        private Integer semanticIndexMaxContentLength = 2048;

        /**
         * 缓存查询（精确缓存 + 语义缓存）的最长等待，超过即<b>当作未命中</b>走上游。
         * <p>
         * 缓存是加速手段，查不到就是没命中，不能让 Redis 慢拖住整个请求。
         * 语义缓存在弹性线程池里跑同步客户端，这个超时同样覆盖它。
         * <p>
         * 取 300ms：Redis GET 是亚毫秒级，300ms 已宽松三个数量级；超时后回落上游，
         * 用户只是少了这次加速，不会多等。
         */
        private Duration lookupTimeout = Duration.ofMillis(300);
    }

    @Data
    public static class Safety {

        private boolean enabled = false;

        /**
         * 安全规则沙箱端点开关：控制 {@code POST /v1/safety/sandbox/check}。
         * <p>
         * 默认关闭。它是调规则时用的调试工具，会把当前生效的 blockedWords /
         * promptInjection / pii 规则原样吐给调用方——等于公开「怎么绕过这层防护」。
         * 与 {@link #enabled} 无关：安全过滤开着的时候沙箱也可以关着。
         */
        private boolean sandboxEnabled = false;

        /**
         * 输入阶段策略：intercept / audit
         */
        private String inputStrategy = "intercept";

        private String outputStrategy = "intercept";

        private Set<String> blockedWords = new HashSet<>();

        /**
         * Prompt Injection 检测规则（子串匹配，忽略大小写）
         */
        private List<String> promptInjectionPatterns = new ArrayList<>(List.of(
                "ignore previous instructions",
                "system prompt",
                "reveal hidden instructions",
                "绕过",
                "忽略以上"
        ));

        /**
         * PII 检测正则（命中后按策略拦截/脱敏）
         */
        private List<String> piiPatterns = new ArrayList<>(List.of(
                "\\b1\\d{10}\\b",
                "\\b[0-9]{17}[0-9Xx]\\b",
                "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"
        ));

        private String redactMask = "***";
    }

    @Data
    public static class Observability {

        /**
         * 是否启用 tenant 维度 Prometheus 指标。
         */
        private boolean tenantMetricsEnabled = true;

        /**
         * 是否启用 tenant cache 事件指标。
         */
        private boolean cacheEventMetricsEnabled = true;

        /**
         * 是否启用 tenant quota 事件指标。
         */
        private boolean quotaEventMetricsEnabled = true;

        /**
         * 是否启用链路留痕。
         * <p>
         * 默认关闭：span 只做进程内记账，没有任何导出端，开着等于每个请求白分配一个 map。
         * 真接了导出端再打开。
         */
        private boolean tracingEnabled = false;

        /**
         * 是否开启实时请求链路事件（SSE 看板）。
         * <p>
         * 关闭后埋点直接短路，连事件对象都不构造。
         */
        private boolean traceStreamEnabled = true;

        /**
         * 实时链路保留的最近事件条数，供页面首屏加载。
         */
        private int traceRecentLimit = 200;

        private Map<String, ModelPrice> modelPrice = new HashMap<>();
    }

    @Data
    public static class ModelPrice {

        /**
         * 每 1K 输入 token 单价
         */
        private Double inputPer1k = 0D;

        /**
         * 每 1K 输出 token 单价
         */
        private Double outputPer1k = 0D;
    }
}
