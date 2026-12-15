package com.cretas.aims.ai.tool.impl.crm;

import com.cretas.aims.ai.tool.FinanceReviewStatusGuard;
import com.cretas.aims.ai.tool.StatusFilter;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.inventory.SalesService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Queries canonical sales orders by ID/number, status, or today's order date. */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderQueryTool extends AbstractBusinessTool {

    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.security.BusinessRowScope businessRowScope;
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.repository.CustomerRepository customerRepository;
    /** SEC-PERSON-GRANT-1202: customer:name:view_all (岗位或按人授权) 放开客户身份投影。 */
    @org.springframework.beans.factory.annotation.Autowired private com.cretas.aims.ai.tool.PersonalViewGrants personalViewGrants;

    private final SalesService salesService;
    private final SalesOrderRepository salesOrderRepository;
    private final SalesDeliveryRecordRepository deliveryRecords;

    @Override
    public String getToolName() {
        return "order_query";
    }

    @Override
    public String getDescription() {
        return "查询销售订单状态或详情，数据来自 sales_orders；支持订单ID、订单编号、状态和今日订单。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("orderId", Map.of(
                "type", "string",
                "description", "销售订单ID或订单编号"));
        properties.put("queryType", Map.of(
                "type", "string",
                "description", "ORDER_STATUS、ORDER_DETAIL 或 ORDER_TODAY",
                "default", "ORDER_STATUS"));
        properties.put("status", StatusFilter.property("可选销售订单状态", StatusFilter.wordsOf(SalesOrderStatus.class, SalesOrderStatus::getDisplayName, java.util.Map.of(
                SalesOrderStatus.PENDING_FINANCE_REVIEW, List.of("待审核"),
                SalesOrderStatus.FINANCE_APPROVED, List.of("财务通过"),
                SalesOrderStatus.FINANCE_REJECTED, List.of("财务驳回"),
                SalesOrderStatus.PROCESSING, List.of("备货中", "拣货中"),
                SalesOrderStatus.SHORT_CLOSED, List.of("短交")))));
        properties.put("page", Map.of("type", "integer", "default", 1, "minimum", 1));
        properties.put("size", Map.of("type", "integer", "default", 20));
        return Map.of(
                "type", "object",
                "properties", properties,
                "required", Collections.emptyList());
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.emptyList();
    }

    @Override
    protected Map<String, Object> doExecute(
            String factoryId, Map<String, Object> params, Map<String, Object> context) {
        String sentence = getString(params, "originalUserInput", getString(params, "userInput"));
        String orderId = com.cretas.aims.config.BusinessQueryPhrases.salesOrderNumber(sentence)
                .map(number -> number.toUpperCase(Locale.ROOT))
                .orElseGet(() -> getString(params, "orderId"));
        String queryType = getString(params, "queryType", "ORDER_STATUS");
        String statusValue = getString(params, "status");
        int page = Math.max(1, getInteger(params, "page", 1));
        int size = Math.max(1, Math.min(100, getInteger(params, "size", 20)));

        Map<String, Object> result = new HashMap<>();
        result.put("queryType", queryType);
        result.put("source", "sales_orders");

        if (orderId != null && !orderId.isBlank()) {
            var owners = businessRowScope.recordAccessForExecution(factoryId, getUserId(context), getUserRole(context)).creatorIds();
            SalesOrder order;
            try {
                order = resolveOrder(factoryId, orderId);
            } catch (com.cretas.aims.exception.BusinessException e) {
                if (owners != null && (Integer.valueOf(403).equals(e.getCode()) || Integer.valueOf(404).equals(e.getCode())))
                    throw new ResourceNotFoundException("销售订单不存在或无权访问");
                throw e;
            }
            if (owners != null && (order.getCreatedBy() == null || !owners.contains(order.getCreatedBy())))
                throw new ResourceNotFoundException("销售订单不存在或无权访问");
            var row = OrderListTool.toSummary(order, replyShowsPriceSpec(context, com.cretas.aims.security.PriceSensitive.SALES));
            OrderListTool.projectCustomer(factoryId, row, com.cretas.aims.ai.tool.PersonalViewGrants.customerNameOwners(personalViewGrants, owners, context), customerRepository);
            result.put("order", row);
            result.put("message", orderProgress(factoryId, order));
            return result;
        }

        businessRowScope.requireActiveCustomerScopeForExecution(factoryId, getUserId(context), getUserRole(context));

        if ("ORDER_TODAY".equalsIgnoreCase(queryType)) {
            LocalDate today = LocalDate.now();
            List<SalesOrder> orders = salesOrderRepository.findByFactoryIdAndDateRange(factoryId, today, today);
            result.put("orders", OrderListTool.toSummaries(orders, replyShowsPriceSpec(context, com.cretas.aims.security.PriceSensitive.SALES)));
            result.put("total", orders.size());
            result.put("orderDate", today);
            result.put("message", "查询到 " + orders.size() + " 个今日销售订单");
            return result;
        }

        PageResponse<SalesOrder> orders;
        if (statusValue == null || statusValue.isBlank()) {
            orders = salesService.getSalesOrders(factoryId, page, size);
        } else {
            SalesOrderStatus status;
            try {
                status = SalesOrderStatus.valueOf(statusValue.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("不支持的销售订单状态: " + statusValue);
            }
            // 待财务审核: 与 SalesController 同一道二次拦截 (#736)
            FinanceReviewStatusGuard.check(statusValue, getUserRole(context), "销售单");
            // 按 DataScope 收窄 (getSalesOrdersByStatus 不收窄: SELF 角色会看到全厂这个状态的订单)
            orders = salesService.getSalesOrdersFiltered(factoryId, status, null, null, page, size);
        }
        result.put("orders", OrderListTool.toSummaries(orders.getContent(), replyShowsPriceSpec(context, com.cretas.aims.security.PriceSensitive.SALES)));
        result.put("total", orders.getTotalElements());
        result.put("page", orders.getPage());
        result.put("size", orders.getSize());
        result.put("totalPages", orders.getTotalPages());
        result.put("message", "销售订单查询完成，共 " + orders.getTotalElements() + " 条");
        log.info("查询销售订单 - factoryId={}, queryType={}, status={}", factoryId, queryType, statusValue);
        return result;
    }

    private SalesOrder resolveOrder(String factoryId, String idOrNumber) {
        try {
            return salesService.getSalesOrderById(factoryId, idOrNumber);
        } catch (ResourceNotFoundException notFoundById) {
            return salesOrderRepository.findByFactoryIdAndOrderNumber(factoryId, idOrNumber)
                    .map(order -> salesService.getSalesOrderById(factoryId, order.getId()))
                    .orElseThrow(() -> new ResourceNotFoundException("销售订单不存在: " + idOrNumber));
        }
    }

    private String orderProgress(String factoryId, SalesOrder order) {
        SalesOrderStatus status = order.getStatus();
        String shipping = status == null ? "状态未知" : switch (status) {
            case COMPLETED -> "已全部发货";
            case PARTIAL_DELIVERED -> "已部分发货";
            case SHORT_CLOSED -> "已部分发货，余量短交结案";
            // The existing lookup takes the statuses as an argument and filters by both factory and order.
            case CANCELLED -> deliveryRecords.findInProgressBySalesOrderId(
                            factoryId, order.getId(), List.of(SalesDeliveryStatus.values())).stream()
                    .map(com.cretas.aims.entity.inventory.SalesDeliveryRecord::getStatus)
                    .filter(java.util.Objects::nonNull)
                    .map(com.cretas.aims.entity.enums.SalesDeliveryStatus::getDisplayName)
                    .distinct().collect(java.util.stream.Collectors.collectingAndThen(
                            java.util.stream.Collectors.joining("、"), states -> states.isEmpty() ? "无发货记录" : states));
            default -> "未发货";
        };
        String payment = switch (order.getPaymentStatus()) {
            case "PAID" -> "已收清";
            case "PARTIAL" -> "已部分收款";
            default -> "未收款";
        };
        return "销售订单 " + order.getOrderNumber() + "\n当前节点："
                + (status == null ? "未知" : status.getDisplayName()) + "\n发货：" + shipping + "\n收款：" + payment;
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
