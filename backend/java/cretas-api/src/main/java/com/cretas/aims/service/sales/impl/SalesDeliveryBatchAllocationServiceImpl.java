package com.cretas.aims.service.sales.impl;

import com.cretas.aims.dto.sales.BatchAllocationDTO;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.factory.WarehouseCodes;
import com.cretas.aims.entity.sales.SalesDeliveryItemBatchAllocation;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryItemRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.repository.sales.SalesDeliveryItemBatchAllocationRepository;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.inventory.FgQuantityUnitConverter;
import com.cretas.aims.service.inventory.FgReservationLedgerService;
import com.cretas.aims.service.unit.UnitDisplayNames;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import com.cretas.aims.entity.enums.CustomerStockFulfillmentMode;
import com.cretas.aims.service.sales.AutoAllocationOutcome;
import com.cretas.aims.service.sales.SalesDeliveryBatchAllocationService;
import com.cretas.aims.service.sales.SalesFinishedGoodsOwnershipGuard;
import com.cretas.aims.service.sales.ShipmentStockShortage;
import com.cretas.aims.service.sales.HeldFinishedGoods;
import com.cretas.aims.dto.inventory.HeldBatchNotice;
import com.cretas.aims.service.sales.FinishedGoodsBatchSaleabilityGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class SalesDeliveryBatchAllocationServiceImpl implements SalesDeliveryBatchAllocationService {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.inventory.FinishedGoodsReservationLock finishedGoodsReservationLock;

    /** QC-B290 N1: 自动分配跳过被扣留的批次。required=false: 不注入 (旧单测) = 不跳过, 扣减前的锁内检查照样兜底。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.quality.release.QcReleaseService qcReleaseService;

    private final SalesDeliveryItemBatchAllocationRepository allocationRepository;
    private final SalesDeliveryItemRepository deliveryItemRepository;
    private final FinishedGoodsBatchRepository finishedGoodsBatchRepository;
    private final WarehouseResolver warehouseResolver;
    private final ProductTypeRepository productTypeRepository;
    private final SalesOrderRepository salesOrderRepository;
    private final FgReservationLedgerService reservationLedgerService;
    private final SalesDeliveryRecordRepository deliveryRecordRepository;

    /** Q10: 规格换算确认留痕 (只增不删)。字段注入: 不改 Lombok 构造器, 手工构造的单测不确认换算就用不到它。 */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.repository.sales.SalesPackagingConversionConfirmationRepository conversionConfirmationRepository;

    @Override
    @Transactional
    public void allocateBatches(String factoryId, String deliveryItemId, List<BatchAllocationDTO> allocations) {
        allocate(factoryId, deliveryItemId, allocations, null);
    }

    @Override
    @Transactional
    public void allocateBatchesAsUser(String factoryId, String deliveryItemId, List<BatchAllocationDTO> allocations,
                                      Long actorUserId) {
        if (actorUserId == null) {
            // 400 不是 401: 401 会让前端去刷新令牌重试, 这里是请求上缺登录身份, 重试也一样
            throw new BusinessException(400, "无法识别当前登录用户，不能分配批次")
                    .withCode("ACTOR_REQUIRED")
                    .withHint("请重新登录后再分配");
        }
        allocate(factoryId, deliveryItemId, allocations, actorUserId);
    }

    private void allocate(String factoryId, String deliveryItemId, List<BatchAllocationDTO> allocations,
                          Long actorUserId) {
        if (factoryId == null || factoryId.isBlank()) {
            throw new BusinessException(400, "factoryId 不能为空")
                    .withHint("请重新登录获取有效的工厂上下文").withHintTarget("factoryId");
        }
        if (deliveryItemId == null || deliveryItemId.isBlank()) {
            throw new BusinessException(400, "deliveryItemId 不能为空")
                    .withHint("请选择具体的发货行").withHintTarget("deliveryItemId");
        }
        if (allocations == null || allocations.isEmpty()) {
            throw new BusinessException(400, "批次分配列表不能为空")
                    .withHint("请添加至少 1 条批次分配").withHintTarget("allocations");
        }
        Set<String> requestedBatchIds = new HashSet<>();
        for (BatchAllocationDTO allocation : allocations) {
            String batchId = allocation != null ? allocation.getFinishedGoodsBatchId() : null;
            if (batchId != null && !requestedBatchIds.add(batchId)) {
                throw new BusinessException(400, "同一成品批次在一次分配中只能出现一次")
                        .withCode("DUPLICATE_BATCH_ALLOCATION")
                        .withHintTarget("finishedGoodsBatchId");
            }
        }

        // 1. 查发货行
        if (finishedGoodsReservationLock != null) {
            finishedGoodsReservationLock.beforeMultiBatchWrite(factoryId);
        }
        Long itemIdLong;
        try {
            itemIdLong = Long.valueOf(deliveryItemId);
        } catch (NumberFormatException e) {
            throw new BusinessException(400, "非法的 deliveryItemId: " + deliveryItemId)
                    .withHint("发货行 ID 应为数字").withHintTarget("deliveryItemId");
        }
        SalesDeliveryItem item = deliveryItemRepository.findByIdForUpdate(itemIdLong)
                .orElseThrow(() -> deliveryItemNotFound(deliveryItemId));
        // 没有销售订单的旧发货行也要按发货单判工厂 (resolveSalesOrder 只在有订单时判); 先锁行再判, 锁顺序不变
        SalesDeliveryRecord itemDelivery = deliveryRecordOf(item);
        if (!belongsToFactory(factoryId, itemDelivery)) {
            throw deliveryItemNotFound(deliveryItemId);
        }
        if (item.getDeliveredQuantity() == null) {
            throw new BusinessException(409, "发货行数量未设置: " + deliveryItemId)
                    .withHint("请先在发货单中设置发货数量").withHintTarget("deliveredQuantity");
        }
        String role = itemDelivery.getRecordRole();
        if ("MASTER".equals(role)) {
            throw new BusinessException(409, "库存批次必须分配到子发运单，不能直接分配到母发货单")
                    .withCode("DELIVERY_SHIPMENT_REQUIRED")
                    .withHint("请先在该发货单下选择或新建子发运单，再在子发运单的发货行上分配批次");
        }
        var status = itemDelivery.getStatus();
        if (status != com.cretas.aims.entity.enums.SalesDeliveryStatus.DRAFT
                && status != com.cretas.aims.entity.enums.SalesDeliveryStatus.PENDING_WAREHOUSE_CONFIRM
                && status != com.cretas.aims.entity.enums.SalesDeliveryStatus.PICKED) {
            throw new BusinessException(409, "当前发货单状态不允许新增或修改批次分配")
                    .withCode("BATCH_ALLOCATION_FROZEN")
                    .withHint("该发货单已确认发货或已取消，如需调整批次请先撤销发货确认，"
                            + "或改在草稿/待仓库确认/已拣货状态下操作");
        }
        SalesOrder salesOrder = resolveSalesOrder(factoryId, item);
        boolean prestockedCustomerStock = isPrestockedCustomerStock(salesOrder);

        List<SalesDeliveryItemBatchAllocation> current = allocationRepository
                .findByFactoryIdAndDeliveryItemId(factoryId, deliveryItemId);
        if (sameAllocationPayload(current, allocations)) {
            log.info("销售发货批次分配幂等重放: factoryId={}, deliveryItemId={}", factoryId, deliveryItemId);
            return;
        }

        // T4-D5 (#572) + 🔴 G1 (2026-07-03): resolve the expected source warehouse for this line.
        // sourceWarehouseCode is per-row (PR #547/#564).
        //   - EXPLICIT (non-blank): batch must match that warehouse exactly (409 guard preserved —
        //     blocks manual pickers from bypassing the line's declared source warehouse).
        //   - BLANK (common case): NO declared source → NO single-warehouse constraint. Accept a
        //     batch from ANY shippable (non-RD) warehouse — mirrors recommendFifo / deduct discovery
        //     so 「推荐能选 → 分配能过 → 发货能扣」三段一致. This is NOT relaxing the explicit-source
        //     guard; it removes the phantom WH-LOG default that was never an explicit user choice and
        //     caused FG in WH-WKS/FINISHED to be un-shippable (Steve #1 named bug).
        String explicitWarehouseCode = item.getSourceWarehouseCode();
        boolean hasExplicitSource = explicitWarehouseCode != null && !explicitWarehouseCode.isBlank();
        String expectedWarehouseId = hasExplicitSource
                ? warehouseResolver.resolveId(factoryId, explicitWarehouseCode)
                : null;
        // For the blank case, resolve RD warehouse id to exclude non-saleable trial batches.
        // Defensive: factories without a WH-RD seed → null (nothing to exclude).
        String rdWarehouseId = null;
        if (!hasExplicitSource) {
            try {
                rdWarehouseId = warehouseResolver.resolveRdId(factoryId);
            } catch (BusinessException ignore) {
                rdWarehouseId = null;
            }
        }

        // 🔴 C1 (2026-07-05): FG batches for one product may be recorded in DIFFERENT native units
        // (one 小结'd with productWeight → kg, another without → 盒/件). allocatedQty (persisted
        // alongside alloc.unit=item.getUnit()) is always in the DELIVERY LINE's unit — so a batch's
        // native available quantity must be converted into item.getUnit() before comparison, never
        // compared/summed as raw numbers across units.
        BigDecimal gramsPerUnit = productTypeRepository.findById(item.getProductTypeId())
                .map(ProductType::getGramsPerUnit).orElse(null);

        // 2. 校验每一条 allocation：batch 存在、同工厂、warehouse 匹配、有足够可用库存
        BigDecimal total = BigDecimal.ZERO;
        BigDecimal missing = BigDecimal.ZERO;
        List<String> shortBatches = new ArrayList<>();
        List<SalesDeliveryItemBatchAllocation> toPersist = new ArrayList<>();
        List<com.cretas.aims.entity.sales.SalesPackagingConversionConfirmation> confirmations = new ArrayList<>();
        java.time.LocalDateTime confirmedAt = java.time.LocalDateTime.now();
        for (BatchAllocationDTO dto : allocations) {
            if (dto.getFinishedGoodsBatchId() == null || dto.getAllocatedQty() == null) {
                throw new BusinessException(400, "批次分配字段不完整")
                        .withHint("请填写成品批次 ID 和分配数量").withHintTarget("allocations");
            }
            if (dto.getAllocatedQty().signum() <= 0) {
                throw new BusinessException(400, "分配数量必须大于 0")
                        .withHint("请输入大于 0 的分配数量").withHintTarget("allocatedQty");
            }
            FinishedGoodsBatch batch = finishedGoodsBatchRepository
                    .findByIdAndFactoryIdForUpdate(dto.getFinishedGoodsBatchId(), factoryId)
                    .orElseThrow(() -> new BusinessException(404, "成品批次不存在: " + dto.getFinishedGoodsBatchId())
                            .withHint("请刷新成品库存后重新选择").withHintTarget("finishedGoodsBatchId"));
            if (!factoryId.equals(batch.getFactoryId())) {
                throw new BusinessException(403, "成品批次不属于当前工厂: " + dto.getFinishedGoodsBatchId())
                        .withHint("跨工厂调用被拒绝, 请选择本工厂的成品批次").withHintTarget("finishedGoodsBatchId");
            }
            BigDecimal orderReservedNative = prestockedCustomerStock
                    ? reservationLedgerService.getActiveReservedForOrderAndBatch(
                            salesOrder.getId(), batch.getId())
                    : BigDecimal.ZERO;
            SalesFinishedGoodsOwnershipGuard.assertBatchAllowed(
                    salesOrder,
                    batch,
                    !prestockedCustomerStock
                            || orderReservedNative.compareTo(BigDecimal.ZERO) > 0,
                    "finishedGoodsBatchId");
            HeldFinishedGoods.assertSaleable(batch, "finishedGoodsBatchId");
            // T4-D5 (#572) + 🔴 G1: warehouse guard.
            if (hasExplicitSource) {
                // EXPLICIT source → batch must be in that exact warehouse (409 guard preserved).
                if (!expectedWarehouseId.equals(batch.getWarehouseId())) {
                    throw new BusinessException(409, "成品批次 " + batch.getBatchNumber()
                            + " 所在仓库与发货行声明的来源仓库 " + explicitWarehouseCode + " 不匹配")
                            .withHint("请选择 " + explicitWarehouseCode + " 仓库内的成品批次, 或修改发货行的来源仓库")
                            .withHintTarget("finishedGoodsBatchId");
                }
            } else if (rdWarehouseId != null && rdWarehouseId.equals(batch.getWarehouseId())) {
                // BLANK source → any warehouse OK EXCEPT the R&D/trial warehouse (non-saleable).
                throw new BusinessException(409, "成品批次 " + batch.getBatchNumber()
                        + " 位于研发/中试库, 不可用于销售出货")
                        .withHint("研发/中试批次不混入可售库存, 请选择其他仓库的成品批次")
                        .withHintTarget("finishedGoodsBatchId");
            }
            BigDecimal availableNative = prestockedCustomerStock
                    ? orderReservedNative
                    : shippable(salesOrder, batch);
            BigDecimal activeAllocatedNative = activeAllocatedNativeExcludingCurrent(
                    factoryId, batch, deliveryItemId, salesOrder != null ? salesOrder.getId() : null);
            BigDecimal allocatableNative = availableNative.subtract(activeAllocatedNative).max(BigDecimal.ZERO);
            // O-309-1: 规格不一致要人确认换算。排在可售闸之后 (隔离批仍然先报 NOT_SALEABLE)。
            if (packagingMismatch(batch, item) && !Boolean.TRUE.equals(dto.getPackagingConversionConfirmed())) {
                throw packagingMismatchError(batch, item);
            }
            if (packagingMismatch(batch, item)) {
                // Q10: 确认了换算 —— 记下谁、何时、哪行、哪批、从什么规格到什么规格。没有登录身份就不收这个确认。
                if (actorUserId == null) {
                    throw new BusinessException(400, "确认规格换算必须由登录用户在分配批次时提交")
                            .withCode("PACKAGING_CONFIRMATION_ACTOR_REQUIRED")
                            .withHint("请在电脑端「分配批次」或「出货管理」里核对换算后确认")
                            .withHintTarget("finishedGoodsBatchId");
                }
                confirmations.add(conversionConfirmation(factoryId, itemDelivery, item, batch, dto, actorUserId,
                        confirmedAt));
            }
            // 🔴 C1: convert batch-native available into the delivery line's unit before comparing
            // against dto.getAllocatedQty() (always item.getUnit()).
            BigDecimal available = convertBatchToDeliveryUnit(
                    allocatableNative, batch, item, item.getUnit(), gramsPerUnit);
            if (available == null) {
                throw new BusinessException(409, "成品批次 " + batch.getBatchNumber()
                        + " 的单位（" + batch.getUnit() + "）与发货单位（" + item.getUnit() + "）不一致, 且缺少产品「每盒/份克重」配置无法换算")
                        .withCode("BATCH_UNIT_CONVERSION_UNRESOLVED")
                        .withHint("请联系管理员在产品资料中补充「每盒/份标准克重」, 或改用与发货单位一致的批次")
                        .withHintTarget("finishedGoodsBatchId");
            }
            if (available.compareTo(dto.getAllocatedQty()) < 0) {
                shortBatches.add(batch.getBatchNumber());
                missing = missing.add(dto.getAllocatedQty().subtract(available));
                continue;
            }

            SalesDeliveryItemBatchAllocation alloc = new SalesDeliveryItemBatchAllocation();
            alloc.setFactoryId(factoryId);
            alloc.setDeliveryItemId(deliveryItemId);
            alloc.setFinishedGoodsBatchId(batch.getId());
            alloc.setBatchNumber(batch.getBatchNumber());
            alloc.setAllocatedQty(dto.getAllocatedQty());
            alloc.setUnit(item.getUnit());
            toPersist.add(alloc);
            total = total.add(dto.getAllocatedQty());
        }
        if (missing.signum() > 0) {
            var held = HeldFinishedGoods.explain(finishedGoodsBatchRepository, warehouseResolver, reservationLedgerService,
                    factoryId, salesOrder, item.getProductTypeId(), explicitWarehouseCode);
            throw new BusinessException(409, ShipmentStockShortage.message(factoryId, productTypeRepository, "inventory.shipmentStockShortfall",
                    salesOrder, itemDelivery, item, shortBatches, missing, item.getUnit(), gramsPerUnit)
                    + HeldFinishedGoods.text(held)).withHeldBatches(held)
                    .withHint(ErrorMessages.text("inventory.shipmentAllocationShortfallHint")).withHintTarget("allocatedQty");
        }

        // 3. 总量不得超过发货行数量 (🔴 owner 2026-09-02 拍板: 短发是食品厂常态 ——
        //    实际可用只有 0.98 而计划发 1.00 时, 原来的「必须等于」把短发的人堵在分配这一步,
        //    逼得所有人绕过分配对话框直接去仓库确认(那里本来就允许 实发 < 计划)。
        //    仍然拒绝「分配 > 发货行数量」—— 那是超分配, 真错误, 不能放行。
        if (total.compareTo(item.getDeliveredQuantity()) > 0) {
            throw new BusinessException(400, "批次分配总量 " + total
                    + " 超过发货行数量 " + item.getDeliveredQuantity())
                    .withHint("分配总量不能超过发货行数量；可少分配(短发), 但不能多分配")
                    .withHintTarget("allocations");
        }

        // 4. 先清空旧分配，再写入
        allocationRepository.deleteByFactoryIdAndDeliveryItemId(factoryId, deliveryItemId);
        // Hibernate queues INSERT before DELETE: flush the removal before reusing the unique
        // (factory, delivery item, batch) key when the operator changes an automatic allocation.
        allocationRepository.flush();
        allocationRepository.saveAll(toPersist);
        if (!confirmations.isEmpty()) {
            if (conversionConfirmationRepository == null) {
                throw new IllegalStateException("规格换算确认留痕仓储未注入，不能接受换算确认");
            }
            confirmations.forEach(conversionConfirmationRepository::save);
            log.info("规格换算确认留痕: factoryId={}, deliveryItemId={}, 批次数={}, by={}",
                    factoryId, deliveryItemId, confirmations.size(), actorUserId);
        }

        log.info("销售发货批次分配: factoryId={}, deliveryItemId={}, allocations={}, total={}",
                factoryId, deliveryItemId, toPersist.size(), total);
    }

    @Override
    public List<SalesDeliveryItemBatchAllocation> listByDeliveryItem(String factoryId, String deliveryItemId) {
        return allocationRepository.findByFactoryIdAndDeliveryItemId(factoryId, deliveryItemId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<SalesDeliveryItemBatchAllocation> listForReview(String factoryId, String deliveryItemId) {
        List<SalesDeliveryItemBatchAllocation> allocations = listByDeliveryItem(factoryId, deliveryItemId);
        if (allocations.isEmpty()) {
            return allocations;
        }
        SalesDeliveryItem item;
        try {
            item = deliveryItemRepository.findById(Long.valueOf(deliveryItemId)).orElse(null);
        } catch (NumberFormatException e) {
            throw new BusinessException(400, "非法的 deliveryItemId: " + deliveryItemId)
                    .withHintTarget("deliveryItemId");
        }
        SalesOrder salesOrder = resolveSalesOrder(factoryId, item);
        boolean prestocked = isPrestockedCustomerStock(salesOrder);
        for (SalesDeliveryItemBatchAllocation allocation : allocations) {
            FinishedGoodsBatch batch = finishedGoodsBatchRepository
                    .findById(allocation.getFinishedGoodsBatchId())
                    .filter(candidate -> factoryId.equals(candidate.getFactoryId()))
                    .orElse(null);
            if (batch != null) {
                allocation.setProductionDate(batch.getProductionDate());
            }
            boolean reserved = prestocked && batch != null
                    && reservationLedgerService.hasActiveReservation(salesOrder.getId(), batch.getId());
            try {
                SalesFinishedGoodsOwnershipGuard.assertBatchAllowed(
                        salesOrder, batch, reserved, "finishedGoodsBatchId");
                allocation.setEligible(true);
            } catch (BusinessException e) {
                allocation.setEligible(false);
                allocation.setIneligibleReason(e.getMessage());
            }
        }
        return allocations;
    }

    @Override
    @Transactional
    public void clearAllocations(String factoryId, String deliveryItemId) {
        Long itemId;
        try { itemId=Long.valueOf(deliveryItemId); }
        catch (RuntimeException e) { throw new BusinessException(400,"发货行编号无效"); }
        SalesDeliveryItem item=deliveryItemRepository.findByIdForUpdate(itemId)
                .orElseThrow(() -> deliveryItemNotFound(deliveryItemId));
        SalesDeliveryRecord record=deliveryRecordOf(item);
        if (!belongsToFactory(factoryId, record)) {
            throw deliveryItemNotFound(deliveryItemId);
        }
        if (record != null && record.getStatus() != SalesDeliveryStatus.DRAFT
                && record.getStatus() != SalesDeliveryStatus.PENDING_WAREHOUSE_CONFIRM
                && record.getStatus() != SalesDeliveryStatus.PICKED) {
            throw new BusinessException(409,"出货后批次分配已冻结，不能清空，请走现有退货或更正流程")
                    .withCode("BATCH_ALLOCATION_FROZEN")
                    .withHint("请在发货详情进入退货或更正流程处理已出货记录，不能清空批次分配");
        }
        allocationRepository.deleteByFactoryIdAndDeliveryItemId(factoryId, deliveryItemId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<Map<String, Object>> recommendFifo(
            String factoryId, String deliveryItemId, String productTypeId, BigDecimal requiredQty,
            String unit, String sourceWarehouseCode) {
        return recommend(factoryId, deliveryItemId, productTypeId, requiredQty, unit, sourceWarehouseCode, false);
    }

    @Override
    @Transactional(readOnly = true)
    public List<Map<String, Object>> recommendFifoSkippingPackagingMismatch(
            String factoryId, String deliveryItemId, String productTypeId, BigDecimal requiredQty,
            String unit, String sourceWarehouseCode) {
        return recommend(factoryId, deliveryItemId, productTypeId, requiredQty, unit, sourceWarehouseCode, true);
    }

    private List<Map<String, Object>> recommend(
            String factoryId, String deliveryItemId, String productTypeId, BigDecimal requiredQty,
            String unit, String sourceWarehouseCode, boolean skipPackagingMismatch) {
        return recommend(factoryId, deliveryItemId, productTypeId, requiredQty, unit, sourceWarehouseCode,
                skipPackagingMismatch, false);
    }

    private List<Map<String, Object>> recommend(
            String factoryId, String deliveryItemId, String productTypeId, BigDecimal requiredQty,
            String unit, String sourceWarehouseCode, boolean skipPackagingMismatch, boolean includeUnavailable) {
        return recommend(factoryId, deliveryItemId, productTypeId, requiredQty, unit, sourceWarehouseCode,
                skipPackagingMismatch, includeUnavailable, null);
    }

    /**
     * @param heldSkipped 非 null = 自动分配用: 被质检 / CCP 偏离 / 召回扣留的批次不推荐, 批号收进这里
     *                    (同 {@code SalesServiceImpl} 扣减前的检查); null = 人工分配对话框, 照旧全列。
     */
    private List<Map<String, Object>> recommend(
            String factoryId, String deliveryItemId, String productTypeId, BigDecimal requiredQty,
            String unit, String sourceWarehouseCode, boolean skipPackagingMismatch, boolean includeUnavailable,
            Set<String> heldSkipped) {
        if (factoryId == null || factoryId.isBlank()) {
            throw new BusinessException(400, "factoryId 不能为空")
                    .withHint("请重新登录获取有效的工厂上下文").withHintTarget("factoryId");
        }
        if (productTypeId == null || productTypeId.isBlank()) {
            throw new BusinessException(400, "productTypeId 不能为空")
                    .withHint("请指定产品类型").withHintTarget("productTypeId");
        }
        if (requiredQty == null || requiredQty.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(400, "requiredQty 必须大于 0")
                    .withHint("请输入大于 0 的需求数量").withHintTarget("requiredQty");
        }

        // 🔴 C1 (2026-07-05): resolve the target unit for this recommendation (the delivery line's
        // unit — requiredQty is expressed in it). Falls back to the product's default unit when the
        // caller didn't pass one (backward compat for older callers). gramsPerUnit drives cross-unit
        // conversion (FinishedGoodsBatch.unit may differ per-batch, see class javadoc on
        // FgQuantityUnitConverter).
        ProductType productType = productTypeRepository.findById(productTypeId).orElse(null);
        String targetUnit = (unit != null && !unit.isBlank())
                ? unit
                : (productType != null ? productType.getUnit() : null);
        BigDecimal gramsPerUnit = productType != null ? productType.getGramsPerUnit() : null;
        SalesDeliveryItem deliveryItem = null;
        if (deliveryItemId != null && !deliveryItemId.isBlank()) {
            try {
                // 别的厂的发货行和不存在的一样: 当作没有这一行 (不读它的规格和订单)
                deliveryItem = deliveryItemRepository.findById(Long.valueOf(deliveryItemId))
                        .filter(found -> belongsToFactory(factoryId, deliveryRecordOf(found)))
                        .orElse(null);
            } catch (NumberFormatException ignored) {
                throw new BusinessException(400, "非法的 deliveryItemId: " + deliveryItemId)
                        .withHintTarget("deliveryItemId");
            }
            if (deliveryItem != null && !productTypeId.equals(deliveryItem.getProductTypeId())) {
                throw new BusinessException(400, "发货行与产品不匹配")
                        .withCode("DELIVERY_ITEM_PRODUCT_MISMATCH");
            }
        }
        SalesOrder salesOrder = resolveSalesOrder(factoryId, deliveryItem);
        boolean prestockedCustomerStock = isPrestockedCustomerStock(salesOrder);

        // T4-D5 (#572) + 🔴 G1 (2026-07-03): warehouse discovery.
        //   - EXPLICIT sourceWarehouseCode → FIFO within that warehouse (respect explicit choice).
        //   - BLANK (common case) → FEFO across ALL shippable (non-RD) warehouses, so FG produced
        //     into WH-WKS / FINISHED / transferred to WH-LOG is discoverable. Fixes Steve #1 bug
        //     where a blank source hard-defaulted to a single WH-LOG and returned empty.
        boolean hasExplicitSource = sourceWarehouseCode != null && !sourceWarehouseCode.isBlank();
        // 本单有预留时，整批被自己预留 (可用=0) 的批次也要能推荐 —— 换成与发货扣减相同的候选 (不减预留)。
        boolean hasOwnReservation = !prestockedCustomerStock && salesOrder != null
                && !reservationLedgerService.findActiveRows(factoryId, salesOrder.getId()).isEmpty();
        List<FinishedGoodsBatch> batches;
        // 错误提示也列出物理库存仍在、但已被预留的同范围批次。
        if (hasOwnReservation || (includeUnavailable && !prestockedCustomerStock)) {
            batches = shippableForReservedOrder(factoryId, salesOrder, productTypeId, sourceWarehouseCode);
        } else if (hasExplicitSource) {
            String warehouseId = warehouseResolver.resolveId(factoryId, sourceWarehouseCode);
            batches = prestockedCustomerStock
                    ? finishedGoodsBatchRepository.findShippablePrestockedBatchesByWarehouse(
                            factoryId, productTypeId, warehouseId,
                            salesOrder.getCustomerId(), salesOrder.getId())
                    : SalesFinishedGoodsOwnershipGuard.requiresCustomerOwnedStock(salesOrder)
                    ? finishedGoodsBatchRepository.findAvailableCustomerOwnedBatchesByWarehouse(
                            factoryId, productTypeId, warehouseId,
                            salesOrder.getCustomerId(), salesOrder.getId())
                    : finishedGoodsBatchRepository.findAvailableBatchesFifoByWarehouse(
                            factoryId, productTypeId, warehouseId);
        } else {
            batches = prestockedCustomerStock
                    ? finishedGoodsBatchRepository.findShippablePrestockedBatchesAllWarehousesExcluding(
                            factoryId, productTypeId, WarehouseCodes.WH_RD,
                            salesOrder.getCustomerId(), salesOrder.getId())
                    : SalesFinishedGoodsOwnershipGuard.requiresCustomerOwnedStock(salesOrder)
                    ? finishedGoodsBatchRepository.findAvailableCustomerOwnedBatchesFefoAllWarehousesExcluding(
                            factoryId, productTypeId, WarehouseCodes.WH_RD,
                            salesOrder.getCustomerId(), salesOrder.getId())
                    : finishedGoodsBatchRepository.findAvailableBatchesFefoAllWarehousesExcluding(
                            factoryId, productTypeId, WarehouseCodes.WH_RD);
        }
        // 过期批次不推荐 (到期日早于今天, 东八区; 到期日当天仍可发): 分配对话框里选不到它,
        // autoAllocateFifo 也挑不到它。即使绕过推荐直接提交, allocateBatches 的 saleability 闸照样拒。
        int expiredSkipped = batches.size();
        batches = FinishedGoodsBatchSaleabilityGuard.excludeExpired(
                batches, com.cretas.aims.util.InventoryExpiry.today());
        expiredSkipped -= batches.size();

        List<Map<String, Object>> result = new ArrayList<>();
        BigDecimal remaining = requiredQty;
        ActiveAllocations holds = activeAllocations(factoryId, batches,
                deliveryItem == null ? null : deliveryItem.getId().toString(),
                salesOrder == null ? null : salesOrder.getId(), true);
        int skippedUnitMismatch = 0;
        List<Map<String, Object>> skippedHolds = new ArrayList<>();

        for (var batch : batches) {
            if (remaining.compareTo(BigDecimal.ZERO) <= 0) break;
            boolean specMismatch = packagingMismatch(batch, deliveryItem);
            if (skipPackagingMismatch && specMismatch) continue;
            BigDecimal availableNative = prestockedCustomerStock
                    ? reservationLedgerService.getActiveReservedForOrderAndBatch(
                            salesOrder.getId(), batch.getId())
                    : shippable(salesOrder, batch);
            if (holds.problems().containsKey(batch.getId())) {
                // Automatic allocation and its shortage diagnostic must fail before computing a deficit.
                if (heldSkipped != null) requireKnownHold(holds, batch);
                skippedHolds.add(Map.of("batchId", batch.getId(), "batchNumber", batch.getBatchNumber(),
                        "code", "FG_ALLOCATION_UNKNOWN", "message", ErrorMessages.text("inventory.holdUnknown",
                                "batch", batch.getBatchNumber()), "hint", ErrorMessages.text("inventory.holdUnknownHint")));
                continue;
            }
            availableNative = availableNative.subtract(holds.quantities().getOrDefault(batch.getId(), BigDecimal.ZERO))
                    .max(BigDecimal.ZERO);
            if (!includeUnavailable && availableNative.signum() <= 0) continue;

            // 🔴 C1: convert this batch's native available quantity into targetUnit BEFORE it's
            // compared/summed against `remaining` (also in targetUnit). Batches whose native unit
            // can't be converted (缺 gramsPerUnit / 不兼容计数单位) are skipped — honest-null, never
            // silently mixed into the FEFO math.
            BigDecimal availableInTargetUnit = targetUnit == null
                    ? availableNative // 目标单位未知(极端: 产品无默认单位且调用方未传) — 向后兼容, 不换算
                    : convertBatchToDeliveryUnit(
                            availableNative, batch, deliveryItem, targetUnit, gramsPerUnit);
            if (availableInTargetUnit == null) {
                skippedUnitMismatch++;
                log.warn("FIFO 推荐跳过批次(单位不可换算): factoryId={}, batchId={}, batchUnit={}, targetUnit={}, gramsPerUnit={}",
                        factoryId, batch.getId(), batch.getUnit(), targetUnit, gramsPerUnit);
                continue;
            }
            if (!includeUnavailable && availableInTargetUnit.signum() <= 0) continue;
            if (heldSkipped != null && held(factoryId, batch)) {
                heldSkipped.add(HeldFinishedGoods.label(batch));
                continue;
            }

            BigDecimal allocate = remaining.min(availableInTargetUnit.max(BigDecimal.ZERO));
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("batchId", batch.getId());
            rec.put("batchNumber", batch.getBatchNumber());
            rec.put("storageLocation", batch.getStorageLocation());
            rec.put("productionDate", batch.getProductionDate() != null ? batch.getProductionDate().toString() : null);
            rec.put("expireDate", batch.getExpireDate() != null ? batch.getExpireDate().toString() : null);
            // 🔴 UX2: expose the batch's own native unit + the (converted, comparable) available/
            // recommended quantities in targetUnit, so the allocation dialog never shows a bare
            // number without a unit, and never mixes units across rows.
            rec.put("unit", targetUnit != null ? targetUnit : batch.getUnit());
            rec.put("batchNativeUnit", batch.getUnit());
            rec.put("availableQuantity", availableInTargetUnit);
            rec.put("recommendedQuantity", allocate);
            // O-309-1: 规格不一致的批次仍然列出来, 但要让人看见要确认什么
            rec.put("packagingMismatch", specMismatch);
            if (specMismatch) {
                rec.put("batchPackagingLabel", packagingLabel(batch.getPackagingUnit(),
                        batch.getPackagingBaseUnit(), batch.getPackagingFactor()));
                rec.put("linePackagingLabel", packagingLabel(deliveryItem.getPackagingUnit(),
                        deliveryItem.getPackagingBaseUnit(), deliveryItem.getPackagingFactor()));
            }
            result.add(rec);
            remaining = remaining.subtract(allocate);
        }

        // Preserve the list contract. With no picks, return diagnostics alone, without a fictitious quantity.
        if (!skippedHolds.isEmpty()) {
            if (result.isEmpty()) result.add(new LinkedHashMap<>());
            result.getFirst().put("skippedHolds", skippedHolds);
        }
        log.info("FIFO 成品推荐: factoryId={}, productTypeId={}, requiredQty={}, unit={}, batches={}, skippedUnitMismatch={}, skippedExpired={}, fulfilled={}",
                factoryId, productTypeId, requiredQty, targetUnit, result.size(), skippedUnitMismatch,
                expiredSkipped, remaining.compareTo(BigDecimal.ZERO) <= 0);

        return result;
    }

    /**
     * 自动分配的扣留判定: 与发货扣减前的检查同一口径 ({@code QcReleaseService#assertFinishedGoodsHoldsClear})。
     * 这里不加锁, 只决定推荐谁; 真正扣减时 {@code SalesServiceImpl} 在锁内再查一次, 期间新出现的扣留照样 409。
     */
    private boolean held(String factoryId, FinishedGoodsBatch batch) {
        if (qcReleaseService == null) {
            return false;
        }
        try {
            qcReleaseService.assertFinishedGoodsHoldsClear(factoryId, batch);
            return false;
        } catch (BusinessException hold) {
            if (!Integer.valueOf(409).equals(hold.getCode())) {
                throw hold;
            }
            log.info("自动分配跳过被扣留的成品批次: factoryId={}, batchId={}, batchNumber={}, reason={}",
                    factoryId, batch.getId(), batch.getBatchNumber(), hold.getMessage());
            return true;
        }
    }

    /**
     * 发货行所属的发货单。⛔ 不能只读 {@code item.getDeliveryRecord()}: 那个关联是
     * insertable=false 的只读映射, 同一事务里刚新建的发货行 (createDeliveryShipment 子发运)
     * 只写了 {@code deliveryRecordId}, 关联在持久化上下文里一直是 null —— 按 null 判,
     * 代加工订单就被当成「未关联订单的普通发货」, 预填写进了公司库存
     * (ERP-S3-TOLL-DELIVERY-PREFILL-COMPANY-FG-001)。所以关联为空时按外键列再取一次。
     */
    private SalesDeliveryRecord deliveryRecordOf(SalesDeliveryItem item) {
        if (item == null) {
            return null;
        }
        if (item.getDeliveryRecord() != null) {
            return item.getDeliveryRecord();
        }
        if (item.getDeliveryRecordId() == null || deliveryRecordRepository == null) {
            return null;
        }
        return deliveryRecordRepository.findById(item.getDeliveryRecordId()).orElse(null);
    }

    private static boolean belongsToFactory(String factoryId, SalesDeliveryRecord delivery) {
        return delivery != null && factoryId.equals(delivery.getFactoryId());
    }

    private static BusinessException deliveryItemNotFound(String deliveryItemId) {
        return new BusinessException(404, "发货行不存在: " + deliveryItemId)
                .withHint("请刷新发货单后重新选择").withHintTarget("deliveryItemId");
    }

    private SalesOrder resolveSalesOrder(String factoryId, SalesDeliveryItem item) {
        SalesDeliveryRecord delivery = deliveryRecordOf(item);
        if (delivery == null || delivery.getSalesOrderId() == null) {
            return null; // legacy/unlinked delivery remains company-stock only
        }
        SalesOrder order = salesOrderRepository.findById(delivery.getSalesOrderId())
                .orElseThrow(() -> new BusinessException(409, "发货单关联的销售订单不存在")
                        .withCode("DELIVERY_SALES_ORDER_NOT_FOUND")
                        .withHint("该发货单关联的销售订单可能已被作废或删除，请核对订单状态；"
                                + "如订单确已作废，请改为公司库存发货或重新关联有效订单"));
        if (!factoryId.equals(order.getFactoryId())) {
            throw new BusinessException(403, "发货单关联的销售订单不属于当前工厂")
                    .withCode("DELIVERY_SALES_ORDER_CROSS_FACTORY");
        }
        return order;
    }

    /** 该批本单能发的量：未预留 + 本单 ACTIVE 预留；没有关联订单的发货只有未预留。 */
    private BigDecimal shippable(SalesOrder order, FinishedGoodsBatch batch) {
        return order == null ? batch.getAvailableQuantity() : reservationLedgerService.shippableIn(order.getId(), batch);
    }

    /** 与 {@code SalesServiceImpl.deductFinishedGoodsAmounts} 的候选相同；指定来源仓时保持原推荐的生产日期序。 */
    private List<FinishedGoodsBatch> shippableForReservedOrder(String factoryId, SalesOrder order,
            String productTypeId, String sourceWarehouseCode) {
        boolean customerOwned = SalesFinishedGoodsOwnershipGuard.requiresCustomerOwnedStock(order);
        if (sourceWarehouseCode == null || sourceWarehouseCode.isBlank()) {
            return customerOwned
                    ? finishedGoodsBatchRepository.findShippableCustomerOwnedBatchesAllWarehousesExcluding(
                            factoryId, productTypeId, WarehouseCodes.WH_RD, order.getCustomerId(), order.getId())
                    : finishedGoodsBatchRepository.findShippableBatchesAllWarehousesExcluding(
                            factoryId, productTypeId, WarehouseCodes.WH_RD);
        }
        String warehouseId = warehouseResolver.resolveId(factoryId, sourceWarehouseCode);
        return customerOwned
                ? finishedGoodsBatchRepository.findShippableCustomerOwnedBatchesByWarehouse(
                        factoryId, productTypeId, warehouseId, order.getCustomerId(), order.getId())
                : finishedGoodsBatchRepository.findShippableBatchesByWarehouse(
                        factoryId, productTypeId, warehouseId).stream()
                        .sorted(java.util.Comparator.comparing(FinishedGoodsBatch::getProductionDate,
                                java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
                        .toList();
    }

    private boolean isPrestockedCustomerStock(SalesOrder order) {
        return order != null
                && order.getCustomerStockFulfillmentMode()
                == CustomerStockFulfillmentMode.PRESTOCKED;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, BigDecimal> heldByOtherOrders(Collection<FinishedGoodsBatch> batches, String salesOrderId) {
        Map<String, BigDecimal> held = new HashMap<>();
        batches.stream().collect(Collectors.groupingBy(FinishedGoodsBatch::getFactoryId))
                .forEach((factoryId, ofFactory) -> {
                    ActiveAllocations active = activeAllocations(factoryId, ofFactory, null, salesOrderId, false);
                    held.putAll(active.quantities());
                    ofFactory.forEach(batch -> requireKnownHold(active, batch));
                });
        return held;
    }

    private static void requireKnownHold(ActiveAllocations active, FinishedGoodsBatch batch) {
        BusinessException problem = active.problems().get(batch.getId());
        if (problem != null) {
            throw new BusinessException(409, ErrorMessages.text("inventory.holdUnknown",
                    "batch", batch.getBatchNumber()), problem)
                    .withCode("FG_ALLOCATION_UNKNOWN")
                    .withHint(ErrorMessages.text("inventory.holdUnknownHint"));
        }
    }

    /** 本行之外的有效占用（批次行已被调用方锁住）；无法核算时拒绝分配。 */
    private BigDecimal activeAllocatedNativeExcludingCurrent(
            String factoryId, FinishedGoodsBatch batch, String currentDeliveryItemId, String currentSalesOrderId) {
        ActiveAllocations active = activeAllocations(
                factoryId, List.of(batch), currentDeliveryItemId, currentSalesOrderId, true);
        BusinessException problem = active.problems().get(batch.getId());
        if (problem != null) {
            throw problem;
        }
        return active.quantities().getOrDefault(batch.getId(), BigDecimal.ZERO);
    }

    /** 各批次（批次单位）被有效发货分配占用的量；占用记录无法核算的批次给出原因。 */
    private record ActiveAllocations(Map<String, BigDecimal> quantities, Map<String, BusinessException> problems) {
    }

    /**
     * 草稿 / 待仓库确认 / 已拣货的发货行占用的量。别的订单的占用，被它自己在该批的 ACTIVE 预留盖住的部分
     * 已经不在批次可用量里，只有超出的部分才算；没有关联订单的发货全算。所有批次一次取数。
     *
     * @param countOwnOrder 当前订单其它发货行的占用算不算（分配时算：它们分的是同一份本单预留；预留时不算）
     */
    private ActiveAllocations activeAllocations(String factoryId, Collection<FinishedGoodsBatch> batches,
                                                String excludedDeliveryItemId, String currentSalesOrderId,
                                                boolean countOwnOrder) {
        Map<String, BigDecimal> quantities = new HashMap<>();
        Map<String, BusinessException> problems = new HashMap<>();
        Map<String, FinishedGoodsBatch> batchById = batches.stream()
                .collect(Collectors.toMap(FinishedGoodsBatch::getId, batch -> batch));
        List<SalesDeliveryItemBatchAllocation> existing = batchById.isEmpty() ? List.of()
                : allocationRepository.findByFactoryIdAndFinishedGoodsBatchIdIn(factoryId, batchById.keySet()).stream()
                        .filter(allocation -> excludedDeliveryItemId == null
                                || !excludedDeliveryItemId.equals(allocation.getDeliveryItemId()))
                        .toList();
        if (existing.isEmpty()) {
            return new ActiveAllocations(quantities, problems);
        }
        Map<Long, SalesDeliveryItem> itemById = deliveryItemRepository.findAllById(existing.stream()
                        .map(SalesDeliveryBatchAllocationServiceImpl::allocatedItemId).filter(Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(SalesDeliveryItem::getId, item -> item));
        Map<String, SalesDeliveryRecord> deliveryById = deliveryRecordRepository == null ? Map.of()
                : deliveryRecordRepository.findAllById(itemById.values().stream()
                                .map(SalesDeliveryItem::getDeliveryRecordId).filter(Objects::nonNull).distinct().toList())
                        .stream().collect(Collectors.toMap(SalesDeliveryRecord::getId, record -> record));
        Map<String, BigDecimal> gramsByProduct = new HashMap<>();
        productTypeRepository.findAllById(batches.stream().map(FinishedGoodsBatch::getProductTypeId)
                        .filter(Objects::nonNull).distinct().toList())
                .forEach(product -> gramsByProduct.put(product.getId(), product.getGramsPerUnit()));

        Map<String, Map<String, BigDecimal>> byOtherOrder = new HashMap<>();
        for (SalesDeliveryItemBatchAllocation allocation : existing) {
            FinishedGoodsBatch batch = batchById.get(allocation.getFinishedGoodsBatchId());
            Long otherItemId = allocatedItemId(allocation);
            if (otherItemId == null) {
                problems.putIfAbsent(batch.getId(), new BusinessException(409, "批次存在无法识别的历史发货占用，不能继续分配")
                        .withCode("BATCH_ALLOCATION_IDENTITY_INVALID")
                        .withHint("请更换其他成品批次进行分配；该批次存在无法识别的历史占用记录"));
                continue;
            }
            SalesDeliveryItem otherItem = itemById.get(otherItemId);
            if (otherItem == null) {
                problems.putIfAbsent(batch.getId(), new BusinessException(409, "批次存在失去发货行关联的占用记录")
                        .withCode("BATCH_ALLOCATION_IDENTITY_INVALID")
                        .withHint("请更换其他成品批次进行分配；该批次存在已失效的发货行占用记录"));
                continue;
            }
            SalesDeliveryRecord delivery = otherItem.getDeliveryRecord() != null
                    ? otherItem.getDeliveryRecord() : deliveryById.get(otherItem.getDeliveryRecordId());
            if (delivery != null) {
                var status = delivery.getStatus();
                if (status != com.cretas.aims.entity.enums.SalesDeliveryStatus.DRAFT
                        && status != com.cretas.aims.entity.enums.SalesDeliveryStatus.PENDING_WAREHOUSE_CONFIRM
                        && status != com.cretas.aims.entity.enums.SalesDeliveryStatus.PICKED) {
                    continue;
                }
            }
            String otherOrderId = delivery != null ? delivery.getSalesOrderId() : null;
            boolean ownOrder = otherOrderId != null && otherOrderId.equals(currentSalesOrderId);
            if (ownOrder && !countOwnOrder) {
                continue;
            }
            if (!Objects.equals(batch.getProductTypeId(), otherItem.getProductTypeId())) {
                problems.putIfAbsent(batch.getId(), new BusinessException(409, "同一成品批次存在产品身份不一致的发货占用")
                        .withCode("BATCH_ALLOCATION_PRODUCT_MISMATCH")
                        .withHint("请更换其他成品批次进行分配；该批次的占用记录存在产品不一致的问题"));
                continue;
            }
            String allocationUnit = allocation.getUnit() != null
                    ? allocation.getUnit() : otherItem.getUnit();
            BigDecimal nativeQuantity = FgQuantityUnitConverter.convertWithPackaging(
                    allocation.getAllocatedQty(),
                    allocationUnit,
                    batch.getUnit(),
                    gramsByProduct.get(batch.getProductTypeId()),
                    otherItem.getPackagingUnit(),
                    otherItem.getPackagingBaseUnit(),
                    otherItem.getPackagingFactor(),
                    batch.getPackagingUnit(),
                    batch.getPackagingBaseUnit(),
                    batch.getPackagingFactor());
            if (nativeQuantity == null) {
                problems.putIfAbsent(batch.getId(), new BusinessException(409, "批次存在单位无法换算的有效发货占用")
                        .withCode("ACTIVE_BATCH_ALLOCATION_UNIT_UNRESOLVED")
                        .withHint("请更换其他成品批次进行分配；该批次现有占用记录的计量单位无法与本次发货单位换算"));
                continue;
            }
            if (otherOrderId == null || ownOrder) {
                quantities.merge(batch.getId(), nativeQuantity, BigDecimal::add);
            } else {
                byOtherOrder.computeIfAbsent(batch.getId(), id -> new HashMap<>())
                        .merge(otherOrderId, nativeQuantity, BigDecimal::add);
            }
        }
        if (!byOtherOrder.isEmpty()) {
            Map<String, Map<String, BigDecimal>> reserved =
                    reservationLedgerService.activeReservedByBatchAndOrder(byOtherOrder.keySet());
            byOtherOrder.forEach((batchId, orders) -> orders.forEach((orderId, quantity) -> quantities.merge(batchId,
                    quantity.subtract(reserved.getOrDefault(batchId, Map.of()).getOrDefault(orderId, BigDecimal.ZERO))
                            .max(BigDecimal.ZERO), BigDecimal::add)));
        }
        return new ActiveAllocations(quantities, problems);
    }

    private static Long allocatedItemId(SalesDeliveryItemBatchAllocation allocation) {
        try {
            return Long.valueOf(allocation.getDeliveryItemId());
        } catch (NumberFormatException error) {
            return null;
        }
    }

    /**
     * 成品批和发货行都带完整规格快照、且不是同一个规格 (O-309-1)。
     * 任一方缺规格 ⇒ 不知道算不算一致, 不在这里判: 单位相同照常, 单位不同由下面的换算如实给结果,
     * 换算不了就报 BATCH_UNIT_CONVERSION_UNRESOLVED, ⛔ 不猜。
     */
    private static boolean packagingMismatch(FinishedGoodsBatch batch, SalesDeliveryItem item) {
        if (item == null
                || !FgQuantityUnitConverter.hasPackagingSpec(
                        batch.getPackagingUnit(), batch.getPackagingBaseUnit(), batch.getPackagingFactor())
                || !FgQuantityUnitConverter.hasPackagingSpec(
                        item.getPackagingUnit(), item.getPackagingBaseUnit(), item.getPackagingFactor())) {
            return false;
        }
        // 工单成品以基础单位保有库存时，按发货行快照换算实扣量。批次快照供追溯折箱。
        if (batch.getProductionPlanId() != null
                && !Objects.equals(UnitContractServiceImpl.crossLanguageCode(batch.getUnit()),
                        UnitContractServiceImpl.crossLanguageCode(batch.getPackagingUnit()))) {
            return false;
        }
        return !FgQuantityUnitConverter.samePackagingSpec(
                batch.getPackagingUnit(), batch.getPackagingBaseUnit(), batch.getPackagingFactor(),
                item.getPackagingUnit(), item.getPackagingBaseUnit(), item.getPackagingFactor());
    }

    private static com.cretas.aims.entity.sales.SalesPackagingConversionConfirmation conversionConfirmation(
            String factoryId, SalesDeliveryRecord delivery, SalesDeliveryItem item, FinishedGoodsBatch batch,
            BatchAllocationDTO dto, Long actorUserId, java.time.LocalDateTime confirmedAt) {
        var row = new com.cretas.aims.entity.sales.SalesPackagingConversionConfirmation();
        row.setFactoryId(factoryId);
        row.setDeliveryRecordId(delivery != null ? delivery.getId() : item.getDeliveryRecordId());
        row.setDeliveryItemId(String.valueOf(item.getId()));
        row.setFinishedGoodsBatchId(batch.getId());
        row.setBatchNumber(batch.getBatchNumber());
        row.setAllocatedQty(dto.getAllocatedQty());
        row.setUnit(item.getUnit());
        row.setFromPackagingUnit(batch.getPackagingUnit());
        row.setFromPackagingBaseUnit(batch.getPackagingBaseUnit());
        row.setFromPackagingFactor(batch.getPackagingFactor());
        row.setToPackagingUnit(item.getPackagingUnit());
        row.setToPackagingBaseUnit(item.getPackagingBaseUnit());
        row.setToPackagingFactor(item.getPackagingFactor());
        row.setConfirmedBy(actorUserId);
        row.setConfirmedAt(confirmedAt);
        return row;
    }

    private static String packagingLabel(String packagingUnit, String baseUnit, BigDecimal factor) {
        return "1" + UnitDisplayNames.display(packagingUnit) + "="
                + factor.stripTrailingZeros().toPlainString() + UnitDisplayNames.display(baseUnit);
    }

    private static BusinessException packagingMismatchError(FinishedGoodsBatch batch, SalesDeliveryItem item) {
        String batchLabel = packagingLabel(batch.getPackagingUnit(), batch.getPackagingBaseUnit(), batch.getPackagingFactor());
        String lineLabel = packagingLabel(item.getPackagingUnit(), item.getPackagingBaseUnit(), item.getPackagingFactor());
        return new BusinessException(409, "成品批次 " + batch.getBatchNumber() + " 的规格（"
                + batchLabel + "）与发货行规格（" + lineLabel
                + "）不一致，需要确认换算后才能分配")
                .withCode("BATCH_PACKAGING_SPEC_MISMATCH")
                .withHint("请换一个规格一致的批次；确需用这批，核对换算后确认再分配")
                .withHintTarget("finishedGoodsBatchId");
    }

    private BigDecimal convertBatchToDeliveryUnit(
            BigDecimal quantity,
            FinishedGoodsBatch batch,
            SalesDeliveryItem deliveryItem,
            String targetUnit,
            BigDecimal gramsPerUnit) {
        return FgQuantityUnitConverter.convertWithPackaging(
                quantity,
                batch.getUnit(),
                targetUnit,
                gramsPerUnit,
                batch.getPackagingUnit(),
                batch.getPackagingBaseUnit(),
                batch.getPackagingFactor(),
                deliveryItem != null ? deliveryItem.getPackagingUnit() : null,
                deliveryItem != null ? deliveryItem.getPackagingBaseUnit() : null,
                deliveryItem != null ? deliveryItem.getPackagingFactor() : null);
    }

    private boolean sameAllocationPayload(
            List<SalesDeliveryItemBatchAllocation> current, List<BatchAllocationDTO> requested) {
        if (current == null || requested == null || current.size() != requested.size()) return false;
        Map<String, BigDecimal> currentByBatch = current.stream().collect(java.util.stream.Collectors.toMap(
                SalesDeliveryItemBatchAllocation::getFinishedGoodsBatchId,
                SalesDeliveryItemBatchAllocation::getAllocatedQty,
                BigDecimal::add));
        Map<String, BigDecimal> requestedByBatch = requested.stream()
                .filter(dto -> dto.getFinishedGoodsBatchId() != null && dto.getAllocatedQty() != null)
                .collect(java.util.stream.Collectors.toMap(
                        BatchAllocationDTO::getFinishedGoodsBatchId,
                        BatchAllocationDTO::getAllocatedQty,
                        BigDecimal::add));
        if (currentByBatch.size() != requestedByBatch.size()) return false;
        return currentByBatch.entrySet().stream().allMatch(entry -> {
            BigDecimal requestedQty = requestedByBatch.get(entry.getKey());
            return requestedQty != null && requestedQty.compareTo(entry.getValue()) == 0;
        });
    }

    @Override
    public List<String> warehousesWithAvailableStock(String factoryId, String productTypeId) {
        if (factoryId == null || factoryId.isBlank() || productTypeId == null || productTypeId.isBlank()) {
            return List.of();
        }
        return finishedGoodsBatchRepository
                .findWarehouseCodesWithAvailableStock(factoryId, productTypeId, WarehouseCodes.WH_RD);
    }

    @Override
    @Transactional
    public boolean autoAllocateFifo(String factoryId, String deliveryItemId, String productTypeId,
                                    BigDecimal requiredQty, String unit, String sourceWarehouseCode) {
        if (finishedGoodsReservationLock != null) {
            finishedGoodsReservationLock.beforeMultiBatchWrite(factoryId);
        }
        if (requiredQty == null || requiredQty.signum() <= 0) {
            return true;   // 这一行没有要发的量, 不需要分配
        }
        List<BatchAllocationDTO> picks = fifoPicks(
                factoryId, deliveryItemId, productTypeId, requiredQty, unit, sourceWarehouseCode);
        if (picks == null) {
            BusinessException mismatch = packagingMismatchShortfall(
                    factoryId, deliveryItemId, productTypeId, requiredQty, unit, sourceWarehouseCode);
            if (mismatch != null) {
                throw mismatch;
            }
            return false;
        }
        allocateBatches(factoryId, deliveryItemId, picks);
        log.info("[自动分配FIFO] factory={} item={} 已分配 {} 个批次, 合计={}",
                factoryId, deliveryItemId, picks.size(), requiredQty);
        return true;
    }

    @Override
    @Transactional(readOnly = true)
    public List<HeldBatchNotice> heldStockReason(String factoryId, String deliveryItemId, String productTypeId, String sourceWarehouseCode) {
        SalesDeliveryItem item = deliveryItemId == null || deliveryItemId.isBlank() ? null
                : deliveryItemRepository.findByIdAndDeliveryRecordFactoryId(Long.valueOf(deliveryItemId), factoryId)
                        .orElse(null);
        return HeldFinishedGoods.explain(finishedGoodsBatchRepository, warehouseResolver, reservationLedgerService,
                factoryId, resolveSalesOrder(factoryId, item), productTypeId, sourceWarehouseCode);
    }

    @Override
    public BusinessException fifoShipmentShortfall(String factoryId, SalesDeliveryRecord delivery, SalesDeliveryItem item) {
        SalesOrder order = resolveSalesOrder(factoryId, item);
        ProductType product = productTypeRepository.findById(item.getProductTypeId()).orElse(null);
        String unit = item.getUnit();
        if ((unit == null || unit.isBlank()) && product != null) {
            unit = product.getUnit();
        }
        BigDecimal missing = item.getDeliveredQuantity();
        List<String> batches = new ArrayList<>();
        Set<String> heldSkipped = new java.util.LinkedHashSet<>();
        for (Map<String, Object> row : recommend(factoryId, String.valueOf(item.getId()), item.getProductTypeId(),
                item.getDeliveredQuantity(), unit, item.getSourceWarehouseCode(), true, true, heldSkipped)) {
            batches.add((String) row.get("batchNumber"));
            missing = missing.subtract((BigDecimal) row.get("recommendedQuantity"));
        }
        String message = ShipmentStockShortage.message(factoryId, productTypeRepository, "inventory.shipmentStockShortfall",
                order, delivery, item, batches, missing, unit, product == null ? null : product.getGramsPerUnit());
        var held = HeldFinishedGoods.explain(finishedGoodsBatchRepository, warehouseResolver, reservationLedgerService,
                factoryId, order, item.getProductTypeId(), item.getSourceWarehouseCode());
        message += HeldFinishedGoods.text(held);
        String hint = ErrorMessages.text(held.isEmpty() ? "inventory.shipmentFifoShortfallHint"
                : "inventory.shipmentHeldBatchesSkippedHint");
        if (!heldSkipped.isEmpty()) {
            message += ErrorMessages.text("inventory.shipmentHeldBatchesSkipped",
                    "count", String.valueOf(heldSkipped.size()), "batches", String.join(", ", heldSkipped));
            hint = ErrorMessages.text("inventory.shipmentHeldBatchesSkippedHint");
        }
        return new BusinessException(409, message)
                .withHeldBatches(held).withHint(hint).withHintTarget("库存");
    }

    @Override
    @Transactional
    public AutoAllocationOutcome prefillFifo(String factoryId, String deliveryItemId, String productTypeId,
                                             BigDecimal requiredQty, String unit, String sourceWarehouseCode) {
        if (finishedGoodsReservationLock != null) {
            finishedGoodsReservationLock.beforeMultiBatchWrite(factoryId);
        }
        if (requiredQty == null || requiredQty.signum() <= 0) {
            return AutoAllocationOutcome.done();
        }
        // ⛔ 业务异常必须在本方法里接住: 一旦穿过事务代理, 外层的子发运创建就只能回滚 (Q3)。
        //    本方法内的调用都是自调用 (不过代理), 写入只在 allocateBatches 全部校验通过之后才发生。
        try {
            List<BatchAllocationDTO> picks = fifoPicks(
                    factoryId, deliveryItemId, productTypeId, requiredQty, unit, sourceWarehouseCode);
            if (picks == null) {
                BusinessException mismatch = packagingMismatchShortfall(
                        factoryId, deliveryItemId, productTypeId, requiredQty, unit, sourceWarehouseCode);
                if (mismatch != null) {
                    return AutoAllocationOutcome.notAllocated(mismatch.getErrorCode(), mismatch.getMessage(),
                            mismatch.getActionHint());
                }
                var held = heldStockReason(factoryId, deliveryItemId, productTypeId, sourceWarehouseCode);
                if (!held.isEmpty()) {
                    return AutoAllocationOutcome.notAllocated(AutoAllocationOutcome.CODE_STOCK_SHORTFALL,
                            HeldFinishedGoods.text(held), ErrorMessages.text("inventory.shipmentHeldBatchesSkippedHint"));
                }
                return AutoAllocationOutcome.notAllocated(AutoAllocationOutcome.CODE_STOCK_SHORTFALL,
                        "可用成品库存不够本行数量（需要 " + requiredQty.stripTrailingZeros().toPlainString()
                                + UnitDisplayNames.display(unit) + "），没有自动分配批次",
                        "补货或调拨后在「分配批次」里分配；也可以少发");
            }
            allocateBatches(factoryId, deliveryItemId, picks);
            return AutoAllocationOutcome.done();
        } catch (BusinessException e) {
            log.warn("[子发运预填] 未自动分配 factory={} item={} code={} reason={}",
                    factoryId, deliveryItemId, e.getErrorCode(), e.getMessage());
            return AutoAllocationOutcome.notAllocated(
                    e.getErrorCode() != null ? e.getErrorCode() : "AUTO_ALLOCATION_REJECTED",
                    e.getMessage(), e.getActionHint());
        }
    }

    /**
     * 先进先出挑批次 (只挑规格一致或没有规格信息的批次: 自动分配没有人确认换算, O-309-1)。
     *
     * @return 凑够发货行数量的挑选结果; 凑不够 = null (⛔ 不做部分分配)
     */
    private List<BatchAllocationDTO> fifoPicks(String factoryId, String deliveryItemId, String productTypeId,
                                               BigDecimal requiredQty, String unit, String sourceWarehouseCode) {
        // O-309-1: 自动分配没有人确认换算, 所以只挑规格一致 (或没有规格信息) 的批次
        List<Map<String, Object>> candidates = recommend(
                factoryId, deliveryItemId, productTypeId, requiredQty, unit, sourceWarehouseCode, true, false,
                new java.util.LinkedHashSet<>());

        List<BatchAllocationDTO> picks = new ArrayList<>();
        BigDecimal remaining = requiredQty;
        for (Map<String, Object> c : candidates) {
            if (remaining.signum() <= 0) {
                break;
            }
            Object batchId = c.get("batchId");
            Object recommended = c.get("recommendedQuantity");
            if (batchId == null || recommended == null) {
                continue;
            }
            BigDecimal take = new BigDecimal(recommended.toString());
            if (take.signum() <= 0) {
                continue;
            }
            if (take.compareTo(remaining) > 0) {
                take = remaining;
            }
            BatchAllocationDTO dto = new BatchAllocationDTO();
            dto.setFinishedGoodsBatchId(String.valueOf(batchId));
            dto.setAllocatedQty(take);
            picks.add(dto);
            remaining = remaining.subtract(take);
        }

        // ⛔ 不做部分分配: 凑不够就一个都不写, 让调用方说清「还差多少」。
        //    分配一半再放行, 会让发货单带着一个对不上的数进下游。
        if (remaining.signum() > 0 || picks.isEmpty()) {
            log.warn("[自动分配FIFO] 库存不足 factory={} item={} 需要={} 还差={}",
                    factoryId, deliveryItemId, requiredQty, remaining);
            return null;
        }
        return picks;
    }

    /**
     * 货其实在, 只是规格不一致才凑不够时, ⛔ 不能让调用方报「库存不足」: 那会让人去补货,
     * 而他要做的是确认换算。返回描述真实原因的异常 (由调用方决定抛出还是按值带回); 不是规格问题 = null。
     */
    private BusinessException packagingMismatchShortfall(
            String factoryId, String deliveryItemId, String productTypeId, BigDecimal requiredQty,
            String unit, String sourceWarehouseCode) {
        for (Map<String, Object> row : recommend(
                factoryId, deliveryItemId, productTypeId, requiredQty, unit, sourceWarehouseCode, false)) {
            if (Boolean.TRUE.equals(row.get("packagingMismatch"))) {
                return new BusinessException(409, "成品批次 " + row.get("batchNumber") + " 的规格（"
                        + row.get("batchPackagingLabel") + "）与发货行规格（" + row.get("linePackagingLabel")
                        + "）不一致，系统不会自动换算")
                        .withCode("BATCH_PACKAGING_SPEC_MISMATCH")
                        .withHint("请到电脑端「仓储管理 → 出货管理」确认这一单时核对换算，或换规格一致的货再发")
                        .withHintTarget("finishedGoodsBatchId");
            }
        }
        return null;
    }

    // 🔴 2026-09-02: 这里的 == 特意【没有】跟着缺陷 41 改成 <=。allocateBatches 现在允许
    // 分配合计 < deliveredQuantity (短发), 但 isFullyAllocated 回答的是不同的问题——
    // 「shipDelivery 还需不需要再跑一次 autoAllocateFifo 去补足差额」。一份已确认的短发分配
    // (0.98/1.00) 仍然「没补足」，shipDelivery 应该照常尝试补足(补不到就诚实报库存不足)，
    // 而不是被当成"已经分完了"直接放行——那会绕过库存真实性校验。
    @Override
    public boolean isFullyAllocated(String factoryId, String deliveryItemId) {
        BigDecimal sum = allocationRepository.sumAllocatedQtyByDeliveryItemId(factoryId, deliveryItemId);
        if (sum == null || sum.signum() == 0) {
            return false;
        }
        Long itemIdLong;
        try {
            itemIdLong = Long.valueOf(deliveryItemId);
        } catch (NumberFormatException e) {
            return false;
        }
        SalesDeliveryItem item = deliveryItemRepository.findById(itemIdLong).orElse(null);
        if (item == null || item.getDeliveredQuantity() == null) {
            return false;
        }
        return sum.compareTo(item.getDeliveredQuantity()) == 0;
    }
}
