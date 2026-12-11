package com.cretas.aims.service.quality;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cretas.aims.dto.inventory.CreateReturnOrderRequest;
import com.cretas.aims.dto.quality.FactoryRecallDTO;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.common.BusinessLink;
import com.cretas.aims.entity.foodsafety.RecallAction;
import com.cretas.aims.entity.foodsafety.RecallEvent;
import com.cretas.aims.entity.enums.ReturnOrderStatus;
import com.cretas.aims.entity.enums.ReturnType;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.ReturnOrder;
import com.cretas.aims.entity.inventory.ReturnOrderItem;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.FinishedGoodsAdjustmentLog;
import com.cretas.aims.entity.DisposalRecord;
import com.cretas.aims.entity.sales.SalesDeliveryItemBatchAllocation;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.foodsafety.RecallActionRepository;
import com.cretas.aims.repository.foodsafety.RecallEventRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsAdjustmentLogRepository;
import com.cretas.aims.repository.inventory.ReturnOrderRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.repository.sales.SalesDeliveryItemBatchAllocationRepository;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import com.cretas.aims.repository.DisposalRecordRepository;
import com.cretas.aims.service.LinkArrayService;
import com.cretas.aims.service.TraceabilityService;
import com.cretas.aims.service.inventory.ReturnOrderService;
import com.cretas.aims.service.inventory.ShipmentStockUnitConversion;
import com.cretas.aims.service.unit.UnitContractService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Factory-scoped recall orchestration.  It deliberately stores no new business
 * facts: RecallEvent/RecallAction are the audit ledger, links hold the batch
 * identity, and ReturnOrder remains the existing sales-return state machine.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FactoryRecallService {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.inventory.FinishedGoodsReservationLock finishedGoodsReservationLock;

    static final String EVENT_OWNER = "RECALL_EVENT";
    static final String BATCH_TARGET = "PRODUCTION_BATCH";
    static final String FINISHED_BATCH_TARGET = "FINISHED_GOODS_BATCH";
    private static final String DELIVERY_TARGET = "SALES_DELIVERY";
    private static final String RETURN_TARGET = "RETURN_ORDER";
    private static final String LINK_PRODUCE = "produce";
    private static final String LINK_SALE = "sale";
    private static final String FROZEN = "FROZEN";
    private static final String COMPLETED = "COMPLETED";
    static final String FREEZE_ACTION = "FREEZE_INVENTORY";

    private final RecallEventRepository recallEventRepository;
    private final RecallActionRepository recallActionRepository;
    private final ProductionBatchRepository productionBatchRepository;
    private final FinishedGoodsBatchRepository finishedGoodsBatchRepository;
    private final SalesDeliveryRecordRepository salesDeliveryRecordRepository;
    private final SalesDeliveryItemRepository salesDeliveryItemRepository;
    private final SalesDeliveryItemBatchAllocationRepository allocationRepository;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private BatchLineageEdgeRepository shipmentLineage;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SalesOrderRepository salesOrderRepository;
    private final ReturnOrderRepository returnOrderRepository;
    private final ReturnOrderService returnOrderService;
    private final TraceabilityService traceabilityService;
    private final LinkArrayService linkArrayService;
    private final ObjectMapper objectMapper;

    @org.springframework.beans.factory.annotation.Autowired
    private UnitContractService unitContractService;

    @org.springframework.beans.factory.annotation.Autowired
    private FactoryRecallTraceReader traceReader;

    /** Existing adjustment history is the only source of proof for post-receipt disposal. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private FinishedGoodsAdjustmentLogRepository finishedGoodsAdjustmentLogRepository;

    /** Optional only for lightweight constructor tests; production always has this repository. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DisposalRecordRepository disposalRecordRepository;

    /** B325: 召回跟进/关闭列出范围内成品批调出后的去向; required=false 仅为手工构造的单测。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.inventory.InternalTransferItemRepository internalTransferItemRepository;

    @PersistenceContext
    private EntityManager entityManager;

    @Transactional(readOnly = true)
    public FactoryRecallDTO.RecallView preview(String factoryId, Long batchId) {
        ProductionBatch batch = loadBatch(factoryId, batchId, false);
        RecallEvent existing = findActiveEventForBatch(factoryId, batchId);
        var traces = traceReader.readPreview(factoryId, batch, existing == null);
        FactoryRecallDTO.TraceMatch trace = traces.display();
        String blockedReason = null;
        String blockedReasonCode = null;
        List<ShipmentEvidence> evidence = List.of();
        RecallScope scope = null;
        try {
            scope = existing == null ? prospectiveScope(factoryId, batch, traces.freeze()) : eventScope(factoryId, existing, batch);
            evidence = scope.shipments();
            if (existing == null && evidence.isEmpty()) {
                blockedReason = RecallMessages.text("block.noShipment");
                blockedReasonCode = "block.noShipment";
            }
            validateHistoricalReturns(factoryId, existing == null ? null : existing.getId(), scope);
        } catch (BusinessException ex) {
            if (!isWorkflowEvidenceConflict(ex)) throw ex;
            blockedReason = ex.getMessage();
            blockedReasonCode = ex.getErrorCode();
        }
        FactoryRecallDTO.RecallView view = previewView(factoryId, batch, evidence, scope);
        view.setTrace(trace);
        view.setOperationBlockedReason(blockedReason);
        view.setOperationBlockedReasonCode(blockedReasonCode);
        setTraceWarning(view, scope == null || scope.legacy() || trace.transfer() != null && trace.transfer().affectsCoverage()
                ? traceWarning(factoryId, batch, trace, view.getShipments())
                : Boolean.TRUE.equals(view.getScopeIncomplete()) ? RecallMessages.notice("scope.incomplete") : null);
        return view;
    }

    @Transactional(readOnly = true)
    public List<FactoryRecallDTO.RecallSummary> list(String factoryId, Long batchId) {
        List<RecallEvent> events;
        if (batchId != null) {
            events = eventsForBatch(factoryId, batchId);
        } else {
            events = recallEventRepository.findByFactoryIdOrderByTriggerTimeDesc(
                    factoryId, Pageable.unpaged()).getContent().stream()
                    .filter(event -> hasBatchLink(factoryId, event)).toList();
        }
        List<FactoryRecallDTO.RecallSummary> result = new ArrayList<>();
        Map<Long, FactoryRecallDTO.TraceMatch> traces = new LinkedHashMap<>();
        for (RecallEvent event : nullSafe(events)) {
            ProductionBatch batch = batchForEvent(factoryId, event);
            result.add(FactoryRecallDTO.RecallSummary.builder()
                    .id(event.getId())
                    .eventCode(event.getEventCode())
                    .batchId(batch == null ? null : batch.getId())
                    .batchNumber(batch == null ? null : batch.getBatchNumber())
                    .productName(batch == null ? event.getAffectedProductCategory() : batch.getProductName())
                    .status(event.getStatus())
                    .reason(event.getTriggerReason())
                    .completedAt(event.getCompletedAt())
                    .trace(batch == null ? traceReader.read(factoryId, null, false)
                            : traces.computeIfAbsent(batch.getId(), ignored -> traceReader.read(factoryId, batch, false)))
                    .build());
        }
        return result;
    }

    @Transactional(readOnly = true)
    public FactoryRecallDTO.RecallView get(String factoryId, Long eventId) {
        RecallEvent event = loadEvent(factoryId, eventId);
        ProductionBatch batch = requireBatchForEvent(factoryId, event);
        FactoryRecallDTO.TraceMatch trace = traceReader.read(factoryId, batch, true);
        FactoryRecallDTO.RecallView view;
        RecallScope scope = null;
        try {
            scope = eventScope(factoryId, event, batch);
            view = eventView(factoryId, event, batch, scope);
            if (!COMPLETED.equals(event.getStatus()) && !view.getBlockers().isEmpty()) {
                view.setOperationBlockedReason(view.getBlockers().stream()
                        .map(FactoryRecallDTO.Blocker::getMessage).collect(Collectors.joining("；")));
                view.setOperationBlockedReasonCode("RECALL_WORKFLOW_BLOCKED");
            }
        } catch (BusinessException ex) {
            if (!isWorkflowEvidenceConflict(ex)) throw ex;
            view = previewView(factoryId, batch, List.of(), scope);
            view.setId(event.getId());
            view.setEventCode(event.getEventCode());
            view.setStatus(event.getStatus());
            view.setReason(event.getTriggerReason());
            view.setCompletedAt(event.getCompletedAt());
            view.setBlockers(List.of(blocker(ex.getErrorCode(), ex.getMessage(), null, null)));
            if (!COMPLETED.equals(event.getStatus())) {
                view.setOperationBlockedReason(ex.getMessage());
                view.setOperationBlockedReasonCode(ex.getErrorCode());
            }
        }
        view.setTrace(trace);
        setTraceWarning(view, Boolean.TRUE.equals(view.getScopeIncomplete()) ? RecallMessages.notice("scope.incomplete")
                : view.getScopedBatches() == null || view.getScopedBatches().isEmpty()
                    ? traceWarning(factoryId, batch, trace, view.getShipments()) : null);
        return view;
    }

    private boolean isWorkflowEvidenceConflict(BusinessException ex) {
        return "RECALL_SHIPMENT_PRICE_AMBIGUOUS".equals(ex.getErrorCode())
                || "RECALL_RETURN_SHIPMENT_AMBIGUOUS".equals(ex.getErrorCode())
                || "RECALL_PACKAGED_SHIPMENT_UNSUPPORTED".equals(ex.getErrorCode());
    }

    private static void setTraceWarning(FactoryRecallDTO.RecallView view, RecallMessages.Notice notice) {
        view.setTraceWarning(notice == null ? null : notice.message());
        view.setTraceWarningCode(notice == null ? null : notice.code());
    }

    private RecallMessages.Notice traceWarning(String factoryId, ProductionBatch batch, FactoryRecallDTO.TraceMatch trace,
                                List<FactoryRecallDTO.ShipmentView> workflowShipments) {
        if (trace.transfer() != null && trace.transfer().affectsCoverage()) {
            var transfer = trace.transfer();
            if (transfer.reversedDocuments() > 0) {
                if (transfer.linkedDocuments() > 0 || transfer.possibleDocuments() > 0) {
                    return RecallMessages.notice("warning.reversedAndLinked", transfer.reversedDocuments(),
                            transfer.linkedDocuments(), transfer.possibleDocuments());
                }
                return RecallMessages.notice("warning.reversed", transfer.reversedDocuments());
            }
            return RecallMessages.notice("warning.transfers", transfer.linkedDocuments(),
                    transfer.possibleDocuments());
        }
        if (trace.status() != FactoryRecallDTO.MatchStatus.MATCHED) {
            return RecallMessages.notice("warning.unverified");
        }
        if (trace.finishedBatches().size() != 1
                || !batch.getBatchNumber().equals(trace.finishedBatches().get(0).batchNumber())) {
            return RecallMessages.notice("warning.scopeMismatch");
        }
        Map<String, FactoryRecallDTO.ShipmentView> workflowById = workflowShipments.stream().collect(
                Collectors.toMap(FactoryRecallDTO.ShipmentView::getShipmentId, shipment -> shipment));
        Map<String, BigDecimal> observedById = new LinkedHashMap<>();
        for (FactoryRecallDTO.TraceShipment shipment : trace.finishedBatches().get(0).shipments()) {
            FactoryRecallDTO.ShipmentView supported = workflowById.get(shipment.shipmentId());
            if (supported == null || !sameUnit(factoryId, supported.getUnit(), shipment.unit())) {
                return RecallMessages.notice("warning.units");
            }
            observedById.merge(shipment.shipmentId(), shipment.quantity(), BigDecimal::add);
        }
        for (Map.Entry<String, BigDecimal> shipment : observedById.entrySet()) {
            if (shipment.getValue().compareTo(workflowById.get(shipment.getKey()).getQuantity()) != 0) {
                return RecallMessages.notice("warning.quantity");
            }
        }
        if (observedById.size() != workflowById.size()) {
            return RecallMessages.notice("warning.evidence");
        }
        if (trace.finishedBatches().get(0).shipmentCoverage() == FactoryRecallDTO.ShipmentCoverage.INCOMPLETE) {
            return RecallMessages.notice("warning.coverage");
        }
        return null;
    }

    @Transactional
    public FactoryRecallDTO.RecallView create(String factoryId, Long batchId, String reason, Long actorId) {
        if (finishedGoodsReservationLock != null) {
            finishedGoodsReservationLock.beforeMultiBatchWrite(factoryId);
        }
        if (isBlank(reason)) {
            throw new BusinessException(400, "召回原因不能为空");
        }
        ProductionBatch batch = QualityProductionBatchLock.lock(productionBatchRepository, entityManager, factoryId, batchId)
                .orElseThrow(() -> new BusinessException(404, "生产批次不存在或不属于当前工厂"));
        RecallEvent existing = findActiveEventForBatch(factoryId, batchId);
        if (existing != null) {
            return eventView(factoryId, existing, batch);
        }

        RecallScope scope = prospectiveScope(factoryId, batch);
        requireShipmentEvidence(scope);

        lockForFreeze(factoryId, batch, scope);
        // Clear Hibernate's first-level cache while the transaction still holds the database locks.
        entityManager.flush();
        entityManager.clear();
        batch = loadBatch(factoryId, batchId, false);
        Map<String, FinishedGoodsBatch> reloaded = scopedStock(factoryId, scope.batches(), false);
        if (scope.batches().stream().anyMatch(ref -> !matches(factoryId, ref, reloaded.get(ref.id())))) {
            throw scopeChanged();
        }
        List<FinishedGoodsBatch> locked = scope.batches().stream().map(ref -> reloaded.get(ref.id())).toList();
        RecallScope verified = prospectiveScope(factoryId, batch);
        if (!scope.batches().equals(verified.batches()) || scope.legacy() != verified.legacy()) {
            throw scopeChanged();
        }
        requireShipmentEvidence(verified);
        scope = verified;
        for (FinishedGoodsBatch stock : locked) {
            if (activeFinishedGoodsRecall(factoryId, stock, batch.getId())) {
                throw new BusinessException(409, "成品批次 " + stock.getBatchNumber() + " 已有进行中的召回")
                        .withCode("RECALL_FINISHED_BATCH_ALREADY_ACTIVE")
                        .withHint("请先查看该成品批次的在办召回");
            }
            if (requiresIsolation(stock, scope.legacy())) {
                stock.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
                finishedGoodsBatchRepository.save(stock);
            }
        }

        RecallEvent event = RecallEvent.builder()
                .factoryId(factoryId)
                .eventCode(nextEventCode())
                .triggerReason(reason.trim())
                .affectedProductCategory(batch.getProductName())
                .triggerTime(LocalDateTime.now())
                .triggeredByUserId(actorId)
                .status(FROZEN)
                .build();
        event = recallEventRepository.saveAndFlush(event);
        if (event.getId() == null) {
            throw new BusinessException(500, "召回事件保存后缺少事件 ID");
        }
        link(factoryId, EVENT_OWNER, String.valueOf(event.getId()), LINK_PRODUCE,
                BATCH_TARGET, String.valueOf(batch.getId()), actorId, "召回事件关联生产批次");
        if (!scope.legacy()) {
            for (BatchRef stock : scope.batches()) {
                link(factoryId, EVENT_OWNER, String.valueOf(event.getId()), LINK_PRODUCE,
                        FINISHED_BATCH_TARGET, stock.id(), actorId, "召回事件关联已确认成品批次");
            }
        }
        List<String> shipmentIds = scope.shipments().stream().map(ShipmentEvidence::shipmentId).distinct().toList();
        for (String shipmentId : shipmentIds) {
            link(factoryId, EVENT_OWNER, String.valueOf(event.getId()), LINK_SALE,
                    DELIVERY_TARGET, shipmentId, actorId, "召回事件关联真实出货单");
        }
        Map<String, Object> freezeFacts = new LinkedHashMap<>();
        freezeFacts.put("batchId", batch.getId());
        freezeFacts.put("batchNumber", batch.getBatchNumber());
        if (scope.legacy()) {
            freezeFacts.put("remainingInventory", physicalQuantity(locked.get(0)));
        } else {
            freezeFacts.put("finishedGoodsInventory", locked.stream().map(stock ->
                    new FrozenStock(stock.getId(), stock.getBatchNumber(), stock.getUnit(), physicalQuantity(stock))).toList());
        }
        freezeFacts.put("shipmentIds", shipmentIds);
        freezeFacts.put("scope", scope);
        freezeFacts.put("actorId", actorId);
        saveAction(event, FREEZE_ACTION, batch.getId(), actorId, notes(freezeFacts), true);
        return eventView(factoryId, event, batch, scope);
    }

    private boolean requiresIsolation(FinishedGoodsBatch stock, boolean legacy) {
        boolean canRelease = FinishedGoodsBatch.Status.AVAILABLE.equals(stock.getStatus())
                || FinishedGoodsBatch.Status.PENDING_INSPECTION.equals(stock.getStatus());
        if (legacy) return canRelease;
        // Stocktake can reopen depleted stock when it finds a positive balance.
        return canRelease || FinishedGoodsBatch.Status.DEPLETED.equals(stock.getStatus());
    }

    private void requireShipmentEvidence(RecallScope scope) {
        if (scope.shipments().isEmpty()) {
            throw new BusinessException(409, RecallMessages.text("block.noShipment"))
                    .withCode("RECALL_SHIPMENT_EVIDENCE_REQUIRED")
                    .withHint("请先核对已发货记录、出货数量和批次单位，再发起召回");
        }
    }

    @Transactional
    public FactoryRecallDTO.RecallView customerAck(String factoryId, Long eventId,
                                                    String shipmentId, String note, Long actorId) {
        if (isBlank(shipmentId) || isBlank(note)) {
            throw new BusinessException(400, "出货单和客户回复凭据不能为空");
        }
        RecallEvent event = loadEventForUpdate(factoryId, eventId);
        ProductionBatch batch = requireBatchForEvent(factoryId, event);
        for (RecallAction action : recallActions(eventId)) {
            if ("CUSTOMER_REPLY".equals(action.getActionType())
                    && action.getExecutionNotes() != null
                    && action.getExecutionNotes().contains("\"shipmentId\":\"" + shipmentId + "\"")) {
                return eventView(factoryId, event, batch);
            }
        }
        ensureOpen(event);
        findShipment(eventScope(factoryId, event, batch), shipmentId, false);
        Map<String, Object> ackFacts = new LinkedHashMap<>();
        ackFacts.put("shipmentId", shipmentId);
        ackFacts.put("note", note.trim());
        ackFacts.put("actorId", actorId);
        saveAction(event, "CUSTOMER_REPLY", batch.getId(), actorId, notes(ackFacts), true);
        return eventView(factoryId, event, batch);
    }

    @Transactional
    public FactoryRecallDTO.ReturnOrderSummary createReturn(String factoryId, Long eventId, String shipmentId,
                                                             BigDecimal quantity, String reason, Long actorId) {
        if (finishedGoodsReservationLock != null) {
            finishedGoodsReservationLock.beforeMultiBatchWrite(factoryId);
        }
        if (quantity == null || quantity.signum() <= 0 || isBlank(shipmentId) || isBlank(reason)) {
            throw new BusinessException(400, "出货单、退货数量和退货原因不能为空");
        }
        RecallEvent event = loadEventForUpdate(factoryId, eventId);
        ensureOpen(event);
        ProductionBatch batch = requireBatchForEvent(factoryId, event);
        RecallScope scope = eventScope(factoryId, event, batch);
        ShipmentEvidence shipment = findShipment(scope, shipmentId, true);
        BatchRef source = shipment.batch();
        ReturnLedger ledger = returnLedger(factoryId, event.getId(), scope, shipment);
        if (ledger.overage().signum() > 0) {
            throw new BusinessException(409, "历史退货数量超过该出货单实际数量: " + ledger.overage())
                    .withCode("RECALL_RETURN_OVERAGE")
                    .withHint("请核对历史退货数量与出货单实际数量后再登记");
        }
        if (shipment.packagingConverted() && quantity.compareTo(shipment.quantity()) < 0) {
            throw packagingBlocked("fullReturn");
        }
        for (ReturnOrder order : ledger.orders()) {
            if (isPending(order)) {
                BigDecimal existing = quantityForBatch(order, source);
                if (existing.compareTo(quantity) == 0) {
                    return returnSummary(order, source);
                }
                throw new BusinessException(409, "该出货单已有待处理退货，请先完成或驳回原退货单")
                        .withCode("RECALL_RETURN_PENDING")
                        .withHint("请先完成或驳回该出货单已有的待处理退货");
            }
        }
        if (quantity.compareTo(ledger.remaining()) > 0) {
            throw new BusinessException(409, "退货数量超过该出货单剩余可登记数量: " + ledger.remaining())
                    .withCode("RECALL_RETURN_QUANTITY_EXCEEDED")
                    .withHint("请按出货单剩余可退数量调整本次登记数量");
        }
        if (shipment.packagingConverted()) {
            var delivery = salesDeliveryRecordRepository.findByIdAndFactoryId(shipment.shipmentId(), factoryId)
                    .filter(candidate -> isRealShipment(factoryId, candidate))
                    .orElseThrow(() -> packagingBlocked("allocation"));
            requireSimplePackagedShipment(factoryId, delivery, source, true);
        }

        CreateReturnOrderRequest request = new CreateReturnOrderRequest();
        request.setReturnType(ReturnType.SALES_RETURN.name());
        request.setCounterpartyId(shipment.customerId());
        request.setSourceOrderId(shipment.sourceOrderId());
        request.setReturnDate(LocalDate.now());
        request.setReason(reason.trim());
        request.setWithGoods(true);
        request.setRemark(returnMarker(eventId, shipment.shipmentId()));
        CreateReturnOrderRequest.ReturnOrderItemDTO item = new CreateReturnOrderRequest.ReturnOrderItemDTO();
        item.setProductTypeId(source.productTypeId());
        item.setItemName(batch.getProductName());
        item.setQuantity(quantity);
        item.setUnitPrice(shipment.unitPrice());
        item.setBatchNumber(source.number());
        item.setReason(reason.trim());
        request.setItems(List.of(item));
        ReturnOrder order = shipment.packagingConverted()
                ? returnOrderService.createPackagedRecallReturn(factoryId, request, actorId)
                : returnOrderService.createReturnOrder(factoryId, request, actorId);
        if (order == null || isBlank(order.getId())) {
            throw new BusinessException(500, "退货单创建后缺少单据 ID");
        }
        link(factoryId, EVENT_OWNER, String.valueOf(eventId), LINK_SALE,
                RETURN_TARGET, order.getId(), actorId, "召回事件关联退货单");
        link(factoryId, RETURN_TARGET, order.getId(), LINK_SALE,
                DELIVERY_TARGET, shipment.shipmentId(), actorId, "退货单关联原出货单");
        return returnSummary(order, source);
    }

    @Transactional
    public FactoryRecallDTO.RecallView close(String factoryId, Long eventId, String note, Long actorId) {
        if (finishedGoodsReservationLock != null) {
            finishedGoodsReservationLock.beforeMultiBatchWrite(factoryId);
        }
        RecallEvent event = loadEventForUpdate(factoryId, eventId);
        if (COMPLETED.equals(event.getStatus())) {
            return get(factoryId, eventId);
        }
        ensureOpen(event);
        ProductionBatch batch = requireBatchForEvent(factoryId, event);
        RecallScope scope = eventScope(factoryId, event, batch);
        List<FactoryRecallDTO.Blocker> blockers = closeBlockers(factoryId, event, batch, scope, true);
        if (!blockers.isEmpty()) {
            throw new BusinessException(409, blockers.stream().map(item -> item.getFinishedBatchNumber() == null
                            ? item.getMessage() : item.getFinishedBatchNumber() + " " + item.getMessage())
                    .collect(Collectors.joining("；"))).withCode("RECALL_CLOSE_BLOCKED")
                    .withHint("请按阻断项逐项完成库存隔离、退货和客户确认后再结案");
        }
        if (scope.incomplete() && isBlank(note)) {
            throw new BusinessException(409, "召回范围不全，请填写结案原因")
                    .withCode("RECALL_INCOMPLETE_SCOPE_REASON_REQUIRED")
                    .withHint("请说明未确认的批次或出货记录及核对结果");
        }

        event.setStatus(COMPLETED);
        event.setCompletedAt(LocalDateTime.now());
        event = recallEventRepository.saveAndFlush(event);
        Map<String, Object> completionFacts = new LinkedHashMap<>();
        completionFacts.put("note", note == null ? "" : note);
        completionFacts.put("batchId", batch.getId());
        completionFacts.put("shipmentCount", scope.shipments().stream().map(ShipmentEvidence::shipmentId).distinct().count());
        if (scope.incomplete()) completionFacts.put("scopeIncomplete", true);
        completionFacts.put("actorId", actorId);
        saveAction(event, "COMPLETION_AUDIT", batch.getId(), actorId, notes(completionFacts), true);
        return eventView(factoryId, event, batch, scope);
    }

    @Transactional(readOnly = true)
    public boolean isManagedRecall(String factoryId, Long eventId) {
        Optional<RecallEvent> event = recallEventRepository.findById(eventId);
        if (event.isEmpty() || !Objects.equals(factoryId, event.get().getFactoryId())) {
            return false;
        }
        return hasBatchLink(factoryId, event.get());
    }

    @Transactional
    public void assertReleaseAllowed(String factoryId, Long batchId) {
        ProductionBatch batch = loadBatch(factoryId, batchId, true);
        if (findActiveEventForBatch(factoryId, batchId) != null) throw releaseBlocked();
        var stock = finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(factoryId, batch.getBatchNumber()).orElse(null);
        if (strictSameNumber(factoryId, batch, stock)) assertReleaseAllowed(factoryId, stock);
    }

    /** Callers releasing a finished-goods row directly must hold its write lock. */
    public void assertReleaseAllowed(String factoryId, FinishedGoodsBatch stock) {
        if (hasActiveRecall(factoryId, stock)) throw releaseBlocked();
    }

    /**
     * F4-RECALL-LINK-1202: 这批成品此刻有没有在办 (未结案) 的召回关联 —— 与放行拦截 {@link #assertReleaseAllowed}
     * 同一份判定 (直接成品关联, 或同号生产批的在办召回)。召回结案后返回 false。调用方须已锁住该成品行。
     */
    public boolean hasActiveRecall(String factoryId, FinishedGoodsBatch stock) {
        return activeFinishedGoodsRecall(factoryId, stock, null);
    }

    /**
     * F4-RECALL-LINK-1202: 退货回库批的处置是否还没结 —— 与召回跟进
     * {@code INVENTORY_DISPOSAL_PENDING} 同一口径: 退回批上仍有实物余量 (报废 / 退还客户还没把它处置完)。
     * 不是退货回库批返回 false。
     *
     * <p>退货回库批的认定与 QualityDispositionInventoryService.isReturnChild 相同: returnOrderItemId 不为空,
     * 或批号以 {@code RTN-} 开头。后者兜住 V20261103_66 之前建出、return_order_item_id 未回填的存量退回批
     * (召回跟进同样按 RTN- 批号认它们, 见 stableLineLink=false 分支)。
     */
    public boolean returnDispositionPending(FinishedGoodsBatch stock) {
        return isReturnStock(stock) && physicalQuantity(stock).signum() > 0;
    }

    private static boolean isReturnStock(FinishedGoodsBatch stock) {
        return stock.getReturnOrderItemId() != null
                || (stock.getBatchNumber() != null && stock.getBatchNumber().startsWith("RTN-"));
    }

    private boolean activeFinishedGoodsRecall(String factoryId, FinishedGoodsBatch stock, Long excludedProductionId) {
        if (!Objects.equals(factoryId, stock.getFactoryId())) return false;
        if (linkedEvents(factoryId, FINISHED_BATCH_TARGET, stock.getId()).stream()
                .anyMatch(event -> !COMPLETED.equals(event.getStatus()))) return true;
        var sameNumber = productionBatchRepository.findByFactoryIdAndBatchNumber(factoryId, stock.getBatchNumber()).orElse(null);
        return sameNumber != null && !Objects.equals(excludedProductionId, sameNumber.getId())
                && strictSameNumber(factoryId, sameNumber, stock)
                && findActiveEventForBatch(factoryId, sameNumber.getId()) != null;
    }

    private BusinessException releaseBlocked() {
        return new BusinessException(409, "批次处于召回处理中，完成召回前不得放行库存")
                .withCode("RECALL_ACTIVE_RELEASE_BLOCKED")
                .withHint("请先完成或关闭该批次的召回流程，再放行库存");
    }

    /**
     * 这个生产批次有没有发起过召回 (进行中或已完成都算)。召回发起时把该批成品冻结成 DEFECTIVE, 召回结束后那批货
     * 仍是召回货; 质检处置的计划级放行据此把它留在隔离 (Q4, 2026-11-09), 不能只看「本批是否在召回中」。
     */
    @Transactional(readOnly = true)
    public boolean hasRecallRecord(String factoryId, Long batchId) {
        if (!eventsForBatch(factoryId, batchId).isEmpty()) return true;
        return productionBatchRepository.findByIdAndFactoryId(batchId, factoryId).map(batch -> {
            var stock = finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(factoryId, batch.getBatchNumber()).orElse(null);
            return strictSameNumber(factoryId, batch, stock)
                    && !linkedEvents(factoryId, FINISHED_BATCH_TARGET, stock.getId()).isEmpty();
        }).orElse(false);
    }

    /** The saved finished-goods scope remains authoritative after the event closes or lineage changes. */
    boolean hasFinishedGoodsRecallRecord(String factoryId, FinishedGoodsBatch stock) {
        return Objects.equals(factoryId, stock.getFactoryId())
                && !linkedEvents(factoryId, FINISHED_BATCH_TARGET, stock.getId()).isEmpty();
    }

    private FactoryRecallDTO.RecallView previewView(String factoryId, ProductionBatch batch,
                                                     List<ShipmentEvidence> evidence, RecallScope scope) {
        boolean showLegacyInventory = scope == null || scope.legacy() || scope.batches().isEmpty();
        return FactoryRecallDTO.RecallView.builder()
                .batchId(batch.getId())
                .batchNumber(batch.getBatchNumber())
                .productName(batch.getProductName())
                .unit(showLegacyInventory ? sourceUnit(factoryId, batch) : null)
                .remainingInventory(showLegacyInventory ? remainingInventory(factoryId, batch) : null)
                .scopeIncomplete(scope == null ? null : scope.incomplete())
                .scopedBatches(scopedBatches(scope))
                .shipments(evidence.stream().map(shipment -> toShipmentView(shipment, scope)).toList())
                .canClose(false)
                .blockers(List.of())
                .build();
    }

    private FactoryRecallDTO.RecallView eventView(String factoryId, RecallEvent event, ProductionBatch batch) {
        return eventView(factoryId, event, batch, eventScope(factoryId, event, batch));
    }

    private FactoryRecallDTO.RecallView eventView(String factoryId, RecallEvent event, ProductionBatch batch,
                                                   RecallScope scope) {
        List<FactoryRecallDTO.Blocker> blockers = closeBlockers(factoryId, event, batch, scope, false);
        return FactoryRecallDTO.RecallView.builder()
                .id(event.getId())
                .eventCode(event.getEventCode())
                .batchId(batch.getId())
                .batchNumber(batch.getBatchNumber())
                .productName(batch.getProductName())
                .unit(scope.legacy() ? sourceUnit(factoryId, batch) : null)
                .remainingInventory(scope.legacy() ? remainingInventory(factoryId, batch) : null)
                .status(event.getStatus())
                .reason(event.getTriggerReason())
                .completedAt(event.getCompletedAt())
                .canClose(blockers.isEmpty() && !scope.shipments().isEmpty())
                .blockers(blockers)
                .scopeIncomplete(scope.incomplete())
                .scopedBatches(scopedBatches(scope))
                .transferredBatches(transferredBatches(factoryId, scope))
                .traceWarning(scope.incomplete() ? RecallMessages.text("scope.incomplete") : null)
                .traceWarningCode(scope.incomplete() ? "scope.incomplete" : null)
                .shipments(scope.shipments().stream()
                        .map(shipment -> detailedShipmentView(factoryId, event, scope, shipment))
                        .toList())
                .build();
    }

    private List<FactoryRecallDTO.Blocker> closeBlockers(String factoryId, RecallEvent event,
                                                          ProductionBatch batch, RecallScope scope, boolean lock) {
        List<FactoryRecallDTO.Blocker> blockers = new ArrayList<>();
        if (scope.shipments().isEmpty()) {
            blockers.add(blocker("SHIPMENT_EVIDENCE_REQUIRED", "没有可量化的真实出货证据", null, null));
        }
        if (scope.legacy()) {
            FinishedGoodsBatch source = (lock ? finishedGoodsBatchRepository
                    .findByFactoryIdAndBatchNumberForUpdate(factoryId, batch.getBatchNumber())
                    : finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(factoryId, batch.getBatchNumber()))
                    .orElse(null);
            if (lock && source != null) refreshLocked(source);
            if (!strictSameNumber(factoryId, batch, source) || !originalStockUnavailable(source)
                    || (!scope.batches().isEmpty() && !matches(factoryId, scope.batches().getFirst(), source))) {
                blockers.add(blocker("ORIGINAL_STOCK_NOT_ISOLATED", "原成品批次尚未隔离为不良品", null, null));
            }
        } else {
            Map<String, FinishedGoodsBatch> stock = scopedStock(factoryId, scope.batches(), lock);
            for (BatchRef expected : scope.batches()) {
                FinishedGoodsBatch source = stock.get(expected.id());
                if (!matches(factoryId, expected, source) || !originalStockUnavailable(source)) {
                    var reason = blocker("ORIGINAL_STOCK_NOT_ISOLATED", "原成品批次尚未隔离为不良品", null, null);
                    reason.setFinishedBatchNumber(expected.number());
                    blockers.add(reason);
                }
            }
        }
        Set<String> checkedCustomers = new HashSet<>();
        for (ShipmentEvidence shipment : scope.shipments()) {
            int before = blockers.size();
            ReturnLedger ledger = returnLedger(factoryId, event.getId(), scope, shipment);
            if (!ledger.acknowledged() && checkedCustomers.add(shipment.shipmentId())) {
                blockers.add(blocker("CUSTOMER_ACK_REQUIRED", "缺少客户联系/回复凭据", shipment.shipmentId(), null));
            }
            if (ledger.pending().signum() > 0) blockers.add(blocker("RETURN_PENDING", "退货单尚未完成", shipment.shipmentId(), ledger.pending()));
            if (ledger.overage().signum() > 0) blockers.add(blocker("RETURN_OVERAGE", "历史退货数量超过出货数量", shipment.shipmentId(), ledger.overage()));
            if (ledger.remaining().signum() > 0) blockers.add(blocker("RETURN_REMAINING", "该出货单仍有未收回数量", shipment.shipmentId(), ledger.remaining()));
            for (ReturnOrder order : ledger.orders().stream()
                    .filter(candidate -> candidate.getStatus() == ReturnOrderStatus.COMPLETED).toList()) {
                if (!hasIsolatedReturn(factoryId, order, shipment.batch())) {
                    blockers.add(blocker("RETURN_INVENTORY_NOT_READ_BACK", "退货已完成但不良品库存回读不匹配",
                            shipment.shipmentId(), quantityForBatch(order, shipment.batch())));
                }
            }
            if (!scope.legacy()) {
                blockers.subList(before, blockers.size()).stream()
                        .filter(item -> !"CUSTOMER_ACK_REQUIRED".equals(item.getCode()))
                        .forEach(item -> item.setFinishedBatchNumber(shipment.batch().number()));
            }
        }
        return blockers;
    }

    private RecallScope prospectiveScope(String factoryId, ProductionBatch production) {
        return prospectiveScope(factoryId, production, traceReader.readForFreeze(factoryId, production));
    }

    private RecallScope prospectiveScope(String factoryId, ProductionBatch production, FactoryRecallDTO.TraceMatch trace) {
        var eligible = trace.finishedBatches().stream().filter(row -> row.basis() != FactoryRecallDTO.MatchBasis.CANDIDATE)
                .sorted(Comparator.comparing(FactoryRecallDTO.FinishedBatchTrace::id)).toList();
        List<BatchRef> batches = eligible.stream().map(row ->
                new BatchRef(row.id(), row.batchNumber(), production.getProductTypeId(), row.unit())).toList();
        FinishedGoodsBatch sameNumber = batches.stream().anyMatch(row -> production.getBatchNumber().equals(row.number()))
                ? finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(factoryId, production.getBatchNumber()).orElse(null)
                : null;
        boolean hasStrictSameNumber = strictSameNumber(factoryId, production, sameNumber);
        boolean legacy = batches.size() == 1 && hasStrictSameNumber;
        List<PackagedShipments> packaged = eligible.stream()
                .map(row -> packagedShipments(factoryId, production.getProductTypeId(), row)).toList();
        if (legacy && packaged.getFirst().simpleConverted()) {
            // A converted shipment that enters the scope needs an immutable scope and an exact batch-return reference.
            legacy = false;
        }
        List<ShipmentEvidence> shipments = new ArrayList<>();
        for (int index = 0; index < eligible.size(); index++) {
            var row = eligible.get(index);
            List<ShipmentEvidence> evidence = legacy ? List.of() : shipmentEvidenceForTrace(factoryId,
                    production.getProductTypeId(), row, packaged.get(index).blocked().keySet());
            if (evidence.isEmpty() && hasStrictSameNumber && sameNumber.getId().equals(row.id())) {
                evidence = shipmentEvidence(factoryId, production, legacy);
            }
            shipments.addAll(evidence);
        }
        if (shipments.isEmpty()) {
            // 按箱出货不满足简单情形时照旧不进范围; 只有范围里一张出货单都没有 (本来就开不了召回) 才报包装原因。
            var blocked = packaged.stream().flatMap(item -> item.blocked().values().stream()).findFirst();
            if (blocked.isPresent()) throw blocked.get();
        }
        boolean incomplete = trace.status() != FactoryRecallDTO.MatchStatus.MATCHED
                || eligible.stream().anyMatch(row -> row.shipmentCoverage() != FactoryRecallDTO.ShipmentCoverage.COMPLETE
                        || !shipmentQuantitiesAgree(factoryId, row, shipments));
        return new RecallScope(batches, shipments, incomplete, legacy);
    }

    private static final Set<com.cretas.aims.entity.enums.TransferStatus> TRANSFERRED_OUT = Set.of(
            com.cretas.aims.entity.enums.TransferStatus.SHIPPED, com.cretas.aims.entity.enums.TransferStatus.RECEIVED,
            com.cretas.aims.entity.enums.TransferStatus.CONFIRMED);

    /**
     * B325: 范围内成品批被调出 (在途或已调入) 的明细。数据只取本厂调拨单据, 不读调入厂库存行;
     * 本厂调拨里已作为调拨子批纳入范围的不重复列出。
     */
    private List<FactoryRecallDTO.TransferredBatch> transferredBatches(String factoryId, RecallScope scope) {
        if (internalTransferItemRepository == null || scope == null || scope.batches() == null
                || scope.batches().isEmpty()) {
            return null;
        }
        Set<String> scoped = scope.batches().stream().map(BatchRef::id).collect(Collectors.toSet());
        List<FactoryRecallDTO.TransferredBatch> rows = internalTransferItemRepository
                .findFinishedGoodsTransferOutLines(factoryId, scoped, TRANSFERRED_OUT,
                        com.cretas.aims.entity.inventory.WarehouseTransferMovement.Kind.DISPATCH).stream()
                .filter(line -> line.getTargetBatchId() == null || !scoped.contains(line.getTargetBatchId()))
                .sorted(Comparator.comparing((com.cretas.aims.entity.inventory.InternalTransferItem line) ->
                        String.valueOf(line.getTransfer().getTransferNumber())).thenComparing(line -> line.getId()))
                .map(line -> new FactoryRecallDTO.TransferredBatch(line.getTransfer().getTransferNumber(),
                        line.getSourceBatchId(), line.getTransfer().getTargetFactoryId(), line.getTargetBatchId(),
                        line.getReceivedQuantity() != null ? line.getReceivedQuantity() : line.getQuantity(),
                        line.getUnit(), line.getTransfer().getStatus().name()))
                .toList();
        return rows.isEmpty() ? null : rows;
    }

    private static List<FactoryRecallDTO.ScopedBatch> scopedBatches(RecallScope scope) {
        if (scope == null || scope.batches().isEmpty()) return null;
        return scope.batches().stream().map(batch ->
                new FactoryRecallDTO.ScopedBatch(batch.id(), batch.number(), batch.unit())).toList();
    }

    private boolean shipmentQuantitiesAgree(String factoryId, FactoryRecallDTO.FinishedBatchTrace row,
                                             List<ShipmentEvidence> evidence) {
        Map<String, BigDecimal> observed = new LinkedHashMap<>();
        for (var shipment : row.shipments()) {
            if (!sameUnit(factoryId, shipment.unit(), row.unit())) return false;
            observed.merge(shipment.shipmentId(), shipment.quantity(), BigDecimal::add);
        }
        List<ShipmentEvidence> supported = evidence.stream().filter(shipment -> row.id().equals(shipment.batch().id())).toList();
        return observed.size() == supported.size() && supported.stream().allMatch(shipment ->
                observed.getOrDefault(shipment.shipmentId(), BigDecimal.ZERO).compareTo(shipment.quantity()) == 0);
    }

    private void validateHistoricalReturns(String factoryId, Long eventId, RecallScope scope) {
        for (ShipmentEvidence shipment : scope.shipments()) {
            if (multipleShipmentsForOrderAndBatch(scope, shipment)) {
                returnLedger(factoryId, eventId, scope, shipment);
            }
        }
    }

    private RecallScope eventScope(String factoryId, RecallEvent event, ProductionBatch production) {
        for (RecallAction action : recallActions(event.getId())) {
            if (!FREEZE_ACTION.equals(action.getActionType()) || isBlank(action.getExecutionNotes())) continue;
            try {
                JsonNode recordedScope = objectMapper.readTree(action.getExecutionNotes()).get("scope");
                if (recordedScope == null) break;
                RecallScope saved = objectMapper.treeToValue(recordedScope, RecallScope.class);
                validateRecordedScope(factoryId, event.getId(), saved);
                return saved.legacy()
                        ? new RecallScope(saved.batches(), shipmentEvidence(factoryId, production), saved.incomplete(), true)
                        : saved;
            } catch (JsonProcessingException ex) {
                throw new BusinessException(409, "召回冻结范围记录无法读取，请核对事件审计记录")
                        .withCode("RECALL_SCOPE_AUDIT_INVALID")
                        .withHint("请联系质量管理员，按召回事件编号核对冻结操作记录");
            }
        }
        if (!eventTargets(factoryId, event.getId(), FINISHED_BATCH_TARGET).isEmpty()) throw scopeChanged();
        return new RecallScope(List.of(), shipmentEvidence(factoryId, production), false, true);
    }

    private void validateRecordedScope(String factoryId, Long eventId, RecallScope scope) {
        if (scope == null || scope.batches() == null || scope.batches().isEmpty()
                || scope.shipments() == null || scope.shipments().isEmpty()
                || scope.shipments().stream().anyMatch(shipment -> !scope.batches().contains(shipment.batch()))) {
            throw scopeChanged();
        }
        Set<String> finished = eventTargets(factoryId, eventId, FINISHED_BATCH_TARGET);
        Set<String> expected = scope.legacy() ? Set.of() : scope.batches().stream().map(BatchRef::id).collect(Collectors.toSet());
        Set<String> shipments = scope.shipments().stream().map(ShipmentEvidence::shipmentId).collect(Collectors.toSet());
        if (!finished.equals(expected) || !shipments.equals(eventTargets(factoryId, eventId, DELIVERY_TARGET))) {
            throw scopeChanged();
        }
    }

    private Set<String> eventTargets(String factoryId, Long eventId, String targetType) {
        return nullSafe(linkArrayService.getOutboundLinks(factoryId, EVENT_OWNER, String.valueOf(eventId))).stream()
                .filter(link -> targetType.equals(link.getTargetType()))
                .map(BusinessLink::getTargetId).collect(Collectors.toSet());
    }

    private void lockForFreeze(String factoryId, ProductionBatch production, RecallScope scope) {
        if (scope.legacy()) {
            FinishedGoodsBatch stock = lockSourceFinishedGoods(factoryId, production);
            if (!matches(factoryId, scope.batches().getFirst(), stock)) throw scopeChanged();
            return;
        }
        Map<String, FinishedGoodsBatch> stock = scopedStock(factoryId, scope.batches(), true);
        if (scope.batches().stream().anyMatch(batch -> !matches(factoryId, batch, stock.get(batch.id())))) {
            throw scopeChanged();
        }
    }

    private Map<String, FinishedGoodsBatch> scopedStock(String factoryId, List<BatchRef> batches, boolean lock) {
        List<String> ids = batches.stream().map(BatchRef::id).sorted().toList();
        if (!lock) {
            return finishedGoodsBatchRepository.findByFactoryIdAndIdIn(factoryId, ids).stream()
                    .collect(Collectors.toMap(FinishedGoodsBatch::getId, stock -> stock));
        }
        Map<String, FinishedGoodsBatch> locked = new LinkedHashMap<>();
        for (String id : ids) {
            finishedGoodsBatchRepository.findByIdAndFactoryIdForUpdate(id, factoryId).ifPresent(stock -> {
                refreshLocked(stock);
                locked.put(id, stock);
            });
        }
        return locked;
    }

    private void refreshLocked(FinishedGoodsBatch stock) {
        if (entityManager == null) throw new IllegalStateException("召回写操作缺少事务锁管理器");
        entityManager.refresh(stock);
    }

    private boolean matches(String factoryId, BatchRef expected, FinishedGoodsBatch actual) {
        return actual != null && factoryId.equals(actual.getFactoryId()) && expected.id().equals(actual.getId())
                && expected.number().equals(actual.getBatchNumber()) && expected.productTypeId().equals(actual.getProductTypeId())
                && sameUnit(factoryId, expected.unit(), actual.getUnit()) && actual.getReturnOrderItemId() == null;
    }

    private BusinessException scopeChanged() {
        return new BusinessException(409, "召回成品范围已变更，请刷新并核对批次关联")
                .withCode("RECALL_FINISHED_SCOPE_CHANGED")
                .withHint("请重新打开召回预览，核对成品批次和出货记录后重试");
    }

    static boolean strictSameNumber(String factoryId, ProductionBatch batch, FinishedGoodsBatch source) {
        return source != null && Objects.equals(factoryId, source.getFactoryId())
                && Objects.equals(batch.getProductTypeId(), source.getProductTypeId())
                && (batch.getProductionPlanId() == null || Objects.equals(batch.getProductionPlanId(), source.getProductionPlanId()));
    }

    private List<ShipmentEvidence> shipmentEvidence(String factoryId, ProductionBatch batch) {
        return shipmentEvidence(factoryId, batch, true);
    }

    private List<ShipmentEvidence> shipmentEvidence(String factoryId, ProductionBatch batch, boolean legacyQuantity) {
        FinishedGoodsBatch source = finishedGoodsBatchRepository
                .findByFactoryIdAndBatchNumber(factoryId, batch.getBatchNumber()).orElse(null);
        if (!strictSameNumber(factoryId, batch, source)) {
            return List.of();
        }
        BatchRef ref = new BatchRef(source.getId(), source.getBatchNumber(), source.getProductTypeId(), source.getUnit());
        com.cretas.aims.dto.traceability.TraceabilityDTO.FullTraceResponse trace =
                traceabilityService.getFullTrace(factoryId, batch.getBatchNumber());
        if (trace == null || trace.getShipments() == null) return List.of();
        Map<String, ShipmentEvidenceBuilder> byDelivery = new LinkedHashMap<>();
        Set<String> seenDeliveries = new HashSet<>();
        for (com.cretas.aims.dto.traceability.TraceabilityDTO.ShipmentInfo row : trace.getShipments()) {
            if (isBlank(row.getShipmentNumber()) || row.getQuantity() == null
                    || row.getQuantity() <= 0d || isBlank(row.getUnit())) continue;
            SalesDeliveryRecord delivery = salesDeliveryRecordRepository
                    .findByFactoryIdAndDeliveryNumber(factoryId, row.getShipmentNumber()).orElse(null);
            if (!isRealShipment(factoryId, delivery)) continue;
            if (!sameUnit(factoryId, source.getUnit(), row.getUnit())) continue;
            if (seenDeliveries.contains(delivery.getId())) continue;
            List<SalesDeliveryItem> matching = nullSafe(delivery.getItems()).stream()
                    .filter(item -> item != null && Objects.equals(source.getId(), item.getFinishedGoodsBatchId())
                            && Objects.equals(batch.getProductTypeId(), item.getProductTypeId())
                            && sameUnit(factoryId, source.getUnit(), item.getUnit()))
                    .toList();
            AllocationEvidence allocation = allocationEvidence(factoryId, ref, delivery, false);
            if (matching.isEmpty() && allocation.quantity().signum() <= 0) continue;
            seenDeliveries.add(delivery.getId());
            Set<BigDecimal> prices = new HashSet<>(matching.stream().map(SalesDeliveryItem::getUnitPrice)
                    .filter(Objects::nonNull).map(BigDecimal::stripTrailingZeros)
                    .collect(Collectors.toSet()));
            prices.addAll(allocation.prices());
            boolean missingPrice = matching.stream().anyMatch(item -> item.getUnitPrice() == null)
                    || allocation.missingPrice();
            if (missingPrice || prices.size() != 1) {
                throw ambiguousPrice();
            }
            BigDecimal actualQuantity = allocation.quantity();
            if (actualQuantity.signum() <= 0) {
                actualQuantity = legacyQuantity ? BigDecimal.valueOf(row.getQuantity()) : matching.stream()
                        .map(SalesDeliveryItem::getDeliveredQuantity).filter(Objects::nonNull)
                        .filter(quantity -> quantity.signum() > 0).reduce(BigDecimal.ZERO, BigDecimal::add);
            }
            if (actualQuantity.signum() <= 0) continue;
            ShipmentEvidenceBuilder builder = byDelivery.computeIfAbsent(delivery.getId(), ignored ->
                    new ShipmentEvidenceBuilder(delivery, prices.iterator().next(), ref));
            builder.quantity = builder.quantity.add(actualQuantity);
        }
        return byDelivery.values().stream().map(ShipmentEvidenceBuilder::build).toList();
    }

    /**
     * B344: 按箱出货只放开简单情形。不满足的出货单记进 blocked, 照旧不进召回范围 (同一批的其它出货单照常召回);
     * simpleConverted 表示至少有一张换算后的出货单满足简单情形、会进范围。
     */
    private PackagedShipments packagedShipments(String factoryId, String productId,
                                                FactoryRecallDTO.FinishedBatchTrace row) {
        BatchRef ref = new BatchRef(row.id(), row.batchNumber(), productId, row.unit());
        Map<String, List<FactoryRecallDTO.TraceShipment>> byShipment = row.shipments().stream()
                .collect(Collectors.groupingBy(FactoryRecallDTO.TraceShipment::shipmentId, LinkedHashMap::new, Collectors.toList()));
        Map<String, BusinessException> blocked = new LinkedHashMap<>();
        boolean simpleConverted = false;
        for (var lines : byShipment.values()) {
            var first = lines.getFirst();
            boolean converted = lines.stream().anyMatch(FactoryRecallDTO.TraceShipment::packagingConverted);
            boolean differentUnit = lines.stream().anyMatch(line -> !sameUnit(factoryId, row.unit(), line.unit()));
            if (!converted && !differentUnit) continue;
            SalesDeliveryRecord delivery = salesDeliveryRecordRepository
                    .findByFactoryIdAndDeliveryNumber(factoryId, first.shipmentNumber()).orElse(null);
            if (!isRealShipment(factoryId, delivery) || !first.shipmentId().equals(delivery.getId())) continue;
            boolean convertible = differentUnit && nullSafe(delivery.getItems()).stream().anyMatch(item ->
                    !sameUnit(factoryId, row.unit(), item.getUnit()) && ShipmentStockUnitConversion.factor(
                            factoryId, unitContractService, item, item.getUnit(), row.unit()) != null);
            if (!converted && !convertible) continue;
            try {
                requireSimplePackagedShipment(factoryId, delivery, ref, converted);
                simpleConverted |= converted && !differentUnit;
            } catch (BusinessException ex) {
                if (!"RECALL_PACKAGED_SHIPMENT_UNSUPPORTED".equals(ex.getErrorCode())) throw ex;
                blocked.put(delivery.getId(), ex);
            }
        }
        return new PackagedShipments(blocked, simpleConverted);
    }

    private List<ShipmentEvidence> shipmentEvidenceForTrace(String factoryId, String productId,
                                                           FactoryRecallDTO.FinishedBatchTrace row,
                                                           Set<String> packagingBlocked) {
        if (row.shipments().isEmpty()) return List.of();
        BatchRef ref = new BatchRef(row.id(), row.batchNumber(), productId, row.unit());
        Map<String, List<FactoryRecallDTO.TraceShipment>> byShipment = row.shipments().stream()
                .collect(Collectors.groupingBy(FactoryRecallDTO.TraceShipment::shipmentId, LinkedHashMap::new, Collectors.toList()));
        var legacyLines = salesDeliveryItemRepository.findLegacyShippedLinesForRecall(factoryId, List.of(row.id()),
                List.of(SalesDeliveryStatus.SHIPPED, SalesDeliveryStatus.DELIVERED));
        List<ShipmentEvidence> result = new ArrayList<>();
        for (var lines : byShipment.values()) {
            var first = lines.getFirst();
            SalesDeliveryRecord delivery = salesDeliveryRecordRepository
                    .findByFactoryIdAndDeliveryNumber(factoryId, first.shipmentNumber()).orElse(null);
            if (!isRealShipment(factoryId, delivery) || !first.shipmentId().equals(delivery.getId())) continue;
            // A boxed shipment outside the simple cases stays out of the scope, as before packaged recall existed.
            if (packagingBlocked.contains(delivery.getId())) continue;
            if (lines.stream().anyMatch(line -> !sameUnit(factoryId, row.unit(), line.unit()))) continue;

            var direct = legacyLines.stream().filter(line -> delivery.getId().equals(line.getDeliveryRecordId())
                    && productId.equals(line.getProductTypeId()) && sameUnit(factoryId, row.unit(), line.getUnit())
                    && line.getDeliveredQuantity() != null && line.getDeliveredQuantity().signum() > 0).toList();
            AllocationEvidence allocated = allocationEvidence(factoryId, ref, delivery, true);
            BigDecimal quantity = direct.stream().map(SalesDeliveryItem::getDeliveredQuantity)
                    .reduce(allocated.quantity(), BigDecimal::add);
            BigDecimal observed = lines.stream().map(FactoryRecallDTO.TraceShipment::quantity).reduce(BigDecimal.ZERO, BigDecimal::add);
            if (quantity.compareTo(observed) != 0) continue;

            Set<BigDecimal> prices = new HashSet<>(allocated.prices());
            direct.stream().map(SalesDeliveryItem::getUnitPrice).filter(Objects::nonNull)
                    .map(BigDecimal::stripTrailingZeros).forEach(prices::add);
            if (allocated.missingPrice() || direct.stream().anyMatch(line -> line.getUnitPrice() == null) || prices.size() != 1) {
                throw ambiguousPrice();
            }
            result.add(new ShipmentEvidence(delivery.getId(), delivery.getDeliveryNumber(), delivery.getCustomerId(),
                    delivery.getCustomerName(), delivery.getSalesOrderId(), quantity, row.unit(), prices.iterator().next(),
                    ref, allocated.converted()));
        }
        return result;
    }

    private void requireSimplePackagedShipment(String factoryId, SalesDeliveryRecord delivery, BatchRef batch,
                                               boolean converted) {
        var lines = delivery.getItems();
        if (lines == null || lines.size() != 1) throw packagingBlocked("singleLine");
        var line = lines.getFirst();
        if (line.getId() == null) throw packagingBlocked("allocation");
        var allocations = nullSafe(allocationRepository.findByFactoryIdAndDeliveryItemId(
                factoryId, line.getId().toString()));
        if (allocations.isEmpty()) throw packagingBlocked("allocation");
        // Both beans exist in production; without them the simple case cannot be proven, so refuse.
        if (shipmentLineage == null || salesOrderRepository == null) throw packagingBlocked("allocation");
        long realShipments = nullSafe(salesDeliveryRecordRepository
                .findByFactoryIdAndSalesOrderId(factoryId, delivery.getSalesOrderId()))
                .stream().filter(candidate -> isRealShipment(factoryId, candidate)).count();
        if (allocations.size() != 1 || realShipments != 1
                || ShipmentStockUnitConversion.hasOtherShippedBatch(factoryId, shipmentLineage, line, batch.id())) {
            throw packagingBlocked("singleBatch");
        }
        var allocation = allocations.getFirst();
        if (!converted) return; // Keep the existing unit-evidence failure when the snapshot is unusable.
        var order = salesOrderRepository.findByIdAndFactoryId(delivery.getSalesOrderId(), factoryId).orElse(null);
        List<SalesOrderItem> orderLines = order == null ? List.of() : nullSafe(order.getItems());
        var source = orderLines.stream().filter(item -> batch.productTypeId().equals(item.getProductTypeId())).toList();
        if (source.size() != 1 || !Objects.equals(source.getFirst().getId(), line.getSalesOrderItemId())
                || !batch.id().equals(allocation.getFinishedGoodsBatchId())
                || !batch.number().equals(allocation.getBatchNumber())
                || line.getDeliveredQuantity() == null || allocation.getAllocatedQty() == null
                || line.getDeliveredQuantity().compareTo(allocation.getAllocatedQty()) != 0
                || !sameUnit(factoryId, allocation.getUnit(), source.getFirst().getUnit())) {
            throw packagingBlocked("allocation");
        }
        if (nonZero(order.getDiscountAmount()) || nonZero(source.getFirst().getDiscountRate())) {
            throw packagingBlocked("discount");
        }
        if (nullSafe(returnOrderRepository.findByFactoryIdAndReturnTypeAndSourceOrderIdOrderByCreatedAtDesc(
                factoryId, ReturnType.SALES_RETURN, delivery.getSalesOrderId())).stream()
                .anyMatch(prior -> prior.getStatus() != ReturnOrderStatus.REJECTED)) {
            throw packagingBlocked("fullReturn");
        }
    }

    private static boolean nonZero(BigDecimal value) {
        return value != null && value.signum() != 0;
    }

    private static BusinessException packagingBlocked(String reason) {
        return new BusinessException(409, RecallMessages.text("packaging." + reason))
                .withCode("RECALL_PACKAGED_SHIPMENT_UNSUPPORTED")
                .withHint(RecallMessages.text("packaging." + reason + ".hint"));
    }

    private boolean isRealShipment(String factoryId, SalesDeliveryRecord delivery) {
        return delivery != null && Objects.equals(factoryId, delivery.getFactoryId())
                && !"MASTER".equals(delivery.getRecordRole())
                && (delivery.getStatus() == SalesDeliveryStatus.SHIPPED || delivery.getStatus() == SalesDeliveryStatus.DELIVERED)
                && !isBlank(delivery.getId()) && !isBlank(delivery.getCustomerId()) && !isBlank(delivery.getSalesOrderId());
    }

    private BusinessException ambiguousPrice() {
        return new BusinessException(409, RecallMessages.text("block.priceAmbiguous"))
                .withCode("RECALL_SHIPMENT_PRICE_AMBIGUOUS")
                .withHint("请先核对该出货单同 SKU 的实际单价，确保只有一个有效单价");
    }

    private AllocationEvidence allocationEvidence(String factoryId, BatchRef source, SalesDeliveryRecord delivery,
                                                   boolean requireExactNumber) {
        if (allocationRepository == null || salesDeliveryItemRepository == null) {
            return AllocationEvidence.empty();
        }
        List<SalesDeliveryItemBatchAllocation> allocations = nullSafe(allocationRepository
                .findByFactoryIdAndFinishedGoodsBatchId(factoryId, source.id()));
        var allocationsPerLine = allocations.stream().filter(Objects::nonNull)
                .collect(Collectors.groupingBy(SalesDeliveryItemBatchAllocation::getDeliveryItemId, Collectors.counting()));
        BigDecimal quantity = BigDecimal.ZERO;
        Set<BigDecimal> prices = new HashSet<>();
        boolean missingPrice = false;
        boolean converted = false;
        for (SalesDeliveryItemBatchAllocation allocation : allocations) {
            if (allocation == null || allocation.getAllocatedQty() == null
                    || allocation.getAllocatedQty().signum() <= 0
                    || !Objects.equals(factoryId, allocation.getFactoryId())
                    || !Objects.equals(source.id(), allocation.getFinishedGoodsBatchId())
                    || (requireExactNumber && !source.number().equals(allocation.getBatchNumber()))) continue;
            Long itemId;
            try {
                itemId = Long.valueOf(allocation.getDeliveryItemId());
            } catch (RuntimeException ex) {
                continue;
            }
            SalesDeliveryItem item = salesDeliveryItemRepository.findById(itemId).orElse(null);
            if (item == null || !Objects.equals(delivery.getId(), item.getDeliveryRecordId())
                    || !Objects.equals(source.productTypeId(), item.getProductTypeId())) continue;
            String unit = isBlank(allocation.getUnit()) ? item.getUnit() : allocation.getUnit();
            boolean same = sameUnit(factoryId, source.unit(), unit);
            if (!same && !requireExactNumber) continue;
            BigDecimal factor = same ? BigDecimal.ONE
                    : ShipmentStockUnitConversion.factor(factoryId, unitContractService, item, unit, source.unit());
            BigDecimal nativeQuantity = same ? allocation.getAllocatedQty()
                    : allocationsPerLine.get(allocation.getDeliveryItemId()) == 1
                    ? ShipmentStockUnitConversion.shippedStockQuantity(factoryId, unitContractService, shipmentLineage,
                            item, source.id(), source.unit(), allocation.getAllocatedQty(), factor) : null;
            if (nativeQuantity == null) continue;
            converted |= !same;
            quantity = quantity.add(nativeQuantity);
            BigDecimal price = item.getUnitPrice();
            if (price == null) {
                missingPrice = true;
            } else {
                BigDecimal salesPerStock = same ? BigDecimal.ONE : ShipmentStockUnitConversion
                        .salesQuantityPerStockUnit(allocation.getAllocatedQty(), nativeQuantity);
                prices.add(price.multiply(salesPerStock).stripTrailingZeros());
            }
        }
        return new AllocationEvidence(quantity, prices, missingPrice, converted);
    }

    private boolean multipleShipmentsForOrderAndBatch(RecallScope scope, ShipmentEvidence shipment) {
        return scope.shipments().stream().filter(item -> Objects.equals(item.sourceOrderId(), shipment.sourceOrderId())
                        && item.batch().id().equals(shipment.batch().id()))
                .map(ShipmentEvidence::shipmentId).distinct().count() > 1;
    }

    private ReturnLedger returnLedger(String factoryId, Long eventId, RecallScope scope, ShipmentEvidence shipment) {
        List<ReturnOrder> orders = nullSafe(returnOrderRepository
                .findByFactoryIdAndReturnTypeAndSourceOrderIdOrderByCreatedAtDesc(
                        factoryId, ReturnType.SALES_RETURN, shipment.sourceOrderId()));
        BatchRef batch = shipment.batch();
        boolean multiShipmentSameOrder = multipleShipmentsForOrderAndBatch(scope, shipment);
        List<ReturnOrder> relevant = new ArrayList<>();
        for (ReturnOrder order : orders) {
            BigDecimal qty = quantityForBatch(order, batch);
            if (qty.signum() <= 0) continue;
            if (hasShipmentMarker(order, shipment.shipmentId())) {
                relevant.add(order);
            } else if (!scope.legacy() && order.getRemark() != null && order.getRemark().contains("SHIPMENT_ID=")) {
                continue;
            } else if (multiShipmentSameOrder) {
                throw new BusinessException(409, RecallMessages.text("block.returnAmbiguous"))
                        .withCode("RECALL_RETURN_SHIPMENT_AMBIGUOUS")
                        .withHint("请补齐退货与具体出货单的关联后重试");
            } else {
                relevant.add(order);
            }
        }
        BigDecimal completed = relevant.stream().filter(order -> order.getStatus() == ReturnOrderStatus.COMPLETED)
                .map(order -> quantityForBatch(order, batch)).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal pending = relevant.stream().filter(this::isPending)
                .map(order -> quantityForBatch(order, batch)).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal overage = completed.add(pending).subtract(shipment.quantity());
        if (overage.signum() < 0) overage = BigDecimal.ZERO;
        BigDecimal remaining = shipment.quantity().subtract(completed).subtract(pending);
        if (remaining.signum() < 0) remaining = BigDecimal.ZERO;
        return new ReturnLedger(relevant, completed, pending, remaining, overage,
                hasCustomerAck(eventId, shipment));
    }

    private boolean hasCustomerAck(Long eventId, ShipmentEvidence shipment) {
        return recallActions(eventId).stream().anyMatch(action -> "CUSTOMER_REPLY".equals(action.getActionType())
                && action.getExecutionNotes() != null
                && action.getExecutionNotes().contains("\"shipmentId\":\"" + shipment.shipmentId() + "\""));
    }

    private FactoryRecallDTO.ShipmentView.ShipmentViewBuilder shipmentView(ShipmentEvidence shipment, RecallScope scope) {
        return FactoryRecallDTO.ShipmentView.builder()
                .shipmentId(shipment.shipmentId()).shipmentNumber(shipment.shipmentNumber())
                .customerName(shipment.customerName()).quantity(shipment.quantity()).unit(shipment.unit())
                .finishedBatchNumber(scope.legacy() ? null : shipment.batch().number())
                .returnShipmentId(scope.legacy() ? null : returnShipmentId(shipment));
    }

    private FactoryRecallDTO.ShipmentView toShipmentView(ShipmentEvidence shipment, RecallScope scope) {
        // Event-specific return figures are filled by eventView's detailed path.
        return shipmentView(shipment, scope)
                .returnedQuantity(BigDecimal.ZERO).pendingReturnQuantity(BigDecimal.ZERO)
                .remainingReturnQuantity(shipment.quantity()).acknowledged(false)
                .returnOrders(List.of()).build();
    }

    private FactoryRecallDTO.ShipmentView detailedShipmentView(String factoryId, RecallEvent event,
                                                                 RecallScope scope,
                                                                 ShipmentEvidence shipment) {
        ReturnLedger ledger = returnLedger(factoryId, event.getId(), scope, shipment);
        List<FactoryRecallDTO.ReturnOrderSummary> orders = ledger.orders().stream()
                .map(order -> returnSummary(order, shipment.batch()))
                .toList();
        return shipmentView(shipment, scope)
                .returnedQuantity(ledger.completed()).pendingReturnQuantity(ledger.pending())
                .remainingReturnQuantity(ledger.remaining()).acknowledged(ledger.acknowledged())
                .returnOrders(orders).build();
    }

    private FactoryRecallDTO.ReturnOrderSummary returnSummary(ReturnOrder order, BatchRef batch) {
        return FactoryRecallDTO.ReturnOrderSummary.builder()
                .id(order.getId()).returnNumber(order.getReturnNumber())
                .status(order.getStatus() == null ? null : order.getStatus().name())
                .quantity(quantityForBatch(order, batch)).build();
    }

    private FinishedGoodsBatch lockSourceFinishedGoods(String factoryId, ProductionBatch batch) {
        FinishedGoodsBatch source = finishedGoodsBatchRepository
                .findByFactoryIdAndBatchNumberForUpdate(factoryId, batch.getBatchNumber()).orElse(null);
        if (source != null) refreshLocked(source);
        if (!strictSameNumber(factoryId, batch, source)) {
            throw new BusinessException(409, "找不到与生产批次严格匹配的成品库存批次")
                    .withCode("RECALL_SOURCE_FINISHED_BATCH_REQUIRED")
                    .withHint("请核对同工厂、同 SKU、同批次号和原生单位的成品库存批次");
        }
        return source;
    }

    private boolean hasIsolatedReturn(String factoryId, ReturnOrder order, BatchRef batch) {
        if (order == null || order.getStatus() != ReturnOrderStatus.COMPLETED) return false;
        if (finishedGoodsBatchRepository == null) return false;
        List<FinishedGoodsBatch> batches = finishedGoodsBatchRepository
                .findByFactoryIdOrderByCreatedAtDesc(factoryId, Pageable.unpaged()).getContent();
        FinishedGoodsBatch source = finishedGoodsBatchRepository
                .findByFactoryIdAndBatchNumber(factoryId, batch.number()).orElse(null);
        if (!matches(factoryId, batch, source)) return false;
        List<ReturnOrderItem> items = nullSafe(order.getItems());
        boolean matched = false;
        for (int index = 0; index < items.size(); index++) {
            ReturnOrderItem item = items.get(index);
            if (item == null) continue;
            if (!Objects.equals(batch.productTypeId(), item.getProductTypeId())
                    || !Objects.equals(batch.number(), item.getBatchNumber())) continue;
            matched = true;
            boolean hasSourceLink = !isBlank(item.getSourceFinishedGoodsBatchId());
            boolean stableLineLink = item.getId() != null
                    && hasSourceLink
                    && Objects.equals(source.getId(), item.getSourceFinishedGoodsBatchId());
            if (hasSourceLink && !stableLineLink) return false;
            if (!stableLineLink && items.size() != 1) return false;
            String expected = "RTN-" + order.getReturnNumber() + "-" + (index + 1);
            List<FinishedGoodsBatch> candidates = stableLineLink
                    ? finishedGoodsBatchRepository.findByFactoryIdAndReturnOrderItemId(
                            factoryId, item.getId())
                    : batches;
            if (candidates == null || (stableLineLink && candidates.size() != 1)) return false;
            boolean found = candidates.stream().anyMatch(candidate -> candidate != null
                    && Objects.equals(factoryId, candidate.getFactoryId())
                    && (stableLineLink || expected.equals(candidate.getBatchNumber()))
                    && (!stableLineLink || Objects.equals(item.getId(), candidate.getReturnOrderItemId()))
                    && item.getQuantity() != null && candidate.getProducedQuantity() != null
                    && returnedBatchStatusAllowsReceipt(candidate, factoryId, item.getQuantity())
                    && Objects.equals(batch.productTypeId(), candidate.getProductTypeId())
                    && sameUnit(factoryId, source.getUnit(), candidate.getUnit())
                    && zero(candidate.getShippedQuantity())
                    && zero(candidate.getReservedQuantity())
                    && returnedQuantityProven(candidate, item.getQuantity(), factoryId));
            if (!found) return false;
        }
        return matched;
    }

    /**
     * A completed return can have been disposed after receipt.  In that case
     * the child batch's produced quantity is smaller than the return line, so
     * equality with producedQuantity alone would erase the historical receipt.
     * Only a real SCRAP adjustment written for this exact child batch can prove
     * the missing quantity; no other inventory row or status is accepted.
     */
    private boolean returnedQuantityProven(FinishedGoodsBatch returnedBatch, BigDecimal returnedQuantity,
                                           String factoryId) {
        // 抽样消耗也是这批退回货的已知去向: 证明「收到过多少」要加回来
        BigDecimal physical = physicalQuantity(returnedBatch).add(sampledQuantity(returnedBatch));
        if (returnedQuantity.compareTo(physical) == 0
                && FinishedGoodsBatch.Status.DEFECTIVE.equals(returnedBatch.getStatus())) return true;
        if (returnedQuantity.compareTo(physical) < 0) return false;
        BigDecimal scrapped = scrappedReturnQuantity(factoryId, returnedBatch.getId(),
                returnedBatch.getProducedQuantity());
        return scrapped != null && returnedQuantity.compareTo(physical.add(scrapped)) == 0;
    }

    private boolean returnedBatchStatusAllowsReceipt(FinishedGoodsBatch returnedBatch,
                                                      String factoryId,
                                                      BigDecimal returnedQuantity) {
        if (FinishedGoodsBatch.Status.DEFECTIVE.equals(returnedBatch.getStatus())) {
            return true;
        }
        return FinishedGoodsBatch.Status.DEPLETED.equals(returnedBatch.getStatus())
                && physicalQuantity(returnedBatch).signum() == 0
                && scrappedReturnQuantity(factoryId, returnedBatch.getId(),
                returnedBatch.getProducedQuantity()) != null
                && returnedQuantityProven(returnedBatch, returnedQuantity, factoryId);
    }

    /** 退回成品的处置证据: 报废/销毁 (SCRAP), 以及客户自有货退还客户 (RETURN_TO_CUSTOMER)。 */
    private static final Set<String> DISPOSAL_ADJUSTMENT_TYPES = Set.of("SCRAP", "RETURN_TO_CUSTOMER");

    private BigDecimal scrappedReturnQuantity(String factoryId, String batchId,
                                              BigDecimal currentProduced) {
        if (isBlank(factoryId) || isBlank(batchId) || finishedGoodsAdjustmentLogRepository == null
                || disposalRecordRepository == null || currentProduced == null
                || currentProduced.signum() < 0) return null;
        List<FinishedGoodsAdjustmentLog> history;
        try {
            history = finishedGoodsAdjustmentLogRepository.findByBatchIdOrderByCreatedAtDesc(batchId);
        } catch (RuntimeException ex) {
            log.warn("读取退回成品 SCRAP 调整证据失败: factory={}, batchId={}", factoryId, batchId, ex);
            return null;
        }
        List<FinishedGoodsAdjustmentLog> scrap = nullSafe(history).stream()
                .filter(entry -> entry != null
                        && Objects.equals(factoryId, entry.getFactoryId())
                        && Objects.equals(batchId, entry.getBatchId())
                        && DISPOSAL_ADJUSTMENT_TYPES.contains(entry.getReferenceType()))
                .sorted((left, right) -> {
                    LocalDateTime l = left.getCreatedAt();
                    LocalDateTime r = right.getCreatedAt();
                    if (l == null && r == null) return Long.compare(nullSafeId(left), nullSafeId(right));
                    if (l == null) return -1;
                    if (r == null) return 1;
                    int byTime = l.compareTo(r);
                    return byTime != 0 ? byTime : Long.compare(nullSafeId(left), nullSafeId(right));
                })
                .toList();
        if (scrap.isEmpty()) return null;

        BigDecimal disposed = BigDecimal.ZERO;
        BigDecimal expectedBefore = null;
        Set<Long> disposalIds = new HashSet<>();
        for (FinishedGoodsAdjustmentLog entry : scrap) {
            BigDecimal adjustment = entry.getAdjustmentQuantity();
            BigDecimal before = entry.getBeforeProduced();
            BigDecimal after = entry.getAfterProduced();
            Long disposalId = parseDisposalId(entry.getReason());
            if (adjustment == null || before == null || after == null
                    || adjustment.signum() >= 0
                    || before.signum() < 0 || after.signum() < 0
                    || before.subtract(adjustment.abs()).compareTo(after) != 0
                    || disposalId == null || !disposalIds.add(disposalId)
                    || !approvedDisposalEvidence(factoryId, batchId, entry, disposalId)) {
                return null;
            }
            if (expectedBefore != null && expectedBefore.compareTo(before) != 0) return null;
            expectedBefore = after;
            disposed = disposed.add(adjustment.abs());
        }
        if (expectedBefore == null || expectedBefore.compareTo(currentProduced) != 0) return null;
        return disposed.signum() > 0 ? disposed : null;
    }

    private boolean approvedDisposalEvidence(String factoryId, String batchId,
                                              FinishedGoodsAdjustmentLog entry, Long disposalId) {
        String reason = entry.getReason();
        if (isBlank(reason) || !reason.startsWith("报损审批 [id=")) return false;
        Optional<DisposalRecord> record;
        try {
            record = disposalRecordRepository.findById(disposalId);
        } catch (RuntimeException ex) {
            return false;
        }
        if (record.isEmpty()) return false;
        DisposalRecord disposal = record.get();
        return Boolean.TRUE.equals(disposal.getIsApproved())
                && "APPROVED".equals(disposal.getApprovalStatus())
                && disposal.getApprovedBy() != null
                && entry.getOperatorId() != null
                && Objects.equals(entry.getOperatorId(), disposal.getApprovedBy().longValue())
                && disposal.getApprovalDate() != null
                && Objects.equals(factoryId, disposal.getFactoryId())
                && Objects.equals(batchId, disposal.getFinishedGoodsBatchId())
                && disposal.getDisposalQuantity() != null
                && disposal.getDisposalQuantity().compareTo(entry.getAdjustmentQuantity().abs()) == 0
                // 退还客户的扣减只能由退还客户单证明, 报废扣减只能由报废/销毁单证明
                && Objects.equals("RETURN_TO_CUSTOMER".equals(entry.getReferenceType()),
                        "RETURN_TO_CUSTOMER".equals(disposal.getDisposalType()));
    }

    private Long parseDisposalId(String reason) {
        if (isBlank(reason) || !reason.startsWith("报损审批 [id=")) return null;
        int end = reason.indexOf(']', "报损审批 [id=".length());
        if (end < 0) return null;
        try {
            return Long.valueOf(reason.substring("报损审批 [id=".length(), end));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private long nullSafeId(FinishedGoodsAdjustmentLog entry) {
        return entry.getId() == null ? Long.MIN_VALUE : entry.getId();
    }

    private boolean zero(BigDecimal value) {
        return value != null && value.signum() == 0;
    }

    private List<RecallEvent> eventsForBatch(String factoryId, Long batchId) {
        return linkedEvents(factoryId, BATCH_TARGET, String.valueOf(batchId));
    }

    private List<RecallEvent> linkedEvents(String factoryId, String targetType, String targetId) {
        return FinishedGoodsRecallGuard.linkedEvents(recallEventRepository, factoryId,
                nullSafe(linkArrayService.getInboundLinks(factoryId, targetType, targetId)));
    }

    private boolean hasBatchLink(String factoryId, RecallEvent event) {
        return nullSafe(linkArrayService.getOutboundLinks(
                factoryId, EVENT_OWNER, String.valueOf(event.getId()))).stream()
                .anyMatch(link -> {
                    Long batchId = parseLong(link.getTargetId());
                    return BATCH_TARGET.equals(link.getTargetType()) && batchId != null
                            && productionBatchRepository.findByIdAndFactoryId(batchId, factoryId).isPresent();
                });
    }

    private RecallEvent findActiveEventForBatch(String factoryId, Long batchId) {
        return eventsForBatch(factoryId, batchId).stream()
                .filter(event -> !COMPLETED.equals(event.getStatus())).findFirst().orElse(null);
    }

    private ProductionBatch batchForEvent(String factoryId, RecallEvent event) {
        for (BusinessLink link : nullSafe(linkArrayService.getOutboundLinks(
                factoryId, EVENT_OWNER, String.valueOf(event.getId())))) {
            if (BATCH_TARGET.equals(link.getTargetType())) {
                Long id = parseLong(link.getTargetId());
                if (id != null) return productionBatchRepository.findByIdAndFactoryId(id, factoryId).orElse(null);
            }
        }
        return null;
    }

    private ProductionBatch requireBatchForEvent(String factoryId, RecallEvent event) {
        ProductionBatch batch = batchForEvent(factoryId, event);
        if (batch == null) throw new BusinessException(409, "召回事件缺少生产批次关联")
                .withHint("请先补齐召回事件与生产批次的关联后重试");
        return batch;
    }

    /** Package-private read helpers shared by the follow-up projection. */
    RecallEvent followUpEvent(String factoryId, Long eventId) {
        return loadEvent(factoryId, eventId);
    }

    ProductionBatch followUpBatch(String factoryId, RecallEvent event) {
        return requireBatchForEvent(factoryId, event);
    }

    List<RecallAction> followUpActions(Long eventId) {
        return recallActions(eventId);
    }

    List<FactoryRecallDTO.ScopedBatch> followUpScopedBatches(String factoryId, RecallEvent event, ProductionBatch batch) {
        RecallScope scope = eventScope(factoryId, event, batch);
        return scope.legacy() ? List.of() : scopedBatches(scope);
    }

    List<ReturnOrder> followUpReturnOrders(String factoryId, RecallEvent event, ProductionBatch batch) {
        RecallScope scope = eventScope(factoryId, event, batch);
        Set<String> seen = new HashSet<>();
        List<ReturnOrder> result = new ArrayList<>();
        for (ShipmentEvidence shipment : scope.shipments()) {
            for (ReturnOrder order : returnLedger(factoryId, event.getId(), scope, shipment).orders()) {
                if (order != null && !isBlank(order.getId()) && seen.add(order.getId())) result.add(order);
            }
        }
        return result;
    }

    BigDecimal followUpQuantityForBatch(ReturnOrder order, ProductionBatch batch) {
        return followUpQuantityForBatch(order, batch.getBatchNumber(), batch.getProductTypeId());
    }

    BigDecimal followUpQuantityForBatch(ReturnOrder order, String batchNumber, String productTypeId) {
        return quantityForBatch(order, new BatchRef(null, batchNumber, productTypeId, null));
    }

    BigDecimal followUpPhysicalQuantity(FinishedGoodsBatch batch) {
        return physicalQuantity(batch);
    }

    BigDecimal followUpSampledQuantity(FinishedGoodsBatch batch) {
        return sampledQuantity(batch);
    }

    BigDecimal followUpScrappedQuantity(String factoryId, FinishedGoodsBatch batch) {
        return scrappedReturnQuantity(factoryId, batch.getId(), batch.getProducedQuantity());
    }

    boolean followUpStatusAllowsReceipt(String factoryId, FinishedGoodsBatch batch,
                                        BigDecimal receivedQuantity) {
        return returnedBatchStatusAllowsReceipt(batch, factoryId, receivedQuantity);
    }

    private ProductionBatch loadBatch(String factoryId, Long batchId, boolean lock) {
        Optional<ProductionBatch> result = lock
                ? productionBatchRepository.findByIdAndFactoryIdForUpdate(batchId, factoryId)
                : productionBatchRepository.findByIdAndFactoryId(batchId, factoryId);
        return result.orElseThrow(() -> new BusinessException(404, "生产批次不存在或不属于当前工厂"));
    }

    private RecallEvent loadEvent(String factoryId, Long eventId) {
        RecallEvent event = recallEventRepository.findById(eventId)
                .orElseThrow(() -> new BusinessException(404, "召回事件不存在"));
        if (!Objects.equals(factoryId, event.getFactoryId())) {
            throw new BusinessException(403, "召回事件不属于当前工厂");
        }
        return event;
    }

    private RecallEvent loadEventForUpdate(String factoryId, Long eventId) {
        RecallEvent event = loadEvent(factoryId, eventId);
        if (entityManager == null) {
            throw new IllegalStateException("召回写操作缺少事务锁管理器");
        }
        entityManager.lock(event, LockModeType.PESSIMISTIC_WRITE);
        entityManager.refresh(event);
        return event;
    }

    private void ensureOpen(RecallEvent event) {
        if (COMPLETED.equals(event.getStatus())) {
            throw new BusinessException(409, "召回事件已结案")
                    .withHint("请刷新召回状态，已结案事件不能重复操作");
        }
    }

    private void link(String factoryId, String ownerType, String ownerId, String linkType, String targetType,
                      String targetId, Long actorId, String description) {
        linkArrayService.link(factoryId, ownerType, ownerId,
                linkType, targetType, targetId, description, actorId == null ? null : String.valueOf(actorId));
    }

    private void saveAction(RecallEvent event, String actionType, Long batchId, Long actorId,
                            String executionNotes, boolean completed) {
        RecallAction action = RecallAction.builder()
                .recallEventId(event.getId()).actionType(actionType)
                .targetEntityType(BATCH_TARGET).targetEntityId(batchId)
                .status(completed ? "COMPLETED" : "PENDING")
                .executedAt(completed ? LocalDateTime.now() : null)
                .executionNotes(executionNotes).build();
        recallActionRepository.save(action);
    }

    private List<RecallAction> recallActions(Long eventId) {
        return nullSafe(recallActionRepository.findByRecallEventIdOrderByCreatedAtAsc(eventId));
    }

    private String nextEventCode() {
        for (int attempt = 0; attempt < 5; attempt++) {
            String code = "RECALL-" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE)
                    + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
            if (recallEventRepository.findByEventCode(code).isEmpty()) return code;
        }
        throw new BusinessException(503, "暂时无法生成唯一召回事件编号");
    }

    private String notes(Map<String, Object> values) {
        try { return objectMapper.writeValueAsString(values); }
        catch (JsonProcessingException e) { throw new BusinessException(500, "召回审计信息序列化失败"); }
    }

    private String returnMarker(Long eventId, String shipmentId) {
        return "RECALL_EVENT_ID=" + eventId + ";SHIPMENT_ID=" + shipmentId + ";";
    }

    private boolean hasShipmentMarker(ReturnOrder order, String shipmentId) {
        return order.getRemark() != null && order.getRemark().contains("SHIPMENT_ID=" + shipmentId + ";");
    }

    private BigDecimal quantityForBatch(ReturnOrder order, BatchRef batch) {
        if (order == null || order.getReturnType() != ReturnType.SALES_RETURN
                || Boolean.FALSE.equals(order.getWithGoods())) return BigDecimal.ZERO;
        return nullSafe(order.getItems()).stream().filter(item -> item != null
                        && Objects.equals(batch.productTypeId(), item.getProductTypeId())
                        && Objects.equals(batch.number(), item.getBatchNumber())
                        && item.getQuantity() != null && item.getQuantity().signum() > 0)
                .map(ReturnOrderItem::getQuantity).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private boolean isPending(ReturnOrder order) {
        return order != null && order.getStatus() != ReturnOrderStatus.REJECTED
                && order.getStatus() != ReturnOrderStatus.COMPLETED;
    }

    private ShipmentEvidence findShipment(RecallScope scope, String shipmentId, boolean forReturn) {
        List<ShipmentEvidence> matches = scope.shipments().stream().filter(item -> item.shipmentId().equals(shipmentId)
                || (forReturn && !scope.legacy() && returnShipmentId(item).equals(shipmentId))).toList();
        if (matches.isEmpty()) {
            throw new BusinessException(409, "出货单不是该召回批次的真实出货记录")
                    .withHint("请从该召回批次的真实出货记录中选择出货单");
        }
        if (forReturn && matches.size() != 1) {
            throw new BusinessException(409, "该出货单涉及多个召回成品批，请选择实际退回的批次")
                    .withCode("RECALL_RETURN_BATCH_REQUIRED")
                    .withHint("请刷新召回详情后按出货单下的成品批次登记退货");
        }
        return matches.getFirst();
    }

    private String returnShipmentId(ShipmentEvidence shipment) {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        return "recall:" + encoder.encodeToString(shipment.shipmentId().getBytes(StandardCharsets.UTF_8)) + ":"
                + encoder.encodeToString(shipment.batch().id().getBytes(StandardCharsets.UTF_8));
    }

    private String sourceUnit(String factoryId, ProductionBatch batch) {
        FinishedGoodsBatch source = finishedGoodsBatchRepository
                .findByFactoryIdAndBatchNumber(factoryId, batch.getBatchNumber()).orElse(null);
        return source == null ? batch.getUnit() : source.getUnit();
    }

    private BigDecimal physicalQuantity(FinishedGoodsBatch source) {
        return source.physicalBalance();
    }

    private static BigDecimal sampledQuantity(FinishedGoodsBatch source) {
        return source.getSampleConsumedQuantity() == null ? BigDecimal.ZERO : source.getSampleConsumedQuantity();
    }

    private boolean originalStockUnavailable(FinishedGoodsBatch source) {
        return FinishedGoodsBatch.Status.DEFECTIVE.equals(source.getStatus())
                || ((FinishedGoodsBatch.Status.DEPLETED.equals(source.getStatus())
                    || FinishedGoodsBatch.Status.REVERSED.equals(source.getStatus()))
                && physicalQuantity(source).signum() <= 0);
    }

    private BigDecimal remainingInventory(String factoryId, ProductionBatch batch) {
        FinishedGoodsBatch source = finishedGoodsBatchRepository
                .findByFactoryIdAndBatchNumber(factoryId, batch.getBatchNumber()).orElse(null);
        return source == null ? BigDecimal.ZERO : physicalQuantity(source);
    }

    private FactoryRecallDTO.Blocker blocker(String code, String message, String shipmentId, BigDecimal quantity) {
        return FactoryRecallDTO.Blocker.builder().code(code).message(message)
                .shipmentId(shipmentId).quantity(quantity).build();
    }

    static Long parseLong(String value) {
        try { return value == null ? null : Long.valueOf(value); } catch (NumberFormatException e) { return null; }
    }

    private boolean isBlank(String value) { return value == null || value.isBlank(); }

    private boolean sameUnit(String factoryId, String left, String right) {
        if (left == null || right == null) return false;
        if (unitContractService == null) {
            throw new IllegalStateException("UnitContractService is required for unit identity checks");
        }
        String canonicalLeft = unitContractService.storageUnit(factoryId, left);
        String canonicalRight = unitContractService.storageUnit(factoryId, right);
        return canonicalLeft != null && !canonicalLeft.isBlank()
                && Objects.equals(canonicalLeft, canonicalRight);
    }

    private static <T> List<T> nullSafe(List<T> source) { return source == null ? Collections.emptyList() : source; }

    private record BatchRef(String id, String number, String productTypeId, String unit) { }

    private record FrozenStock(String id, String batchNumber, String unit, BigDecimal remainingQuantity) { }

    private record RecallScope(List<BatchRef> batches, List<ShipmentEvidence> shipments,
                               boolean incomplete, boolean legacy) { }

    private record ShipmentEvidence(String shipmentId, String shipmentNumber, String customerId,
                                    String customerName, String sourceOrderId,
                                    BigDecimal quantity, String unit, BigDecimal unitPrice, BatchRef batch,
                                    boolean packagingConverted) { }

    private static final class ShipmentEvidenceBuilder {
        private final SalesDeliveryRecord delivery;
        private final BigDecimal unitPrice;
        private final BatchRef batch;
        private BigDecimal quantity = BigDecimal.ZERO;

        private ShipmentEvidenceBuilder(SalesDeliveryRecord delivery, BigDecimal unitPrice, BatchRef batch) {
            this.delivery = delivery;
            this.unitPrice = unitPrice;
            this.batch = batch;
        }

        private ShipmentEvidence build() {
            return new ShipmentEvidence(delivery.getId(), delivery.getDeliveryNumber(), delivery.getCustomerId(),
                    delivery.getCustomerName(), delivery.getSalesOrderId(), quantity, batch.unit(), unitPrice, batch, false);
        }
    }

    private record ReturnLedger(List<ReturnOrder> orders, BigDecimal completed, BigDecimal pending,
                                BigDecimal remaining, BigDecimal overage, boolean acknowledged) { }

    private record PackagedShipments(Map<String, BusinessException> blocked, boolean simpleConverted) { }

    private record AllocationEvidence(BigDecimal quantity, Set<BigDecimal> prices,
                                      boolean missingPrice, boolean converted) {
        private static AllocationEvidence empty() {
            return new AllocationEvidence(BigDecimal.ZERO, Set.of(), false, false);
        }
    }
}
