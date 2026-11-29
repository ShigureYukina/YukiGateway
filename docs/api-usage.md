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
