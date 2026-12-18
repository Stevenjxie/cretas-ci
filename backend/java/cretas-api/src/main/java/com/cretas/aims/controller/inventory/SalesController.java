package com.cretas.aims.controller.inventory;

import com.cretas.aims.utils.FactoryUserNames;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.inventory.AdjustFinishedGoodsRequest;
import com.cretas.aims.dto.inventory.CreateDeliveryRequest;
import com.cretas.aims.dto.inventory.EditFinishedGoodsRequest;
import com.cretas.aims.dto.inventory.SignatureUploadRequest;
import com.cretas.aims.dto.inventory.CreateSalesOrderRequest;
import com.cretas.aims.dto.inventory.FinanceCostBreakdown;
import com.cretas.aims.dto.inventory.FinanceReviewRequest;
import com.cretas.aims.dto.inventory.RepairSalesOrderItemSourceWarehouseRequest;
import com.cretas.aims.dto.inventory.SalesOrderReservationDTO;
import com.cretas.aims.dto.inventory.UpdateSalesOrderRequest;
import com.cretas.aims.dto.inventory.SalesDeliveryResponseCopies;
import com.cretas.aims.dto.sales.AdjustPriceRequest;
import com.cretas.aims.dto.sales.AdjustPriceResponse;
import com.cretas.aims.dto.sales.SalesPriceAdjustmentRecordDTO;
import com.cretas.aims.dto.sales.SalesOrderLinkCountsDTO;
import com.cretas.aims.dto.sales.SalesProductInventorySummaryDTO;
import com.cretas.aims.dto.processentry.FinishedGoodsStockItem;
import com.cretas.aims.dto.yield.WipRowDTO;
import com.cretas.aims.service.inventory.SalesPriceAdjustmentService;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.FinishedGoodsAdjustmentLog;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.BusinessLinkRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.inventory.FinishedGoodsFeedService;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.service.product.ProductPackagingSpecService;
import com.cretas.aims.service.ApprovalWorkflowService;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import com.cretas.aims.utils.TokenUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.web.bind.annotation.*;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.pricing.GrossMarginCheckResult;
import com.cretas.aims.dto.pricing.EstimatePriceCheckResult;
import com.cretas.aims.service.pricing.GrossMarginRedlineService;
import com.cretas.aims.service.pricing.EstimatePriceCheckService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/sales")
@RequiredArgsConstructor
@Tag(name = "销售管理", description = "销售订单、发货出库、成品库存（工厂/餐饮通用）")
public class SalesController {

    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.security.DataScopeResolver dataScopeResolver;

    private final SalesService salesService;

    /** G9 发货单检索 (字段注入, 不改构造器). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.inventory.SalesDeliverySearchService salesDeliverySearchService;
    private final MobileService mobileService;
    private final PermissionService permissionService;
    private final UserRepository userRepository;
    private final SalesOrderRepository salesOrderRepository;
    private final BusinessLinkRepository businessLinkRepository;
    // T126 Phase 1: validation dependencies for opening + new CRUD endpoints
    private final ProductTypeRepository productTypeRepository;
    private final FinishedGoodsBatchRepository finishedGoodsBatchRepository;
    // SP5: 毛利红线校验
    private final GrossMarginRedlineService grossMarginRedlineService;
    // P1 #33: 销售价 ≥ 研发预估价 跨流校验
    private final EstimatePriceCheckService estimatePriceCheckService;
    // 改价留痕 + 审批
    private final SalesPriceAdjustmentService priceAdjustmentService;
    private final ProductPackagingSpecService productPackagingSpecService;

    /** 成品列表回填仓库名; 字段注入以保持既有直接 new 的测试可用。 */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.repository.factory.FactoryWarehouseRepository factoryWarehouseRepository;

    /** Field injection keeps the controller's existing direct-construction tests stable. */
    @org.springframework.beans.factory.annotation.Autowired
    private FinishedGoodsFeedService finishedGoodsFeedService;

    @org.springframework.beans.factory.annotation.Autowired
    private WipInventoryService wipInventoryService;

    /**
     * 单位同一性走契约, 不比裸字符串 (见 {@link #sameStockUnit}).
     * {@code required = false} 与本类其它字段注入同一条纪律: 保持既有「直接 new 控制器」的用例可用。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private UnitContractService unitContractService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkflowEngineService workflowEngine;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ApprovalWorkflowService approvalWorkflowService;

    /** Sprint 5 Track C-2 — owner_type / target_type literal pinned to SalesOrder. */
    private static final String SO_ENTITY_TYPE = "SALES_ORDER";

    // ==================== 销售订单 ====================

    @PostMapping("/orders")
    @Operation(summary = "创建销售订单")
    @RequirePermission("sales:read_write")
    public ApiResponse<SalesOrder> createOrder(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody CreateSalesOrderRequest request) {
        Long userId = extractUserId(authorization);
        log.info("创建销售订单: factoryId={}, customerId={}", factoryId, request.getCustomerId());
        SalesOrder order = salesService.createSalesOrder(factoryId, request, userId);
        return ApiResponse.success("销售订单创建成功", order);
    }

    // 🔴 2026-08-22: 加 finance / procurement **只读**。
    //   消费方: 采购单列表(按销售订单备料)、发票/收款页(选订单开票)、供应链总览。
    //   它们都只是要**读**销售订单, 却被挡在 sales 之外。
    // ⛔ 只给 read, ⛔ 不给 read_write —— 建单/改单仍然只有销售能做。
    @GetMapping("/orders")
    @Operation(summary = "销售订单列表 (Bug G: ?keyword 搜索 — Rule 12.1)")
    @RequirePermission({"sales:read_write", "sales:read", "finance:read", "procurement:read"})
    public ApiResponse<PageResponse<SalesOrder>> listOrders(
            @PathVariable @NotBlank String factoryId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        // 带订单日期范围时走统一服务端搜索 (关键词 + 日期 + DataScope, 分页前由数据库过滤); 否则保持原路径
        PageResponse<SalesOrder> result = (startDate != null || endDate != null)
                ? salesService.searchSalesOrders(factoryId, null, keyword, startDate, endDate, page, size)
                : salesService.getSalesOrders(factoryId, keyword, page, size);
        return ApiResponse.success("查询成功", result);
    }

    @PostMapping("/orders/{orderId}/customer-material-receipts")
    @Operation(summary = "已停用：请从仓储统一待入库任务收货")
    @RequirePermission({"warehouse:read_write", "inventory:read_write"})
    public ApiResponse<Void> createCustomerMaterialReceipt(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody CustomerMaterialReceiptRequest request) {
        throw new BusinessException(410, "销售订单侧客供料入库入口已停用")
                .withCode("CUSTOMER_SUPPLIED_RECEIPT_WAREHOUSE_ONLY")
                .withHint("请前往仓储统一待入库任务，从 SALES_ORDER_CUSTOMER_SUPPLIED 来源任务收货");
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.finance.PendingFinishedCostService inboundCosts;

    @org.springframework.transaction.annotation.Transactional
    @PostMapping("/finished-goods/opening")
    @Operation(summary = "E2E/期初成品入库")
    @RequirePermission("sales:read_write")
    public ApiResponse<FinishedGoodsBatch> createOpeningFinishedGoods(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody OpeningFinishedGoodsRequest request) {
        Long userId = extractUserId(authorization);

        // F3: duplicate batch number validation
        finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(factoryId, request.batchNumber())
                .ifPresent(existing -> {
                    throw new BusinessException(409, "批次号 " + request.batchNumber() + " 已存在")
                            .withHint("已有批次 " + existing.getId() + ", 请修改批次号或查看");
                });

        // F9: productTypeId existence validation
        productTypeRepository.findByIdAndFactoryId(request.productTypeId(), factoryId)
                .orElseThrow(() -> new BusinessException(404, "产品类型不存在或不属于该工厂")
                        .withHint("productTypeId=" + request.productTypeId() + " 在工厂 " + factoryId + " 中未找到"));

        // 气调货入库防呆 (六扇门 "一托36放37, 对方划单"):
        // 标称数(nominalQuantity)与实收数(producedQuantity)不一致时, 必须对方划单确认,
        // 否则拒绝 — 防止仓管员凭印象记数 (fool-proof Rule 1 边界前置 + Rule 2 上下文).
        boolean hasDiscrepancy = request.nominalQuantity() != null
                && request.nominalQuantity().compareTo(request.producedQuantity()) != 0;
        if (hasDiscrepancy && !Boolean.TRUE.equals(request.counterpartyConfirmed())) {
            BigDecimal diff = request.producedQuantity().subtract(request.nominalQuantity());
            throw new BusinessException(422,
                    "气调货标称数 " + request.nominalQuantity().stripTrailingZeros().toPlainString()
                            + " 与实收数 " + request.producedQuantity().stripTrailingZeros().toPlainString()
                            + " 不一致 (差 " + diff.stripTrailingZeros().toPlainString() + "), 需对方划单确认后入库")
                    .withHint("请勾选「对方划单已确认」(counterpartyConfirmed=true) 再提交; 库存按实收数入库");
        }

        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setProductTypeId(request.productTypeId());
        batch.setBatchNumber(request.batchNumber());
        // 库存按实收数(producedQuantity)计量 — 气调货入库以实收为准 (一托实收37)
        batch.setProducedQuantity(request.producedQuantity());
        batch.setShippedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(BigDecimal.ZERO);
        batch.setUnit(request.unit());
        ProductPackagingSpecService.PackagingSelection packagingSelection =
                productPackagingSpecService.resolveOpeningSelection(
                        factoryId, request.productTypeId(), request.unit(), request.packagingSpecId());
        if (packagingSelection.spec() != null) {
            batch.setPackagingSpecId(packagingSelection.spec().getId());
            batch.setPackagingSpecName(packagingSelection.spec().getName());
            batch.setPackagingUnit(packagingSelection.spec().getPackageUnit());
            batch.setPackagingBaseUnit(packagingSelection.spec().getBaseUnit());
            batch.setPackagingFactor(packagingSelection.spec().getConversionFactor());
        }
        batch.setProductionDate(request.productionDate());
        batch.setRemark(request.remark());
        // 气调货标称/划单留痕 (null 时为普通入库, 不影响现有路径)
        batch.setNominalQuantity(request.nominalQuantity());
        batch.setCounterpartyConfirmed(request.counterpartyConfirmed());
        batch.setInboundRemark(request.inboundRemark());
        // F8: sourceType = "OPENING" so event listeners can filter bulk opening entries
        batch.setCreatedBy(userId);

        // Delegate to service (which publishes FinishedGoodsCreatedEvent with sourceType)
        FinishedGoodsBatch created = salesService.createOpeningFinishedGoodsBatch(factoryId, batch, userId);
        if (request.unitCost()!=null || request.documentRef()!=null) {
            inboundCosts.atInbound(created,request.unitCost(),request.documentRef());
        }
        return ApiResponse.success("期初成品入库成功", detachedFinishedGoods(created));
    }

    // ==================== T126 Phase 1: 成品库存 Web 闭环 ====================

    /**
     * PUT /finished-goods/{batchId} — 编辑成品批次元数据（备注/库位/过期日/成本单价）.
     * <p>⛔ producedQuantity 和 unit 不可通过此接口修改。
     */
    @PutMapping("/finished-goods/{batchId}")
    @Operation(summary = "编辑成品批次元数据 (T126 P1)",
            description = "仅允许修改 remark/storageLocation/expireDate/unitPrice。" +
                    "producedQuantity 通过 /adjust 修改；unit 不可变。")
    @RequirePermission("sales:read_write")
    public ApiResponse<FinishedGoodsBatch> editFinishedGoods(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String batchId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody EditFinishedGoodsRequest request,
            HttpServletRequest httpRequest) {
        // F1: get userId from request attribute (NOT SecurityContextHolder — it's always empty here)
        Long userId = (Long) httpRequest.getAttribute("userId");
        FinishedGoodsBatch updated = salesService.editFinishedGoodsBatch(factoryId, batchId, request, userId);
        return ApiResponse.success("编辑成功", detachedFinishedGoods(updated));
    }

    /**
     * POST /finished-goods/{batchId}/adjust — 调整成品库存数量.
     * <p>adjustmentQuantity 可正可负；调整后可用量不得为负。
     */
    @PostMapping("/finished-goods/{batchId}/adjust")
    @Operation(summary = "调整成品库存数量 (T126 P1)",
            description = "adjustmentQuantity 正数=增加，负数=减少。调整后可用量不得为负（422）。" +
                    "每次调整写一行 finished_goods_adjustment_log。")
    @RequirePermission("sales:read_write")
    public ApiResponse<FinishedGoodsBatch> adjustFinishedGoods(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String batchId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody AdjustFinishedGoodsRequest request,
            HttpServletRequest httpRequest) {
        // F1: get userId from request attribute (NOT SecurityContextHolder)
        Long userId = (Long) httpRequest.getAttribute("userId");
        FinishedGoodsBatch updated = salesService.adjustFinishedGoodsQuantity(factoryId, batchId, request, userId);
        return ApiResponse.success("调整成功", detachedFinishedGoods(updated));
    }

    /**
     * POST /finished-goods/{batchId}/void — 软删除成品批次.
     * <p>有出库、预留、抽样消耗或有效小结引用时返回 409。
     */
    @PostMapping("/finished-goods/{batchId}/void")
    @Operation(summary = "作废成品批次 (T126 P1)",
            description = "软删除（设 deleted_at）。有出库、预留、抽样消耗或有效小结引用时返回 409。" +
                    "禁止物理删除。")
    @RequirePermission("sales:read_write")
    public ApiResponse<Void> voidFinishedGoods(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String batchId,
            @RequestHeader("Authorization") String authorization,
            HttpServletRequest httpRequest) {
        // F1: get userId from request attribute (NOT SecurityContextHolder)
        Long userId = (Long) httpRequest.getAttribute("userId");
        salesService.voidFinishedGoodsBatch(factoryId, batchId, userId);
        return ApiResponse.successMessage("批次已作废");
    }

    /**
     * Sprint 4 W1 S-CUSTOMER-TAB-1 — tab 7 (销售单 by customer).
     * Paginated, newest first. Repo-backed (bypass service for minimal blast radius).
     */
    @GetMapping("/orders/by-customer")
    @com.cretas.aims.annotation.DataScope("created_by")
    @Operation(summary = "客户档案 360° tab 7 销售单 by customer")
    @RequirePermission({"sales:read_write", "sales:read"})
    public ApiResponse<PageResponse<SalesOrder>> listOrdersByCustomer(
            @PathVariable @NotBlank String factoryId,
            @RequestParam @NotBlank String customerId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size, 200));
        var pageable = org.springframework.data.domain.PageRequest.of(safePage - 1, safeSize);
        var scope = com.cretas.aims.security.DataScopeContext.current();
        var p = scope != null && scope.isFiltered()
                ? salesOrderRepository.findByFactoryIdAndCustomerIdAndCreatedByInOrderByCreatedAtDesc(
                    factoryId, customerId, dataScopeResolver.resolveCreatedByChain(scope), pageable)
                : salesOrderRepository.findByFactoryIdAndCustomerIdOrderByCreatedAtDesc(factoryId, customerId, pageable);
        var result = PageResponse.of(p.getContent(), safePage, safeSize, p.getTotalElements());
        return ApiResponse.success("查询成功", result);
    }

    /**
     * One lightweight read gives the create-order picker inventory totals for all sellable
     * finished and semi-finished products. Missing products intentionally mean zero stock.
     */
    @GetMapping("/product-inventory-summary")
    @Operation(summary = "销售选品可用库存汇总")
    @RequirePermission({"sales:read_write", "sales:read"})
    public ApiResponse<List<SalesProductInventorySummaryDTO>> productInventorySummary(
            @PathVariable @NotBlank String factoryId) {
        Map<String, SalesProductInventorySummaryDTO> totals = new LinkedHashMap<>();
        for (FinishedGoodsStockItem row : finishedGoodsFeedService.listAvailableForFeed(factoryId, null)) {
            mergeProductInventory(
                    factoryId, totals, row.getProductTypeId(), row.getAvailableQuantity(), row.getUnit());
        }
        for (WipRowDTO row : wipInventoryService.listWipByFactory(factoryId, null, null)) {
            mergeProductInventory(
                    factoryId, totals, row.getProductTypeId(), row.getAvailableQuantity(), row.getUnit());
        }
        return ApiResponse.success("查询成功", new ArrayList<>(totals.values()));
    }

    private void mergeProductInventory(
            String factoryId,
            Map<String, SalesProductInventorySummaryDTO> totals,
            String productTypeId,
            BigDecimal availableQuantity,
            String unit) {
        if (productTypeId == null || productTypeId.isBlank() || availableQuantity == null
                || availableQuantity.signum() <= 0) {
            return;
        }
        totals.compute(productTypeId, (ignored, existing) -> {
            if (existing == null) {
                return SalesProductInventorySummaryDTO.builder()
                        .productTypeId(productTypeId)
                        .availableQuantity(availableQuantity)
                        .unit(unit)
                        .build();
            }
            if (sameStockUnit(factoryId, existing.getUnit(), unit)) {
                existing.setAvailableQuantity(existing.getAvailableQuantity().add(availableQuantity));
            }
            return existing;
        });
    }

    /**
     * 同一个单位的两种写法必须能合并 —— 与 {@code TransferServiceImpl#sameTransferUnit} 同一口径。
     *
     * <p>这里曾是 {@code Objects.equals(existing.getUnit(), unit)} 的裸字符串比较。成品批次那侧
     * 与 WIP 那侧的单位来自不同录入路径, 同一个单位一边存英文码一边存中文名是常态
     * (LIUSHANMEN 2026-07-30 事故的形状: 调拨把「只」存成 {@code pcs}, 报工按字面比较看不见整批货)。
     * 判不等的后果在这个接口上是<b>静默丢量</b>: 选品弹窗里这个产品的可用库存少算一整段。
     *
     * <p>⛔ 不用 {@code areEquivalent}: 它只比 {@code normalize().code()}, 会把「只/个/件」合并成
     * 一个数, 等于替工厂断定「一只 = 一件」。#1976 已就此定案, 所以走 {@code storageUnit}:
     * 「箱 ≡ case」这类单一中文写法归一到同一字面, 而「只/个/件」命中「同码多中文写法」规则
     * 各自保留字面, 仍判不等。
     *
     * <p>契约服务缺失时(直接 new 出来的控制器用例)回落字面比较 —— 与注入前的旧行为一致。
     */
    private boolean sameStockUnit(String factoryId, String left, String right) {
        if (java.util.Objects.equals(left, right)) {
            return true;
        }
        if (left == null || right == null || unitContractService == null) {
            return false;
        }
        String l = unitContractService.storageUnit(factoryId, left);
        String r = unitContractService.storageUnit(factoryId, right);
        return l != null && !l.isBlank() && l.equals(r);
    }

    /**
     * Sprint 5 Track C-2 (G12-1 inline link counter): batch-fetch BusinessLink
     * counts for a list of SO ids. Frontend calls this after rendering the
     * order list to draw the inline {@code 链:N} chip without N+1 queries.
     *
     * <p>Source: Round 12 §B.6 X2 — HJ 销售单 list 行内 link counter.
     * Sprint 5 plan §C item C-2 (P1 4d → MVP).
     *
     * <p>POST chosen over GET because the {@code orderIds} list can exceed
     * URL-length safe limits (200+ rows × 36-char UUIDs).
     *
     * @param orderIds list of SalesOrder.id values (size capped at 500 to
     *                 bound a single SQL IN-clause; caller paginates if more).
     * @return one DTO per id requested; absent counts default to zero.
     */
    @PostMapping("/orders/link-counts")
    @Operation(summary = "批量查询销售单 BusinessLink 计数 (inline link counter)")
    @RequirePermission({"sales:read_write", "sales:read"})
    public ApiResponse<List<SalesOrderLinkCountsDTO>> getOrderLinkCounts(
            @PathVariable @NotBlank String factoryId,
            @RequestBody @Valid OrderLinkCountsRequest request) {
        java.util.List<String> ids = request.getOrderIds() == null
                ? java.util.Collections.emptyList()
                : request.getOrderIds();
        if (ids.isEmpty()) {
            return ApiResponse.success("查询成功", java.util.Collections.emptyList());
        }
        if (ids.size() > 500) {
            throw new BusinessException(400, "orderIds size > 500, 请分页查询");
        }

        // Batch query — one round-trip per direction, no N+1.
        java.util.Map<String, Long> outbound = new java.util.HashMap<>();
        for (Object[] row : businessLinkRepository.countOutboundByOwners(factoryId, SO_ENTITY_TYPE, ids)) {
            outbound.put((String) row[0], ((Number) row[1]).longValue());
        }
        java.util.Map<String, Long> inbound = new java.util.HashMap<>();
        for (Object[] row : businessLinkRepository.countInboundByTargets(factoryId, SO_ENTITY_TYPE, ids)) {
            inbound.put((String) row[0], ((Number) row[1]).longValue());
        }

        java.util.List<SalesOrderLinkCountsDTO> result = new java.util.ArrayList<>(ids.size());
        for (String id : ids) {
            result.add(SalesOrderLinkCountsDTO.builder()
                    .orderId(id)
                    .outboundLinkCount(outbound.getOrDefault(id, 0L))
                    .inboundLinkCount(inbound.getOrDefault(id, 0L))
                    .build());
        }
        return ApiResponse.success("查询成功", result);
    }

    /** Request body for {@link #getOrderLinkCounts}. */
    @lombok.Data
    public static class OrderLinkCountsRequest {
        @jakarta.validation.constraints.NotNull
        private java.util.List<String> orderIds;
    }

    @GetMapping("/orders/by-status")
    @Operation(summary = "按状态查询销售订单")
    // 财务待审页只读消费 PENDING_FINANCE_REVIEW。finance:read 只放过本端点的第一道
    // OR 权限闸；下方 FINANCE_REVIEW_VIEW_PERMISSION 仍会对敏感状态做独立角色校验。
    // 创建、修改、提交和审批销售单的 read_write 权限均未扩大。
    @RequirePermission({"sales:read_write", "sales:read", "finance:read"})
    public ApiResponse<PageResponse<SalesOrder>> listOrdersByStatus(
            @PathVariable @NotBlank String factoryId,
            @RequestParam SalesOrderStatus status,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestHeader("Authorization") String authorization) {
        // Issue #736 sister-sweep (2026-05-17): sales orders 也有 PENDING_FINANCE_REVIEW 工作流
        // (SalesController:135 submit-for-review → status). viewer 不应看到该 list.
        if (status == SalesOrderStatus.PENDING_FINANCE_REVIEW) {
            User currentUser = resolveCurrentUser(authorization, factoryId);
            boolean canViewFinanceReview = currentUser != null
                    && permissionService.hasPermission(currentUser,
                            com.cretas.aims.service.impl.PermissionServiceImpl.FINANCE_REVIEW_VIEW_PERMISSION);
            if (!canViewFinanceReview) {
                log.warn("RBAC reject (#736): user={} role={} 无 finance_review 权限, "
                        + "sales status=PENDING_FINANCE_REVIEW 拒绝访问",
                        currentUser != null ? currentUser.getUsername() : "<null>",
                        currentUser != null ? currentUser.getRole() : "<null>");
                throw new BusinessException(403, "无权查看待财审销售单");
            }
        }
        // 与 AI 工具同一个方法: 状态在数据库里过滤并按 DataScope 收窄 (以前这个接口不收窄, SELF 角色看到全厂该状态的单)
        PageResponse<SalesOrder> result = salesService.searchSalesOrders(factoryId, status, keyword, startDate, endDate, page, size);
        return ApiResponse.success("查询成功", result);
    }

    private User resolveCurrentUser(String authorization, String factoryId) {
        if (authorization == null) return null;
        try {
            String token = TokenUtils.extractToken(authorization);
            if (token == null) return null;
            Long uid = mobileService.getUserFromToken(token).getId();
            if (uid == null) return null;
            var actor = com.cretas.aims.security.AuthenticatedActor.fromCurrentExecution().orElse(null);
            if (actor == null || actor.type() != com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER
                    || !uid.equals(actor.id()) || factoryId == null || !factoryId.equals(actor.factoryId())) return null;
            return userRepository.findByIdAndFactoryId(uid, factoryId).orElse(null);
        } catch (Exception e) {
            log.warn("resolveCurrentUser failed: {}", e.getMessage());
            return null;
        }
    }

    @PutMapping("/orders/{orderId}")
    @Operation(summary = "更新销售订单", description = "DRAFT 或财务驳回状态可编辑；履约中订单不可编辑")
    @RequirePermission("sales:read_write")
    public ApiResponse<SalesOrder> updateOrder(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId,
            @Valid @RequestBody UpdateSalesOrderRequest request) {
        log.info("更新销售订单: factoryId={}, orderId={}", factoryId, orderId);
        SalesOrder order = salesService.updateSalesOrder(factoryId, orderId, request);
        return ApiResponse.success("销售订单更新成功", order);
    }

    @GetMapping("/orders/{orderId}")
    @Operation(summary = "销售订单详情")
    // 🔴 2026-08-22: 加 finance:read —— 财务对账要看**这一张**订单的明细。
    //
    // ▎owner 定的形状: 「导航栏里只能看到财务自己的内容, 但要让财务看到订单详情,
    //   又不能让他直接跨模块去看」⇒ **「读得到」与「进得去菜单」必须拆开**。
    //   财务侧已砍掉 sales/procurement 模块(V20261030_14) ⇒ 侧边栏没有那两组、
    //   路由守卫也进不去他们的页面; 只有财务页内的**只读速览抽屉**
    //   (views/finance/components/OrderPeekDrawer.vue, ⛔ 不注册任何路由)会调这里。
    //
    // ⛔ 只给 read: 建单/改单/删单仍然只有对方模块能做(本类其余方法未动)。
    // ⚠️ 金额另有价格闸(PRICE_VIEW_ROLES)约束, 本改动不绕过它。
    // ⚠️ **列表端点已经含 finance, 但详情端点不含** —— 两者要求不一致,
    //    而漂移扫描器把 /orders/{id} 和 /orders 归成同一个键(花括号被剥),
    //    所以这一处它报不出来。差点建出一个必然 403 的抽屉。
    @RequirePermission({"sales:read_write", "sales:read", "finance:read"})
    public ApiResponse<SalesOrder> getOrder(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId) {
        SalesOrder order = salesService.getSalesOrderById(factoryId, orderId);
        return ApiResponse.success("查询成功", order);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.OssService ossService;

    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.security.AttachmentRecordReadAccess attachmentRecordReadAccess;

    @GetMapping("/orders/{orderId}/contract/download-url")
    @RequirePermission({"sales:read_write", "sales:read", "finance:read"})
    public org.springframework.http.ResponseEntity<ApiResponse<Map<String, String>>> contractDownloadUrl(
            @PathVariable String factoryId, @PathVariable String orderId) {
        String stored = salesService.getSalesOrderById(factoryId, orderId).getContractFileUrl();
        String url = ossService.signBusinessRead(factoryId, stored, "files/contracts", "images/contracts");
        return org.springframework.http.ResponseEntity.ok()
                .cacheControl(org.springframework.http.CacheControl.noStore())
                .body(ApiResponse.success(Map.of("url", url)));
    }

    @GetMapping("/orders/{orderId}/creator")
    @RequirePermission({"sales:read_write", "sales:read", "finance:read"})
    public ApiResponse<String> getOrderCreator(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId) {
        SalesOrder order = salesService.getSalesOrderById(factoryId, orderId);
        String name = FactoryUserNames.findFullName(userRepository, factoryId, order.getCreatedBy());
        return ApiResponse.success("查询成功", name);
    }

    @GetMapping("/orders/{orderId}/reservations")
    @Operation(summary = "销售订单当前生效的成品预留批次（只读）")
    @RequirePermission({"sales:read_write", "sales:read"})
    public ApiResponse<List<SalesOrderReservationDTO>> getOrderReservations(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId) {
        return ApiResponse.success("查询成功", salesService.getActiveReservations(factoryId, orderId));
    }

    @GetMapping("/orders/{orderId}/approval-progress")
    @Operation(summary = "销售订单 OA 审批进度（只读）")
    @RequirePermission({"sales:read_write", "sales:read"})
    public ApiResponse<Map<String, Object>> getApprovalProgress(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId) {
        salesService.getSalesOrderById(factoryId, orderId);
        if (workflowEngine == null) {
            return ApiResponse.success(Map.of(
                    "hasInstance", false,
                    "message", "OA 审批服务不可用"));
        }
        Optional<ApprovalWorkflowInstance> found = workflowEngine.getLatestInstance(
                factoryId, "SALES_ORDER", orderId);
        if (found.isEmpty()) {
            return ApiResponse.success(Map.of(
                    "hasInstance", false,
                    "message", "尚未创建 OA 审批实例"));
        }

        ApprovalWorkflowInstance instance = found.get();
        List<String> currentNodeIds = instance.getCurrentNodeIds() == null
                ? List.of() : instance.getCurrentNodeIds();
        List<String> nodeNames = new ArrayList<>();
        Set<String> roles = new LinkedHashSet<>();
        if (approvalWorkflowService != null) {
            approvalWorkflowService.getById(factoryId, instance.getWorkflowId()).ifPresent(workflow -> {
                Map<String, ApprovalWorkflowNode> nodes = new java.util.HashMap<>();
                for (ApprovalWorkflowNode node : approvalWorkflowService.deserializeNodes(workflow.getNodesJson())) {
                    nodes.put(node.getId(), node);
                }
                for (String nodeId : currentNodeIds) {
                    ApprovalWorkflowNode node = nodes.get(nodeId);
                    nodeNames.add(node == null || node.getLabel() == null ? nodeId : node.getLabel());
                    if (node != null && node.getConfig() != null) {
                        Object configured = node.getConfig().get("approverRoles");
                        if (configured instanceof Iterable<?> iterable) {
                            iterable.forEach(value -> roles.add(String.valueOf(value)));
                        }
                    }
                }
            });
        }

        Set<String> assignees = new LinkedHashSet<>();
        for (String role : roles) {
            userRepository.findByFactoryIdAndRoleCode(factoryId, role).stream()
                    .filter(user -> Boolean.TRUE.equals(user.getIsActive()))
                    .map(User::getUsername)
                    .filter(java.util.Objects::nonNull)
                    .forEach(assignees::add);
        }
        long stayMinutes = instance.getInitiatedAt() == null
                ? 0L
                : Math.max(0L, Duration.between(instance.getInitiatedAt(), LocalDateTime.now()).toMinutes());
        Map<String, Object> progress = new java.util.LinkedHashMap<>();
        progress.put("hasInstance", true);
        progress.put("instanceId", instance.getId());
        progress.put("workflowId", instance.getWorkflowId());
        progress.put("status", instance.getStatus().name());
        progress.put("currentNodeIds", currentNodeIds);
        progress.put("currentNodeNames", nodeNames);
        progress.put("approverRoles", roles);
        progress.put("assignees", assignees);
        progress.put("initiatedBy", instance.getInitiatedBy());
        progress.put("initiatedAt", instance.getInitiatedAt());
        progress.put("completedAt", instance.getCompletedAt());
        progress.put("stayMinutes", stayMinutes);
        progress.put("deepLink", "/workflow/my-created?instanceId=" + instance.getId());
        return ApiResponse.success(progress);
    }

    @PostMapping("/orders/{orderId}/items/{itemId}/repair-source-warehouse")
    @Operation(summary = "幂等补齐历史销售订单行来源仓",
            description = "只允许填充缺失值；相同值重放不写入，不同既有值拒绝覆盖")
    @RequirePermission("sales:read_write")
    public ApiResponse<SalesOrderItem> repairOrderItemSourceWarehouse(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId,
            @PathVariable @NotNull Long itemId,
            @Valid @RequestBody RepairSalesOrderItemSourceWarehouseRequest request) {
        SalesOrderItem item = salesService.repairMissingSourceWarehouse(
                factoryId, orderId, itemId, request.sourceWarehouseCode());
        return ApiResponse.success("来源仓库已补齐", item);
    }

    @GetMapping("/orders/{orderId}/formulas")
    @Operation(summary = "计算销售订单公式 (如税率分组求和)")
    @RequirePermission({"sales:read_write", "sales:read"})
    public ApiResponse<Map<String, Object>> getOrderFormulas(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId) {
        salesService.getSalesOrderById(factoryId, orderId);
        Map<String, Object> formulas = salesService.computeOrderFormulas(factoryId, orderId);
        return ApiResponse.success("公式计算完成", formulas);
    }

    @PostMapping("/orders/{orderId}/confirm")
    @Operation(summary = "确认销售订单")
    @RequirePermission("sales:read_write")
    public ApiResponse<SalesOrder> confirmOrder(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId,
            @RequestHeader("Authorization") String authorization) {
        Long initiatorUserId = extractUserId(authorization);
        SalesOrder order = salesService.confirmOrder(factoryId, orderId, initiatorUserId);
        return ApiResponse.success("销售订单已确认", order);
    }

    @GetMapping("/orders/cancel-policy")
    @Operation(summary = "当前用户能否取消财务已批准的销售订单 (本厂开关 + 权限)")
    @RequirePermission({"sales:read_write", "sales:read", "finance:read", "procurement:read",
            com.cretas.aims.service.PermissionService.SALES_ORDER_CANCEL_APPROVED_PERMISSION})
    public ApiResponse<java.util.Map<String, Object>> cancelPolicy(
            @PathVariable @NotBlank String factoryId,
            HttpServletRequest httpRequest) {
        Long userId = (Long) httpRequest.getAttribute("userId");
        return ApiResponse.success("获取成功",
                java.util.Map.of("canCancelApproved", salesService.mayCancelApprovedOrders(factoryId, userId)));
    }

    @PostMapping("/orders/{orderId}/cancel")
    @Operation(summary = "取消销售订单")
    // 任一即可: 销售写权限, 或「取消已批准销售单」权限 (厂长默认有, 工厂可给别的岗位)。后者没有销售写权限时,
    // 服务层只放行财务已批准的单 (SalesServiceImpl#cancelOrder → requireSalesWriteForOrdinaryCancel)。
    @RequirePermission({"sales:read_write", com.cretas.aims.service.PermissionService.SALES_ORDER_CANCEL_APPROVED_PERMISSION})
    public ApiResponse<SalesOrder> cancelOrder(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId,
            // E-FP-2 (fool-proof Rule 3): 取消原因 — 前端 el-select 标准原因 (客户撤单/原料缺货/
            // 质量问题/排程冲突/价格分歧/其他)。required=false 以保持向后兼容 (旧调用方不传).
            @RequestParam(required = false) String reason,
            HttpServletRequest httpRequest) {
        // 财务已批准的订单: 本厂开了「批准后可取消」时按操作人权限判 (sales.permission.cancel_approved_order)
        Long userId = (Long) httpRequest.getAttribute("userId");
        SalesOrder order = salesService.cancelOrder(factoryId, orderId, reason, userId);
        String summary = salesService.lastCancelSummary();
        return ApiResponse.success(summary != null ? summary : "销售订单已取消", order);
    }

    /**
     * POST /orders/{orderId}/close-short-shipment — 短交结案 (2026-09-04 owner 拍板).
     *
     * <p>PARTIAL_DELIVERED → SHORT_CLOSED: 剩余数量经确认不再发货, 显式关闭。
     * 权限与「取消订单」同闸 —— {@code sales:read_write} 目前只授予 sales_manager 角色
     * (见 PermissionServiceImpl), 对应 brief 里的「sales manager roles」。
     */
    @PostMapping("/orders/{orderId}/close-short-shipment")
    @Operation(summary = "短交结案 (PARTIAL_DELIVERED → SHORT_CLOSED, 剩余数量不再发货)")
    @RequirePermission("sales:read_write")
    public ApiResponse<SalesOrder> closeShortShipment(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId,
            @RequestHeader("Authorization") String authorization,
            // required=false (与 @Valid 并存): 已 SHORT_CLOSED 的订单重放是幂等直接返回,
            // 不该因为漏了 body 就先被 Spring 400 拦掉 —— 校验交给下面 service 层的业务判定
            // (SALES_SHORT_CLOSE_REASON_REQUIRED, 消息更具体)。真正提交时仍走 @Valid 校验
            // notes ≤ 500 字, 与采购侧 ClosePurchaseReceivingTaskRequest 同一道防线。
            @Valid @RequestBody(required = false)
            com.cretas.aims.dto.inventory.CloseShortShipmentRequest request) {
        Long userId = extractUserId(authorization);
        SalesOrder order = salesService.closeShortShipment(factoryId, orderId, request, userId);
        return ApiResponse.success("订单已按短交结案", order);
    }

    /**
     * T129: 撤销销售订单 (软删除).
     * DRAFT 或 FINANCE_REJECTED 状态可撤销；已进入履约的其它状态返回 409。
     * factoryId 隔离 + sales:read_write 权限校验。
     */
    @DeleteMapping("/orders/{orderId}")
    @Operation(summary = "撤销销售订单 (软删除, 草稿/财务驳回)")
    @RequirePermission("sales:read_write")
    public ApiResponse<Void> deleteDraftOrder(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId,
            @RequestHeader("Authorization") String authorization) {
        Long userId = extractUserId(authorization);
        log.info("撤销销售订单: factoryId={}, orderId={}", factoryId, orderId);
        salesService.deleteDraftOrRejected(factoryId, orderId, userId);
        return ApiResponse.success("删除成功", null);
    }

    /**
     * 复制销售订单 — #860 follow-up.
     * 基于现有订单创建新草稿, 复制客户/品项/价格, 不复制审批/发货/收款状态.
     */
    @PostMapping("/orders/{orderId}/copy")
    @Operation(summary = "复制销售订单 (创建新草稿)")
    @RequirePermission("sales:read_write")
    public ApiResponse<SalesOrder> copyOrder(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId,
            @RequestHeader("Authorization") String authorization) {
        Long userId = extractUserId(authorization);
        log.info("复制销售订单: factoryId={}, sourceOrderId={}", factoryId, orderId);
        SalesOrder order = salesService.copySalesOrder(factoryId, orderId, userId);
        return ApiResponse.success("销售订单已复制为新草稿", order);
    }

    // ==================== 财务审核 ====================

    @PostMapping("/orders/{orderId}/submit-for-review")
    @Operation(summary = "提交财务审核", description = "CONFIRMED -> PENDING_FINANCE_REVIEW")
    @RequirePermission("sales:read_write")
    public ApiResponse<SalesOrder> submitForFinanceReview(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId,
            @RequestHeader("Authorization") String authorization) {
        Long initiatorUserId = extractUserId(authorization);
        SalesOrder order = salesService.submitForFinanceReview(factoryId, orderId, initiatorUserId);
        return ApiResponse.success("销售订单已提交财务审核", order);
    }

    @PostMapping("/orders/{orderId}/finance-approve")
    @Operation(summary = "财务审核通过", description = "PENDING_FINANCE_REVIEW -> FINANCE_APPROVED, 触发供应链联动")
    @RequirePermission({"finance:read_write", "sales:read_write"})
    public ApiResponse<SalesOrder> financeApproveOrder(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId,
            @RequestHeader("Authorization") String authorization,
            // R38 BUG-4 fix: DynamicModulePage transitions 不发 body, 改 required=false 接受空 POST
            @RequestBody(required = false) FinanceReviewRequest request) {
        Long reviewerId = extractUserId(authorization);
        String notes = request != null ? request.getNotes() : null;
        java.math.BigDecimal estimatedCost = request != null ? request.getEstimatedCost() : null;
        SalesOrder order = salesService.financeApproveOrder(
                factoryId, orderId, notes, estimatedCost, reviewerId);
        return ApiResponse.success("销售订单财务审核通过", order);
    }

    @PostMapping("/orders/{orderId}/finance-reject")
    @Operation(summary = "财务审核驳回", description = "PENDING_FINANCE_REVIEW -> FINANCE_REJECTED")
    @RequirePermission({"finance:read_write", "sales:read_write"})
    public ApiResponse<SalesOrder> financeRejectOrder(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId,
            @RequestHeader("Authorization") String authorization,
            // R38 BUG-4 fix: DynamicModulePage transitions 不发 body
            @RequestBody(required = false) FinanceReviewRequest request) {
        Long reviewerId = extractUserId(authorization);
        String notes = request != null ? request.getNotes() : null;
        // #818 fix (2026-05-17): mirror PR #704 Purchase fix — 驳回必须填写原因,
        // 拒绝 null / 空字符串 / 纯空白 notes.
        if (notes == null || notes.trim().isEmpty()) {
            throw new BusinessException(400, "驳回必须填写原因 (notes 不能为空)");
        }
        SalesOrder order = salesService.financeRejectOrder(factoryId, orderId, notes, reviewerId);
        return ApiResponse.success("销售订单财务审核已驳回", order);
    }

    @GetMapping("/orders/{orderId}/cost-breakdown")
    @Operation(summary = "财务成本核算",
            description = "Sprint4-H F-AR-1: BOM 标准成本 + 预估成本 + 实际成本 + 利润对比")
    @RequirePermission({"finance:read_write", "finance:read", "sales:read_write"})
    public ApiResponse<FinanceCostBreakdown> getOrderCostBreakdown(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId) {
        FinanceCostBreakdown breakdown = salesService.getOrderCostBreakdown(factoryId, orderId);
        return ApiResponse.success("查询成功", breakdown);
    }

    @GetMapping("/orders/{orderId}/multi-stage-cost")
    @Operation(summary = "六扇门多段生产成本逐段分配",
            description = "回溯成品←半成品←原料链, 逐段拆 料/人工/制费 + 半成品 unitCost 逐段累积 + 每盒贡献; "
                    + "契合两点报工 (无逐道工序数据), 人工登下一期时诚实 null")
    @RequirePermission({"finance:read_write", "finance:read", "sales:read_write"})
    public ApiResponse<com.cretas.aims.dto.inventory.MultiStageCostBreakdown> getOrderMultiStageCost(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId) {
        com.cretas.aims.dto.inventory.MultiStageCostBreakdown breakdown =
                salesService.getOrderMultiStageCost(factoryId, orderId);
        return ApiResponse.success("查询成功", breakdown);
    }

    /**
     * B3 售价趋势 — 财审辅助决策.
     *
     * <p>返回该产品最近 N 笔成交销售订单的行级单价，
     * 供财务审核人员快速判断本单售价是否偏离历史水平。
     *
     * @param productTypeId 产品类型 ID (query param)
     * @param limit         最多返回条数，默认 10，最大 20
     */
    @GetMapping("/orders/price-trend")
    @Operation(summary = "产品售价趋势 (B3 财审辅助)",
            description = "返回该产品最近 N 笔成交单价，供财务审核对比判断本单价格是否异常")
    @RequirePermission({"finance:read_write", "finance:read", "sales:read_write"})
    public ApiResponse<java.util.List<com.cretas.aims.dto.inventory.SalesPriceTrendDTO>> getProductPriceTrend(
            @PathVariable @NotBlank String factoryId,
            @RequestParam @NotBlank String productTypeId,
            @RequestParam(defaultValue = "10") int limit) {
        var trend = salesService.getProductPriceTrend(factoryId, productTypeId, limit);
        return ApiResponse.success("查询成功", trend);
    }

    // ==================== 发货/出库 ====================

    @PostMapping("/deliveries")
    @Operation(summary = "创建发货单")
    @RequirePermission("sales:read_write")
    public ApiResponse<SalesDeliveryRecord> createDelivery(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody CreateDeliveryRequest request) {
        Long userId = extractUserId(authorization);
        log.info("创建发货单: factoryId={}, customerId={}", factoryId, request.getCustomerId());
        SalesDeliveryRecord record = salesService.createDeliveryRecord(factoryId, request, userId);
        return ApiResponse.success("发货单创建成功", SalesDeliveryResponseCopies.record(record));
    }

    @GetMapping("/deliveries")
    @Operation(summary = "发货单列表")
    @RequirePermission({"sales:read_write", "sales:read"})
    public ApiResponse<PageResponse<SalesDeliveryRecord>> listDeliveries(
            @PathVariable @NotBlank String factoryId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String orderNumber,
            @RequestParam(required = false) com.cretas.aims.entity.enums.SalesDeliveryStatus status,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate fromDate,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate toDate,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        boolean filtered = (keyword != null && !keyword.isBlank()) || (orderNumber != null && !orderNumber.isBlank())
                || status != null || fromDate != null || toDate != null;
        PageResponse<SalesDeliveryRecord> result = filtered
                ? salesDeliverySearchService.search(factoryId, keyword, orderNumber, status, fromDate, toDate, page, size)
                : salesService.getDeliveryRecords(factoryId, page, size);
        return ApiResponse.success("查询成功", SalesDeliveryResponseCopies.page(factoryId, productTypeRepository, result));
    }

    /**
     * 权限 (2026-08-17 修正): 加 {@code warehouse:read_write / warehouse:read}
     * (OR-语义, requireAll 保持 false) —— 仓库侧发货确认流程 (Issue #740) 的详情页
     * (RN {@code warehouseDeliveryApiClient.getDeliveryDetail} → 本接口, 无对应仓库端
     * 只读接口) 只挂了 sales:* 权限, 仓库员在待确认列表 (warehouse:read) 能看见发货单,
     * 点进详情却 403 —— 而这个功能本来就是为仓库侧建的。只放宽这一个只读端点, 不放宽
     * 整个销售模块 (不给 warehouse_worker 加 sales:read)。
     */
    @GetMapping("/deliveries/{deliveryId}")
    @Operation(summary = "发货单详情")
    @RequirePermission({"sales:read_write", "sales:read", "warehouse:read_write", "warehouse:read"})
    public ApiResponse<SalesDeliveryRecord> getDelivery(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String deliveryId) {
        SalesDeliveryRecord record = salesService.getDeliveryRecordById(factoryId, deliveryId);
        return ApiResponse.success("查询成功", SalesDeliveryResponseCopies.namedRecord(factoryId, productTypeRepository, record));
    }

    @GetMapping("/deliveries/{deliveryId}/signature-photos/{index}/download-url")
    @RequirePermission({"sales:read_write", "sales:read"})
    public org.springframework.http.ResponseEntity<ApiResponse<Map<String, String>>> signaturePhotoDownloadUrl(
            @PathVariable String factoryId, @PathVariable String deliveryId, @PathVariable int index) {
        SalesDeliveryRecord record = salesService.getDeliveryRecordById(factoryId, deliveryId);
        attachmentRecordReadAccess.requireShipment(factoryId, record);
        var missing = new BusinessException(404, com.cretas.aims.i18n.ErrorMessages.text("oss.readNotFound"));
        if (record.getSignaturePhotoUrls() == null) throw missing;
        com.fasterxml.jackson.databind.JsonNode photos;
        try {
            photos = new com.fasterxml.jackson.databind.ObjectMapper().readTree(record.getSignaturePhotoUrls());
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw missing;
        }
        if (photos == null || !photos.isArray() || index < 0 || index >= photos.size()) throw missing;
        String url = ossService.signBusinessRead(factoryId, photos.path(index).textValue(), "images/signatures");
        return org.springframework.http.ResponseEntity.ok()
                .cacheControl(org.springframework.http.CacheControl.noStore())
                .body(ApiResponse.success(Map.of("url", url)));
    }

    @PostMapping("/deliveries/{deliveryId}/ship")
    @Operation(summary = "已停用：发货确认只能由仓库执行")
    @RequirePermission("sales:read_write")
    public ApiResponse<SalesDeliveryRecord> shipDelivery(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String deliveryId,
            @RequestHeader("Authorization") String authorization) {
        throw new BusinessException(410, "销售侧直接发货入口已停用")
                .withCode("SALES_DELIVERY_WAREHOUSE_ONLY")
                .withHint("请前往仓储管理 → 出货管理，由仓管核对实发数量并确认出库");
    }

    @PostMapping("/deliveries/{deliveryId}/delivered")
    @Operation(summary = "签收确认")
    @RequirePermission("sales:read_write")
    public ApiResponse<SalesDeliveryRecord> confirmDelivered(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String deliveryId) {
        SalesDeliveryRecord record = salesService.confirmDelivered(factoryId, deliveryId);
        return ApiResponse.success("签收确认成功", SalesDeliveryResponseCopies.record(record));
    }

    @PostMapping("/deliveries/{deliveryId}/signature")
    @Operation(summary = "上传签收凭证 (P0-NEW-1 — 客户原话 2807s)")
    @RequirePermission("sales:read_write")
    public ApiResponse<SalesDeliveryRecord> uploadSignature(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String deliveryId,
            @Valid @RequestBody SignatureUploadRequest request) {
        log.info("上传签收凭证: factoryId={}, deliveryId={}, 照片数={}",
                factoryId, deliveryId,
                request.getPhotoUrls() == null ? 0 : request.getPhotoUrls().size());
        SalesDeliveryRecord record = salesService.uploadDeliverySignature(
                factoryId, deliveryId,
                request.getPhotoUrls(), request.getSignedByName(), request.getRemark());
        return ApiResponse.success("签收凭证已保存", SalesDeliveryResponseCopies.record(record));
    }

    @GetMapping("/deliveries/by-order/{orderId}")
    @Operation(summary = "按销售订单查询发货记录")
    @RequirePermission({"sales:read_write", "sales:read"})
    public ApiResponse<List<SalesDeliveryRecord>> getDeliveriesByOrder(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId) {
        List<SalesDeliveryRecord> records = salesService.getDeliveryRecordsByOrder(factoryId, orderId);
        return ApiResponse.success("查询成功", SalesDeliveryResponseCopies.namedRecords(factoryId, productTypeRepository, records));
    }

    // ==================== 成品库存 ====================

    // 🔴 2026-08-22: 加 quality。质检的**报废**页要挑一个成品批次来报废,
    //   而这个列表只给 sales|inventory ⇒ 6 个质检/车间角色看得见、点下去必 403。
    // Prices are filtered by the existing price-view policy on detached response copies.
    // Reading inventory must not change source entities or expose prices to read-only roles.
    @GetMapping("/finished-goods")
    @Operation(summary = "成品库存列表")
    @RequirePermission({"sales:read_write", "sales:read", "inventory:read", "quality:read", "quality:read_write"})
    public ApiResponse<PageResponse<FinishedGoodsBatch>> listFinishedGoods(
            @PathVariable @NotBlank String factoryId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        PageResponse<FinishedGoodsBatch> result = salesService.getFinishedGoodsBatches(factoryId, page, size);
        var detached = detachedFinishedGoodsPage(factoryId, result);
        return com.cretas.aims.controller.FinishedGoodsFeedback.stock(ApiResponse.success("查询成功", detached),
                detached == null ? null : detached.getContent());
    }

    @GetMapping("/finished-goods/available")
    @Operation(summary = "查询可用成品批次（按产品 + 可选 sourceWarehouseCode）")
    @RequirePermission({"sales:read_write", "sales:read", "inventory:read"})
    public ApiResponse<List<FinishedGoodsBatch>> getAvailableBatches(
            @PathVariable @NotBlank String factoryId,
            @RequestParam @NotBlank String productTypeId,
            @RequestParam(required = false) String sourceWarehouseCode) {
        // T4-D5 #572 Phase B-1: sourceWarehouseCode 可选; null/空时回落 WH-LOG (D5 默认).
        List<FinishedGoodsBatch> batches = salesService.getAvailableBatches(
                factoryId, productTypeId, sourceWarehouseCode);
        return ApiResponse.success("查询成功", detachedFinishedGoodsList(batches));
    }

    private PageResponse<FinishedGoodsBatch> detachedFinishedGoodsPage(
            String factoryId,
            PageResponse<FinishedGoodsBatch> source) {
        if (source == null) {
            return null;
        }
        PageResponse<FinishedGoodsBatch> copy = new PageResponse<>();
        copy.setContent(detachedFinishedGoodsList(factoryId, source.getContent()));
        copy.setPage(source.getPage());
        copy.setCurrentPage(source.getCurrentPage());
        copy.setSize(source.getSize());
        copy.setTotalElements(source.getTotalElements());
        copy.setTotalPages(source.getTotalPages());
        copy.setFirst(source.getFirst());
        copy.setLast(source.getLast());
        return copy;
    }

    private List<FinishedGoodsBatch> detachedFinishedGoodsList(List<FinishedGoodsBatch> source) {
        if (source == null) {
            return null;
        }
        return source.stream().map(this::detachedFinishedGoods).toList();
    }

    private List<FinishedGoodsBatch> detachedFinishedGoodsList(
            String factoryId,
            List<FinishedGoodsBatch> source) {
        if (source == null) {
            return null;
        }
        Set<String> productTypeIds = source.stream()
                .map(FinishedGoodsBatch::getProductTypeId)
                .filter(id -> id != null && !id.isBlank())
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        Map<String, String> productNamesById = productTypeIds.isEmpty()
                ? Map.of()
                : productTypeRepository.findByFactoryIdAndIdIn(factoryId, productTypeIds).stream()
                        .filter(product -> product != null
                                && product.getId() != null
                                && product.getName() != null
                                && !product.getName().isBlank())
                        .collect(java.util.stream.Collectors.toMap(
                                ProductType::getId,
                                ProductType::getName,
                                (left, right) -> left,
                                LinkedHashMap::new));
        Map<String, String> warehouseNamesById = resolveWarehouseNames(factoryId, source);
        return source.stream()
                .map(batch -> {
                    FinishedGoodsBatch copy = detachedFinishedGoods(
                            batch, batch.getProductTypeId() == null
                                    ? null : productNamesById.get(batch.getProductTypeId()));
                    if (copy != null && batch.getWarehouseId() != null) {
                        copy.setWarehouseName(warehouseNamesById.get(batch.getWarehouseId()));
                    }
                    return copy;
                })
                .toList();
    }

    private Map<String, String> resolveWarehouseNames(String factoryId, List<FinishedGoodsBatch> source) {
        if (factoryWarehouseRepository == null) {
            return Map.of();
        }
        Map<String, String> names = new LinkedHashMap<>();
        factoryWarehouseRepository.findByFactoryIdAndDeletedAtIsNullOrderByCodeAsc(factoryId).forEach(w -> {
            if (w.getId() != null && w.getName() != null && !w.getName().isBlank()) {
                names.put(w.getId(), w.getName());
            }
        });
        return names;
    }

    private FinishedGoodsBatch detachedFinishedGoods(FinishedGoodsBatch source) {
        return detachedFinishedGoods(source, null);
    }

    private FinishedGoodsBatch detachedFinishedGoods(
            FinishedGoodsBatch source,
            String resolvedProductName) {
        if (source == null) {
            return null;
        }
        FinishedGoodsBatch copy = new FinishedGoodsBatch();
        BeanUtils.copyProperties(source, copy, "factory", "productType");
        if ((copy.getProductName() == null || copy.getProductName().isBlank())
                && resolvedProductName != null && !resolvedProductName.isBlank()) {
            copy.setProductName(resolvedProductName);
        }
        return copy;
    }

    /**
     * Issue #786 follow-up to PR #782 / #761: single-item lookup for finished-goods detail page.
     *
     * <p>detail.vue 之前走 list-filter fallback (TODO comment) — 跨 page 拿不到 + 大 list
     * 性能差. 现在 detail.vue 改用 fetch-by-ID 直接走此 endpoint.
     *
     * <p>NOTE: 注意 path order — Spring 匹配 {batchId} 之前已经匹配 /available (上方更具体).
     */
    @GetMapping("/finished-goods/{batchId}")
    @Operation(summary = "成品批次详情",
            description = "Issue #786 — 替代前端 list-filter fallback. 跨 page 也能直接 fetch by ID.")
    @RequirePermission({"sales:read_write", "sales:read", "inventory:read"})
    public ApiResponse<FinishedGoodsBatch> getFinishedGoodsBatch(
            @PathVariable @NotBlank String factoryId,
        @PathVariable @NotBlank String batchId) {
        FinishedGoodsBatch batch = salesService.getFinishedGoodsBatchById(factoryId, batchId);
        var detached = detachedFinishedGoods(batch);
        return com.cretas.aims.controller.FinishedGoodsFeedback.stock(ApiResponse.success("查询成功", detached),
                java.util.Collections.singletonList(detached));
    }

    @GetMapping("/finished-goods/{batchId}/adjustments")
    @RequirePermission({"sales:read_write", "sales:read", "inventory:read"})
    public ApiResponse<List<FinishedGoodsAdjustmentLog>> finishedGoodsAdjustments(
            @PathVariable @NotBlank String factoryId, @PathVariable @NotBlank String batchId) {
        return ApiResponse.success(salesService.getFinishedGoodsAdjustmentHistory(factoryId, batchId));
    }

    // ==================== 统计 ====================

    @GetMapping("/statistics")
    @Operation(summary = "销售统计数据")
    @RequirePermission({"sales:read_write", "sales:read", "report:read"})
    public ApiResponse<Map<String, Object>> getStatistics(
            @PathVariable @NotBlank String factoryId) {
        Map<String, Object> stats = salesService.getSalesStatistics(factoryId);
        return ApiResponse.success("查询成功", stats);
    }

    // ==================== SP5: 毛利红线校验 ====================

    /**
     * SP5: 报价毛利红线校验 (下单前预警, 非阻断).
     *
     * <p>校验给定品类报价是否低于毛利红线，仅返回 {@code belowRedline} + {@code warningMessage}，
     * 不暴露 minPrice / standardCost / targetGrossMargin 等价格敏感数据。
     *
     * <p><strong>权限 (2026-06-10 修正)</strong>: 改用 {@code @RequirePermission("sales:read_write")}
     * 与"创建订单"端点同一闸门 —— 任何能下单的角色 (含销售/录单员) 都能在提交前调本接口预览毛利预警
     * (fool-proof Rule 1: 提交前看到边界, 而非提交后被拒)。原先 {@code @RequireRole} 仅放
     * super_admin/sales_manager/finance_manager, 把一线录单员排除在外 = "既拦又瞒", 已废弃。
     * 返回 DTO 已脱敏 (只 boolean + 文案, 无成本数值), 给销售看预警不泄露成本结构。
     */
    @PostMapping("/check-margin")
    @Operation(summary = "报价毛利红线校验（SP5，下单前非阻断预警）")
    @RequirePermission("sales:read_write")
    public ApiResponse<GrossMarginCheckResult> checkMargin(
            @PathVariable @NotBlank String factoryId,
            @RequestBody @Valid CheckMarginRequest request) {
        GrossMarginCheckResult result = grossMarginRedlineService.checkMargin(
                factoryId, request.productTypeId(), request.quotedPrice());
        return ApiResponse.success("校验完成", result);
    }

    /** SP5 check-margin 请求体。 */
    public record CheckMarginRequest(
            @NotBlank String productTypeId,
            @NotNull @Positive BigDecimal quotedPrice) {
    }

    // ==================== P1 #33: 销售价 ≥ 研发预估价 校验 ====================

    /**
     * P1 #33: 销售报价 ≥ 研发预估价 跨流校验 (G流 SP10 → E流, 下单前预警, 非阻断).
     *
     * <p>校验给定产品的销售报价是否低于研发预估价 (SP10 QuotationTask 建议售价), 仅返回
     * {@code belowEstimate} + {@code warningMessage}, 不暴露 estimatePrice / suggestedPrice /
     * finalPrice 等价格敏感数据 (脱敏: 只给"是否低于"+文案, 不给绝对值)。
     *
     * <p><strong>权限</strong>: 与 check-margin 同闸 {@code @RequirePermission("sales:read_write")}
     * —— 任何能下单的角色 (含销售/录单员) 都能在提交前调本接口预览估价预警 (fool-proof Rule 1:
     * 提交前看到边界, 而非提交后被拒)。返回 DTO 已脱敏, 给销售看预警不泄露研发预估价/成本结构。
     *
     * <p>研发未报价 (无 QuotationTask 或预估价为空) → {@code belowEstimate=null} (诚实跳过, 不警告)。
     */
    @PostMapping("/check-estimate-price")
    @Operation(summary = "销售价 ≥ 研发预估价 校验（#33，下单前非阻断预警）")
    @RequirePermission("sales:read_write")
    public ApiResponse<EstimatePriceCheckResult> checkEstimatePrice(
            @PathVariable @NotBlank String factoryId,
            @RequestBody @Valid CheckEstimatePriceRequest request) {
        EstimatePriceCheckResult result = estimatePriceCheckService.checkAgainstEstimate(
                factoryId, request.productTypeId(), request.sellingPrice());
        return ApiResponse.success("校验完成", result);
    }

    /** #33 check-estimate-price 请求体。 */
    public record CheckEstimatePriceRequest(
            @NotBlank String productTypeId,
            @NotNull @Positive BigDecimal sellingPrice) {
    }

    // ==================== 改价留痕 + 阈值审批 ====================

    /**
     * POST /orders/{orderId}/lines/{lineId}/adjust-price — 调整销售订单行单价.
     *
     * <p>已发货/已开票行拒绝改价 (409).
     * <p>降价 >10% 或 涨价 >20% 时触发审批流 (approvalRequired=true).
     * <p>fool-proof Rule 3: reasonType 为 enum dropdown, OTHER 时 reasonDetail 必填.
     */
    @PostMapping("/orders/{orderId}/lines/{lineId}/adjust-price")
    @Operation(summary = "调整销售订单行单价 (改价留痕 + 阈值审批)")
    @RequirePermission("sales:read_write")
    public ApiResponse<AdjustPriceResponse> adjustLinePrice(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId,
            @PathVariable @NotNull Long lineId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody AdjustPriceRequest request) {
        Long userId = extractUserId(authorization);
        log.info("改价请求: factoryId={}, orderId={}, lineId={}, newPrice={}",
                factoryId, orderId, lineId, request.newUnitPrice());
        AdjustPriceResponse response = priceAdjustmentService.adjustLinePrice(
                factoryId, orderId, lineId, request, userId);
        return ApiResponse.success("改价操作已提交", response);
    }

    /**
     * GET /orders/{orderId}/price-adjustments — 查询销售订单改价历史.
     */
    @GetMapping("/orders/{orderId}/price-adjustments")
    @Operation(summary = "销售订单改价历史")
    @RequirePermission({"sales:read_write", "sales:read"})
    public ApiResponse<java.util.List<SalesPriceAdjustmentRecordDTO>> getPriceAdjustmentHistory(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String orderId) {
        java.util.List<SalesPriceAdjustmentRecordDTO> records =
                priceAdjustmentService.getPriceAdjustmentHistory(factoryId, orderId);
        return ApiResponse.success("查询成功", records);
    }

    /**
     * POST /price-adjustments/{recordId}/approve — 审批通过改价.
     *
     * <p>PENDING → APPROVED, 应用被 hold 的改价到 SO 行并重算总额.
     * <p>🔒 4 眼原则: 审批人不能与改价提交人相同 (403).
     * <p>权限与财审同闸 {@code finance:read_write / sales:read_write}.
     */
    @PostMapping("/price-adjustments/{recordId}/approve")
    @Operation(summary = "审批通过改价 (PENDING → APPROVED, 应用改价 + 重算总额)")
    // 纪律排查 B11: 审批权限码; 默认跟原门槛 finance / sales:read_write 走 (各厂可改)
    @RequirePermission({"approval_price_adjustment:approve"})
    public ApiResponse<SalesPriceAdjustmentRecordDTO> approvePriceAdjustment(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String recordId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody(required = false) java.util.Map<String, String> body) {
        Long approverId = extractUserId(authorization);
        log.info("改价审批通过请求: factoryId={}, recordId={}, approverId={}",
                factoryId, recordId, approverId);
        // 本人审批原因 (纪律排查 B11): 只在审批人就是改价人、且工厂开了「允许本人审批」时用到
        String selfApprovalReason = body == null ? null : body.get("selfApprovalReason");
        SalesPriceAdjustmentRecordDTO result = priceAdjustmentService.approvePriceAdjustment(
                factoryId, recordId, approverId, selfApprovalReason);
        return ApiResponse.success("改价审批通过", result);
    }

    /**
     * POST /price-adjustments/{recordId}/reject — 驳回改价.
     *
     * <p>PENDING → REJECTED, 丢弃改价不应用.
     * <p>🔒 4 眼原则: 审批人不能与改价提交人相同 (403).
     * <p>fool-proof: 驳回必须填写原因.
     */
    @PostMapping("/price-adjustments/{recordId}/reject")
    @Operation(summary = "驳回改价 (PENDING → REJECTED, 丢弃改价)")
    @RequirePermission({"approval_price_adjustment:approve"})
    public ApiResponse<SalesPriceAdjustmentRecordDTO> rejectPriceAdjustment(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String recordId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody @Valid RejectPriceAdjustmentRequest request) {
        Long approverId = extractUserId(authorization);
        log.info("改价驳回请求: factoryId={}, recordId={}, approverId={}",
                factoryId, recordId, approverId);
        SalesPriceAdjustmentRecordDTO result = priceAdjustmentService.rejectPriceAdjustment(
                factoryId, recordId, approverId, request.reason());
        return ApiResponse.success("改价已驳回", result);
    }

    /** 改价驳回请求体 (fool-proof: 驳回必须填原因). */
    public record RejectPriceAdjustmentRequest(@NotBlank String reason) {}

    // ==================== 内部方法 ====================

    private Long extractUserId(String authorization) {
        String token = TokenUtils.extractToken(authorization);
        return mobileService.getUserFromToken(token).getId();
    }

    public record CustomerMaterialReceiptRequest(
            @NotBlank String materialTypeId,
            @NotNull LocalDate receiptDate,
            @NotNull @Positive BigDecimal receiptQuantity,
            @NotBlank String quantityUnit,
            @NotNull @Positive BigDecimal totalWeight,
            @NotNull @DecimalMin("0.00") BigDecimal totalValue,
            String warehouseId,
            String notes,
            String supplierId,
            String sourceDocType,
            String sourceDocId) {
    }

    public record OpeningFinishedGoodsRequest(
            @NotBlank String productTypeId,
            @NotBlank String batchNumber,
            @NotNull @Positive BigDecimal producedQuantity,
            @NotBlank String unit,
            String packagingSpecId,
            @NotNull LocalDate productionDate,
            String remark,
            // 气调货入库 (六扇门: "一托36放37, 对方划单"). 以下三项全可选, 留 null = 普通入库.
            // producedQuantity 即实收数 (37); nominalQuantity 为标称数 (36).
            @Positive BigDecimal nominalQuantity,
            Boolean counterpartyConfirmed,
            String inboundRemark, BigDecimal unitCost, String documentRef) {
        public OpeningFinishedGoodsRequest(String productTypeId, String batchNumber, BigDecimal producedQuantity,
                String unit, String packagingSpecId, LocalDate productionDate, String remark,
                BigDecimal nominalQuantity, Boolean counterpartyConfirmed, String inboundRemark) {
            this(productTypeId,batchNumber,producedQuantity,unit,packagingSpecId,productionDate,remark,
                    nominalQuantity,counterpartyConfirmed,inboundRemark,null,null);
        }
    }
}
