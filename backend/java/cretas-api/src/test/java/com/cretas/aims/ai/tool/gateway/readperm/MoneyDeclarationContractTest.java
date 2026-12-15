package com.cretas.aims.ai.tool.gateway.readperm;

import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import org.junit.jupiter.api.Test;

import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class MoneyDeclarationContractTest {
    @Test
    void readOutputsDeclareEveryMatchingType() throws Exception {
        Map<Path, String> tools = new HashMap<>();
        for (var tool : ToolReadPermissionShadowProbeTest.readTools()) {
            // The role probe also includes synthetic tools from test-classes.
            if (tool.getClass().getProtectionDomain().getCodeSource().getLocation().getPath()
                    .endsWith("/test-classes/")) continue;
            Path file = Path.of("src/main/java", tool.getClass().getName().replace('.', '/') + ".java");
            assertThat(file).isRegularFile();
            tools.put(file.toAbsolutePath(), tool.getToolName());
        }
        assertThat(tools).hasSizeGreaterThanOrEqualTo(294);
        List<String> missing = new ArrayList<>();
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"), null,
                    files.getJavaFileObjectsFromPaths(tools.keySet()));
            for (var unit : task.parse()) {
                String name = tools.remove(Path.of(unit.getSourceFile().toUri()));
                var declared = ToolReadPermissionRegistry.FIELD_DECLARATIONS.getOrDefault(name, Set.of());
                var keys = new OutputKeys();
                keys.scan(unit, null);
                for (String key : keys.found) {
                    for (SensitiveField type : SensitiveField.values()) {
                        if (SensitiveField.classify(key, type::equals).isPresent() && !declared.contains(type)) {
                            missing.add(name + " " + type + " " + key);
                        }
                    }
                }
            }
        }
        assertThat(tools).isEmpty();
        assertThat(missing).isEmpty();
    }

    // Literal output shapes, including nested maps. Input schema properties are not outputs.
    private static final class OutputKeys extends TreeScanner<Void, Void> {
        private static final Set<String> WRITES = Set.of("put", "putIfAbsent", "set", "addProperty",
                "entry", "putObject", "putArray", "addField", "field");
        final Set<String> found = new HashSet<>();

        @Override
        public Void visitMethod(MethodTree method, Void unused) {
            return method.getName().contentEquals("getParametersSchema") ? null : super.visitMethod(method, unused);
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
            var select = call.getMethodSelect();
            String method = select instanceof MemberSelectTree member
                    ? member.getIdentifier().toString() : select.toString();
            var args = call.getArguments();
            if (method.equals("retainAll") && !args.isEmpty() && args.getFirst() instanceof MethodInvocationTree list) {
                list.getArguments().forEach(this::collect);
            } else if (WRITES.contains(method) && !args.isEmpty()) {
                collect(args.getFirst());
            } else if (select.toString().equals("Map.of") || select.toString().equals("java.util.Map.of")) {
                for (int i = 0; i < args.size(); i += 2) collect(args.get(i));
            }
            return super.visitMethodInvocation(call, unused);
        }

        private void collect(ExpressionTree key) {
            if (key instanceof LiteralTree literal && literal.getValue() instanceof String text) found.add(text);
        }
    }
}
