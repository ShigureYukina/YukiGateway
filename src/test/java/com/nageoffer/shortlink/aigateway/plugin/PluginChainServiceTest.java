package com.nageoffer.shortlink.aigateway.plugin;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 插件链的解析与执行顺序。
 * <p>
 * 这个类此前分支覆盖率是 0：其他测试把它整个 mock 掉，插件的启用判断、去重、
 * 排序、以及"响应阶段倒序执行"这些真实逻辑一行都没跑过。
 * <p>
 * 三条最容易被改错、又最难从外部观察的规则，在这里各钉一条：
 * <ul>
 *   <li>响应阶段必须<b>倒序</b>执行——前置按 A→B 加工，收尾就得 B→A，否则装饰被套反；</li>
 *   <li>同名插件在 全局/渠道/渠道+模型 三处都配了只能执行<b>一次</b>；</li>
 *   <li>{@code plugin-enabled-map} 里关掉的插件，即使出现在 global 里也不执行。</li>
 * </ul>
 */
class PluginChainServiceTest {

    private AiGatewayProperties properties;

    /** 两个插件共享同一个记录列表，才能拿到跨插件的真实执行顺序。 */
    private final List<String> journal = new ArrayList<>();

    private RecordingPlugin first;

    private RecordingPlugin second;

    private PluginChainService service;

    @BeforeEach
    void setUp() {
        properties = new AiGatewayProperties();
        properties.getPlugin().setEnabled(true);
        journal.clear();
        first = new RecordingPlugin("plugin-a", 10, "A", journal);
        second = new RecordingPlugin("plugin-b", 20, "B", journal);
        service = new PluginChainService(List.of(first, second), properties);
    }

    @Test
    void shouldRunBeforeRequestInAscendingOrder() {
        properties.getPlugin().setGlobalPlugins(List.of("plugin-b", "plugin-a"));
        properties.getPlugin().setPluginEnabledMap(Map.of("plugin-a", true, "plugin-b", true));

        service.executeBeforeRequest(requestContext());

        // 配置里 b 在前，但 order 小的 a 必须先跑：顺序由 order 决定，不由配置书写顺序决定
        Assertions.assertEquals(List.of("plugin-a:before", "plugin-b:before"), journal);
    }

    @Test
    void shouldRunAfterResponseInReverseOrder() {
        properties.getPlugin().setGlobalPlugins(List.of("plugin-a", "plugin-b"));
        properties.getPlugin().setPluginEnabledMap(Map.of("plugin-a", true, "plugin-b", true));

        String result = service.executeAfterResponse(responseContext("body"));

        // 倒序：b 先收尾，a 最后收尾
        Assertions.assertEquals(List.of("plugin-b:after", "plugin-a:after"), journal);
        // 每个插件都拿到了上一个插件的输出，而不是原始的 body
        Assertions.assertEquals("A[B[body]]", result);
    }

    @Test
    void shouldExecuteDuplicatePluginOnlyOnce() {
        // 同名插件同时在全局与渠道级出现：只能执行一次
        properties.getPlugin().setGlobalPlugins(List.of("plugin-a"));
        properties.getPlugin().setRoutePlugins(Map.of("openai", List.of("plugin-a")));
        properties.getPlugin().setPluginEnabledMap(Map.of("plugin-a", true));

        service.executeBeforeRequest(requestContext());

        Assertions.assertEquals(List.of("plugin-a:before"), journal);
    }

    @Test
    void shouldSkipPluginDisabledInEnabledMap() {
        // 出现在 global 里但 enabled-map 置 false：不执行
        properties.getPlugin().setGlobalPlugins(List.of("plugin-a", "plugin-b"));
        properties.getPlugin().setPluginEnabledMap(Map.of("plugin-a", true, "plugin-b", false));

        service.executeBeforeRequest(requestContext());

        Assertions.assertEquals(List.of("plugin-a:before"), journal);
        Assertions.assertFalse(journal.contains("plugin-b:before"), "被关掉的插件不应被执行");
    }

    @Test
    void shouldSkipUnknownPluginNameWithoutFailing() {
        // 配置里写了一个没有实现的名字：跳过即可，不能让整个请求失败
        properties.getPlugin().setGlobalPlugins(List.of("plugin-a", "plugin-does-not-exist"));
        properties.getPlugin().setPluginEnabledMap(Map.of("plugin-a", true, "plugin-does-not-exist", true));

        Assertions.assertDoesNotThrow(() -> service.executeBeforeRequest(requestContext()));
        Assertions.assertEquals(List.of("plugin-a:before"), journal);
    }

    @Test
    void shouldPickUpProviderAndModelScopedPlugins() {
        properties.getPlugin().setGlobalPlugins(List.of());
        properties.getPlugin().setRoutePlugins(Map.of(
                "openai", List.of("plugin-b"),
                "openai:gpt-4o", List.of("plugin-a")));
        properties.getPlugin().setPluginEnabledMap(Map.of("plugin-a", true, "plugin-b", true));

        service.executeBeforeRequest(requestContext());

        // 渠道级与"渠道:模型"级都要生效，且按 order 统一排序
        Assertions.assertEquals(List.of("plugin-a:before", "plugin-b:before"), journal);
    }

    @Test
    void shouldNotRunProviderScopedPluginForAnotherProvider() {
        properties.getPlugin().setGlobalPlugins(List.of());
        properties.getPlugin().setRoutePlugins(Map.of("claude", List.of("plugin-a")));
        properties.getPlugin().setPluginEnabledMap(Map.of("plugin-a", true));

        service.executeBeforeRequest(requestContext());

        Assertions.assertTrue(journal.isEmpty(), "别的渠道的插件不该跑在当前渠道上");
    }

    @Test
    void shouldDoNothingWhenPluginFeatureDisabled() {
        properties.getPlugin().setEnabled(false);
        properties.getPlugin().setGlobalPlugins(List.of("plugin-a"));
        properties.getPlugin().setPluginEnabledMap(Map.of("plugin-a", true));

        service.executeBeforeRequest(requestContext());
        String result = service.executeAfterResponse(responseContext("untouched"));

        Assertions.assertTrue(journal.isEmpty(), "总开关关闭时任何插件都不执行");
        Assertions.assertEquals("untouched", result);
    }

    @Test
    void shouldReturnOriginalBodyWhenNoPluginResolved() {
        properties.getPlugin().setGlobalPlugins(List.of());

        String result = service.executeAfterResponse(responseContext("plain"));

        Assertions.assertEquals("plain", result);
    }

    private PluginRequestContext requestContext() {        return PluginRequestContext.builder()
                .provider("openai")
                .model("gpt-4o")
                .requestId("req-1")
                .build();
    }

    private PluginResponseContext responseContext(String body) {
        return PluginResponseContext.builder()
                .provider("openai")
                .model("gpt-4o")
                .requestId("req-1")
                .responseBody(body)
                .build();
    }

    /**
     * 记录调用顺序，并把响应体包一层，用来验证"下一个插件拿到的是上一个插件的输出"。
     */
    private static final class RecordingPlugin implements AiGatewayPlugin {

        private final String name;

        private final int order;

        private final String marker;

        private final List<String> journal;

        private RecordingPlugin(String name, int order, String marker, List<String> journal) {
            this.name = name;
            this.order = order;
            this.marker = marker;
            this.journal = journal;
        }

        @Override
        public String pluginName() {
            return name;
        }

        @Override
        public int order() {
            return order;
        }

        @Override
        public void beforeRequest(PluginRequestContext context) {
            journal.add(name + ":before");
        }

        @Override
        public String afterResponse(PluginResponseContext context) {
            journal.add(name + ":after");
            return marker + "[" + context.getResponseBody() + "]";
        }
    }
}
