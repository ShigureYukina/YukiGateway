# 可观测性与稳定性

- **Prometheus 指标**：`/actuator/prometheus`
  - 看板：`docker compose up -d` 会一并起 Prometheus（:9090）与 Grafana（:3000，`admin`/`admin`，仅本地）；
    数据源与看板自动 provision，覆盖租户请求/时延/Token/成本/配额/缓存与 JVM。指标契约与单位约定
    （时延导出值为秒）以 `/actuator/prometheus` 实际输出为准
- **健康检查**：`/actuator/health`
- **调用明细存放位置**：每请求的调用记录只进 Redis（`AiGatewayMetricsRecorder` 的 Lua 脚本写入，
  账单导出 `/v1/billing/export` 也从 Redis 读，保留 7 天）。迁移脚本里另建了 `ai_call_record` 表，
  但当前版本**没有任何代码写它**，它恒为空——这是留给「明细落关系库做长周期留存」的位置，
  不是故障，别照着它排查「调用记录丢了」
- **响应头**：所有响应带 `X-Request-Id`；配额超限额外带 `Retry-After`；
  开启限流后，模型调用响应带 `x-ratelimit-limit-tokens` / `x-ratelimit-remaining-tokens`（含 `-day` 变体）
- **错误体**：OpenAI 兼容 `{"error":{"message","type","code","param"}}`，官方 SDK 可直接分类与重试
- **非 OpenAI 协议上游**：通过 `upstream.provider-chat-path` 声明补全路径（如 Claude 的 `/v1/messages`）
- **熔断实例**：`provider-openai`、`provider-claude`
- **Provider 健康评分**：`GET /v1/routing/health?model=xxx`
  - 评分公式：`成功率×40 + (1-归一化延迟)×30 + (1-归一化成本)×30`
  - 支持策略：`static` / `dynamic` / `cost-optimized` / `latency-optimized`
- **渠道主动探测（可用性开关）**：`GET /v1/routing/channels/health` 查看每条渠道的探测计数与不可用原因；
  `POST /v1/routing/channels/health/probe` 立即探一轮，`POST /v1/routing/channels/health/{provider}`
  人工启用/禁用。三个"不可用"来源是**并列**的独立字段而不是一个合并状态：
  `staticDisabled`（yml `probe.channel-enabled.<p>=false`，跟着发布走）、
  `manualDisabled`（控制台临时动作）、`down`（探测结论），另有一个中文 `reason` 供控制台直接展示。
  - 周期与阈值：`short-link.ai-gateway.probe.*`，默认 5 分钟一轮、连败 3 次禁用、冷却 5 分钟后连成 2 次恢复；
    `AI_GATEWAY_PROBE_ENABLED=false` 可整体关掉（关掉后只能靠人工开关维护）
  - **限流（429）与"没配 Key"不计入失败计数**：前者说明渠道是活的，后者是配置没补齐，
    算成失败会把一个完好的渠道关掉，还要多等一个冷却周期才能回来（在 `lastProbe.inconclusive` 里单独计数）
  - 多实例三层去重：本实例标记 + Redis `SET NX PX` + SQL 条件更新。**第三层才是必需的**
    （保证并发下只有一次状态迁移成功），前两层只是省上游请求；Redis 不可用时降级为各自探测
  - 与 `GET /v1/routing/health` 的区别：那个是**健康评分**（成功率/延迟/成本加权，用于动态路由排序），
    这个是**可用性开关**（连败直接踢出候选集，冷却后自动放回）
- **语义缓存**：Trigram Jaccard 相似度匹配，阈值可配置（默认 0.85）
- **实时请求链路**：`GET /v1/trace/stream`（SSE，含 20s 心跳）+ `GET /v1/trace/recent`；
  控制台「实时链路」页按 requestId 分组画时间线。埋点开关 `observability.trace-stream-enabled`，
  关闭或无人订阅时直接短路，不产生事件对象
- **原生协议入口**：`POST /v1/messages`（stream=true 返回 `message_start/content_block_delta/message_stop` 事件流）、
  `POST /v1/messages/count_tokens`、`POST /v1/responses`（stream=true 返回 `response.output_text.delta` 等事件）
- **Key 池与渠道限速**：`provider-credentials.<provider>.api-keys`（或 `provider_credential_key` 表）配多 Key，
  `rpm-limit` 配渠道 RPM；两者都在未配置时保持原行为
- **Key 池冷却状态跨实例同步**：`upstream.key-pool-sync.enabled=true` 打开。
  单实例部署保持关闭（开着只多一次 Redis 往返）；多实例部署打开后，
  某实例把一把 Key 关进冷却，其他实例最迟一个 `pull-interval`（默认 2s）就能知道。
  试探名额用 Redis `SET NX` 争抢，N 个实例在冷却到期时合起来也只放一个试探请求，
  不会各自撞一遍。Redis 不可用时降级为各实例独立判断——这个方向刻意选「失败放行」，
  否则一次抖动会让所有冷却中的 Key 永远等不到复活
- **元数据同步状态**：`GET /v1/sync/status` 暴露开关、上次成功时间与失败原因；
  `POST /v1/sync/prices` / `/v1/sync/models` / `/v1/sync/all` 可手动触发
