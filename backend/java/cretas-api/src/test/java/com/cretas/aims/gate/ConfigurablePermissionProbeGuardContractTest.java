package com.cretas.aims.gate;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import org.junit.jupiter.api.DisplayName;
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
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-PERSON-GRANT-1202 第 4 项: 「这个人能不能看」的两个新查看码只许走用户路径 ({@code hasPermission(user, code)} /
 * {@code ToolRbacGuard.hasAnyPermission}), 不许走探针 ({@code roleHasPermission} / {@code roleHasConfiguredPermission})。
 *
 * <p>为什么: 探针只看岗位名单, 按人授权名单在那里不生效 —— 被单独授权的人会在走探针的出口被静默拒绝,
 * 反过来要是有人「为了让按人授权生效」去改探针, 又会让没 id 的探针账号读名单。两头都错, 所以在源码层钉死。
 *
 * <p>两条规则 (AST, 只 parse 不解析符号):
 * <ol>
 *   <li>任何探针调用的实参里直接出现新码 (常量名或字面量) ⇒ 违例。</li>
 *   <li>任何引用了新码的文件 (定义它们的 PermissionService / PermissionServiceImpl 除外) 里出现探针调用 ⇒ 违例
 *       (堵「先赋给局部变量再传进探针」)。</li>
 * </ol>
 * 已知盲区: 码在 A 文件放进集合、B 文件遍历集合调探针 —— 现有这种写法 (MyTodoAggregatorServiceImpl.TYPE_PERMISSIONS)
 * 只装审批码; 新增查看码进集合时规则 2 在 A 文件不报。由本测试的阳性对照 + 回执调用点表兜底。
 */
class ConfigurablePermissionProbeGuardContractTest {
    private static final Path MAIN_ROOT = Paths.get("src/main/java");
    private static final Set<String> PROBES = Set.of("roleHasPermission", "roleHasConfiguredPermission");
    private static final Set<String> CODE_NAMES = Set.of("CUSTOMER_NAME_VIEW_ALL_PERMISSION", "SHIPMENT_PENDING_VIEW_ALL_PERMISSION");
    private static final Set<String> CODE_LITERALS = Set.of("customer:name:view_all", "shipment:pending:view_all");
    /** 定义这两个码 / 实现探针本身的文件。 */
    private static final Set<String> DEFINITION_FILES = Set.of("PermissionService.java", "PermissionServiceImpl.java");

    @Test
    @DisplayName("🔴 产品树里没有任何出口用探针判两个新查看码")
    void productionTreeNeverDecidesNewViewCodesThroughProbes() throws IOException {
        List<Path> sources;
        try (Stream<Path> walk = Files.walk(MAIN_ROOT)) {
            sources = walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java")).toList();
        }
        assertThat(sources).as("src/main/java 一个 .java 都没走到 —— 仪器坏了").hasSizeGreaterThan(500);
        List<String> violations = new ArrayList<>();
        int filesReferencingCodes = 0;
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, null)) {
            for (CompilationUnitTree cu : parse(fm.getJavaFileObjectsFromPaths(sources), fm)) {
                Scan scan = scan(cu);
                if (scan.referencesCode) filesReferencingCodes++;
                violations.addAll(scan.violations);
            }
        }
        // 一定会发生的读数: 至少 PersonalViewGrants + FactoryConfigAgentTool + 定义文件引用了新码
        assertThat(filesReferencingCodes).as("引用新码的文件数 (为 0 说明仪器没认出码)").isGreaterThanOrEqualTo(3);
        assertThat(violations).isEmpty();
    }

    @Test
    @DisplayName("仪器自检: 阳性 (常量 / 字面量 / 经局部变量) 必报, 阴性 (用户路径 / 别的码) 不报")
    void instrumentSelfCheck() throws IOException {
        String positiveConstant = """
                class A { boolean f(PermissionService p, String f, String r) {
                    return p.roleHasPermission(f, r, PermissionService.CUSTOMER_NAME_VIEW_ALL_PERMISSION); } }""";
        String positiveLiteral = """
                class B { boolean f(PermissionService p, String f, String r) {
                    return p.roleHasConfiguredPermission(f, r, "shipment:pending:view_all"); } }""";
        String positiveIndirect = """
                class C { boolean f(PermissionService p, String f, String r) {
                    String code = SHIPMENT_PENDING_VIEW_ALL_PERMISSION;
                    return p.roleHasPermission(f, r, code); } }""";
        String negativeUserPath = """
                class D { boolean f(PermissionService p, User u, ToolRbacGuard g, java.util.Map<String, Object> ctx) {
                    return p.hasPermission(u, PermissionService.CUSTOMER_NAME_VIEW_ALL_PERMISSION)
                        || g.hasAnyPermission(ctx, "shipment:pending:view_all"); } }""";
        String negativeOtherCode = """
                class E { boolean f(PermissionService p, String f, String r) {
                    return p.roleHasPermission(f, r, PermissionService.DISPOSAL_APPROVE_PERMISSION); } }""";
        assertThat(scanSource("A", positiveConstant).violations).hasSize(1);
        assertThat(scanSource("B", positiveLiteral).violations).hasSize(1);
        assertThat(scanSource("C", positiveIndirect).violations).hasSize(1);
        assertThat(scanSource("D", negativeUserPath).violations).isEmpty();
        assertThat(scanSource("D", negativeUserPath).referencesCode).isTrue();
        assertThat(scanSource("E", negativeOtherCode).violations).isEmpty();
    }

    // ───────────────────── 仪器 ─────────────────────

    private static final class Scan {
        boolean referencesCode;
        final List<String> probeCalls = new ArrayList<>();
        final List<String> violations = new ArrayList<>();
    }

    private static Scan scan(CompilationUnitTree cu) {
        String file = cu.getSourceFile().getName();
        String simple = file.substring(Math.max(file.lastIndexOf('/'), file.lastIndexOf('\\')) + 1);
        Scan out = new Scan();
        cu.accept(new TreeScanner<Void, Void>() {
            @Override
            public Void visitIdentifier(IdentifierTree node, Void unused) {
                if (CODE_NAMES.contains(node.getName().toString())) out.referencesCode = true;
                return super.visitIdentifier(node, unused);
            }

            @Override
            public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                if (CODE_NAMES.contains(node.getIdentifier().toString())) out.referencesCode = true;
                return super.visitMemberSelect(node, unused);
            }

            @Override
            public Void visitLiteral(LiteralTree node, Void unused) {
                if (node.getValue() instanceof String s && CODE_LITERALS.contains(s)) out.referencesCode = true;
                return super.visitLiteral(node, unused);
            }

            @Override
            public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                String name = switch (node.getMethodSelect().getKind()) {
                    case MEMBER_SELECT -> ((MemberSelectTree) node.getMethodSelect()).getIdentifier().toString();
                    case IDENTIFIER -> ((IdentifierTree) node.getMethodSelect()).getName().toString();
                    default -> "";
                };
                if (PROBES.contains(name)) {
                    String where = simple + " [" + out.probeCalls.size() + "] " + node.getMethodSelect();
                    out.probeCalls.add(where);
                    for (var arg : node.getArguments()) {
                        if (mentionsCode(arg)) out.violations.add(where + " 探针实参直接是新查看码: " + node);
                    }
                }
                return super.visitMethodInvocation(node, unused);
            }
        }, null);
        if (out.referencesCode && !DEFINITION_FILES.contains(simple)) {
            for (String call : out.probeCalls) {
                String v = call + " 引用了新查看码的文件里调了探针";
                if (out.violations.stream().noneMatch(existing -> existing.startsWith(call))) out.violations.add(v);
            }
        }
        return out;
    }

    private static boolean mentionsCode(com.sun.source.tree.Tree arg) {
        boolean[] hit = {false};
        arg.accept(new TreeScanner<Void, Void>() {
            @Override
            public Void visitIdentifier(IdentifierTree node, Void unused) {
                if (CODE_NAMES.contains(node.getName().toString())) hit[0] = true;
                return null;
            }

            @Override
            public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                if (CODE_NAMES.contains(node.getIdentifier().toString())) hit[0] = true;
                return super.visitMemberSelect(node, unused);
            }

            @Override
            public Void visitLiteral(LiteralTree node, Void unused) {
                if (node.getValue() instanceof String s && CODE_LITERALS.contains(s)) hit[0] = true;
                return null;
            }
        }, null);
        return hit[0];
    }

    private static Scan scanSource(String name, String src) throws IOException {
        JavaFileObject inMemory = new SimpleJavaFileObject(
                URI.create("string:///" + name + ".java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return src;
            }
        };
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, null)) {
            List<CompilationUnitTree> units = parse(List.of(inMemory), fm);
            assertThat(units).hasSize(1);
            return scan(units.get(0));
        }
    }

    private static List<CompilationUnitTree> parse(Iterable<? extends JavaFileObject> units,
                                                   StandardJavaFileManager fm) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("拿不到 JDK 编译器 —— 仪器坏了, 不是仓里没有违例").isNotNull();
        JavacTask task = (JavacTask) compiler.getTask(null, fm, d -> { }, List.of(), null, units);
        List<CompilationUnitTree> out = new ArrayList<>();
        task.parse().forEach(out::add);
        return out;
    }
}
