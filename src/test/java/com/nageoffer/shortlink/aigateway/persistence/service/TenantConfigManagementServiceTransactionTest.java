package com.nageoffer.shortlink.aigateway.persistence.service;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.crypto.AesGcmSecretCipher;
import com.nageoffer.shortlink.aigateway.crypto.SecretHasher;
import com.nageoffer.shortlink.aigateway.persistence.repository.AiModelPriceRepository;
import com.nageoffer.shortlink.aigateway.persistence.repository.ProviderCredentialRepository;
import com.nageoffer.shortlink.aigateway.persistence.repository.TenantAppRepository;
import com.nageoffer.shortlink.aigateway.persistence.repository.TenantApiKeyRepository;
import com.nageoffer.shortlink.aigateway.persistence.repository.TenantModelAllowedRepository;
import com.nageoffer.shortlink.aigateway.persistence.repository.TenantModelMappingRepository;
import com.nageoffer.shortlink.aigateway.persistence.repository.TenantModelPolicyRepository;
import com.nageoffer.shortlink.aigateway.persistence.repository.TenantQuotaPolicyRepository;
import com.nageoffer.shortlink.aigateway.persistence.repository.TenantRepository;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import org.springframework.transaction.ReactiveTransaction;
import org.springframework.transaction.ReactiveTransactionManager;

/**
 * deleteTenant 的事务边界测试——补齐 A16「管理面写操作零事务」缺口。
 * <p>
 * 8 步链式删除必须同生共死：中途任一步失败，整个事务回滚，不留半成品配置。
 * 用 mock 的 {@link ReactiveTransactionManager} 验证 rollback 被调用、commit 未被调用。
 * <b>边界</b>：这是事务语义的 mock 验证，不等于真实数据库回滚；真库验证需部署侧补集成测试。
 */
class TenantConfigManagementServiceTransactionTest {

    private TenantConfigManagementService service;
    private ReactiveTransactionManager transactionManager;
    private ReactiveTransaction transaction;
    private TenantRepository tenantRepository;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.getTenant().getPersistence().setEnabled(true);
        TenantConfigQueryService queryService = Mockito.mock(TenantConfigQueryService.class);
        Mockito.when(queryService.refreshFromDatabaseReactive()).thenReturn(Mono.empty());
        tenantRepository = Mockito.mock(TenantRepository.class);
        TenantAppRepository appRepo = Mockito.mock(TenantAppRepository.class);
        TenantApiKeyRepository apiKeyRepo = Mockito.mock(TenantApiKeyRepository.class);
        TenantModelPolicyRepository policyRepo = Mockito.mock(TenantModelPolicyRepository.class);
        TenantModelAllowedRepository allowedRepo = Mockito.mock(TenantModelAllowedRepository.class);
        TenantModelMappingRepository mappingRepo = Mockito.mock(TenantModelMappingRepository.class);
        TenantQuotaPolicyRepository quotaRepo = Mockito.mock(TenantQuotaPolicyRepository.class);
        AiModelPriceRepository priceRepo = Mockito.mock(AiModelPriceRepository.class);
        ProviderCredentialRepository credentialRepo = Mockito.mock(ProviderCredentialRepository.class);

        Mockito.when(apiKeyRepo.deleteAllByTenantId(Mockito.anyString())).thenReturn(Mono.empty());
        Mockito.when(credentialRepo.deleteAllByTenantId(Mockito.anyString())).thenReturn(Mono.empty());
        Mockito.when(allowedRepo.deleteAllByTenantId(Mockito.anyString())).thenReturn(Mono.empty());
        Mockito.when(mappingRepo.deleteAllByTenantId(Mockito.anyString())).thenReturn(Mono.empty());
        Mockito.when(quotaRepo.deleteByTenantId(Mockito.anyString())).thenReturn(Mono.empty());
        Mockito.when(policyRepo.deleteByTenantId(Mockito.anyString())).thenReturn(Mono.empty());
        Mockito.when(appRepo.deleteAllByTenantId(Mockito.anyString())).thenReturn(Mono.empty());
        Mockito.when(tenantRepository.deleteByTenantId(Mockito.anyString())).thenReturn(Mono.empty());

        service = new TenantConfigManagementService(
                properties, queryService, tenantRepository, appRepo, apiKeyRepo, policyRepo,
                allowedRepo, mappingRepo, quotaRepo, priceRepo, credentialRepo,
                AesGcmSecretCipher.disabled(), SecretHasher.disabled());

        transactionManager = Mockito.mock(ReactiveTransactionManager.class);
        transaction = Mockito.mock(ReactiveTransaction.class);
        Mockito.when(transactionManager.getReactiveTransaction(Mockito.any())).thenReturn(Mono.just(transaction));
        Mockito.when(transactionManager.commit(Mockito.any())).thenReturn(Mono.empty());
        Mockito.when(transactionManager.rollback(Mockito.any())).thenReturn(Mono.empty());
        service.setTransactionManager(transactionManager);
    }

    @Test
    void shouldCommitWhenAllDeletesSucceed() {
        service.deleteTenant("tenant-a").block();

        Mockito.verify(transactionManager).getReactiveTransaction(Mockito.any());
        Mockito.verify(transactionManager).commit(transaction);
        Mockito.verify(transactionManager, Mockito.never()).rollback(Mockito.any());
    }

    @Test
    void shouldRollbackWhenOneDeleteFails() {
        // 第 8 步删租户失败：前面 7 步不能留下半成品
        Mockito.when(tenantRepository.deleteByTenantId("tenant-a"))
                .thenReturn(Mono.error(new IllegalStateException("db failure")));

        Assertions.assertThrows(IllegalStateException.class, () -> service.deleteTenant("tenant-a").block());

        Mockito.verify(transactionManager).getReactiveTransaction(Mockito.any());
        Mockito.verify(transactionManager).rollback(transaction);
        Mockito.verify(transactionManager, Mockito.never()).commit(Mockito.any());
    }
}
