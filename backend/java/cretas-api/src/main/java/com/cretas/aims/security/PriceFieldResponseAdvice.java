package com.cretas.aims.security;

import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.listsummary.ListSummaryResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Strips fields annotated with {@link PriceSensitive} from response bodies
 * for users lacking the {@code procurement:price:view} permission.
 *
 * <h2>Behavior</h2>
 * <ul>
 *   <li>Runs <b>after</b> the controller returns, <b>before</b> Jackson serialization.</li>
 *   <li>Recursively walks the response body (including {@link ApiResponse#getData()},
 *       {@link PageResponse#getContent()}, nested entities, lists, maps).</li>
 *   <li>Reflectively sets each {@code @PriceSensitive} field to {@code null}.</li>
 *   <li>If the current request has no authenticated user (e.g. health checks,
 *       login endpoints), the response is passed through unchanged — fail-safe
 *       behavior delegates to existing {@link com.cretas.aims.config.JwtAuthInterceptor}
 *       which already blocks unauthenticated traffic at the auth layer.</li>
 *   <li>Users with the permission (factory_super_admin, finance_manager,
 *       procurement_manager) see all price fields. Roles without the permission
 *       (warehouse_manager, warehouse_worker, quality_inspector, operator, etc.)
 *       see {@code null} in those fields.</li>
 * </ul>
 *
 * <h2>Field cache</h2>
 * <p>Reflective field lookup is cached per class to keep overhead negligible
 * (a single {@link Class#getDeclaredFields()} walk per type per JVM, then
 * O(1) hash lookups). Per-request CPU cost is dominated by traversal of the
 * payload graph, not reflection.
 *
 * <h2>Cycle protection</h2>
 * <p>An {@link IdentityHashMap}-backed visited set prevents stack-overflow on
 * entities with bidirectional JPA associations (e.g. PurchaseOrder ↔ items).
 *
 * <p>RBAC isolation source-of-truth: PR #415 Option B (2026-05-12).
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-05-12
 */
@ControllerAdvice
// 工艺保密裁剪 (ProcessSecretResponseAdvice, LOWEST_PRECEDENCE) 必须在价格隐藏之后把响应转成 JSON 树
@org.springframework.core.annotation.Order(org.springframework.core.Ordered.LOWEST_PRECEDENCE - 100)
public class PriceFieldResponseAdvice implements ResponseBodyAdvice<Object> {

    private static final Logger log = LoggerFactory.getLogger(PriceFieldResponseAdvice.class);

    /** Default permission gate for price field visibility (@PriceSensitive fields, delivery-note unit prices). */
    public static final String PRICE_VIEW_PERMISSION = "procurement:price:view";
    // These legacy raw read tools expose the default price fields to an admitted platform actor.
    private static final Set<String> PLATFORM_RAW_PRICE_TOOLS = Set.of(
            "processing_batch_detail",
            "supplier_list", "supplier_active", "supplier_by_category", "supplier_search", "supplier_ranking",
            "shipment_query", "shipment_by_customer");

    /**
     * Permission gate for SmartBI finance-upload column masking (Rule 2b).
     *
     * <p>Finance P&amp;L columns (金额/租金/工资/利润/营收 etc. in SmartBI Excel uploads)
     * are masked unless the caller holds {@code finance:read_write}.
     * Using {@code read_write} (not {@code read}) is intentional:
     * <ul>
     *   <li>sales_manager has {@code finance:read} (NOT read_write) → canViewFinance=FALSE
     *       → finance P&amp;L columns (金额/工资/租金/利润/营收) <strong>MASKED</strong>. ✓</li>
     *   <li>finance_manager has {@code finance:read_write} → canViewFinance=TRUE → visible. ✓</li>
     *   <li>restaurant_owner has {@code finance:read_write} (hardcoded matrix fallback) →
     *       canViewFinance=TRUE → visible. ✓  Owner must see finance P&amp;L.</li>
     *   <li>factory_super_admin short-circuits all permission checks → sees everything. ✓</li>
     * </ul>
     *
     * <p>Bug fix (#615 A corrected): the original gate used {@code finance:read}, which
     * incorrectly allowed sales_manager (who has finance=r) to see finance P&amp;L upload
     * data. Raising the gate to {@code finance:read_write} closes this gap while keeping
     * finance_manager and restaurant_owner unaffected (both have finance=rw).
     *
     * <p>PR #547 QA live-verify fix: sales_manager was seeing finance upload data
     * because the old gate was a single {@code canViewPrices} flag that covered both
     * procurement prices and finance P&amp;L. This constant decouples them.
     */
    public static final String FINANCE_READ_PERMISSION = "finance:read_write";

    /**
     * B150 选 A: 上传原始行 ({@code GET /smart-bi/uploads/{id}/data}) 的金额列由控制器按 insight-price-view
     * (与 Python can_view_insight_prices 同一判定) 处理。控制器判定可见时写入本请求属性, Rule 2b 不再用
     * finance:read_write 另判一次; 判定不可见时控制器自己置空并标 maskedColumns, 本 advice 仍照常再剥一遍。
     */
    public static final String UPLOAD_AMOUNTS_VISIBLE_ATTRIBUTE = "cretas.smartbi.uploadAmountsVisible";

    /** Per-class cache: Class → list of @PriceSensitive fields. Made accessible. */
    private static final Map<Class<?>, List<Field>> PRICE_FIELD_CACHE = new ConcurrentHashMap<>();

    /** Classes known to contain zero @PriceSensitive fields (terminate traversal early). */
    private static final Set<Class<?>> CLEAN_CLASSES = ConcurrentHashMap.newKeySet();

    /** Package prefix of project-owned classes — only descend into these to avoid jdk/lib introspection. */
    private static final String PROJECT_PACKAGE = "com.cretas.aims";

    // ───────── Nested-Map key-pattern stripping (P0 PR #470 root-cause fix, 2026-05-12) ─────────
    //
    // SmartBI analysis endpoints return Map<String, Object> payloads (rankings,
    // charts, heatmap, aiInsights, kpiCards, …) where price-bearing values live
    // under semantic key names rather than annotated entity fields. The reflective
    // walk above only nulls @PriceSensitive fields — Map entries have no
    // annotations, so they slipped through. PR #470 (chat1 R3 finance-l4-deep audit)
    // documents 8+ leaking endpoints.
    //
    // This pass complements (does not replace) the field-stripping above:
    //   1. While walking a Map<String, Object>, we track the ancestor key path.
    //   2. If the current key is a known "price value key" AND the path contains
    //      a recognized "price container" segment, replace the value with null.
    //   3. The key 'formattedValue' is treated as price data anywhere (never
    //      occurs as a non-monetary identifier in our codebase) — without this
    //      bypass, sibling fields like {value: null, formattedValue: "23M"} keep
    //      leaking after value-stripping.
    //   4. For aiInsights[].message-like text, amount-shaped substrings
    //      (e.g. "23,075,969.60", "¥2,440,637.80", "1.2万") are replaced with
    //      "[REDACTED]" so embedded numbers don't slip through prose.
    //   5. Under "dynamic-key" containers (trendComparison.data[]) where the
    //      Map key IS the department / region name, numeric values are nulled.
    //
    // Precision guard: outside a price-container path we do NOT touch keys like
    // 'value' or 'amount' — they're too ambiguous (could be a count, enum, etc.).

    /** Keys whose value is price data when nested under a price-container path. */
    private static final Set<String> PRICE_VALUE_KEYS = Set.of(
            "value",
            "target",
            "currentSales",
            "previousSales",
            "currentRevenue",
            "previousRevenue",
            "completionRate",
            "grossMargin",
            "netMargin",
            "grossProfit",
            "netProfit",
            "amount",
            "revenue",
            "profit",
            "sales",
            "totalAmount",
            "totalValue",
            "growth",
            "growthRate"
    );

    /**
     * Keys that always carry price data, regardless of ancestor path. The
     * 'formattedValue' name is a Cretas SmartBI convention for the
     * display-formatted twin of a numeric metric, so it is never a non-monetary
     * field.
     */
    private static final Set<String> ALWAYS_PRICE_KEYS = Set.of(
            "formattedValue"
    );

    /**
     * Path segments that indicate the current sub-graph contains price-bearing
     * values. Match is case-insensitive and supports the {@code *Ranking}
     * suffix family (salespersonRanking, customerRanking, productRanking,
     * supplierRanking, regionRanking, …) plus singular {@code ranking}.
     *
     */
    private static final Pattern PRICE_CONTAINER_PATH_REGEX = Pattern.compile(
            "(?i)^(" +
                    "rankings?" +
                    "|.*Ranking" +
                    "|charts?" +
                    "|heatmap" +
                    "|opportunityScores" +
                    "|targetCompletion" +
                    "|trendComparison" +
                    "|trendChart" +
                    "|trendData" +
                    "|kpiCards?" +
                    "|metrics" +
                    "|aiInsights" +
                    "|insights" +
                    "|roi|ROI" +
                    "|performance" +
                    "|categoryDistribution" +
                    "|productCategoryDistribution" +
                    "|agingBuckets?" +
                    "|inventoryValuation" +
                    ")$"
    );

    /**
     * BUG-01-RBAC (2026-06-09): Finance column name pattern for SmartBI
     * upload raw data rows ({@code GET /smart-bi/uploads/{id}/data} and
     * {@code /fields}).
     *
     * <p>When a Map entry key matches this pattern AND the value is a numeric
     * scalar, the value is redacted to null. This prevents finance data sheets
     * (containing labor cost 3200, rent 8500, etc.) from being read by
     * {@code sales_manager} who has {@code analytics:read} but not
     * {@code finance:read_write}.
     *
     * <p>The pattern matches common Chinese finance column header names used in
     * SmartBI Excel uploads. Non-finance columns (quantity, product name, date,
     * store ID, etc.) are preserved so POS/restaurant data stays readable by the
     * analytics module.
     *
     * <p>Applies: any ancestor path segment == "uploadData" (see
     * PRICE_CONTAINER_PATH_REGEX above) OR the key itself matches here AND
     * the value is numeric (leaf scalar).
     */
    private static final Pattern FINANCE_COLUMN_KEY_REGEX = Pattern.compile(
            "(?i).*(" +
                    "金额|amount|价格|单价|售价|成本|利润|收入|营收|营业" +
                    "|费用|支出|租金|工资|薪酬|薪资|奖金|补贴|社保" +
                    "|税|增值税|税额|发票|报销|预算|实际额" +
                    "|revenue|profit|cost|expense|salary|wage|bonus|rent|tax" +
                    "|price|labor|labour" +
                    ").*"
    );

    /**
     * 名字里带金额词、但本身不是钱的**单位换算系数** (如 PO 明细的 {@code quantityToPriceFactor} ——
     * 数量到计价单位的换算系数, 含 "Price" 却是个无量纲的数)。Rule 2b 只该剥真正的金额, 这些不剥
     * (S6 #1376 复测: 采购主管在对话里看到它为 null, web 与超管为 1)。
     *
     * <p>⛔ 只认换算系数这一种形状, 不认裸的 ratio / 比例 / factor / multiplier:
     * costRatio、foodCostRatio、laborCostRatio、毛利比例 这类成本率 / 利润率正是 Rule 2b 要对非财务角色藏起来的。
     * 全仓扫描 (Java 字段 / 字符串键 / Python 与 SmartBI 键 / SQL 别名) 命中金额词的键里, 本式只放过 quantityToPriceFactor
     * (及其列名 quantity_to_price_factor); 旧的宽式会放过 117 个, 含上面这些。
     */
    private static final Pattern NON_MONEY_KEY_REGEX = Pattern.compile(
            "(?i)^(.*ToPriceFactor|.*_to_price_factor|.*ConversionFactor|.*_conversion_factor|.*换算系数)$"
    );

    /**
     * 这个名字 (键名 / 指标编码 / 指标名称) 看起来是不是金额: 与 Rule 2b 同一张词表 ({@link #FINANCE_COLUMN_KEY_REGEX}),
     * 去掉单位换算系数 ({@link #NON_MONEY_KEY_REGEX})。给不是 Map 键、但同样要按金额判定的地方复用 (例如指标中心按指标定义
     * 判断数值是不是金额), 免得各自维护一张更窄的词表。null ⇒ false。
     */
    public static boolean looksLikeMoneyKey(String name) {
        return name != null
                && FINANCE_COLUMN_KEY_REGEX.matcher(name).matches()
                && !NON_MONEY_KEY_REGEX.matcher(name).matches();
    }

    /** Path segments where dynamic Map keys (e.g. department name) are the column header for numeric price data. */
    private static final Pattern DYNAMIC_KEY_PRICE_CONTAINER_REGEX = Pattern.compile(
            "(?i)^(trendComparison|trendChart|crosstab|pivot)$"
    );

    /** Path segments where text values may embed monetary amounts that need redaction. */
    private static final Pattern AI_INSIGHT_PATH_REGEX = Pattern.compile(
            "(?i)^(aiInsights|insights|llmInsights|narrative|narratives)$"
    );

    /** Keys whose String value should have amount substrings redacted under AI_INSIGHT path. */
    private static final Set<String> AI_INSIGHT_TEXT_KEYS = Set.of(
            "message",
            "description",
            "summary",
            "narrative",
            "explanation",
            "detail",
            "content"
    );

    /** Keys we preserve under dynamic-key containers (timestamps, identifiers, counts). */
    private static final Set<String> DYNAMIC_KEY_PRESERVE_KEYS = Set.of(
            "rank", "count", "date", "name", "id", "label", "key", "type",
            "status", "category", "period", "groupBy", "startDate", "endDate",
            "factoryId", "year", "month", "week", "day", "quarter", "x", "y"
    );

    @Autowired
    private PermissionService permissionService;

    @Autowired
    private UserRepository userRepository;

    @Autowired(required = false)
    private PriceVisibility priceVisibility;

    /** 本次响应里每个 {@code @PriceSensitive} 口径可不可见; 只在 strip 期间设置。 */
    private static final ThreadLocal<java.util.function.Predicate<String>> FIELD_VISIBILITY = new ThreadLocal<>();

    /** 遍历中当前所在的「按口径放行」结果子树的键 (见 walkMapForKeyPatternStripping)。 */
    private static final ThreadLocal<java.util.Set<String>> APPROVED_SCOPE = new ThreadLocal<>();

    /** Include scopes used by nested price-list rows before deciding that no traversal is needed. */
    private static final List<String> KNOWN_SPECS = List.of(
            PRICE_VIEW_PERMISSION, PriceSensitive.PURCHASE, PriceSensitive.PURCHASE_PRICE, PriceSensitive.PURCHASE_OR_FINANCE, PriceSensitive.SALES, PriceSensitive.AR_AP, PriceSensitive.AR_AP_FINANCE);
    private static final List<String> TOOL_PRICE_GRANTS = List.of(
            PRICE_VIEW_PERMISSION, PriceSensitive.PURCHASE, PriceSensitive.PURCHASE_PRICE, PriceSensitive.PURCHASE_OR_FINANCE, PriceSensitive.SALES,
            PriceSensitive.FINANCE, FINANCE_READ_PERMISSION, PriceSensitive.AR_AP, PriceSensitive.AR_AP_FINANCE);
    private static final ThreadLocal<ToolPriceDecision> TOOL_PRICE = new ThreadLocal<>();

    /** A single permission snapshot for tool prose, DTO serialization and result cache identity. */
    public record ToolPriceDecision(AuthenticatedActor actor, Set<String> grants) {
        public ToolPriceDecision {
            grants = Set.copyOf(grants);
        }

        public boolean canView(String spec) {
            if (PriceSensitive.PURCHASE_OR_FINANCE.equals(spec)) return grants.contains(spec);
            return spec != null && java.util.Arrays.stream(spec.split("\\|"))
                    .map(String::trim).anyMatch(grants::contains);
        }

        public List<Object> cacheFingerprint() {
            return actor == null ? List.of() : List.of("tool-price-v2", actor.factoryId(), actor.id(),
                    actor.role(), TOOL_PRICE_GRANTS.stream().filter(grants::contains).toList());
        }

        private MaskDecision maskDecision() {
            return new MaskDecision(this::canView, canView(PRICE_VIEW_PERMISSION),
                    KNOWN_SPECS.stream().filter(spec -> !canView(spec)).toList(),
                    canView(FINANCE_READ_PERMISSION));
        }

        public PriceSensitiveContext.Scope bind() {
            ToolPriceDecision previous = TOOL_PRICE.get();
            PriceSensitiveContext.Scope prices = PriceSensitiveContext.scopedToolVisibility(this::canView);
            TOOL_PRICE.set(this);
            return () -> {
                prices.close();
                if (previous == null) TOOL_PRICE.remove(); else TOOL_PRICE.set(previous);
            };
        }
    }

    /** For a factory principal already admitted by the caller. Platform ids never identify a factory User. */
    public ToolPriceDecision toolPriceDecision(AuthenticatedActor actor) {
        if (actor != null && !actor.isPlatformAdmin() && actor.factoryId() != null && actor.role() != null) {
            try {
                var user = ActorIdentityGuard.resolveFactoryUser(userRepository, actor.id(), actor).orElse(null);
                if (user != null && Boolean.TRUE.equals(user.getIsActive()) && actor.factoryId().equals(user.getFactoryId())
                        && actor.role().equalsIgnoreCase(user.getRoleCode())) {
                    Set<String> grants = new java.util.HashSet<>();
                    for (String spec : TOOL_PRICE_GRANTS) {
                        if (visibility().canView(user, spec)) grants.add(spec);
                    }
                    return new ToolPriceDecision(actor, grants);
                }
            } catch (RuntimeException e) {
                log.warn("Tool price visibility unavailable for userId={}, hiding amounts", actor.id());
            }
        }
        return new ToolPriceDecision(null, Set.of());
    }

    static ToolPriceDecision boundToolPrice(Long userId) {
        ToolPriceDecision decision = TOOL_PRICE.get();
        if (decision != null && (decision.actor() == null || java.util.Objects.equals(decision.actor().id(), userId))) {
            return decision;
        }
        return null;
    }

    private PriceVisibility visibility() {
        // 单测按字段注入 permissionService 构造本类时没有 PriceVisibility bean, 用同一个 permissionService 现建
        return priceVisibility != null ? priceVisibility : new PriceVisibility(permissionService);
    }

    /** 方法上的 {@link PriceScope} 优先于类上的。 */
    private static PriceScope resolveScope(MethodParameter returnType) {
        if (returnType == null) return null;
        java.lang.reflect.Method method = returnType.getMethod();
        if (method != null && method.isAnnotationPresent(PriceScope.class)) {
            return method.getAnnotation(PriceScope.class);
        }
        Class<?> owner = returnType.getContainingClass();
        return owner != null ? org.springframework.core.annotation.AnnotationUtils.findAnnotation(owner, PriceScope.class) : null;
    }

    /** 控制器运行时写进 request 的口径 ({@link PriceScope#REQUEST_ATTRIBUTE}) 优先于注解。 */
    private static String requestAttribute(ServerHttpRequest request, String name) {
        if (request instanceof ServletServerHttpRequest servlet) {
            Object value = servlet.getServletRequest().getAttribute(name);
            return value instanceof String s && !s.isBlank() ? s : null;
        }
        return null;
    }

    /** 遍历中当前子树被 {@link PriceSpecOverride} 覆盖成的默认口径 (栈顶)。 */
    private static final ThreadLocal<Deque<String>> SPEC_OVERRIDES = ThreadLocal.withInitial(ArrayDeque::new);

    private static final Set<String> MATERIAL_LINE_AMOUNTS = Set.of("unitPrice", "unitCost", "cost");
    private static final Set<String> MATERIAL_DERIVED_AMOUNTS = Set.of(
            "materialCost", "totalMaterialCost", "rawMaterialCost", "totalCost", "unitCost",
            "materialCostRatio", "laborCostRatio", "equipmentCostRatio", "otherCostRatio",
            "rawMaterialPercentage", "laborPercentage", "equipmentPercentage");

    private static void maskMaterialPurchaseAmounts(Object body) {
        if (!(body instanceof ApiResponse<?> response)
                || !(response.getData() instanceof Map<?, ?> analysis)) return;

        // 单原料批次的汇总和占比也可能还原采购价。保留独立的人工、设备费用。
        clearBatchAmounts(analysis, MATERIAL_DERIVED_AMOUNTS);
        clearBatchAmounts(analysis.get("costSummary"), MATERIAL_DERIVED_AMOUNTS);
        clearBatchAmounts(analysis.get("costBreakdown"), MATERIAL_DERIVED_AMOUNTS);
        if (analysis.get("materialConsumptions") instanceof List<?> rows) {
            rows.forEach(row -> clearBatchAmounts(row, MATERIAL_LINE_AMOUNTS));
        }
        if (analysis.get("risks") instanceof List<?> risks) {
            // ProcessingServiceImpl 同时把原料占比写进风险文案。保留预警及条数。
            @SuppressWarnings("unchecked")
            List<String> messages = (List<String>) risks;
            messages.replaceAll(message -> message != null && message.startsWith("原材料成本占比过高（")
                    ? "原材料成本占比过高，建议优化采购" : message);
        }
    }

    private static void clearBatchAmounts(Object value, Set<String> keys) {
        if (value instanceof Map<?, ?> map) {
            for (var field : map.entrySet()) {
                if (field.getKey() instanceof String key && keys.contains(key)) field.setValue(null);
            }
        }
    }

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        // Only intercept JSON-serializable responses (skip binary streams, file uploads).
        // Returning true here lets beforeBodyWrite filter by content type / class.
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body,
                                   MethodParameter returnType,
                                   org.springframework.http.MediaType selectedContentType,
                                   Class<? extends HttpMessageConverter<?>> selectedConverterType,
                                   ServerHttpRequest request,
                                   ServerHttpResponse response) {
        if (body == null) {
            return null;
        }

        // Restrict to JSON responses — binary / streaming / form responses pass through
        if (selectedContentType != null
                && !MediaType.APPLICATION_JSON.includes(selectedContentType)
                && !MediaType.parseMediaType("application/*+json").includes(selectedContentType)) {
            return body;
        }

        // Resolve current user from request attributes (set by JwtAuthInterceptor).
        // A missing attribute is a genuine public/login/health request. Once an
        // attribute is present, however, a lookup failure must fail closed instead
        // of treating the authenticated request as public and serializing secrets.
        if (!(request instanceof ServletServerHttpRequest servletRequest)) {
            return body;
        }
        var identity = AuthenticatedActor.current(servletRequest.getServletRequest()).orElse(null);
        if (identity == null && servletRequest.getServletRequest().getAttribute("userId") == null) return body;
        // B646: 平台账号跨厂看应收/应付总览、账龄不再放行 —— 与其它非驾驶舱出口一样按「查不到工厂用户」遮盖。
        User currentUser = resolveCurrentUser(servletRequest.getServletRequest(), identity);
        if (currentUser == null) {
            log.warn("PriceFieldResponseAdvice: authenticated userId could not be resolved; masking sensitive fields");
            if (returnType != null && returnType.hasMethodAnnotation(BatchCostResponse.class)) {
                maskMaterialPurchaseAmounts(body);
            }
            Object bodyToStrip = copyListSummaryPayload(body);
            try {
                // Keep the controller's successful envelope/status intact. A late 401
                // here can make mobile/web clients replay a completed POST. Unknown
                // authenticated identities receive the same fail-closed field mask as
                // a resolved user without either permission.
                stripPriceFields(bodyToStrip, new IdentityHashMap<>(), new ArrayDeque<>(), false, false);
            } catch (Exception e) {
                log.warn("PriceFieldResponseAdvice strip failed for unresolved userId: {}", e.getMessage());
            }
            PriceSensitiveContext.hide();
            return bodyToStrip;
        }

        // ── Dual permission check ────────────────────────────────────────────
        // Two independent gates control what gets stripped:
        //
        //   canViewPrices  (procurement:price:view)
        //       Controls @PriceSensitive annotated entity fields (delivery-note
        //       unit prices, BOM cost, etc.) and SmartBI analysis map keys
        //       (Rules 1, 2, 3, 4 in walkMapForKeyPatternStripping).
        //
        //   canViewFinance  (finance:read_write)
        //       Controls ONLY Rule 2b — SmartBI upload column masking
        //       (FINANCE_COLUMN_KEY_REGEX: 金额/租金/工资/利润/营收 etc.).
        //
        // Fail-CLOSED on PermissionService faults: treat as NOT permitted.
        //
        // Short-circuit table:
        //   canViewPrices=T AND canViewFinance=T  → skip all stripping (return early)
        //   canViewPrices=T AND canViewFinance=F  → skip @PriceSensitive field walk,
        //                                          but still run map walk (Rule 2b fires)
        //   canViewPrices=F AND canViewFinance=*  → run full strip (Rule 2b also fires
        //                                          because !canViewFinance is implied)
        //
        // S5-12: 价格口径不止一个。字段可写 @PriceSensitive(permission = PURCHASE …), 采购价只看
        // 配置的 procurement 读权限; 响应上的 @PriceScope 把本响应的「默认口径」也换成它。
        // 每个口径只问一次 PriceVisibility (唯一判定点), 失败按不可见。
        PriceScope scope = resolveScope(returnType);
        String requestSpec = requestAttribute(request, PriceScope.REQUEST_ATTRIBUTE);
        String defaultSpec = requestSpec != null ? requestSpec
                : scope != null ? scope.value() : PRICE_VIEW_PERMISSION;
        String requestRemap = requestAttribute(request, PriceScope.PURCHASE_REMAP_ATTRIBUTE);
        String purchaseSpec = requestRemap != null ? requestRemap
                : scope != null && !scope.purchase().isBlank() ? scope.purchase() : PriceSensitive.PURCHASE;
        MaskDecision decision = decide(currentUser, defaultSpec, purchaseSpec);
        java.util.function.Predicate<String> visible = decision.visible();
        if (returnType != null && returnType.hasMethodAnnotation(BatchCostResponse.class)
                && (!decision.canViewFinance() || !visible.test(PriceSensitive.PURCHASE))) {
            maskMaterialPurchaseAmounts(body);
        }
        boolean canViewPrices = decision.canViewPrices();
        List<String> hiddenSpecs = decision.hiddenSpecs();
        boolean canViewFinance = decision.canViewFinance()
                || "true".equals(requestAttribute(request, UPLOAD_AMOUNTS_VISIBLE_ATTRIBUTE));

        // Full access — skip all stripping.
        if (hiddenSpecs.isEmpty() && canViewFinance) {
            return body;
        }

        // User lacks at least one permission — strip the relevant fields.
        // 所有价格口径都可见 + canViewFinance=F: only Rule 2b (finance upload columns) fires.
        // 任一价格口径不可见: 按字段口径逐个剥 @PriceSensitive。
        Object bodyToStrip = hiddenSpecs.isEmpty() ? body : copyListSummaryPayload(body);
        FIELD_VISIBILITY.set(visible);
        try {
            stripPriceFields(bodyToStrip, new IdentityHashMap<>(), new ArrayDeque<>(), canViewPrices, canViewFinance);
        } catch (Exception e) {
            // Defensive: never fail the response on a stripping error. Log and
            // pass through the body — admin-role parity preserved (no regression).
            log.warn("PriceFieldResponseAdvice strip failed for userId={}, role={}: {}",
                    currentUser.getId(),
                    currentUser.getRoleEnum() != null ? currentUser.getRoleEnum().name() : "null",
                    e.getMessage());
        } finally {
            FIELD_VISIBILITY.remove();
        }
        // Signal to Jackson only for the specs that were actually hidden.
        // canViewPrices=true + canViewFinance=false is the sales_manager path:
        // finance-upload map keys are masked, but @PriceSensitive invoice/order
        // amounts must remain visible. Hiding only the hidden specs keeps a role that
        // may see purchase prices (config) but not the default list, or the reverse, correct.
        if (!hiddenSpecs.isEmpty()) {
            PriceSensitiveContext.hideOnly(new java.util.HashSet<>(hiddenSpecs));
        }
        return bodyToStrip;
    }

    /** 一个用户对本次响应的价格可见性: 每个口径一次 PriceVisibility (唯一判定点) + 财务读; 失败按不可见。 */
    private record MaskDecision(java.util.function.Predicate<String> visible, boolean canViewPrices,
                                List<String> hiddenSpecs, boolean canViewFinance) {
        boolean seesEverything() {
            return hiddenSpecs.isEmpty() && canViewFinance;
        }
    }

    private MaskDecision decide(User currentUser, String defaultSpec, String purchaseSpec) {
        PriceVisibility pv = visibility();
        Map<String, Boolean> specCache = new java.util.HashMap<>();
        java.util.function.Predicate<String> visible = spec -> specCache.computeIfAbsent(
                spec == null || PRICE_VIEW_PERMISSION.equals(spec) ? defaultSpec
                        : PriceSensitive.PURCHASE.equals(spec) ? purchaseSpec : spec,
                s -> pv.canView(currentUser, s));
        boolean canViewPrices = visible.test(PRICE_VIEW_PERMISSION);
        List<String> hiddenSpecs = KNOWN_SPECS.stream().filter(s -> !visible.test(s)).toList();

        boolean canViewFinance;
        try {
            canViewFinance = PriceVisibility.financeColumnsVisible(permissionService, currentUser);
        } catch (Exception e) {
            log.warn("PriceFieldResponseAdvice: permission check failed for userId={} (finance), defaulting fail-CLOSED (strip): {}",
                    currentUser.getId(), e.getMessage());
            canViewFinance = false;
        }
        return new MaskDecision(visible, canViewPrices, hiddenSpecs, canViewFinance);
    }

    @Autowired(required = false)
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    /**
     * 这个用户能看到的那一份结果数据 —— 与 HTTP 响应层同一个判定 ({@link #decide}) 和同一套剥离规则, 但作用在
     * <b>副本</b>上, 不动原对象。给「把结果写成文字」的地方用 (对话回复的 formattedText、SSE 推送的 result):
     * 文字必须从这一份渲染, 字段里看不到的金额文字里也就不会出现 (ERP-S6-MSG-TEXT-PRICE-LEAK-001)。
     *
     * <p>Map / List 逐层复制; 工程内的类型化对象按 Jackson 序列化成 Map (在该用户的价格口径下, 与线上 JSON 相同),
     * 按口径可见的 @PriceSensitive 属性照 #1376 记下并放行; 原对象上的按口径放行也带到副本。
     * 用户查不到 / userId 为空 ⇒ 全部按不可见剥 (fail closed)。看得到全部的用户原样返回。
     */
    public Object maskedViewFor(Object data, Long userId) {
        if (data == null) {
            return null;
        }
        ToolPriceDecision bound = boundToolPrice(userId);
        if (bound != null) return maskedView(data, bound.maskDecision());
        User user = null;
        if (userId != null) {
            try {
                user = currentFactoryUser(userId);
            } catch (Exception e) {
                log.warn("PriceFieldResponseAdvice.maskedViewFor: user lookup failed for userId={}, masking: {}",
                        userId, e.getMessage());
            }
        }
        MaskDecision decision = user == null ? null
                : decide(user, PRICE_VIEW_PERMISSION, PriceSensitive.PURCHASE);
        return maskedView(data, decision);
    }

    private Object maskedView(Object data, MaskDecision decision) {
        if (decision != null && decision.seesEverything()) {
            return data;
        }
        java.util.Set<String> hidden = decision == null ? new java.util.HashSet<>(KNOWN_SPECS)
                : new java.util.HashSet<>(decision.hiddenSpecs());
        Object copy = copyForView(data, hidden, new IdentityHashMap<>());
        if (decision != null) {
            FIELD_VISIBILITY.set(decision.visible());
        }
        try {
            stripPriceFields(copy, new IdentityHashMap<>(), new ArrayDeque<>(),
                    decision != null && decision.canViewPrices(), decision != null && decision.canViewFinance());
        } finally {
            FIELD_VISIBILITY.remove();
        }
        return copy;
    }

    /**
     * 这个用户是否看得到经营财务数字: 财务读写 (Rule 2b 的口径: 营收 / 成本 / 利润) 且默认价格口径可见 —— 与 HTTP
     * 响应层同一个判定。只能整段给、不能逐字段遮的东西 (例如存档的日报 / 周报全文) 用它决定给不给, 看不到就不给
     * (ERP-S6-LLM-PROMPT-PRICE-LEAK)。用户为空 / 查不到 ⇒ false。
     */
    public boolean seesFinanceFigures(Long userId) {
        if (userId == null) {
            return false;
        }
        try {
            User user = currentFactoryUser(userId);
            if (user == null) {
                return false;
            }
            MaskDecision decision = decide(user, PRICE_VIEW_PERMISSION, PriceSensitive.PURCHASE);
            return decision.canViewFinance() && decision.canViewPrices();
        } catch (Exception e) {
            log.warn("PriceFieldResponseAdvice.seesFinanceFigures failed for userId={}, hiding: {}", userId, e.getMessage());
            return false;
        }
    }

    /**
     * 工具把金额写进回复文字前问这一句: 这个值若以 {@code key} 放在结果 Map 里, 这个用户看得到吗?
     * 与字段同一套键名规则 (Rule 1 / 2 / 2b), 所以文字与字段同进同出。用户为空 / 查不到 ⇒ false。
     */
    public boolean showsKey(Long userId, String key) {
        Map<String, Object> probe = new LinkedHashMap<>();
        probe.put(key, java.math.BigDecimal.ONE);
        Object view = maskedViewFor(probe, userId);
        return view instanceof Map<?, ?> m && m.get(key) != null;
    }

    /**
     * 按价格口径 ({@link PriceSensitive#PURCHASE} 等, 即类型化字段 @PriceSensitive 的口径) 问这个用户看不看得到。
     * 与 REST 类型化响应同一个判定点 ({@link PriceVisibility})。用户为空 / 查不到 / 判定异常 ⇒ false。
     */
    public boolean showsSpec(Long userId, String spec) {
        ToolPriceDecision bound = boundToolPrice(userId);
        if (bound != null) return bound.canView(spec);
        if (userId == null) {
            return false;
        }
        try {
            User user = currentFactoryUser(userId);
            return user != null && visibility().canView(user, spec);
        } catch (Exception e) {
            log.warn("PriceFieldResponseAdvice.showsSpec failed for userId={} spec={}, hiding: {}", userId, spec, e.getMessage());
            return false;
        }
    }

    /** Resolve the trusted actor once and memoize the Web permission check per annotation spec. */
    public java.util.function.Predicate<String> toolPriceVisibility(Long userId) {
        return toolPriceVisibility(userId, null);
    }

    public java.util.function.Predicate<String> toolPriceVisibility(Long userId, String toolName) {
        ToolPriceDecision bound = boundToolPrice(userId);
        if (bound != null) return bound::canView;
        // Preserve the verified raw Skill/Router price fields after admission, using platform identity.
        if (toolName != null && PLATFORM_RAW_PRICE_TOOLS.contains(toolName)
                && !PriceSensitiveContext.hasOuterPriceScope()
                && AuthenticatedActor.fromCurrentExecution()
                        .filter(actor -> actor.hasFactoryBypass() && actor.id().equals(userId)).isPresent()) {
            return PRICE_VIEW_PERMISSION::equals;
        }
        var visibility = org.springframework.util.function.SingletonSupplier.of(() -> loadToolPriceVisibility(userId));
        return permission -> visibility.obtain().test(permission);
    }

    private java.util.function.Predicate<String> loadToolPriceVisibility(Long userId) {
        AuthenticatedActor actor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        // Platform factory-view is masked on Web. Platform and factory user ids can collide.
        if (userId == null || actor == null || actor.isPlatformAdmin() || !userId.equals(actor.id())) {
            return spec -> false;
        }
        try {
            User user = ActorIdentityGuard.resolveFactoryUser(userRepository, userId, actor).orElse(null);
            if (user == null || user.getFactoryId() == null
                    || (actor != null && !user.getFactoryId().equals(actor.factoryId()))) {
                return spec -> false;
            }
            PriceVisibility checker = visibility();
            Map<String, Boolean> decisions = new java.util.HashMap<>();
            return spec -> decisions.computeIfAbsent(spec, permission -> checker.canView(user, permission));
        } catch (Exception e) {
            log.warn("Tool price visibility unavailable for userId={}, hiding amounts", userId);
            return spec -> false;
        }
    }

    private User currentFactoryUser(Long userId) {
        return ActorIdentityGuard.resolveFactoryUser(userRepository, userId,
                AuthenticatedActor.fromCurrentExecution().orElse(null)).orElse(null);
    }

    @SuppressWarnings("unchecked")
    private Object copyForView(Object value, java.util.Set<String> hiddenSpecs, IdentityHashMap<Object, Object> copies) {
        if (value == null || isJdkLeaf(value)) {
            return value;
        }
        Object done = copies.get(value);
        if (done != null) {
            return done;
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new java.util.LinkedHashMap<>();
            copies.put(value, copy);
            map.forEach((k, v) -> copy.put(k, copyForView(v, hiddenSpecs, copies)));
            PriceSensitiveContext.approveKeys(copy, PriceSensitiveContext.approvedKeys(value));
            return copy;
        }
        if (value instanceof Collection<?> collection) {
            List<Object> copy = new java.util.ArrayList<>(collection.size());
            copies.put(value, copy);
            collection.forEach(v -> copy.add(copyForView(v, hiddenSpecs, copies)));
            return copy;
        }
        if (value instanceof com.fasterxml.jackson.databind.JsonNode node) {
            // Skill 组合结果里的子工具结果是 JsonNode: 先转成 Map / List 再按同一规则遮 (不转就原样漏过去)
            com.fasterxml.jackson.databind.ObjectMapper mapper = objectMapper != null ? objectMapper
                    : new com.fasterxml.jackson.databind.ObjectMapper();
            Object copy = copyForView(mapper.convertValue(node, Object.class), hiddenSpecs, copies);
            copies.put(value, copy);
            return copy;
        }
        if (value.getClass().isArray() && !value.getClass().getComponentType().isPrimitive()) {
            List<Object> copy = new java.util.ArrayList<>();
            copies.put(value, copy);
            for (Object v : (Object[]) value) {
                copy.add(copyForView(v, hiddenSpecs, copies));
            }
            return copy;
        }
        if (objectMapper != null && value.getClass().getName().startsWith(PROJECT_PACKAGE)) {
            // 在该用户的口径下序列化 (= 线上 JSON), 并记下按口径可见的 @PriceSensitive 属性 (#1376 同一机制)
            Object converted;
            java.util.Set<String> visibleKeys;
            try (PriceSensitiveContext.Scope ignored = PriceSensitiveContext.scopedSpecs(hiddenSpecs)) {
                PriceSensitiveContext.startRecordingVisible();
                try {
                    converted = objectMapper.convertValue(value, Object.class);
                } finally {
                    visibleKeys = PriceSensitiveContext.stopRecordingVisible();
                }
            }
            Object copy = copyForView(converted, hiddenSpecs, copies);
            PriceSensitiveContext.approveKeys(copy, visibleKeys);
            copies.put(value, copy);
            return copy;
        }
        return value;
    }

    private static boolean isJdkLeaf(Object value) {
        return value instanceof CharSequence || value instanceof Number || value instanceof Boolean
                || value instanceof Character || value instanceof Enum<?>
                || value instanceof java.time.temporal.Temporal || value instanceof java.util.Date
                || value instanceof java.util.UUID;
    }

    /**
     * List-summary responses are frequently reused by the controller/service boundary and
     * contain a generic Object value. Copy only this DTO graph before masking so a denied
     * response cannot poison a later authorized response that reuses the same fixture/object.
     */
    private Object copyListSummaryPayload(Object body) {
        if (body instanceof ApiResponse<?> response
                && response.getData() instanceof ListSummaryResponse summary) {
            ApiResponse<Object> copy = new ApiResponse<>();
            copy.setCode(response.getCode());
            copy.setMessage(response.getMessage());
            copy.setData(copyListSummaryResponse(summary));
            copy.setTimestamp(response.getTimestamp());
            copy.setSuccess(response.getSuccess());
            copy.setActionHint(response.getActionHint());
            copy.setSeverity(response.getSeverity());
            copy.setHintTarget(response.getHintTarget());
            copy.setErrorCode(response.getErrorCode());
            return copy;
        }
        if (body instanceof ListSummaryResponse summary) {
            return copyListSummaryResponse(summary);
        }
        return body;
    }

    private ListSummaryResponse copyListSummaryResponse(ListSummaryResponse source) {
        ListSummaryResponse.Pagination pagination = source.getPagination();
        ListSummaryResponse.Pagination paginationCopy = pagination == null ? null
                : ListSummaryResponse.Pagination.builder()
                        .currentPage(pagination.getCurrentPage())
                        .totalPages(pagination.getTotalPages())
                        .pageSize(pagination.getPageSize())
                        .totalItems(pagination.getTotalItems())
                        .build();
        List<ListSummaryResponse.SummaryStat> stats = source.getStats() == null ? null
                : source.getStats().stream().map(this::copySummaryStat).toList();
        return ListSummaryResponse.builder()
                .entityType(source.getEntityType())
                .stats(stats)
                .pagination(paginationCopy)
                .build();
    }

    private ListSummaryResponse.SummaryStat copySummaryStat(ListSummaryResponse.SummaryStat source) {
        return ListSummaryResponse.SummaryStat.builder()
                .label(source.getLabel())
                .value(source.getValue())
                .format(source.getFormat())
                .unit(source.getUnit())
                .canViewPrice(source.getCanViewPrice())
                .trend(source.getTrend())
                .trendDelta(source.getTrendDelta())
                .localizedLabel(source.getLocalizedLabel())
                .localizedUnit(source.getLocalizedUnit())
                .build();
    }

    /**
     * Recursively visit the response body graph and strip price/finance fields
     * based on the caller's permissions.
     *
     * <p>Two independent permission flags control what gets stripped:
     * <ul>
     *   <li>{@code canViewPrices} — when {@code false}, @PriceSensitive entity
     *       fields are nulled and SmartBI analysis map keys (Rules 1, 2, 3, 4)
     *       are stripped.</li>
     *   <li>{@code canViewFinance} — when {@code false}, Rule 2b fires:
     *       SmartBI upload column map keys matching FINANCE_COLUMN_KEY_REGEX
     *       (金额/租金/工资/利润/营收 etc.) are nulled. This is decoupled from
     *       {@code canViewPrices} so sales_manager (finance=r, NOT rw) sees
     *       procurement prices but NOT finance P&amp;L upload rows (PR #615 fix).
     *       Gate requires {@code finance:read_write} — sales_manager with only
     *       {@code finance:read} does NOT pass this gate.</li>
     * </ul>
     *
     * <p>Callers must ensure this method is only invoked when at least one of
     * the two permissions is absent (the top-level early-return handles the
     * both-granted case).
     *
     * <p>The {@code pathStack} parameter tracks ancestor Map keys / collection
     * descents so the Map-walking branch can apply path-aware key-pattern
     * stripping for SmartBI analysis payloads (PR #470 root-cause fix).
     */
    private void stripPriceFields(Object obj,
                                   IdentityHashMap<Object, Boolean> visited,
                                   Deque<String> pathStack,
                                   boolean canViewPrices,
                                   boolean canViewFinance) {
        if (obj == null) {
            return;
        }
        if (obj instanceof com.cretas.aims.dto.ai.IntentExecuteResponse reply && reply.isToolReadPriceVerified()) {
            // The shared tool reply check sealed the text and data together.
            return;
        }
        if (visited.containsKey(obj)) {
            return;
        }

        if (obj instanceof ListSummaryResponse.SummaryStat stat) {
            if (!canViewPrices && isPriceSummaryStat(stat)) {
                stat.setValue(null);
                stat.setTrendDelta(null);
            }
            return;
        }

        Class<?> clazz = obj.getClass();

        // Collection — recurse into elements (containers may be JDK types but
        // their contents are what we care about).
        if (obj instanceof Collection<?>) {
            for (Object item : (Collection<?>) obj) {
                stripPriceFields(item, visited, pathStack, canViewPrices, canViewFinance);
            }
            return;
        }

        // Map — walk entries with path-aware key-pattern stripping. Each entry's
        // key is pushed onto pathStack so descendants can detect their ancestor
        // context (e.g. "we're inside salespersonRanking"). Falls back to plain
        // value-recursion when the key/path combination doesn't match a
        // price-pattern.
        if (obj instanceof Map<?, ?>) {
            walkMapForKeyPatternStripping((Map<?, ?>) obj, visited, pathStack, canViewPrices, canViewFinance);
            return;
        }

        // Array
        if (clazz.isArray() && !clazz.getComponentType().isPrimitive()) {
            Object[] arr = (Object[]) obj;
            for (Object item : arr) {
                stripPriceFields(item, visited, pathStack, canViewPrices, canViewFinance);
            }
            return;
        }

        // Skip JDK leaf values — they cannot have @PriceSensitive annotations
        if (isJdkType(clazz)) {
            return;
        }

        // Mark visited for project objects (post-container check)
        if (clazz.getName().startsWith(PROJECT_PACKAGE)) {
            visited.put(obj, Boolean.TRUE);
        }

        // Project object — locate & null @PriceSensitive fields, then descend.
        // When canViewPrices=T, the caller already has procurement prices — skip
        // the @PriceSensitive walk (only Rule 2b / finance gate is needed).
        if (!clazz.getName().startsWith(PROJECT_PACKAGE)) {
            return;
        }

        // S5-12: 退货单这类采购 / 销售共用的实体由对象自己说口径; 子树 (行) 跟着它。
        Deque<String> overrides = SPEC_OVERRIDES.get();
        boolean pushed = false;
        if (obj instanceof PriceSpecOverride pso) {
            if (!overrides.isEmpty() && pso.priceSpecOverride() == null) {
                pso.inheritPriceSpec(overrides.peek());
            }
            String own = pso.priceSpecOverride();
            if (own != null) {
                overrides.push(own);
                pushed = true;
            }
        }
        try {
            stripOwnFields(obj, clazz, canViewPrices, overrides.peek());
            descendChildren(obj, clazz, visited, pathStack, canViewPrices, canViewFinance);
        } finally {
            if (pushed) overrides.pop();
        }
    }

    private void stripOwnFields(Object obj, Class<?> clazz, boolean canViewPrices, String overrideSpec) {
        java.util.function.Predicate<String> fieldVisible = FIELD_VISIBILITY.get();
        if (fieldVisible != null || !canViewPrices) {
            // Null each @PriceSensitive field whose own spec is not visible (S5-12: 采购口径看配置,
            // 默认口径看名单 / 响应 @PriceScope)。没有逐口径判定时退回旧的整体开关。
            if (!CLEAN_CLASSES.contains(clazz)) {
                List<Field> priceFields = PRICE_FIELD_CACHE.computeIfAbsent(clazz, this::scanPriceFields);
                for (Field f : priceFields) {
                    String spec = f.getAnnotation(PriceSensitive.class).permission();
                    if (overrideSpec != null && PRICE_VIEW_PERMISSION.equals(spec)) {
                        spec = overrideSpec;
                    }
                    if (fieldVisible != null ? fieldVisible.test(spec) : canViewPrices) {
                        continue;
                    }
                    try {
                        f.set(obj, null);
                    } catch (IllegalAccessException e) {
                        log.debug("Failed to null @PriceSensitive field {}.{}: {}", clazz.getSimpleName(), f.getName(), e.getMessage());
                    }
                }
            }
        }
    }

    /** SummaryStat has no @PriceSensitive field; its explicit flag and currency format are the contract. */
    private boolean isPriceSummaryStat(ListSummaryResponse.SummaryStat stat) {
        return Boolean.TRUE.equals(stat.getCanViewPrice())
                || (stat.getFormat() != null && "currency".equalsIgnoreCase(stat.getFormat().trim()));
    }

    /**
     * Iterate a Map's entries and apply PR #470 key-pattern stripping rules.
     * When a Map is immutable, individual entry mutations are silently skipped
     * (graceful degrade — better to leak than to 500 the entire response).
     *
     * <p>{@code canViewPrices} / {@code canViewFinance} are threaded through
     * to guard individual rules:
     * <ul>
     *   <li>Rules 1, 2, 3, 4 — guarded by {@code !canViewPrices}.</li>
     *   <li>Rule 2b (FINANCE_COLUMN_KEY_REGEX) — guarded by {@code !canViewFinance}.</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    private void walkMapForKeyPatternStripping(Map<?, ?> rawMap,
                                                IdentityHashMap<Object, Boolean> visited,
                                                Deque<String> pathStack,
                                                boolean canViewPrices,
                                                boolean canViewFinance) {
        boolean inPriceContainer = !canViewPrices && pathContainsPriceContainer(pathStack);
        boolean inAIInsight = !canViewPrices && pathContainsAIInsight(pathStack);
        boolean inDynamicContainer = !canViewPrices && pathContainsDynamicPriceContainer(pathStack);

        // 这一份 Map (按身份) 是对话直调工具按 @PriceSensitive 口径序列化出来的结果时, 其中「按口径判定可见」的
        // 价格属性不再按键名剥 —— 与 REST 类型化响应同一个判定 (ERP-S6-PO-PRICE-OVERMASK-001)。只放行记下的那些键,
        // 子树里其余键照常走下面的规则。
        java.util.Set<String> ownApproved = PriceSensitiveContext.approvedKeys(rawMap);
        java.util.Set<String> outerApproved = APPROVED_SCOPE.get();
        if (ownApproved != null) {
            APPROVED_SCOPE.set(ownApproved);
        }
        try {
        // Iterate via entrySet so we can mutate values in-place.
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            String key = entry.getKey() == null ? "" : String.valueOf(entry.getKey());
            Object value = entry.getValue();

            pathStack.push(key);
            try {
                java.util.Set<String> approved = APPROVED_SCOPE.get();
                if (approved != null && approved.contains(key) && isLeafScalar(value)) {
                    continue;
                }
                // Rule 1 — keys that are always price-data regardless of path
                // (formattedValue is Cretas-specific naming, never non-monetary).
                // Guarded by canViewPrices — procurement price holders see these.
                if (!canViewPrices && ALWAYS_PRICE_KEYS.contains(key) && isLeafScalar(value)) {
                    trySetEntryNull((Map.Entry<Object, Object>) entry, "ALWAYS_PRICE_KEY");
                    continue;
                }

                // Rule 2 — known price-value keys inside a price-container path.
                if (inPriceContainer && PRICE_VALUE_KEYS.contains(key) && isLeafScalar(value)) {
                    trySetEntryNull((Map.Entry<Object, Object>) entry, "PRICE_VALUE_KEY in container");
                    continue;
                }

                // Rule 2b — Finance column name keys (PR #547 fix, 2026-06-09).
                // Guarded INDEPENDENTLY by canViewFinance (NOT canViewPrices).
                // This decouples finance P&L upload masking from procurement price visibility:
                //   sales_manager (procurement:price:view=Y, finance:read=N) → finance columns masked
                //   finance_manager (both=Y) → finance columns visible (early-return above)
                //   operator (both=N) → finance columns masked (this branch fires)
                if (!canViewFinance
                        && value instanceof Number
                        && FINANCE_COLUMN_KEY_REGEX.matcher(key).matches()
                        && !NON_MONEY_KEY_REGEX.matcher(key).matches()) {
                    trySetEntryNull((Map.Entry<Object, Object>) entry, "FINANCE_COLUMN_KEY numeric leaf");
                    continue;
                }

                // Rule 3 — AI-insight prose: redact amount-shaped substrings.
                if (inAIInsight && AI_INSIGHT_TEXT_KEYS.contains(key) && value instanceof String) {
                    String redacted = AmountTextMask.redactAmounts((String) value);
                    if (!redacted.equals(value)) {
                        trySetEntryValue((Map.Entry<Object, Object>) entry, redacted, "AI_INSIGHT_REDACT");
                    }
                    continue;
                }

                // Rule 4 — dynamic-key containers (trendComparison.data[].deptName).
                // Null any numeric value whose key isn't an obvious identifier/timestamp.
                if (inDynamicContainer && value instanceof Number
                        && !DYNAMIC_KEY_PRESERVE_KEYS.contains(key)) {
                    trySetEntryNull((Map.Entry<Object, Object>) entry, "DYNAMIC_KEY_NUMERIC");
                    continue;
                }

                // Default — recurse normally with the updated path.
                stripPriceFields(value, visited, pathStack, canViewPrices, canViewFinance);
            } finally {
                pathStack.pop();
            }
        }
        } finally {
            if (ownApproved != null) {
                if (outerApproved == null) APPROVED_SCOPE.remove(); else APPROVED_SCOPE.set(outerApproved);
            }
        }
    }

    /** Returns true when any ancestor key path segment matches a price-container token. */
    private boolean pathContainsPriceContainer(Deque<String> pathStack) {
        for (String seg : pathStack) {
            if (seg != null && PRICE_CONTAINER_PATH_REGEX.matcher(seg).matches()) {
                return true;
            }
        }
        return false;
    }

    /** Returns true when any ancestor segment is an AI-insight container. */
    private boolean pathContainsAIInsight(Deque<String> pathStack) {
        for (String seg : pathStack) {
            if (seg != null && AI_INSIGHT_PATH_REGEX.matcher(seg).matches()) {
                return true;
            }
        }
        return false;
    }

    /** Returns true when any ancestor segment is a dynamic-key price container. */
    private boolean pathContainsDynamicPriceContainer(Deque<String> pathStack) {
        for (String seg : pathStack) {
            if (seg != null && DYNAMIC_KEY_PRICE_CONTAINER_REGEX.matcher(seg).matches()) {
                return true;
            }
        }
        return false;
    }


    /** Set entry value to null; swallow {@link UnsupportedOperationException} for immutable maps. */
    private void trySetEntryNull(Map.Entry<Object, Object> entry, String reason) {
        trySetEntryValue(entry, null, reason);
    }

    /** Set entry value; swallow {@link UnsupportedOperationException} for immutable maps. */
    private void trySetEntryValue(Map.Entry<Object, Object> entry, Object newValue, String reason) {
        try {
            entry.setValue(newValue);
        } catch (UnsupportedOperationException e) {
            log.debug("Cannot redact key '{}' (immutable map, reason={}): {}",
                    entry.getKey(), reason, e.getMessage());
        }
    }

    /** Returns true for values where in-place null replacement is safe — strings, numbers, booleans (not maps/lists/objects). */
    private boolean isLeafScalar(Object v) {
        if (v == null) {
            return true; // already null — setting to null is a no-op, but harmless
        }
        return v instanceof Number || v instanceof CharSequence || v instanceof Boolean;
    }

    /** Walk reference fields of a project class and recurse into each non-null value. */
    private void descendChildren(Object obj, Class<?> clazz,
                                  IdentityHashMap<Object, Boolean> visited,
                                  Deque<String> pathStack,
                                  boolean canViewPrices,
                                  boolean canViewFinance) {
        // Walk all fields (including inherited up to Object). Recurse into project objects + containers.
        Class<?> walk = clazz;
        while (walk != null && walk != Object.class) {
            for (Field f : walk.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                if (java.lang.reflect.Modifier.isTransient(f.getModifiers())) continue;
                com.fasterxml.jackson.annotation.JsonIgnore jsonIgnore =
                        f.getAnnotation(com.fasterxml.jackson.annotation.JsonIgnore.class);
                if (jsonIgnore != null && jsonIgnore.value()) continue;
                Class<?> type = f.getType();
                if (type.isPrimitive()) continue;
                // Skip declared leaf types (String / BigDecimal / dates / etc).
                // Generic Object fields (T data in ApiResponse) are NOT skipped here —
                // the runtime check inside stripPriceFields handles them.
                if (type != Object.class && isLeafValue(type)) continue;
                f.setAccessible(true);
                try {
                    Object child = f.get(obj);
                    if (child != null) {
                        pathStack.push(f.getName());
                        try {
                            stripPriceFields(child, visited, pathStack, canViewPrices, canViewFinance);
                        } finally {
                            pathStack.pop();
                        }
                    }
                } catch (IllegalAccessException e) {
                    log.debug("Failed to access field {}.{}: {}", walk.getSimpleName(), f.getName(), e.getMessage());
                }
            }
            walk = walk.getSuperclass();
        }
    }

    /**
     * Returns {@code true} for types that never contain @PriceSensitive — primitives,
     * String, Number, java.time, UUID, Boolean. Collections, Maps and Object[] are NOT
     * leaf — they're containers we must descend into.
     */
    private boolean isLeafValue(Class<?> type) {
        if (type.isPrimitive()) return true;
        if (Collection.class.isAssignableFrom(type)) return false;
        if (Map.class.isAssignableFrom(type)) return false;
        if (type.isArray()) {
            Class<?> comp = type.getComponentType();
            return comp.isPrimitive() || isLeafValue(comp);
        }
        String name = type.getName();
        // Primitive wrappers, String, Number subtypes, dates, UUIDs etc — leaf.
        if (name.startsWith("java.lang.")) return true;
        if (name.startsWith("java.math.")) return true;
        if (name.startsWith("java.time.")) return true;
        if (name.startsWith("java.util.UUID")) return true;
        if (name.equals("java.util.Date")) return true;
        // Other java.* are containers/wrappers that may hold project objects (Optional, etc.)
        // but for safety we treat unknown JDK types as leaf to avoid heavy reflection.
        if (name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("jakarta.")
                || name.startsWith("sun.")
                || name.startsWith("com.fasterxml.jackson")
                || name.startsWith("org.hibernate.")
                || name.startsWith("org.springframework.")) {
            return true;
        }
        return false;
    }

    /**
     * Scan all fields of the class (including inherited) for {@link PriceSensitive}.
     * Returns an immutable list. Marks class as clean when no fields are found.
     */
    private List<Field> scanPriceFields(Class<?> clazz) {
        List<Field> result = new java.util.ArrayList<>();
        Class<?> walk = clazz;
        while (walk != null && walk != Object.class) {
            for (Field f : walk.getDeclaredFields()) {
                if (f.isAnnotationPresent(PriceSensitive.class)) {
                    // Always ensure accessible for instance/private fields (canAccess
                    // requires a concrete target — calling it with null on an instance
                    // field throws IllegalArgumentException).
                    f.setAccessible(true);
                    result.add(f);
                }
            }
            walk = walk.getSuperclass();
        }
        if (result.isEmpty()) {
            CLEAN_CLASSES.add(clazz);
        }
        return java.util.Collections.unmodifiableList(result);
    }

    /**
     * Returns {@code true} for types we don't want to introspect (JDK / framework primitives).
     */
    private boolean isJdkType(Class<?> clazz) {
        if (clazz.isPrimitive()) return true;
        String name = clazz.getName();
        // Strings, numbers, dates, UUIDs etc never contain @PriceSensitive
        return name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("jakarta.")
                || name.startsWith("sun.")
                || name.startsWith("com.fasterxml.jackson")
                || name.startsWith("org.hibernate.")
                || name.startsWith("org.springframework.");
    }

    /** Resolve the current user from request attributes set by {@link com.cretas.aims.config.JwtAuthInterceptor}. */
    private User resolveCurrentUser(HttpServletRequest servletReq, AuthenticatedActor actor) {
        if (PlatformFactoryViewReadPolicy.isView(servletReq)) return null;
        if (actor == null || actor.isPlatformAdmin() || actor.factoryId() == null || actor.factoryId().isBlank()) return null;
        try {
            return userRepository.findByIdAndFactoryId(actor.id(), actor.factoryId()).orElse(null);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }
}
