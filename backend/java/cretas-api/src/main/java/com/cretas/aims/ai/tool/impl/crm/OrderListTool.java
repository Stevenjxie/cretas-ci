package com.cretas.aims.ai.tool.impl.crm;

import com.cretas.aims.ai.tool.FinanceReviewStatusGuard;
import java.time.LocalDate;
import com.cretas.aims.ai.tool.TimeRangeFilter;
import com.cretas.aims.ai.tool.StatusFilter;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.service.inventory.SalesService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Lists canonical sales orders. The historical work_orders table is not consulted. */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderListTool extends AbstractBusinessTool {

    @Autowired private com.cretas.aims.security.BusinessRowScope businessRowScope;
    @Autowired private com.cretas.aims.repository.CustomerRepository customerRepository;
    /** SEC-PERSON-GRANT-1202: customer:name:view_all (岗位或按人授权) 放开客户身份投影。 */
    @Autowired private com.cretas.aims.ai.tool.PersonalViewGrants personalViewGrants;

    private static final int WIDENED_DAYS = 30;

    private final SalesService salesService;

    @Override
    public String getToolName() {
        return "order_list";
    }

    @Override
    public String getDescription() {
        return "查询销售订单列表，按记录创建时间从近到远排列；支持按下单日期范围、页码和销售订单状态筛选。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("page", Map.of(
                "type", "integer",
                "description", "页码（从1开始）",
                "minimum", 1,
                "default", 1));
        properties.put("size", Map.of(
                "type", "integer",
                "description", "每页数量",
                "minimum", 1, "maximum", 100,
                "default", 20));
        properties.put("status", StatusFilter.property("销售订单状态，例如 DRAFT、CONFIRMED、PROCESSING、COMPLETED、CANCELLED", StatusFilter.wordsOf(SalesOrderStatus.class, SalesOrderStatus::getDisplayName, java.util.Map.of(
                SalesOrderStatus.PENDING_FINANCE_REVIEW, List.of("待审核"),
                SalesOrderStatus.FINANCE_APPROVED, List.of("财务通过"),
                SalesOrderStatus.FINANCE_REJECTED, List.of("财务驳回"),
                SalesOrderStatus.PROCESSING, List.of("备货中", "拣货中"),
                SalesOrderStatus.SHORT_CLOSED, List.of("短交")))));
        // 订单日期 (含当天): 「上个月的销售订单」以前把时间丢了, 返回全部订单
        properties.put("startDate", TimeRangeFilter.dateProperty("订单日期开始 (含), YYYY-MM-DD"));
        properties.put("endDate", TimeRangeFilter.dateProperty("订单日期结束 (含), YYYY-MM-DD"));
        properties.put("groupBy", Map.of(
                "type", "string",
                "enum", List.of("customer"),
                "description", "要按客户比较、排名或汇总订单时填 customer (例如问哪个客户买得最多、各客户各下了多少单); "
                        + "只是看订单列表、或只看某一个客户的订单时不填"));
        return Map.of(
                "type", "object",
                "properties", properties,
                // groupBy 由模型按上面的描述填 (只这一个参数; 状态 / 日期 / 页码仍走各自的确定性来源)
                com.cretas.aims.service.execution.ToolDispatchService.EXTRACT_OPTIONAL_ONLY, List.of("groupBy"),
                // 没说时间 = 最近 7 天, 回复写明 (Steve 2026-11-12 口径 1; 只在对话只读链路上补, REST 列表不受影响)
                TimeRangeFilter.DEFAULT_RECENT_DAYS, 7,
                "required", Collections.emptyList());
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.emptyList();
    }

    @Override
    protected Map<String, Object> doExecute(
            String factoryId, Map<String, Object> params, Map<String, Object> context) {
        int page = Math.max(1, getInteger(params, "page", 1));
        int size = Math.max(1, Math.min(100, getInteger(params, "size", 20)));
        String statusValue = getString(params, "status");

        // 待财务审核: 与 SalesController 同一道二次拦截 (#736), 工具路径上 controller 不运行
        FinanceReviewStatusGuard.check(statusValue, getUserRole(context), "销售单");
        boolean byCustomer = wantsCustomerSummary(params);
        if (byCustomer) businessRowScope.requireActiveCustomerScopeForExecution(factoryId, getUserId(context), getUserRole(context));
        boolean defaultWindow = Boolean.TRUE.equals(params.get(TimeRangeFilter.DEFAULT_WINDOW));
        String input = context.get("request") instanceof IntentExecuteRequest request
                ? request.getUserInput() : getString(params, "originalUserInput", getString(params, "userInput"));
        LocalDate today = LocalDate.now();
        LocalDate from;
        LocalDate to;
        try {
            var spoken = TimeRangeFilter.orderRangeFromSentence(input, today);
            if (spoken != null) {
                from = spoken.getStartDate();
                to = spoken.getEndDate();
                defaultWindow = false;
                params.put(TimeRangeFilter.SAID, from + "~" + to);
                params.remove(TimeRangeFilter.DEFAULT_WINDOW);
            } else {
                from = TimeRangeFilter.parseDate(params.get("startDate"), "startDate");
                to = TimeRangeFilter.parseDate(params.get("endDate"), "endDate");
            }
        } catch (java.time.format.DateTimeParseException invalidDate) {
            throw new IllegalArgumentException("订单日期无效，请换一种说法，给出具体日期或起止日期。");
        }
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("订单开始日期不能晚于结束日期，请核对后重试。");
        }
        SalesOrderStatus status = null;
        if (statusValue != null && !statusValue.isBlank()) {
            try {
                status = SalesOrderStatus.valueOf(statusValue.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("不支持的销售订单状态: " + statusValue);
            }
        }
        // 汇总要看完整窗口内的订单 (不分页), 其余仍按页
        int querySize = byCustomer ? SUMMARY_PAGE_SIZE : size;
        int queryPage = byCustomer ? 1 : page;
        PageResponse<SalesOrder> orders = query(factoryId, status, from, to, queryPage, querySize, context);
        String windowNotice = null;
        if (defaultWindow && orders.getTotalElements() == 0 && from != null && to != null) {
            // 默认「最近 N 天」没有订单: 不回「没有记录」, 找最近一次有订单的日期, 给出以它结尾的同长度一段
            LocalDate latest = latestOrderDate(factoryId, context);
            if (latest != null) {
                long days = java.time.temporal.ChronoUnit.DAYS.between(from, to) + 1;
                // 放宽成以最近一次订单日期结尾的 30 天 (7 天可能只截到一个零头)
                LocalDate newFrom = latest.minusDays(WIDENED_DAYS - 1);
                orders = query(factoryId, status, newFrom, latest, byCustomer ? 1 : page, querySize, context);
                windowNotice = TimeRangeFilter.widenedNotice((int) days, latest, newFrom, latest);
                from = newFrom;
                to = latest;
            }
        }

        log.info("查询销售订单列表 - factoryId={}, page={}, size={}, status={}",
                factoryId, page, size, statusValue);
        Map<String, Object> result = new HashMap<>();
        boolean showAmounts = replyShowsPriceSpec(context, com.cretas.aims.security.PriceSensitive.SALES);
        result.put("orders", visibleSummaries(factoryId, orders.getContent(), context, showAmounts));
        result.put("total", orders.getTotalElements());
        if (!byCustomer) {
            result.put("page", orders.getPage());
            result.put("size", orders.getSize());
            result.put("totalPages", orders.getTotalPages());
        }
        result.put("source", "sales_orders");
        result.put("message", "查询到 " + orders.getTotalElements() + " 个销售订单");
        if (windowNotice != null) {
            result.put("windowNotice", windowNotice);
            result.put("effectiveFrom", from.toString());
            result.put("effectiveTo", to.toString());
        }
        if (byCustomer) {
            // 排名口径跟销售金额权限走 (与页面 / B725 同一个判定): 看得到 ⇒ 按金额排并给金额; 看不到 ⇒ 按订单数排,
            // 结果里不带任何金额, 同单数时按客户名排 —— 顺序也不泄露金额高低。
            boolean amounts = showAmounts;
            CustomerTotals totals = new CustomerTotals(amounts);
            totals.add(orders.getContent());
            // 汇总看整个窗口: 第一页之后逐页读完 (同一个按数据范围收窄的查询); 超过上限如实说只汇总了多少单。
            long all = orders.getTotalElements() == null ? totals.orders : orders.getTotalElements();
            for (int next = 2; totals.orders < all && next <= SUMMARY_MAX_PAGES; next++) {
                PageResponse<SalesOrder> more = query(factoryId, status, from, to, next, SUMMARY_PAGE_SIZE, context);
                if (more == null || more.getContent() == null || more.getContent().isEmpty()) break;
                totals.add(more.getContent());
            }
            List<Map<String, Object>> rows = totals.ranked();
            if (amounts) {
                // 客户合计用自己的键, 只放行这一个键 (同 B725 的字段级放行); 订单行单独登记可见字段。
                for (Map<String, Object> row : rows) {
                    com.cretas.aims.security.PriceSensitiveContext.approveKeys(row, java.util.Set.of(CUSTOMER_AMOUNT));
                }
                com.cretas.aims.security.PriceSensitiveContext.recordVisibleKeys(java.util.Set.of(CUSTOMER_AMOUNT));
            }
            result.put("customerSummary", rows);
            result.put("groupBy", "customer");
            result.put("rankBy", amounts ? RANK_BY_AMOUNT : RANK_BY_COUNT);
            result.put("summaryOrderCount", totals.orders);
            if (all > totals.orders) {
                result.put("summaryTruncated", true);
            }
        }
        return result;
    }

    /** 按客户汇总时一页读多少单、最多读多少页 (5000 单); 超过如实说只汇总了多少。 */
    public static final int SUMMARY_PAGE_SIZE = 100;
    public static final int SUMMARY_MAX_PAGES = 50;
    /** 客户的销售金额合计; 只在调用者有销售金额权限时出现在结果里。 */
    public static final String CUSTOMER_AMOUNT = "customerSalesAmount";
    public static final String RANK_BY_AMOUNT = "SALES_AMOUNT";
    public static final String RANK_BY_COUNT = "ORDER_COUNT";

    /** 逐页累计每个客户的订单数 (与金额)。没有金额权限时金额根本不进这个对象。 */
    static final class CustomerTotals {
        private final boolean amounts;
        private final Map<String, Integer> counts = new LinkedHashMap<>();
        private final Map<String, BigDecimal> sums = new HashMap<>();
        long orders;

        CustomerTotals(boolean amounts) {
            this.amounts = amounts;
        }

        void add(List<SalesOrder> page) {
            for (SalesOrder order : page == null ? List.<SalesOrder>of() : page) {
                String name = order.getCustomerName() != null && !order.getCustomerName().isBlank()
                        ? order.getCustomerName() : "未填写客户";
                counts.merge(name, 1, Integer::sum);
                if (amounts) {
                    sums.merge(name, order.getTotalAmount() == null ? BigDecimal.ZERO : order.getTotalAmount(), BigDecimal::add);
                }
                orders++;
            }
        }

        List<Map<String, Object>> ranked() {
            List<String> names = new ArrayList<>(counts.keySet());
            java.util.Comparator<String> byCount = java.util.Comparator.comparing((String n) -> counts.get(n)).reversed();
            java.util.Comparator<String> order = amounts
                    ? java.util.Comparator.comparing((String n) -> sums.get(n)).reversed().thenComparing(byCount)
                    : byCount;
            names.sort(order.thenComparing(java.util.Comparator.naturalOrder()));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (String name : names) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("customerName", name);
                row.put("orderCount", counts.get(name));
                if (amounts) row.put(CUSTOMER_AMOUNT, sums.get(name));
                rows.add(row);
            }
            return rows;
        }
    }

    private PageResponse<SalesOrder> query(String factoryId, SalesOrderStatus status, LocalDate from, LocalDate to,
                                           int page, int size, Map<String, Object> context) {
        var access = businessRowScope.recordAccessForExecution(factoryId, getUserId(context), getUserRole(context));
        if (access.creatorIds() != null) {
            return salesService.getSalesOrdersInExecutionScope(factoryId, status, from, to, page, size,
                    getUserId(context), getUserRole(context));
        }
        if (status == null && from == null && to == null) return salesService.getSalesOrders(factoryId, page, size);
        return salesService.getSalesOrdersFiltered(factoryId, status, from, to, page, size);
    }

    /** 最近一次有订单的订单日期: 取最近创建的 100 单里最大的订单日期 (已按数据范围收窄); 没有订单为 null。 */
    private LocalDate latestOrderDate(String factoryId, Map<String, Object> context) {
        LocalDate latest = null;
        PageResponse<SalesOrder> recent = query(factoryId, null, null, null, 1, 100, context);
        for (SalesOrder order : recent == null ? List.<SalesOrder>of() : recent.getContent()) {
            if (order.getOrderDate() != null && (latest == null || order.getOrderDate().isAfter(latest))) {
                latest = order.getOrderDate();
            }
        }
        return latest;
    }

    /**
     * 订单摘要: 只取标量字段, 不碰 LAZY 的 items / suppliedMaterials。流式入口 (intent-sse 线程) 没有 Hibernate Session,
     * 以前把 JPA 实体直接放进 data, 序列化到 items 时 LazyInitializationException = 用户看到「结果处理失败」。
     * 回复文字 (ResultFormatterServiceImpl.formatOrderListBody) 只用 orderNumber / customerName / totalAmount / status。
     */
    /** 单张订单的标量摘要 (不碰 LAZY 集合); OrderQueryTool / OrderTodayTool 共用。 */
    static Map<String, Object> toSummary(SalesOrder order, boolean showAmounts) {
        Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", order.getId());
            row.put("orderNumber", order.getOrderNumber());
            row.put("customerId", order.getCustomerId());
            row.put("customerName", order.getCustomerName());
            row.put("orderDate", order.getOrderDate());
            row.put("requiredDeliveryDate", order.getRequiredDeliveryDate());
            row.put("status", order.getStatus() == null ? null : order.getStatus().name());
            if (showAmounts) {
                row.put("totalAmount", order.getTotalAmount());
                row.put("discountAmount", order.getDiscountAmount());
                row.put("taxAmount", order.getTaxAmount());
                com.cretas.aims.security.PriceSensitiveContext.recordVisibleKeys(
                        List.of("totalAmount", "discountAmount", "taxAmount"));
            }
            row.put("salesperson", order.getSalesperson());
            row.put("remark", order.getRemark());
        return row;
    }

    static List<Map<String, Object>> toSummaries(List<SalesOrder> orders, boolean showAmounts) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (orders == null) {
            return rows;
        }
        for (SalesOrder order : orders) {
            rows.add(toSummary(order, showAmounts));
        }
        return rows;
    }

    private List<Map<String, Object>> visibleSummaries(String factoryId, List<SalesOrder> orders, Map<String, Object> context, boolean showAmounts) {
        List<Long> owners = businessRowScope.recordAccessForExecution(factoryId, getUserId(context), getUserRole(context)).creatorIds();
        List<Map<String, Object>> rows = toSummaries(orders, showAmounts);
        List<Long> nameOwners = com.cretas.aims.ai.tool.PersonalViewGrants.customerNameOwners(personalViewGrants, owners, context);
        if (nameOwners == null) return rows;
        for (Map<String, Object> row : rows) {
            projectCustomer(factoryId, row, nameOwners, customerRepository);
        }
        return rows;
    }

    public static void projectCustomer(String factoryId, Map<String, Object> row, List<Long> owners,
                                com.cretas.aims.repository.CustomerRepository customers) {
        if (owners == null) return;
        Object id = row.get("customerId");
        if (!customerVisible(factoryId, id instanceof String customerId ? customerId : null, owners, customers)) {
            row.put("customerId", null);
            row.put("customerName", null);
            row.put("remark", null);
        }
    }

    /**
     * The single customer-identity visibility rule for AI reads: {@code owners == null} is an ALL/bypass
     * caller; otherwise the customer must exist in this factory and be created by someone in the caller's
     * creator chain. An unknown id or an unreadable record is not visible (fail closed).
     */
    public static boolean customerVisible(String factoryId, String customerId, List<Long> owners,
                                          com.cretas.aims.repository.CustomerRepository customers) {
        if (owners == null) return true;
        if (customerId == null || customerId.isBlank() || customers == null) return false;
        try {
            return customers.findByIdAndFactoryId(customerId, factoryId)
                    .filter(c -> com.cretas.aims.security.BusinessRowScope.isCustomerVisible(factoryId, c, owners)).isPresent();
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean wantsCustomerSummary(Map<String, Object> params) {
        if ("customer".equals(params.get("groupBy"))) {
            return true;
        }
        Object said = params.get("originalUserInput") != null ? params.get("originalUserInput") : params.get("userInput");
        if (!(said instanceof String text)) {
            return false;
        }
        return text.contains("按客户") && (text.contains("汇总") || text.contains("统计") || text.contains("分组")
                || text.contains("排名") || text.contains("合计"))
                || text.contains("各客户") || text.contains("每个客户") || text.contains("哪个客户下单")
                || text.contains("哪个客户订单") || text.contains("客户下单最多");
    }

    /** spec §8.2 只读查询, 无副作用 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }

    /**
     * S6 gated-data rule (2026-10-29): the AI / Skill path admits exactly who the direct API admits
     * for the same data; pinned by GatedDataToolAiPathPermissionTest.
     */
    @Override
    public java.util.Set<String> getRequiredPermissions() {
        return java.util.Set.of("sales:read_write", "sales:read", "finance:read");
    }
}
