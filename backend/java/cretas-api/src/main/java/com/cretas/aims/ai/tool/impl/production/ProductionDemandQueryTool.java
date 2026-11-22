package com.cretas.aims.ai.tool.impl.production;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.config.BusinessQueryPhrases;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import com.cretas.aims.entity.ProductionLine;
import com.cretas.aims.entity.ProductionLineCapacityConfig;
import com.cretas.aims.repository.ProductionLineCapacityConfigRepository;
import com.cretas.aims.repository.ProductionLineRepository;
import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Sprint 10 Loop 5 — 缺产订单查询 Tool (READ).
 *
 * <p>For每个 productId 聚合所有未完成 SO 的 (quantity - deliveredQuantity - inProgressQuantity),
 * 返回 > 0 的产品 + 推荐起产量 + 推荐生产线.</p>
 *
 * <p>"未完成 SO" 定义: status IN (CONFIRMED / FINANCE_APPROVED / PROCESSING / PARTIAL_DELIVERED).</p>
 *
 * <p>"在产数量" 定义: 同 productTypeId 的 PLANNED / PLANNING / IN_PROGRESS / PRODUCING 批次的
 * (plannedQuantity - actualQuantity) 之和 — 即已计划但未交付的产量.</p>
 *
 * <p>防呆 R2: 每行带 productName + 待产量 + 推荐数量 + 推荐生产线 + 推荐排程日 — AI 输出可直接用
 * 不需用户追问.</p>
 */
@Slf4j
@Component
public class ProductionDemandQueryTool extends AbstractBusinessTool {

    private static final String TOOL_NAME = "production_demand_query";
    private static final String DEFAULT_FACTORY_TIMEZONE = "Asia/Shanghai";
    private static final int OVERDUE_ORDER_DETAIL_LIMIT = 5;
    private static final Comparator<PendingOrder> BY_DELIVERY_DATE = Comparator.comparing(
            PendingOrder::deliveryDate, Comparator.nullsLast(Comparator.naturalOrder()));

    private Clock clock = Clock.systemUTC();

    @Autowired
    private FactorySettingsRepository factorySettingsRepository;

    /** The Skill executor supplies a JSON envelope. The caller's masked view may convert it to maps. */
    public static Optional<String> replyFromSkillResult(Object resultData) {
        if (!(resultData instanceof Map<?, ?> results)) {
            return Optional.empty();
        }
        Object envelope = results.get(TOOL_NAME);
        String reply = null;
        if (envelope instanceof JsonNode node && node.path("success").asBoolean(false)) {
            reply = node.path("data").path("message").textValue();
        } else if (envelope instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get("success"))
                && map.get("data") instanceof Map<?, ?> payload && payload.get("message") instanceof String text) {
            reply = text;
        }
        return Optional.ofNullable(reply).filter(text -> !text.isBlank());
    }

    /** Only trust the reply chosen from the successful bound Skill's tool result. */
    public static Optional<String> validatedSkillReply(IntentExecuteResponse response) {
        if (!"SUCCESS".equals(response.getStatus())
                || !"PRODUCTION_DEMAND_ANALYSIS".equals(response.getIntentCode())) {
            return Optional.empty();
        }
        return replyFromSkillResult(response.getResultData())
                .filter(reply -> reply.equals(response.getMessage()));
    }

    private static final Set<SalesOrderStatus> ACTIVE_SO_STATUSES = Set.of(
            SalesOrderStatus.CONFIRMED,
            SalesOrderStatus.FINANCE_APPROVED,
            SalesOrderStatus.PROCESSING,
            SalesOrderStatus.PARTIAL_DELIVERED
    );

    private static final Set<ProductionBatchStatus> IN_PROGRESS_BATCH_STATUSES = Set.of(
            ProductionBatchStatus.PLANNED,
            ProductionBatchStatus.PLANNING,
            ProductionBatchStatus.IN_PROGRESS,
            ProductionBatchStatus.PRODUCING,
            ProductionBatchStatus.PAUSED
    );

    @Autowired
    private SalesOrderRepository salesOrderRepository;

    @Autowired
    private SalesOrderItemRepository salesOrderItemRepository;

    @Autowired
    private ProductionBatchRepository productionBatchRepository;

    @Autowired
    private ProductionLineRepository productionLineRepository;

    @Autowired
    private ProductionLineCapacityConfigRepository capacityConfigRepository;

    /** 每班按 8 小时折算班次 (工厂没有班时配置, 口径写进回复)。 */
    static final BigDecimal SHIFT_HOURS = new BigDecimal("8");

    @Override
    public String getToolName() {
        // The descriptor inventory scans this method for a source literal.
        return "production_demand_query";
    }

    @Override
    public String getDescription() {
        return "查询当前工厂所有缺产订单 — 列出 (SO 总量 - 已发货 - 在产) > 0 的产品 + 推荐起产量 + "
                + "产线 + 所需人数与班次 (按产线标准人数、小时产能折算). 用户问 '今天要起产什么?' / '订单缺产' / "
                + "'排产建议' / '什么订单缺货要做' / '这几个产品各需要多少人、排几个班' 时调用. read-only.";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "maxRows", Map.of(
                                "type", "integer",
                                "description", "返回最多多少行 (默认 20)"
                        ),
                        "productNames", Map.of(
                                "type", "array",
                                "items", Map.of("type", "string"),
                                "description", "只看这些产品 (取自上一轮回答里列出的产品名, 如「这三个产品」); 不传则看全部缺产产品"
                        )
                ),
                "required", List.of()
        );
    }

    @Override
    protected List<String> getRequiredParameters() {
        return List.of();
    }

    @Override
    public ActionType getActionType() {
        return ActionType.READ;
    }

    @Override
    public Set<String> getDomainTags() {
        return Set.of("production", "demand", "planning");
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId,
                                            Map<String, Object> params,
                                            Map<String, Object> context) throws Exception {
        int maxRows = Optional.ofNullable(getInteger(params, "maxRows", 20)).orElse(20);
        if (maxRows <= 0 || maxRows > 100) {
            maxRows = 20;
        }

        // 1. 获取所有 active SO + 行项目
        List<SalesOrder> activeOrders = salesOrderRepository.findByFactoryIdAndStatusInOrderByCreatedAtDesc(
                factoryId, ACTIVE_SO_STATUSES, PageRequest.of(0, 500));
        if (activeOrders.isEmpty()) {
            return buildSimpleResult("当前无未完成销售订单, 无需排产", buildEmptyEnvelope());
        }

        // 2. 聚合各产品的 (quantity - deliveredQuantity)
        Map<String, ProductDemand> demandByProduct = new LinkedHashMap<>();
        for (SalesOrder so : activeOrders) {
            List<SalesOrderItem> items = salesOrderItemRepository.findBySalesOrderId(so.getId());
            for (SalesOrderItem item : items) {
                if (item.getProductTypeId() == null) continue;
                BigDecimal qty = item.getQuantity() != null ? item.getQuantity() : BigDecimal.ZERO;
                BigDecimal delivered = item.getDeliveredQuantity() != null
                        ? item.getDeliveredQuantity() : BigDecimal.ZERO;
                BigDecimal pending = qty.subtract(delivered);
                if (pending.compareTo(BigDecimal.ZERO) <= 0) continue;

                String orderUnit = item.getUnit() != null ? item.getUnit() : "kg";
                ProductDemand pd = demandByProduct.computeIfAbsent(
                        item.getProductTypeId(),
                        k -> new ProductDemand(k, item.getProductName(), orderUnit));
                pd.addOrderLine(so, pending, orderUnit);
            }
        }

        if (demandByProduct.isEmpty()) {
            return buildSimpleResult("所有未完成订单已全部发货, 无需排产",
                    buildEmptyEnvelope());
        }

        // 3. 减去在产数量 (PLANNED/IN_PROGRESS 批次的 plannedQuantity - actualQuantity)
        deductInProgressProduction(factoryId, demandByProduct);

        // 4. 待交订单按交期判断逾期；在产量只影响是否需要新排产。
        LocalDate today = factoryToday(factoryId);
        List<ProductDemand> pending = demandByProduct.values().stream()
                .sorted(Comparator.<ProductDemand>comparingLong(pd -> overdueDays(pd.earliestDelivery, today))
                        .thenComparing(ProductDemand::getNetShortage).reversed())
                .toList();

        List<String> wanted = requestedProductNames(params);
        List<ProductDemand> scopedDemand = wanted.isEmpty() ? pending : pending.stream()
                .filter(pd -> matchesAny(pd.getProductName(), wanted)).toList();
        if (scopedDemand.isEmpty()) {
            List<ProductDemand> candidates = pending.stream().filter(pd -> pd.getNetShortage().signum() > 0).toList();
            String candidateLabel = "最近待排产的产品有：";
            if (candidates.isEmpty()) {
                candidates = pending;
                candidateLabel = "还有订单待交的产品有：";
            }
            String names = candidates.stream().limit(10)
                    .map(pd -> pd.getProductName() != null ? pd.getProductName() : "(未命名)")
                    .collect(Collectors.joining("、"));
            Map<String, Object> data = buildEmptyEnvelope();
            data.put("needProductChoice", true);
            return buildSimpleResult("没有找到您指的产品。" + candidateLabel + names
                    + "。请告诉我是哪几个。", data);
        }
        var overdueOrders = overdueOrders(scopedDemand, today);
        List<ProductDemand> shortage = scopedDemand.stream()
                .filter(pd -> pd.getNetShortage().signum() > 0).toList();
        StringBuilder text = new StringBuilder();
        if (!overdueOrders.isEmpty()) {
            text.append("有 ").append(overdueOrders.size()).append(" 笔待交订单已逾期。");
        }
        if (shortage.isEmpty()) {
            text.append("待交量已有在产批次覆盖，无需新排产。");
            if (!overdueOrders.isEmpty()) {
                text.append("\n\n客户与订单\n");
                appendOverdueOrders(text, overdueOrders, today);
                text.append("\n先查看在产批次何时能完成，再联系逾期订单的客户确认能否改期或先补发一部分。");
            }
            return buildSimpleResult(text.toString(), buildEmptyEnvelope());
        }

        // 5. 仅有净缺口的产品进入排产表，人数和班次按产线配置折算。
        List<ProductDemand> displayed = shortage.subList(0, Math.min(shortage.size(), maxRows));
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean schedulingQuestion = params.get("userQuery") instanceof String query
                && BusinessQueryPhrases.productionDemandQuestion(query);
        text.append("建议安排 ").append(shortage.size()).append(" 个产品生产。");
        if (displayed.size() < shortage.size()) {
            text.append("本次列出 ").append(displayed.size()).append(" 项。");
        }
        text.append("\n\n| 产品 | 排多少 | 几人几班 | 最早交期 |\n")
                .append("| --- | --- | --- | --- |\n");
        StringBuilder details = new StringBuilder("\n客户与订单\n");
        appendOverdueOrders(details, overdueOrders, today);
        for (ProductDemand pd : displayed) {
            Map<String, Object> row = toRow(factoryId, pd);
            rows.add(row);
            appendScheduleRow(text, details, pd, row, schedulingQuestion, today);
        }
        text.append(details).append("\n（排产量已扣除发货量和在产量。人数按产线配置，班次按每班 ")
                .append(SHIFT_HOURS.toPlainString()).append(" 小时估算。）");
        if (!overdueOrders.isEmpty()) {
            text.append("\n\n先联系逾期订单的客户，确认能否改期或先补发一部分，再按交期安排其余订单。")
                    .append("人数或班次待定的，补齐缺项后再排。");
        } else if (schedulingQuestion) {
            text.append("\n\n先核对最早交期，再确认产线和班次。人数或班次待定的，补齐表中缺项后再排。");
        }

        Map<String, Object> data = new HashMap<>();
        data.put("totalCount", rows.size());
        data.put("products", rows);
        return buildSimpleResult(text.toString(), data);
    }

    private LocalDate factoryToday(String factoryId) {
        String timezone = factorySettingsRepository.findByFactoryId(factoryId)
                .map(FactorySettings::getTimezone)
                .filter(value -> !value.isBlank())
                .orElse(DEFAULT_FACTORY_TIMEZONE);
        try {
            return LocalDate.now(clock.withZone(ZoneId.of(timezone.trim())));
        } catch (DateTimeException e) {
            throw new BusinessException("工厂时区设置无效，请更正后再查询排产。");
        }
    }

    private static long overdueDays(LocalDate delivery, LocalDate today) {
        return delivery == null ? 0 : Math.max(0, ChronoUnit.DAYS.between(delivery, today));
    }

    private static String deliveryLabel(LocalDate delivery, LocalDate today) {
        long days = overdueDays(delivery, today);
        String date = Objects.toString(delivery, "未填交期");
        return days > 0 ? date + "，已逾期 " + days + " 天" : date;
    }

    private static Map<String, List<PendingProduct>> overdueOrders(List<ProductDemand> demands, LocalDate today) {
        Map<String, List<PendingProduct>> orders = new LinkedHashMap<>();
        for (ProductDemand demand : demands) {
            demand.pendingOrders.forEach((id, order) -> {
                if (overdueDays(order.deliveryDate(), today) > 0) {
                    orders.computeIfAbsent(id, key -> new ArrayList<>()).add(new PendingProduct(demand, order));
                }
            });
        }
        return orders;
    }

    private static void appendOverdueOrders(StringBuilder details, Map<String, List<PendingProduct>> orders,
                                            LocalDate today) {
        List<List<PendingProduct>> sortedOrders = orders.values().stream()
                .sorted(Comparator.comparing(products -> products.getFirst().order(), BY_DELIVERY_DATE))
                .toList();
        int shownCount = Math.min(sortedOrders.size(), OVERDUE_ORDER_DETAIL_LIMIT);
        for (List<PendingProduct> products : sortedOrders.subList(0, shownCount)) {
            PendingOrder order = products.getFirst().order();
            details.append('\n');
            appendOrderName(details, order);
            details.append("（").append(deliveryLabel(order.deliveryDate(), today)).append("）待交 ");
            details.append(products.stream().map(product ->
                    Objects.toString(product.demand().getProductName(), "(未命名)") + " "
                            + formatQuantitiesByUnit(product.order().pendingByUnit()))
                    .collect(Collectors.joining("、")));
            details.append("。\n");
        }
        List<List<PendingProduct>> remainingOrders = sortedOrders.subList(shownCount, sortedOrders.size());
        if (!remainingOrders.isEmpty()) {
            Map<String, BigDecimal> totalsByUnit = new LinkedHashMap<>();
            for (List<PendingProduct> products : remainingOrders) {
                for (PendingProduct product : products) {
                    product.order().pendingByUnit().forEach(
                            (unit, quantity) -> totalsByUnit.merge(unit, quantity, BigDecimal::add));
                }
            }
            details.append("\n另有 ").append(remainingOrders.size()).append(" 笔逾期订单，合计 ")
                    .append(formatQuantitiesByUnit(totalsByUnit)).append("。\n");
        }
    }

    private static String formatQuantitiesByUnit(Map<String, BigDecimal> quantitiesByUnit) {
        return quantitiesByUnit.entrySet().stream()
                .map(entry -> qtyWithUnit(entry.getValue(), entry.getKey()))
                .collect(Collectors.joining("、"));
    }

    private static void appendOrderName(StringBuilder details, PendingOrder order) {
        if (order.customerName() != null && !order.customerName().isBlank()) {
            details.append(order.customerName()).append(' ');
        }
        details.append(Objects.toString(order.orderNumber(), "未填单号"));
    }

    private List<String> requestedProductNames(Map<String, Object> params) {
        Object raw = params.get("productNames");
        List<String> out = new ArrayList<>();
        if (raw instanceof Collection<?> c) {
            for (Object o : c) {
                if (o != null && !o.toString().isBlank()) out.add(o.toString().trim());
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String part : s.split("[,，、;；]")) {
                if (!part.isBlank()) out.add(part.trim());
            }
        }
        return out;
    }

    private boolean matchesAny(String productName, List<String> wanted) {
        if (productName == null) return false;
        for (String w : wanted) {
            if (productName.contains(w) || w.contains(productName)) return true;
        }
        return false;
    }

    /** 数量与单位紧挨: 「2000 盒」。 */
    static String qtyWithUnit(BigDecimal qty, String unit) {
        String n = qty == null ? "0" : qty.stripTrailingZeros().toPlainString();
        return unit == null || unit.isBlank() ? n : n + " " + unit;
    }

    @SuppressWarnings("unchecked")
    private void appendScheduleRow(StringBuilder summary, StringBuilder details, ProductDemand demand,
                                   Map<String, Object> row, boolean showMissingInTable, LocalDate today) {
        List<PendingOrder> orders = demand.pendingOrders.values().stream()
                .filter(order -> overdueDays(order.deliveryDate(), today) == 0)
                .sorted(BY_DELIVERY_DATE)
                .toList();
        String name = (String) row.get("productName");
        Object workers = row.get("requiredWorkersPerShift");
        Object shifts = row.get("requiredShifts");
        List<String> missing = (List<String>) row.get("staffingMissing");
        summary.append("| ").append(tableCell(name)).append(" | ")
                .append(tableCell(qtyWithUnit(demand.getNetShortage(), demand.getUnit())))
                .append(" | ").append(shifts == null ? "班次待估" : shifts + " 个班")
                .append("、").append(workers == null ? "人数待定" : "每班 " + workers + " 人");
        if (showMissingInTable && !missing.isEmpty()) {
            summary.append("（缺").append(tableCell(String.join("、", missing))).append("）");
        }
        summary.append(" | ").append(deliveryLabel(demand.earliestDelivery, today)).append(" |\n");

        details.append('\n').append(name);
        if (orders.isEmpty()) {
            details.append("的");
        } else {
            details.append("：");
            for (int i = 0; i < Math.min(2, orders.size()); i++) {
                PendingOrder order = orders.get(i);
                if (i > 0) details.append("；");
                appendOrderName(details, order);
                details.append(" 待交 ").append(qtyWithUnit(order.quantity(), demand.getUnit()))
                        .append("（").append(deliveryLabel(order.deliveryDate(), today)).append("）");
            }
            if (orders.size() > 2) details.append("；另 ").append(orders.size() - 2).append(" 单");
            details.append("。");
        }
        details.append("产线：").append(row.get("recommendedLineName"));
        if (!showMissingInTable && !missing.isEmpty()) {
            details.append("（缺").append(String.join("、", missing)).append("）");
        }
        details.append("。");
        if (Set.of("盒", "袋", "件", "包", "箱", "个").contains(demand.getUnit())
                && (demand.getNetShortage().stripTrailingZeros().scale() > 0
                    || demand.pendingOrders.values().stream()
                        .anyMatch(order -> order.quantity().stripTrailingZeros().scale() > 0))) {
            details.append("小数来自订单待交量和在产量的原始记录。");
        }
        details.append('\n');
    }

    private static String tableCell(String value) {
        return value.replace("|", "\\|").replaceAll("\\R", " ");
    }

    private void deductInProgressProduction(String factoryId, Map<String, ProductDemand> map) {
        // 近 30 天创建 + 状态为 active 的 batch
        LocalDateTime cutoff = LocalDateTime.now().minusDays(30);
        List<ProductionBatch> recent = productionBatchRepository
                .findByFactoryIdAndCreatedAtAfter(factoryId, cutoff);
        for (ProductionBatch b : recent) {
            if (b.getProductTypeId() == null) continue;
            if (!IN_PROGRESS_BATCH_STATUSES.contains(b.getStatus())) continue;
            ProductDemand pd = map.get(b.getProductTypeId());
            if (pd == null) continue;
            BigDecimal planned = b.getPlannedQuantity() != null
                    ? b.getPlannedQuantity() : BigDecimal.ZERO;
            BigDecimal actual = b.getActualQuantity() != null
                    ? b.getActualQuantity() : BigDecimal.ZERO;
            BigDecimal remaining = planned.subtract(actual).max(BigDecimal.ZERO);
            pd.addInProgress(remaining);
        }
    }

    private Map<String, Object> toRow(String factoryId, ProductDemand pd) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("productTypeId", pd.getProductTypeId());
        row.put("productName", pd.getProductName() != null ? pd.getProductName() : "(未命名)");
        row.put("unit", pd.getUnit());
        row.put("totalDemand", pd.getTotalDemand());
        row.put("inProgressQuantity", pd.getInProgressQuantity());
        row.put("netShortage", pd.getNetShortage());
        row.put("recommendedQuantity", pd.getNetShortage());  // 默认推荐 = 净缺量
        row.put("orderCount", pd.getOrderLineCount());
        row.put("orderRefs", pd.getOrderRefs());              // 最多 5 个 (productName + orderNumber)
        applyStaffing(factoryId, pd, row);
        return row;
    }

    /**
     * 产线 + 人数 + 班次: 取与订单单位一致的小时产能 (产品专用行优先于通用行, 多行取最快),
     * 产线名与标准人数来自产线配置; 缺什么就如实列出缺什么, 不套默认值、不外露内部码。
     */
    private void applyStaffing(String factoryId, ProductDemand pd, Map<String, Object> row) {
        List<String> missing = new ArrayList<>();
        row.put("recommendedLineName", "未配置产线");
        row.put("staffingMissing", missing);
        row.put("staffingBasis", "所需班次 = 待产量 ÷ 产线小时产能 ÷ " + SHIFT_HOURS.toPlainString()
                + " 小时/班 (向上取整)；每班人数 = 产线标准人数");

        List<ProductionLineCapacityConfig> effective = capacityConfigRepository
                .findEffectiveForProduct(factoryId, pd.getProductTypeId(), LocalDateTime.now());
        List<ProductionLineCapacityConfig> sameUnit = new ArrayList<>();
        for (ProductionLineCapacityConfig c : effective) {
            if (c.getCapacityPerHour() != null && c.getCapacityPerHour().signum() > 0
                    && unitMatches(c, pd.getUnit())) {
                sameUnit.add(c);
            }
        }
        boolean hasSpecific = sameUnit.stream().anyMatch(c -> c.getProductTypeId() != null);
        ProductionLineCapacityConfig best = sameUnit.stream()
                .filter(c -> !hasSpecific || c.getProductTypeId() != null)
                .max(Comparator.comparing(ProductionLineCapacityConfig::getCapacityPerHour))
                .orElse(null);
        if (best == null) {
            missing.add("该产品按「" + pd.getUnit() + "」计的产线小时产能");
            return;
        }

        ProductionLine line = productionLineRepository
                .findByIdAndFactoryIdAndDeletedAtIsNull(best.getProductionLineId(), factoryId)
                .orElse(null);
        String lineName = line != null && line.getName() != null && !line.getName().isBlank()
                ? ProductionLineLabels.display(line.getName()) : "未命名产线";
        row.put("recommendedLineName", lineName);

        BigDecimal hours = pd.getNetShortage().divide(best.getCapacityPerHour(), 1, RoundingMode.UP);
        BigDecimal shifts = hours.divide(SHIFT_HOURS, 0, RoundingMode.CEILING).max(BigDecimal.ONE);
        row.put("requiredLineHours", hours);
        row.put("requiredShifts", shifts.intValue());

        Integer standard = line != null ? line.getStandardWorkers() : null;
        if (standard == null || standard <= 0) {
            missing.add("产线「" + lineName + "」的标准人数");
        } else {
            row.put("requiredWorkersPerShift", standard);
            row.put("requiredPersonShifts", standard * shifts.intValue());
        }
    }

    private boolean unitMatches(ProductionLineCapacityConfig c, String orderUnit) {
        if (orderUnit == null || c.getCapacityUnit() == null) return false;
        String u = orderUnit.trim().toLowerCase();
        return switch (c.getCapacityUnit()) {
            case KG -> Set.of("kg", "千克", "公斤").contains(u);
            case PIECE -> Set.of("件", "个", "pcs", "piece").contains(u);
            case BATCH -> Set.of("批", "batch").contains(u);
            case PACKAGE -> c.getPackageUnit() != null && c.getPackageUnit().trim().equalsIgnoreCase(u);
        };
    }

    private Map<String, Object> buildEmptyEnvelope() {
        Map<String, Object> data = new HashMap<>();
        data.put("totalCount", 0);
        data.put("products", List.of());
        return data;
    }

    private record PendingOrder(String orderNumber, String customerName, LocalDate deliveryDate,
                                Map<String, BigDecimal> pendingByUnit) {
        BigDecimal quantity() {
            return pendingByUnit.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    private record PendingProduct(ProductDemand demand, PendingOrder order) {}

    /** 单一产品的需求聚合状态. */
    private static class ProductDemand {
        private final String productTypeId;
        private final String productName;
        private final String unit;
        private BigDecimal totalDemand = BigDecimal.ZERO;
        private BigDecimal inProgressQuantity = BigDecimal.ZERO;
        private final List<Map<String, Object>> orderRefs = new ArrayList<>();
        private final Map<String, PendingOrder> pendingOrders = new LinkedHashMap<>();
        private LocalDate earliestDelivery;
        private int orderLineCount = 0;

        ProductDemand(String productTypeId, String productName, String unit) {
            this.productTypeId = productTypeId;
            this.productName = productName;
            this.unit = unit;
        }

        void addOrderLine(SalesOrder so, BigDecimal pending, String orderUnit) {
            totalDemand = totalDemand.add(pending);
            orderLineCount++;
            LocalDate delivery = so.getRequiredDeliveryDate();
            if (delivery != null && (earliestDelivery == null || delivery.isBefore(earliestDelivery))) {
                earliestDelivery = delivery;
            }
            PendingOrder order = pendingOrders.computeIfAbsent(so.getId(), id ->
                    new PendingOrder(so.getOrderNumber(), so.getCustomerName(), delivery, new LinkedHashMap<>()));
            order.pendingByUnit().merge(orderUnit.strip(), pending, BigDecimal::add);
            if (orderRefs.size() < 5) {
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("salesOrderId", so.getId());
                ref.put("orderNumber", so.getOrderNumber());
                ref.put("customerName", so.getCustomerName());
                ref.put("pendingQuantity", pending);
                ref.put("requiredDeliveryDate", so.getRequiredDeliveryDate());
                orderRefs.add(ref);
            }
        }

        void addInProgress(BigDecimal qty) {
            inProgressQuantity = inProgressQuantity.add(qty);
        }

        BigDecimal getNetShortage() {
            return totalDemand.subtract(inProgressQuantity).max(BigDecimal.ZERO);
        }

        public String getProductTypeId() { return productTypeId; }
        public String getProductName() { return productName; }
        public String getUnit() { return unit; }
        public BigDecimal getTotalDemand() { return totalDemand; }
        public BigDecimal getInProgressQuantity() { return inProgressQuantity; }
        public int getOrderLineCount() { return orderLineCount; }
        public List<Map<String, Object>> getOrderRefs() { return orderRefs; }
    }

    /** spec §8.2 只读查询, 无副作用 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }
}
