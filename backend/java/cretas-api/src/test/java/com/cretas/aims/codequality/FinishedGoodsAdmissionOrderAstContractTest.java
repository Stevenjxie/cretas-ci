package com.cretas.aims.codequality;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 成品批准入锁的入口清单与先后顺序, 走 javac AST。
 *
 * <p>准入锁能防死锁, 前提是每个入口都先拿它、再拿任何行锁 / 成本锁。这里钉住两件事: 清单里一个不多一个不少;
 * 每个入口方法体里第一次准入调用排在第一次加锁调用之前。
 *
 * <p>「加锁调用」= Repository 里带 {@code @Lock} 或 {@code FOR UPDATE} 的方法 (Repository 源码里解析出来, 不是手写名单)、
 * {@code ProductionCostConsistency} 里会走到 {@code lockFactory} 的方法、以及本类里会走到它们的方法 (按方法名传递)。
 *
 * <p>已知盲区: 只解析不做类型归因, 方法按简单名匹配; 经其它 bean 间接取的锁认不出;
 * 只比较源码先后, 认不出互斥分支。
 */
class FinishedGoodsAdmissionOrderAstContractTest {

    private static final Set<String> ADMISSIONS =
            Set.of("beforeReservation", "beforeMultiBatchWrite", "beforeBackgroundMultiBatchWrite");
    private static final String LOCK_CLASS = "FinishedGoodsReservationLock";
    private static final String COST_CLASS = "ProductionCostConsistency";

    /** 「类#方法/参数个数」。新增入口先确认它准入在前, 再登记。 */
    private static final Set<String> ENTRIES = Set.of(
            "FactoryStocktakeServiceImpl#apply/4",
            "FactoryStocktakeServiceImpl#recountAfterDrift/5",
            "ColdChainBatchExposureService#holdBatches/5",
            "CostLaborImportService#confirm/3",
            "FgReservationLedgerService#releaseAllForOrder/2",
            "FgReservationLedgerService#releaseAfterCancellation/2",
            "ProductionPlanServiceImpl#confirmWarehouseReceipt/4",
            "ProductionPlanServiceImpl#recalculateSettledPlanCosts/2",
            "ProductionPlanServiceImpl#settleProduction/4",
            "ProductionPlanServiceImpl#stopProduction/2",
            "ProductionPlanServiceImpl#updateActualCosts/6",
            "ReturnOrderServiceImpl#createReturnOrder/4",
            // The two-argument overload delegates directly to the cost-aware admission point.
            "ReturnOrderServiceImpl#completeReturnOrder/3",
            "SalesServiceImpl#closeShortShipment/4",
            "SalesServiceImpl#createDeliveryShipment/4",
            "SalesServiceImpl#shipDelivery/3",
            "SalesServiceImpl#warehouseConfirmDelivery/4",
            "TransferServiceImpl#shipTransfer/3",
            "TransferServiceImpl#confirmTransfer/3",
            "QuarantineMoveService#moveHeldFinishedGoods/5",
            "SupplyChainOrchestrator#onSalesOrderFinanceApproved/1",
            "SupplyChainOrchestrator#generateSuggestionsIsolated/6",
            "FactoryRecallService#create/4",
            "FactoryRecallService#createReturn/6",
            "FactoryRecallService#close/4",
            "ReportReversalServiceImpl#submitReversal/4",
            "ReportReversalServiceImpl#executeReversal/2",
            "ReportReversalServiceImpl#approveReversal/4",
            "SalesDeliveryBatchAllocationServiceImpl#allocate/4",
            "SalesDeliveryBatchAllocationServiceImpl#autoAllocateFifo/6",
            "SalesDeliveryBatchAllocationServiceImpl#prefillFifo/6",
            "InterimSettleReversalServiceImpl#reverseInterimSettle/4",
            "InterimSettleServiceImpl#interimSettle/4");

    private static Map<String, String> sources;
    private static Set<String> lockingQueries;
    private static Scan scan;

    /** 一个方法里: 准入语句的位置、各调用的 (名字, 位置)。 */
    private record Call(String name, long start, long statementEnd) {
    }

    private record Method(String file, String key, String name, List<Call> calls) {
    }

    private record Scan(Map<String, List<Method>> byClass, Set<String> costLocks, Set<String> lockQueries) {
    }

    @BeforeAll
    static void parseMainSources() throws IOException {
        sources = new TreeMap<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                if (text.contains("eservationLock") || file.toString().contains("repository")
                        || file.getFileName().toString().equals(COST_CLASS + ".java")) {
                    sources.put(file.toString().replace('\\', '/'), text);
                }
            }
        }
        scan = scan(sources);
        lockingQueries = scan.lockQueries();
    }

    @Test
    void theInstrumentSeesTheLocksItIsSupposedToOrder() {
        assertThat(lockingQueries).contains("lockReservationCandidates", "findStocktakeBatchForUpdate",
                "findByIdAndFactoryIdForUpdate");
        assertThat(scan.costLocks()).contains("lockFactory", "assertChangeAllowed");
    }

    @Test
    void everyAdmissionEntryIsRegisteredAndAdmitsBeforeItLocksAnything() {
        assertThat(entries(scan).keySet()).containsExactlyInAnyOrderElementsOf(ENTRIES);
        assertThat(violations(scan)).isEmpty();
    }

    /** 逐个入口把准入语句从源码里挖掉再判一次, 必须报出这个入口。 */
    @TestFactory
    Stream<DynamicTest> deletingAnyEntrysAdmissionIsReported() {
        return ENTRIES.stream().sorted().map(entry -> DynamicTest.dynamicTest(entry, () -> {
            Method method = entries(scan).get(entry);
            assertThat(method).isNotNull();
            StringBuilder text = new StringBuilder(sources.get(method.file()));
            List<Call> admissions = admissions(scan, method);
            assertThat(admissions).isNotEmpty();
            for (Call admission : admissions) {
                for (int i = (int) admission.start(); i < admission.statementEnd() - 1; i++) {
                    text.setCharAt(i, ' ');
                }
            }
            Map<String, String> mutated = new HashMap<>(sources);
            mutated.keySet().removeIf(path -> !path.equals(method.file()));
            mutated.put(method.file(), text.toString());
            Scan one = scan(mutated);
            assertThat(entries(new Scan(one.byClass(), scan.costLocks(), lockingQueries))).doesNotContainKey(entry);
        }));
    }

    @Test
    void lockingBeforeAdmissionIsReportedIncludingThroughAHelper() {
        Scan bad = scan(Map.of("X.java", """
                class X {
                    void direct() { repo.findStocktakeBatchForUpdate("b", "f"); lock.beforeMultiBatchWrite("f"); }
                    void throughHelper() { prepare(); lock.beforeMultiBatchWrite("f"); }
                    void prepare() { ProductionCostConsistency.lockFactory(em, "f"); }
                    void good() { if (lock != null) { lock.beforeMultiBatchWrite("f"); } prepare(); }
                    void commented() { /* lock.beforeMultiBatchWrite("f"); */ prepare(); }
                }
                """));
        Scan judged = new Scan(bad.byClass(), scan.costLocks(), lockingQueries);
        assertThat(entries(judged).keySet()).containsExactlyInAnyOrder("X#direct/0", "X#throughHelper/0", "X#good/0");
        assertThat(violations(judged)).hasSize(2)
                .anyMatch(v -> v.startsWith("X#direct/0")).anyMatch(v -> v.startsWith("X#throughHelper/0"));
    }

    // ------------------------------------------------------------------ 判定

    private static Map<String, Method> entries(Scan scan) {
        Map<String, Method> entries = new TreeMap<>();
        scan.byClass().forEach((owner, methods) -> methods.stream()
                .filter(m -> !owner.equals(LOCK_CLASS) && !isAdmissionHelper(m) && !admissions(scan, m).isEmpty())
                .forEach(m -> entries.put(m.key(), m)));
        return entries;
    }

    private static List<String> violations(Scan scan) {
        List<String> found = new ArrayList<>();
        entries(scan).forEach((key, method) -> {
            long admitted = admissions(scan, method).stream().mapToLong(Call::start).min().orElseThrow();
            Set<String> locking = lockingNames(scan, key.substring(0, key.indexOf('#')));
            method.calls().stream().filter(c -> locking.contains(c.name()) && c.start() < admitted)
                    .forEach(c -> found.add(key + " 在准入之前调用了 " + c.name()));
        });
        return found;
    }

    /** 准入调用本身, 或本类里只负责准入的助手。 */
    private static List<Call> admissions(Scan scan, Method method) {
        Set<String> helpers = scan.byClass().get(method.key().substring(0, method.key().indexOf('#'))).stream()
                .filter(FinishedGoodsAdmissionOrderAstContractTest::isAdmissionHelper)
                .map(Method::name).collect(Collectors.toSet());
        return method.calls().stream()
                .filter(c -> ADMISSIONS.contains(c.name()) || helpers.contains(c.name())).toList();
    }

    private static boolean isAdmissionHelper(Method method) {
        return method.calls().size() == 1 && ADMISSIONS.contains(method.calls().getFirst().name())
                && method.name().startsWith("lock");
    }

    private static Set<String> lockingNames(Scan scan, String owner) {
        Set<String> names = new TreeSet<>(scan.lockQueries());
        names.addAll(scan.costLocks());
        boolean grew = true;
        while (grew) {
            grew = false;
            for (Method m : scan.byClass().get(owner)) {
                if (m.calls().stream().anyMatch(c -> names.contains(c.name()))) {
                    grew |= names.add(m.name());
                }
            }
        }
        return names;
    }

    // ------------------------------------------------------------------ 解析

    private static Scan scan(Map<String, String> files) {
        List<JavaFileObject> units = files.entrySet().stream().<JavaFileObject>map(e ->
                new SimpleJavaFileObject(URI.create("string:///" + e.getKey()), JavaFileObject.Kind.SOURCE) {
                    @Override
                    public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                        return e.getValue();
                    }
                }).toList();
        JavacTask task = (JavacTask) ToolProvider.getSystemJavaCompiler()
                .getTask(null, null, d -> { }, List.of("-proc:none"), null, units);
        SourcePositions positions = Trees.instance(task).getSourcePositions();
        Map<String, List<Method>> byClass = new HashMap<>();
        Set<String> lockQueries = new TreeSet<>();
        try {
            for (CompilationUnitTree unit : task.parse()) {
                String path = unit.getSourceFile().toUri().getPath().substring(1);
                for (var type : unit.getTypeDecls()) {
                    if (!(type instanceof ClassTree owner)) {
                        continue;
                    }
                    for (var member : owner.getMembers()) {
                        if (!(member instanceof MethodTree method)) {
                            continue;
                        }
                        if (path.contains("repository") && takesRowLock(method)) {
                            lockQueries.add(method.getName().toString());
                        }
                        String name = method.getName().toString();
                        byClass.computeIfAbsent(owner.getSimpleName().toString(), k -> new ArrayList<>())
                                .add(new Method(path, owner.getSimpleName() + "#" + name + "/" + method.getParameters().size(),
                                        name, calls(method, unit, positions)));
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        Set<String> costLocks = new TreeSet<>(Set.of("lockFactory"));
        List<Method> cost = byClass.getOrDefault(COST_CLASS, List.of());
        boolean grew = true;
        while (grew) {
            grew = false;
            for (Method m : cost) {
                if (m.calls().stream().anyMatch(c -> costLocks.contains(c.name()))) {
                    grew |= costLocks.add(m.name());
                }
            }
        }
        return new Scan(byClass, costLocks, lockQueries);
    }

    private static List<Call> calls(MethodTree method, CompilationUnitTree unit, SourcePositions positions) {
        List<Call> calls = new ArrayList<>();
        new TreeScanner<Void, Long>() {
            @Override
            public Void visitExpressionStatement(ExpressionStatementTree node, Long end) {
                return super.visitExpressionStatement(node, positions.getEndPosition(unit, node));
            }

            @Override
            public Void visitMethodInvocation(MethodInvocationTree node, Long end) {
                long close = end == null ? positions.getEndPosition(unit, node) : end;
                calls.add(new Call(simpleName(node.getMethodSelect()), positions.getStartPosition(unit, node), close));
                return super.visitMethodInvocation(node, end);
            }
        }.scan(method.getBody(), null);
        return calls;
    }

    private static boolean takesRowLock(MethodTree method) {
        for (AnnotationTree annotation : method.getModifiers().getAnnotations()) {
            String type = annotation.getAnnotationType().toString();
            if (type.endsWith("Lock")) {
                return true;
            }
            if (type.endsWith("Query")) {
                StringBuilder sql = new StringBuilder();
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitLiteral(LiteralTree node, Void unused) {
                        sql.append(node.getValue()).append(' ');
                        return null;
                    }
                }.scan(annotation.getArguments(), null);
                if (sql.toString().replaceAll("\\s+", " ").toUpperCase().contains("FOR UPDATE")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String simpleName(ExpressionTree select) {
        if (select instanceof MemberSelectTree member) {
            return member.getIdentifier().toString();
        }
        return select instanceof IdentifierTree identifier ? identifier.getName().toString() : "";
    }
}
