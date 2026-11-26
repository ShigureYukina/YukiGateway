# Shortlink AI Gateway

<div align="center">

![Java](https://img.shields.io/badge/Java-17-3A75B0?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3.2-6DB33F?logo=springboot&logoColor=white)
![WebFlux](https://img.shields.io/badge/Spring-WebFlux-00A3E0)
![Build](https://img.shields.io/badge/Build-Maven-C71A36?logo=apachemaven&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-Enabled-DC382D?logo=redis&logoColor=white)

</div>

> **关于历史提交信息中的数字**：早期 commit message 里的吞吐数字（如 1.3k → 11.5k RPS）
> 来自与权威基线不同的测量条件，本仓库与简历均不引用该口径；
> 权威压测数据与口径为本机存档，未随仓库分发。

一个面向 LLM 接入场景的统一 AI 网关，基于 **Spring Boot 3 + WebFlux** 构建，对外提供 **OpenAI 兼容接口**，对内支持多 Provider 路由、流式透传、配额治理与韧性保护。

---

## 目录

- [项目亮点](#项目亮点)
- [技术栈](#技术栈)
- [架构概览](#架构概览)
- [快速开始](#快速开始)
- [接口示例](#接口示例)
- [配置说明](#配置说明)
- [构建与测试](#构建与测试)
- [可观测性与稳定性](#可观测性与稳定性)
- [工程化能力](#工程化能力)
- [Roadmap](#roadmap)

---

## 项目亮点

| 能力模块 | 说明 |
| --- | --- |
| OpenAI 兼容入口 | 暴露 `/v1/chat/completions`，支持流式（SSE）与非流式 |
| 原生协议入口 | `/v1/messages`（Anthropic Messages，含 `count_tokens`）与 `/v1/responses`（OpenAI Responses）；错误体按各自协议返回，内部复用同一条治理链路 |
| 渠道 Key 池 | 同一渠道多把 Key 加权轮换；连续失败达阈值自动冷却 60s 并把流量切到次优 Key，失败被隔离在"一把钥匙"而不是整个渠道 |
| 渠道级限速 | `rpm-limit` 按分钟定窗计数（Redis 跨实例一致），超限当作"通道暂不可用"触发回退，全部被限才返回 429；未配置时零开销 |
| 模型清单 | 数据面 `/v1/models`，按调用凭证返回真实可用模型，而非平台全量模型 |
| 上游凭证与 BYOK | 平台级凭证 + 租户自带 Key，DB / yml 双轨；客户端 Authorization 只用于平台鉴权，不再透传上游 |
| 字段透传 | `tools` / `response_format` / `top_p` 等未显式建模的字段原样透传，避免"到网关就丢" |
| 流式用量结算 | 流式请求按上游回传 usage 结算 token 配额与成本；失败与客户端取消自动退还预扣 |
| 错误契约对齐 | 错误体为 OpenAI `error.type / error.code` 形状，流内错误转错误帧并补 `[DONE]`，不再硬断流 |
| 多 Provider 路由 | 静态路由 / 动态路由（成本优化 / 延迟优化）/ A/B 灰度 / 模型别名映射 |
| 通道组与负载均衡 | 把多个 provider 组成一个组并绑定模型，组内可选 **优先级降级 / 轮询 / 随机 / 加权 / 动态健康分** 五种策略；组内成员天然互为降级通道 |
| 智能路由 | 基于健康评分的动态路由：成功率 40% + 延迟 30% + 成本 30%，每次调用结果回灌健康分 |
| 元数据自动同步 | 定时从 models.dev 拉模型价格、从各渠道 `/v1/models` 发现模型；价格按 **人工覆盖 → yml → 自动同步** 分层，自动值永远盖不住手写值 |
| 实时请求链路 | SSE 推送每一跳（route → cache → quota → upstream → first-token → 收尾），控制台可视化；无人订阅时零开销 |
| 韧性治理 | 超时、重试、Fallback、Resilience4j 熔断 |
| 配额体系 | 基于 Redis 的 token quota ledger |
| 语义缓存 | Trigram Jaccard 相似度匹配 + 精确 Hash 命中，可配置阈值 |
| 安全拦截 | 输入输出安全策略、Prompt Injection 检测、PII 脱敏 |
| 插件化扩展 | 请求前 / 响应后插件链机制 |
| 分布式追踪 | Micrometer Tracing + OpenTelemetry，全链路 Span 标记 |
| 运行可观测 | Prometheus 指标、P95 延迟、Provider 健康评分 |

---

## 技术栈

- **Language**: Java 17
- **Framework**: Spring Boot 3.3.2, Spring WebFlux + WebClient（网关为自研转发层，未使用 Spring Cloud Gateway 路由）
- **Data & Cache**: Redis, R2DBC(MySQL，可选)
- **注册与配置中心**: Nacos（服务发现 + Config 动态配置，支持启动导入与运行期整体重绑）
- **Observability**: Micrometer, Prometheus, OpenTelemetry Tracing
- **Test**: JUnit 5, Reactor Test, Testcontainers（Redis 集成测试）, Nacos Config 导入集成测试（CI）
- **Build**: Maven, Docker（多阶段镜像）

---

## 架构概览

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

---

## 快速开始

### 1) 前置依赖

- JDK 17
- Maven（`mvn`，首次构建需要能访问 Maven 中央仓库；仓库未带 `mvnw`）
- Docker（可选，推荐用于启动 Redis）

### 2) 启动依赖 / 一键全栈

```bash
cp .env.example .env                # 一键全栈前必做：AI_GATEWAY_DB_PASSWORD 缺失时 compose 直接报错
docker compose up -d redis          # 只起依赖，应用跑在宿主机/IDE
docker compose up -d                # 一键全栈：redis + mysql + nacos + 应用镜像（Dockerfile 多阶段构建）
                                    # 外加 prometheus(:9090) + grafana(:3000, admin/admin 仅本地）
```

### 3) 启动网关（local profile）

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

默认端口：`8010`。local profile 关掉了 Nacos 注册与配置中心，避免后台客户端反复重连刷日志。

控制台地址：<http://127.0.0.1:8010/gateway-console/index.html>（默认 `admin` / `admin123456`，仅本地用；
根路径 `/` 不提供服务）。

### 依赖与降级

| 依赖 | 缺失时的行为 |
|---|---|
| Redis | 应用能启动、数据面能跑；配额 / 缓存 / 指标聚合启用后调用即失败 |
| MySQL | 应用能启动；`tenant.persistence.enabled=false`（默认）时完全不连，也不参与健康判定 |
| Nacos | local profile 已关闭；其他 profile 用 `optional:` 导入，连不上只告警 |

健康端点：`/actuator/health` 是总状态，`/actuator/health/liveness` 只判进程存活，
`/actuator/health/readiness` 含 Redis。**探针请用后两个分组**，不要拿总状态做存活判定——
依赖抖动时总状态会是 DOWN，但进程其实健康。

### 容器内覆盖配置

镜像的 ENTRYPOINT 支持把 `docker run` 的附加参数透传给 Spring Boot，临时改上游地址不用重打包：

```bash
docker run --rm -p 8010:8010 \
  -e REDIS_HOST=host.docker.internal \
  shortlink-ai-gateway:local \
  --short-link.ai-gateway.upstream.provider-base-url.openai=http://host.docker.internal:18080
```

### 鉴权默认值（务必看一眼）

`short-link.ai-gateway.tenant.enabled` 默认是 `false`，此时**数据面不校验平台 API Key**：
带不带 `Authorization`、带什么值都会按默认租户 `global` 记账。启动日志会打一条告警说明这件事。
需要真鉴权请设 `tenant.enabled=true` 并配置 `tenant.api-keys`；prod profile 会拒绝在关闭状态下启动。

### 4) （可选）启用 MySQL / R2DBC 租户配置

**表结构由 Flyway 自动维护，不需要手工执行任何 SQL。**

开启 `short-link.ai-gateway.tenant.persistence.enabled=true` 后，应用启动时先把
`src/main/resources/db/migration/` 下的脚本跑到最新，然后才创建业务 Bean。

| 脚本 | 内容 |
|---|---|
| `V1__baseline_schema.sql` | 基线建表 + 演示数据（原 `sql/init_multi_tenant_platform_mysql.sql`） |
| `V2__security_hardening.sql` | 密钥列扩容、`tenant_api_key.api_key_hash` 与唯一索引（原 `migration_v2`） |
| `V3__provider_health.sql` | `provider_health` 表（原 `migration_v3`） |

迁移挂在 `ApplicationEnvironmentPreparedEvent` 上，时机早于任何模型创建。
这一点是必要的：项目里有组件在 `@PostConstruct` 里同步查库，
迁移若排在它后面，空库上会直接永久等待——实测就是这个现象。

**两种情况都自动处理**：

- **空库**：从 V1 建起，19 张表全部创建。
- **已有旧库**（手工跑过 `sql/` 下脚本，没有 `flyway_schema_history`）：
  自动标记为「V1 已完成」（`baselineVersion=1`），只补跑 V2 / V3。
  这是刻意开的 `baselineOnMigrate`——否则 V1 里那一堆 `CREATE TABLE IF NOT EXISTS`
  会对已有表静默跳过，迁移显示「成功」、schema 却停在旧版本。

> 有一件事 Flyway 替不了：`migration_v2` 的最后一步 `DROP INDEX uk_tenant_api_key_value`
> 必须等 `SecretMigrationRunner` 把 `api_key_hash` 全部回填之后才能执行。
> 回填发生在应用启动之后，Flyway 跑在启动之前，顺序天然对不上，所以这一步留作手工操作：
>
> ```sql
> SELECT COUNT(*) FROM tenant_api_key WHERE api_key_hash IS NULL;  -- 必须为 0
> ALTER TABLE tenant_api_key DROP INDEX uk_tenant_api_key_value;
> ```
>
> 不执行也不会出错，只是旧索引多占一份空间。

再配置环境变量：

```bash
AI_GATEWAY_R2DBC_URL=r2dbc:pool:mysql://127.0.0.1:3306/ai_gateway
AI_GATEWAY_DB_USERNAME=root
AI_GATEWAY_DB_PASSWORD=root
AI_GATEWAY_TENANT_DB_ENABLED=true
```

启用后：tenant API Key / model policy / quota policy / model price 优先从 DB 读取，未命中时回退到 `application.yml`。

> `docker compose up -d` 起的 MySQL **不会**自动执行这些脚本，需要手工导入一次。


### 5) 生产部署建议（prod profile）

生产环境建议使用 `prod` profile，并通过环境变量注入敏感配置：

```bash
AI_GATEWAY_JWT_SECRET=***
AI_GATEWAY_ADMIN_PASSWORD=***            # 必须是 {bcrypt} 哈希，prod 拒绝明文（生成方式见下）
AI_GATEWAY_VIEWER_PASSWORD=***
AI_GATEWAY_MASTER_KEY=***                # Base64 的 32 字节；缺失会导致启动失败
NACOS_SERVER_ADDR=***
```

启动时会对上述缺失项直接报错，不会静默降级。

生成 bcrypt 口令哈希（`{bcrypt}` 前缀必须保留）：

```bash
# 任意一次以非 prod 启动时，若 yml 里还是明文口令，SecretMigrationRunner 会把现成哈希打进日志：
#   console user 'admin' stores a plaintext password; to migrate, replace it with: {bcrypt}$2a$10$...
```

生成主密钥（`openssl rand -base64 32`）：

```bash
AI_GATEWAY_MASTER_KEY="$(openssl rand -base64 32)"
```

#### 出站地址（SSRF）与残余风险

网关会朝配置里的上游地址发请求，因此所有出站地址都过 `upstream/OutboundUrlValidator`：
拒绝非 http(s)、`userinfo`（`http://user:pass@host` 的 host 混淆写法）、云元数据主机名、
以及解析到的私网/回环/链路本地/多播/CGNAT/保留网段。私网与回环由
`security.ssrf.allow-private-addresses` 控制（dev 默认 `true`，prod 默认 `false`）。

prod 里若上游在 VPC 内（自建 Ollama / vLLM），需要**显式**打开：

```bash
AI_GATEWAY_SSRF_ALLOW_PRIVATE=true       # 环境变量优先级高于 application-prod.yml
```

> **残余风险（已知且未修）**：校验发生在"解析时"，真正的连接由 Netty 在之后**重新解析**一次 DNS，
> 两次解析之间可以做手脚（DNS TOCTOU / DNS rebinding）：校验时答公网、连接时答 `127.0.0.1`。
> 彻底堵住需要给 Netty 装 `AddressResolverGroup` 做**连接期**过滤，本版本**不做**。
> 因此这层的定位是"把误配置与顺手可得的 SSRF 挡在写入口"，不是"对抗能控制 DNS 的攻击者"。
> 减轻这部分风险的是可写面：管理面写入需要写角色，写入值落库且有审计。

生产配置文件：`src/main/resources/application-prod.yml`

---

## 接口示例

### 非流式请求

```bash
curl -X POST "http://127.0.0.1:8010/v1/chat/completions" \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer <your-key>" \
  -d '{
    "model": "gpt-4o-mini-compatible",
    "messages": [{"role": "user", "content": "hello"}],
    "stream": false
  }'
```

### 流式请求（SSE）

```bash
curl -N -X POST "http://127.0.0.1:8010/v1/chat/completions" \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer <your-key>" \
  -d '{
    "model": "gpt-4o-mini-compatible",
    "messages": [{"role": "user", "content": "hello"}],
    "stream": true
  }'
```

### 模型清单

```bash
curl "http://127.0.0.1:8010/v1/models" \
  -H "Authorization: Bearer <your-key>"
```

### 上游凭证

网关不转发客户端传来的 `Authorization`，上游只认配置化的凭证。

凭证管理接口挂在 `AiTenantConfigController`（`/v1/tenant-config/**`）上，
该控制器只在 `tenant.persistence.enabled=true`（即 `AI_GATEWAY_TENANT_DB_ENABLED=true` + 已建表）时注册。
**不接 DB 时这些路径不存在，请求会返回 404**——此时改 `application.yml` 里的 `provider-credentials` 生效。

```bash
# 平台级凭证（管理面，需控制台写权限 + 已开启 DB 持久化）
curl -X POST "http://127.0.0.1:8010/v1/tenant-config/provider-credentials/openai" \
  -H "X-Console-Token: <console-token>" -H "Content-Type: application/json" \
  -d '{"apiKey":"sk-xxx","authHeader":"Authorization","authScheme":"Bearer"}'

# 租户自带 Key（BYOK），优先于平台级生效
curl -X POST "http://127.0.0.1:8010/v1/tenant-config/provider-credentials/openai?tenantId=demo-tenant" \
  -H "X-Console-Token: <console-token>" -H "Content-Type: application/json" \
  -d '{"apiKey":"sk-tenant-xxx"}'
```

控制台令牌获取：

```bash
curl -X POST "http://127.0.0.1:8010/v1/security/login" \
  -H "Content-Type: application/json" \
  -d '{"username":"admin","password":"admin123456"}'
# 响应里的 token 即后续请求的 X-Console-Token
```

---

## 配置说明

主配置文件：`src/main/resources/application.yml`

推荐通过环境变量覆盖敏感参数：

- `AI_GATEWAY_JWT_SECRET`
- `AI_GATEWAY_ADMIN_PASSWORD`
- `AI_GATEWAY_VIEWER_PASSWORD`
- `REDIS_HOST` / `REDIS_PORT`
- `NACOS_SERVER_ADDR`
- `NACOS_CONFIG_ENABLED` / `NACOS_CONFIG_DATAID` / `NACOS_CONFIG_GROUP` / `NACOS_CONFIG_NAMESPACE`（配置中心开关与导入位置，默认 `short-link-ai-gateway.yml` + `DEFAULT_GROUP`）
- `AI_GATEWAY_R2DBC_URL`
- `AI_GATEWAY_DB_USERNAME`
- `AI_GATEWAY_DB_PASSWORD`
- `AI_GATEWAY_TENANT_DB_ENABLED`
- `OPENAI_API_KEY` / `ANTHROPIC_API_KEY`（平台级上游凭证，也可走管理接口写入 DB）

---

## 构建与测试

### 常用命令

```bash
# 编译（不跑测试）
mvn -DskipTests compile

# 运行全部测试
mvn test

# 完整校验（含覆盖率）
mvn clean verify

# 打包
mvn clean package -DskipTests
```

### 运行指定测试

```bash
# 单个测试类
mvn -Dtest=ProviderRoutingServiceTest test

# 单个测试方法
mvn -Dtest=ProviderRoutingServiceTest#shouldResolveAliasProviderAndModel test

# 多个测试类
mvn -Dtest=ProviderRoutingServiceTest,SseStreamContractTest test
```

JaCoCo 报告：`target/site/jacoco/index.html`

### 集成测试（Testcontainers）

`AiGatewayMetricsRecorderRedisIntegrationTest` 会拉起真实 Redis 容器，执行指标埋点的内联 Lua 脚本，
校验聚合值、`cacheHit` 分支、TTL 与"每请求一次脚本调用"。单测里 Redis 是 Mockito 桩，脚本体从未被执行，
所以这层是必要的补充。

- 无 Docker 时自动跳过（`@Testcontainers(disabledWithoutDocker = true)`），不会阻塞本地开发；
- 需要 Docker 可达，镜像 `redis:7.2-alpine`。

若在**容器内**跑测试（挂载 docker.sock 的 Docker-out-of-Docker 方式），需要额外指定：

```bash
docker run --rm -v //var/run/docker.sock:/var/run/docker.sock -w /app <maven-image> \
  mvn -B -Dapi.version=1.44 -Dtest=AiGatewayMetricsRecorderRedisIntegrationTest test
```

- `-Dapi.version=1.44`：新版 Docker Desktop 已拒绝低版本 API（`/v1.32/info` 返回 400），
  docker-java 默认的探测版本会失败，必须显式抬到 1.40 以上；
- `TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal`：容器内跑测试时，容器映射端口发布在宿主机上，
  需要把回连地址指到宿主机，否则测试会连 `172.17.0.1` 而 Connection refused。

---

## 可观测性与稳定性

- **Prometheus 指标**：`/actuator/prometheus`
  - 看板：`docker compose up -d` 会一并起 Prometheus（:9090）与 Grafana（:3000，`admin`/`admin`，仅本地）；
    数据源与看板自动 provision，覆盖租户请求/时延/Token/成本/配额/缓存与 JVM。指标契约与单位约定
    （时延导出值为秒）以 `/actuator/prometheus` 实际输出为准
- **健康检查**：`/actuator/health`
- **响应头**：所有响应带 `X-Request-Id`；配额超限额外带 `Retry-After`；
  开启限流后，模型调用响应带 `x-ratelimit-limit-tokens` / `x-ratelimit-remaining-tokens`（含 `-day` 变体）
- **错误体**：OpenAI 兼容 `{"error":{"message","type","code","param"}}`，官方 SDK 可直接分类与重试
- **非 OpenAI 协议上游**：通过 `upstream.provider-chat-path` 声明补全路径（如 Claude 的 `/v1/messages`）
- **熔断实例**：`provider-openai`、`provider-claude`
- **分布式追踪**：Micrometer Tracing + OpenTelemetry OTLP exporter
  - 环境变量：`OTEL_EXPORTER_OTLP_ENDPOINT`（默认 `http://localhost:4318`）
  - 采样率：`OTEL_SAMPLING_RATE`（默认 `1.0`）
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

---

## 工程化能力

- CI：`.github/workflows/ci.yml`（`clean verify` + 覆盖率门禁 + 打包上传）
- 安全扫描：OWASP Dependency-Check（按需运行 `mvn dependency-check:check`，未纳入 CI）
- 性能基线：稳态 P50 37.7ms / P95 44.6ms / 503 RPS，网关开销 ≈1.7ms（本机实测，原始数据本地存档）

---

## Roadmap

- [x] 增加 Testcontainers 集成测试（Redis）—— `AiGatewayMetricsRecorderRedisIntegrationTest`
- [x] 补充 Prometheus + Grafana 可视化面板 —— `docker compose up -d` 后 Prometheus :9090、Grafana :3000
      （`admin`/`admin`，仅本地）；看板与数据源自动 provision
- [x] 增加真实上游 smoke test（受控 key / 限额）
      已对 OpenAI 兼容第三方上游（Octopus，`free-models`）跑通：非流式、流式 SSE、
      流式末块 usage、`/v1/models`、模型自动发现五项全通过。
      验证要点：上游回传的 model 名与请求名不同时原样透传；配额三窗口记账
      精确等于上游 `total_tokens`（实测 170 = 170）；流式末块必须带 usage，
      否则结算只能按预扣额度落账。
- [x] 输出性能基线（P95、错误率、吞吐）
- [x] 故障注入（上游 500 / 429 / 不回包）下的网关表现
      （该次采集 CPU 限到 4 核，绝对吞吐不可与性能基线并列；跨供应商回退仍未覆盖）
- [x] 通道组 + 五种负载均衡策略（优先级降级 / 轮询 / 随机 / 加权 / 动态健康分）
- [x] 模型清单与价格自动同步（models.dev + 渠道 `/v1/models`）
- [x] 实时请求链路可视化（SSE + 控制台时间线）
- [x] 原生协议入口（Anthropic Messages / OpenAI Responses）
- [x] 渠道多 Key 池 + 渠道级 RPM
- [x] 竞品对比结论（vs New API / Octopus / LiteLLM；Octopus 经检索核实指向 bestruirui/octopus）
- [x] 通道主动探测（定时健康测试 + 自动禁用/恢复）
- [x] Nacos Config 配置中心（启动导入 + 动态刷新 + DB/Nacos/yml 优先级对账）
