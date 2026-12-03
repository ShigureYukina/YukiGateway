# 接口调用示例

> 只给常用路径的 curl 示例。管理面端点的完整清单以 `/v3/api-docs`（springdoc）为准。

## 非流式请求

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

## 流式请求（SSE）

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

## 模型清单

```bash
curl "http://127.0.0.1:8010/v1/models" \
  -H "Authorization: Bearer <your-key>"
```

## 上游凭证

网关不转发客户端传来的 `Authorization`，上游只认配置化的凭证。

凭证来源有两条，都**没有 HTTP 写入口**（`/v1/tenant-config/**` 已随 2026-12-01 控制面收口移除）：

| 来源 | 怎么改 | 生效范围 |
|---|---|---|
| yml | `application.yml` 的 `upstream.provider-credentials.<provider>` | 重启生效 |
| 数据库 | `provider_credential` 表（`tenant.persistence.enabled=true` 时才被读取） | 读表优先于 yml，改表后下一轮查询生效 |

渠道 Key 池（`api-keys`）同理：DB 优先，未配置时回退到 yml 的 `provider-credentials.<provider>.api-keys`。
多把 Key 的分配与限速见 `capabilities.md` §3。

```yaml
# application.yml —— 本地把真实 Key 放环境变量，别写进文件
short-link:
  ai-gateway:
    upstream:
      provider-credentials:
        openai:
          api-key: ${OPENAI_API_KEY:sk-local-dev-placeholder}
          auth-header: Authorization
          auth-scheme: Bearer
        claude:
          api-key: ${ANTHROPIC_API_KEY:}
          auth-header: x-api-key
          auth-scheme: ""      # Anthropic 不需要 Bearer 前缀
```

控制台令牌获取（改配置类域时要用）：

控制台令牌获取：

```bash
curl -X POST "http://127.0.0.1:8010/v1/security/login" \
  -H "Content-Type: application/json" \
  -d '{"username":"admin","password":"admin123456"}'
# 响应里的 token 即后续请求的 X-Console-Token
```
