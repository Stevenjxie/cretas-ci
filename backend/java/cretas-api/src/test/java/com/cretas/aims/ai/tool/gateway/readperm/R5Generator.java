package com.cretas.aims.ai.tool.gateway.readperm;

import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceVisibility;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/** Rebuild from R5's original field listing and current synthetic default grants.
 * Run ToolReadPermissionUsabilityContractTest#replayDefaultRoles with -Dr5.generate=true.
 * Format the result with python -m json.tool --no-ensure-ascii --indent 2 before replacing the fixture.
 * The contract verifies all seven samples in all three modes before writing target/r5.json.
 */
final class R5Generator {
    private record Roles(List<String> granted, List<String> original, List<String> restricted) {
        Roles() { this(new ArrayList<>(), new ArrayList<>(), new ArrayList<>()); }
    }

    private record Input(Map<String, List<SensitiveField>> original) {}

    static List<ToolReadPermissionUsabilityContractTest.Group> groups() throws Exception {
        Input input;
        try (var stream = R5Generator.class.getResourceAsStream("/readperm/r5-fields.json")) {
            input = new ObjectMapper().readValue(stream, Input.class);
        }
        var first = measure("F006", input);
        assertThat(measure("LSMDEMO", input)).isEqualTo(first);
        assertThat(first.keySet()).containsAll(input.original.keySet());
        Map<Roles, List<String>> groups = new LinkedHashMap<>();
        first.forEach((tool, roles) -> groups.computeIfAbsent(roles, k -> new ArrayList<>()).add(tool));
        return groups.entrySet().stream().map(e -> new ToolReadPermissionUsabilityContractTest.Group(
                e.getValue(), e.getKey().granted, e.getKey().original, e.getKey().restricted)).toList();
    }

    private static Map<String, Roles> measure(String factory, Input input) throws Exception {
        var tools = ToolReadPermissionShadowProbeTest.readTools();
        Map<String, Roles> result = new TreeMap<>();
        long id = 1000;
        var rolesByName = Arrays.stream(FactoryUserRole.values()).sorted(Comparator.comparing(FactoryUserRole::name));
        for (var role : rolesByName.toList()) {
            if (role == FactoryUserRole.unactivated) continue;
            User user = new User();
            user.setId(++id);
            user.setFactoryId(factory);
            user.setRoleCode(role.name());
            user.setIsActive(true);
            var gate = ToolReadPermissionShadowProbeTest.gate(user);
            Map<String, Object> ctx = Map.of("factoryId", factory, "userId", id, "userRole", role.name());
            var prices = (PriceVisibility) ReflectionTestUtils.getField(gate, "priceVisibility");
            for (var tool : tools) {
                if (gate.denyReason(tool, ctx).isPresent()) continue;
                String name = tool.getToolName();
                Roles roles = result.computeIfAbsent(name, k -> new Roles());
                roles.granted.add(role.name());
                boolean statement = Set.of("income_statement_query", "balance_sheet_query",
                        "cashflow_statement_query").contains(name);
                boolean shipped = name.equals("report_shipped_gross_profit");
                boolean purchase = Set.of("purchase_order_list", "purchase_order_detail").contains(name);
                boolean hidden = statement ? !gate.canView(SensitiveField.AMOUNT, ctx)
                        : shipped ? !prices.canView(user, PriceSensitive.FINANCE)
                        : input.original.getOrDefault(name, List.of()).stream().anyMatch(f -> !gate.canView(f, ctx));
                if (hidden) roles.original.add(role.name());

                // R5 scan uses permissions independently of the output under test.
                boolean scan = statement ? hidden : !ToolReadPermissionRegistry.NON_MONEY_REVIEWED.contains(name)
                        && (!gate.canView(SensitiveField.UNIT_PRICE, ctx)
                        || !gate.canView(SensitiveField.RECEIVABLE, ctx)
                        || !gate.canView(SensitiveField.SALES, ctx)
                        || (shipped ? hidden : !gate.canView(SensitiveField.COST, ctx)
                        || (!purchase && !gate.canView(SensitiveField.AMOUNT, ctx))));
                if (scan) roles.restricted.add(role.name());
            }
        }
        return result;
    }
}
