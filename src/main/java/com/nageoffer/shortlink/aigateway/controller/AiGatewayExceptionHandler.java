package com.nageoffer.shortlink.aigateway.controller;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.dto.resp.AiGatewayErrorRespDTO;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayClientException;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorCode;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayErrorMapper;
import com.nageoffer.shortlink.aigateway.exception.AiGatewayUpstreamException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;

import java.util.UUID;

/**
 * 统一异常处理。
 * <p>
 * 所有错误响应都带 OpenAI 兼容的 {@code error} 对象，并补齐 {@code X-Request-Id}
 * 与配额超限时的 {@code Retry-After}，便于客户端排障与退避重试。
 */
@Slf4j
@RestControllerAdvice
public class AiGatewayExceptionHandler {

    private final AiGatewayProperties properties;

    public AiGatewayExceptionHandler(AiGatewayProperties properties) {
        this.properties = properties;
    }

    @ExceptionHandler(WebExchangeBindException.class)
    public ResponseEntity<AiGatewayErrorRespDTO> handleValidationException(WebExchangeBindException ex, ServerWebExchange exchange) {
        FieldError fieldError = ex.getFieldError();
        String message = fieldError != null ? fieldError.getDefaultMessage() : AiGatewayErrorCode.BAD_REQUEST.getMessage();
        AiGatewayErrorCode errorCode = AiGatewayErrorCode.BAD_REQUEST;
        AiGatewayErrorRespDTO body = AiGatewayErrorRespDTO.builder()
                .status(errorCode.getStatus())
                .message(message)
                .error(AiGatewayErrorRespDTO.ErrorDetail.builder()
                        .message(message)
                        .type(errorCode.getType())
                        .code(errorCode.getCode())
                        .param(fieldError == null ? null : fieldError.getField())
                        .build())
                .build();
        return ResponseEntity.status(errorCode.getStatus())
                .headers(responseHeaders(exchange))
                .body(body);
    }

    @ExceptionHandler(AiGatewayClientException.class)
    public ResponseEntity<AiGatewayErrorRespDTO> handleClientException(AiGatewayClientException ex, ServerWebExchange exchange) {
        return buildResponse(ex, exchange);
    }

    @ExceptionHandler(AiGatewayUpstreamException.class)
    public ResponseEntity<AiGatewayErrorRespDTO> handleUpstreamException(AiGatewayUpstreamException ex, ServerWebExchange exchange) {
        return buildResponse(ex, exchange);
    }

    /**
     * 框架层的“请求本身有问题”不该落进 500。
     * <p>
     * 缺 query 参数、路径不存在、类型转换失败都由 Spring 抛 {@link ServerWebInputException} 或
     * {@link ResponseStatusException}，它们自带正确的 4xx 状态；不单独接住就会掉进
     * {@link #handleGenericException} 被统一当成 500，客户端因此无法区分“我写错了”和“服务炸了”。
     */
    @ExceptionHandler({ServerWebInputException.class, ResponseStatusException.class})
    public ResponseEntity<AiGatewayErrorRespDTO> handleFrameworkStatusException(Exception ex, ServerWebExchange exchange) {
        HttpStatus status;
        String reason;
        if (ex instanceof ResponseStatusException statusException) {
            HttpStatus resolved = HttpStatus.resolve(statusException.getStatusCode().value());
            status = resolved == null ? HttpStatus.BAD_REQUEST : resolved;
            reason = statusException.getReason();
        } else {
            // ServerWebInputException 继承自 ResponseStatusException，理论上走不到这里；
            // 兜底按缺参数/格式错误处理
            status = HttpStatus.BAD_REQUEST;
            reason = ex.getMessage();
        }
        AiGatewayErrorCode errorCode = status == HttpStatus.NOT_FOUND
                ? AiGatewayErrorCode.NOT_FOUND
                : AiGatewayErrorCode.BAD_REQUEST;
        String message = reason == null || reason.isBlank() ? errorCode.getMessage() : reason;
        return buildResponse(errorCode.getStatus(), errorCode.getType(), errorCode.getCode(), message, exchange, false);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<AiGatewayErrorRespDTO> handleGenericException(Exception ex, ServerWebExchange exchange) {
        log.error("unhandled gateway exception, requestId={}", resolveRequestId(exchange), ex);
        return buildResponse(ex, exchange);
    }

    private ResponseEntity<AiGatewayErrorRespDTO> buildResponse(Throwable throwable, ServerWebExchange exchange) {
        // 两种限流都得给 Retry-After：配额是自己的账，渠道限流是上游的账，
        // 客户端看到的都是“现在别打，等一会儿再来”，没有退避提示只能盲目重试
        long retryAfterSeconds = throwable instanceof AiGatewayClientException clientException
                && (AiGatewayErrorCode.QUOTA_EXCEEDED == clientException.getErrorCode()
                    || AiGatewayErrorCode.PROVIDER_RATE_LIMITED == clientException.getErrorCode())
                ? resolveRetryAfterSeconds()
                : 0L;
        AiGatewayErrorRespDTO body = AiGatewayErrorMapper.toResponse(throwable);
        return respond(body, exchange, retryAfterSeconds);
    }

    /**
     * 用显式状态码构造错误响应，供框架层异常复用。
     */
    private ResponseEntity<AiGatewayErrorRespDTO> buildResponse(Integer status, String type, String code,
                                                                String message, ServerWebExchange exchange,
                                                                boolean quotaRetryAfter) {
        AiGatewayErrorRespDTO body = AiGatewayErrorRespDTO.builder()
                .status(status)
                .message(message)
                .error(AiGatewayErrorRespDTO.ErrorDetail.builder()
                        .message(message)
                        .type(type)
                        .code(code)
                        .param(null)
                        .build())
                .build();
        return respond(body, exchange, quotaRetryAfter ? resolveRetryAfterSeconds() : 0L);
    }

    private ResponseEntity<AiGatewayErrorRespDTO> respond(AiGatewayErrorRespDTO body, ServerWebExchange exchange,
                                                          long retryAfterSeconds) {
        HttpHeaders headers = responseHeaders(exchange);
        if (retryAfterSeconds > 0) {
            headers.set("Retry-After", String.valueOf(retryAfterSeconds));
        }
        return ResponseEntity.status(body.getStatus())
                .headers(headers)
                .body(body);
    }

    private HttpHeaders responseHeaders(ServerWebExchange exchange) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Request-Id", resolveRequestId(exchange));
        return headers;
    }

    private String resolveRequestId(ServerWebExchange exchange) {
        if (exchange == null) {
            return UUID.randomUUID().toString();
        }
        String requestId = exchange.getRequest().getHeaders().getFirst("X-Request-Id");
        return requestId == null || requestId.isBlank() ? UUID.randomUUID().toString() : requestId;
    }

    private long resolveRetryAfterSeconds() {
        Long configured = properties.getRateLimit().getQuotaRetryAfterSeconds();
        return configured == null || configured <= 0 ? 60L : configured;
    }
}
