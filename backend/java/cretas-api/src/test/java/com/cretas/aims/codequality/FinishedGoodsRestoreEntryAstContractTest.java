package com.cretas.aims.codequality;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F4-RECALL-LINK-1202 (审查 F-3b): 成品补量恢复入口 (盘点盘盈、投料还回、同批号追加入库、手工加量) 必须用
 * {@code finishedGoodsRecallGuard.staysDefectiveOnRestore(..)} 判定, 不能退回只看召回的 {@code hasRecallRecord(..)} ——
 * 否则隔离仓专门通道 (QUARANTINE_CHANNEL) 建出的不合格新批会在报损扣空后被补量洗回可售。
 * 真 PG 用例只走了盘盈一个入口, 这道源码闸钉住另外三个。只解析 (javac parse), 不编译。
 */
class FinishedGoodsRestoreEntryAstContractTest {
    private static final String GUARD = "finishedGoodsRecallGuard";
    private static final String MAIN = "src/main/java/com/cretas/aims/";

    /** (源文件, 方法名): 方法名有重载时, 同名方法里至少一处调用新判定, 且都不直接调 hasRecallRecord。 */
    private static final List<String[]> ENTRIES = List.of(
            new String[]{"service/factory/impl/FactoryStocktakeServiceImpl.java", "applyFinishedGoods", "盘点盘盈"},
            new String[]{"service/inventory/impl/FinishedGoodsFeedServiceImpl.java", "restore", "投料还回"},
            new String[]{"service/impl/ProductionPlanServiceImpl.java", "createFinishedGoodsForOutputLine", "同批号追加入库"},
            new String[]{"service/inventory/impl/SalesServiceImpl.java", "adjustFinishedGoodsQuantity", "手工加量"});

    @TestFactory
    Stream<DynamicTest> everyRestoreEntryUsesTheCombinedJudgement() {
        return ENTRIES.stream().map(e -> DynamicTest.dynamicTest(e[2] + " " + e[1], () -> {
            List<String> calls = guardCallsIn(Path.of(MAIN + e[0]), e[1]);
            assertThat(calls).as(e[0] + "#" + e[1] + " 找到同名方法并读出 guard 调用 (空 = 方法改名或仪器失效)")
                    .isNotEmpty();
            assertThat(calls).as(e[2] + " 必须调用 staysDefectiveOnRestore").contains("staysDefectiveOnRestore");
            assertThat(calls).as(e[2] + " 不能退回只看召回的 hasRecallRecord").doesNotContain("hasRecallRecord");
        }));
    }

    /**
     * 阳性对照: 仪器对一个已知只调 hasRecallRecord 的恢复类方法 (小结撤销后重建, InterimSettleServiceImpl) 读得出
     * hasRecallRecord —— 证明本闸能看见「退回旧判定」。
     */
    @TestFactory
    Stream<DynamicTest> instrumentSeesHasRecallRecordWhereItIsStillUsed() {
        return Stream.of(DynamicTest.dynamicTest("InterimSettleServiceImpl 读得出 hasRecallRecord", () -> {
            Path file = Path.of(MAIN + "service/yield/impl/InterimSettleServiceImpl.java");
            List<String> all = new ArrayList<>();
            for (MethodTree method : methods(file)) {
                all.addAll(guardCalls(method));
            }
            assertThat(all).contains("hasRecallRecord");
        }));
    }

    private static List<String> guardCallsIn(Path file, String methodName) throws IOException {
        List<String> calls = new ArrayList<>();
        boolean found = false;
        for (MethodTree method : methods(file)) {
            if (method.getName().contentEquals(methodName)) {
                found = true;
                calls.addAll(guardCalls(method));
            }
        }
        assertThat(found).as(file + " 里应有方法 " + methodName).isTrue();
        return calls;
    }

    private static List<String> guardCalls(MethodTree method) {
        List<String> calls = new ArrayList<>();
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                if (node.getMethodSelect() instanceof MemberSelectTree select
                        && receiverName(select.getExpression()).equals(GUARD)) {
                    calls.add(select.getIdentifier().toString());
                }
                return super.visitMethodInvocation(node, unused);
            }
        }.scan(method, null);
        return calls;
    }

    private static String receiverName(Tree expression) {
        if (expression instanceof IdentifierTree id) return id.getName().toString();
        if (expression instanceof MemberSelectTree select) return select.getIdentifier().toString();
        return "";
    }

    private static List<MethodTree> methods(Path file) throws IOException {
        String source = Files.readString(file, StandardCharsets.UTF_8);
        JavaFileObject unit = new SimpleJavaFileObject(file.toUri(), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        JavacTask task = (JavacTask) ToolProvider.getSystemJavaCompiler()
                .getTask(null, null, d -> { }, List.of("-proc:none"), null, List.of(unit));
        List<MethodTree> out = new ArrayList<>();
        for (CompilationUnitTree tree : task.parse()) {
            new TreeScanner<Void, Void>() {
                @Override
                public Void visitMethod(MethodTree node, Void unused) {
                    out.add(node);
                    return super.visitMethod(node, unused);
                }
            }.scan(tree, null);
        }
        return out;
    }
}
