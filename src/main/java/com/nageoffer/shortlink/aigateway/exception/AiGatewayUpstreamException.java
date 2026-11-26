package com.nageoffer.shortlink.aigateway.exception;

import lombok.Getter;

@Getter
public class AiGatewayUpstreamException extends RuntimeException {

    private final Integer status;

    private final boolean retriable;

    /**
     * 面向客户端的简短原因；完整上游响应体只进日志，不回传给调用方。
     * <p>
     * 上游错误体常带 Key 掩码、账号信息、控制台链接等只该运维看的内容，
     * 原样透传等于把上游的运维细节和部分凭据线索交给任意客户端。
     */
    private final String clientMessage;

    public AiGatewayUpstreamException(Integer status, String message, boolean retriable) {
        this(status, message, retriable, message);
    }

    public AiGatewayUpstreamException(Integer status, String message, boolean retriable, String clientMessage) {
        super(message);
        this.status = status;
        this.retriable = retriable;
        this.clientMessage = clientMessage == null || clientMessage.isBlank() ? message : clientMessage;
    }
}
