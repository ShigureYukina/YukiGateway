package com.nageoffer.shortlink.aigateway.controller;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 端点文档与源码的契约。
 * <p>
 * 端点是会漂的东西。2026-12-03 实测发现 {@code docs/api-inventory.md} 记着 73 个端点，
 * 源码里只有 34 个——2026-12-01 控制面收口删掉 5 个控制器时，手写清单没跟着改，
 * 而它被 .gitignore 排除、不在版本控制里，所以一直没人发现。
 * <p>
 * 现在文档由 {@code scripts/gen-api-inventory.py} 从源码生成。本测试守两件事：
 * 加了端点忘重跑脚本会失败；删了控制器忘重跑脚本也会失败。
 * <p>
 * 刻意用源码正则而不是反射扫描：反射会被测试源码里的 {@code @RestController} 夹具干扰，
 * 也会把“类加载成功”当成“端点存在”。这里比的是源码文本与文档文本，口径一致才叫一致。
 */
class ApiInventoryContractTest {

    private static final Path DOC = Path.of("docs/api-inventory.md");

    private static final Path CONTROLLERS = Path.of("src/main/java",
            "com/nageoffer/shortlink/aigateway/controller");

    private static final String BT = String.valueOf((char) 96);

    /** 类级 {@code @RequestMapping("...")} 的基路径。 */
    private static final Pattern CLASS_MAPPING =
            Pattern.compile("@RequestMapping\\(\"([^\"]*)\"\\)");

    /** 方法级 {@code @XxxMapping("...")}，捕获动词与路径。 */
    private static final Pattern METHOD_MAPPING =
            Pattern.compile("@(Get|Post|Put|Delete|Patch)Mapping\\(?[^)]*?\"([^\"]*)\"");

    /** 文档里的端点行。 */
    private static final Pattern DOC_ROW =
            Pattern.compile("^\\| (GET|POST|PUT|DELETE|PATCH) \\| " + BT + "([^" + BT + "]+)" + BT + " \\|");

    /**
     * 与 {@code scripts/gen-api-inventory.py} 同口径：类上的 {@code @RequestMapping} 作基路径，
     * 方法上的 {@code @XxxMapping} 追加。
     */
    private Set<String> scanSources() throws IOException {
        Set<String> endpoints = new LinkedHashSet<>();
        List<Path> files;
        try (Stream<Path> stream = Files.list(CONTROLLERS)) {
            files = stream.filter(path -> path.toString().endsWith(".java")).sorted().toList();
        }
        for (Path file : files) {
            String source = Files.readString(file, StandardCharsets.UTF_8);
            if (!source.contains("@RestController")) {
                continue;
            }
            Matcher classMatcher = CLASS_MAPPING.matcher(source);
            String base = classMatcher.find() ? classMatcher.group(1) : "";
            Matcher methodMatcher = METHOD_MAPPING.matcher(source);
            while (methodMatcher.find()) {
                endpoints.add(methodMatcher.group(1).toUpperCase() + " "
                        + base + methodMatcher.group(2));
            }
        }
        return endpoints;
    }

    @Test
    void documentedEndpointsMustMatchControllers() throws IOException {
        // docs/ 与 scripts/ 按仓库策略不入库（.gitignore 的 /docs/* 与 /scripts/），
        // 所以 CI 里这两样都不存在。此时跳过而不是失败：这条守卫的价值在本地改代码时生效，
        // 在 CI 里硬要求一个不入库的文件只会让流水线必红。
        Assumptions.assumeTrue(Files.exists(DOC),
                "docs/api-inventory.md 未入库（按仓库策略），跳过端点文档契约校验");

        Set<String> actual = scanSources();
        Assertions.assertFalse(actual.isEmpty(), "没扫到任何端点，说明扫描本身坏了");

        String document = Files.readString(DOC, StandardCharsets.UTF_8);

        for (String endpoint : actual) {
            String[] parts = endpoint.split(" ", 2);
            String row = "| " + parts[0] + " | " + BT + parts[1] + BT + " |";
            Assertions.assertTrue(document.contains(row),
                    "端点 " + endpoint + " 在源码里存在但文档没记；重跑 scripts/gen-api-inventory.py");
        }

        List<String> documented = document.lines()
                .map(DOC_ROW::matcher)
                .filter(Matcher::find)
                .map(matcher -> matcher.group(1) + " " + matcher.group(2))
                .toList();

        Assertions.assertFalse(documented.isEmpty(), "文档里一行端点都没解析出来，解析规则可能失效了");

        for (String each : documented) {
            Assertions.assertTrue(actual.contains(each),
                    "文档记着 " + each + "，但源码里没有这个端点；重跑 scripts/gen-api-inventory.py");
        }

        Assertions.assertEquals(actual.size(), documented.size(),
                "文档端点数与源码端点数不一致；重跑 scripts/gen-api-inventory.py");
    }
}
