package com.nageoffer.shortlink.aigateway.persistence.service;

import com.nageoffer.shortlink.aigateway.crypto.AesGcmSecretCipher;
import com.nageoffer.shortlink.aigateway.crypto.MasterKey;
import com.nageoffer.shortlink.aigateway.crypto.SecretCipher;
import com.nageoffer.shortlink.aigateway.persistence.entity.ProviderCredentialEntity;
import com.nageoffer.shortlink.aigateway.persistence.repository.ProviderCredentialRepository;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.util.Base64;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;

/**
 * 凭证独占的关注点：写入加密、读取掩码。
 * <p>
 * 这些用例原先是 {@code TenantConfigManagementServiceTest} 的一部分；凭证拆成独立类后，
 * 它们跟着实现一起搬过来，目的是让「改掩码逻辑」时只需要跑这一个测试类。
 */
class ProviderCredentialServiceTest {

    private ProviderCredentialRepository providerCredentialRepository;

    private TenantConfigQueryService tenantConfigQueryService;

    private SecretCipher secretCipher;

    @BeforeEach
    void setUp() {
        providerCredentialRepository = Mockito.mock(ProviderCredentialRepository.class);
        tenantConfigQueryService = Mockito.mock(TenantConfigQueryService.class);
        Mockito.when(tenantConfigQueryService.refreshFromDatabaseReactive()).thenReturn(Mono.empty());
        secretCipher = AesGcmSecretCipher.of(masterKey());
    }

    /**
     * 掩码要基于<b>解密后的明文</b>：直接掩码存值的话回显的是密文前 4 位（恒为 {@code enc:}），
     * 既没有排障价值，又把一个已加密的值又漏了一次。
     */
    @Test
    void shouldMaskDecryptedPlaintextInsteadOfCiphertext() {
        ProviderCredentialService service = new ProviderCredentialService(
                providerCredentialRepository, tenantConfigQueryService, secretCipher);
        Mockito.when(providerCredentialRepository.findByTenantIdAndProvider("tenant-a", "openai"))
                .thenReturn(Mono.empty());
        Mockito.when(providerCredentialRepository.save(any(ProviderCredentialEntity.class)))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        Map<String, Object> result = service.upsert("tenant-a", "openai",
                Map.of("apiKey", "sk-upstream-1234")).block();

        Assertions.assertEquals("sk-u***1234", result.get("apiKeyMasked"));
        Assertions.assertFalse(String.valueOf(result.get("apiKeyMasked")).contains(AesGcmSecretCipher.PREFIX));
    }

    @Test
    void shouldEncryptApiKeyBeforeSave() {
        ProviderCredentialService service = new ProviderCredentialService(
                providerCredentialRepository, tenantConfigQueryService, secretCipher);
        Mockito.when(providerCredentialRepository.findByTenantIdAndProvider("tenant-a", "openai"))
                .thenReturn(Mono.empty());
        Mockito.when(providerCredentialRepository.save(any(ProviderCredentialEntity.class)))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.upsert("tenant-a", "openai", Map.of("apiKey", "sk-upstream-1234")).block();

        org.mockito.ArgumentCaptor<ProviderCredentialEntity> saved =
                org.mockito.ArgumentCaptor.forClass(ProviderCredentialEntity.class);
        Mockito.verify(providerCredentialRepository).save(saved.capture());
        Assertions.assertTrue(AesGcmSecretCipher.isEncrypted(saved.getValue().getApiKey()),
                "库里必须是 enc:v1: 密文");
    }

    /**
     * 空 tenantId 写的是平台级凭证（伪租户 {@code *}），不是"没有租户所以不写"。
     */
    @Test
    void shouldWriteGlobalCredentialWhenTenantAbsent() {
        ProviderCredentialService service = new ProviderCredentialService(
                providerCredentialRepository, tenantConfigQueryService, secretCipher);
        Mockito.when(providerCredentialRepository.findByTenantIdAndProvider(
                        ProviderCredentialEntity.GLOBAL_TENANT_ID, "openai"))
                .thenReturn(Mono.empty());
        Mockito.when(providerCredentialRepository.save(any(ProviderCredentialEntity.class)))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        Map<String, Object> result = service.upsert(null, "openai", Map.of("apiKey", "sk-upstream-1234")).block();

        Assertions.assertEquals(ProviderCredentialEntity.GLOBAL_TENANT_ID, result.get("tenantId"));
    }

    private static MasterKey masterKey() {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes, (byte) 7);
        return MasterKey.fromBase64(Base64.getEncoder().encodeToString(bytes));
    }
}
