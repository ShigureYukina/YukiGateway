# 启动与部署

> 从零把网关跑起来、按需接入 MySQL、以及上生产前的必做项。
> 只要 3 条命令就够的话：`cp .env.example .env` → `docker compose up -d redis` → `mvn spring-boot:run`。

## 1) 前置依赖

- JDK 17
- Maven（`mvn`，首次构建需要能访问 Maven 中央仓库；仓库未带 `mvnw`）
- Docker（可选，推荐用于启动 Redis）

## 2) 启动依赖 / 一键全栈

```bash
cp .env.example .env                # 一键全栈前必做：AI_GATEWAY_DB_PASSWORD 缺失时 compose 直接报错
docker compose up -d redis          # 只起依赖，应用跑在宿主机/IDE
docker compose up -d                # 一键全栈：redis + mysql + 应用镜像（Dockerfile 多阶段构建）
                                    # 外加 prometheus(:9090) + grafana(:3000, admin/admin 仅本地）
```

## 3) 启动网关

```bash
mvn spring-boot:run
```

默认端口：`8010`。

不需要传 profile：`application.yml` 的默认值就是本地开发配置（免登录、无 Redis 也能起、不连 MySQL）。
生产用 `prod` profile，见 `application-prod.yml`。

控制台地址：<http://127.0.0.1:8010/gateway-console/index.html>（默认 `admin` / `admin123456`，仅本地用；
根路径 `/` 不提供服务）。

## 依赖与降级

| 依赖 | 缺失时的行为 |
|---|---|
| Redis | 应用能启动、数据面能跑；配额 / 缓存 / 指标聚合启用后调用即失败 |
| MySQL | 应用能启动；`tenant.persistence.enabled=false`（默认）时完全不连，也不参与健康判定 |

健康端点：`/actuator/health` 是总状态，`/actuator/health/liveness` 只判进程存活，
`/actuator/health/readiness` 含 Redis。**探针请用后两个分组**，不要拿总状态做存活判定——
依赖抖动时总状态会是 DOWN，但进程其实健康。

## 容器内覆盖配置

镜像的 ENTRYPOINT 支持把 `docker run` 的附加参数透传给 Spring Boot，临时改上游地址不用重打包：

```bash
docker run --rm -p 8010:8010 \
  -e REDIS_HOST=host.docker.internal \
  shortlink-ai-gateway:local \
  --short-link.ai-gateway.upstream.provider-base-url.openai=http://host.docker.internal:18080
```

## 鉴权默认值（务必看一眼）

`short-link.ai-gateway.tenant.enabled` 默认是 `false`，此时**数据面不校验平台 API Key**：
带不带 `Authorization`、带什么值都会按默认租户 `global` 记账。启动日志会打一条告警说明这件事。
需要真鉴权请设 `AI_GATEWAY_TENANT_ENABLED=true` 并配置 `tenant.api-keys`；prod profile 会拒绝在关闭状态下启动。

> **环境变量一律用 `AI_GATEWAY_*` 这一套**（yml 里每个开关都写成 `${AI_GATEWAY_XXX:默认值}`）。
> Spring 也认 `SHORTLINK_AIGATEWAY_TENANT_ENABLED` 这种由配置键推导出来的写法，但它反直觉、
> 与其余 20 多个开关的命名不一致，**不要用** —— 按它配了会以为没生效。


## 4) （可选）启用 MySQL / R2DBC 租户配置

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


## 5) 生产部署建议（prod profile）

生产环境建议使用 `prod` profile，并通过环境变量注入敏感配置：

```bash
AI_GATEWAY_JWT_SECRET=***
AI_GATEWAY_ADMIN_PASSWORD=***            # 必须是 {bcrypt} 哈希，prod 拒绝明文（生成方式见下）
AI_GATEWAY_VIEWER_PASSWORD=***
AI_GATEWAY_MASTER_KEY=***                # Base64 的 32 字节；缺失会导致启动失败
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

### 出站地址（SSRF）与残余风险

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

## 环境变量一览

主配置：`src/main/resources/application.yml`。推荐用环境变量覆盖这些敏感项：

- `AI_GATEWAY_JWT_SECRET`
- `AI_GATEWAY_ADMIN_PASSWORD`
- `AI_GATEWAY_VIEWER_PASSWORD`
- `REDIS_HOST` / `REDIS_PORT`
- `AI_GATEWAY_R2DBC_URL`
- `AI_GATEWAY_DB_USERNAME`
- `AI_GATEWAY_DB_PASSWORD`
- `AI_GATEWAY_TENANT_DB_ENABLED`
- `OPENAI_API_KEY` / `ANTHROPIC_API_KEY`（平台级上游凭证，也可走管理接口写入 DB）
