package com.cretas.aims.ai.tool.gateway.readperm;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.finance.StatementAmountAccess;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.objenesis.ObjenesisStd;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 影子探测 (AI-LLM-TOOLS-P01 ②): 每个角色 × 每个读工具, 统计 would-deny 与 would-strip。
 *
 * <p>数据口径: 本地合成 —— 工厂 F006 / LSMDEMO 的账号用各角色的平台默认权限矩阵 ({@link PermissionServiceImpl}
 * 无工厂覆盖), 不连任何库、不写任何数据。两厂的线上权限配置覆盖不在本探测内 (需生产只读另跑)。
 * would-strip 按工具的字段声明推 (真实返回里还有全局类字段, 见 {@link SensitiveField#global()})。
 * 报告写 {@code target/read-perm-shadow-probe.txt}。
 */
class ToolReadPermissionShadowProbeTest {

    private static final List<String> FACTORIES = List.of("F006", "LSMDEMO");

    @Test
    @DisplayName("角色×读工具 影子探测: 计数 + 报告")
    void probeEveryRoleAgainstEveryReadTool() throws Exception {
        List<ToolExecutor> readTools = readTools();
        assertThat(readTools.size()).as("阳性对照: 真的扫到了读工具").isGreaterThan(100);

        List<FactoryUserRole> roles = new ArrayList<>();
        for (FactoryUserRole role : FactoryUserRole.values()) {
            if (role != FactoryUserRole.unactivated) {
                roles.add(role);
            }
        }
        StringBuilder report = new StringBuilder();
        Map<String, int[]> perRole = new TreeMap<>();
        Map<String, Integer> undeclaredTools = new TreeMap<>();
        Map<String, List<String>> stripByRoleField = new TreeMap<>();
        long id = 1000;
        int pairs = 0;
        for (String factory : FACTORIES) {
            for (FactoryUserRole role : roles) {
                User user = new User();
                user.setId(++id);
                user.setFactoryId(factory);
                user.setRoleCode(role.name());
                user.setIsActive(true);
                ToolReadPermissionGate gate = gate(user);
                Map<String, Object> ctx = new HashMap<>();
                ctx.put("factoryId", factory);
                ctx.put("userId", user.getId());
                ctx.put("userRole", role.name());
                int[] counts = perRole.computeIfAbsent(factory + "/" + role.name(), k -> new int[4]);
                for (ToolExecutor tool : readTools) {
                    pairs++;
                    Optional<ToolReadPermissionGate.DenyReason> deny = gate.denyReason(tool, ctx);
                    if (deny.isPresent()) {
                        if (deny.get() == ToolReadPermissionGate.DenyReason.UNDECLARED) {
                            counts[0]++;
                            undeclaredTools.merge(tool.getToolName(), 1, Integer::sum);
                        } else {
                            counts[1]++;
                        }
                        continue;
                    }
                    for (String field : ToolReadPermissionGate.declaredFieldClasses(tool)) {
                        if (!gate.canView(SensitiveField.valueOf(field), ctx)) {
                            counts[2]++;
                            stripByRoleField.computeIfAbsent(factory + "/" + role.name() + " " + field,
                                    k -> new ArrayList<>()).add(tool.getToolName());
                        }
                    }
                    counts[3]++;
                }
            }
        }
        report.append("read tools=").append(readTools.size()).append(" roles=").append(roles.size())
                .append(" factories=").append(FACTORIES).append(" pairs=").append(pairs).append('\n');
        report.append("factory/role\twouldDeny.UNDECLARED\twouldDeny.MISSING_PERMISSION\twouldStrip(fields)\tallowed\n");
        perRole.forEach((k, c) -> report.append(k).append('\t').append(c[0]).append('\t').append(c[1]).append('\t')
                .append(c[2]).append('\t').append(c[3]).append('\n'));
        report.append("\nwould-strip by role/field -> tools\n");
        stripByRoleField.forEach((k, v) -> report.append(k).append(" -> ").append(v).append('\n'));
        report.append("\nundeclared read tools (").append(undeclaredTools.size()).append(")\n");
        undeclaredTools.keySet().forEach(t -> report.append(t).append('\n'));
        Path out = Paths.get("target", "read-perm-shadow-probe.txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, report.toString(), StandardCharsets.UTF_8);
        System.out.println(report.substring(0, Math.min(report.length(), 6000)));

        assertThat(pairs).isEqualTo(readTools.size() * roles.size() * FACTORIES.size());
        // 判定真的分得开: 既有放行也有拒绝, 否则仪器多半是坏的 (形态 A: 命中率 0% / 100%)。
        int allowed = perRole.values().stream().mapToInt(c -> c[3]).sum();
        int denied = perRole.values().stream().mapToInt(c -> c[0] + c[1]).sum();
        assertThat(allowed).isPositive();
        assertThat(denied).isPositive();
        // Login-only tools and undeclared tools alone can produce both outcomes even with a broken RBAC backend.
        for (String factory : FACTORIES) {
            assertThat(perRole.get(factory + "/viewer")[1]).isPositive();
            assertThat(perRole.get(factory + "/factory_super_admin")[3])
                    .isGreaterThan(perRole.get(factory + "/viewer")[3]);
            assertThat(stripByRoleField.get(factory + "/viewer UNIT_PRICE")).contains("purchase_order_detail");
            assertThat(stripByRoleField.get(factory + "/procurement_manager AMOUNT"))
                    .doesNotContain("purchase_order_detail", "purchase_order_list");
        }
    }

    private static ToolReadPermissionGate gate(User user) {
        UserRepository users = mock(UserRepository.class);
        when(users.findById(anyLong())).thenAnswer(inv -> user.getId().equals(inv.getArgument(0))
                ? Optional.of(user) : Optional.empty());
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        // L1 review: 裸 new 时 L2/L1 仓库为 null, 鉴权路径 requireAvailable=true 会抛 503 (配置不可用),
        // 闸的 hasAny 把它吞成 false —— 探针读到的「缺权限」其实是「权限服务不可用」(形态 A)。
        // 这里给两层配置各接一个「查询成功但无行」的仓库, 解析链落到代码内兜底矩阵 PERMISSION_MATRIX
        // (= 仓库里的默认角色矩阵; 线上 L1 种子/工厂 L2 覆盖不在本探测内)。
        org.springframework.test.util.ReflectionTestUtils.setField(permissions, "factoryConfigRepo",
                mock(com.cretas.aims.repository.config.FactoryModuleConfigRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(permissions, "platformRepo",
                mock(com.cretas.aims.repository.permission.PlatformRolePermissionRepository.class));
        ReadPermModeResolver shadow = new ReadPermModeResolver(null, null);
        return new ToolReadPermissionGate(shadow, new WriteGuardService(), users, permissions,
                new PriceVisibility(permissions), new StatementAmountAccess(permissions, users), new ObjectMapper());
    }

    static List<ToolExecutor> readTools() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(ToolExecutor.class));
        ObjenesisStd objenesis = new ObjenesisStd();
        WriteGuardService writeGuard = new WriteGuardService();
        Map<String, ToolExecutor> byName = new TreeMap<>();
        for (var candidate : scanner.findCandidateComponents("com.cretas.aims.ai.tool.impl")) {
            Class<?> type = Class.forName(candidate.getBeanClassName());
            if (type.isInterface() || Modifier.isAbstract(type.getModifiers())) {
                continue;
            }
            try {
                ToolExecutor tool = (ToolExecutor) objenesis.newInstance(type);
                String name = tool.getToolName();
                if (name != null && !writeGuard.isWriteTool(tool)) {
                    byName.putIfAbsent(name, tool);
                }
            } catch (RuntimeException | LinkageError unreadable) {
                // 构造期依赖缺失的工具读不出名字: 不计入 (报告里只统计读得出的)
            }
        }
        return new ArrayList<>(byName.values());
    }

    @SuppressWarnings("unused")
    private static void write(Path p, String s) throws IOException {
        Files.writeString(p, s, StandardCharsets.UTF_8);
    }
}
