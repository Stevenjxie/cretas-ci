package com.cretas.aims.codequality;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import org.junit.jupiter.api.Test;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 已经改成「按编号 + 工厂」取数的地方不许退回只按编号取 —— 结构闸, 走 javac AST, 不是逐行正则。
 *
 * <ol>
 *   <li>{@link #CLEAN_REPOSITORIES}: 主代码任何类都不许对它们只按编号取 (新类注入同一个仓储也算);</li>
 *   <li>{@link #CLEAN_PAIRS}: 只清理了某个类里的用法, 该类内不许; 仍需只按编号取的方法逐个登记次数和理由,
 *       多一处少一处都红。</li>
 * </ol>
 * 刻意只管已清理的仓储 (窄而可信), 没登记的不管。按变量的声明类型认仓储 (字段 / 构造参数 / 局部变量),
 * {@code repo.findById(..)}、{@code this.repo.findById(..)}、{@code repo::findById} 都算, 注释不算。
 * 已知盲区: 只解析不做类型归因 —— 经 getter 拿到的仓储、{@code var} 声明、自写 JPQL 只按 id 的查询认不出。
 */
class TenantScopedLookupAstContractTest {

    /** 只按编号取 / 判存在 / 删的方法。 */
    private static final Set<String> BARE = Set.of("findById", "existsById", "getReferenceById", "getById", "getOne",
            "deleteById", "findByIdForUpdate", "findAllById", "deleteAllById");

    /** 主代码里已经没有只按编号取的仓储 → 例外「类#方法」及次数。 */
    private static final Map<String, Map<String, Integer>> CLEAN_REPOSITORIES = Map.of(
            "ShipmentRecordRepository", Map.of(),
            "ConversionRepository", Map.of(),
            "EmployeeWorkSessionRepository", Map.of(),
            // B262 N4: 新建忽略请求体编号, 不再按编号判存在
            "BatchRelationRepository", Map.of());

    /** 「类/仓储」→ 例外「类#方法」及次数。 */
    private static final Map<String, Map<String, Integer>> CLEAN_PAIRS = Map.of(
            // 列表按退货单自己的工厂和关联编号取展示字段。
            "ReturnOrderServiceImpl/SalesOrderRepository", Map.of("ReturnOrderServiceImpl#enrichForDisplay", 1),
            "ReturnOrderServiceImpl/CustomerRepository", Map.of(),
            "ReturnOrderServiceImpl/SupplierRepository", Map.of("ReturnOrderServiceImpl#enrichForDisplay", 1),
            // 唯一入口, 取到后按全局 / 本厂 / 平台过滤
            "ScaleProtocolController/ScaleProtocolConfigRepository",
            Map.of("ScaleProtocolController#requireVisibleProtocol", 1),
            // TRANSFER-PROBE-1201: 建单校验原料、调入重算均价、选批校验都改成按本厂取,
            // 不再「先裸取再比工厂」(别厂 id 与不存在会给出不同响应, 可探测别厂 id)。
            "TransferServiceImpl/RawMaterialTypeRepository", Map.of(),
            "TransferServiceImpl/MaterialBatchRepository", Map.of(),
            "TransferServiceImpl/FinishedGoodsBatchRepository", Map.of(
                    // 调入方继承成本: sourceBatchId 由发运扣减写入 (或选批时已按调出方本厂校验), 必是调出方批次
                    "TransferServiceImpl#createTargetInventory", 1,
                    // 只比较本次发运分配到的调出方批次, 取到后按 source.factoryId 过滤, 不回给调用方
                    "TransferServiceImpl#hasCommonFinishedGoodsPackaging", 1),
            // B261 ②: 秤设备入口唯一取协议处, 取到后按内置 / 本厂过滤
            "ScaleDeviceController/ScaleProtocolConfigRepository",
            Map.of("ScaleDeviceController#findUsableProtocol", 1),
            "SalesDeliveryBatchAllocationServiceImpl/SalesDeliveryItemRepository", Map.of(
                    // 这三处取到后按发货单判工厂 (见 DELIVERY_FACTORY_CHECKED)
                    "SalesDeliveryBatchAllocationServiceImpl#allocate", 1,
                    "SalesDeliveryBatchAllocationServiceImpl#clearAllocations", 1,
                    "SalesDeliveryBatchAllocationServiceImpl#recommend", 1,
                    // 这两处先按工厂查到本厂的分配行才往下走
                    "SalesDeliveryBatchAllocationServiceImpl#listForReview", 1,
                    "SalesDeliveryBatchAllocationServiceImpl#isFullyAllocated", 1,
                    // 批量取本厂分配行所关联的发货行。
                    "SalesDeliveryBatchAllocationServiceImpl#activeAllocations", 1));

    /** 按编号取到发货行之后, 同一个方法里必须判发货单的工厂。 */
    private static final String DELIVERY_FACTORY_CHECK = "belongsToFactory";
    private static final Set<String> DELIVERY_FACTORY_CHECKED = Set.of(
            "SalesDeliveryBatchAllocationServiceImpl#allocate",
            "SalesDeliveryBatchAllocationServiceImpl#clearAllocations",
            "SalesDeliveryBatchAllocationServiceImpl#recommend");

    @Test
    void cleanedRepositoriesAreNeverReadByIdAlone() throws IOException {
        Scan scan = scan(mainSources());

        for (Map.Entry<String, Map<String, Integer>> entry : CLEAN_REPOSITORIES.entrySet()) {
            assertThat(scan.declaredIn.getOrDefault(entry.getKey(), new TreeSet<>()))
                    .as("阳性对照: 没有任何类用到 %s = 改名了或扫描器没认出来, 读数作废", entry.getKey()).isNotEmpty();
            assertThat(scan.bare.getOrDefault(entry.getKey(), new TreeMap<>()))
                    .as("%s 只按编号取会碰到别厂的数据, 请用带工厂的查询 (findByIdAndFactoryId 一类)", entry.getKey())
                    .isEqualTo(new TreeMap<>(entry.getValue()));
        }
        for (Map.Entry<String, Map<String, Integer>> entry : CLEAN_PAIRS.entrySet()) {
            String owner = entry.getKey().substring(0, entry.getKey().indexOf('/'));
            String repository = entry.getKey().substring(entry.getKey().indexOf('/') + 1);
            assertThat(scan.declaredIn.getOrDefault(repository, new TreeSet<>()))
                    .as("阳性对照: %s 里找不到 %s = 改名了或扫描器没认出来, 读数作废", owner, repository).contains(owner);
            TreeMap<String, Integer> inOwner = new TreeMap<>(scan.bare.getOrDefault(repository, new TreeMap<>()));
            inOwner.keySet().removeIf(site -> !site.startsWith(owner + "#"));
            assertThat(inOwner)
                    .as("%s 里 %s 只按编号取会碰到别厂的数据, 请用带工厂的查询; 确需只按编号取的登记方法和理由",
                            owner, repository)
                    .isEqualTo(new TreeMap<>(entry.getValue()));
        }
        assertThat(scan.callersOf.getOrDefault(DELIVERY_FACTORY_CHECK, new TreeSet<>()))
                .as("按编号取到发货行后必须在同一个方法里判发货单的工厂")
                .containsAll(DELIVERY_FACTORY_CHECKED);
    }

    @Test
    void detectorCatchesEveryReceiverFormAndIgnoresCommentsAndScopedLookups() throws IOException {
        String forms = """
                package x;
                class Forms {
                    private final ConversionRepository conversions;
                    @Autowired private com.cretas.aims.repository.BatchRelationRepository relations;
                    Forms(ShipmentRecordRepository shipments) { shipments.existsById("1"); }
                    Object a(String id) { return conversions
                            .findById(id); }
                    Object b(String id) { return this.conversions.getReferenceById(id); }
                    Object c(java.util.Optional<String> id) { return id.flatMap(relations::findById); }
                    void d(String id) { java.util.List.of(id).forEach(x -> relations.deleteById(x)); }
                    void e(EmployeeWorkSessionRepository local) { local.findById(1L); local.findById(2L); }
                    // conversions.findById(id)
                    /* relations.existsById(id) */
                    Object ok(String id, String f) { return conversions.findByIdAndFactoryId(id, f); }
                    Object other(OtherRepository others, String id) { return others.findById(id); }
                }
                """;
        String shadow = """
                package x;
                class Shadow {
                    private final OtherRepository conversions;
                    Object a(String id) { return conversions.findById(id); }
                }
                """;
        Scan s = scan(List.of(src("Forms", forms), src("Shadow", shadow)));

        assertThat(s.bare.get("ConversionRepository")).isEqualTo(Map.of("Forms#a", 1, "Forms#b", 1));
        assertThat(s.bare.get("BatchRelationRepository")).isEqualTo(Map.of("Forms#c", 1, "Forms#d", 1));
        assertThat(s.bare.get("ShipmentRecordRepository")).isEqualTo(Map.of("Forms#<init>", 1));
        assertThat(s.bare.get("EmployeeWorkSessionRepository")).as("同一方法里多一处也要数出来")
                .isEqualTo(Map.of("Forms#e", 2));
        assertThat(s.bare.get("OtherRepository")).as("同名变量按各自类里的声明类型认")
                .isEqualTo(Map.of("Forms#other", 1, "Shadow#a", 1));
    }

    @Test
    void detectorCatchesBareBatchOperationsAndIgnoresScopedOnes() throws IOException {
        String fixture = """
                class BatchOperations {
                    private ConversionRepository rows;
                    void read(java.util.List<String> ids) { rows.findAllById(ids); }
                    void delete(java.util.List<String> ids) { rows.deleteAllById(ids); }
                    void scoped(String factory, java.util.List<String> ids) {
                        rows.findByFactoryIdAndIdIn(factory, ids);
                        rows.deleteByFactoryIdAndIdIn(factory, ids);
                    }
                }
                """;
        Scan scan = scan(List.of(src("BatchOperations", fixture)));

        assertThat(scan.bare.get("ConversionRepository"))
                .containsExactlyInAnyOrderEntriesOf(Map.of("BatchOperations#read", 1, "BatchOperations#delete", 1));
    }

    // ------------------------------------------------------------------ 扫描器

    private static final class Scan {
        /** 仓储类型 → 「类#方法」→ 只按编号取的次数。 */
        final Map<String, TreeMap<String, Integer>> bare = new TreeMap<>();
        /** 仓储类型 → 声明了它的类。 */
        final Map<String, TreeSet<String>> declaredIn = new TreeMap<>();
        /** 被调方法简单名 → 调用它的「类#方法」。 */
        final Map<String, TreeSet<String>> callersOf = new TreeMap<>();
    }

    private static List<JavaFileObject> mainSources() throws IOException {
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(Path.of("src/main/java"))) {
            paths = walk.filter(p -> p.toString().endsWith(".java")).toList();
        }
        assertThat(paths).as("阳性对照: 一个源文件都没读到 = 工作目录不对").hasSizeGreaterThan(100);
        StandardJavaFileManager fm = compiler().getStandardFileManager(null, null, null);
        java.util.ArrayList<JavaFileObject> out = new java.util.ArrayList<>();
        fm.getJavaFileObjectsFromPaths(paths).forEach(out::add);
        return out;
    }

    private static JavaCompiler compiler() {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("拿不到 JDK 编译器 —— 仪器坏了, 这一轮读数作废").isNotNull();
        return compiler;
    }

    private static JavaFileObject src(String name, String code) {
        return new SimpleJavaFileObject(URI.create("string:///x/" + name + ".java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return code;
            }
        };
    }

    private static Scan scan(List<JavaFileObject> files) throws IOException {
        JavacTask task = (JavacTask) compiler().getTask(null, null, d -> { }, List.of("-proc:none"), null, files);
        Scan scan = new Scan();
        for (CompilationUnitTree cu : task.parse()) {
            // 先收本文件的变量声明 (字段可能写在方法后面), 再认调用
            Map<String, Set<String>> typesByVariable = new HashMap<>();
            new TreePathScanner<Void, String>() {
                @Override
                public Void visitClass(ClassTree node, String owner) {
                    return super.visitClass(node, node.getSimpleName().isEmpty() ? owner : node.getSimpleName().toString());
                }

                @Override
                public Void visitVariable(VariableTree node, String owner) {
                    String type = node.getType() == null ? "" : node.getType().toString();
                    type = type.substring(type.lastIndexOf('.') + 1);
                    if (type.endsWith("Repository") && owner != null) {
                        typesByVariable.computeIfAbsent(node.getName().toString(), k -> new TreeSet<>()).add(type);
                        scan.declaredIn.computeIfAbsent(type, k -> new TreeSet<>()).add(owner);
                    }
                    return super.visitVariable(node, owner);
                }
            }.scan(new TreePath(cu), null);

            new TreePathScanner<Void, String>() {
                private String owner = "";

                @Override
                public Void visitClass(ClassTree node, String method) {
                    String outer = owner;
                    if (!node.getSimpleName().isEmpty()) {
                        owner = node.getSimpleName().toString();
                    }
                    super.visitClass(node, method);
                    owner = outer;
                    return null;
                }

                @Override
                public Void visitMethod(MethodTree node, String enclosing) {
                    return super.visitMethod(node, owner + "#" + node.getName());
                }

                @Override
                public Void visitMethodInvocation(MethodInvocationTree node, String method) {
                    String site = method == null ? owner + "#<field>" : method;
                    if (node.getMethodSelect() instanceof MemberSelectTree select) {
                        record(select.getExpression(), select.getIdentifier().toString(), site);
                    }
                    scan.callersOf.computeIfAbsent(simpleName(node.getMethodSelect()), k -> new TreeSet<>()).add(site);
                    return super.visitMethodInvocation(node, method);
                }

                @Override
                public Void visitMemberReference(MemberReferenceTree node, String method) {
                    record(node.getQualifierExpression(), node.getName().toString(),
                            method == null ? owner + "#<field>" : method);
                    return super.visitMemberReference(node, method);
                }

                private void record(ExpressionTree receiver, String called, String site) {
                    if (BARE.contains(called)) {
                        for (String type : typesByVariable.getOrDefault(simpleName(receiver), Set.of())) {
                            scan.bare.computeIfAbsent(type, k -> new TreeMap<>()).merge(site, 1, Integer::sum);
                        }
                    }
                }
            }.scan(new TreePath(cu), null);
        }
        return scan;
    }

    private static String simpleName(ExpressionTree t) {
        if (t instanceof MemberSelectTree ms) {
            return ms.getIdentifier().toString();
        }
        return t instanceof IdentifierTree id ? id.getName().toString() : "";
    }
}
