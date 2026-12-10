package com.cretas.aims.service.orchestration;

import com.cretas.aims.dto.orchestration.LineItemMatch;
import com.cretas.aims.dto.orchestration.StockCheckResult;
import com.cretas.aims.entity.factory.WarehouseCodes;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.FgReservationLedger;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.enums.CustomerStockFulfillmentMode;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.inventory.FgQuantityUnitConverter;
import com.cretas.aims.service.inventory.FgReservationLedgerService;
import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;
import com.cretas.aims.service.sales.SalesDeliveryBatchAllocationService;
import com.cretas.aims.service.sales.FinishedGoodsBatchSaleabilityGuard;
import com.cretas.aims.service.sales.SalesFinishedGoodsOwnershipGuard;
import com.cretas.aims.util.InventoryExpiry;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 销售订单 → 成品库存 匹配与预留服务
 *
 * <p>职责：
 * <ol>
 *   <li>检查销售订单每个行项目的成品库存可用量（{@link #checkAvailability}）</li>
 *   <li>按 FEFO 策略（先到期先出）对指定产品类型的成品批次执行库存预留（{@link #reserveStock}）</li>
 * </ol>
 *
 * @author Cretas Team
 * @since 2026-02-19
 */
@Service
@RequiredArgsConstructor
public class InventoryMatchingService {

    private static final Logger log = LoggerFactory.getLogger(InventoryMatchingService.class);

    private static final String POOL_COMPANY = "COMPANY";

    private final SalesOrderRepository salesOrderRepository;
    private final FinishedGoodsBatchRepository finishedGoodsBatchRepository;
    private final WarehouseResolver warehouseResolver;
    private final FgReservationLedgerService reservationLedgerService;
    private final SalesDeliveryBatchAllocationService deliveryAllocations;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SalesOrderItemRepository salesOrderItemRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProductTypeRepository productTypeRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private FinishedGoodsRecallGuard finishedGoodsRecallGuard;

    /**
     * A5 集团联销 feature flag (PR #309 A5=C, 2026-05-10).
     *
     * <p>默认 {@code false} — 销售订单仅匹配 SO.factoryId 所在工厂的成品批次（单厂语义）。
     *
     * <p>设为 {@code true} 时进入"集团联销"模式：当前实现跳过 factoryId 过滤
     * （允许所有工厂的成品参与匹配 / 预留 — 等价于"集团池"语义）。
     * 未来引入 {@code factory_network} 表后，此处可替换为按销售组织受控的子集。
     *
     * <p>启用方式：在对应环境的 properties 文件中设置
     * {@code cretas.sales.cross-factory.enabled=true}，重启 JVM 即可。
     *
     * <p>详见 {@code docs/architecture/2026-05-10-feature-flag-cross-factory-sales.md}。
     */
    @Value("${cretas.sales.cross-factory.enabled:false}")
    private boolean crossFactoryEnabled;

    /**
     * The caller already holds the sales-order lock. PostgreSQL locks a single
     * batch set in ID order across every product before Hibernate reads it.
     * Matching and reservation keep using this set even if new stock appears.
     * Output made for another open order is dropped after the locks are held, so it
     * is judged on committed order states; this only ever narrows the locked set.
     *
     * @return 每条订单行（按行 id）可预留的批次，先到期先出；同一批次可出现在多行
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, List<FinishedGoodsBatch>> lockReservationCandidates(SalesOrder order) {
        return candidatesByLine(order, true);
    }

    private Map<String, List<FinishedGoodsBatch>> candidatesByLine(SalesOrder order, boolean lock) {
        List<SalesOrderItem> pendingLines = order.getItems().stream()
                .filter(item -> item.getPendingQuantity().signum() > 0 && item.getProductTypeId() != null)
                .toList();
        if (pendingLines.isEmpty()) {
            return Map.of();
        }
        String pool = reservationPool(order);
        boolean groupPool = crossFactoryEnabled && POOL_COMPANY.equals(pool);
        // 来源仓 → 该行可发货的仓（与发货扣减同一套）。锁的是各行并集，逐行再收窄。
        Map<String, Set<String>> warehousesBySource = new HashMap<>();
        if (!groupPool) {
            pendingLines.forEach(line -> warehousesBySource.computeIfAbsent(sourceKey(line),
                    source -> warehouseResolver.salesShipmentWarehouseIds(order.getFactoryId(), source)));
        }
        Set<String> warehouseIds = warehousesBySource.values().stream()
                .flatMap(Set::stream).collect(Collectors.toCollection(TreeSet::new));
        if (!groupPool && warehouseIds.isEmpty()) {
            log.warn("没有可发货的成品仓，跳过预留: factoryId={}, SO={}, sources={}",
                    order.getFactoryId(), order.getId(), warehousesBySource.keySet());
            return Map.of();
        }
        List<String> productIds = pendingLines.stream().map(SalesOrderItem::getProductTypeId).distinct().toList();
        List<FinishedGoodsBatch> found = lock
                ? finishedGoodsBatchRepository.lockReservationCandidates(order.getFactoryId(), productIds,
                        warehouseIds, groupPool, WarehouseCodes.WH_LOG, pool, order.getCustomerId(), order.getId())
                : finishedGoodsBatchRepository.findReservationCandidates(order.getFactoryId(), productIds,
                        warehouseIds, groupPool, WarehouseCodes.WH_LOG, pool, order.getCustomerId(), order.getId());
        // 为别的未完结订单生产的批次，是那张订单的差额来源：谁都能先发，但不能被别单预留走。
        Set<String> producedForOthers = !POOL_COMPANY.equals(pool) || found.isEmpty() ? Set.of()
                : Set.copyOf(finishedGoodsBatchRepository.findBatchIdsProducedForOtherOpenOrders(
                        found.stream().map(FinishedGoodsBatch::getId).toList(), order.getId()));
        List<FinishedGoodsBatch> sellable = FinishedGoodsBatchSaleabilityGuard
                .excludeExpired(found, InventoryExpiry.today()).stream()
                .filter(batch -> !producedForOthers.contains(batch.getId()))
                .sorted(Comparator.comparing(FinishedGoodsBatch::getExpireDate,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(FinishedGoodsBatch::getProductionDate,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(FinishedGoodsBatch::getId))
                .toList();
        Map<String, List<FinishedGoodsBatch>> byLine = new HashMap<>();
        for (SalesOrderItem line : pendingLines) {
            byLine.put(lineKey(line), sellable.stream()
                    .filter(batch -> line.getProductTypeId().equals(batch.getProductTypeId()))
                    .filter(batch -> groupPool
                            || warehousesBySource.get(sourceKey(line)).contains(batch.getWarehouseId()))
                    .toList());
        }
        return byLine;
    }

    private static String lineKey(SalesOrderItem line) {
        return String.valueOf(line.getId());
    }

    private static String sourceKey(SalesOrderItem line) {
        return line.getSourceWarehouseCode() == null ? "" : line.getSourceWarehouseCode();
    }

    /** 归属口径与发货扣减 (SalesServiceImpl.deductFinishedGoodsAmounts) 一致。 */
    private String reservationPool(SalesOrder order) {
        if (isPrestockedCustomerOrder(order)) {
            return "PRESTOCKED";
        }
        return SalesFinishedGoodsOwnershipGuard.requiresCustomerOwnedStock(order) ? "CUSTOMER_ORDER" : POOL_COMPANY;
    }

    /**
     * 检查已确认销售订单的成品库存可用性。
     * 对每个行项目，比较待发货数量与当前可用库存的差值。
     *
     * @param factoryId    工厂 ID
     * @param salesOrderId 销售订单 ID
     * @return 包含每个行项目库存匹配情况及整单是否可满足的检查结果
     * @throws BusinessException 若销售订单不存在
     */
    @Transactional(readOnly = true)
    public StockCheckResult checkAvailability(String factoryId, String salesOrderId) {
        return checkAvailability(factoryId, salesOrderId, null, false);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public StockCheckResult checkAvailability(String factoryId, String salesOrderId,
                                               Map<String, List<FinishedGoodsBatch>> lockedBatches) {
        return checkAvailability(factoryId, salesOrderId, Objects.requireNonNull(lockedBatches), false);
    }

    @Transactional(readOnly = true)
    public StockCheckResult checkAvailabilityForShortage(String factoryId, String salesOrderId) {
        return checkAvailability(factoryId, salesOrderId, null, true);
    }

    private StockCheckResult checkAvailability(String factoryId, String salesOrderId,
                                                Map<String, List<FinishedGoodsBatch>> lockedBatches,
                                                boolean includeOwnReservations) {
        SalesOrder so = salesOrderRepository.findById(salesOrderId)
                .filter(order -> !includeOwnReservations || factoryId.equals(order.getFactoryId()))
                .orElseThrow(() -> new BusinessException(404, "销售订单不存在: " + salesOrderId)
                        .withHint("请刷新销售订单列表后重新选择").withHintTarget("salesOrderId"));
        List<FgReservationLedger> ownReservations = includeOwnReservations
                ? reservationLedgerService.findActiveRows(factoryId, salesOrderId) : List.of();
        Map<String, FinishedGoodsBatch> reservedBatches = ownReservations.isEmpty() ? Map.of()
                : finishedGoodsBatchRepository.findAllById(ownReservations.stream()
                                .map(FgReservationLedger::getFinishedGoodsBatchId).distinct().toList())
                        .stream().collect(Collectors.toMap(FinishedGoodsBatch::getId, batch -> batch));
        Map<String, Long> pendingLinesPerProduct = includeOwnReservations ? so.getItems().stream()
                .filter(line -> line.getProductTypeId() != null && line.getPendingQuantity().signum() > 0)
                .collect(Collectors.groupingBy(SalesOrderItem::getProductTypeId, Collectors.counting())) : Map.of();
        Map<String, BigDecimal> remainingFreeByBatch = new HashMap<>();
        Map<String, BigDecimal> remainingReservedByBatch = new HashMap<>();

        Map<String, List<FinishedGoodsBatch>> candidates =
                lockedBatches != null ? lockedBatches : candidatesByLine(so, false);
        Map<String, BigDecimal> heldByOthers = heldByOtherOrders(
                candidates.values().stream().flatMap(List::stream).distinct().toList(), so.getId());

        List<LineItemMatch> matches = new ArrayList<>();
        boolean allSatisfied = true;

        for (SalesOrderItem item : so.getItems()) {
            BigDecimal pending = item.getPendingQuantity();
            if (pending.compareTo(BigDecimal.ZERO) <= 0) {
                // 该行项目已全部交货，跳过
                continue;
            }

            String matchingUnit = item.getUnit();
            BigDecimal required = pending;
            if (isPackagingLine(item)) {
                matchingUnit = item.getPackagingBaseUnit();
                required = pending.multiply(item.getPackagingFactor());
            }

            BigDecimal gramsPerUnit = gramsPerUnit(factoryId, item.getProductTypeId());
            BigDecimal ownReserved = ownReservations.isEmpty() ? BigDecimal.ZERO
                    : ownReservedForLine(so, item, matchingUnit, gramsPerUnit, ownReservations, reservedBatches,
                            remainingReservedByBatch);
            boolean sharedProduct = item.getProductTypeId() != null
                    && pendingLinesPerProduct.getOrDefault(item.getProductTypeId(), 0L) > 1;
            BigDecimal available = BigDecimal.ZERO;
            for (FinishedGoodsBatch batch : candidates.getOrDefault(lineKey(item), List.of())) {
                BigDecimal nativeFree = reservable(batch, heldByOthers);
                if (sharedProduct) {
                    nativeFree = remainingFreeByBatch.getOrDefault(batch.getId(), nativeFree);
                }
                BigDecimal converted = convertBatchToUnit(nativeFree, batch, matchingUnit, gramsPerUnit);
                if (converted == null) {
                    continue;
                }
                if (sharedProduct) {
                    BigDecimal needed = required.subtract(ownReserved).subtract(available).max(BigDecimal.ZERO);
                    converted = converted.min(needed);
                    BigDecimal consumed = convertUnitToBatch(converted, matchingUnit, batch, gramsPerUnit);
                    if (consumed == null) {
                        continue;
                    }
                    remainingFreeByBatch.put(batch.getId(), nativeFree.subtract(consumed).max(BigDecimal.ZERO));
                }
                available = available.add(converted);
            }
            available = available.add(ownReserved);

            // 缺口 = max(待发 - 可用, 0)；若可用充足则缺口为负（富余），isFullySatisfied() 返回 true
            BigDecimal shortfall = required.subtract(available).max(BigDecimal.ZERO);

            LineItemMatch match = new LineItemMatch();
            match.setSalesOrderItemId(item.getId() != null ? String.valueOf(item.getId()) : null);
            match.setProductTypeId(item.getProductTypeId());
            match.setProductTypeName(item.getProductName());
            match.setRequiredQuantity(required);
            match.setAvailableQuantity(available);
            match.setShortfallQuantity(shortfall);
            match.setMatchingUnit(matchingUnit);
            matches.add(match);

            if (!match.isFullySatisfied()) {
                allSatisfied = false;
            }
        }

        StockCheckResult result = new StockCheckResult();
        result.setSalesOrderId(salesOrderId);
        result.setLineItems(matches);
        result.setAllSatisfied(allSatisfied);

        log.info("库存检查完成: SO={}, 全部满足={}, 行项目={}", salesOrderId, allSatisfied, matches.size());
        return result;
    }

    /**
     * 在 {@link #lockReservationCandidates} 已锁定的候选批次上按传入顺序（先到期先出）预留。
     *
     * <p>有多少预留多少；可用总量不足时记 WARN 但不抛，调用方按返回值处理差额。本行此前已有的
     * ACTIVE 预留算在 {@code quantity} 里，重放只补差，不重复预留。
     * {@code salesOrderId != null} 时每笔预留写一条 ACTIVE 台账行 (via
     * {@link FgReservationLedgerService#reserve})，让取消 / 发货 / 完成能精确释放。
     *
     * @return 本行现在实际预留的总量（{@code quantity} 的单位，含此前已有的预留，不超过 {@code quantity}）
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public BigDecimal reserveStock(String factoryId, String salesOrderId, String salesOrderItemId,
                             String productTypeId, BigDecimal quantity, List<FinishedGoodsBatch> batches) {
        SalesOrderItem sourceOrderItem = null;
        if (salesOrderItemRepository != null && salesOrderItemId != null) {
            try {
                sourceOrderItem = salesOrderItemRepository.findById(Long.valueOf(salesOrderItemId)).orElse(null);
            } catch (NumberFormatException ignored) {
                sourceOrderItem = null;
            }
        }
        String reservationUnit = sourceOrderItem == null
                ? null
                : (isPackagingLine(sourceOrderItem)
                        ? sourceOrderItem.getPackagingBaseUnit()
                        : sourceOrderItem.getUnit());
        BigDecimal gramsPerUnit = gramsPerUnit(factoryId, productTypeId);

        BigDecimal remaining = quantity.subtract(alreadyReservedForLine(
                factoryId, salesOrderId, salesOrderItemId, reservationUnit, gramsPerUnit)).max(BigDecimal.ZERO);
        Map<String, BigDecimal> heldByOthers = remaining.signum() > 0
                ? heldByOtherOrders(batches, salesOrderId) : Map.of();
        for (FinishedGoodsBatch batch : batches) {
            if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }

            BigDecimal availableNative = reservable(batch, heldByOthers);
            BigDecimal available = reservationUnit == null
                    ? availableNative
                    : convertBatchToUnit(availableNative, batch, reservationUnit, gramsPerUnit);
            if (available == null) continue;
            BigDecimal reserve = remaining.min(available);
            if (reserve.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal reserveNative = reservationUnit == null
                    ? reserve
                    : convertUnitToBatch(reserve, reservationUnit, batch, gramsPerUnit);
            if (reserveNative == null || reserveNative.signum() <= 0) continue;
            reserveNative = reserveNative.min(availableNative);

            if (salesOrderId != null) {
                // reserved += reserve 且建 ACTIVE 台账行 (原子一致)。
                reservationLedgerService.reserve(
                        factoryId, salesOrderId, salesOrderItemId, batch, reserveNative);
            } else {
                // legacy 匿名路径 — 仅累加 reserved, 不建台账。
                BigDecimal currentReserved = batch.getReservedQuantity() != null
                        ? batch.getReservedQuantity()
                        : BigDecimal.ZERO;
                batch.setReservedQuantity(currentReserved.add(reserveNative));
                finishedGoodsBatchRepository.save(batch);
            }
            remaining = remaining.subtract(reserve);

            log.debug("预留库存: SO={}, batch={}, reserve={}, remaining={}",
                    salesOrderId, batch.getBatchNumber(), reserve, remaining);
        }

        if (remaining.compareTo(BigDecimal.ZERO) > 0) {
            log.warn("库存预留不完全: SO={}, productType={}, 仍需={}", salesOrderId, productTypeId, remaining);
        }
        return quantity.subtract(remaining);
    }

    private Map<String, BigDecimal> heldByOtherOrders(List<FinishedGoodsBatch> batches, String salesOrderId) {
        return batches.isEmpty() ? Map.of() : deliveryAllocations.heldByOtherOrders(batches, salesOrderId);
    }

    /** 未预留、且没有被别单已分配或已拣货占住的量（批次单位）。 */
    private static BigDecimal reservable(FinishedGoodsBatch batch, Map<String, BigDecimal> heldByOthers) {
        return batch.getAvailableQuantity()
                .subtract(heldByOthers.getOrDefault(batch.getId(), BigDecimal.ZERO)).max(BigDecimal.ZERO);
    }

    private BigDecimal alreadyReservedForLine(String factoryId, String salesOrderId, String salesOrderItemId,
                                              String reservationUnit, BigDecimal gramsPerUnit) {
        if (salesOrderId == null || salesOrderItemId == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal total = BigDecimal.ZERO;
        for (FgReservationLedger row : reservationLedgerService.findActiveRows(factoryId, salesOrderId)) {
            if (!salesOrderItemId.equals(row.getSalesOrderItemId())) {
                continue;
            }
            BigDecimal held = reservationUnit == null ? row.getReservedQty()
                    : finishedGoodsBatchRepository.findById(row.getFinishedGoodsBatchId())
                            .map(batch -> convertBatchToUnit(row.getReservedQty(), batch, reservationUnit, gramsPerUnit))
                            .orElse(null);
            if (held != null) {
                total = total.add(held);
            }
        }
        return total;
    }

    private BigDecimal ownReservedForLine(SalesOrder order, SalesOrderItem item, String matchingUnit,
                                          BigDecimal gramsPerUnit, List<FgReservationLedger> rows,
                                          Map<String, FinishedGoodsBatch> batches,
                                          Map<String, BigDecimal> remainingReservedByBatch) {
        String itemId = String.valueOf(item.getId());
        boolean unambiguousProduct = order.getItems().stream()
                .filter(line -> Objects.equals(line.getProductTypeId(), item.getProductTypeId())).count() == 1;
        BigDecimal total = BigDecimal.ZERO;
        for (FgReservationLedger row : rows) {
            if (!Objects.equals(row.getProductTypeId(), item.getProductTypeId())
                    || !(itemId.equals(row.getSalesOrderItemId())
                            || (row.getSalesOrderItemId() == null && unambiguousProduct))) {
                continue;
            }
            FinishedGoodsBatch batch = batches.get(row.getFinishedGoodsBatchId());
            // Older shipments mark zero free stock DEPLETED even when the
            // physical stock remaining is reserved. Never credit isolated stock.
            if (batch == null || !(FinishedGoodsBatch.Status.AVAILABLE.equals(batch.getStatus())
                            || FinishedGoodsBatch.Status.DEPLETED.equals(batch.getStatus()))
                    || !Objects.equals(batch.getProductTypeId(), item.getProductTypeId())
                    || (!(crossFactoryEnabled && !isPrestockedCustomerOrder(order))
                            && !order.getFactoryId().equals(batch.getFactoryId()))) {
                continue;
            }
            if (batch.isExpired() || (finishedGoodsRecallGuard != null
                    && finishedGoodsRecallGuard.hasRecallRecord(batch))) {
                continue;
            }
            BigDecimal physical = batch.physicalBalance().max(BigDecimal.ZERO);
            BigDecimal reservable = physical.subtract(batch.getAvailableQuantity().max(BigDecimal.ZERO)).max(BigDecimal.ZERO);
            BigDecimal left = remainingReservedByBatch.getOrDefault(batch.getId(), reservable);
            BigDecimal credit = row.getReservedQty().min(left);
            BigDecimal converted = convertBatchToUnit(credit, batch, matchingUnit, gramsPerUnit);
            if (converted != null) {
                total = total.add(converted);
                remainingReservedByBatch.put(batch.getId(), left.subtract(credit));
            }
        }
        return total;
    }

    private BigDecimal gramsPerUnit(String factoryId, String productTypeId) {
        return productTypeRepository == null || productTypeId == null ? null
                : productTypeRepository.findByIdAndFactoryId(productTypeId, factoryId)
                        .map(com.cretas.aims.entity.ProductType::getGramsPerUnit).orElse(null);
    }

    private boolean isPackagingLine(SalesOrderItem item) {
        return item != null
                && item.getUnit() != null
                && item.getUnit().equals(item.getPackagingUnit())
                && item.getPackagingBaseUnit() != null
                && item.getPackagingFactor() != null
                && item.getPackagingFactor().signum() > 0;
    }

    private boolean isPrestockedCustomerOrder(SalesOrder order) {
        return order != null
                && order.getCustomerStockFulfillmentMode()
                == CustomerStockFulfillmentMode.PRESTOCKED;
    }

    private BigDecimal convertBatchToUnit(
            BigDecimal quantity,
            FinishedGoodsBatch batch,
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
                null, null, null);
    }

    private BigDecimal convertUnitToBatch(
            BigDecimal quantity,
            String sourceUnit,
            FinishedGoodsBatch batch,
            BigDecimal gramsPerUnit) {
        return FgQuantityUnitConverter.convertWithPackaging(
                quantity,
                sourceUnit,
                batch.getUnit(),
                gramsPerUnit,
                null, null, null,
                batch.getPackagingUnit(),
                batch.getPackagingBaseUnit(),
                batch.getPackagingFactor());
    }
}
