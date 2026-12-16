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
    void reviewedNamesAreExact() {
        assertThat(ToolReadPermissionRegistry.NON_MONEY_REVIEWED).containsExactly(
            "camera_events", "cold_chain_alert_active", "food_sample_trace",
            "haccp_status_query", "ingredient_nutrition_fact_query", "nutrition_label_lookup",
            "ssop_execution_today", "ssop_production_gate_check", "supplier_delivery_eta",
            "supplier_qualification_lookup", "supplier_qualification_query_expiring", "system_go_back");
        assertThat(ToolReadPermissionRegistry.PURCHASE_DOMAIN).doesNotContain("customer_purchase_history");
        assertThat(ToolReadPermissionRegistry.FIELD_DECLARATIONS.get("customer_purchase_history"))
                .containsExactly(SensitiveField.SALES);
        assertThat(ToolReadPermissionRegistry.FIELD_DECLARATIONS.get("customer_stats"))
                .containsExactlyInAnyOrder(SensitiveField.SALES, SensitiveField.RECEIVABLE);
        for (String name : List.of("order_list", "order_today", "order_query", "product_sales_ranking",
                "shipment_query", "shipment_by_customer", "shipment_by_date", "shipment_pending_today",
                "shipment_stats_query", "customer_revenue_trend", "report_sales", "sales_report")) {
            assertThat(ToolReadPermissionRegistry.salesDomain(name)).as(name).isTrue();
        }
    }

    @Test
    void currencyPrefixesMatchSmartBiPlusHistoricalCodesAndAliases() {
        // SmartBIUploadController.CURRENCIES is also pinned by Python's test_insight_price_permission_r2.
        var upload = org.springframework.test.util.ReflectionTestUtils.getField(
                com.cretas.aims.controller.SmartBIUploadController.class, "CURRENCIES");
        Set<String> shared = new HashSet<>(CurrencyPrefixes.CODES);
        // Extra withdrawn SIX codes and local aliases must never become ID prefixes.
        shared.removeAll(Set.of("""
                ALK AOK AON AOR ARA ARP ARY BAD BEC BEL BGJ BGK BOP BRB BRC BRE BRN BRR
                BUK CHC CSJ CSK DDM ECS ECV ESA ESB GEK GHP GNE GNS GQE GWE HRD ILP ILR
                ISJ LAJ LSM LTT LUC LUL LVR MLF MTP MVQ MXP MZE NIC PEH PEI PES PLZ RHD
                RMB ROK SDP SUR TJR UAK UGS UGW UYN UYP VNC XEU XRE Y YDD YEN YUAN YUD
                YUN ZAL ZRN ZRZ ZWC 元
                """.trim().split("\\s+")));
        assertThat(shared).isEqualTo(upload);
    }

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
        assertThat(tools.values()).containsAll(ToolReadPermissionRegistry.NON_MONEY_REVIEWED);
        List<String> missing = new ArrayList<>();
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"), null,
                    files.getJavaFileObjectsFromPaths(tools.keySet()));
            for (var unit : task.parse()) {
                String name = tools.remove(Path.of(unit.getSourceFile().toUri()));
                var declared = ToolReadPermissionRegistry.FIELD_DECLARATIONS.getOrDefault(name, Set.of());
                boolean purchase = ToolReadPermissionRegistry.PURCHASE_DOMAIN.contains(name);
                if (unit.getPackageName().toString().endsWith(".impl.purchase")) {
                    assertThat(purchase).as("purchase registry: %s", name).isTrue();
                }
                if (purchase) assertThat(declared).as("purchase price: %s", name).contains(SensitiveField.UNIT_PRICE);
                var keys = new OutputKeys();
                keys.scan(unit, null);
                boolean reviewed = ToolReadPermissionRegistry.NON_MONEY_REVIEWED.contains(name);
                assertThat(ToolReadPermissionRegistry.registeredNonMoney(name)).as(name).isEqualTo(reviewed);
                if (reviewed) {
                    assertThat(keys.unverifiable).as("unverifiable output of %s", name).isEmpty();
                    assertThat(declared).as(name).isEmpty();
                }
                for (String key : keys.found) {
                    if (ToolReadPermissionGate.COUNT_KEYS.contains(key)) continue;
                    for (SensitiveField type : SensitiveField.values()) {
                        if (SensitiveField.classify(key, purchase, ToolReadPermissionRegistry.salesDomain(name), type::equals).isPresent() && !declared.contains(type)) {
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
        final Set<String> unverifiable = new HashSet<>();
        private static final Set<String> INDIRECT = Set.of("valueToTree", "convertValue", "buildPageResult",
                "putAll", "setAll", "writeValueAsString", "writeValueAsBytes", "readTree", "readValue",
                "getClass", "getDeclaredFields", "getFields", "invoke", "copyProperties", "toMap", "toJson");

        private void checkName(String name) {
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("service") || lower.endsWith("dto") || lower.endsWith("response")
                    || lower.contains("reflect") || INDIRECT.contains(name)) unverifiable.add(name);
        }

        @Override
        public Void visitIdentifier(com.sun.source.tree.IdentifierTree id, Void unused) {
            checkName(id.getName().toString());
            return super.visitIdentifier(id, unused);
        }

        @Override
        public Void visitMemberSelect(MemberSelectTree member, Void unused) {
            checkName(member.getIdentifier().toString());
            return super.visitMemberSelect(member, unused);
        }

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
            else unverifiable.add("dynamic key " + key);
        }
    }
}
