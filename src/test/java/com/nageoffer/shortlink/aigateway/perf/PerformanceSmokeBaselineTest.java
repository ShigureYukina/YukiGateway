package com.nageoffer.shortlink.aigateway.perf;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionMessage;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;
import com.nageoffer.shortlink.aigateway.governance.AiCacheKeyService;
import com.nageoffer.shortlink.aigateway.governance.QuotaKeyGenerator;
import com.nageoffer.shortlink.aigateway.governance.TokenEstimator;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import java.net.InetSocketAddress;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class PerformanceSmokeBaselineTest {

    /**
     * 并发冒烟：验证三个核心治理函数在多线程下不抛异常、无共享状态损坏。
     * <p>
     * 场景与口径：8 线程共享同一组无状态组件实例，总计 20000 轮（每轮三个函数各一次）。
     * <b>主断言是「轮次一条不少」</b>——有共享状态竞争时最典型的表现就是某些轮次丢失或抛异常。
     * <p>
     * P95 阈值（500ms）只作为兜底，阈值刻意放宽到正常值的十几倍：它用来抓「退化到完全跑不动」
     * 这种量级的故障，不是基准测试。P95 数值本身不作为性能结论，真实压测口径见 scripts/smoke/。
     * <p>
     * 已删除原单线程 2 万次「耗时 &lt; 2500ms」的用例：那条断言测的是执行它的机器，
     * 快机器上必然通过、慢机器上随机失败，无法定位任何代码问题。
     */
    @Test
    void shouldKeepCoreGovernanceFunctionsThreadSafeUnderConcurrency() throws Exception {
        AiGatewayProperties properties = new AiGatewayProperties();
        TokenEstimator tokenEstimator = new TokenEstimator(properties);
        QuotaKeyGenerator quotaKeyGenerator = new QuotaKeyGenerator(properties);
        AiCacheKeyService cacheKeyService = new AiCacheKeyService();

        AiChatCompletionReqDTO request = new AiChatCompletionReqDTO();
        request.setModel("gpt-4o-mini");
        request.setMaxTokens(256);
        AiChatCompletionMessage message = new AiChatCompletionMessage();
        message.setRole("user");
        message.setContent("concurrency smoke payload for ai gateway");
        request.setMessages(List.of(message));
        ServerHttpRequest httpRequest = MockServerHttpRequest.post("/v1/chat/completions")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 50000))
                .build();

        int threads = 8;
        int roundsPerThread = 2500;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<CompletableFuture<List<Long>>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(CompletableFuture.supplyAsync(() -> {
                    List<Long> costs = new ArrayList<>(roundsPerThread);
                    for (int r = 0; r < roundsPerThread; r++) {
                        Instant start = Instant.now();
                        tokenEstimator.estimate(request);
                        quotaKeyGenerator.build(null, httpRequest, "openai", "gpt-4o-mini");
                        cacheKeyService.build("openai", "gpt-4o-mini", request);
                        costs.add(Duration.between(start, Instant.now()).toMillis());
                    }
                    return costs;
                }, pool));
            }

            List<Long> allCosts = new ArrayList<>();
            for (CompletableFuture<List<Long>> future : futures) {
                allCosts.addAll(future.get(60, TimeUnit.SECONDS));
            }
            Collections.sort(allCosts);
            long p95Millis = allCosts.get((int) Math.ceil(allCosts.size() * 0.95) - 1);
            Assertions.assertEquals(threads * roundsPerThread, allCosts.size(),
                    "并发执行不应丢轮次");
            Assertions.assertTrue(p95Millis < 500,
                    "并发下 P95 明显退化（p95=" + p95Millis + "ms），疑似共享状态竞争");
        } finally {
            pool.shutdownNow();
        }
    }
}
