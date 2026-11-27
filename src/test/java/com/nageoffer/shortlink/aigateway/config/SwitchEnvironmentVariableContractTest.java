package com.nageoffer.shortlink.aigateway.config;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 每个功能开关都必须有 {@code AI_GATEWAY_*} 环境变量口子。
 * <p>
 * <b>为什么值得单独一条测试</b>：容器化部署时改配置只能靠环境变量，没人会去改镜像里的 yml。
 * 一个开关如果在 yml 里写死，部署方就只剩两条路：
 * <ol>
 *   <li>用 Spring 的宽松绑定写 {@code SHORTLINK_AIGATEWAY_TENANT_ENABLED}——把配置键的连字符去掉、
 *       整体大写；这跟项目里其余 {@code AI_GATEWAY_XXX} 完全不像，配了会以为没生效；</li>
 *   <li>挂载一份改过的 yml 覆盖镜像内容——要维护分叉配置，容易漂移。</li>
 * </ol>
 * 两条都不是好路。这条测试把「新加开关时忘了留环境变量口子」变成构建期失败。
 * <p>
 * <b>本轮它真的抓到了东西</b>：初版写出来时，{@code plugin.enabled}、{@code rate-limit.enabled}、
 * {@code cache.enabled}、{@code safety.enabled}、{@code sync.price.enabled}、{@code sync.model.enabled}
 * 六个真开关全是硬编码——容器里根本改不了。
 */
class SwitchEnvironmentVariableContractTest {

    private static final Path APPLICATION_YML = Path.of("src/main/resources/application.yml");

    /**
     * 集合元素上的 enabled 不是功能开关，是「这一条配置项本身启不启用」。
     * <p>
     * 它们由配置文件或数据库驱动（一条 API Key、一个租户策略），逐个给环境变量口子既做不到
     * 也没意义——真正的开关是「要不要用数据库里的这批配置」。
     */
    private static final Set<String> COLLECTION_CONTAINERS = Set.of(
            "api-keys",
            "model-policies",
            "quota-policies",
            "provider-groups",
            "channel-enabled"
    );

    /**
     * 不走 {@code AI_GATEWAY_} 前缀的变量，都是行业惯例或第三方契约。
     * <p>
     * 每加一条必须写清理由，否则这个白名单会长成垃圾场。
     */
    private static final Set<String> EXTERNAL_VARIABLE_PREFIXES = Set.of(
            // OpenAI / Anthropic 官方 SDK 的通用约定名，改名反而增加部署方心智负担
            "OPENAI_",
            "ANTHROPIC_",
            // Spring Boot 标准变量：docker / k8s 部署脚本普遍直接设
            "REDIS_HOST",
            "REDIS_PORT",
            "SERVER_PORT",
            // Dockerfile / compose 用的构建参数，不是应用配置
            "IMAGE_PREFIX"
    );

    @Test
    void everyFeatureSwitchHasAnExplicitEnvironmentVariable() throws IOException {
        List<Finding> missing = findHardcodedSwitches();

        Assertions.assertTrue(missing.isEmpty(),
                "以下开关在 application.yml 里写死，容器部署时无环境变量可改。"
                        + "请改成 ${AI_GATEWAY_XXX:默认值} 形式（缺省值即当前硬编码值）：\n"
                        + String.join("\n", missing.stream().map(Finding::toString).toList())
                        + "\n若确实不是功能开关（例如集合元素自身的 enabled），把它的父键加进 COLLECTION_CONTAINERS。");
    }

    /**
     * 反向兜底：确认解析真的走到了开关行。
     * <p>
     * 没有这条，上面那条在「正则失配、一个都没扫到」时也会绿——那是最坏的假绿。
     */
    @Test
    void parserActuallyFindsSwitches() throws IOException {
        String content = Files.readString(APPLICATION_YML, StandardCharsets.UTF_8);
        long switchLikeLines = content.lines()
                .filter(each -> each.strip().startsWith("enabled:"))
                .count();
        Assertions.assertTrue(switchLikeLines >= 10,
                "application.yml 里只找到 " + switchLikeLines + " 个 enabled 行，解析或文件结构可能已变");
    }

    /**
     * 解析器守门：拆分出来的路径必须是完整层级，不能退化成只看叶子键。
     * <p>
     * 初版就是这样错的：路径记为 {@code short-link.enabled}，九个不同层级的开关挤成同一个名字，
     * 报错信息里根本看不出是哪个。
     */
    @Test
    void reportedPathsAreFullyQualified() throws IOException {
        for (Finding finding : findHardcodedSwitches()) {
            Assertions.assertTrue(finding.key().split("\\.").length >= 3,
                    "报出的路径太短，说明层级解析有问题：" + finding.key());
        }
    }

    /**
     * 环境变量命名统一以 {@code AI_GATEWAY_} 开头（行业惯例名除外）。
     * <p>
     * 这条守的是另一半歧义：有人留了口子但起个 {@code TENANT_ENABLED} 之类的短名，
     * 与其余开关不一致，同样让人猜。
     */
    @Test
    void environmentVariableNamesFollowTheSharedPrefix() throws IOException {
        String content = Files.readString(APPLICATION_YML, StandardCharsets.UTF_8);
        Matcher matcher = Pattern.compile("\\$\\{([A-Za-z0-9_]+)(?::[^}]*)?}").matcher(content);

        TreeSet<String> nonStandard = new TreeSet<>();
        int matched = 0;
        while (matcher.find()) {
            String name = matcher.group(1);
            matched++;
            if (name.startsWith("AI_GATEWAY_")) {
                continue;
            }
            if (EXTERNAL_VARIABLE_PREFIXES.stream().anyMatch(name::startsWith)) {
                continue;
            }
            nonStandard.add(name);
        }

        Assertions.assertTrue(matched >= 15,
                "只解析到 " + matched + " 个占位符，正则或文件结构可能已变");
        Assertions.assertTrue(nonStandard.isEmpty(),
                "这些环境变量没有用 AI_GATEWAY_ 前缀，与项目其余开关不一致：" + nonStandard);
    }

    /**
     * 按缩进维护路径栈，找出 {@code short-link.ai-gateway.*} 下写死的 {@code enabled}。
     * <p>
     * 用 {@link ArrayDeque} 时最容易踩的是迭代方向：{@code addLast} 追加后，
     * {@code iterator()} 才是「根 → 叶」，{@code descendingIterator()} 恰好相反。
     * 初版两个坑一起踩了（用 {@code push} 压栈顶、再从栈顶读），拼出的路径整个倒过来，
     * 于是 {@code startsWith("short-link.ai-gateway")} 永远不匹配，测试假绿。
     */
    private List<Finding> findHardcodedSwitches() throws IOException {
        List<String> lines = Files.readAllLines(APPLICATION_YML, StandardCharsets.UTF_8);
        List<Finding> missing = new ArrayList<>();

        // 每层存缩进；键名另存一份，两者同索引对应同一层
        Deque<Integer> indents = new ArrayDeque<>();
        Deque<String> names = new ArrayDeque<>();

        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("-")) {
                continue;
            }
            int indent = line.length() - line.stripLeading().length();
            Matcher keyMatcher = Pattern.compile("^([A-Za-z0-9_.-]+):\\s*(.*)$").matcher(trimmed);
            if (!keyMatcher.find()) {
                continue;
            }
            String key = keyMatcher.group(1);
            String value = keyMatcher.group(2);

            // 弹出所有缩进 >= 当前的层：同缩进的是兄弟键，不该留在路径里
            while (!indents.isEmpty() && indents.peekLast() >= indent) {
                indents.pollLast();
                names.pollLast();
            }

            // addLast 追加 + iterator() 顺序遍历 = 从根到当前键
            StringBuilder path = new StringBuilder();
            for (String each : names) {
                path.append(each).append('.');
            }
            path.append(key);
            String fullPath = path.toString();

            if ("enabled".equals(key)
                    && fullPath.startsWith("short-link.ai-gateway")
                    && !value.contains("${AI_GATEWAY_")) {
                if (!isCollectionMember(fullPath)) {
                    missing.add(new Finding(fullPath, index + 1, trimmed));
                }
            }

            indents.addLast(indent);
            names.addLast(key);
        }
        return missing;
    }

    /**
     * 判断这个 {@code enabled} 是不是「集合里某一条配置自身的启用位」。
     * <p>
     * 形如 {@code tenant.api-keys.demo-key.enabled}：真正定义集合的键是 {@code api-keys}，
     * 中间还夹着一层具名条目 {@code demo-key}。所以不能只看紧邻父键，
     * 要沿路径往上找有没有集合容器键。
     */
    private boolean isCollectionMember(String fullPath) {
        String[] segments = fullPath.split("\\.");
        for (String segment : segments) {
            if (COLLECTION_CONTAINERS.contains(segment)) {
                return true;
            }
        }
        return false;
    }

    private record Finding(String key, int lineNumber, String source) {

        @Override
        public String toString() {
            return "  - 第 " + lineNumber + " 行 " + key + "  ->  " + source;
        }
    }
}
