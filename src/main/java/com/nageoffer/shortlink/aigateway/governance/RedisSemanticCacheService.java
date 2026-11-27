package com.nageoffer.shortlink.aigateway.governance;

import com.alibaba.fastjson2.JSON;
import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionMessage;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "short-link.ai-gateway.cache", name = "semantic-cache-enabled", havingValue = "true")
public class RedisSemanticCacheService implements SemanticCacheService {

    private static final String SEMANTIC_CACHE_PREFIX = "short-link:ai-gateway:semantic:";

    private static final String SEMANTIC_INDEX_PREFIX = "short-link:ai-gateway:semantic:index:";

    private static final String INDEX_SEPARATOR = "::";

    private final StringRedisTemplate stringRedisTemplate;

    private final AiGatewayProperties properties;

    @Override
    public Optional<String> find(String provider, String model, String tenantId, AiChatCompletionReqDTO request) {
        if (!properties.getCache().isSemanticCacheEnabled()) {
            return Optional.empty();
        }
        String normalizedContent = normalizeContent(request);
        if (isBlank(provider) || isBlank(model) || isBlank(tenantId) || normalizedContent.isBlank()) {
            return Optional.empty();
        }
        String contentHash = hashContent(normalizedContent);
        String exactCacheKey = buildCacheKey(provider, model, tenantId, contentHash);
        String exactMatch = stringRedisTemplate.opsForValue().get(exactCacheKey);
        if (exactMatch != null) {
            return Optional.of(exactMatch);
        }

        String indexKey = buildIndexKey(provider, model, tenantId);
        Set<String> indexedEntries = stringRedisTemplate.opsForZSet().reverseRange(indexKey, 0, -1);
        if (indexedEntries == null || indexedEntries.isEmpty()) {
            return Optional.empty();
        }

        double threshold = resolveThreshold();
        Set<String> requestTrigrams = buildTrigrams(normalizedContent);
        for (String indexedEntry : indexedEntries) {
            IndexedContent indexedContent = parseIndexedContent(indexedEntry);
            if (indexedContent == null || indexedContent.normalizedContent().isBlank()) {
                continue;
            }
            double similarity = calculateJaccardSimilarity(requestTrigrams, buildTrigrams(indexedContent.normalizedContent()));
            if (similarity < threshold) {
                continue;
            }
            String response = stringRedisTemplate.opsForValue().get(buildCacheKey(provider, model, tenantId, indexedContent.contentHash()));
            if (response != null) {
                return Optional.of(response);
            }
            stringRedisTemplate.opsForZSet().remove(indexKey, indexedEntry);
        }
        return Optional.empty();
    }

    @Override
    public void put(String provider, String model, String tenantId, AiChatCompletionReqDTO request, String response) {
        if (!properties.getCache().isSemanticCacheEnabled()) {
            return;
        }
        String normalizedContent = normalizeContent(request);
        if (isBlank(provider) || isBlank(model) || isBlank(tenantId) || normalizedContent.isBlank() || isBlank(response)) {
            return;
        }
        Duration ttl = properties.getCache().getTtl();
        String contentHash = hashContent(normalizedContent);
        String exactCacheKey = buildCacheKey(provider, model, tenantId, contentHash);
        String indexKey = buildIndexKey(provider, model, tenantId);
        long now = System.currentTimeMillis();

        String indexValue = toIndexedValue(contentHash, truncateForIndex(normalizedContent));
        stringRedisTemplate.opsForValue().set(exactCacheKey, response, ttl);
        stringRedisTemplate.opsForZSet().add(indexKey, indexValue, now);
        stringRedisTemplate.expire(indexKey, ttl);
        trimIndex(indexKey);
    }

    /**
     * 裁剪索引，避免 ZSet 随请求量无界增长。
     * <p>
     * 索引是按模型全量扫描做相似度比较的，条目数直接决定每次查找的代价，
     * 因此必须给出上界，按写入时间淘汰最旧条目。
     */
    private void trimIndex(String indexKey) {
        Integer maxEntries = properties.getCache().getSemanticIndexMaxEntries();
        if (maxEntries == null || maxEntries <= 0) {
            return;
        }
        Long size = stringRedisTemplate.opsForZSet().zCard(indexKey);
        if (size == null || size <= maxEntries) {
            return;
        }
        stringRedisTemplate.opsForZSet().removeRange(indexKey, 0, size - maxEntries - 1);
    }

    private String truncateForIndex(String content) {
        Integer maxLength = properties.getCache().getSemanticIndexMaxContentLength();
        if (maxLength == null || maxLength <= 0 || content.length() <= maxLength) {
            return content;
        }
        return content.substring(0, maxLength);
    }

    private String normalizeContent(AiChatCompletionReqDTO request) {
        if (request == null || request.getMessages() == null || request.getMessages().isEmpty()) {
            return "";
        }
        // 必须纳入 system / assistant / tool 消息与工具调用元数据：
        // 只看 user 文本会让「同 user 问题、不同 system 指令或不同工具」互相命中（审计 A5/A6）。
        return request.getMessages().stream()
                .filter(Objects::nonNull)
                .map(message -> {
                    String role = message.getRole() == null ? "" : message.getRole().toLowerCase();
                    String content = message.getContent() == null
                            ? ""
                            : ContentTextExtractor.text(message.getContent());
                    String extra = message.getUnmapped() == null || message.getUnmapped().isEmpty()
                            ? ""
                            : JSON.toJSONString(message.getUnmapped());
                    return role + ":" + content + (extra.isEmpty() ? "" : ":" + extra);
                })
                .map(String::trim)
                .filter(content -> !content.isBlank())
                .map(content -> content.toLowerCase().replaceAll("\\s+", " "))
                .collect(Collectors.joining("\n"))
                .trim();
    }

    private String buildCacheKey(String provider, String model, String tenantId, String contentHash) {
        // 租户段必须在最前：否则同一 provider/model 下不同租户的内容会互相命中（审计 A4）
        return SEMANTIC_CACHE_PREFIX + tenantId + ":" + provider + ":" + model + ":" + contentHash;
    }

    private String buildIndexKey(String provider, String model, String tenantId) {
        return SEMANTIC_INDEX_PREFIX + tenantId + ":" + provider + ":" + model;
    }

    private String hashContent(String normalizedContent) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(normalizedContent.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(hashed.length * 2);
            for (byte value : hashed) {
                builder.append(String.format("%02x", value));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private String toIndexedValue(String contentHash, String normalizedContent) {
        String encodedContent = Base64.getUrlEncoder().encodeToString(normalizedContent.getBytes(StandardCharsets.UTF_8));
        return contentHash + INDEX_SEPARATOR + encodedContent;
    }

    private IndexedContent parseIndexedContent(String indexedEntry) {
        if (isBlank(indexedEntry)) {
            return null;
        }
        int separatorIndex = indexedEntry.indexOf(INDEX_SEPARATOR);
        if (separatorIndex <= 0 || separatorIndex + INDEX_SEPARATOR.length() >= indexedEntry.length()) {
            return null;
        }
        String contentHash = indexedEntry.substring(0, separatorIndex);
        String encodedContent = indexedEntry.substring(separatorIndex + INDEX_SEPARATOR.length());
        try {
            String normalizedContent = new String(Base64.getUrlDecoder().decode(encodedContent), StandardCharsets.UTF_8);
            return new IndexedContent(contentHash, normalizedContent);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private Set<String> buildTrigrams(String normalizedContent) {
        if (normalizedContent == null || normalizedContent.isBlank()) {
            return Collections.emptySet();
        }
        if (normalizedContent.length() < 3) {
            return Set.of(normalizedContent);
        }
        Set<String> trigrams = new HashSet<>();
        for (int index = 0; index <= normalizedContent.length() - 3; index++) {
            trigrams.add(normalizedContent.substring(index, index + 3));
        }
        return trigrams;
    }

    private double calculateJaccardSimilarity(Set<String> left, Set<String> right) {
        if (left.isEmpty() && right.isEmpty()) {
            return 1D;
        }
        if (left.isEmpty() || right.isEmpty()) {
            return 0D;
        }
        Set<String> union = new HashSet<>(left);
        union.addAll(right);
        Set<String> intersection = new HashSet<>(left);
        intersection.retainAll(right);
        if (union.isEmpty()) {
            return 0D;
        }
        return (double) intersection.size() / union.size();
    }

    private double resolveThreshold() {
        Double threshold = properties.getCache().getSemanticSimilarityThreshold();
        if (threshold == null) {
            return 0.85D;
        }
        return Math.max(0D, Math.min(1D, threshold));
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private record IndexedContent(String contentHash, String normalizedContent) {
    }
}
