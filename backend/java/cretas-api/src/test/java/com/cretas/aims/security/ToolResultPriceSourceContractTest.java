package com.cretas.aims.security;

import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ser.std.BeanSerializerBase;
import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Discovers new annotated DTOs from source; the common tool writer covers their JSON properties. */
class ToolResultPriceSourceContractTest {
    /** 同一 JVM 里别的测试可能留下「隐藏价格」的线程状态（线上由 PriceSensitiveContextFilter 清）。 */
    @org.junit.jupiter.api.BeforeEach
    @org.junit.jupiter.api.AfterEach
    void isolatePriceContext() {
        com.cretas.aims.security.PriceSensitiveContext.clear();
    }


    private static final Path MAIN = Path.of("src/main/java/com/cretas/aims");
    private static final Set<String> JSON_PROJECTIONS = Set.of("writeValueAsString", "valueToTree", "convertValue");
    private static final Map<String, String> SPECIAL_RESULT_BRANCHES = Map.of(
            "AbstractBoundCanvasConfigTool", "rejection",
            "MaterialBatchUseTool", "result",
            "QualityDefectRecordTool", "result",
            "CustomerPurchaseHistoryTool", "result"); // NEED_MORE_INFO, assembled from fixed error keys

    @Test
    void everySerializablePricePropertyDiscoveredInSourceHasTheToolMaskWriter() throws Exception {
        var dtoSources = new ArrayList<Path>();
        dtoSources.addAll(sources(MAIN.resolve("dto")));
        dtoSources.addAll(sources(MAIN.resolve("entity")));
        var mapper = new ObjectMapper().registerModule(PriceSensitiveJacksonConfig.newPriceSensitiveModule());
        var regex = (Pattern) ReflectionTestUtils.getField(PriceFieldResponseAdvice.class, "FINANCE_COLUMN_KEY_REGEX");
        var misses = new TreeSet<String>();
        var annotatedNames = new HashSet<String>();
        var unmatchedGetters = new HashMap<String, Set<String>>();
        var sensitiveGetterNames = new HashMap<String, String>();
        var types = parse(dtoSources).stream().flatMap(unit -> annotatedTypes(unit).stream()).distinct().sorted().toList();
        assertThat(types).contains("com.cretas.aims.dto.material.MaterialBatchDTO");
        int checked = 0;
        for (String name : types) {
            Class<?> dto = Class.forName(name, false, getClass().getClassLoader());
            var serializer = mapper.getSerializerProviderInstance().findValueSerializer(dto);
            assertThat(serializer).as(name).isInstanceOf(BeanSerializerBase.class);
            var writers = ((BeanSerializerBase) serializer).properties();
            while (writers.hasNext()) {
                var writer = writers.next();
                var member = writer.getMember();
                if (member != null && member.hasAnnotation(PriceSensitive.class)) {
                    String property = writer.getName();
                    String getter = "get" + Character.toUpperCase(property.charAt(0)) + property.substring(1);
                    sensitiveGetterNames.put(getter, property);
                    assertThat(writer).as("%s.%s", name, writer.getName())
                            .isInstanceOf(PriceSensitiveSerializerModifier.PriceSensitivePropertyWriter.class);
                    if (!regex.matcher(writer.getName()).matches()) {
                        misses.add(name + "." + property);
                        unmatchedGetters.computeIfAbsent(dto.getSimpleName(), ignored -> new HashSet<>()).add(getter);
                        if (dto.isRecord()) unmatchedGetters.get(dto.getSimpleName()).add(property);
                    }
                    checked++;
                }
            }
            annotatedNames.add(dto.getSimpleName());
        }
        assertThat(checked).isPositive();
        assertThat(misses).contains("com.cretas.aims.dto.material.MaterialBatchDTO.totalValue");

        List<Path> toolPaths = sources(MAIN.resolve("ai/tool"));
        var failures = new ArrayList<String>();
        var exposedTypes = new TreeSet<String>();
        for (CompilationUnitTree unit : parse(toolPaths)) {
            Map<String, Set<String>> declared = annotatedVariables(unit, annotatedNames);
            Set<String> inferred = inferredVariables(unit);
            new TreeScanner<Void, String>() {
                @Override
                public Void visitClass(ClassTree tree, String outer) {
                    return super.visitClass(tree, tree.getSimpleName().toString());
                }

                @Override
                public Void visitMethod(MethodTree method, String tool) {
                    String name = method.getName().toString();
                    if (Set.of("buildSuccessResult", "execute", "preview").contains(name)
                            && !Set.of("AbstractTool", "AbstractBusinessTool").contains(tool)
                            && (!declared.isEmpty() || name.equals("buildSuccessResult"))) {
                        verifyResultReturns(method, tool, failures);
                    }
                    return super.visitMethod(method, tool);
                }

                @Override
                public Void visitVariable(VariableTree tree, String tool) {
                    if (tree.getType() != null) {
                        new TreeScanner<Void, Void>() {
                            @Override
                            public Void visitIdentifier(IdentifierTree id, Void unused) {
                                if (annotatedNames.contains(id.getName().toString())) exposedTypes.add(id.getName().toString());
                                return null;
                            }
                        }.scan(tree.getType(), null);
                    }
                    return super.visitVariable(tree, tool);
                }

                @Override
                public Void visitMethodInvocation(MethodInvocationTree call, String tool) {
                    String select = call.getMethodSelect().toString();
                    String method = select.substring(select.lastIndexOf('.') + 1);
                    if (JSON_PROJECTIONS.contains(method) && !call.getArguments().isEmpty()
                            && referencesTypedResult(call.getArguments().getFirst(), declared, annotatedNames)) {
                        failures.add(tool + " erases a price-bearing DTO before the result serializer: " + call);
                    }
                    if (select.endsWith(".put") || select.equals("Map.of") || select.equals("Map.entry")) {
                        for (int i = 1; i < call.getArguments().size(); i += 2) {
                            if (call.getArguments().get(i) instanceof MethodInvocationTree getter
                                    && getter.getMethodSelect() instanceof com.sun.source.tree.MemberSelectTree member
                                    && (declared.getOrDefault(member.getExpression().toString(), Set.of()).stream()
                                            .anyMatch(type -> unmatchedGetters.getOrDefault(type, Set.of())
                                                    .contains(member.getIdentifier().toString()))
                                        || inferredProjectionChangesPriceKey(inferred, sensitiveGetterNames, member,
                                                call.getArguments().get(i - 1)))
                                    && !registeredVoucherProjection(tool, call)) {
                                failures.add(tool + " projects a price field without its annotation: " + call);
                            }
                        }
                    }
                    return super.visitMethodInvocation(call, tool);
                }
            }.scan(unit, "");
        }
        assertThat(failures).isEmpty();
        assertThat(exposedTypes).contains("MaterialBatchDTO");
        System.out.printf("DTO_PRICE_AUDIT checked=%d types=%d toolSourceTypes=%d regexMisses=%d%n",
                checked, types.size(), exposedTypes.size(), misses.size());
        misses.forEach(field -> System.out.println("DTO_PRICE_REGEX_MISS " + field));
    }

    private static boolean inferredProjectionChangesPriceKey(Set<String> inferred, Map<String, String> getters,
            com.sun.source.tree.MemberSelectTree getter, com.sun.source.tree.ExpressionTree key) {
        String property = getters.get(getter.getIdentifier().toString());
        return property != null && inferred.contains(getter.getExpression().toString())
                && key instanceof com.sun.source.tree.LiteralTree literal && !property.equals(literal.getValue());
    }

    private static Set<String> inferredVariables(CompilationUnitTree unit) {
        var inferred = new HashSet<String>();
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitVariable(VariableTree variable, Void unused) {
                if (variable.getInitializer() != null && (variable.getType() == null
                        || variable.getType() instanceof IdentifierTree id && id.getName().contentEquals("var"))) {
                    inferred.add(variable.getName().toString());
                }
                return super.visitVariable(variable, unused);
            }
        }.scan(unit, null);
        return inferred;
    }

    private static boolean registeredVoucherProjection(String tool, MethodInvocationTree call) {
        return "VoucherGenerateTool".equals(tool) && call.getArguments().getFirst()
                instanceof com.sun.source.tree.LiteralTree key
                && Set.of("totalDebit", "totalCredit", "debit", "credit").contains(key.getValue());
    }

    private static Map<String, Set<String>> annotatedVariables(CompilationUnitTree unit, Set<String> types) {
        var declared = new HashMap<String, Set<String>>();
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitVariable(VariableTree variable, Void unused) {
                if (variable.getType() != null) {
                    new TreeScanner<Void, Void>() {
                        @Override
                        public Void visitIdentifier(IdentifierTree identifier, Void ignored) {
                            String type = identifier.getName().toString();
                            if (types.contains(type)) {
                                declared.computeIfAbsent(variable.getName().toString(), key -> new HashSet<>()).add(type);
                            }
                            return null;
                        }
                    }.scan(variable.getType(), null);
                }
                return super.visitVariable(variable, unused);
            }
        }.scan(unit, null);
        return declared;
    }

    private static boolean referencesTypedResult(com.sun.source.tree.Tree expression,
                                                  Map<String, Set<String>> declared, Set<String> types) {
        var identifiers = new HashSet<String>();
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitIdentifier(IdentifierTree identifier, Void unused) {
                identifiers.add(identifier.getName().toString());
                return null;
            }
        }.scan(expression, null);
        return identifiers.stream().anyMatch(identifier -> declared.containsKey(identifier) || types.contains(identifier));
    }

    @Test
    void sharedToolEntryRoutesSuccessfulResultsThroughTheAnnotationWriter() throws Exception {
        var tool = parse(List.of(MAIN.resolve("ai/tool/AbstractTool.java"))).getFirst();
        var business = parse(List.of(MAIN.resolve("ai/tool/AbstractBusinessTool.java"))).getFirst();
        var calls = new TreeSet<String>();
        new TreeScanner<Void, String>() {
            @Override
            public Void visitMethod(MethodTree method, String owner) {
                return super.visitMethod(method, owner + "#" + method.getName());
            }

            @Override
            public Void visitMethodInvocation(MethodInvocationTree call, String location) {
                calls.add(location + "=>" + call.getMethodSelect());
                return super.visitMethodInvocation(call, location);
            }
        }.scan(tool, "AbstractTool");
        new TreeScanner<Void, String>() {
            @Override
            public Void visitMethod(MethodTree method, String owner) {
                return super.visitMethod(method, owner + "#" + method.getName());
            }
            @Override
            public Void visitMethodInvocation(MethodInvocationTree call, String location) {
                calls.add(location + "=>" + call.getMethodSelect());
                return super.visitMethodInvocation(call, location);
            }
        }.scan(business, "AbstractBusinessTool");
        assertThat(calls).anyMatch(call -> call.startsWith("AbstractTool#buildSuccessResult=>")
                && call.endsWith("ToolResultPriceMask.writeSuccess"));
        assertThat(calls).contains("AbstractTool#buildSuccessResultForActor=>buildSuccessResult",
                "AbstractBusinessTool#execute=>buildSuccessResultForActor",
                "AbstractBusinessTool#preview=>buildSuccessResultForActor");
    }

    private static void verifyResultReturns(MethodTree method, String owner, List<String> failures) {
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitReturn(ReturnTree returned, Void unused) {
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitMethodInvocation(MethodInvocationTree call, Void ignored) {
                        String select = call.getMethodSelect().toString();
                        String methodName = select.substring(select.lastIndexOf('.') + 1);
                        if (JSON_PROJECTIONS.contains(methodName) && !allowedProjection(owner, method, call)) {
                            failures.add(owner + "." + method.getName() + ": " + call);
                        }
                        return super.visitMethodInvocation(call, ignored);
                    }
                }.scan(returned.getExpression(), null);
                return super.visitReturn(returned, unused);
            }
        }.scan(method.getBody(), null);
    }

    private static boolean allowedProjection(String owner, MethodTree method, MethodInvocationTree call) {
        return method.getName().contentEquals("buildSuccessResult")
                && call.getArguments().size() == 1
                && call.getArguments().getFirst().toString().equals(SPECIAL_RESULT_BRANCHES.get(owner));
    }

    private static List<String> annotatedTypes(CompilationUnitTree unit) {
        var result = new ArrayList<String>();
        new TreeScanner<Void, String>() {
            @Override
            public Void visitClass(ClassTree tree, String prefix) {
                if (tree.getSimpleName().isEmpty()) return null;
                String name = prefix + tree.getSimpleName();
                boolean annotated = tree.getMembers().stream().anyMatch(member -> {
                    List<? extends AnnotationTree> marks = switch (member) {
                        case VariableTree variable -> variable.getModifiers().getAnnotations();
                        case MethodTree method -> method.getModifiers().getAnnotations();
                        default -> List.of();
                    };
                    return marks.stream().anyMatch(mark -> {
                        String type = mark.getAnnotationType().toString();
                        return type.equals("PriceSensitive") || type.endsWith(".PriceSensitive");
                    });
                });
                if (annotated) result.add(name);
                return super.visitClass(tree, name + "$");
            }
        }.scan(unit, unit.getPackageName() + ".");
        return result;
    }

    private static List<Path> sources(Path root) throws Exception {
        try (var files = Files.walk(root)) {
            return files.filter(path -> path.toString().endsWith(".java")).toList();
        }
    }

    private static List<CompilationUnitTree> parse(List<Path> source) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            JavacTask task = (JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"),
                    null, files.getJavaFileObjectsFromPaths(source));
            var trees = new ArrayList<CompilationUnitTree>();
            task.parse().forEach(trees::add);
            return trees;
        }
    }
}
