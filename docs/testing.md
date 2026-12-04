# 构建与测试

## 常用命令

```bash
# 编译（不跑测试）
mvn -DskipTests compile

# 运行全部测试
mvn test

# 完整校验（含覆盖率门禁），默认快档
mvn clean verify

# 完整校验 + 端到端类（CI 用这个）
mvn clean verify -Pfull

# 打包
mvn clean package -DskipTests
```

**默认快档 /  CI 全量档的分工**：4 个 `@Tag("slow")` 的端到端类默认不跑，
它们验证的是 Bean 装配、过滤器链、协议线格式与完整成功链路——覆盖率看不见，但坏了就是线上问题。
**这里刻意不写用例条数与耗时**：测试常年增删，写死的数字必然变成过期声明。
要对比两档，各跑一次、看两边的 `Tests run` 与 JaCoCo 报告即可。
判断依据是「快档与全量档的覆盖率是否接近」——接近就说明 `@Tag("slow")` 那批只走已有路径、
不产生新分支覆盖，适合挪到 CI 而不用删。

## 运行指定测试

```bash
# 单个测试类
mvn -Dtest=ProviderRoutingServiceTest test

# 单个测试方法
mvn -Dtest=ProviderRoutingServiceTest#shouldResolveAliasProviderAndModel test

# 多个测试类
mvn -Dtest=ProviderRoutingServiceTest,SseStreamContractTest test
```

JaCoCo 报告：`target/site/jacoco/index.html`

## 集成测试（Testcontainers）

三个类会拉起真实容器（均带 `@Tag("slow")`，默认不跑，`-Pfull` 或单类 `-Dtest=` 时才执行）：

| 类 | 容器 | 验什么 |
| --- | --- | --- |
| `AiGatewayMetricsRecorderRedisIntegrationTest` | `redis:7.2-alpine` | 指标埋点内联 Lua：聚合值、`cacheHit` 分支、TTL、"每请求一次脚本调用" |
| `RedisTokenQuotaLuaIntegrationTest` | `redis:7.2-alpine` | 配额三段 Lua 的预扣 / 结算 / 补偿，含并发下的原子性 |
| `GatewaySuccessPathEndToEndTest` | `redis:7.2-alpine` | 从鉴权到结算的完整成功链路，上游用 MockWebServer 扮演 |

单测里 Redis 是 Mockito 桩，脚本体从未被执行，所以这层是必要的补充。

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
