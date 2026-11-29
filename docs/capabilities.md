# 能力清单与代码位置对照

README 的「能力一览」是给读者判断"这项目能干什么"的；本文回答"每一条落在哪个文件、哪个方法"。

约定：

- 路径相对 `src/main/java/com/nageoffer/shortlink/aigateway/`，为省版面统一省略此前缀。
- 行号对应提交 `01155f2`。行号会随改动漂移，**类名与方法名才是指路的锚点**，行号只用于快速跳转。
- 「入口」列给的是最短调用路径，不是全部调用点。

---

## 1. 协议入口

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| OpenAI 兼容 `POST /v1/chat/completions` | `controller/AiGatewayController.java:42` | 非流式 `service/AiGatewayService.java:95 chatCompletion`；流式 `:197 streamChatCompletion` |
| Anthropic Messages `POST /v1/messages` | `controller/AiNativeProtocolController.java:71` | 请求体在 `protocol/anthropic/` 下转换，复用同一条治理链路；`count_tokens` 在 `:98` |
| OpenAI Responses `POST /v1/responses` | `controller/AiNativeProtocolController.java:113` | `protocol/responses/` |
| 错误体按各自协议返回 | — | `controller/AiGatewayExceptionHandler.java`（233 行，全局 `@ControllerAdvice`） |
| 模型清单 `GET /v1/models` | `controller/AiModelsController.java:53` | `resolveAvailableModels`（`:72`）按调用凭证过滤，不是平台全量 |
| 字段透传 | — | `dto/AiChatCompletionReqDTO` + `adapter/*` 的 `toUpstreamRequest` |

## 2. 路由

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| 静态 / 动态 / A-B / 别名 | `routing/RoutingPlanResolver.java:41 resolve` | 别名 `routing/ModelAliasResolver.java`；策略 `routing/ProviderRoutingService.java` |
| 健康评分（成功率 40 / 延迟 30 / 成本 30） | `routing/ProviderHealthScoreService.java:63 getProviderScores` | 回灌 `:109 recordProviderMetrics`，异步入口 `:137` |
| 通道组与五种负载均衡 | `routing/ProviderGroupService.java:158 selectForModel` | 策略表在 `:73` 的 `ORDERINGS`，分派在 `:328`（查表而非 switch，加第六种策略只加一条） |
| 组内成员互为降级 | 同上 | `orderedMembers`（`:176`）按策略排序后整队返回 |

## 3. 渠道 Key 池与限速

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| 多 Key 加权轮换 | `governance/ProviderKeyPoolService.java:94 select` | 加权挑选 `:259 weightedPick` |
| 连续失败冷却 60s | 同上 | 常量 `:44 COOLDOWN_MILLIS = 60_000L`；`:191 reportFailure` 置冷却，`:165 reportSuccess` 恢复。全冷却时仍返回一把（`:147`），宁可冒险也不判死整条渠道 |
| 冷却状态跨实例同步 | `governance/KeyPoolStateSyncService.java` | `publish` 推 Redis、`pullInterval` 拉回；试探名额用 `SET NX` 争抢。**默认关闭**，单实例多一次往返无收益 |
| 渠道级 RPM | `governance/ProviderRateLimitService.java:52 tryAcquire` | 未配置 `rpm-limit` 时直接放行，零 Redis 调用（`:20` 注释） |

## 4. 配额与结算

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| 三窗口（分 / 天 / 月）预扣 | `governance/RedisTokenQuotaService.java:197 preCheck` | Lua 脚本原子预扣，键由 `governance/QuotaKeyGenerator.java` 生成 |
| 按实际用量结算 | `:259 adjustByActualUsage` | 返回 `QuotaSettleResult`（`:297`） |
| 失败 / 取消退还预扣 | `:306 release` | 调用点在 `service/AiGatewayService.java` 的 `doOnError` / `doOnCancel` |
| 流式用量提取 | `governance/UsageExtractor.java` + `StreamUsageCollector.java:46` | 末块必须带 usage，否则只能按预扣落账 |
| 限流响应头 | `governance/RateLimitHeaderService.java` | 必须在响应提交前落好，故在预扣时算、结算时回填 |

## 5. 缓存

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| 精确 Hash 命中 | `service/AiCacheFacade.java:75 load` | `governance/RedisResponseCacheService.java`（34 行） |
| 语义相似（Trigram Jaccard，阈值默认 0.85） | 同上 | `governance/RedisSemanticCacheService.java:40 find` / `:82 put`；阈值 `config/AiGatewayProperties.java:297` |
| 命中记账三处一致 | `service/AiCacheFacade.java` 私有 `recordHit` | 进程内统计 + 租户聚合 + 调用明细收在门面内部，分散会重演"cacheHit 记到了但调用列表没有" |

## 6. 韧性

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| 超时 / 重试 / Fallback / 熔断 | `service/UpstreamCallExecutor.java:98 callWithFallback` | 流式 `:145 callStreamWithFallback`。两者刻意同处一类：拆开会让重试/熔断/超时的装配出现第二份拷贝 |
| 熔断实例 | — | `provider-openai`、`provider-claude`（Resilience4j） |

## 7. 安全

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| 数据面鉴权 | `security/ApiKeyAuthService.java` | `tenant.enabled=false` 时不校验，启动日志告警 |
| 管理面鉴权 + 角色 | `security/ConsoleAuthService.java` | `authenticate` / `assertWriteAllowed`；令牌 `security/JwtTokenService.java` |
| 输入输出拦截、PII 脱敏 | `governance/AiSafetyGuard.java:33 verifyInput` | 输出处理 `:73 processOutput` |
| 出站 SSRF 校验 | `upstream/OutboundUrlValidator.java:86 requireSafe` | 拒绝非 http(s)、userinfo、云元数据主机、私网/回环/链路本地/CGNAT。**校验在解析时，连接时 Netty 会重解析，存在 DNS rebinding 残余风险** |
| 凭证加密存储 | `crypto/AesGcmSecretCipher.java` | AES-GCM；主密钥 `crypto/MasterKey.java`；掩码 `persistence/service/ProviderCredentialService.java` |
| 审计 | `audit/AuditLogService.java` | 管理面每个写端点一条；`controller/AiTenantConfigController.java:308 audited(...)` 是统一包装点 |

## 8. 上游凭证与 BYOK

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| 平台级凭证 + 租户自带 Key | `persistence/service/ProviderCredentialService.java` | 租户级优先于平台级；`persistence/service/ProviderCredentialLookup.java` 负责兜底读 yml |
| DB / yml 双轨 | `controller/AiTenantConfigController.java` | 控制器仅在 `tenant.persistence.enabled=true` 时注册，否则路径 404 |
| 客户端 Authorization 不透传 | `governance/UpstreamCredentialService.java:64` | 按 `authHeader` / `authScheme` 注入网关注入的凭证，客户端传来的 Authorization 不转发 |

## 9. 元数据同步

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| 价格同步（models.dev） | `sync/ModelPriceSyncService.java:105 syncNow` | 状态 `:151 status`；分层「人工覆盖 → yml → 自动同步」 |
| 模型发现（各渠道 `/v1/models`） | `sync/ModelCatalogSyncService.java` | 探测 `sync/UpstreamModelProbe.java`、解析 `sync/UpstreamMetadataParser.java` |
| 定时触发 | `sync/GatewaySyncScheduler.java`（57 行） | 手动入口 `controller/AiSyncTriggerController.java` |

## 10. 可观测性

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| Prometheus 指标 | `/actuator/prometheus` | `observability/AiGatewayMetricsRecorder.java:82 recordCall`、`:172 recordTenantQuotaEvent` |
| 实时链路 SSE | `controller/AiTraceController.java:36 stream` | 总线 `observability/AiRequestTraceBus.java`（88 行），发布 `RequestTracePublisher.java`（52 行）；无人订阅直接短路 |
| 最近链路 | `controller/AiTraceController.java:47 recent` | — |
| 账单导出 | `controller/AiBillingController.java:36 export` | `observability/BillingExportService.java`，单次最多导 31 天（`:21`）；明细 TTL 7 天见 `observability/AiGatewayMetricsKeys.java:81 CALL_TTL` |
| 访问日志（JSON 单行） | — | `web/AccessLogWebFilter.java`（120 行）；同包的 `GatewayResponseHeaderWebFilter` 负责 requestId 与限流头 |

## 11. 渠道主动探测

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| 定时探测 | `probe/ChannelProbeScheduler.java`（48 行） | 核心 `probe/ChannelProbeService.java:98 probeAll` |
| 单条探测 / 人工开关 | `:142 probeOne` / `:151 setManualDisabled` | 三个"不可用"来源并列而非合并：`staticDisabled`（yml）、`manualDisabled`（控制台）、`down`（探测结论） |
| 429 与"没配 Key"不计失败 | — | 计入 `lastProbe.inconclusive`，否则会把完好渠道关掉 |
| 多实例三层去重 | — | 本实例标记 + Redis `SET NX PX` + SQL 条件更新；第三层才是必需的 |
| 管理端点 | `controller/AiChannelHealthController.java`（220 行） | `GET` 列表、`POST /reload`、`POST /probe`、`POST /{provider}` 人工启停 |

## 12. 运行时配置

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| 六个治理域热更新 | `runtime/RuntimeConfigService.java:288 行` | 真源是 MySQL `runtime_config`，跨实例靠 Redis 版本号轮询（`RuntimeConfigPoller.java`，114 行） |
| 写入口（内存先生效、落库失败回滚） | `runtime/RuntimeConfigPublisher.java:52 save` | 失败回滚 `:64` → `RuntimeConfigService.rollback` |
| 域快照映射 | `runtime/RuntimeConfigSupport.java`（383 行） | `extract`（`:43`）/ `apply`（`:59`），逐字段 set；库缺键保持 yml 原值 |
| kill-switch | 同上 `:80 securityForceEnabled` | `AI_GATEWAY_SECURITY_FORCE_ENABLED`。存在的原因：库里写着 `enabled=true` 但重启时 DB 不可用 → 回落到 yml 的 `false` → 管理面静默裸奔 |
| 管理端点 | `controller/AiRuntimeConfigController.java`（87 行） | `/v1/runtime-config/**` |

## 13. 插件

| 能力 | 入口 | 实现 |
| --- | --- | --- |
| 请求前 / 响应后插件链 | `plugin/PluginChainService.java:23 executeBeforeRequest` | 响应后 `:29 executeAfterResponse`；接口 `plugin/AiGatewayPlugin.java` |
| 开关 | — | `plugin.enabled-map`，运行时可在控制台改 |

## 14. 数据面端点总表

| 方法 | 路径 | 控制器 |
| --- | --- | --- |
| POST | `/v1/chat/completions` | `AiGatewayController:42` |
| POST | `/v1/messages` | `AiNativeProtocolController:71` |
| POST | `/v1/messages/count_tokens` | `AiNativeProtocolController:98` |
| POST | `/v1/responses` | `AiNativeProtocolController:113` |
| GET | `/v1/models` | `AiModelsController:53` |

管理面端点（21 个控制器）的完整清单不在此处维护，以 `/v3/api-docs`（springdoc）为准。

## 15. 已知悬空项

对照时如果找不到实现，先看这里，别当成漏写：

| 项 | 状态 |
| --- | --- |
| `ai_call_record` 表 | 已建但**无任何代码写入**，恒为空。明细只进 Redis，保留 7 天。留给"明细落关系库做长周期留存" |
| 出站连接期 DNS 过滤 | 未做。校验在解析时，存在 DNS rebinding 残余风险 |
| 跨供应商回退压测 | 未覆盖 |
| `key-pool-sync` | 有实现，但默认关闭，且无端到端验证记录 |
