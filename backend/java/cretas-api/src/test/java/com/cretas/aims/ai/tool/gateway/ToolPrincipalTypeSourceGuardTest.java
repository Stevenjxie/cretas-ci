package com.cretas.aims.ai.tool.gateway;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B397 source gate: every gateway principal is built with an explicit type that comes from the
 * authenticated context, never assumed or inferred from the numeric id.
 *
 * <p>Scans {@code src/main/java} using the JDK parser for every
 * {@code new ExecutionPrincipal(...)} and every {@code <AuthenticatedToolPrincipalFactory>.create(...)}
 * call, checks the type argument against a closed list of sources:</p>
 * <ul>
 *   <li>interactive entries: {@code PrincipalType.fromActor(actor.type())} or
 *       {@code AuthenticatedToolPrincipalFactory.interactiveType(...)} (JWT / trusted async actor);</li>
 *   <li>the autonomous runner: {@code PrincipalType.SYSTEM_RUN_AS} (verified run-as) and
 *       {@code PrincipalType.SYSTEM} (scheduler attribution of a refusal);</li>
 *   <li>the factory and policy themselves: their typed parameter / the re-read type.</li>
 * </ul>
 * A hard-coded {@code PrincipalType.FACTORY_USER} at an entry is an assumption, not a typed identity,
 * and fails the gate. Every call site is counted per file, so a new site must be registered here.
 */
class ToolPrincipalTypeSourceGuardTest {

    private static final Path MAIN = Paths.get("src", "main", "java");

    private static final Map<String, Set<String>> EXTRA_ALLOWED = Map.of(
            "AutonomousToolRunner.java", Set.of("PrincipalType.SYSTEM_RUN_AS", "PrincipalType.SYSTEM"),
            "AuthenticatedToolPrincipalFactory.java", Set.of("principalType"),
            "ToolPrincipalPolicy.java", Set.of("asserted.principalType()", "PrincipalType.PLATFORM_USER"),
            "CanvasAIController.java", Set.of("principalType"));

    /** Typed identity sites per file (constructor + factory calls). */
    private static final Map<String, Integer> EXPECTED_SITES = Map.ofEntries(
            Map.entry("AuthenticatedToolPrincipalFactory.java", 1),
            Map.entry("ToolPrincipalPolicy.java", 2),
            Map.entry("CanvasAIController.java", 1),
            Map.entry("AutonomousToolRunner.java", 3),
            Map.entry("InventoryAnalysisWorkflow.java", 1),
            Map.entry("AiProductCreateController.java", 1),
            Map.entry("FactoryChartAnalysisController.java", 1),
            Map.entry("FactoryConfigAuthorization.java", 1),
            Map.entry("FactoryLanguageConfigService.java", 1),
            Map.entry("ToolDispatchService.java", 1),
            Map.entry("ControlledPurchaseTaskExecutionService.java", 1),
            Map.entry("SkillExecutorImpl.java", 2));

    /** Only these files may still name the legacy persisted value. */
    private static final Map<String, Integer> LEGACY_USER_REFERENCES = Map.of(
            "ExecutionPrincipal.java", 1,
            "ToolExecutionLedgerService.java", 1,
            "AutonomousGrantService.java", 1);

    @Test
    void everyGatewayPrincipalCarriesATypeFromTheAuthenticatedContext() throws IOException {
        Map<String, Integer> sites = new TreeMap<>();
        Map<String, Integer> legacy = new TreeMap<>();
        List<String> violations = new ArrayList<>();
        List<String> table = new ArrayList<>();
        List<String> canvasAssignments = new ArrayList<>();
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8);
             Stream<Path> files = Files.walk(MAIN)) {
            List<Path> candidates = new ArrayList<>();
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file);
                if (source.contains("ExecutionPrincipal") || source.contains("AuthenticatedToolPrincipalFactory")
                        || source.contains("PrincipalType") || source.contains("fromActor")) {
                    candidates.add(file);
                }
            }
            var task = (JavacTask) compiler.getTask(null, manager, diagnostics, List.of("-proc:none"),
                    null, manager.getJavaFileObjectsFromPaths(candidates));
            for (CompilationUnitTree unit : task.parse()) {
                String name = Path.of(unit.getSourceFile().toUri()).getFileName().toString();
                Set<String> holders = new LinkedHashSet<>();
                new TreeScanner<Void, Void>() {
                    @Override public Void visitVariable(VariableTree node, Void unused) {
                        if (node.getType() != null && simple(node.getType()).equals("AuthenticatedToolPrincipalFactory")) {
                            holders.add(node.getName().toString());
                        }
                        return super.visitVariable(node, unused);
                    }
                }.scan(unit, null);
                new TreeScanner<Void, Void>() {
                    @Override public Void visitNewClass(NewClassTree node, Void unused) {
                        if (simple(node.getIdentifier()).equals("ExecutionPrincipal")) {
                            check("new ExecutionPrincipal", node.getArguments(), 7, 3);
                        }
                        return super.visitNewClass(node, unused);
                    }

                    @Override public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                        var method = node.getMethodSelect();
                        if (simple(method).equals("fromActor") && !isActorConversion(node)) {
                            violations.add(name + ": " + node);
                        }
                        if (method instanceof MemberSelectTree call && call.getIdentifier().contentEquals("create")
                                && holders.contains(simple(call.getExpression()))) {
                            check(method.toString(), node.getArguments(), 4, 0);
                        }
                        return super.visitMethodInvocation(node, unused);
                    }

                    @Override public Void visitAssignment(AssignmentTree node, Void unused) {
                        if (name.equals("CanvasAIController.java") && simple(node.getVariable()).equals("principalType")) {
                            canvasAssignments.add(node.toString());
                            if (!isInteractive(node.getExpression())) violations.add(name + ": " + node);
                        }
                        return super.visitAssignment(node, unused);
                    }

                    @Override public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                        if (node.getIdentifier().contentEquals("USER") && simple(node.getExpression()).equals("PrincipalType")
                                && !name.equals("PrincipalType.java")) {
                            legacy.merge(name, 1, Integer::sum);
                        }
                        return super.visitMemberSelect(node, unused);
                    }

                    private void check(String site, List<? extends ExpressionTree> args, int count, int index) {
                        sites.merge(name, 1, Integer::sum);
                        ExpressionTree type = args.size() == count ? args.get(index) : null;
                        String row = name + " | " + site + " | " + type;
                        table.add(row);
                        if (type == null || !(isInteractive(type)
                                || EXTRA_ALLOWED.getOrDefault(name, Set.of()).contains(type.toString()))) {
                            violations.add(row);
                        }
                    }
                }.scan(unit, null);
            }
        }
        assertThat(diagnostics.getDiagnostics()).isEmpty();
        assertThat(canvasAssignments).as("Canvas principal type assignment").hasSize(1);
        System.out.println("B397 typed principal sites (" + table.size() + "):\n  " + String.join("\n  ", table));

        assertThat(violations).as("untyped or assumed gateway principals").isEmpty();
        assertThat(sites).as("typed principal sites per file (register new sites here)")
                .isEqualTo(new TreeMap<>(EXPECTED_SITES));
        assertThat(legacy).as("legacy PrincipalType.USER references outside the enum")
                .isEqualTo(new TreeMap<>(LEGACY_USER_REFERENCES));
    }

    @Test
    void factoryOffersNoUntypedConstruction() {
        List<Method> creates = Arrays.stream(AuthenticatedToolPrincipalFactory.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("create"))
                .toList();
        assertThat(creates).isNotEmpty();
        assertThat(creates).allSatisfy(method -> assertThat(method.getParameterTypes()[0])
                .as(method.toString()).isEqualTo(PrincipalType.class));
    }

    private static String simple(Tree tree) {
        return tree instanceof MemberSelectTree member ? member.getIdentifier().toString() : tree.toString();
    }

    private static boolean isInteractive(ExpressionTree type) {
        if (!(type instanceof MethodInvocationTree call)) return false;
        return isActorConversion(call) || call.getMethodSelect() instanceof MemberSelectTree method
                && method.getIdentifier().contentEquals("interactiveType")
                && simple(method.getExpression()).equals("AuthenticatedToolPrincipalFactory");
    }

    private static boolean isActorConversion(MethodInvocationTree call) {
        return call.getMethodSelect().toString().equals("PrincipalType.fromActor")
                && call.getArguments().size() == 1
                && call.getArguments().getFirst() instanceof MethodInvocationTree accessor
                && accessor.getArguments().isEmpty()
                && accessor.getMethodSelect().toString().equals("actor.type");
    }
}
