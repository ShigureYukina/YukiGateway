package com.nageoffer.shortlink.aigateway.governance;

import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;

import java.util.Optional;

public interface SemanticCacheService {

    /**
     * 按租户查找语义缓存。
     * <p>
     * tenantId 必须参与缓存键：否则 A 租户的提问会命中 B 租户内容的缓存（审计 A4）。
     */
    Optional<String> find(String provider, String model, String tenantId, AiChatCompletionReqDTO request);

    /**
     * 按租户写入语义缓存。
     */
    void put(String provider, String model, String tenantId, AiChatCompletionReqDTO request, String response);
}
