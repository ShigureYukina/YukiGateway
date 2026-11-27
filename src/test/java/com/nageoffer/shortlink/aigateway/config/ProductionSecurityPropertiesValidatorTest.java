package com.nageoffer.shortlink.aigateway.config;

import com.nageoffer.shortlink.aigateway.security.PasswordEncoderSupport;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * prod 启动期配置校验。
 * <p>
 * 这些用例只关心「该拦的拦住、该放的放行」。
 */
class ProductionSecurityPropertiesValidatorTest {

    private static final PasswordEncoderSupport ENCODER = new PasswordEncoderSupport();

    @Test
    void shouldPassWhenProdSecretsAreValid() {
        AiGatewayProperties properties = buildValidProperties();
        ProductionSecurityPropertiesValidator validator = new ProductionSecurityPropertiesValidator(properties, ENCODER);

        Assertions.assertDoesNotThrow(validator::validate);
    }

    @Test
    void shouldFailWhenJwtSecretInvalid() {
        AiGatewayProperties properties = buildValidProperties();
        properties.getSecurity().setJwtSecret("replace-with-at-least-32-char-secret-key");
        ProductionSecurityPropertiesValidator validator = new ProductionSecurityPropertiesValidator(properties, ENCODER);

        IllegalStateException ex = Assertions.assertThrows(IllegalStateException.class, validator::validate);
        Assertions.assertTrue(ex.getMessage().contains("AI_GATEWAY_JWT_SECRET"));
    }

    @Test
    void shouldFailWhenDefaultPasswordIsUsed() {
        AiGatewayProperties properties = buildValidProperties();
        properties.getSecurity().getUsers().get("viewer").setPassword(ENCODER.encode("viewer123456"));
        ProductionSecurityPropertiesValidator validator = new ProductionSecurityPropertiesValidator(properties, ENCODER);

        IllegalStateException ex = Assertions.assertThrows(IllegalStateException.class, validator::validate);
        Assertions.assertTrue(ex.getMessage().contains("viewer"));
    }

    @Test
    void shouldFailWhenPasswordIsStillPlaintext() {
        AiGatewayProperties properties = buildValidProperties();
        properties.getSecurity().getUsers().get("admin")
                .setPassword("a-very-strong-but-plaintext-pass");
        ProductionSecurityPropertiesValidator validator = new ProductionSecurityPropertiesValidator(properties, ENCODER);

        IllegalStateException ex = Assertions.assertThrows(IllegalStateException.class, validator::validate);
        Assertions.assertTrue(ex.getMessage().contains("{bcrypt}"));
    }

    @Test
    void shouldFailWhenMasterKeyMissingOrInvalid() {
        AiGatewayProperties missing = buildValidProperties();
        missing.getSecurity().getSecret().setMasterKey(null);
        Assertions.assertTrue(Assertions.assertThrows(IllegalStateException.class,
                () -> new ProductionSecurityPropertiesValidator(missing, ENCODER).validate())
                .getMessage().contains("AI_GATEWAY_MASTER_KEY"));

        AiGatewayProperties notBase64 = buildValidProperties();
        notBase64.getSecurity().getSecret().setMasterKey("not base64!!");
        Assertions.assertTrue(Assertions.assertThrows(IllegalStateException.class,
                () -> new ProductionSecurityPropertiesValidator(notBase64, ENCODER).validate())
                .getMessage().contains("不合法"));

        // 长度不对同样要拦住：静默降级成明文是最坏的结果
        AiGatewayProperties tooShort = buildValidProperties();
        tooShort.getSecurity().getSecret().setMasterKey(
                java.util.Base64.getEncoder().encodeToString(new byte[16]));
        Assertions.assertTrue(Assertions.assertThrows(IllegalStateException.class,
                () -> new ProductionSecurityPropertiesValidator(tooShort, ENCODER).validate())
                .getMessage().contains("不合法"));
    }

    private AiGatewayProperties buildValidProperties() {
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.getSecurity().setJwtSecret("12345678901234567890123456789012");
        properties.getSecurity().getSecret().setMasterKey(
                java.util.Base64.getEncoder().encodeToString(new byte[32]));
        properties.getSecurity().setUsers(Map.of(
                "admin", new AiGatewaySecurityProperties.UserCredential(ENCODER.encode("admin-strong-pass"), "admin"),
                "viewer", new AiGatewaySecurityProperties.UserCredential(ENCODER.encode("viewer-strong-pass"), "viewer")
        ));
        return properties;
    }
}
