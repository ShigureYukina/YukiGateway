package com.nageoffer.shortlink.aigateway.console;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 控制台的静态契约：HTML 与 JS 之间的「隐式接口」。
 * <p>
 * <b>为什么这是个真问题</b>：控制台是一份 1500 行的原生 JS 加一份 590 行的 HTML，
 * 两者靠 {@code id} 字符串耦合——JS 里 143 个 {@code getElementById("xxx")} 全靠手写对得上。
 * 改 HTML 时删掉一个 id、或改 JS 时打错一个字母，都不报编译错；表现是打开控制台后
 * 那个按钮点了没反应、或者某块数据永远空白。构建期没有任何东西会发现它。
 * <p>
 * 这里不引入 Node 工具链（项目没有 {@code package.json}，为一份静态文件引一套 npm 依赖不划算），
 * 而是用 JVM 侧的正则做<b>静态契约检查</b>。它能抓住的正是最容易犯也最贵的错：
 * 引用了不存在的 id、调用了不存在的后端路径。
 * <p>
 * <b>它不能做的事</b>（写清楚，免得被当成"前端已有测试"）：
 * <ul>
 *   <li>不执行 JS，因此验不出逻辑错误（if 写反、循环边界）；</li>
 *   <li>不渲染，因此验不出布局、样式、遮挡；</li>
 *   <li>不跑浏览器，因此验不出真实交互与竞态。</li>
 * </ul>
 * 这些需要 e2e 工具（Playwright 一类），本项目的取舍见控制台测试说明。
 */
class ConsoleStaticContractTest {

    private static final Path CONSOLE_DIR = Path.of("src/main/resources/static/gateway-console");

    private static final Path INDEX_HTML = CONSOLE_DIR.resolve("index.html");

    private static final Path MAIN_JS = CONSOLE_DIR.resolve("main.js");

    /**
     * JS 里所有 {@code getElementById("...")} 引用的 id，必须都在 HTML 里定义。
     * <p>
     * 这条守的是最常见的一种破法：改 HTML 时删了元素，忘了改 JS。
     * 运行时表现是 {@code el 为 null} 然后静默不绑定事件——页面看起来正常，功能没了。
     */
    @Test
    void everyElementIdReferencedByJsExistsInHtml() throws IOException {
        Set<String> referenced = extract(MAIN_JS, Pattern.compile("getElementById\\(\"([^\"]+)\"\\)"));
        Set<String> defined = extract(INDEX_HTML, Pattern.compile("\\bid=\"([^\"]+)\""));

        Set<String> missing = new TreeSet<>(referenced);
        missing.removeAll(defined);

        Assertions.assertTrue(missing.isEmpty(),
                "JS 引用了 HTML 里不存在的元素 id（运行时会得到 null，事件绑不上）：" + missing);
        Assertions.assertFalse(referenced.isEmpty(), "没解析到任何 getElementById，正则可能已失效");
    }

    /**
     * 每个页面容器的 id 必须是 {@code view-xxx}，且必须有对应的导航按钮。
     * <p>
     * 切页机制是按 {@code .nav-btn} 的 {@code data-view} 去匹配 {@code view-{name}} 的 panel。
     * 两边的命名约定一旦错位，点导航栏什么都不会发生——而这不产生任何报错。
     */
    @Test
    void everyPanelHasAMatchingNavButton() throws IOException {
        Set<String> panelViews = extract(INDEX_HTML, Pattern.compile("<section[^>]*class=\"[^\"]*\\bpanel\\b[^\"]*\"[^>]*id=\"view-([a-z0-9-]+)\""))
                ;
        // section 的属性顺序不固定，再补一次反向写法
        Set<String> panelViewsAlt = extract(INDEX_HTML,
                Pattern.compile("<section[^>]*id=\"view-([a-z0-9-]+)\"[^>]*class=\"[^\"]*\\bpanel\\b"));
        panelViews.addAll(panelViewsAlt);

        Set<String> navViews = extract(INDEX_HTML, Pattern.compile("data-view=\"([a-z0-9-]+)\""));

        Assertions.assertFalse(panelViews.isEmpty(), "没解析到任何 view-* 页面容器，正则可能已失效");
        Assertions.assertFalse(navViews.isEmpty(), "没解析到任何 data-view 导航按钮");

        Set<String> panelsWithoutNav = new TreeSet<>(panelViews);
        panelsWithoutNav.removeAll(navViews);
        Assertions.assertTrue(panelsWithoutNav.isEmpty(),
                "有页面容器但没有对应导航按钮，用户点不到：" + panelsWithoutNav);

        Set<String> navWithoutPanel = new TreeSet<>(navViews);
        navWithoutPanel.removeAll(panelViews);
        Assertions.assertTrue(navWithoutPanel.isEmpty(),
                "有导航按钮但没有对应页面容器，点了会是空白页：" + navWithoutPanel);
    }

    /**
     * JS 调用的后端路径必须真实存在（在某个 {@code @RequestMapping} 或 {@code @GetMapping} 上）。
     * <p>
     * 这条能抓住「控制器改了路径、控制台没跟上」和「控制台写错一个字母」——
     * 两种情况在浏览器里都只表现为一次 404 的 toast，很容易被忽略。
     * <p>
     * 比对只取路径前缀（去掉 query string）：控制台会带 {@code ?limit=200} 之类，
     * 而注解里写的是基础路径。同时允许路径里有 {@code {var}} 占位。
     */
    @Test
    void everyBackendPathCalledByConsoleIsMappedBySomeController() throws IOException {
        Set<String> calledPaths = extract(MAIN_JS, Pattern.compile("requestJson\\(\"(/v1/[^\"?]+)"));

        Assertions.assertFalse(calledPaths.isEmpty(), "没解析到任何 requestJson 调用，正则可能已失效");

        Set<String> mappedPaths = collectMappedPaths();

        Set<String> unmapped = new TreeSet<>();
        for (String called : calledPaths) {
            boolean found = mappedPaths.stream().anyMatch(mapped -> pathMatches(called, mapped));
            if (!found) {
                unmapped.add(called);
            }
        }

        Assertions.assertTrue(unmapped.isEmpty(),
                "控制台调用了后端没有映射的路径（表现为一次 404 toast）：" + unmapped
                        + "；已扫描到的映射共 " + mappedPaths.size() + " 条");
    }

    /**
     * 静态资源必须真的存在：HTML 引用的脚本与样式不能是空路径。
     */
    @Test
    void indexHtmlReferencesExistingAssets() throws IOException {
        String html = Files.readString(INDEX_HTML, StandardCharsets.UTF_8);

        Set<String> assets = extract(INDEX_HTML, Pattern.compile("(?:src|href)=\"([^\"#:]+)\""));
        Set<String> localAssets = assets.stream()
                .filter(each -> each.endsWith(".js") || each.endsWith(".css"))
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Assertions.assertFalse(localAssets.isEmpty(), "控制台页面没有引用任何脚本或样式");

        for (String asset : localAssets) {
            Path resolved = CONSOLE_DIR.resolve(asset.replaceFirst("^\\./", ""));
            Assertions.assertTrue(Files.exists(resolved),
                    "HTML 引用了不存在的静态资源: " + asset + "（解析为 " + resolved.toAbsolutePath() + "）");
        }
    }

    /**
     * 收集主源码里所有 HTTP 映射路径。
     * <p>
     * 只认方法级注解上的字面量，不处理类级前缀拼接——本项目的控制器都是
     * {@code @RequestMapping("/v1/xxx")} 类级 + 方法级路径，或类级即完整路径。
     * 因此这里拼上类级前缀再比对。
     */
    private Set<String> collectMappedPaths() throws IOException {
        Path sourceRoot = Path.of("src/main/java/com/nageoffer/shortlink/aigateway/controller");
        Set<String> result = new LinkedHashSet<>();

        try (Stream<Path> files = Files.walk(sourceRoot)) {
            List<Path> javaFiles = files.filter(each -> each.toString().endsWith(".java")).toList();
            for (Path file : javaFiles) {
                String source = Files.readString(file, StandardCharsets.UTF_8);
                Matcher classMapping = Pattern.compile("@RequestMapping\\(\"([^\"]*)\"\\)").matcher(source);
                String classPrefix = classMapping.find() ? classMapping.group(1) : "";
                result.add(normalize(classPrefix));

                Matcher methodMapping = Pattern
                        .compile("@(?:Get|Post|Delete|Put|Patch)Mapping\\((?:value\\s*=\\s*)?\"([^\"]*)\"\\)")
                        .matcher(source);
                while (methodMapping.find()) {
                    result.add(normalize(classPrefix + methodMapping.group(1)));
                }

                // 无参的 @GetMapping 等：路径就是类级前缀
                Matcher bare = Pattern.compile("@(?:Get|Post|Delete|Put|Patch)Mapping\\s*[)\\n]").matcher(source);
                while (bare.find()) {
                    result.add(normalize(classPrefix));
                }
            }
        }
        return result;
    }

    private String normalize(String path) {
        if (path == null || path.isEmpty()) {
            return "/";
        }
        String normalized = path.startsWith("/") ? path : "/" + path;
        return normalized.length() > 1 && normalized.endsWith("/")
                ? normalized.substring(0, normalized.length() - 1)
                : normalized;
    }

    /**
     * 路径匹配：映射里的 {@code {var}} 可匹配任意非斜杠片段。
     */
    private boolean pathMatches(String called, String mapped) {
        String regex = mapped.replaceAll("\\{[^}]+}", "[^/]+");
        return called.matches(regex);
    }

    private Set<String> extract(Path file, Pattern pattern) throws IOException {
        return extract(Files.readString(file, StandardCharsets.UTF_8), pattern);
    }

    private Set<String> extract(String content, Pattern pattern) {
        Set<String> matched = new LinkedHashSet<>();
        Matcher matcher = pattern.matcher(content);
        while (matcher.find()) {
            matched.add(matcher.group(1));
        }
        return matched;
    }
}
