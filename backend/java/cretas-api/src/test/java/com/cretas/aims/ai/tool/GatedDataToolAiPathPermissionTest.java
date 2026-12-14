package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.dto.skill.SkillContext;
import com.cretas.aims.dto.skill.SkillDefinition;
import com.cretas.aims.dto.skill.SkillResult;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.smartbi.SmartBiSkillRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.cretas.aims.service.skill.impl.SkillExecutorImpl;
import com.cretas.aims.service.skill.impl.SkillRegistryImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S6 acceptance (ERP-S6-02-SKILL-ROLE-BYPASS-001): a production manager ran the monthly-financial-close
 * Skill and read the balance sheet, while {@code GET finance/report/balance-sheet} is 403 for the same
 * person: tools call services directly, so a controller's gate never runs on the AI / Skill / MCP path.
 *
 * <p>Rule ("AI 能做的 = App 里本来就能做的"): an AI path never returns more than the caller can read
 * from the direct API. {@link GatedDataScan} reads the bytecode: for every controller handler it records the
 * service / repository methods it calls and its effective gate; for every tool the same calls. Every tool,
 * READ and WRITE, is then classified per data method it calls, failing closed (strict sweep, 2026-11-03):</p>
 * <ul>
 *   <li>served only by gated read endpoints → a requirement: those endpoints' gate;</li>
 *   <li>served by some open read endpoint → nothing;</li>
 *   <li>served by no read endpoint → its owner's row in {@code ai/tool/gated-data-domains.tsv} decides (GATE → the
 *       listed read handlers' gate; OPEN / INTERNAL / NO_APP_PAGE → nothing); an owner with no row keeps the gate
 *       of the read endpoints that call its other methods; an owner nothing reads and no row covers fails.</li>
 *   <li>WRITE tools: a data method only write endpoints call is a write, outside this sweep; one a read endpoint
 *       serves is judged against read and write endpoints together (a write endpoint reads on its way too).</li>
 * </ul>
 * The tool's own gate (declared / mapped codes, both permission groups, and role gates) is compared
 * as roles under the real default {@code PermissionServiceImpl} matrix: it may admit no role a requirement refuses.
 * RULED registrations replace the derivation. SURFACE registrations add an explicit HTTP gate comparison
 * while keeping the derived checks.
 * The same applies to every tool of every built-in Skill (declared tools, DAG nodes and fallbacks).
 */
@DisplayName("受控数据: AI / Skill 路径不多于直接接口 (按方法扫描, 未分类即失败)")
public class GatedDataToolAiPathPermissionTest {

    private static final String FACTORY = "F006";
    private static final long PRODUCTION_MANAGER = 9501L;
    private static final long FINANCE_MANAGER = 9502L;
    private static final long SUPER_ADMIN = 9503L;

    static GatedDataScan scan;
    private static Map<String, String[]> registrations;
    private static Map<String, Set<String>> recordedSurfaceDrift;
    private static List<Domain> domains;
    private static Map<String, Set<String>> scopeChecks;
    private static Map<String, String> scopeCheckReasons;

    private static boolean isScopeCheck(String tool, GatedDataScan.DataMethod data) {
        return scopeChecks.getOrDefault(tool, Set.of()).contains(data.toString());
    }

    /**
     * A row of {@code gated-data-domains.tsv}: data owners (repositories / services) whose methods a tool calls
     * but no read endpoint calls. GATE: the listed read handlers serve that data domain in the app, and their
     * gate applies; OPEN: the listed read handlers serve it ungated; INTERNAL: no business data (reason says why);
     * NO_APP_PAGE: no App read page, {@code ruled} is the ruling's gate (codes / roles; both empty = open).
     */
    private record Domain(String name, String kind, java.util.regex.Pattern owners,
                          List<String> handlers, String reason, List<GatedDataScan.Endpoint> derived,
                          Requirement ruled) {
        List<GatedDataScan.Endpoint> endpoints() {
            return derived != null ? derived : handlers.stream().map(scan.readEndpoints::get).toList();
        }
    }

    @BeforeAll
    static void scanOnce() throws Exception {
        scan = GatedDataScan.run();
        registrations = new LinkedHashMap<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                GatedDataToolAiPathPermissionTest.class.getResourceAsStream("/ai/tool/gated-data-registrations.tsv"),
                StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] cols = line.split("\t", 3);
                registrations.put(cols[0], new String[]{cols[1], cols.length > 2 ? cols[2] : ""});
            }
        }
        recordedSurfaceDrift = new LinkedHashMap<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                GatedDataToolAiPathPermissionTest.class.getResourceAsStream("/ai/tool/gated-data-surface-exceptions.tsv"),
                StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] cols = line.split("\t", 3);
                assertThat(cols).as("SURFACE drift row %s", line).hasSize(3);
                assertThat(registrations.get(cols[0])).as("SURFACE drift tool %s", cols[0]).isNotNull();
                assertThat(registrations.get(cols[0])[0]).as("SURFACE drift kind for %s", cols[0]).isEqualTo("SURFACE");
                assertThat(cols[2]).as("SURFACE drift reason for %s", cols[0]).hasSizeGreaterThan(20);
                assertThat(recordedSurfaceDrift.computeIfAbsent(cols[0], key -> new TreeSet<>()).add(cols[1]))
                        .as("duplicate SURFACE drift for %s", cols[0]).isTrue();
            }
        }
        // Scope-check reads: one named Repository#method per tool that only decides whether a row's customer is
        // in the caller's scope (and hides what is not). Only that read leaves the derivation; every other read
        // of the tool, its SURFACE comparison and the RULED compare stay on. Stale both ways (scopeCheckRows...).
        scopeChecks = new LinkedHashMap<>();
        scopeCheckReasons = new LinkedHashMap<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                GatedDataToolAiPathPermissionTest.class.getResourceAsStream("/ai/tool/gated-data-scope-checks.tsv"),
                StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] cols = line.split("\t", 3);
                assertThat(cols).as("scope-check row %s", line).hasSize(3);
                assertThat(scopeChecks.computeIfAbsent(cols[0], key -> new TreeSet<>()).add(cols[1]))
                        .as("duplicate scope-check row %s", line).isTrue();
                scopeCheckReasons.put(cols[0] + "\t" + cols[1], cols[2]);
            }
        }
        domains = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                GatedDataToolAiPathPermissionTest.class.getResourceAsStream("/ai/tool/gated-data-domains.tsv"),
                StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] cols = line.split("	", 5);
                boolean ruling = "NO_APP_PAGE".equals(cols[1]);
                List<String> handlers = ruling || cols[3].equals("-") ? List.of() : Arrays.asList(cols[3].split(","));
                domains.add(new Domain(cols[0], cols[1], java.util.regex.Pattern.compile(cols[2]), handlers,
                        cols.length > 4 ? cols[4] : "", null, ruling ? gateSpec(cols[0], cols[3]) : null));
            }
        }
    }

    private static Domain domainOf(String owner) {
        // Nested result types (Service$Result) belong to their service.
        String base = owner.contains("$") ? owner.substring(0, owner.indexOf('$')) : owner;
        for (Domain d : domains) {
            if (d.owners().matcher(base).matches()) return d;
        }
        // No row: an owner the app already reads through other methods keeps those read endpoints' gate
        // (same repository / service = same data); an owner no read endpoint ever touches needs a row.
        List<GatedDataScan.Endpoint> served = scan.readEndpointsOfOwner(owner);
        if (served.isEmpty() && !base.equals(owner)) served = scan.readEndpointsOfOwner(base);
        if (served.isEmpty()) return null;
        boolean allGated = served.stream().allMatch(GatedDataScan.Endpoint::gated);
        return new Domain("derived:" + base, allGated ? "GATE" : "OPEN", null, List.of(), "derived", served, null);
    }

    /** Whether some data the tool reads is served by an App endpoint (directly or through a GATE / OPEN row). */
    private static boolean hasAppSurface(String tool) {
        for (GatedDataScan.DataMethod data : scan.toolCalls.getOrDefault(tool, Set.of())) {
            if (isScopeCheck(tool, data)) continue;
            List<GatedDataScan.Endpoint> served = scan.servedBy.get(data);
            if (served != null && !served.isEmpty()) return true;
            Domain domain = domainOf(data.owner());
            if (domain != null && Set.of("GATE", "OPEN").contains(domain.kind())) return true;
            // A NO_APP_PAGE ruling with a gate is the surface: the tool must admit whom the ruling admits.
            if (domain != null && domain.ruled() != null
                    && !(domain.ruled().codes().isEmpty() && domain.ruled().roles().isEmpty())) return true;
        }
        return false;
    }

    static Set<String> allRoles() {
        return Arrays.stream(FactoryUserRole.values()).map(Enum::name).collect(Collectors.toCollection(TreeSet::new));
    }

    /** {@code CODES:a,b} / {@code ROLES:a,b} / {@code -} (open) → the ruled gate. */
    static Requirement gateSpec(String label, String spec) {
        String s = spec.trim();
        if (s.equals("-")) return new Requirement(label, Set.of(), Set.of());
        if (s.startsWith("CODES:")) return new Requirement(label, new TreeSet<>(Arrays.asList(s.substring(6).split(","))), Set.of());
        if (s.startsWith("ROLES:")) return new Requirement(label, Set.of(), new TreeSet<>(Arrays.asList(s.substring(6).split(","))));
        throw new IllegalArgumentException(label + ": bad gate spec " + spec);
    }

    private UserRepository users;
    private PermissionService permissions;
    private ToolRbacEnforcer enforcer;

    @BeforeEach
    void setUp() {
        users = mock(UserRepository.class);
        permissions = mock(PermissionService.class);
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        when(users.findById(PRODUCTION_MANAGER)).thenReturn(Optional.of(user(PRODUCTION_MANAGER, "production_manager")));
        when(users.findById(FINANCE_MANAGER)).thenReturn(Optional.of(user(FINANCE_MANAGER, "finance_manager")));
        when(users.findById(SUPER_ADMIN)).thenReturn(Optional.of(user(SUPER_ADMIN, "factory_super_admin")));
        // Mirrors the real matrix for these three: super admin holds everything; finance_manager holds
        // finance:* (not hr:*, not sales:view); production_manager holds production:* only.
        when(permissions.hasAnyPermission(any(), any(String[].class))).thenAnswer(call -> {
            User user = call.getArgument(0);
            Set<String> asked = new HashSet<>();
            Object[] args = call.getArguments();
            for (int i = 1; i < args.length; i++) {
                if (args[i] instanceof String code) asked.add(code);
                if (args[i] instanceof String[] codes) asked.addAll(Arrays.asList(codes));
            }
            if (user.getId() == SUPER_ADMIN) return true;
            Set<String> held = user.getId() == FINANCE_MANAGER
                    ? Set.of("finance:read", "finance:read_write", "sales:read", "analytics:read", "analytics:read_write")
                    : Set.of("production:read", "production:read_write");
            return asked.stream().anyMatch(held::contains);
        });
    }

    // ==================== classification (fail closed) ====================

    @Test
    @DisplayName("🔴 每个工具 (读写都算) 读的每个数据方法都已分类: 受控的挂了与直接接口一致的门, 无接口的按数据域表")
    void everyToolIsClassified() {
        // Readings that must happen, or this gate guards nothing.
        assertThat(scan.uninstantiable).as("tools the scan cannot name are invisible to it").isEmpty();
        // INTENT-FIX-1127 adds material_catalog_search and finished_goods_receipt_status.
        // 2026-12-14 B728: hr_leave_withdraw adds one explicit WRITE/MEDIUM tool with preview.
        assertThat(scan.toolCalls).hasSize(514);
        assertThat(scan.handlers).isGreaterThan(1000);
        for (String known : List.of("balance_sheet_query", "attendance_stats", "purchase_statistics", "order_list")) {
            assertThat(scan.gatedCalls(known)).as("%s must read gated data per the scan", known).isNotEmpty();
        }

        List<String> problems = new ArrayList<>();
        for (String tool : scan.toolCalls.keySet()) {
            ToolExecutor instance = scan.instances.get(tool);
            String problem = classify(tool, instance);
            if (problem != null) problems.add(tool + ": " + problem);
        }
        assertThat(problems).as("unclassified or wrongly gated tools").isEmpty();
    }

    @Test
    @DisplayName("🔴 工具委托的独立辅助类 (ai/tool/** 下) 里的数据调用也算工具读的 (ProcessYieldViews → MaterialBalanceService)")
    void helperClassDataCallsCountAsTheTools() throws Exception {
        // Reading that must happen: the case that showed the gap (PR #1942, BP 问题 28).
        String yield = scan.toolClasses.entrySet().stream()
                .filter(e -> e.getValue().getPackageName().endsWith(".report")
                        && scan.helperCalls.getOrDefault(e.getKey(), Map.of()).containsKey("ProcessYieldViews"))
                .map(Map.Entry::getKey).findFirst().orElse(null);
        assertThat(yield).as("some report tool reaches data through ProcessYieldViews").isNotNull();
        assertThat(scan.toolCalls.get(yield)).anyMatch(d -> d.owner().equals("MaterialBalanceService"));
        StringBuilder listing = new StringBuilder();
        int rows = 0;
        for (Map.Entry<String, Map<String, Set<GatedDataScan.DataMethod>>> t : new TreeMap<>(scan.helperCalls).entrySet()) {
            for (Map.Entry<String, Set<GatedDataScan.DataMethod>> h : t.getValue().entrySet()) {
                for (GatedDataScan.DataMethod d : h.getValue()) {
                    listing.append(t.getKey()).append('\t').append(h.getKey()).append('\t').append(d).append('\n');
                    rows++;
                }
            }
        }
        java.nio.file.Files.writeString(java.nio.file.Path.of("target", "gated-data-helper-calls.tsv"), listing.toString());
        assertThat(rows).as("tool → helper → data rows (listing in target/gated-data-helper-calls.tsv)").isGreaterThan(0);
        assertThat(scan.unresolvedHelperCalls).as("helper calls the scan cannot follow to a body").isEmpty();

        // Positive control: a tool with no gate that reads finance data only through a helper must be refused.
        Map<String, Set<GatedDataScan.DataMethod>> via = new TreeMap<>();
        Set<GatedDataScan.DataMethod> calls = GatedDataScan.callsOfTool(
                com.cretas.aims.gatedcontrol.UngatedHelperDelegatingTool.class, via);
        assertThat(via).containsKey("HelperReadingBalanceSheet");
        GatedDataScan.DataMethod reached = via.get("HelperReadingBalanceSheet").iterator().next();
        assertThat(scan.servedBy.get(reached)).as("%s is served by a read endpoint", reached).isNotEmpty();
        assertThat(scan.servedBy.get(reached)).allMatch(GatedDataScan.Endpoint::gated);
        String control = "helper_control_ungated";
        scan.toolCalls.put(control, calls);
        scan.instances.put(control, new com.cretas.aims.gatedcontrol.UngatedHelperDelegatingTool());
        try {
            assertThat(classify(control, scan.instances.get(control))).as("ungated tool reading gated data via helper")
                    .isNotNull().contains("has no gate");
            // Without the helper scan the same tool looks clean: that is the gap this test closes.
            scan.toolCalls.put(control, new HashSet<>(calls) {{ removeAll(via.get("HelperReadingBalanceSheet")); }});
            assertThat(classify(control, scan.instances.get(control))).isNull();
        } finally {
            scan.toolCalls.remove(control);
            scan.instances.remove(control);
        }
    }

    @Test
    @DisplayName("gated-data-declared.tsv 与工具源码里的声明逐条一致 (描述清册测试读它)")
    void theDeclaredListMatchesTheTools() throws Exception {
        Map<String, String> listed = new TreeMap<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                GatedDataToolAiPathPermissionTest.class.getResourceAsStream("/ai/tool/gated-data-declared.tsv"),
                StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] cols = line.split("	");
                listed.put(cols[0], cols[1] + ":" + cols[2] + (cols.length > 3 ? "|" + cols[3] : ""));
            }
        }
        assertThat(listed).hasSizeGreaterThan(100);
        for (Map.Entry<String, String> entry : listed.entrySet()) {
            ToolExecutor tool = scan.instances.get(entry.getKey());
            assertThat(tool).as(entry.getKey()).isNotNull();
            String actual = !declared(tool).isEmpty() ? "CODES:" + String.join(",", new TreeSet<>(declared(tool)))
                    : roleGated(tool) ? "ROLES:" + (allowedRoles(tool).isEmpty() ? "-" : String.join(",", allowedRoles(tool)))
                    : "BASE:-";
            Set<String> requiredRoles = tool.getRequiredRoles();
            if (requiredRoles != null && !requiredRoles.isEmpty()) {
                actual += "|REQ_ROLES:" + String.join(",", new TreeSet<>(requiredRoles));
            }
            Set<String> also = tool.getAlsoRequiredPermissions();
            if (also != null && !also.isEmpty()) {
                actual += "|ALSO:" + String.join(",", new TreeSet<>(also));
            }
            assertThat(actual).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    @Test
    @DisplayName("数据域表: 每行的接口真实存在且门与类别一致, 每行都在用, 每行都有理由")
    void domainRowsAreRealUsedAndReasoned() {
        assertThat(domains).hasSizeGreaterThan(10);
        Set<String> unservedOwners = new TreeSet<>();
        scan.toolCalls.values().forEach(calls -> calls.stream()
                .filter(d -> scan.servedBy.get(d) == null || scan.servedBy.get(d).isEmpty())
                .forEach(d -> unservedOwners.add(d.owner().contains("$") ? d.owner().substring(0, d.owner().indexOf('$')) : d.owner())));
        List<String> problems = new ArrayList<>();
        for (Domain d : domains) {
            if (d.reason().length() < 10) problems.add(d.name() + ": no reason");
            if (!Set.of("GATE", "OPEN", "INTERNAL", "NO_APP_PAGE").contains(d.kind())) problems.add(d.name() + ": unknown kind " + d.kind());
            boolean needsHandlers = Set.of("GATE", "OPEN").contains(d.kind());
            if (needsHandlers && d.handlers().isEmpty()) problems.add(d.name() + ": " + d.kind() + " needs read handlers");
            if (!needsHandlers && !d.handlers().isEmpty()) problems.add(d.name() + ": " + d.kind() + " takes no handlers");
            for (String h : d.handlers()) {
                GatedDataScan.Endpoint e = scan.readEndpoints.get(h);
                if (e == null) problems.add(d.name() + ": no read handler " + h);
                else if (!reachesSafely(h, o -> d.owners().matcher(o).matches()))
                    problems.add(d.name() + ": " + h + " never reaches the row's owners (a borrowed gate)");
                else if ("GATE".equals(d.kind()) && !e.gated()) problems.add(d.name() + ": " + h + " is open, not a GATE surface");
                else if ("OPEN".equals(d.kind()) && e.gated()) problems.add(d.name() + ": " + h + " is gated, not an OPEN surface");
            }
            if (unservedOwners.stream().noneMatch(o -> d.owners().matcher(o).matches())) {
                problems.add(d.name() + ": matches no owner a tool calls unserved (stale row)");
            }
        }
        assertThat(problems).isEmpty();
    }

    @Test
    void surfaceRegistrationStillChecksDerivedRequirements() {
        String tool = "surface_classification_control";
        ToolExecutor instance = scan.instances.get("customer_active");
        GatedDataScan.DataMethod restrictedRead = new GatedDataScan.DataMethod(
                "CustomerService", "derivedSurfaceControl");
        registrations.put(tool, registrations.get("customer_active"));
        scan.instances.put(tool, instance);
        scan.toolCalls.put(tool, Set.of(restrictedRead));
        scan.servedBy.put(restrictedRead, List.of(new GatedDataScan.Endpoint(
                "Control", "financeOnly", Set.of("finance:read"), Set.of(), false, Set.of())));
        try {
            assertThat(classify(tool, instance)).contains(restrictedRead.toString());
        } finally {
            registrations.remove(tool);
            scan.instances.remove(tool);
            scan.toolCalls.remove(tool);
            scan.servedBy.remove(restrictedRead);
        }
    }

    @Test
    void registeredSurfaceChecksTheSecondPermissionGroup() {
        String handler = "CustomerController#getActiveCustomers";
        GatedDataScan.Endpoint original = scan.readEndpoints.get(handler);
        Set<String> secondGroup = Set.of("analytics:read");
        scan.readEndpoints.put(handler, new GatedDataScan.Endpoint(original.controller(), original.method(),
                original.codes(), original.roles(), original.requireAll(), secondGroup));
        ToolExecutor tool = scan.instances.get("customer_active");
        try {
            assertThat(surfaceMismatch(tool, declared(tool), List.of(handler)))
                    .contains("alsoAny", "analytics:read");
        } finally {
            scan.readEndpoints.put(handler, original);
        }
        ToolExecutor stricterTool = mock(ToolExecutor.class);
        when(stricterTool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(stricterTool.getAlsoRequiredPermissions()).thenReturn(secondGroup);
        assertThat(surfaceMismatch(stricterTool, declared(tool), List.of(handler)))
                .contains("alsoAny", "analytics:read");
    }

    @Test
    @DisplayName("NODE_HANDLER 登记是逐个工具的: 同样无门、无登记的写工具照样判红; 理由缺测试引用 / 工具不做判定也判红")
    void nodeHandlerRegistrationIsPerToolAndChecked() {
        String real = "approval_action_execute";
        // Reading that must happen: the registration exists and holds for the real tool.
        assertThat(registrations.get(real)).as("approval_action_execute is registered NODE_HANDLER")
                .isNotNull().satisfies(r -> assertThat(r[0]).isEqualTo(NODE_HANDLER));
        ToolExecutor instance = scan.instances.get(real);
        assertThat(classify(real, instance)).isNull();

        String control = "approval_action_execute_unregistered_control";
        scan.instances.put(control, instance);
        scan.toolCalls.put(control, scan.toolCalls.get(real));
        try {
            // (1) Same tool, same reads, same missing code, but not registered: still "has no gate".
            assertThat(classify(control, instance)).as("unregistered twin").isNotNull().contains("has no gate");
            String reason = registrations.get(real)[1];
            // (2) Registered, but the reason names no test.
            registrations.put(control, new String[]{NODE_HANDLER, reason.replaceFirst("^TEST:\\S+ ", "")});
            assertThat(classify(control, instance)).contains("must start with TEST:");
            // (3) Registered, but the named test does not exist.
            registrations.put(control, new String[]{NODE_HANDLER,
                    reason.replaceFirst("^TEST:\\S+ ", "TEST:com.cretas.aims.integration.NoSuchTest#nothing ")});
            assertThat(classify(control, instance)).contains("does not exist");
            // (4) Registered, but the reason leaves a check unnamed.
            registrations.put(control, new String[]{NODE_HANDLER, reason.replace("canActAtNode", "节点判定")});
            assertThat(classify(control, instance)).contains("does not name").contains("canActAtNode");
            // (5) Registered on a READ tool that makes none of the checks.
            ToolExecutor readTool = new com.cretas.aims.gatedcontrol.UngatedHelperDelegatingTool();
            scan.instances.put(control, readTool);
            registrations.put(control, new String[]{NODE_HANDLER, reason});
            assertThat(classify(control, readTool)).contains("only for WRITE tools");
            // (6) Registered on a WRITE tool class that makes none of the checks.
            ToolExecutor writeTool = mock(ToolExecutor.class);
            when(writeTool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.WRITE);
            when(writeTool.getRequiredPermissions()).thenReturn(Set.of());
            when(writeTool.requiresPermission()).thenReturn(true);
            when(writeTool.hasPermission(any())).thenReturn(true);
            scan.instances.put(control, writeTool);
            scan.toolClasses.put(control, com.cretas.aims.gatedcontrol.UngatedHelperDelegatingTool.class);
            assertThat(nodeHandlerProblem(control, writeTool, Set.of(), reason)).contains("never calls")
                    .contains("requireFactoryToolActor").contains("canActAtNode");
        } finally {
            registrations.remove(control);
            scan.instances.remove(control);
            scan.toolCalls.remove(control);
            scan.toolClasses.remove(control);
        }
    }

    @Test
    @DisplayName("登记表没有过期条目, 每条都有理由")
    void registrationsAreCurrentAndReasoned() {
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, String[]> entry : registrations.entrySet()) {
            String tool = entry.getKey();
            String kind = entry.getValue()[0];
            assertThat(entry.getValue()[1]).as("reason for %s", tool).hasSizeGreaterThan(20);
            ToolExecutor instance = scan.instances.get(tool);
            if (instance == null) { stale.add(tool + " (no such tool)"); continue; }
            if (!Set.of("RULED", "SURFACE", NODE_HANDLER).contains(kind)) stale.add(tool + " (unknown kind " + kind + ")");
            if (NODE_HANDLER.equals(kind)) {
                Set<String> codes = declared(instance).isEmpty()
                        ? ToolRbacEnforcer.TOOL_PERMISSION_MAP.getOrDefault(tool, Set.of()) : declared(instance);
                String problem = nodeHandlerProblem(tool, instance, codes, entry.getValue()[1]);
                if (problem != null) stale.add(tool + " (" + problem + ")");
                String[] removed = registrations.remove(tool);
                try {
                    if (classify(tool, instance) == null) stale.add(tool + " (classifies without NODE_HANDLER: not needed)");
                } finally {
                    registrations.put(tool, removed);
                }
            }
            if ("RULED".equals(kind) && !entry.getValue()[1].matches("^(CODES|ROLES):\\S+ .*")) {
                stale.add(tool + " (a RULED reason starts with the ruled gate, CODES:... or ROLES:...)");
            }
            if ("SURFACE".equals(kind)) {
                Set<String> owners = new HashSet<>();
                scan.toolCalls.getOrDefault(tool, Set.of()).forEach(dm ->
                        owners.add(dm.owner().contains("$") ? dm.owner().substring(0, dm.owner().indexOf('$')) : dm.owner()));
                for (String handler : surfaceHandlers(entry.getValue()[1])) {
                    if (!scan.readEndpoints.containsKey(handler)) stale.add(tool + " (no read handler " + handler + ")");
                    else if (!reachesSafely(handler, owners::contains))
                        stale.add(tool + " (" + handler + " never reaches the data the tool reads: a borrowed gate)");
                }
                if (requirementsOf(tool, new ArrayList<>()).isEmpty()) stale.add(tool + " (reads no gated data: SURFACE not needed)");
            }
        }
        assertThat(stale).isEmpty();
    }

    @Test
    @DisplayName("范围判定读登记: 每行的工具与读真实存在, 去掉这行就会产生一条要求 (仍有用), 每行都有理由, RULED 工具不登记")
    void scopeCheckRowsAreCurrentAndReasoned() {
        // Reading that must happen: the table is loaded and non-empty, or this check guards nothing.
        assertThat(scopeCheckReasons).isNotEmpty();
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, String> row : scopeCheckReasons.entrySet()) {
            String[] key = row.getKey().split("\t", 2);
            String tool = key[0];
            String read = key[1];
            if (row.getValue().length() <= 20) stale.add(row.getKey() + " (reason too short)");
            if (!scan.instances.containsKey(tool)) { stale.add(row.getKey() + " (no such tool)"); continue; }
            String[] registration = registrations.get(tool);
            if (registration != null && "RULED".equals(registration[0])) {
                stale.add(row.getKey() + " (RULED already replaces the derivation: row not needed)");
            }
            boolean called = scan.toolCalls.getOrDefault(tool, Set.of()).stream().anyMatch(d -> d.toString().equals(read));
            if (!called) { stale.add(row.getKey() + " (the tool no longer makes this read)"); continue; }
            boolean needed = requirementsOf(tool, new ArrayList<>(), false).stream()
                    .anyMatch(r -> r.data().equals(read) || r.data().startsWith(read + " "));
            if (!needed) stale.add(row.getKey() + " (this read yields no requirement: row not needed)");
        }
        assertThat(stale).isEmpty();
    }

    @Test
    @DisplayName("🔴 内置 Skill 的每个工具 (含 DAG 节点与备选) 都通过同一分类")
    void everyBuiltInSkillToolIsClassified() {
        SkillRegistryImpl registry = defaultSkills();
        List<SkillDefinition> skills = registry.getAllSkills();
        assertThat(skills).hasSizeGreaterThan(10);
        List<String> problems = new ArrayList<>();
        for (SkillDefinition skill : skills) {
            Set<String> tools = new LinkedHashSet<>();
            if (skill.getTools() != null) tools.addAll(skill.getTools());
            if (skill.getExecutionGraph() != null) {
                for (SkillDefinition.ExecutionNode node : skill.getExecutionGraph()) {
                    if (node.getToolName() != null) tools.add(node.getToolName());
                    if (node.getFallbackTool() != null) tools.add(node.getFallbackTool());
                }
            }
            for (String tool : tools) {
                ToolExecutor instance = scan.instances.get(tool);
                if (instance == null) continue;
                String problem = classify(tool, instance);
                if (problem != null) problems.add(skill.getName() + " → " + tool + ": " + problem);
            }
        }
        assertThat(problems).isEmpty();
        for (String skill : List.of("monthly-financial-close", "cost-analysis", "personnel-scheduling")) {
            assertThat(registry.getSkill(skill).orElseThrow().getTools())
                    .as("%s reads gated data: some of its tools must carry a gate", skill)
                    .anySatisfy(tool -> assertThat(hasGate(tool, scan.instances.get(tool))).isTrue());
        }
    }

    /** The gate for a data read, including the additional {@code @RequirePermission(alsoAny)} group. */
    record Requirement(String data, Set<String> codes, Set<String> roles, Set<String> also) {
        Requirement(String data, Set<String> codes, Set<String> roles) {
            this(data, codes, roles, Set.of());
        }
    }

    /** @return null when classified, otherwise what is wrong */
    private static String classify(String tool, ToolExecutor instance) {
        String[] registration = registrations.get(tool);
        Set<String> codes = declared(instance);
        if (codes.isEmpty()) {
            Set<String> mapped = ToolRbacEnforcer.TOOL_PERMISSION_MAP.get(tool);
            if (mapped != null) codes = mapped;
        }
        // Every data method the tool calls is accounted for (strict, 2026-10-29 B2): served only by gated read
        // endpoints → a requirement; served by some open read endpoint → nothing; served by no read endpoint →
        // its owner's row in gated-data-domains.tsv decides (GATE → a requirement; OPEN / INTERNAL → nothing).
        List<String> unclassified = new ArrayList<>();
        List<Requirement> requirements = requirementsOf(tool, unclassified);
        if (!unclassified.isEmpty()) {
            return "no read endpoint serves " + unclassified + " and no row of gated-data-domains.tsv covers their owners";
        }
        if (registration != null && NODE_HANDLER.equals(registration[0])) {
            // Authorized inside the tool by the approval engine's node-handler decision (not a permission code):
            // only an ungated WRITE tool whose own bytecode makes every listed check may carry it, and the reason
            // names the end-to-end test that proves the refusal. Every data read above must still be classified.
            return nodeHandlerProblem(tool, instance, codes, registration[1]);
        }
        boolean surface = registration != null && "SURFACE".equals(registration[0]);
        if (surface) {
            String mismatch = surfaceMismatch(instance, codes, surfaceHandlers(registration[1]));
            if (mismatch != null) return mismatch;
        }
        // RULED: a ruling names the gate (CODES:... / ROLES:... at the head of the reason); it replaces the derived
        // requirements, and the tool is still compared against it in both directions (no skip).
        boolean ruled = registration != null && "RULED".equals(registration[0]);
        if (ruled) {
            requirements = List.of(gateSpec(tool + " (ruling)", registration[1].split(" ", 2)[0]));
        }
        // Compared as roles under the default permission matrix (PermissionServiceImpl, no factory overrides).
        Set<String> toolRoles = rolesAdmittedByTool(instance, codes);
        Set<String> expected = allRoles();
        List<String> mismatches = new ArrayList<>();
        for (Requirement r : requirements) {
            Set<String> admitted = rolesAdmittedBy(r);
            expected.retainAll(admitted);
            // Not more than the App: the tool may admit no role that some direct surface of its data refuses.
            Set<String> extra = new TreeSet<>(toolRoles);
            extra.removeAll(admitted);
            if (!extra.isEmpty()) {
                mismatches.add((codes.isEmpty() && !roleGated(instance) ? "has no gate and admits " : "admits ") + extra
                        + " but " + r.data() + " is served only to " + admitted
                        + " (codes " + r.codes() + ", roles " + r.roles() + ", alsoAny " + r.also() + ")");
            }
        }
        // Not stricter than the App (READ tools): every role the surfaces of all its data admit, the tool admits too.
        // Write tools carry their own write gate on top, so only the first direction applies to them.
        if ((!ToolAccessModes.isWrite(instance) && hasAppSurface(tool)) || ruled) {
            Set<String> missing = new TreeSet<>(expected);
            missing.removeAll(toolRoles);
            if (!missing.isEmpty()) {
                mismatches.add("refuses " + missing + " although every direct surface of its data admits them"
                        + (requirements.isEmpty() ? " (all its data is served openly)"
                        : " (surfaces: " + requirements.stream().map(r -> r.data() + " [codes " + r.codes()
                                + ", roles " + r.roles() + ", alsoAny " + r.also() + "]")
                                .distinct().sorted().toList() + ")"));
            }
        }
        if (surface) {
            // Keep the registered HTTP comparison and every derived check on. Only exact, still-observed
            // disagreements can be carried while the organizer reviews their scope.
            Set<String> recorded = recordedSurfaceDrift.getOrDefault(tool, Set.of());
            List<String> stale = recorded.stream().filter(entry -> !mismatches.contains(entry)).toList();
            mismatches.removeAll(recorded);
            stale.forEach(entry -> mismatches.add("stale SURFACE drift: " + entry));
        }
        if (!mismatches.isEmpty()) return String.join(" | ", mismatches.stream().sorted().toList());
        return toolRoles.isEmpty() ? "its gate admits nobody" : null;
    }

    /** Roles the tool's own gate admits: declared / mapped codes via the matrix, else its role gate, else everyone. */
    static Set<String> rolesAdmittedByTool(ToolExecutor instance, Set<String> codes) {
        // Mirrors ToolPermissionChain: the legacy role gate applies only when the tool declares no codes,
        // and then RBAC still applies the permission-map codes on top.
        Set<String> roles = Arrays.stream(FactoryUserRole.values()).map(Enum::name).collect(Collectors.toCollection(TreeSet::new));
        if (declared(instance).isEmpty() && roleGated(instance)) {
            Set<String> allowed = new TreeSet<>(allowedRoles(instance));
            allowed.addAll(PLATFORM_ADMIN_ROLES);   // ToolPermissionChain.legacyRoleDenied lets platform admins through
            roles.retainAll(allowed);
        }
        if (!codes.isEmpty()) roles.retainAll(rolesHoldingAny(codes));
        Set<String> also = instance.getAlsoRequiredPermissions();
        if (also != null && !also.isEmpty()) roles.retainAll(rolesHoldingAny(also));
        Set<String> requiredRoles = instance.getRequiredRoles();
        if (requiredRoles != null && !requiredRoles.isEmpty()) {
            roles = new TreeSet<>(roles);
            roles.removeIf(r -> !requiredRoles.contains(r) && !PLATFORM_ADMIN_ROLES.contains(r));
        }
        return roles;
    }

    /** RequireRoleInterceptor lets these through every @RequireRole; ToolRbacEnforcer does the same for getRequiredRoles. */
    static final Set<String> PLATFORM_ADMIN_ROLES = Set.of("super_admin", "platform_admin", "developer", "platform_super_admin");

    static Set<String> rolesAdmittedBy(Requirement r) {
        Set<String> roles = new TreeSet<>(r.roles());
        if (!r.roles().isEmpty()) roles.addAll(PLATFORM_ADMIN_ROLES);
        if (!r.codes().isEmpty()) roles.addAll(rolesHoldingAny(r.codes()));
        if (!r.also().isEmpty()) roles.retainAll(rolesHoldingAny(r.also()));
        return roles;
    }

    private static final Map<Set<String>, Set<String>> MATRIX_CACHE = new HashMap<>();

    static Set<String> rolesHoldingAny(Set<String> codes) {
        return MATRIX_CACHE.computeIfAbsent(new TreeSet<>(codes), key -> {
            PermissionServiceImpl matrix = new PermissionServiceImpl();
            com.cretas.aims.testutil.PermissionRepositoryFixtures.installSuccessfulEmpty(matrix);
            Set<String> roles = new TreeSet<>();
            for (FactoryUserRole role : FactoryUserRole.values()) {
                User u = new User();
                // PermissionServiceImpl caches by user id: one id per role, or the first role's answer is reused.
                u.setId(100_000L + role.ordinal());
                u.setFactoryId(FACTORY);
                u.setRoleCode(role.name());
                u.setIsActive(true);
                if (matrix.hasAnyPermission(u, key.toArray(new String[0]))) roles.add(role.name());
            }
            return roles;
        });
    }

    /** Requirements of everything the tool reads; data that nothing classifies goes to {@code unclassified}. */
    static List<Requirement> requirementsOf(String tool, List<String> unclassified) {
        return requirementsOf(tool, unclassified, true);
    }

    /** @param honourScopeChecks false only for the stale check: what the tool's reads would require without its rows */
    static List<Requirement> requirementsOf(String tool, List<String> unclassified, boolean honourScopeChecks) {
        List<Requirement> requirements = new ArrayList<>();

        boolean write = ToolAccessModes.isWrite(scan.instances.get(tool));
        for (GatedDataScan.DataMethod data : scan.toolCalls.getOrDefault(tool, Set.of())) {
            if (honourScopeChecks && isScopeCheck(tool, data)) continue;
            List<GatedDataScan.Endpoint> endpoints = new ArrayList<>(scan.servedBy.getOrDefault(data, List.of()));
            List<GatedDataScan.Endpoint> writeEndpoints = scan.writeServedBy.getOrDefault(data, List.of());
            if (write && endpoints.isEmpty() && !writeEndpoints.isEmpty()) {
                // A pure write operation (only write endpoints call it): this sweep is about what tools read;
                // who may write is the write-confirmation / frontline-grant layer's question, not this one.
                continue;
            }
            // A write tool may read what a write endpoint reads on its way (look the order up, then record).
            if (write) endpoints.addAll(writeEndpoints);
            if (!endpoints.isEmpty()) {
                if (endpoints.stream().noneMatch(e -> !e.gated())) {
                    if (endpoints.stream().allMatch(e -> e.requireAll() && e.codes().size() > 1)) {
                        unclassified.add(data + " (served only by requireAll endpoints " + endpoints + ")");
                        continue;
                    }
                    requirements.add(requirementOf(data.toString(), endpoints));
                }
                continue;
            }
            Domain domain = domainOf(data.owner());
            if (domain == null) {
                unclassified.add(data.toString());
            } else if ("GATE".equals(domain.kind())) {
                requirements.add(requirementOf(data + " (domain " + domain.name() + ")", domain.endpoints()));
            } else if (domain.ruled() != null && !(domain.ruled().codes().isEmpty() && domain.ruled().roles().isEmpty())) {
                requirements.add(new Requirement(data + " (ruling " + domain.name() + ")",
                        domain.ruled().codes(), domain.ruled().roles()));
            }
        }
        return requirements;
    }

    private static Requirement requirementOf(String data, List<GatedDataScan.Endpoint> endpoints) {
        Set<String> codes = new TreeSet<>();
        Set<String> roles = new TreeSet<>();
        Set<String> also = new TreeSet<>();
        boolean everyEndpointHasAlso = !endpoints.isEmpty();
        for (GatedDataScan.Endpoint e : endpoints) {
            // A requireAll endpoint admits only holders of all its codes: no single code of it admits anyone.
            if (!(e.requireAll() && e.codes().size() > 1)) codes.addAll(e.codes());
            roles.addAll(e.roles());
            also.addAll(e.alsoAny());
            everyEndpointHasAlso &= !e.alsoAny().isEmpty();
        }
        // 只有每个接口都带「且」一组时, 这份数据才对所有入口都要它 (有一个入口不要, 就以最松的那个为准)
        return new Requirement(data, codes, roles, everyEndpointHasAlso ? also : Set.of());
    }

    private static boolean reachesSafely(String handler, java.util.function.Predicate<String> owner) {
        try {
            return scan.reaches(handler, owner);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** SURFACE reason column: {@code Controller#method[,Controller#method] — why}. */
    private static List<String> surfaceHandlers(String reason) {
        String head = reason.split(" ", 2)[0];
        return Arrays.asList(head.split(","));
    }

    /**
     * READ tool: its gate must equal the surface endpoints' codes, roles and second permission group.
     * WRITE tool: it may admit no role the surface refuses (it carries its own write gate on top).
     */
    private static String surfaceMismatch(ToolExecutor instance, Set<String> codes, List<String> handlers) {
        List<GatedDataScan.Endpoint> endpoints = new ArrayList<>();
        for (String handler : handlers) {
            GatedDataScan.Endpoint endpoint = scan.readEndpoints.get(handler);
            if (endpoint == null) return "no read handler " + handler;
            endpoints.add(endpoint);
        }
        Requirement surface = requirementOf(String.join(",", handlers), endpoints);
        if (ToolAccessModes.isWrite(instance)) {
            if (endpoints.stream().anyMatch(e -> !e.gated())) return null;
            Set<String> admitted = rolesAdmittedBy(surface);
            Set<String> extra = new TreeSet<>(rolesAdmittedByTool(instance, codes));
            extra.removeAll(admitted);
            return extra.isEmpty() ? null : "admits " + extra + " but " + handlers + " admit only " + admitted;
        }
        for (GatedDataScan.Endpoint endpoint : endpoints) {
            if (endpoint.requireAll() && endpoint.codes().size() > 1) {
                return endpoint + " is requireAll: an any-of gate cannot mirror it";
            }
        }
        Set<String> toolRoles = roleGated(instance) ? allowedRoles(instance) : Set.of();
        if (!codes.equals(surface.codes())) {
            return "declares codes " + new TreeSet<>(codes) + " but " + handlers + " admit " + surface.codes();
        }
        if (!toolRoles.equals(surface.roles())) {
            return "role gate " + new TreeSet<>(toolRoles) + " but " + handlers + " admit roles " + surface.roles();
        }
        Set<String> secondGroup = instance.getAlsoRequiredPermissions();
        Set<String> toolAlso = secondGroup == null ? Set.of() : new TreeSet<>(secondGroup);
        if (!toolAlso.equals(surface.also())) {
            return "declares second permission group " + toolAlso
                    + " but " + handlers + " use alsoAny " + surface.also();
        }
        return null;
    }

    private static Set<String> intersect(Set<String> a, Set<String> b) {
        Set<String> r = new TreeSet<>(a);
        r.retainAll(b);
        return r;
    }

    /**
     * APPROVAL-INTENT-PERM-1203: a WRITE tool with no permission code whose authorization is the approval engine's
     * "current node handler" decision made inside the tool, on preview and execute alike. The registration is per
     * tool; its reason must start with {@code TEST:<class>#<method>} (an existing test proving the refusal through
     * the real entry) and name each check; the tool's own bytecode must make every one of them.
     */
    static final String NODE_HANDLER = "NODE_HANDLER";

    /** Calls the tool class itself must make (owner internal name, method name). */
    static final List<String[]> NODE_HANDLER_CALLS = List.of(
            new String[]{"com/cretas/aims/security/ActorIdentityGuard", "requireFactoryToolActor"},
            new String[]{"com/cretas/aims/repository/UserRepository", "findByIdAndFactoryId"},
            new String[]{"com/cretas/aims/service/workflow/WorkflowEngineService", "canTransition"},
            new String[]{"com/cretas/aims/service/workflow/WorkflowEngineService", "canActAtNode"});

    /** Words the reason must contain (one per check above, B273c = the active re-read). */
    static final List<String> NODE_HANDLER_REASON_TERMS =
            List.of("ActorIdentityGuard.requireFactoryToolActor", "B273c", "canTransition", "canActAtNode");

    /** @return null when the NODE_HANDLER registration holds, otherwise what is wrong */
    static String nodeHandlerProblem(String tool, ToolExecutor instance, Set<String> codes, String reason) {
        if (instance == null) return "NODE_HANDLER: no such tool";
        if (!ToolAccessModes.isWrite(instance)) return "NODE_HANDLER is only for WRITE tools";
        if (!codes.isEmpty() || roleGated(instance)) return "NODE_HANDLER tool has its own gate " + codes + ": not needed";
        java.util.regex.Matcher ref = java.util.regex.Pattern.compile("^TEST:([\\w.$]+)#(\\w+) .+").matcher(reason);
        if (!ref.matches()) return "NODE_HANDLER reason must start with TEST:<test class>#<test method>";
        try {
            Class<?> test = Class.forName(ref.group(1), false, GatedDataToolAiPathPermissionTest.class.getClassLoader());
            boolean found = Arrays.stream(test.getDeclaredMethods()).anyMatch(m -> m.getName().equals(ref.group(2))
                    && m.isAnnotationPresent(Test.class));
            if (!found) return "NODE_HANDLER test method " + ref.group(1) + "#" + ref.group(2) + " is not a @Test";
        } catch (ClassNotFoundException e) {
            return "NODE_HANDLER test class " + ref.group(1) + " does not exist";
        }
        List<String> unnamed = NODE_HANDLER_REASON_TERMS.stream().filter(t -> !reason.contains(t)).toList();
        if (!unnamed.isEmpty()) return "NODE_HANDLER reason does not name " + unnamed;
        Class<?> type = scan.toolClasses.getOrDefault(tool, instance.getClass());
        Set<String> made = callsMadeBy(type);
        List<String> missing = NODE_HANDLER_CALLS.stream().map(c -> c[0] + "#" + c[1]).filter(c -> !made.contains(c)).toList();
        if (!missing.isEmpty()) return "NODE_HANDLER tool " + type.getSimpleName() + " never calls " + missing;
        return null;
    }

    /** owner#name of every method call in the class's own bytecode (no helpers: the checks belong to the tool). */
    static Set<String> callsMadeBy(Class<?> type) {
        Set<String> calls = new TreeSet<>();
        String resource = "/" + type.getName().replace('.', '/') + ".class";
        try (java.io.InputStream in = type.getResourceAsStream(resource)) {
            if (in == null) return calls;
            new org.springframework.asm.ClassReader(in).accept(new org.springframework.asm.ClassVisitor(
                    org.springframework.asm.Opcodes.ASM9) {
                @Override
                public org.springframework.asm.MethodVisitor visitMethod(int access, String name, String desc,
                                                                         String sig, String[] ex) {
                    return new org.springframework.asm.MethodVisitor(org.springframework.asm.Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int op, String owner, String mname, String mdesc, boolean itf) {
                            calls.add(owner + "#" + mname);
                        }
                    };
                }
            }, 0);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot read " + resource, e);
        }
        return calls;
    }

    static Set<String> declared(ToolExecutor tool) {
        Set<String> codes = tool == null ? null : tool.getRequiredPermissions();
        return codes == null ? Set.of() : codes;
    }

    static boolean roleGated(ToolExecutor tool) {
        return tool.requiresPermission() && declared(tool).isEmpty() && !tool.hasPermission("unknown_role");
    }

    private static Set<String> allowedRoles(ToolExecutor tool) {
        return Arrays.stream(FactoryUserRole.values()).map(Enum::name).filter(tool::hasPermission)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static boolean hasGate(String tool, ToolExecutor instance) {
        if (instance == null) return false;
        Set<String> mapped = ToolRbacEnforcer.TOOL_PERMISSION_MAP.get(tool);
        return !declared(instance).isEmpty() || (mapped != null && !mapped.isEmpty()) || roleGated(instance);
    }

    // ==================== AI path and Skill path ====================

    @Test
    @DisplayName("生产经理经 AI 查资产负债表 / 考勤 / 成本趋势等 → 拒绝; 财务经理查资产负债表 → 放行")
    void productionManagerIsDeniedOnTheAiPathForGatedData() {
        com.cretas.aims.service.intent.FrontlineAiWriteGrantService frontline =
                mock(com.cretas.aims.service.intent.FrontlineAiWriteGrantService.class);
        when(frontline.denyReason(any(), any(), any(), any())).thenReturn(Optional.empty());
        ToolPermissionChain chain = new ToolPermissionChain(enforcer, frontline);
        for (String tool : List.of("balance_sheet_query", "income_statement_query", "attendance_stats",
                "report_cost_trend_analysis", "purchase_statistics", "order_list", "wage_policy_query")) {
            ToolExecutor real = scan.instances.get(tool);
            assertThat(chain.denyReason(real, FACTORY, "production_manager", null,
                    ctx(PRODUCTION_MANAGER, "production_manager"))).as("production_manager on %s", tool).isPresent();
        }
        assertThat(chain.denyReason(scan.instances.get("balance_sheet_query"), FACTORY, "finance_manager", null,
                ctx(FINANCE_MANAGER, "finance_manager"))).isEmpty();
        // Control: a tool whose data is served ungated stays open.
        assertThat(chain.denyReason(scan.instances.get("attendance_today"), FACTORY, "production_manager", null,
                ctx(PRODUCTION_MANAGER, "production_manager"))).isEmpty();
    }

    @Test
    @DisplayName("Skill 里只要有一个工具读不了, 整个 Skill 拒绝且一个工具都不执行 (月度复盘 / 成本分析 / 人员排班)")
    void aSkillWithAnyToolTheCallerMayNotUseIsRefusedWhole() throws Exception {
        SkillRegistryImpl registry = defaultSkills();
        for (String skillName : List.of("monthly-financial-close", "cost-analysis", "personnel-scheduling")) {
            SkillDefinition skill = registry.getSkill(skillName).orElseThrow();
            List<String> executed = new ArrayList<>();
            SkillExecutorImpl executor = executorFor(skill, executed);
            SkillResult refused = executor.execute(skill, context(PRODUCTION_MANAGER, "production_manager"));
            assertThat(refused.isPermissionDenied()).as("%s for production_manager", skillName).isTrue();
            assertThat(executed).as("%s ran tools", skillName).isEmpty();
        }
        // finance_manager lacks hr / sales:view (wage, funnel, commission): month-end close is refused whole too.
        SkillDefinition close = registry.getSkill("monthly-financial-close").orElseThrow();
        List<String> executed = new ArrayList<>();
        assertThat(executorFor(close, executed).execute(close, context(FINANCE_MANAGER, "finance_manager"))
                .isPermissionDenied()).isTrue();
        assertThat(executed).isEmpty();
        // Positive control: the super admin runs it.
        SkillResult allowed = executorFor(close, executed).execute(close, context(SUPER_ADMIN, "factory_super_admin"));
        assertThat(allowed.isPermissionDenied()).isFalse();
        assertThat(executed).isNotEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "indicator_alert", "indicator_comparison", "indicator_query", "production_demand_query",
        "haccp_checkpoint_review", "haccp_status_query", "wage_policy_query", "shipment_pending_today"
    })
    void actualSkillAdmissionKeepsEachReviewedToolWithinItsGrantedReadSurface(String tool) throws Exception {
        long operator = 9504L;
        when(users.findById(operator)).thenReturn(Optional.of(user(operator, "operator")));
        long deniedId = tool.startsWith("haccp_") || tool.startsWith("wage_") ? FINANCE_MANAGER : operator;
        String deniedRole = deniedId == FINANCE_MANAGER ? "finance_manager" : "operator";
        long allowedId = tool.startsWith("haccp_") ? PRODUCTION_MANAGER
                : tool.equals("production_demand_query") || tool.equals("shipment_pending_today") ? FINANCE_MANAGER : SUPER_ADMIN;
        String allowedRole = allowedId == PRODUCTION_MANAGER ? "production_manager"
                : allowedId == FINANCE_MANAGER ? "finance_manager" : "factory_super_admin";
        SkillDefinition skill = SkillDefinition.builder().name("surface-fixture-" + tool).displayName(tool)
                .enabled(true).tools(List.of(tool)).build();
        List<String> executed = new ArrayList<>();
        SkillExecutorImpl executor = executorFor(skill, executed);

        assertThat(executor.execute(skill, context(deniedId, deniedRole)).isPermissionDenied()).isTrue();
        assertThat(executed).isEmpty();
        assertThat(executor.execute(skill, context(allowedId, allowedRole)).isPermissionDenied()).isFalse();
        assertThat(executed).containsExactly(tool);
    }

    @Test
    @DisplayName("Skill 入口把无权限拒绝映射成 403")
    void theRegisteredSkillEntryAnswers403OnAPermissionRefusal() {
        com.cretas.aims.service.skill.contract.SavedSkillService service =
                mock(com.cretas.aims.service.skill.contract.SavedSkillService.class);
        SkillResult refused = SkillResult.error("monthly-financial-close", "你没有运行所需的权限", List.of(), 1L);
        refused.setPermissionDenied(true);
        when(service.runRegistered(any(), any(), any(), any(), any(), any(), any())).thenReturn(refused);
        com.cretas.aims.controller.SavedSkillController controller =
                new com.cretas.aims.controller.SavedSkillController(service);
        org.springframework.mock.web.MockHttpServletRequest request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(com.cretas.aims.security.AuthenticatedActor.REQUEST_ATTRIBUTE,
                new com.cretas.aims.security.AuthenticatedActor(
                        com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, PRODUCTION_MANAGER, FACTORY,
                        "production_manager"));
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            assertThatThrownBy(() -> controller.runRegistered(FACTORY, "monthly-financial-close", null))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(403));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }

    // ==================== helpers ====================

    private SkillExecutorImpl executorFor(SkillDefinition skill, List<String> executed) {
        ToolRegistry tools = mock(ToolRegistry.class);
        for (String toolName : skill.getTools()) {
            ToolExecutor real = scan.instances.get(toolName);
            when(tools.getExecutor(toolName)).thenReturn(Optional.of(recording(real, toolName, executed)));
            when(tools.hasExecutor(toolName)).thenReturn(true);
        }
        when(tools.isToolEnabledForFactory(any(), any())).thenReturn(true);
        DashScopeClient llm = mock(DashScopeClient.class);
        when(llm.chat(any(), any())).thenReturn("{\"tools_to_execute\":[]}");
        SkillExecutorImpl executor = new SkillExecutorImpl(tools, llm, new ObjectMapper());
        com.cretas.aims.service.intent.FrontlineAiWriteGrantService frontline =
                mock(com.cretas.aims.service.intent.FrontlineAiWriteGrantService.class);
        when(frontline.denyReason(any(), any(), any(), any())).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(executor, "toolPermissionChain", new ToolPermissionChain(enforcer, frontline));
        ReflectionTestUtils.setField(executor, "writeGuardService", mock(WriteGuardService.class));
        // Exercise the Tool permission gate with a real available catalog definition.
        var catalogRegistry = mock(com.cretas.aims.service.skill.SkillRegistry.class);
        when(catalogRegistry.getSkillForFactory(FACTORY, skill.getName())).thenReturn(skill);
        var catalogIntents = mock(com.cretas.aims.service.intent.IntentConfigManagementService.class);
        String catalogCode = com.cretas.aims.ai.catalog.FactoryIntentCatalog.intentCodeForSkill(skill.getName());
        if (catalogCode != null) {
            when(catalogIntents.getIntentByCode(FACTORY, catalogCode)).thenReturn(Optional.of(
                    com.cretas.aims.entity.config.AIIntentConfig.builder().intentCode(catalogCode)
                            .factoryId(FACTORY).isActive(true).build()));
        }
        ReflectionTestUtils.setField(executor, "skillRegistry", catalogRegistry);
        ReflectionTestUtils.setField(executor, "intentConfigManagementService", catalogIntents);
        ReflectionTestUtils.setField(executor, "maxToolsPerSkill", 10);
        return executor;
    }

    /** The real tool's gate (codes / roles), with execution recorded instead of performed. */
    private static ToolExecutor recording(ToolExecutor real, String name, List<String> executed) {
        return new ToolExecutor() {
            @Override public String getToolName() { return name; }
            @Override public String getDescription() { return name; }
            @Override public Map<String, Object> getParametersSchema() { return Map.of(); }
            @Override public AccessMode getAccessMode() { return AccessMode.READ; }
            @Override public Set<String> getRequiredPermissions() { return declared(real); }
            @Override public Set<String> getRequiredRoles() { return real == null ? Set.of() : real.getRequiredRoles(); }
            @Override public Set<String> getAlsoRequiredPermissions() { return real == null ? Set.of() : real.getAlsoRequiredPermissions(); }
            @Override public boolean requiresPermission() { return real != null && real.requiresPermission(); }
            @Override public boolean hasPermission(String role) { return real == null || real.hasPermission(role); }
            @Override public String execute(ToolCall c, Map<String, Object> ctx) {
                executed.add(name);
                return "{\"success\":true}";
            }
        };
    }

    /** The registry as the application builds it: built-in Skills plus SKILL.md files, no database Skills. */
    public static SkillRegistryImpl defaultSkills() {
        SmartBiSkillRepository skillRepository = mock(SmartBiSkillRepository.class);
        when(skillRepository.findByEnabledTrueOrderByPriorityAsc()).thenReturn(List.of());
        SkillRegistryImpl registry = new SkillRegistryImpl(skillRepository, new ObjectMapper());
        ReflectionTestUtils.setField(registry, "skillsDirectory", "classpath:skills/");
        ReflectionTestUtils.setField(registry, "loadDefaults", true);
        ReflectionTestUtils.setField(registry, "defaultMinMatchScore", 0.1);
        ReflectionTestUtils.setField(registry, "factorySkillConfigRepository",
                mock(com.cretas.aims.repository.config.FactorySkillConfigRepository.class));
        registry.init();
        return registry;
    }

    private static SkillContext context(long userId, String role) {
        return SkillContext.builder().factoryId(FACTORY).userId(String.valueOf(userId)).userRole(role)
                .sessionId("s-" + userId).userQuery("本月经营怎么样").extractedParams(new HashMap<>()).build();
    }

    private static Map<String, Object> ctx(long userId, String role) {
        Map<String, Object> c = new HashMap<>();
        c.put("factoryId", FACTORY);
        c.put("userId", userId);
        c.put("userRole", role);
        return c;
    }

    private static User user(long id, String role) {
        User u = new User();
        u.setId(id);
        u.setFactoryId(FACTORY);
        u.setRoleCode(role);
        return u;
    }
}
