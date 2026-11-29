package com.nageoffer.shortlink.aigateway.persistence.service;

import com.alibaba.fastjson2.JSON;
import com.nageoffer.shortlink.aigateway.crypto.SecretCipher;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;
import com.nageoffer.shortlink.aigateway.persistence.entity.ProviderCredentialEntity;
import com.nageoffer.shortlink.aigateway.persistence.repository.ProviderCredentialRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 上游凭证（平台级与租户 BYOK）的读写。
 * <p>
 * 从 {@link TenantConfigManagementService} 拆出来的原因：凭证是唯一承载密文与掩码语义的资源，
 * 它的读取路径要解密、写入路径要加密、回显要掩码，与租户/应用/策略的纯 CRUD 关注点不同。
 * 混在一个类里时，任何改凭证掩码逻辑的改动都要在一个 30KB 的类里做。
 * <p>
 * {@code tenantId} 为空表示平台级凭证（伪租户 {@code *}）；指定时写入该租户 BYOK，
 * 运行期优先于平台级生效。
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "short-link.ai-gateway.tenant.persistence", name = "enabled", havingValue = "true")
public class ProviderCredentialService {

    private final ProviderCredentialRepository providerCredentialRepository;

    private final TenantConfigQueryService tenantConfigQueryService;

    private final SecretCipher secretCipher;

    public ProviderCredentialService(ProviderCredentialRepository providerCredentialRepository,
                                     TenantConfigQueryService tenantConfigQueryService,
                                     SecretCipher secretCipher) {
        this.providerCredentialRepository = providerCredentialRepository;
        this.tenantConfigQueryService = tenantConfigQueryService;
        this.secretCipher = secretCipher;
    }

    /**
     * 新增或更新上游凭证。
     */
    public Mono<Map<String, Object>> upsert(String tenantId, String provider, Map<String, Object> request) {
        String scopeTenant = scopeTenant(tenantId);
        String rawApiKey = required(request, "apiKey");
        ProviderCredentialEntity entity = new ProviderCredentialEntity();
        entity.setTenantId(scopeTenant);
        entity.setProvider(provider);
        entity.setApiKey(secretCipher.encrypt(rawApiKey));
        entity.setAuthHeader(optionalString(request, "authHeader", "Authorization"));
        entity.setAuthScheme(optionalString(request, "authScheme", "Bearer"));
        entity.setExtraHeaders(serializeExtraHeaders(request.get("extraHeaders")));
        entity.setEnabled(optionalBoolean(request, "enabled", true));
        return providerCredentialRepository.findByTenantIdAndProvider(scopeTenant, provider)
                .defaultIfEmpty(new ProviderCredentialEntity())
                .flatMap(existing -> {
                    entity.setId(existing.getId());
                    return providerCredentialRepository.save(entity);
                })
                .flatMap(saved -> tenantConfigQueryService.refreshFromDatabaseReactive().thenReturn(Map.of(
                        "tenantId", saved.getTenantId(),
                        "provider", saved.getProvider(),
                        "authHeader", Optional.ofNullable(saved.getAuthHeader()).orElse(HttpHeaders.AUTHORIZATION),
                        "authScheme", Optional.ofNullable(saved.getAuthScheme()).orElse(""),
                        "apiKeyMasked", maskApiKey(saved.getApiKey()),
                        "enabled", Boolean.TRUE.equals(saved.getEnabled())
                )));
    }

    public Mono<Map<String, Object>> get(String tenantId, String provider) {
        String scopeTenant = scopeTenant(tenantId);
        return providerCredentialRepository.findByTenantIdAndProvider(scopeTenant, provider)
                .map(each -> {
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("found", true);
                    result.put("tenantId", each.getTenantId());
                    result.put("provider", each.getProvider());
                    result.put("authHeader", Optional.ofNullable(each.getAuthHeader()).orElse(HttpHeaders.AUTHORIZATION));
                    result.put("authScheme", Optional.ofNullable(each.getAuthScheme()).orElse(""));
                    result.put("apiKeyMasked", maskApiKey(each.getApiKey()));
                    result.put("enabled", Boolean.TRUE.equals(each.getEnabled()));
                    return result;
                })
                .defaultIfEmpty(Map.of("found", false, "tenantId", scopeTenant, "provider", provider));
    }

    public Mono<Map<String, Object>> delete(String tenantId, String provider) {
        String scopeTenant = scopeTenant(tenantId);
        return providerCredentialRepository.deleteByTenantIdAndProvider(scopeTenant, provider)
                .then(tenantConfigQueryService.refreshFromDatabaseReactive())
                .thenReturn(Map.of("tenantId", scopeTenant, "provider", provider, "deleted", true));
    }

    private String scopeTenant(String tenantId) {
        return StringUtils.hasText(tenantId) ? tenantId.trim() : ProviderCredentialEntity.GLOBAL_TENANT_ID;
    }

    /**
     * 只回显凭证尾部，避免管理面把上游 Key 完整吐出。
     * <p>
     * 入参是<b>库里的存值</b>（可能是密文），所以先解密再掩码 —— 否则回显的是密文的前 4 位，
     * 既没有排障价值，还把一个已经加密的值又漏了一次。
     * 解密失败不抛：这是展示路径，一行坏数据不该让整页凭证都看不了。
     */
    private String maskApiKey(String storedApiKey) {
        String apiKey;
        try {
            apiKey = secretCipher.decrypt(storedApiKey);
        } catch (RuntimeException ex) {
            log.error("failed to decrypt stored api key for display: {}", ex.getMessage());
            return "<解密失败>";
        }
        if (!StringUtils.hasText(apiKey)) {
            return "";
        }
        if (apiKey.length() <= 8) {
            return "***";
        }
        return apiKey.substring(0, 4) + "***" + apiKey.substring(apiKey.length() - 4);
    }

    private String serializeExtraHeaders(Object value) {
        if (!(value instanceof Map<?, ?> mapValue) || mapValue.isEmpty()) {
            return null;
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        mapValue.forEach((key, headerValue) -> {
            if (key != null && headerValue != null && StringUtils.hasText(String.valueOf(headerValue))) {
                normalized.put(String.valueOf(key).trim(), String.valueOf(headerValue).trim());
            }
        });
        return normalized.isEmpty() ? null : JSON.toJSONString(normalized);
    }

    private String required(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        if (value == null || !StringUtils.hasText(String.valueOf(value))) {
            throw new AiGatewayClientException(AiGatewayErrorCode.BAD_REQUEST, "缺少或为空: " + key);
        }
        return String.valueOf(value).trim();
    }

    private String optionalString(Map<String, Object> request, String key, String defaultValue) {
        Object value = request == null ? null : request.get(key);
        return value == null || !StringUtils.hasText(String.valueOf(value)) ? defaultValue : String.valueOf(value).trim();
    }

    private Boolean optionalBoolean(Map<String, Object> request, String key, boolean defaultValue) {
        Object value = request == null ? null : request.get(key);
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value == null) {
            return defaultValue;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }
}
