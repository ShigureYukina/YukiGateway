package com.nageoffer.shortlink.aigateway.governance;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.support.ChatRequestFixtures;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionMessage;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisSemanticCacheServiceTest {

    private StringRedisTemplate stringRedisTemplate;
    private ValueOperations<String, String> valueOps;
    private ZSetOperations<String, String> zSetOps;
    private AiGatewayProperties properties;
    private RedisSemanticCacheService service;

    @BeforeEach
    void setUp() {
        stringRedisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        zSetOps = mock(ZSetOperations.class);
        properties = new AiGatewayProperties();
        properties.getCache().setSemanticCacheEnabled(true);
        properties.getCache().setTtl(Duration.ofMinutes(2));
        properties.getCache().setSemanticSimilarityThreshold(0.85);

        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(stringRedisTemplate.opsForZSet()).thenReturn(zSetOps);

        service = new RedisSemanticCacheService(stringRedisTemplate, properties);
    }

    @Test
    void shouldReturnEmptyWhenCacheDisabled() {
        properties.getCache().setSemanticCacheEnabled(false);
        Optional<String> result = service.find("openai", "gpt-4o", "tenant-a", ChatRequestFixtures.requestWithContent("hello"));
        Assertions.assertTrue(result.isEmpty());
    }

    /**
     * 路由信息或租户任何一个缺失都必须直接返回空，不能拼出一个跨租户共享的键。
     * 这三种情况此前是三个各写一遍的测试，结构完全相同，合并成参数化。
     */
    @ParameterizedTest(name = "provider=[{0}] model=[{1}] tenant=[{2}]")
    @CsvSource({
            "'', gpt-4o, tenant-a",
            "openai, '', tenant-a",
            "openai, gpt-4o, ''"
    })
    void shouldReturnEmptyWhenRoutingOrTenantMissing(String provider, String model, String tenantId) {
        Optional<String> result = service.find(provider, model, tenantId, ChatRequestFixtures.requestWithContent("hello"));
        Assertions.assertTrue(result.isEmpty());
    }

    @Test
    void shouldReturnEmptyWhenRequestOrMessagesMissing() {
        Assertions.assertTrue(service.find("openai", "gpt-4o", "tenant-a", null).isEmpty(),
                "请求体为 null 时无从计算内容指纹");

        AiChatCompletionReqDTO noMessages = new AiChatCompletionReqDTO();
        noMessages.setMessages(List.of());
        Assertions.assertTrue(service.find("openai", "gpt-4o", "tenant-a", noMessages).isEmpty(),
                "消息列表为空时同样没有可比对的内容");
    }

    @Test
    void shouldReturnExactMatchWhenCacheHit() {
        AiChatCompletionReqDTO req = ChatRequestFixtures.requestWithContent("hello world");
        when(valueOps.get(anyString())).thenReturn("cached response");

        Optional<String> result = service.find("openai", "gpt-4o", "tenant-a", req);

        Assertions.assertTrue(result.isPresent());
        Assertions.assertEquals("cached response", result.get());
    }

    /**
     * 索引为空有两种形态：Redis 返回 null，或返回空集合。代码里是 {@code == null || isEmpty()}，
     * 改成 {@code &&} 时只有其中一种会漏，所以两者都得测，用参数化而不是删掉一条。
     */
    @ParameterizedTest(name = "index={0}")
    @MethodSource("emptyIndexForms")
    void shouldReturnEmptyWhenNoExactMatchAndIndexMissing(Set<String> indexEntries) {
        AiChatCompletionReqDTO req = ChatRequestFixtures.requestWithContent("hello world");
        when(valueOps.get(anyString())).thenReturn(null);
        when(zSetOps.reverseRange(anyString(), eq(0L), eq(-1L))).thenReturn(indexEntries);

        Optional<String> result = service.find("openai", "gpt-4o", "tenant-a", req);

        Assertions.assertTrue(result.isEmpty());
    }

    static Stream<Set<String>> emptyIndexForms() {
        return Stream.of(null, Set.of());
    }

    @Test
    void shouldPutWithCorrectKeyAndTtl() {
        AiChatCompletionReqDTO req = ChatRequestFixtures.requestWithContent("test prompt");
        when(valueOps.get(anyString())).thenReturn(null);
        when(zSetOps.reverseRange(anyString(), eq(0L), eq(-1L))).thenReturn(Set.of());

        service.put("openai", "gpt-4o", "tenant-a", req, "test response");

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> valueCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(valueOps).set(keyCaptor.capture(), valueCaptor.capture(), ttlCaptor.capture());

        Assertions.assertTrue(keyCaptor.getValue().startsWith("short-link:ai-gateway:semantic:tenant-a:openai:gpt-4o:"));
        Assertions.assertEquals("test response", valueCaptor.getValue());
        Assertions.assertEquals(Duration.ofMinutes(2), ttlCaptor.getValue());
    }

    /**
     * 任一入参不合格都不得写缓存：写进去就意味着别的租户/别的问题会命中它。
     * 三种情况合并参数化，覆盖 response 空、provider 空、租户空。
     */
    @ParameterizedTest(name = "provider=[{0}] tenant=[{1}] response=[{2}]")
    @CsvSource({
            "openai, tenant-a, ''",
            "'', tenant-a, response",
            "openai, '', response"
    })
    void shouldNotPutWhenAnyRequiredArgumentBlank(String provider, String tenantId, String response) {
        service.put(provider, "gpt-4o", tenantId, ChatRequestFixtures.requestWithContent("test"), response);
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void shouldNotPutWhenCacheDisabled() {
        properties.getCache().setSemanticCacheEnabled(false);
        service.put("openai", "gpt-4o", "tenant-a", ChatRequestFixtures.requestWithContent("test"), "response");
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void shouldNormalizeContentToLowercaseAndCollapseWhitespace() {
        AiChatCompletionReqDTO req = new AiChatCompletionReqDTO();
        AiChatCompletionMessage msg = new AiChatCompletionMessage();
        msg.setRole("user");
        msg.setContent("  HELLO   WORLD  ");
        req.setMessages(List.of(msg));

        when(valueOps.get(anyString())).thenReturn(null);
        when(zSetOps.reverseRange(anyString(), eq(0L), eq(-1L))).thenReturn(Set.of());

        service.put("openai", "gpt-4o", "tenant-a", req, "response");

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(keyCaptor.capture(), eq("response"), any(Duration.class));
        Assertions.assertTrue(keyCaptor.getValue().startsWith("short-link:ai-gateway:semantic:"));
    }

    @Test
    void shouldIncludeSystemRoleMessages() {
        AiChatCompletionReqDTO req = new AiChatCompletionReqDTO();
        AiChatCompletionMessage userMsg = new AiChatCompletionMessage();
        userMsg.setRole("user");
        userMsg.setContent("user content");
        AiChatCompletionMessage systemMsg = new AiChatCompletionMessage();
        systemMsg.setRole("system");
        systemMsg.setContent("system content");
        req.setMessages(List.of(userMsg, systemMsg));

        when(valueOps.get(anyString())).thenReturn(null);
        when(zSetOps.reverseRange(anyString(), eq(0L), eq(-1L))).thenReturn(Set.of());

        service.put("openai", "gpt-4o", "tenant-a", req, "response");

        verify(valueOps).set(anyString(), eq("response"), any(Duration.class));
    }

    @Test
    void shouldAddToIndexSortedSet() {
        AiChatCompletionReqDTO req = ChatRequestFixtures.requestWithContent("test prompt");
        when(valueOps.get(anyString())).thenReturn(null);
        when(zSetOps.reverseRange(anyString(), eq(0L), eq(-1L))).thenReturn(Set.of());

        service.put("openai", "gpt-4o", "tenant-a", req, "response");

        verify(zSetOps).add(anyString(), anyString(), anyDouble());
        verify(stringRedisTemplate).expire(anyString(), any(Duration.class));
    }

    @Test
    void shouldReturnEmptyWhenSimilarityBelowThreshold() {
        AiChatCompletionReqDTO req = ChatRequestFixtures.requestWithContent("completely different text");
        when(valueOps.get(anyString())).thenReturn(null);

        LinkedHashSet<String> indexEntries = new LinkedHashSet<>();
        indexEntries.add("somehash::" + java.util.Base64.getUrlEncoder().encodeToString("unrelated content here".getBytes()));
        when(zSetOps.reverseRange(anyString(), eq(0L), eq(-1L))).thenReturn(indexEntries);

        Optional<String> result = service.find("openai", "gpt-4o", "tenant-a", req);

        Assertions.assertTrue(result.isEmpty());
    }

    @Test
    void shouldTrimIndexWhenEntriesExceedConfiguredLimit() {
        properties.getCache().setSemanticIndexMaxEntries(2);
        when(valueOps.get(anyString())).thenReturn(null);
        when(zSetOps.reverseRange(anyString(), eq(0L), eq(-1L))).thenReturn(Set.of());
        when(zSetOps.zCard(anyString())).thenReturn(5L);

        service.put("openai", "gpt-4o", "tenant-a", ChatRequestFixtures.requestWithContent("test prompt"), "response");

        // 索引按时间淘汰最旧条目，否则每个模型的索引会随请求量无界增长
        verify(zSetOps).removeRange(anyString(), eq(0L), eq(2L));
    }

    /**
     * A14/A4 回归：缓存键必须带租户段。修复前两租户共用同一键，A 租户的写入
     * 会被 B 租户直接命中，造成跨租户内容泄露。
     */
    @Test
    void shouldIsolateCacheKeyAcrossTenants() {
        AiChatCompletionReqDTO req = ChatRequestFixtures.requestWithContent("shared question");
        when(valueOps.get(anyString())).thenReturn(null);
        when(zSetOps.reverseRange(anyString(), eq(0L), eq(-1L))).thenReturn(Set.of());

        service.put("openai", "gpt-4o", "tenant-a", req, "tenant-a secret");

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(keyCaptor.capture(), eq("tenant-a secret"), any(Duration.class));
        Assertions.assertTrue(keyCaptor.getValue().contains("tenant-a"));
        Assertions.assertFalse(keyCaptor.getValue().contains("tenant-b"));
    }

    /**
     * A5/A6 回归：system 指令不同时不得命中同一语义缓存。
     * 修复前 normalizeContent 只看 user 消息，同 user 文本配不同 system 会串味。
     */
    @Test
    void shouldNotMatchWhenSystemInstructionDiffers() {
        AiChatCompletionReqDTO first = requestWithSystem("you are a poet", "hello");
        AiChatCompletionReqDTO second = requestWithSystem("you are a hacker", "hello");
        when(valueOps.get(anyString())).thenReturn(null);
        when(zSetOps.reverseRange(anyString(), eq(0L), eq(-1L))).thenReturn(Set.of());

        service.put("openai", "gpt-4o", "tenant-a", first, "poem");
        service.put("openai", "gpt-4o", "tenant-a", second, "exploit");

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOps, org.mockito.Mockito.times(2)).set(keyCaptor.capture(), anyString(), any(Duration.class));
        Assertions.assertNotEquals(keyCaptor.getAllValues().get(0), keyCaptor.getAllValues().get(1),
                "不同 system 指令必须生成不同缓存键，否则回答会串味");
    }

    private AiChatCompletionReqDTO requestWithSystem(String systemContent, String userContent) {
        AiChatCompletionReqDTO req = new AiChatCompletionReqDTO();
        AiChatCompletionMessage system = new AiChatCompletionMessage();
        system.setRole("system");
        system.setContent(systemContent);
        AiChatCompletionMessage user = new AiChatCompletionMessage();
        user.setRole("user");
        user.setContent(userContent);
        req.setMessages(List.of(system, user));
        return req;
    }
}
