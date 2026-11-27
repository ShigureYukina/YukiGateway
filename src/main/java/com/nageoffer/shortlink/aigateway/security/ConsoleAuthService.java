package com.nageoffer.shortlink.aigateway.security;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.config.AiGatewaySecurityProperties;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Instant;

/**
 * 控制台认证与会话管理。
 * <p>
 * JWT 本身无状态，但"登出后令牌立即失效"需要服务端会话注册表：login 注册 token，
 * authenticate 在验签后确认令牌仍在册，logout 从册中移除。
 * <p>
 * <b>已知限制</b>：{@link SessionRegistry} 是进程内 ConcurrentHashMap，多实例部署时
 * 一个实例登出不会让其他实例立即失效；若要跨实例吊销，需把注册表换成 Redis 实现。
 * 本类只锁定单实例语义。
 */
@Service
public class ConsoleAuthService {

    private final AiGatewayProperties properties;

    private final JwtTokenService jwtTokenService;

    private final PasswordEncoderSupport passwordEncoderSupport;

    private final SessionRegistry sessionRegistry;

    @Autowired
    public ConsoleAuthService(AiGatewayProperties properties,
                              JwtTokenService jwtTokenService,
                              PasswordEncoderSupport passwordEncoderSupport,
                              SessionRegistry sessionRegistry) {
        this.properties = properties;
        this.jwtTokenService = jwtTokenService;
        this.passwordEncoderSupport = passwordEncoderSupport;
        this.sessionRegistry = sessionRegistry;
    }

    /**
     * 校验口令时不需要哈希能力，保留这个构造器让既有测试不用改。
     */
    public ConsoleAuthService(AiGatewayProperties properties, JwtTokenService jwtTokenService) {
        this(properties, jwtTokenService, new PasswordEncoderSupport(), new SessionRegistry());
    }

    /**
     * 显式指定编码器、但未接会话注册表时，用进程内注册表兜底（测试用）。
     */
    public ConsoleAuthService(AiGatewayProperties properties, JwtTokenService jwtTokenService,
                              PasswordEncoderSupport passwordEncoderSupport) {
        this(properties, jwtTokenService, passwordEncoderSupport, new SessionRegistry());
    }

    public AuthPrincipal authenticate(HttpHeaders headers) {
        if (!properties.getSecurity().isEnabled()) {
            return new AuthPrincipal("anonymous", "admin");
        }
        String token = headers.getFirst("X-Console-Token");
        if (!StringUtils.hasText(token)) {
            throw new AiGatewayClientException(AiGatewayErrorCode.UNAUTHORIZED, "缺少 X-Console-Token");
        }
        JwtTokenService.JwtPrincipal principal = jwtTokenService.parse(token);
        // 验签通过不等于有效：登出/过期的令牌已从注册表移除，必须再确认一次
        if (sessionRegistry.find(token).isEmpty()) {
            throw new AiGatewayClientException(AiGatewayErrorCode.UNAUTHORIZED, "登录会话已失效，请重新登录");
        }
        return new AuthPrincipal(principal.username(), principal.role());
    }

    public void assertWriteAllowed(AuthPrincipal principal) {
        if (!properties.getSecurity().isEnabled()) {
            return;
        }
        if (!properties.getSecurity().getWriteRoles().contains(principal.role())) {
            throw new AiGatewayClientException(AiGatewayErrorCode.FORBIDDEN, "当前角色无写入权限");
        }
    }

    public LoginResult login(String username, String password) {
        AiGatewaySecurityProperties.UserCredential credential = properties.getSecurity().getUsers().get(username);
        if (credential == null || !StringUtils.hasText(credential.getPassword())) {
            throw new AiGatewayClientException(AiGatewayErrorCode.UNAUTHORIZED, "用户名或密码错误");
        }
        if (!passwordEncoderSupport.matches(credential.getPassword(), password)) {
            throw new AiGatewayClientException(AiGatewayErrorCode.UNAUTHORIZED, "用户名或密码错误");
        }
        Instant expiresAt = Instant.now().plusSeconds(properties.getSecurity().getSessionTtlMinutes() * 60);
        String token = jwtTokenService.issue(username, credential.getRole());
        sessionRegistry.register(new SessionRegistry.SessionInfo(token, username, credential.getRole(), expiresAt));
        return new LoginResult(token, username, credential.getRole(), expiresAt);
    }

    public void logout(String token) {
        if (StringUtils.hasText(token)) {
            sessionRegistry.revoke(token);
        }
    }

    public record AuthPrincipal(String username, String role) {
    }

    public record LoginResult(String token, String username, String role, Instant expiresAt) {
    }
}
