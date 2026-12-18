package com.cretas.aims.ai.tool.gateway.readperm;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionRegistry.ToolReadPermission;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.finance.StatementAmountAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * 读工具权限闸 (AI-LLM-TOOLS-P01 ②), 挂在统一工具入口上 ({@link ToolInvocationEntry.ReadPermissionHook})。
 *
 * <ul>
 *   <li>工具级: 未声明 → would-deny (UNDECLARED); 声明了权限码而账号一个都没有 → would-deny (MISSING_PERMISSION)。</li>
 *   <li>字段级: 返回 JSON 中的敏感字段 ({@link SensitiveField}), 账号按页面同一判定看不到 → would-strip。</li>
 *   <li>模式 {@link ReadPermModeResolver}: OFF 不判; SHADOW 只记日志 {@code AI_READ_PERM_SHADOW} 与
 *       {@link ReadPermShadowLedger}, 返回原样; ENFORCE 拒绝 / 剔除。</li>
 * </ul>
 * 执行人认不出 (缺 userId / 用户不存在 / 跨厂) → 记 UNKNOWN_ACTOR (shadow) 或拒绝 (enforce), 不当成「可见」。
 */
@Slf4j
@Component
public class ToolReadPermissionGate implements ToolInvocationEntry.ReadPermissionHook {

    public enum Decision { WOULD_DENY, WOULD_STRIP }

    public enum DenyReason { UNDECLARED, MISSING_PERMISSION, UNKNOWN_ACTOR }

    private final ReadPermModeResolver modes;
    private final WriteGuardService writeGuard;
    private final UserRepository users;
    private final PermissionService permissions;
    private final PriceVisibility priceVisibility;
    private final StatementAmountAccess statementAmounts;
    private final ObjectMapper objectMapper;

    public ToolReadPermissionGate(ReadPermModeResolver modes, WriteGuardService writeGuard, UserRepository users,
                                  PermissionService permissions, PriceVisibility priceVisibility,
                                  StatementAmountAccess statementAmounts, ObjectMapper objectMapper) {
        this.modes = modes;
        this.writeGuard = writeGuard;
        this.users = users;
        this.permissions = permissions;
        this.priceVisibility = priceVisibility;
        this.statementAmounts = statementAmounts;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    void install() {
        ToolInvocationEntry.installReadPermissionHook(this);
    }

    /**
     * 上下文关闭时卸下 JVM 静态挂点 (B668): 只在挂点仍是自己时卸, 不清掉别的上下文装上的。
     * 不卸的话, 关掉的上下文 (测试缓存淘汰 / @DirtiesContext) 留下的闸会让同 JVM 后面的调用拿到已关闭的依赖。
     */
    @PreDestroy
    void uninstall() {
        ToolInvocationEntry.uninstallReadPermissionHook(this);
    }

    private record Actor(String factoryId, Long userId, String role, User user) {
    }

    /** Permission preview must not count as a tool invocation in the shadow ledger. */
    public boolean refusesRead(ToolExecutor tool, Map<String, Object> context) {
        if (isWrite(tool)) return false;
        Actor actor = actor(context);
        return modes.mode(actor.factoryId()) == ReadPermModeResolver.Mode.ENFORCE
                && denyReason(tool, actor).isPresent();
    }

    @Override
    public boolean failClosed(Map<String, Object> context) {
        try {
            Object factoryId = context == null ? null : context.get("factoryId");
            return modes.mode(factoryId == null ? null : factoryId.toString()) == ReadPermModeResolver.Mode.ENFORCE;
        } catch (RuntimeException | StackOverflowError ex) {
            log.error("AI_READ_PERM_MODE_ERROR exception={} cause={}", ex.getClass().getName(),
                    ex.getCause() == null ? "-" : ex.getCause().getClass().getName());
            return false;
        }
    }

    @Override
    public Optional<String> beforeRead(ToolInvocationEntry.Site site, ToolExecutor tool, Map<String, Object> context) {
        if (isWrite(tool)) {
            return Optional.empty();
        }
        Actor actor = actor(context);
        ReadPermModeResolver.Mode mode = modes.mode(actor.factoryId());
        if (mode == ReadPermModeResolver.Mode.OFF) {
            return Optional.empty();
        }
        ReadPermShadowLedger.evaluated();
        Optional<DenyReason> deny = denyReason(tool, actor);
        if (deny.isEmpty()) {
            return Optional.empty();
        }
        ReadPermShadowLedger.record(new ReadPermShadowLedger.Event(site, tool.getToolName(), actor.factoryId(),
                actor.role(), mode, Decision.WOULD_DENY, deny.get().name(), 0, List.of()));
        log.warn("AI_READ_PERM_SHADOW mode={} site={} tool={} factory={} role={} decision=WOULD_DENY reason={}",
                mode, site, tool.getToolName(), actor.factoryId(), actor.role(), deny.get());
        return mode == ReadPermModeResolver.Mode.ENFORCE
                ? Optional.of("没有读取「" + tool.getToolName() + "」数据的权限，未执行任何操作。") : Optional.empty();
    }

    @Override
    public String afterRead(ToolInvocationEntry.Site site, ToolExecutor tool, Map<String, Object> context, String result) {
        if (result == null || isWrite(tool)) {
            return result;
        }
        Actor actor = actor(context);
        ReadPermModeResolver.Mode mode = modes.mode(actor.factoryId());
        if (mode == ReadPermModeResolver.Mode.OFF) {
            return result;
        }
        String name = tool.getToolName();
        var declaration = ToolReadPermissionRegistry.resolve(tool);
        Set<SensitiveField> declared = ToolReadPermissionRegistry.scanFields(name, declaration);
        boolean purchase = ToolReadPermissionRegistry.PURCHASE_DOMAIN.contains(name);
        boolean purchaseOrder = Set.of("purchase_order_list", "purchase_order_detail").contains(name);
        boolean statement = Set.of("income_statement_query", "balance_sheet_query", "cashflow_statement_query")
                .contains(name);
        Map<SensitiveField, Boolean> visible = new EnumMap<>(SensitiveField.class);
        Predicate<SensitiveField> hidden = field -> !visible.computeIfAbsent(field, f -> {
            if (actor.user() == null) return false;
            // These two order projections have always used purchase visibility in both directions.
            if (purchaseOrder && f == SensitiveField.AMOUNT) return canView(SensitiveField.UNIT_PRICE, actor);
            if (statement) return statementAmounts.canView(actor.factoryId(), actor.user().getId());
            if ("report_shipped_gross_profit".equals(name) && (f == SensitiveField.AMOUNT || f == SensitiveField.COST))
                return priceVisibility.canView(actor.user(), PriceSensitive.FINANCE);
            return canView(f, actor);
        });
        JsonNode root;
        try {
            root = objectMapper.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(result);
        } catch (java.io.IOException notJson) {
            root = null;
        }
        // Work on a private tree even in shadow. A restricted leaf may follow its summary or export link.
        Stripped stripped = new Stripped();
        boolean anyHidden = declared.stream().anyMatch(hidden);
        // Match the actual DTO array, never a dotted key supplied by a tool.
        JsonNode batchRows = root == null ? null : switch (name) {
            case "material_batch_query" -> root.at("/data/content");
            case "material_batch_wip_query" -> root.at("/data/batches");
            default -> null;
        };
        var policy = new ScanPolicy(declared, purchase, ToolReadPermissionRegistry.salesDomain(name),
                name, declaration.isPresent() && declaration.get().fields().isEmpty(), hidden, anyHidden, batchRows);
        collect(root, "$", "", policy, stripped, false);
        if (anyHidden) {
            if (root == null || !root.isContainerNode()) {
                String text = root == null ? result : root.asText();
                if (!stripText(text)) return result;
                stripped.add("$[OPAQUE]");
                root = objectMapper.createObjectNode();
            } else {
                stripOpaque(root, "$", policy, hasVisibleMoney(root, policy), stripped);
            }
        }
        // Decide after both passes, so removed parents and opaque strings cannot hide safe quantities.
        if (anyHidden && hasVisibleMoney(root, policy)) stripQuantities(root, "$", "", policy, stripped);
        if (stripped.isEmpty()) {
            return result;
        }
        ReadPermShadowLedger.record(new ReadPermShadowLedger.Event(site, tool.getToolName(), actor.factoryId(),
                actor.role(), mode, Decision.WOULD_STRIP, null, stripped.count, stripped.paths));
        log.warn("AI_READ_PERM_SHADOW mode={} site={} tool={} factory={} role={} decision=WOULD_STRIP count={} counts={}",
                mode, site, tool.getToolName(), actor.factoryId(), actor.role(), stripped.count, stripped.counts);
        if (mode != ReadPermModeResolver.Mode.ENFORCE) {
            return result;
        }
        try {
            return objectMapper.writeValueAsString(root);
        } catch (Exception serialization) {
            throw new IllegalStateException("读权限剔除后无法生成结果", serialization);
        }
    }

    /** 工具级判定 (不看模式)。探测与 beforeRead 共用。 */
    Optional<DenyReason> denyReason(ToolExecutor tool, Actor actor) {
        Optional<ToolReadPermission> declaration = ToolReadPermissionRegistry.resolve(tool);
        if (declaration.isEmpty()) {
            return Optional.of(DenyReason.UNDECLARED);
        }
        if (actor.user() == null) {
            return Optional.of(DenyReason.UNKNOWN_ACTOR);
        }
        if (ToolReadPermissionRegistry.ROLE_TOOLS.contains(tool.getToolName())
                && (!tool.requiresPermission() || !tool.hasPermission(actor.user().getRoleCode()))) {
            return Optional.of(DenyReason.MISSING_PERMISSION);
        }
        Set<String> required = declaration.get().toolPermissions();
        if (!required.isEmpty() && !hasAny(actor.user(), required)) {
            return Optional.of(DenyReason.MISSING_PERMISSION);
        }
        return Optional.empty();
    }

    public Optional<DenyReason> denyReason(ToolExecutor tool, Map<String, Object> context) {
        return denyReason(tool, actor(context));
    }

    /** 字段类对这个账号是否可见 —— 与页面同一判定。认不出执行人 → 不可见。 */
    boolean canView(SensitiveField field, Actor actor) {
        User user = actor.user();
        if (user == null) {
            return false;
        }
        return switch (field) {
            // AI 读工具是财务报表类出口, 不是往来单位主数据余额页: 不走 counterparty 授权 (sec-xt 收窄后的签名)
            case RECEIVABLE -> priceVisibility.canViewFinanceArApAmounts(user);
            case UNIT_PRICE -> priceVisibility.canViewPurchasePrices(user);
            case COST -> priceVisibility.canView(user, PriceSensitive.PURCHASE_OR_FINANCE);
            case SALES -> priceVisibility.canView(user, PriceSensitive.SALES);
            case AMOUNT -> statementAmounts.canView(actor.factoryId(), user.getId());
        };
    }

    public boolean canView(SensitiveField field, Map<String, Object> context) {
        return canView(field, actor(context));
    }

    // PurchaseOrder and PurchaseOrderItem also mark these non-amount keys @PriceSensitive(PURCHASE).
    private static final Set<String> PURCHASE_KEYS = Set.of("pricesource", "purchasepricesourcemode",
            "referenceprice", "referencepricelistid", "referencepricelistname", "pricedeviationpct", "taxrate");

    static final List<String> COUNT_KEYS = List.of(
            "totalCount", "totalPages", "totalElements", "totalRecords", "totalItems",
            "totalRows", "totalLines", "totalTasks", "totalBatches", "totalEmployees",
            "totalWorkers", "totalDevices", "totalEquipment", "totalProducts", "totalSuppliers",
            "totalShipments", "totalInspections", "totalAlerts", "totalIssues", "totalChecked",
            "totalSteps", "totalProcedures", "totalReports", "totalRules", "totalConfigs");

    static final List<String> QUANTITY_KEYS = List.of(
            "quantity", "outputQuantity", "totalOutput", "totalQuantity", "totalWeight", "totalVolume",
            "totalNetWeight", "totalGrossWeight", "totalActualQuantity", "totalPlannedQuantity",
            "totalGoodQuantity", "totalDefectQuantity");

    private record ScanPolicy(Set<SensitiveField> declared, boolean purchase, boolean sales,
                              String tool, boolean noMoneyDeclared,
                              Predicate<SensitiveField> hidden, boolean anyHidden, JsonNode batchRows) {
        Optional<SensitiveField> classify(String key, Predicate<SensitiveField> applies) {
            return SensitiveField.classify(key, purchase, sales, applies);
        }
    }

    // Classification only. Never reduce scanFields: a monetary sibling still vetoes these numbers.
    static final Set<String> MEASURES = Set.of("actualQuantity", "plannedQuantity", "weight", "netWeight",
            "grossWeight", "count", "sampleSize");
    static final Set<String> RATIOS = Set.of("passRate", "averagePassRate", "inspectionPassRatePct",
            "yield", "yieldRate", "yieldPercent", "yieldRatio", "defectRate", "completionPercent", "passRatio");
    static final Set<String> DAILY = Set.of("dailyOutput", "dailyQuantity", "dailyWeight");
    private static final Set<String> INSPECTION_COUNTS = Set.of("totalSampleSize", "totalPassCount", "totalFailCount");
    private static final Pattern IDENTIFIER = Pattern.compile("(?:id|[a-z][a-zA-Z0-9]*Id)");

    private static boolean inspectionCount(ScanPolicy policy, String key, JsonNode value) {
        return policy.tool.equals("quality_stats_query") && INSPECTION_COUNTS.contains(key) && value.isIntegralNumber();
    }

    private static boolean measure(ScanPolicy policy, String parent, String key, JsonNode value) {
        if (!value.isNumber()) return false;
        if ((policy.noMoneyDeclared || policy.tool.equals("report_production"))
                && DAILY.contains(parent) && DATE.matcher(key).matches()) return true;
        if ((policy.noMoneyDeclared || policy.tool.equals("quality_stats_query")) && RATIOS.contains(key)) return true;
        return policy.noMoneyDeclared && (MEASURES.contains(key)
                || value.isIntegralNumber() && (key.equals("currentPage") || IDENTIFIER.matcher(key).matches()));
    }

    private static boolean hasVisibleMoney(JsonNode node, ScanPolicy policy) {
        if (node instanceof ObjectNode object) {
            var fields = object.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                if (value.isNull() || QUANTITY_KEYS.contains(key) || inspectionCount(policy, key, value)
                        || value.isIntegralNumber() && COUNT_KEYS.contains(key)) continue;
                if (policy.classify(key, f -> true).isPresent()
                        || hasVisibleMoney(value, policy)) return true;
            }
        } else if (node instanceof ArrayNode array) {
            for (JsonNode item : array) if (hasVisibleMoney(item, policy)) return true;
        }
        return false;
    }

    private static void stripQuantities(JsonNode node, String path, String parent, ScanPolicy policy, Stripped stripped) {
        if (node instanceof ObjectNode object) {
            var fields = object.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String child = path + "." + entry.getKey();
                if (QUANTITY_KEYS.contains(entry.getKey()) || inspectionCount(policy, entry.getKey(), entry.getValue())
                        || measure(policy, parent, entry.getKey(), entry.getValue())) {
                    fields.remove();
                    stripped.add(child + "[QUANTITY]");
                } else {
                    stripQuantities(entry.getValue(), child, entry.getKey(), policy, stripped);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) stripQuantities(array.get(i), path + "[" + i + "]", "", policy, stripped);
        }
    }

    private static final class Stripped {
        private int count;
        private final List<String> paths = new ArrayList<>(10);

        private final Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        void add(String path) {
            counts.merge(path.substring(path.lastIndexOf('[') + 1, path.length() - 1), 1, Integer::sum);
            count++;
            if (paths.size() < 10) paths.add(path);
        }

        boolean isEmpty() {
            return count == 0;
        }
    }

    private static final Set<String> LEAVE_HOURS = Set.of("earnedHours", "usedHours", "balanceHours");

    private static final Set<String> BATCH_AMOUNTS = Set.of("unitPrice", "totalPrice", "totalValue");

    private void collect(JsonNode node, String path, String parent, ScanPolicy policy, Stripped stripped,
                         boolean batchRow) {
        if (node instanceof ObjectNode object) {
            var fields = object.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String key = entry.getKey();
                String child = path + "." + key;
                JsonNode value = entry.getValue();
                if (value.isNull() || value.isIntegralNumber() && COUNT_KEYS.contains(key)
                        || inspectionCount(policy, key, value)) continue;
                // MaterialBatchDTO uses PURCHASE_OR_FINANCE (COST) for all three amounts.
                if (batchRow && BATCH_AMOUNTS.contains(key)) {
                    if (!value.isNumber() || policy.hidden.test(SensitiveField.COST)) {
                        stripped.add(child + "[COST]");
                        entry.setValue(com.fasterxml.jackson.databind.node.NullNode.getInstance());
                    }
                    continue;
                }
                if (QUANTITY_KEYS.contains(key)) {
                    if (!value.isNumber()) {
                        fields.remove();
                        stripped.add(child + "[QUANTITY]");
                    }
                    continue;
                }
                // A restricted overlapping class wins even if another class is visible.
                SensitiveField field = policy.classify(key, f ->
                        (f.global() || policy.declared.contains(f) || COUNT_KEYS.contains(key)) && policy.hidden.test(f)).orElse(null);
                if (policy.purchase && PURCHASE_KEYS.contains(normalize(key)) && policy.hidden.test(SensitiveField.UNIT_PRICE)) {
                    field = SensitiveField.UNIT_PRICE;
                }
                if (field != null) {
                    stripped.add(child + "[" + field + "]");
                    fields.remove();
                } else {
                    if (policy.anyHidden && value.isNumber() && !(policy.tool.equals("leave_balance_query") && LEAVE_HOURS.contains(key))
                            && !measure(policy, parent, key, value)
                            && policy.classify(key, f -> true).isEmpty()) {
                        fields.remove();
                        stripped.add(child + "[UNKNOWN]");
                    } else {
                        collect(value, child, key, policy, stripped, false);
                    }
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = array.size() - 1; i >= 0; i--) {
                String child = path + "[" + i + "]";
                if (policy.anyHidden && array.get(i).isNumber()) {
                    array.remove(i);
                    stripped.add(child + "[UNKNOWN]");
                } else {
                    collect(array.get(i), child, "", policy, stripped, array == policy.batchRows);
                }
            }
        }
    }

    // Opaque downloads cannot be inspected like inline text. Keep the existing export guard.
    private static final Set<String> EXPORT_KEYS = Set.of("csv", "excel", "pdf", "xlsx", "attachment",
            "attachments", "file", "fileurl", "fileid", "导出", "下载链接");

    private static final Set<String> TEXT_KEYS = Set.of("message", "summary", "text", "formattedtext", "answer",
            "description", "markdown", "html", "content", "reporttext", "resulttext", "narrative", "insights",
            "analysis", "摘要", "汇总说明");

    // Only integer item counts may vary. Quote all literal text, including regex metacharacters.
    static final List<String> NOTICE_TEMPLATES = List.of("共 {n} 项，价格无权限查看");
    private static final List<Pattern> NOTICES = NOTICE_TEMPLATES.stream()
            .map(template -> Pattern.compile(Pattern.quote(template).replace("{n}", "\\E[0-9]+\\Q")))
            .toList();
    private static final Pattern NUMBER = Pattern.compile("[\\p{N}" + com.cretas.aims.util.ChineseNumerals.CHARACTERS + "]");

    private static final Pattern ID = Pattern.compile("[A-Za-z][A-Za-z0-9_-]*");
    private static final Pattern DATE = Pattern.compile(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}(?: [0-9]{2}:[0-9]{2}(?::[0-9]{2})?"
                    + "|T[0-9]{2}:[0-9]{2}(?::[0-9]{2}(?:\\.[0-9]{1,9})?)?(?:Z|[+-][0-9]{2}:[0-9]{2})?)?");

    static final List<String> NAME_KEYS = List.of("customerName", "supplierName", "productName",
            "materialName", "batchName", "factoryName", "workshopName", "productTypeName");
    private static final Pattern PRICE_MARKER = Pattern.compile(
            "(?i)[\\p{Sc}\\p{N}元圆圓块塊价價币幣]|金额|金額|成本|售价|余额|总额|货款|price|amount|cost|money|value|balance");
    private static final Pattern LETTERS = Pattern.compile("[A-Za-z]+");

    private static boolean safeName(String key, String text) {
        if (!NAME_KEYS.contains(key) || PRICE_MARKER.matcher(text).find()) return false;
        var words = LETTERS.matcher(text);
        while (words.find()) {
            if (CurrencyPrefixes.CODES.contains(words.group().toUpperCase(java.util.Locale.ROOT))) return false;
        }
        return true;
    }

    private static boolean token(String value) {
        return ID.matcher(value).matches() && !CurrencyPrefixes.matches(value) || DATE.matcher(value).matches();
    }

    private static boolean stripText(String text) {
        return NUMBER.matcher(text).find() && NOTICES.stream().noneMatch(p -> p.matcher(text).matches());
    }

    private static String normalize(String key) {
        return key.replace("_", "").replace("-", "").toLowerCase(java.util.Locale.ROOT);
    }

    private static final Pattern LEAVE_NOTE = Pattern.compile(
            "(?:[0-9]{4}年(?:1[0-2]|0?[1-9])月 )?(?:年假|事假|病假|调休)?(?:剩余|已用|请假)[0-9]+(?:\\.5)?(?:小时|天)");
    private static final Pattern PERCENT = Pattern.compile("(?:100(?:\\.0+)?|[0-9]{1,2}(?:\\.[0-9]+)?)%");
    private static final Pattern INSPECTIONS = Pattern.compile("今日完成[0-9]+次检验");
    private static final Pattern SUMMARY = Pattern.compile("共完成 [0-9]+ 次检验，合格率" + PERCENT.pattern());

    private static boolean reviewedText(ScanPolicy policy, boolean money, JsonNode node,
                                        String path, String key, String text) {
        if (!money && policy.tool.equals("leave_balance_query") && Set.of("message", "note", "remark").contains(key))
            return LEAVE_NOTE.matcher(text).matches();
        if (!money && policy.tool.equals("quality_stats_query")) {
            if (key.equals("averagePassRate")) return PERCENT.matcher(text).matches();
            if (key.equals("message")) return INSPECTIONS.matcher(text).matches();
            if (key.equals("summary")) return SUMMARY.matcher(text).matches();
        }
        // Only exact echoes of already visible structured values. No free-form financial prose.
        if (!path.equals("$") || !key.equals("message")) return false;
        if (policy.tool.equals("order_list") && !policy.hidden.test(SensitiveField.SALES)
                && node.path("orders").isArray() && node.path("total").isIntegralNumber()
                && node.path("total").asText().equals(Integer.toString(node.path("orders").size())))
            return text.equals("查询到 " + node.path("total").asText() + " 个销售订单");
        if (policy.tool.equals("report_finance") && !policy.hidden.test(SensitiveField.AMOUNT)
                && !policy.hidden.test(SensitiveField.COST) && !policy.hidden.test(SensitiveField.RECEIVABLE)) {
            JsonNode revenue = node.path("data").path("totalRevenue");
            return revenue.isIntegralNumber() && text.equals("本月收入" + revenue.asText() + "元");
        }
        return false;
    }

    private void stripOpaque(JsonNode node, String path, ScanPolicy policy, boolean money, Stripped stripped) {
        if (node instanceof ObjectNode object) {
            var fields = object.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String child = path + "." + entry.getKey();
                String key = normalize(entry.getKey());
                JsonNode value = entry.getValue();
                if (key.startsWith("export") || key.startsWith("download") || key.endsWith("exporturl")
                        || key.endsWith("downloadurl") || EXPORT_KEYS.contains(key)
                        || TEXT_KEYS.contains(key) && !value.isTextual() && !value.isArray()
                        || value.isTextual() && stripText(value.textValue())
                        && !safeName(entry.getKey(), value.textValue())
                        && !reviewedText(policy, money, node, path, entry.getKey(), value.textValue())
                        && (TEXT_KEYS.contains(key) || NAME_KEYS.contains(entry.getKey()) || !token(value.textValue()))) {
                    fields.remove();
                    stripped.add(child + "[OPAQUE]");
                } else {
                    stripOpaque(value, child, policy, money, stripped);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = array.size() - 1; i >= 0; i--) {
                if (array.get(i).isTextual() && stripText(array.get(i).textValue())) {
                    array.remove(i);
                    stripped.add(path + "[" + i + "][OPAQUE]");
                } else {
                    stripOpaque(array.get(i), path + "[" + i + "]", policy, money, stripped);
                }
            }
        }
    }

    private boolean hasAny(User user, Set<String> codes) {
        try {
            return permissions.hasAnyPermission(user, codes.toArray(new String[0]));
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private boolean isWrite(ToolExecutor tool) {
        return writeGuard != null && writeGuard.isWriteTool(tool);
    }

    private Actor actor(Map<String, Object> context) {
        String factoryId = context == null || context.get("factoryId") == null ? null : context.get("factoryId").toString();
        String role = context == null || context.get("userRole") == null ? null : context.get("userRole").toString();
        Long userId = null;
        Object raw = context == null ? null : context.get("userId");
        if (raw instanceof Number number) {
            userId = number.longValue();
        } else if (raw != null) {
            try {
                userId = Long.parseLong(raw.toString().trim());
            } catch (NumberFormatException ignored) {
                userId = null;
            }
        }
        // Platform ids occupy a separate namespace. No read tool has been approved for that namespace yet.
        AuthenticatedActor subject = context != null && context.get(ToolRbacGuard.SUBJECT_KEY) instanceof AuthenticatedActor a
                ? a : AuthenticatedActor.fromCurrentExecution().orElse(null);
        if (subject != null && (subject.isPlatformAdmin() || !subject.id().equals(userId)
                || !java.util.Objects.equals(subject.factoryId(), factoryId))) {
            return new Actor(factoryId, userId, role, null);
        }
        User user = null;
        if (userId != null && factoryId != null && users != null) {
            try {
                user = users.findById(userId)
                        .filter(u -> Boolean.TRUE.equals(u.getIsActive()))
                        .filter(u -> factoryId.equals(u.getFactoryId()))
                        .orElse(null);
            } catch (RuntimeException failure) {
                user = null;
            }
        }
        return new Actor(factoryId, userId, role, user);
    }

    /** 探测/测试用: 只读查看工具级声明。 */
    public static Set<String> declaredFieldClasses(ToolExecutor tool) {
        Set<String> out = new LinkedHashSet<>();
        ToolReadPermissionRegistry.resolve(tool).ifPresent(d -> d.fields().forEach(f -> out.add(f.name())));
        return Collections.unmodifiableSet(out);
    }
}
