package com.cretas.aims.ai.tool.gateway;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI-LLM-TOOLS-P01 ① 源码闸: main 源码里对 {@code ToolExecutor} 的直接 {@code execute(...)} 只允许出现在
 * {@link ToolInvocationEntry}。新路径必须走入口 (W0/角色/审计/读权限都在那里)。
 *
 * <p>识别口径 (计数闸, 宁可多报): ① 声明为 ToolExecutor / Optional&lt;ToolExecutor&gt; 的变量或参数上的
 * {@code .execute(}; ② 任意 {@code .execute(} 第一个实参名含 call/ToolCall (工具调用的形状)。
 * 接收者为 {@code super}/{@code this} 的不算 (工具类内部继承, 不是派发路径)。
 *
 * <p>登记例外: 仅 {@code ToolInvocationEntry.java} 自身 (唯一执行点)。
 */
class ToolInvocationEntrySourceGateTest {

    private static final Path MAIN = Paths.get("src", "main", "java");
    private static final Set<String> ALLOWED_FILES = Set.of("ToolInvocationEntry.java");

    private static final Pattern EXECUTOR_VAR = Pattern.compile("\\bToolExecutor\\s+(\\w+)\\s*[=;,):]");
    private static final Pattern OPTIONAL_EXECUTOR_VAR = Pattern.compile("Optional<\\s*(?:[\\w.]*\\.)?ToolExecutor\\s*>\\s+(\\w+)");
    private static final Pattern CALL_SHAPED = Pattern.compile(
            "(\\w+)\\s*(?:\\([^()]*\\))?\\s*\\.\\s*execute\\s*\\(\\s*(?:\\w+\\.)*\\w*(?:[Cc]all)\\w*\\s*,");

    static String stripComments(String src) {
        String noBlock = src.replaceAll("(?s)/\\*.*?\\*/", " ");
        return noBlock.replaceAll("(?m)(^|[^:\"])//.*$", "$1");
    }

    /** 返回违规行 (文件内行号: 片段)。 */
    static List<String> violations(String fileName, String source) {
        String code = stripComments(source);
        Set<String> executorNames = new HashSet<>();
        Matcher m = EXECUTOR_VAR.matcher(code);
        while (m.find()) {
            executorNames.add(m.group(1));
        }
        Set<String> optionalNames = new HashSet<>();
        m = OPTIONAL_EXECUTOR_VAR.matcher(code);
        while (m.find()) {
            optionalNames.add(m.group(1));
        }
        List<String> hits = new ArrayList<>();
        String[] lines = code.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            boolean hit = false;
            for (String name : executorNames) {
                if (Pattern.compile("\\b" + Pattern.quote(name) + "\\s*\\.\\s*execute\\s*\\(").matcher(line).find()) {
                    hit = true;
                }
            }
            for (String name : optionalNames) {
                if (Pattern.compile("\\b" + Pattern.quote(name)
                        + "\\s*\\.\\s*(?:get|orElseThrow)\\s*\\([^)]*\\)\\s*\\.\\s*execute\\s*\\(").matcher(line).find()) {
                    hit = true;
                }
            }
            Matcher shaped = CALL_SHAPED.matcher(line);
            while (shaped.find()) {
                String receiver = shaped.group(1);
                if (!"super".equals(receiver) && !"this".equals(receiver)) {
                    hit = true;
                }
            }
            if (hit) {
                hits.add(fileName + ":" + (i + 1) + ": " + line.trim());
            }
        }
        return hits;
    }

    private static Map<Path, String> mainSources() throws IOException {
        Map<Path, String> out = new java.util.TreeMap<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path p : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".java"))::iterator) {
                out.put(p, Files.readString(p, StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    @Test
    @DisplayName("除 ToolInvocationEntry 外, main 源码没有对 ToolExecutor 的直接 execute")
    void noDirectToolExecuteOutsideEntry() throws IOException {
        Map<Path, String> sources = mainSources();
        assertThat(sources.size()).as("scanned main sources").isGreaterThan(1000);
        List<String> outside = new ArrayList<>();
        List<String> inside = new ArrayList<>();
        sources.forEach((path, src) -> {
            String name = path.getFileName().toString();
            List<String> hits = violations(name, src);
            (ALLOWED_FILES.contains(name) ? inside : outside).addAll(hits);
        });
        // 必然发生的一侧: 入口自身那一处执行必须被同一把尺子量到, 否则尺子是瞎的。
        assertThat(inside).as("scanner must see the entry's own execute").isNotEmpty();
        assertThat(outside).as("direct ToolExecutor.execute outside ToolInvocationEntry").isEmpty();
    }

    @Test
    @DisplayName("阳性对照: 典型直接调用形状都会被识别")
    void scannerFlagsKnownDirectShapes() {
        String src = String.join("\n",
                "class X {",
                "  String a(ToolExecutor tool, ToolCall toolCall, Map ctx) throws Exception {",
                "    return tool.execute(toolCall, ctx);",
                "  }",
                "  String b(Optional<ToolExecutor> opt, ToolCall c, Map ctx) throws Exception {",
                "    return opt.get().execute(c, ctx);",
                "  }",
                "  String c(Object registry, ToolCall syntheticCall, Map ctx) throws Exception {",
                "    return registry.getExecutor(\"x\").execute(syntheticCall, ctx);",
                "  }",
                "  // tool.execute(toolCall, ctx) in a comment is ignored",
                "  String d(ToolCall toolCall, Map ctx) throws Exception { return super.execute(toolCall, ctx); }",
                "}");
        assertThat(violations("X.java", src)).hasSize(3);
    }
}
