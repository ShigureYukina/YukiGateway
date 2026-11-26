package com.nageoffer.shortlink.aigateway.exception;

import lombok.Getter;

@Getter
public class AiGatewayClientException extends RuntimeException {

    private final AiGatewayErrorCode errorCode;

    public AiGatewayClientException(AiGatewayErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    /**
     * 保留原始异常，便于在日志里看到真正的上游失败原因。
     */
    public AiGatewayClientException(AiGatewayErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }
}
