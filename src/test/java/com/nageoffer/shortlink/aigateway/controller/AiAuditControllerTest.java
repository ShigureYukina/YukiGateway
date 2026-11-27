package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.audit.AuditLogEntry;
import com.nageoffer.shortlink.aigateway.audit.AuditLogService;
import com.nageoffer.shortlink.aigateway.security.ConsoleAuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

class AiAuditControllerTest {

    private ConsoleAuthService consoleAuthService;
    private AuditLogService auditLogService;
    private WebTestClient webTestClient;

    @BeforeEach
    void setUp() {
        consoleAuthService = Mockito.mock(ConsoleAuthService.class);
        auditLogService = Mockito.mock(AuditLogService.class);
        webTestClient = GatewayTestClientSupport.bindWithGatewayAdvice(new AiAuditController(consoleAuthService, auditLogService)).build();
    }

    @Test
    void shouldReturnAuditLogs() {
        Mockito.when(consoleAuthService.authenticate(any()))
                .thenReturn(new ConsoleAuthService.AuthPrincipal("alice", "admin"));
        Mockito.when(auditLogService.list(10))
                .thenReturn(List.of(AuditLogEntry.builder()
                        .timestamp(Instant.parse("2026-01-01T00:00:00Z"))
                        .actor("alice")
                        .role("admin")
                        .action("UPDATE")
                        .target("/v1/routing/config")
                        .success(true)
                        .detail("ok")
                        .build()));

        webTestClient.get()
                .uri("/v1/audit/logs?limit=10")
                .header("X-Console-Token", "token-a")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.actor").isEqualTo("alice")
                .jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0].action").isEqualTo("UPDATE");
    }

    @Test
    void shouldMapUnauthenticatedAccessToGatewayErrorBody() {
        // 控制器不自己捕获鉴权异常，直接抛给 advice。
        // 这条守的是「异常真的被 advice 接住了」：不挂 advice 时拿到 500 或框架默认错误体。
        Mockito.when(consoleAuthService.authenticate(any()))
                .thenThrow(new com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException(
                        com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode.UNAUTHORIZED, "缺少控制台令牌"));

        webTestClient.get()
                .uri("/v1/audit/logs?limit=10")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().exists("X-Request-Id")
                .expectBody()
                .jsonPath("$.status").isEqualTo(401)
                .jsonPath("$.error.code").isEqualTo("invalid_api_key")
                .jsonPath("$.error.message").isEqualTo("缺少控制台令牌");
    }

    @Test
    void shouldClearAuditLogs() {
        ConsoleAuthService.AuthPrincipal principal = new ConsoleAuthService.AuthPrincipal("alice", "admin");
        Mockito.when(consoleAuthService.authenticate(any())).thenReturn(principal);

        webTestClient.post()
                .uri("/v1/audit/logs/clear")
                .header("X-Console-Token", "token-a")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.success").isEqualTo(true);

        Mockito.verify(consoleAuthService).assertWriteAllowed(eq(principal));
        Mockito.verify(auditLogService).clear();
        Mockito.verify(auditLogService).record(eq("alice"), eq("admin"), eq("AUDIT_CLEAR"), eq("/v1/audit/logs/clear"), eq(true), eq("清空审计日志"));
    }
}
