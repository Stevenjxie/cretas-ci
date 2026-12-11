package com.cretas.aims.service.quality;

import com.cretas.aims.dto.quality.FactoryRecallDTO.FinishedBatchTrace;
import com.cretas.aims.dto.quality.FactoryRecallDTO.MatchBasis;
import com.cretas.aims.dto.quality.FactoryRecallDTO.MatchStatus;
import com.cretas.aims.dto.quality.FactoryRecallDTO.ShipmentCoverage;
import com.cretas.aims.dto.quality.FactoryRecallDTO.TraceMatch;
import com.cretas.aims.dto.quality.FactoryRecallDTO.TraceShipment;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.entity.sales.SalesDeliveryItemBatchAllocation;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionBatchRepository.RecallProducer;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryItemRepository;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import com.cretas.aims.repository.sales.SalesDeliveryItemBatchAllocationRepository;
import com.cretas.aims.service.inventory.ShipmentStockUnitConversion;
import com.cretas.aims.service.unit.UnitContractService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.cretas.aims.service.lineage.LineageEdgeRecorder.NODE_FINISHED_BATCH;
import static com.cretas.aims.service.lineage.LineageEdgeRecorder.NODE_PRODUCTION_BATCH;

/** Read-side evidence only. Recall writes use their existing strict batch and shipment checks. */
@Component
@RequiredArgsConstructor
class FactoryRecallTraceReader {
    private static final List<SalesDeliveryStatus> HISTORICALLY_SHIPPED =
            List.of(SalesDeliveryStatus.SHIPPED, SalesDeliveryStatus.DELIVERED, SalesDeliveryStatus.RETURNED);

    private final ProductionBatchRepository productionBatches;
    private final FinishedGoodsBatchRepository finishedBatches;
    private final BatchLineageEdgeRepository lineage;
    private final SalesDeliveryItemBatchAllocationRepository allocations;
    private final SalesDeliveryItemRepository deliveryItems;
    private final UnitContractService units;
    private final FactoryRecallTransferReader transfers;

    /**
     * Direct lineage wins. Without a direct producer, an exact number must agree with the
     * SKU and any recorded plan. A plan fallback requires one eligible historical producer.
     * Multiple possible producers are shown as candidates, and multiple proven outputs are all kept.
     */
    TraceMatch read(String factoryId, ProductionBatch batch, boolean includeShipments) {
        if (batch == null) {
            return traceWithReason(MatchStatus.UNMATCHED, "trace.productionMissing", List.of());
        }
        return project(factoryId, batch, discover(factoryId, batch), includeShipments, false, new ProjectionReads());
    }

    TraceMatch readForFreeze(String factoryId, ProductionBatch batch) {
        return project(factoryId, batch, discover(factoryId, batch), true, true, new ProjectionReads());
    }

    PreviewTraces readPreview(String factoryId, ProductionBatch batch, boolean includeFreeze) {
        Discovery discovery = discover(factoryId, batch);
        var reads = new ProjectionReads();
        return new PreviewTraces(project(factoryId, batch, discovery, true, false, reads),
                includeFreeze ? project(factoryId, batch, discovery, true, true, reads) : null);
    }

    private Discovery discover(String factoryId, ProductionBatch batch) {
        String batchId = batch.getId().toString();
        String planId = batch.getProductionPlanId();
        Set<String> linkedIds = lineage.findByFactoryIdAndSourceIdAndSourceType(
                        factoryId, batchId, NODE_PRODUCTION_BATCH).stream()
                .filter(edge -> usableFinishedEdge(factoryId, edge) && PlanGoodsOwnership.isProductionOutput(edge))
                .map(BatchLineageEdge::getTargetId).collect(Collectors.toSet());
        Map<String, FinishedGoodsBatch> goods = new LinkedHashMap<>();
        if (!linkedIds.isEmpty()) {
            finishedBatches.findByFactoryIdAndIdIn(factoryId, linkedIds)
                    .forEach(fg -> goods.put(fg.getId(), fg));
        }
        finishedBatches.findByFactoryIdAndBatchNumber(factoryId, batch.getBatchNumber())
                .ifPresent(fg -> goods.put(fg.getId(), fg));
        if (hasText(planId)) {
            finishedBatches.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(factoryId, planId)
                    .forEach(fg -> goods.put(fg.getId(), fg));
        }
        // Returned stock is a separate lot. A known retired batch still resolves its lineage edge.
        goods.values().removeIf(fg -> !factoryId.equals(fg.getFactoryId()) || fg.getReturnOrderItemId() != null);
        boolean unavailableTarget = !goods.keySet().containsAll(linkedIds);
        Map<String, List<BatchLineageEdge>> incoming = goods.isEmpty() ? Map.of() :
                lineage.findByFactoryIdAndTargetIdIn(factoryId, goods.keySet()).stream()
                        .filter(edge -> usableFinishedEdge(factoryId, edge))
                        .collect(Collectors.groupingBy(BatchLineageEdge::getTargetId));
        List<RecallProducer> identities = goods.isEmpty() ? List.of() : productionBatches.findRecallProducerIdentities(
                factoryId, planId, goods.values().stream().map(FinishedGoodsBatch::getBatchNumber).distinct().toList());
        boolean planHasProductionEvidence = hasText(planId) && goods.values().stream()
                .filter(fg -> planId.equals(fg.getProductionPlanId()) && !retired(fg))
                .flatMap(fg -> incoming.getOrDefault(fg.getId(), List.of()).stream())
                .anyMatch(PlanGoodsOwnership::isProductionOutput);
        Map<String, PlanGoodsOwnership.RecallOwnership> ownerships = new LinkedHashMap<>();
        for (FinishedGoodsBatch fg : goods.values()) {
            var ownership = PlanGoodsOwnership.forRecall(batch, fg, incoming.getOrDefault(fg.getId(), List.of()),
                    identities, planHasProductionEvidence);
            if (ownership != null) ownerships.put(fg.getId(), ownership);
        }
        return new Discovery(goods, ownerships, unavailableTarget);
    }

    private TraceMatch project(String factoryId, ProductionBatch batch, Discovery discovery,
                               boolean includeShipments, boolean forFreeze, ProjectionReads reads) {
        Map<String, FinishedGoodsBatch> goods = discovery.goods();
        Map<String, PlanGoodsOwnership.RecallOwnership> ownerships = new LinkedHashMap<>();
        Map<String, FinishedGoodsBatch> roots = new LinkedHashMap<>();
        Map<String, FinishedGoodsBatch> emptyCandidates = new LinkedHashMap<>();
        for (var entry : discovery.ownerships().entrySet()) {
            var fg = goods.get(entry.getKey());
            var ownership = entry.getValue();
            if (forFreeze && !canFreezeRoot(batch, fg, ownership.basis())) {
                ownership = new PlanGoodsOwnership.RecallOwnership(MatchBasis.CANDIDATE, ownership.reason());
            }
            ownerships.put(fg.getId(), ownership);
            if (ownership.basis() != MatchBasis.CANDIDATE) roots.put(fg.getId(), fg);
            else if (retired(fg)) emptyCandidates.put(fg.getId(), fg);
        }
        var transfer = transfers.read(factoryId, roots, emptyCandidates, forFreeze, reads.transfers);
        Map<String, FinishedGoodsBatch> observed = new LinkedHashMap<>(roots);
        transfer.children().forEach(child -> observed.put(child.batch().getId(), child.batch()));
        ShipmentEvidence evidence = includeShipments ? projectedShipments(factoryId, observed.keySet(), reads) : null;
        List<FinishedBatchTrace> rows = new ArrayList<>();
        for (var entry : ownerships.entrySet()) {
            if (!roots.containsKey(entry.getKey()) && observed.containsKey(entry.getKey())) continue;
            var fg = goods.get(entry.getKey());
            var ownership = entry.getValue();
            boolean affected = transfer.affected().contains(fg.getId());
            if (ownership.basis() == MatchBasis.CANDIDATE) {
                if (!retired(fg) || affected) {
                    rows.add(row(fg, ownership.basis(), ownership.reason(), ShipmentRead.NOT_CHECKED, affected, false, null));
                }
                continue;
            }
            ShipmentRead shipment = evidence == null ? ShipmentRead.NOT_CHECKED : shipments(factoryId, fg, evidence);
            boolean historical = FinishedGoodsBatch.Status.REVERSED.equals(fg.getStatus())
                    || retired(fg) && !affected && !transfer.movedSources().contains(fg.getId());
            if (historical && !forFreeze) {
                if (!affected && (!batch.getBatchNumber().equals(fg.getBatchNumber())
                        || (shipment.rows().isEmpty() && !positive(fg.getShippedQuantity())))) continue;
                ownership = new PlanGoodsOwnership.RecallOwnership(MatchBasis.HISTORICAL_BATCH, null);
            }
            rows.add(row(fg, ownership.basis(), ownership.reason(), shipment, affected && !forFreeze, historical, null));
        }
        for (var child : transfer.children()) {
            var fg = child.batch();
            var shipment = evidence == null ? ShipmentRead.NOT_CHECKED : shipments(factoryId, fg, evidence);
            boolean historical = FinishedGoodsBatch.Status.REVERSED.equals(fg.getStatus());
            rows.add(row(fg, historical ? MatchBasis.HISTORICAL_BATCH : MatchBasis.TRANSFER_CHILD, null, shipment,
                    !forFreeze && transfer.affected().contains(fg.getId()), historical, child.transferNumber()));
        }
        rows.sort(Comparator.comparing(FinishedBatchTrace::batchNumber).thenComparing(FinishedBatchTrace::id));
        if (transfer.summary() != null) {
            var summary = transfer.summary();
            TraceMatch match = summarize(factoryId, rows, discovery.unavailableTarget());
            if (summary.affectsCoverage()) {
                String code = match.reasonCode() == null ? "trace.transferIncomplete" : match.reasonCode();
                return new TraceMatch(MatchStatus.PARTIAL, RecallMessages.text(code), rows, null, null, summary, code);
            }
            return new TraceMatch(match.status(), match.reason(), rows, match.remainingInventory(), match.unit(),
                    summary, match.reasonCode());
        }
        return summarize(factoryId, rows, discovery.unavailableTarget());
    }

    private boolean canFreezeRoot(ProductionBatch batch, FinishedGoodsBatch fg, MatchBasis basis) {
        return (basis == MatchBasis.LINEAGE || basis == MatchBasis.BATCH_NUMBER)
                && Objects.equals(batch.getProductTypeId(), fg.getProductTypeId())
                && !fg.getBatchNumber().startsWith("RTN-")
                && !FinishedGoodsBatch.Status.REVERSED.equals(fg.getStatus());
    }

    private boolean retired(FinishedGoodsBatch fg) {
        return FinishedGoodsBatch.Status.REVERSED.equals(fg.getStatus())
                || (fg.getProducedQuantity() != null && fg.getProducedQuantity().signum() <= 0);
    }

    private boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    private boolean usableFinishedEdge(String factoryId, BatchLineageEdge edge) {
        return factoryId.equals(edge.getFactoryId()) && edge.getDeletedAt() == null
                && NODE_FINISHED_BATCH.equals(edge.getTargetType());
    }

    private FinishedBatchTrace row(FinishedGoodsBatch fg, MatchBasis basis, String reason, ShipmentRead shipment,
                                   boolean transferred, boolean historical, String transferNumber) {
        BigDecimal remaining = historical || basis == MatchBasis.CANDIDATE
                || fg.getProducedQuantity() == null || fg.getShippedQuantity() == null ? null
                : fg.physicalBalance();
        if (transferred && shipment.coverage() == ShipmentCoverage.COMPLETE) {
            shipment = new ShipmentRead(shipment.rows(), ShipmentCoverage.INCOMPLETE, null);
        }
        return new FinishedBatchTrace(fg.getId(), fg.getBatchNumber(), fg.getProductName(), basis,
                reason, remaining, fg.getUnit(), shipment.rows(), shipment.coverage(),
                shipment.reasonCode() == null ? null : RecallMessages.text(shipment.reasonCode()),
                transferNumber, shipment.reasonCode());
    }

    private static TraceMatch traceWithReason(MatchStatus status, String code, List<FinishedBatchTrace> rows) {
        return new TraceMatch(status, RecallMessages.text(code), rows, null, null, null, code);
    }

    private TraceMatch summarize(String factoryId, List<FinishedBatchTrace> rows, boolean unavailableTarget) {
        if (rows.isEmpty()) {
            return traceWithReason(MatchStatus.UNMATCHED, unavailableTarget
                    ? "trace.finishedUnavailable" : "trace.finishedUnconfirmed", rows);
        }
        long confirmed = rows.stream().filter(row -> row.basis() != MatchBasis.CANDIDATE).count();
        if (confirmed == 0) {
            return traceWithReason(MatchStatus.AMBIGUOUS, "trace.ambiguous", rows);
        }
        if (rows.stream().anyMatch(row -> row.basis() == MatchBasis.SHARED_LINEAGE)) {
            return traceWithReason(MatchStatus.PARTIAL, "trace.shared", rows);
        }
        if (confirmed != rows.size() || unavailableTarget) {
            return traceWithReason(MatchStatus.PARTIAL, "trace.partial", rows);
        }
        String displayUnit = rows.get(0).unit();
        boolean canTotal = rows.stream().allMatch(row ->
                sameStorageUnit(factoryId, displayUnit, row.unit()) && row.remainingInventory() != null);
        BigDecimal total = canTotal
                ? rows.stream().map(FinishedBatchTrace::remainingInventory).reduce(BigDecimal.ZERO, BigDecimal::add)
                : null;
        return new TraceMatch(MatchStatus.MATCHED, null, rows, total,
                canTotal ? units.storageUnit(factoryId, displayUnit) : null);
    }

    private ShipmentEvidence readShipments(String factoryId, Collection<String> batchIds) {
        if (batchIds.isEmpty()) return new ShipmentEvidence(Map.of(), Map.of(), Map.of());
        var grouped = allocations.findByFactoryIdAndFinishedGoodsBatchIdIn(factoryId, batchIds).stream()
                .collect(Collectors.groupingBy(SalesDeliveryItemBatchAllocation::getFinishedGoodsBatchId));
        var itemIds = grouped.values().stream().flatMap(List::stream)
                .map(allocation -> itemId(allocation.getDeliveryItemId())).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        var lines = itemIds.isEmpty() ? Map.<Long, SalesDeliveryItem>of() :
                deliveryItems.findRecallAllocationLines(factoryId, itemIds).stream()
                        .collect(Collectors.toMap(SalesDeliveryItem::getId, item -> item));
        var legacy = deliveryItems.findLegacyShippedLinesForRecall(factoryId, batchIds, HISTORICALLY_SHIPPED)
                .stream().collect(Collectors.groupingBy(SalesDeliveryItem::getFinishedGoodsBatchId));
        return new ShipmentEvidence(grouped, lines, legacy);
    }

    private ShipmentEvidence projectedShipments(String factoryId, Set<String> batchIds, ProjectionReads reads) {
        for (var prior : reads.shipments.entrySet()) {
            if (prior.getKey().containsAll(batchIds)) return prior.getValue();
        }
        return reads.shipments.computeIfAbsent(Set.copyOf(batchIds), ids -> readShipments(factoryId, ids));
    }

    private ShipmentRead shipments(String factoryId, FinishedGoodsBatch fg, ShipmentEvidence evidence) {
        List<TraceShipment> result = new ArrayList<>();
        boolean missingEvidence = false;
        var batchAllocations = evidence.allocations().getOrDefault(fg.getId(), List.of());
        var allocationsPerLine = batchAllocations.stream().collect(Collectors.groupingBy(
                SalesDeliveryItemBatchAllocation::getDeliveryItemId, Collectors.counting()));
        for (SalesDeliveryItemBatchAllocation allocation : batchAllocations) {
            Long itemId = itemId(allocation.getDeliveryItemId());
            SalesDeliveryItem item = itemId == null ? null : evidence.lines().get(itemId);
            if (item == null || !factoryId.equals(allocation.getFactoryId())) {
                missingEvidence = true;
            } else {
                String unit = hasText(allocation.getUnit()) ? allocation.getUnit() : item.getUnit();
                BigDecimal quantity = allocation.getAllocatedQty();
                BigDecimal factor = ShipmentStockUnitConversion.factor(factoryId, units, item, unit, fg.getUnit());
                BigDecimal convertedQuantity = factor != null && !sameStorageUnit(factoryId, unit, fg.getUnit())
                        && allocationsPerLine.get(allocation.getDeliveryItemId()) == 1
                        ? ShipmentStockUnitConversion.shippedStockQuantity(factoryId, units, lineage, item,
                                fg.getId(), fg.getUnit(), quantity, factor) : null;
                boolean converted = convertedQuantity != null;
                missingEvidence |= !addShipment(result, factoryId, fg, item,
                        converted ? convertedQuantity : quantity, converted ? fg.getUnit() : unit, converted);
            }
        }
        for (SalesDeliveryItem item : evidence.legacy().getOrDefault(fg.getId(), List.of())) {
            missingEvidence |= !addShipment(result, factoryId, fg, item, item.getDeliveredQuantity(), item.getUnit(), false);
        }
        List<TraceShipment> rows = result.stream().sorted(Comparator.comparing(TraceShipment::shipmentNumber)
                .thenComparing(TraceShipment::shipmentId)).toList();
        boolean allComparable = hasText(units.storageUnit(factoryId, fg.getUnit())) && rows.stream().allMatch(shipment ->
                sameStorageUnit(factoryId, fg.getUnit(), shipment.unit()));
        if (!allComparable) {
            return new ShipmentRead(rows, ShipmentCoverage.INCOMPLETE, "shipment.unitMismatch");
        }
        BigDecimal observed = rows.stream().map(TraceShipment::quantity).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (missingEvidence || fg.getShippedQuantity() == null || observed.compareTo(fg.getShippedQuantity()) != 0) {
            return new ShipmentRead(rows, ShipmentCoverage.INCOMPLETE, "shipment.recordsIncomplete");
        }
        return new ShipmentRead(rows, ShipmentCoverage.COMPLETE, null);
    }

    private boolean addShipment(List<TraceShipment> result, String factoryId, FinishedGoodsBatch fg,
                                SalesDeliveryItem item, BigDecimal quantity, String unit, boolean packagingConverted) {
        SalesDeliveryRecord delivery = item.getDeliveryRecord();
        if (delivery == null || !factoryId.equals(delivery.getFactoryId()) || delivery.getStatus() == null) return false;
        if (!HISTORICALLY_SHIPPED.contains(delivery.getStatus()) || "MASTER".equals(delivery.getRecordRole())) return true;
        if (!Objects.equals(fg.getProductTypeId(), item.getProductTypeId())
                || !hasText(delivery.getDeliveryNumber()) || quantity == null || quantity.signum() <= 0) {
            return false;
        }
        result.add(new TraceShipment(delivery.getId(), delivery.getDeliveryNumber(), delivery.getCustomerName(),
                quantity, unit, delivery.getStatus().name(), packagingConverted));
        return true;
    }

    private Long itemId(String id) {
        try {
            return Long.valueOf(id);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private boolean sameStorageUnit(String factoryId, String left, String right) {
        String canonicalLeft = units.storageUnit(factoryId, left);
        String canonicalRight = units.storageUnit(factoryId, right);
        return hasText(canonicalLeft) && Objects.equals(canonicalLeft, canonicalRight);
    }

    private record ShipmentEvidence(Map<String, List<SalesDeliveryItemBatchAllocation>> allocations,
                                    Map<Long, SalesDeliveryItem> lines, Map<String, List<SalesDeliveryItem>> legacy) { }

    record PreviewTraces(TraceMatch display, TraceMatch freeze) { }

    private record Discovery(Map<String, FinishedGoodsBatch> goods, Map<String, PlanGoodsOwnership.RecallOwnership> ownerships,
                             boolean unavailableTarget) { }

    private static final class ProjectionReads {
        private final FactoryRecallTransferReader.ReadCache transfers = new FactoryRecallTransferReader.ReadCache();
        private final Map<Set<String>, ShipmentEvidence> shipments = new LinkedHashMap<>();
    }

    private record ShipmentRead(List<TraceShipment> rows, ShipmentCoverage coverage, String reasonCode) {
        private static final ShipmentRead NOT_CHECKED = new ShipmentRead(List.of(), ShipmentCoverage.NOT_CHECKED, null);
    }
}
