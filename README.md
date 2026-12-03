# Shortlink AI Gateway

<div align="center">

![Java](https://img.shields.io/badge/Java-17-3A75B0?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3.2-6DB33F?logo=springboot&logoColor=white)
![WebFlux](https://img.shields.io/badge/Spring-WebFlux-00A3E0)
![Build](https://img.shields.io/badge/Build-Maven-C71A36?logo=apachemaven&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-Enabled-DC382D?logo=redis&logoColor=white)

</div>

一个面向 LLM 接入场景的统一 AI 网关，基于 **Spring Boot 3 + WebFlux** 构建，对外提供 **OpenAI 兼容接口**，对内支持多 Provider 路由、流式透传、配额治理与韧性保护。

> 早期 commit message 里的吞吐数字（如 1.3k → 11.5k RPS）来自与权威基线不同的测量条件，
> 本仓库与简历均不引用该口径；权威压测数据与口径为本机存档，未随仓库分发。

---

## 三分钟跑起来

```bash
cp .env.example .env           # 一键全栈前必做：AI_GATEWAY_DB_PASSWORD 缺失时 compose 直接报错
docker compose up -d redis     # 只起依赖；要全栈（含 MySQL + Prometheus + Grafana）用 docker compose up -d
mvn spring-boot:run            # 默认 8010 端口，不需要传 profile
```

控制台 <http://127.0.0.1:8010/gateway-console/index.html>（默认 `admin` / `admin123456`，仅本地）。
详细步骤、依赖降级矩阵、MySQL 接入与 prod 部署见 **[docs/setup.md](docs/setup.md)**。

---

## 能力一览

| 能力模块 | 说明 |
| --- | --- |
| OpenAI 兼容入口 | 暴露 `/v1/chat/completions`，支持流式（SSE）与非流式 |
| 原生协议入口 | `/v1/messages`（Anthropic Messages，含 `count_tokens`）与 `/v1/responses`（OpenAI Responses）；错误体按各自协议返回，内部复用同一条治理链路 |
| 多 Provider 路由 | 静态路由 / 动态路由（成本优化 / 延迟优化）/ A/B 灰度 / 模型别名映射 |
| 通道组与负载均衡 | 多个 provider 组成一组并绑定模型，组内可选 **优先级降级 / 轮询 / 随机 / 加权 / 动态健康分** 五种策略；组内成员天然互为降级通道 |
| 智能路由 | 基于健康评分的动态路由：成功率 40% + 延迟 30% + 成本 30%，每次调用结果回灌健康分 |
| 渠道 Key 池 | 同一渠道多把 Key 加权轮换；连续失败达阈值自动冷却 60s 并把流量切到次优 Key，失败被隔离在「一把钥匙」而不是整个渠道 |
| 渠道级限速 | `rpm-limit` 按分钟定窗计数（Redis 跨实例一致），超限当作「通道暂不可用」触发回退，全部被限才返回 429；未配置时零开销 |
| 配额体系 | 基于 Redis 的 token 配额台账，三窗口（分 / 天 / 月）记账 |
| 流式用量结算 | 流式请求按上游回传 usage 结算 token 配额与成本；失败与客户端取消自动退还预扣 |
| 韧性治理 | 超时、重试、Fallback、Resilience4j 熔断 |
| 缓存 | 精确 Hash 命中 + Trigram Jaccard 语义相似（阈值可配，默认 0.85） |
| 安全拦截 | 输入输出安全策略、Prompt Injection 检测、PII 脱敏、出站 SSRF 校验 |
| 上游凭证与 BYOK | 平台级凭证 + 租户自带 Key，DB / yml 双轨；客户端 Authorization 只用于平台鉴权，不再透传上游 |
| 错误契约对齐 | 错误体为 OpenAI `error.type / error.code` 形状，流内错误转错误帧并补 `[DONE]`，不再硬断流 |
| 元数据自动同步 | 定时从 models.dev 拉模型价格、从各渠道 `/v1/models` 发现模型；价格按 **人工覆盖 → yml → 自动同步** 分层，自动值永远盖不住手写值 |
| 实时请求链路 | SSE 推送每一跳（route → cache → quota → upstream → first-token → 收尾），控制台可视化；无人订阅时零开销 |
| 插件化扩展 | 请求前 / 响应后插件链机制 |

---

## 技术栈

- **Language**: Java 17
- **Framework**: Spring Boot 3.3.2, Spring WebFlux + WebClient（网关为自研转发层，未使用 Spring Cloud Gateway 路由）
- **Data & Cache**: Redis, R2DBC(MySQL，可选)
- **Observability**: Micrometer, Prometheus
- **Test**: JUnit 5, Reactor Test, Testcontainers（Redis）；`@Tag("slow")` 划分快档 / 全量档
- **Build**: Maven, Docker（多阶段镜像）

---

## 架构

```mermaid
flowchart LR
    C[Client / SDK] --> G[/OpenAI Compatible API<br/>/v1/chat/completions/]
    G --> R[Routing & Alias Mapping]
    R --> P1[Provider A]
    R --> P2[Provider B]
    G --> GOV[Quota / Cache / Security / Plugins]
    G --> OBS[Metrics / Health / Circuit Breaker]
```

核心启动类：`src/main/java/com/nageoffer/shortlink/aigateway/AiGatewayApplication.java`

199 个主类、20723 行；117 个测试类、18120 行（测试与主代码比 0.87:1）。按职责分包：

| 包 | 行数 | 职责 |
| --- | ---: | --- |
| `governance` | 2529 | Key 池、配额、限流、缓存治理 |
| `controller` | 2373 | 管理面与数据面端点 |
| `config` | 1969 | 配置属性、参数解析、运行时快照映射 |
| `routing` | 1870 | 通道组、健康分、路由策略 |
| `persistence` | 1695 | 租户配置与凭证读写 |
| `service` | 1169 | 请求编排、缓存门面 |
| `observability` | 1139 | 指标、追踪、账单 |
| `protocol` | 1866 | Anthropic Messages 1132 / OpenAI Responses 734 |
| `runtime` | 1064 | 配置热更新 |

三处刻意做过的拆分，各自解决一个具体问题：

- **`ProviderCredentialService`**：凭证是所有租户资源里唯一带密文语义的，加解密与掩码逻辑不再和纯 CRUD 混在一个类里；
- **`AiCacheFacade`**：缓存对外只有「能不能用 / 命中与否 / 写入」三件事。命中记账（进程内统计 + 租户聚合 + 调用明细）收在门面内部——这三处必须给出一致结论，分散回编排层会重演「租户 cacheHit 记到了、调用列表里却找不到这次请求」；
- **`ProviderGroupService` 的策略注册表**：负载均衡策略从 switch 改为 `Map<LoadBalanceStrategy, GroupOrdering>`，加第六种策略不必回来改既有分支。

---

## 工程化

- CI：`.github/workflows/ci.yml`（`clean verify -Pfull` + JaCoCo 覆盖率门禁 + 打包上传）
- 安全扫描：OWASP Dependency-Check（按需运行 `mvn dependency-check:check`，未纳入 CI）
- 性能基线（本机实测，原始数据本地存档）：
  - 稳态 P50 37.7ms / P95 44.6ms / 503 RPS，网关开销毫秒级
  - 2026-11-27 换 aiohttp 连接池压测端复测：网关净开销 0.7~0.8ms、吞吐保留 97%（并发 1/20/50 各 3 轮 × 3000 请求）

---

## 文档

随仓库分发的文档：

| 文档 | 内容 |
| --- | --- |
| [docs/setup.md](docs/setup.md) | 启动、依赖降级矩阵、MySQL/Flyway 接入、prod 部署与 SSRF 残余风险 |
| [docs/api-usage.md](docs/api-usage.md) | 数据面 curl 示例、上游凭证管理、控制台令牌获取 |
| [docs/capabilities.md](docs/capabilities.md) | 能力一览与代码位置对照（类名 + 方法名，不含行号） |
| [docs/operations.md](docs/operations.md) | 指标、健康检查、响应头、错误体、告警与排障入口 |
| [docs/testing.md](docs/testing.md) | 构建命令、快档 / 全量档分工、Testcontainers 用法 |
| [docs/observability/README.md](docs/observability/README.md) | 指标契约与看板 |

端点级清单、压测原始数据、测试要点索引与开发日志保留在本地工作区，不随仓库分发
（仓库只发布可运行代码与运行它所需的说明）。本地工作区的文档入口是 `docs/README.md`。

---

## Roadmap

- [x] 通道组 + 五种负载均衡策略（优先级降级 / 轮询 / 随机 / 加权 / 动态健康分）
- [x] 原生协议入口（Anthropic Messages / OpenAI Responses）
- [x] 渠道多 Key 池 + 渠道级 RPM
- [x] 通道主动探测（定时健康测试 + 自动禁用/恢复）
- [x] 模型清单与价格自动同步（models.dev + 渠道 `/v1/models`）
- [x] 实时请求链路可视化（SSE + 控制台时间线）
- [x] Prometheus + Grafana 看板（`docker compose up -d` 自动 provision）
- [x] Testcontainers 集成测试（Redis：指标 Lua / 配额 Lua / 完整成功链路）
- [x] 真实上游 smoke test：对 OpenAI 兼容第三方上游跑通非流式、SSE、末块 usage、`/v1/models`、模型自动发现五项
- [x] 性能基线与故障注入（上游 500 / 429 / 不回包）
- [x] 竞品对比结论（vs New API / Octopus / LiteLLM）
- [ ] 调用明细落关系库做长周期留存（明细只进 Redis 保留 7 天；原 `ai_call_record` 空表已在 V4 迁移删除，将来按查询形态重建）
- [ ] 出站连接期 DNS 过滤（当前校验在解析时，存在 DNS rebinding 残余风险，见 docs/setup.md）
- [ ] 跨供应商回退链路的压测覆盖
