package com.cretas.aims.ai.tool.gateway.readperm;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** R5 probe (599e013294), remeasured after B765 and B802. No live users or database. */
class ToolReadPermissionUsabilityContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    record Group(List<String> tools, List<String> granted, List<String> original, List<String> restricted) {}
    private record Fixtures(Map<String, String> replay, String defaultInput, List<String> samples, List<Group> groups) {}

    @Test
    void replayDefaultRoles() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(ToolReadPermissionGate.class);
        Level level = logger.getLevel();
        try (var stream = getClass().getResourceAsStream("/readperm/r5.json")) {
            logger.setLevel(Level.ERROR); // Avoid logging every synthetic strip in CI.
            Fixtures fixtures = JSON.readValue(stream, Fixtures.class);
            boolean generate = Boolean.getBoolean("r5.generate");
            if (generate) {
                fixtures = new Fixtures(fixtures.replay, fixtures.defaultInput, fixtures.samples, R5Generator.groups());
            }
            replay(fixtures);
            if (generate) {
                Files.writeString(Path.of("target/r5.json"), JSON.writeValueAsString(fixtures));
            }
        } finally {
            logger.setLevel(level);
            ReadPermShadowLedger.reset();
        }
    }

    @Test
    void salesGrantCannotRevealPurchasePrices() throws Exception {
        User user = new User();
        user.setId(9001L);
        user.setFactoryId("F006");
        user.setRoleCode("procurement_manager");
        user.setIsActive(true);
        var gate = ToolReadPermissionShadowProbeTest.gate(user);
        var env = new MockEnvironment();
        ReflectionTestUtils.setField(gate, "modes", new ReadPermModeResolver(env, null));
        var thresholds = mock(ThresholdResolverService.class);
        when(thresholds.getString("F006", ThresholdKeys.SALES_PERMISSION_AMOUNT_VIEW, null))
                .thenReturn("procurement_manager");
        when(thresholds.getString("F006", ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW, null))
                .thenReturn("finance_manager");
        ReflectionTestUtils.setField(ReflectionTestUtils.getField(gate, "permissions"), "thresholdResolver", thresholds);
        Map<String, Object> ctx = Map.of("factoryId", "F006", "userId", user.getId(), "userRole", user.getRoleCode());
        assertThat(gate.canView(SensitiveField.SALES, ctx)).isTrue();
        var tools = ToolReadPermissionShadowProbeTest.readTools();
        try (var stream = getClass().getResourceAsStream("/readperm/r5.json")) {
            var samples = JSON.readValue(stream, Fixtures.class).samples;
            for (String name : List.of("purchase_order_detail", "purchase_order_list")) {
                var tool = tools.stream().filter(t -> name.equals(t.getToolName())).findFirst().orElseThrow();
                assertThat(gate.denyReason(tool, ctx)).isEmpty();
                assertThat(probe(gate, env, ctx, tool, samples.get(0))).as("%s #0", name).isEqualTo("{}");
                assertThat(probe(gate, env, ctx, tool, samples.get(3))).as("%s #3", name).isEqualTo("[\"单价\"]");
            }
            assertThat(gate.canView(SensitiveField.UNIT_PRICE, ctx)).isFalse();
        } finally {
            ReadPermShadowLedger.reset();
        }
    }

    private void replay(Fixtures fixtures) throws Exception {
        Map<String, Group> baseline = new HashMap<>();
        for (Group group : fixtures.groups)
            for (String name : group.tools) assertThat(baseline.put(name, group)).isNull();
        assertThat(fixtures.samples).hasSize(7);
        assertThat(fixtures.replay).hasSize(6);
        List<ToolExecutor> tools = ToolReadPermissionShadowProbeTest.readTools();
        long id = 1000;
        int pairs = 0, granted = 0, original = 0, restricted = 0;
        for (String factory : List.of("F006", "LSMDEMO")) {
            int cases = 0, full = 0, changed = 0, allChanged = 0, proseOrCount = 0, admins = 0;
            for (FactoryUserRole role : FactoryUserRole.values()) {
                if (role == FactoryUserRole.unactivated) continue;
                User user = new User();
                user.setId(++id);
                user.setFactoryId(factory);
                user.setRoleCode(role.name());
                user.setIsActive(true);
                ToolReadPermissionGate gate = ToolReadPermissionShadowProbeTest.gate(user);
                MockEnvironment env = new MockEnvironment();
                ReflectionTestUtils.setField(gate, "modes", new ReadPermModeResolver(env, null));
                Map<String, Object> ctx = Map.of("factoryId", factory, "userId", id, "userRole", role.name());
                for (ToolExecutor tool : tools) {
                    pairs++;
                    String name = tool.getToolName();
                    Group group = baseline.get(name);
                    boolean allowed = gate.denyReason(tool, ctx).isEmpty();
                    assertThat(allowed).as("%s %s", role, name).isEqualTo(group != null && group.granted.contains(role.name()));
                    if (!allowed) continue;
                    granted++;
                    String input = fixtures.replay.getOrDefault(name, fixtures.defaultInput);
                    String output = probe(gate, env, ctx, tool, input);
                    boolean different = !input.equals(output);
                    if (different) {
                        allChanged++;
                        if (changedProseOrCount(JSON.readTree(input), JSON.readTree(output))) proseOrCount++;
                    }
                    if (role == FactoryUserRole.factory_super_admin || role == FactoryUserRole.platform_admin) {
                        admins++;
                        assertThat(output).as("%s %s", role, name).isEqualTo(input);
                    }
                    if (fixtures.replay.containsKey(name)) {
                        cases++;
                        var fields = ToolReadPermissionRegistry.resolve(tool).orElseThrow().fields();
                        boolean complete = fields.stream().allMatch(field -> gate.canView(field, ctx));
                        if (complete) {
                            full++;
                            assertThat(output).as("%s %s", role, name).isEqualTo(input);
                        }
                        if (!complete && name.equals("order_list")) {
                            assertThat(JSON.readTree(output).findValue("totalAmount")).isNull();
                        }
                        if (!complete && name.equals("report_finance")) {
                            JsonNode result = JSON.readTree(output);
                            assertThat(result.has("message")).isFalse();
                            if (!gate.canView(SensitiveField.AMOUNT, ctx))
                                assertThat(result.path("data").has("totalRevenue") || result.path("data").has("grossProfit")).isFalse();
                            if (!gate.canView(SensitiveField.COST, ctx))
                                assertThat(result.path("data").has("totalCost")).isFalse();
                            if (!gate.canView(SensitiveField.RECEIVABLE, ctx))
                                assertThat(result.path("data").has("accountsReceivable")).isFalse();
                        }
                        if (different) {
                            changed++;
                            System.out.printf("R6 CHANGE %s %s %s %s%n", factory, role, name, output);
                        }
                    }
                    boolean limited = group.restricted.contains(role.name());
                    if (limited) restricted++;
                    if (group.original.contains(role.name())) {
                        original++;
                        assertThat(limited).isTrue();
                    }
                    for (int i = 0; i < fixtures.samples.size(); i++) {
                        String sample = fixtures.samples.get(i);
                        String expected = !limited || i == 1 ? sample : i == 3 ? "[\"单价\"]" : "{}";
                        assertThat(probe(gate, env, ctx, tool, sample)).as("%s %s #%d", role, name, i).isEqualTo(expected);
                    }
                }
            }
            System.out.printf("R6 %s cases=%d full=%d changed=%d admins=%d any=%d proseOrCount=%d%n",
                    factory, cases, full, changed, admins, allChanged, proseOrCount);
            assertThat(cases).isEqualTo(94);
            assertThat(changed).isLessThanOrEqualTo(20);
            assertThat(admins).isPositive();
        }
        System.out.printf("R6 pairs=%d granted=%d original=%d extended=%d%n", pairs, granted, original, restricted);
        assertThat(pairs).isEqualTo(17226);
        assertThat(granted).isEqualTo(10178);
        assertThat(original).isEqualTo(210);
        assertThat(restricted).isEqualTo(8280);
    }

    private static boolean changedProseOrCount(JsonNode before, JsonNode after) {
        return List.of("message", "summary", "totalCount", "totalPages", "totalElements", "total", "counts", "issues")
                .stream().anyMatch(k -> !before.path(k).equals(after.path(k)));
    }

    private static String probe(ToolReadPermissionGate gate, MockEnvironment env, Map<String, Object> ctx,
                                ToolExecutor tool, String input) {
        var site = ToolInvocationEntry.Site.TOOL_DISPATCH_B;
        ReadPermShadowLedger.reset();
        env.setProperty(ReadPermModeResolver.PROPERTY, "off");
        assertThat(gate.afterRead(site, tool, ctx, input)).isEqualTo(input);
        assertThat(ReadPermShadowLedger.recent()).isEmpty();
        env.setProperty(ReadPermModeResolver.PROPERTY, "shadow");
        assertThat(gate.afterRead(site, tool, ctx, input)).isEqualTo(input);
        var events = ReadPermShadowLedger.recent();
        ReadPermShadowLedger.reset();
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        String result = gate.afterRead(site, tool, ctx, input);
        int expected = result.equals(input) ? 0 : 1;
        assertThat(events).hasSize(expected);
        assertThat(ReadPermShadowLedger.recent()).hasSize(expected);
        return result;
    }
}
