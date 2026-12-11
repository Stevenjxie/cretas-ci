package com.cretas.aims.service.quality;

import com.cretas.aims.i18n.RequestLocaleContext;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.cretas.aims.dto.inventory.CreateReturnOrderRequest;
import com.cretas.aims.dto.traceability.TraceabilityDTO;
import com.cretas.aims.dto.quality.FactoryRecallDTO;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.DisposalRecord;
import com.cretas.aims.entity.common.BusinessLink;
import com.cretas.aims.entity.foodsafety.RecallAction;
import com.cretas.aims.entity.foodsafety.RecallEvent;
import com.cretas.aims.entity.enums.ReturnOrderStatus;
import com.cretas.aims.entity.enums.ReturnType;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.entity.inventory.FinishedGoodsAdjustmentLog;
import com.cretas.aims.entity.inventory.ReturnOrder;
import com.cretas.aims.entity.inventory.ReturnOrderItem;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.sales.SalesDeliveryItemBatchAllocation;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.foodsafety.RecallActionRepository;
import com.cretas.aims.repository.foodsafety.RecallEventRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.InternalTransferItemRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsAdjustmentLogRepository;
import com.cretas.aims.repository.inventory.ReturnOrderRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryItemRepository;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.repository.sales.SalesDeliveryItemBatchAllocationRepository;
import com.cretas.aims.repository.DisposalRecordRepository;
import com.cretas.aims.service.LinkArrayService;
import com.cretas.aims.service.TraceabilityService;
import com.cretas.aims.service.inventory.ReturnOrderService;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

/** Real service behavior contract for factory scoped recall evidence and return limits. */
@ExtendWith(MockitoExtension.class)
class FactoryRecallServiceContractTest {

    private static final String FACTORY = "F006";
    private static final Long BATCH_ID = 41L;

    @InjectMocks
    private FactoryRecallService service;
    @Mock private RecallEventRepository recallEventRepository;
    @Mock private RecallActionRepository recallActionRepository;
    @Mock private ProductionBatchRepository productionBatchRepository;
    @Mock private FinishedGoodsBatchRepository finishedGoodsBatchRepository;
    @Mock private SalesDeliveryRecordRepository salesDeliveryRecordRepository;
    @Mock private SalesDeliveryItemRepository salesDeliveryItemRepository;
    @Mock private SalesDeliveryItemBatchAllocationRepository allocationRepository;
    @Mock private ReturnOrderRepository returnOrderRepository;
    @Mock private ReturnOrderService returnOrderService;
    @Mock private TraceabilityService traceabilityService;
    @Mock private LinkArrayService linkArrayService;
    @Spy private ObjectMapper objectMapper = new ObjectMapper();
    @Mock private EntityManager entityManager;
    @Mock private FinishedGoodsAdjustmentLogRepository finishedGoodsAdjustmentLogRepository;
    @Mock private DisposalRecordRepository disposalRecordRepository;
    @Mock private UnitContractService unitContractService;
    @Mock private BatchLineageEdgeRepository lineage;
    @Mock private InternalTransferItemRepository transfers;

    private ProductionBatch batch;
    private FinishedGoodsBatch source;
    private SalesDeliveryRecord delivery;

    @BeforeEach
    void setUp() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "unitContractService", unitContractService);
        org.mockito.Mockito.lenient().when(unitContractService.storageUnit(anyString(), anyString())).thenAnswer(invocation ->
                com.cretas.aims.service.unit.impl.UnitContractServiceImpl
                        .crossLanguageCode(invocation.getArgument(1)));
        ReflectionTestUtils.setField(service, "entityManager", entityManager);
        ReflectionTestUtils.setField(service, "finishedGoodsAdjustmentLogRepository",
                finishedGoodsAdjustmentLogRepository);
        ReflectionTestUtils.setField(service, "disposalRecordRepository", disposalRecordRepository);
        ReflectionTestUtils.setField(service, "traceReader", new FactoryRecallTraceReader(
                productionBatchRepository, finishedGoodsBatchRepository, lineage,
                allocationRepository, salesDeliveryItemRepository, unitContractService,
                new FactoryRecallTransferReader(transfers, finishedGoodsBatchRepository)));
        batch = new ProductionBatch();
        batch.setId(BATCH_ID);
        batch.setFactoryId(FACTORY);
        batch.setBatchNumber("PB-41");
        batch.setProductTypeId("SKU-A");
        batch.setProductName("A");
        batch.setUnit("kg");

        source = new FinishedGoodsBatch();
        source.setId("fg-41");
        source.setFactoryId(FACTORY);
        source.setBatchNumber("PB-41");
        source.setProductTypeId("SKU-A");
        source.setProductName("A");
        source.setProducedQuantity(new BigDecimal("10"));
        source.setShippedQuantity(BigDecimal.ZERO);
        source.setReservedQuantity(BigDecimal.ZERO);
        source.setUnit("kg");
        source.setStatus(FinishedGoodsBatch.Status.AVAILABLE);

        delivery = new SalesDeliveryRecord();
        delivery.setId("delivery-1");
        delivery.setFactoryId(FACTORY);
        delivery.setDeliveryNumber("SO-DEL-1");
        delivery.setCustomerId("customer-1");
        delivery.setSalesOrderId("sales-order-1");
        delivery.setDeliveryDate(LocalDate.of(2026, 10, 16));
        delivery.setStatus(SalesDeliveryStatus.SHIPPED);
        SalesDeliveryItem item = new SalesDeliveryItem();
        item.setFinishedGoodsBatchId(source.getId());
        item.setProductTypeId("SKU-A");
        item.setUnit("kg");
        item.setDeliveredQuantity(new BigDecimal("10"));
        item.setUnitPrice(new BigDecimal("12.50"));
        delivery.setItems(List.of(item));

        lenient().when(productionBatchRepository.findByIdAndFactoryId(BATCH_ID, FACTORY))
                .thenReturn(Optional.of(batch));
        lenient().when(productionBatchRepository.findByIdAndFactoryIdForUpdate(BATCH_ID, FACTORY))
                .thenReturn(Optional.of(batch));
        lenient().when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY, "PB-41"))
                .thenReturn(Optional.of(source));
        lenient().when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumberForUpdate(FACTORY, "PB-41"))
                .thenReturn(Optional.of(source));
        lenient().when(finishedGoodsBatchRepository.findByFactoryIdAndIdIn(FACTORY, List.of(source.getId())))
                .thenReturn(List.of(source));
        lenient().when(salesDeliveryRecordRepository.findByFactoryIdAndDeliveryNumber(FACTORY, "SO-DEL-1"))
                .thenReturn(Optional.of(delivery));
        lenient().when(allocationRepository.findByFactoryIdAndFinishedGoodsBatchId(FACTORY, source.getId()))
                .thenReturn(List.of());
        lenient().when(traceabilityService.getFullTrace(FACTORY, "PB-41"))
                .thenReturn(TraceabilityDTO.FullTraceResponse.builder()
                        .shipments(List.of(TraceabilityDTO.ShipmentInfo.builder()
                                .shipmentNumber("SO-DEL-1").shipmentDate(delivery.getDeliveryDate())
                                .customerName("Customer 1").status("SHIPPED")
                                .quantity(10d).unit("kg").build())).build());
        lenient().when(returnOrderRepository.findByFactoryIdAndReturnTypeAndSourceOrderIdOrderByCreatedAtDesc(
                eq(FACTORY), eq(ReturnType.SALES_RETURN), eq("sales-order-1")))
                .thenReturn(List.of());
        lenient().when(recallActionRepository.findByRecallEventIdOrderByCreatedAtAsc(anyLong()))
                .thenReturn(List.of());
        lenient().when(linkArrayService.getInboundLinks(anyString(), anyString(), anyString()))
                .thenReturn(List.of());
        lenient().when(linkArrayService.getOutboundLinks(anyString(), anyString(), anyString()))
                .thenReturn(List.of());
    }

    @Test
    void previewUsesOnlyShippedSameBatchSkuAndNativeUnitEvidence() {
        SalesDeliveryItem item = delivery.getItems().get(0);
        item.setDeliveryRecord(delivery);
        when(salesDeliveryItemRepository.findLegacyShippedLinesForRecall(eq(FACTORY), argThat(ids -> ids != null && ids.contains(source.getId())), any()))
                .thenReturn(List.of(item));

        FactoryRecallDTO.RecallView view = service.preview(FACTORY, BATCH_ID);

        assertEquals("kg", view.getUnit());
        assertEquals(0, view.getShipments().get(0).getQuantity().compareTo(new BigDecimal("10")));
        assertEquals("delivery-1", view.getShipments().get(0).getShipmentId());
        assertEquals("kg", view.getShipments().get(0).getUnit());
        assertEquals(FactoryRecallDTO.MatchStatus.MATCHED, view.getTrace().status());
        assertEquals(FactoryRecallDTO.MatchBasis.BATCH_NUMBER, view.getTrace().finishedBatches().get(0).basis());
        assertNull(view.getOperationBlockedReason());
        verify(salesDeliveryRecordRepository).findByFactoryIdAndDeliveryNumber(FACTORY, "SO-DEL-1");
    }

    @Test
    void previewKeepsSecondSplitFinishedGoodsBatchAllocation() {
        delivery.setItems(List.of());
        SalesDeliveryItemBatchAllocation allocation = new SalesDeliveryItemBatchAllocation();
        allocation.setId("alloc-2");
        allocation.setFactoryId(FACTORY);
        allocation.setDeliveryItemId("101");
        allocation.setFinishedGoodsBatchId(source.getId());
        allocation.setBatchNumber(source.getBatchNumber());
        allocation.setAllocatedQty(new BigDecimal("4"));
        allocation.setUnit("kg");
        SalesDeliveryItem allocatedItem = new SalesDeliveryItem();
        allocatedItem.setId(101L);
        allocatedItem.setDeliveryRecordId(delivery.getId());
        allocatedItem.setProductTypeId("SKU-A");
        allocatedItem.setUnit("kg");
        allocatedItem.setUnitPrice(new BigDecimal("12.50"));
        when(allocationRepository.findByFactoryIdAndFinishedGoodsBatchId(FACTORY, source.getId()))
                .thenReturn(List.of(allocation));
        when(salesDeliveryItemRepository.findById(101L)).thenReturn(Optional.of(allocatedItem));

        FactoryRecallDTO.RecallView view = service.preview(FACTORY, BATCH_ID);

        assertEquals(new BigDecimal("4"), view.getShipments().get(0).getQuantity());
    }

    @Test
    void unmatchedPreviewReportsUnknownInventoryInsteadOfZeroAndBlocksCreate() {
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY, "PB-41"))
                .thenReturn(Optional.empty());

        FactoryRecallDTO.RecallView view = service.preview(FACTORY, BATCH_ID);

        assertEquals(FactoryRecallDTO.MatchStatus.UNMATCHED, view.getTrace().status());
        assertNull(view.getTrace().remainingInventory());
        assertTrue(view.getTrace().finishedBatches().isEmpty());
        assertTrue(view.getTrace().reason().contains("没查到"));
        assertNotNull(view.getOperationBlockedReason());
        assertEquals(BigDecimal.ZERO, view.getRemainingInventory(), "legacy workflow quantity stays compatible");
        BusinessException blocked = assertThrows(BusinessException.class,
                () -> service.create(FACTORY, BATCH_ID, "已查到但无法隔离", 9L));
        assertEquals(409, blocked.getCode());
        verify(recallEventRepository, never()).saveAndFlush(any());
    }

    @Test
    void getAndListDistinguishUnmatchedGoodsFromAnEmptyStockAndKeepTenantScope() {
        RecallEvent event = RecallEvent.builder().id(101L).factoryId(FACTORY)
                .eventCode("RECALL-101").status("FROZEN").build();
        BusinessLink link = new BusinessLink();
        link.setOwnerType("RECALL_EVENT");
        link.setOwnerId("101");
        link.setTargetType("PRODUCTION_BATCH");
        link.setTargetId(BATCH_ID.toString());
        when(recallEventRepository.findById(101L)).thenReturn(Optional.of(event));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "101")).thenReturn(List.of(link));
        when(linkArrayService.getInboundLinks(FACTORY, "PRODUCTION_BATCH", "41")).thenReturn(List.of(link));
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY, "PB-41"))
                .thenReturn(Optional.empty());

        FactoryRecallDTO.RecallView detail = service.get(FACTORY, 101L);
        FactoryRecallDTO.RecallSummary row = service.list(FACTORY, BATCH_ID).get(0);

        assertEquals(FactoryRecallDTO.MatchStatus.UNMATCHED, detail.getTrace().status());
        assertEquals(detail.getTrace(), row.getTrace());
        assertNull(detail.getTrace().remainingInventory());
        assertFalse(detail.getCanClose());
        assertNotNull(detail.getOperationBlockedReason());
        assertThrows(BusinessException.class, () -> service.get("OTHER-FACTORY", 101L));
    }

    @Test
    void uniquePlanFindsFgNumberAndShowsRealZeroOnlyForConfirmedInventory() {
        source.setBatchNumber("FG-PLAN-A");
        source.setProductionPlanId("plan-a");
        source.setShippedQuantity(source.getProducedQuantity());
        batch.setProductionPlanId("plan-a");
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY, "PB-41"))
                .thenReturn(Optional.empty());
        when(finishedGoodsBatchRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(FACTORY, "plan-a"))
                .thenReturn(List.of(source));
        when(productionBatchRepository.findRecallProducerIdentities(eq(FACTORY), eq("plan-a"), any()))
                .thenReturn(List.of(new Producer(BATCH_ID, "PB-41", "plan-a", true)));

        FactoryRecallDTO.RecallView view = service.preview(FACTORY, BATCH_ID);

        assertEquals(FactoryRecallDTO.MatchStatus.MATCHED, view.getTrace().status());
        assertEquals(FactoryRecallDTO.MatchBasis.UNIQUE_PLAN, view.getTrace().finishedBatches().get(0).basis());
        assertEquals(BigDecimal.ZERO, view.getTrace().remainingInventory());
        assertNotNull(view.getOperationBlockedReason());
        assertEquals(409, assertThrows(BusinessException.class,
                () -> service.create(FACTORY, BATCH_ID, "test", 9L)).getCode());
    }

    @Test
    void tracePreviewKeepsAllConfirmedGoodsAndKeepsSharedPlanCandidatesUnquantified() {
        batch.setProductionPlanId("plan-a");
        source.setProductionPlanId("plan-a");
        FinishedGoodsBatch demo = finished("demo", "DEMO-41", "箱");
        FinishedGoodsBatch candidate = finished("unknown", "FG-PLAN-A", "盒");
        FinishedGoodsBatch extra = finished("extra", "FG-PROVEN-41", "盒");
        when(finishedGoodsBatchRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(FACTORY, "plan-a"))
                .thenReturn(List.of(source, demo, candidate, extra));
        when(productionBatchRepository.findRecallProducerIdentities(eq(FACTORY), eq("plan-a"), any()))
                .thenReturn(List.of(new Producer(BATCH_ID, "PB-41", "plan-a", true),
                        new Producer(42L, "PB-42", "plan-a", true)));
        BatchLineageEdge demoEdge = productionEdge(demo, BATCH_ID);
        BatchLineageEdge extraEdge = productionEdge(extra, BATCH_ID);
        when(lineage.findByFactoryIdAndSourceIdAndSourceType(FACTORY, "41", "PRODUCTION_BATCH"))
                .thenReturn(List.of(demoEdge, extraEdge));
        when(finishedGoodsBatchRepository.findByFactoryIdAndIdIn(eq(FACTORY), any()))
                .thenReturn(List.of(demo, extra));
        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any())).thenReturn(List.of(demoEdge, extraEdge));

        FactoryRecallDTO.RecallView view = service.preview(FACTORY, BATCH_ID);

        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, view.getTrace().status());
        assertNull(view.getTrace().remainingInventory());
        assertEquals(List.of("DEMO-41", "FG-PLAN-A", "FG-PROVEN-41", "PB-41"),
                view.getTrace().finishedBatches().stream().map(FactoryRecallDTO.FinishedBatchTrace::batchNumber).toList());
        assertEquals(FactoryRecallDTO.MatchBasis.LINEAGE, view.getTrace().finishedBatches().get(0).basis());
        assertEquals(FactoryRecallDTO.MatchBasis.CANDIDATE, view.getTrace().finishedBatches().get(1).basis());
        assertNull(view.getTrace().finishedBatches().get(1).remainingInventory());
        assertNull(view.getOperationBlockedReason());
        assertNotNull(view.getTraceWarning());
    }

    @Test
    void mismatchedShipmentUnitRemainsVisibleButBlocksWorkflow() {
        SalesDeliveryItem item = delivery.getItems().get(0);
        item.setUnit("箱");
        item.setDeliveryRecord(delivery);
        when(salesDeliveryItemRepository.findLegacyShippedLinesForRecall(eq(FACTORY), argThat(ids -> ids != null && ids.contains(source.getId())), any()))
                .thenReturn(List.of(item));

        FactoryRecallDTO.RecallView view = service.preview(FACTORY, BATCH_ID);

        assertTrue(view.getShipments().isEmpty(), "the original write scope still requires equal native units");
        FactoryRecallDTO.TraceShipment shipment = view.getTrace().finishedBatches().get(0).shipments().get(0);
        assertEquals("箱", shipment.unit());
        assertEquals(new BigDecimal("10"), shipment.quantity());
        assertNotNull(view.getOperationBlockedReason());
        assertEquals(409, assertThrows(BusinessException.class,
                () -> service.create(FACTORY, BATCH_ID, "test", 9L)).getCode());
    }

    private record Producer(Long getId, String getBatchNumber, String getPlanId, boolean getEligible)
            implements ProductionBatchRepository.RecallProducer { }

    @Test
    void matchingSiblingNumberDoesNotBlockCreateOrBecomeAnotherOutput() {
        batch.setProductionPlanId("plan-a");
        source.setProductionPlanId("plan-a");
        FinishedGoodsBatch sibling = finished("fg-42", "PB-42", "kg");
        FinishedGoodsBatch candidate = finished("fg-undecided", "FG-PLAN-A", "kg");
        planGoods(List.of(source, sibling, candidate), new Producer(42L, "PB-42", "plan-a", true));

        var preview = service.preview(FACTORY, BATCH_ID);

        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, preview.getTrace().status());
        assertEquals(List.of("FG-PLAN-A", "PB-41"),
                preview.getTrace().finishedBatches().stream().map(FactoryRecallDTO.FinishedBatchTrace::batchNumber).toList());
        assertNotNull(preview.getTraceWarning());
        assertCreateAllowed(preview);
    }

    @Test
    void kilogramAndBoxShipmentsWarnWithoutBlockingCreate() {
        SalesDeliveryItem kilogram = delivery.getItems().get(0);
        kilogram.setDeliveryRecord(delivery);
        SalesDeliveryItem box = observedItem("DLV-BOX", "箱", "2", SalesDeliveryStatus.SHIPPED);
        when(salesDeliveryItemRepository.findLegacyShippedLinesForRecall(eq(FACTORY), argThat(ids -> ids != null && ids.contains(source.getId())), any()))
                .thenReturn(List.of(kilogram, box));
        when(traceabilityService.getFullTrace(FACTORY, "PB-41"))
                .thenReturn(TraceabilityDTO.FullTraceResponse.builder().shipments(List.of(
                        TraceabilityDTO.ShipmentInfo.builder().shipmentNumber("SO-DEL-1").quantity(10d).unit("kg").build(),
                        TraceabilityDTO.ShipmentInfo.builder().shipmentNumber("DLV-BOX").quantity(2d).unit("箱").build())).build());
        when(salesDeliveryRecordRepository.findByFactoryIdAndDeliveryNumber(FACTORY, "DLV-BOX"))
                .thenReturn(Optional.of(box.getDeliveryRecord()));

        var preview = service.preview(FACTORY, BATCH_ID);
        assertEquals(1, preview.getShipments().size());
        var lot = preview.getTrace().finishedBatches().get(0);
        assertEquals(2, lot.shipments().size());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.INCOMPLETE, lot.shipmentCoverage());
        assertNotNull(preview.getTraceWarning());
        assertCreateAllowed(preview);
    }

    @Test
    void reversedAndNeverProducedLotsAreExcludedWithoutBlockingCreate() {
        batch.setProductionPlanId("plan-a");
        source.setProductionPlanId("plan-a");
        FinishedGoodsBatch reversed = finished("reversed", "FG-REVERSED", "kg");
        reversed.setStatus(FinishedGoodsBatch.Status.REVERSED);
        FinishedGoodsBatch reversedZero = finished("reversed-0", "FG-REVERSED-0", "kg");
        reversedZero.setStatus(FinishedGoodsBatch.Status.REVERSED);
        reversedZero.setProducedQuantity(BigDecimal.ZERO);
        FinishedGoodsBatch empty = finished("empty", "FG-EMPTY", "kg");
        empty.setProducedQuantity(BigDecimal.ZERO);
        planGoods(List.of(source, reversed, reversedZero, empty));

        var preview = service.preview(FACTORY, BATCH_ID);
        assertEquals(List.of("PB-41"), preview.getTrace().finishedBatches().stream()
                .map(FactoryRecallDTO.FinishedBatchTrace::batchNumber).toList());
        assertCreateAllowed(preview);
    }

    @Test
    void realPriceAmbiguityBlocksBothPreviewAndCreate() {
        delivery.getItems().get(0).setUnitPrice(null);
        var preview = service.preview(FACTORY, BATCH_ID);
        assertNotNull(preview.getOperationBlockedReason());
        var result = assertThrows(BusinessException.class, () -> service.create(FACTORY, BATCH_ID, "test", 9L));
        assertEquals(409, result.getCode());
        assertEquals("RECALL_SHIPMENT_PRICE_AMBIGUOUS", result.getErrorCode());
    }

    @Test
    void ambiguousHistoricalReturnBlocksPreviewExactlyAsItBlocksCreateResponse() {
        var another = observedItem("DLV-SECOND", "kg", "2", SalesDeliveryStatus.SHIPPED);
        another.getDeliveryRecord().setSalesOrderId(delivery.getSalesOrderId());
        when(salesDeliveryRecordRepository.findByFactoryIdAndDeliveryNumber(FACTORY, "DLV-SECOND"))
                .thenReturn(Optional.of(another.getDeliveryRecord()));
        when(traceabilityService.getFullTrace(FACTORY, "PB-41"))
                .thenReturn(TraceabilityDTO.FullTraceResponse.builder().shipments(List.of(
                        TraceabilityDTO.ShipmentInfo.builder().shipmentNumber("SO-DEL-1").quantity(10d).unit("kg").build(),
                        TraceabilityDTO.ShipmentInfo.builder().shipmentNumber("DLV-SECOND").quantity(2d).unit("kg").build())).build());
        when(returnOrderRepository.findByFactoryIdAndReturnTypeAndSourceOrderIdOrderByCreatedAtDesc(
                FACTORY, ReturnType.SALES_RETURN, delivery.getSalesOrderId()))
                .thenReturn(List.of(returnOrder("rtn-no-marker", ReturnOrderStatus.COMPLETED, BigDecimal.ONE)));
        when(recallEventRepository.saveAndFlush(any(RecallEvent.class))).thenAnswer(invocation -> {
            RecallEvent saved = invocation.getArgument(0);
            saved.setId(901L);
            return saved;
        });

        var preview = service.preview(FACTORY, BATCH_ID);
        var result = assertThrows(BusinessException.class, () -> service.create(FACTORY, BATCH_ID, "test", 9L));
        assertEquals(409, result.getCode());
        assertEquals("RECALL_RETURN_SHIPMENT_AMBIGUOUS", result.getErrorCode());
        assertEquals(result.getMessage(), preview.getOperationBlockedReason());
    }

    @Test
    void retryOfActiveEventWithNoShipmentsIsStillAllowed() {
        RecallEvent event = RecallEvent.builder().id(201L).factoryId(FACTORY).status("FROZEN").build();
        BusinessLink link = new BusinessLink();
        link.setOwnerType("RECALL_EVENT");
        link.setOwnerId("201");
        when(linkArrayService.getInboundLinks(FACTORY, "PRODUCTION_BATCH", "41")).thenReturn(List.of(link));
        when(recallEventRepository.findById(201L)).thenReturn(Optional.of(event));
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY, "PB-41")).thenReturn(Optional.empty());

        assertNull(service.preview(FACTORY, BATCH_ID).getOperationBlockedReason());
        assertEquals(201L, service.create(FACTORY, BATCH_ID, "test", 9L).getId());
        verify(recallEventRepository, never()).saveAndFlush(any());
    }

    @Test
    void sharedLineageShowsWholeLotEvidenceWithoutAttributingItToOneProducer() {
        var ourEdge = productionEdge(source, BATCH_ID);
        var otherEdge = productionEdge(source, 42L);
        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any())).thenReturn(List.of(ourEdge, otherEdge));
        SalesDeliveryItem item = delivery.getItems().get(0);
        item.setDeliveryRecord(delivery);
        source.setShippedQuantity(BigDecimal.ONE);
        when(salesDeliveryItemRepository.findLegacyShippedLinesForRecall(eq(FACTORY), argThat(ids -> ids != null && ids.contains(source.getId())), any()))
                .thenReturn(List.of(item));

        var trace = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, trace.status());
        assertNull(trace.remainingInventory());
        var lot = trace.finishedBatches().get(0);
        assertEquals(FactoryRecallDTO.MatchBasis.SHARED_LINEAGE, lot.basis());
        assertEquals(new BigDecimal("9"), lot.remainingInventory());
        assertEquals(1, lot.shipments().size());
        assertTrue(lot.reason().contains("整批"));
    }

    @Test
    void sameNumberDoesNotOverrideLineageOfAnotherProducer() {
        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any()))
                .thenReturn(List.of(productionEdge(source, 42L)));
        var trace = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.AMBIGUOUS, trace.status());
        assertEquals(FactoryRecallDTO.MatchBasis.CANDIDATE, trace.finishedBatches().get(0).basis());
        assertNull(trace.finishedBatches().get(0).remainingInventory());
        var refused = assertThrows(BusinessException.class, () -> service.create(FACTORY, BATCH_ID, "归属待核对", 9L));
        assertEquals("RECALL_SHIPMENT_EVIDENCE_REQUIRED", refused.getErrorCode());
        assertEquals(FinishedGoodsBatch.Status.AVAILABLE, source.getStatus());
        verify(recallEventRepository, never()).saveAndFlush(any());
    }

    @Test
    void explicitLineageWithConflictingPlanDoesNotCertifyInventoryForThisBatch() {
        batch.setProductionPlanId("plan-a");
        source.setProductionPlanId("plan-x");
        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any()))
                .thenReturn(List.of(productionEdge(source, BATCH_ID)));
        var view = service.preview(FACTORY, BATCH_ID);
        assertEquals(FactoryRecallDTO.MatchBasis.SHARED_LINEAGE, view.getTrace().finishedBatches().get(0).basis());
        assertNull(view.getTrace().remainingInventory());
        assertNotNull(view.getOperationBlockedReason());
        assertEquals(409, assertThrows(BusinessException.class,
                () -> service.create(FACTORY, BATCH_ID, "test", 9L)).getCode());
    }

    @Test
    void planAndNumberFallbackExcludeWrongSkuAndReturnChildren() {
        batch.setProductionPlanId("plan-a");
        source.setProductionPlanId("plan-a");
        source.setProductTypeId("OTHER-SKU");
        FinishedGoodsBatch returned = finished("returned", "RTN-41", "kg");
        returned.setReturnOrderItemId(1L);
        FinishedGoodsBatch valid = finished("valid", "FG-VALID", "kg");
        planGoods(List.of(source, returned, valid));

        var trace = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(List.of("FG-VALID"), trace.finishedBatches().stream()
                .map(FactoryRecallDTO.FinishedBatchTrace::batchNumber).toList());
        assertEquals(FactoryRecallDTO.MatchBasis.UNIQUE_PLAN, trace.finishedBatches().get(0).basis());
    }

    @Test
    void outsourcedInboundAndHistoricalProducersPreventUniquePlanGuessing() {
        batch.setProductionPlanId("plan-a");
        source.setProductionPlanId("plan-a");
        FinishedGoodsBatch outsourced = finished("outsourced", "FG-OUTSOURCE", "kg");
        FinishedGoodsBatch historical = finished("historical", "FG-HISTORICAL", "kg");
        planGoods(List.of(source, outsourced, historical), new Producer(43L, "PB-WIP", "plan-a", false));
        var edge = productionEdge(outsourced, 44L);
        edge.setEdgeType("OUTSOURCE_PROCESS");
        edge.setSourceType("MATERIAL_BATCH");
        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any())).thenReturn(List.of(edge));

        var trace = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, trace.status());
        assertEquals(List.of(FactoryRecallDTO.MatchBasis.CANDIDATE, FactoryRecallDTO.MatchBasis.CANDIDATE,
                        FactoryRecallDTO.MatchBasis.BATCH_NUMBER),
                trace.finishedBatches().stream().map(FactoryRecallDTO.FinishedBatchTrace::basis).toList());
        assertTrue(trace.finishedBatches().get(1).reason().contains("其他来源"));
    }

    @Test
    void missingEdgeInPartiallyLinkedPlanIsNotTreatedAsProvenOutput() {
        batch.setProductionPlanId("plan-a");
        source.setProductionPlanId("plan-a");
        var unlinked = finished("unlinked", "FG-UNLINKED", "kg");
        planGoods(List.of(source, unlinked));
        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any())).thenReturn(List.of(productionEdge(source, BATCH_ID)));

        var trace = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, trace.status());
        assertEquals(FactoryRecallDTO.MatchBasis.CANDIDATE, trace.finishedBatches().get(0).basis());
    }

    @Test
    void mixedInventoryUnitsHaveNoTotalButEquivalentStorageUnitsDo() {
        FinishedGoodsBatch extra = finished("lot-b", "FG-EXTRA", "盒");
        var edge = productionEdge(extra, BATCH_ID);
        when(lineage.findByFactoryIdAndSourceIdAndSourceType(FACTORY, "41", "PRODUCTION_BATCH"))
                .thenReturn(List.of(edge));
        when(finishedGoodsBatchRepository.findByFactoryIdAndIdIn(FACTORY, java.util.Set.of("lot-b")))
                .thenReturn(List.of(extra));
        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any())).thenReturn(List.of(edge));

        var mixed = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.MATCHED, mixed.status());
        assertNull(mixed.remainingInventory());
        extra.setUnit("千克");
        var equivalent = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(new BigDecimal("19"), equivalent.remainingInventory());
        assertEquals("kg", equivalent.unit());
    }

    @Test
    void shippedCoverageExcludesDraftIncludesReturnedAndReportsQuantityMismatch() {
        source.setShippedQuantity(new BigDecimal("6"));
        var shipped = observedItem("DLV-SHIPPED", "kg", "2", SalesDeliveryStatus.SHIPPED);
        var returned = observedItem("DLV-RETURNED", "kg", "1", SalesDeliveryStatus.RETURNED);
        var draft = observedItem("DLV-DRAFT", "kg", "3", SalesDeliveryStatus.DRAFT);
        var foreign = observedItem("DLV-FOREIGN", "kg", "5", SalesDeliveryStatus.SHIPPED);
        foreign.getDeliveryRecord().setFactoryId("OTHER");
        when(salesDeliveryItemRepository.findLegacyShippedLinesForRecall(eq(FACTORY), argThat(ids -> ids != null && ids.contains(source.getId())), any()))
                .thenReturn(List.of(shipped, returned, draft));

        var lot = service.preview(FACTORY, BATCH_ID).getTrace().finishedBatches().get(0);
        assertEquals(List.of("DLV-RETURNED", "DLV-SHIPPED"), lot.shipments().stream()
                .map(FactoryRecallDTO.TraceShipment::shipmentNumber).toList());
        assertEquals("RETURNED", lot.shipments().get(0).status());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.INCOMPLETE, lot.shipmentCoverage());
        assertTrue(lot.shipmentReason().contains("不一致"));
        assertEquals("shipment.recordsIncomplete", lot.shipmentReasonCode());
        try (var ignored = RequestLocaleContext.bind("en-US")) {
            var localized = service.preview(FACTORY, BATCH_ID);
            assertTrue(localized.getTrace().finishedBatches().get(0).shipmentReason()
                    .contains("Shipment records are missing"));
            assertFalse(localized.getTraceWarning().matches(".*\\p{IsHan}.*"));
        }
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            var localized = service.preview(FACTORY, BATCH_ID);
            assertTrue(localized.getTrace().finishedBatches().get(0).shipmentReason()
                    .contains("Mancano dati sulle spedizioni"));
            assertFalse(localized.getTraceWarning().matches(".*\\p{IsHan}.*"));
        }
        source.setShippedQuantity(new BigDecimal("3"));
        assertEquals(FactoryRecallDTO.ShipmentCoverage.COMPLETE,
                service.preview(FACTORY, BATCH_ID).getTrace().finishedBatches().get(0).shipmentCoverage());
        when(salesDeliveryItemRepository.findLegacyShippedLinesForRecall(eq(FACTORY), argThat(ids -> ids != null && ids.contains(source.getId())), any()))
                .thenReturn(List.of(shipped, returned, foreign));
        assertEquals(2, service.preview(FACTORY, BATCH_ID).getTrace().finishedBatches().get(0).shipments().size());
    }

    @Test
    void missingMalformedAndWrongSkuShipmentEvidenceCannotBeReportedAsComplete() {
        source.setShippedQuantity(new BigDecimal("6"));
        var none = service.preview(FACTORY, BATCH_ID).getTrace().finishedBatches().get(0);
        assertTrue(none.shipments().isEmpty());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.INCOMPLETE, none.shipmentCoverage());

        var malformed = new SalesDeliveryItemBatchAllocation();
        malformed.setFactoryId(FACTORY);
        malformed.setFinishedGoodsBatchId(source.getId());
        malformed.setDeliveryItemId("unparseable");
        when(allocationRepository.findByFactoryIdAndFinishedGoodsBatchIdIn(eq(FACTORY), any()))
                .thenReturn(List.of(malformed));
        var wrongSku = observedItem("WRONG-SKU", "kg", "2", SalesDeliveryStatus.SHIPPED);
        wrongSku.setProductTypeId("OTHER-SKU");
        var noNumber = observedItem("", "kg", "4", SalesDeliveryStatus.SHIPPED);
        when(salesDeliveryItemRepository.findLegacyShippedLinesForRecall(eq(FACTORY), argThat(ids -> ids != null && ids.contains(source.getId())), any()))
                .thenReturn(List.of(wrongSku, noNumber));
        var lot = service.preview(FACTORY, BATCH_ID).getTrace().finishedBatches().get(0);
        assertTrue(lot.shipments().isEmpty());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.INCOMPLETE, lot.shipmentCoverage());
    }

    @Test
    void tenantScopedLookupAndDefensiveLotAndEdgeFiltersEachHold() {
        batch.setProductionPlanId("plan-a");
        source.setProductionPlanId("plan-a");
        var foreign = finished("foreign", "FG-FOREIGN", "kg");
        foreign.setFactoryId("OTHER");
        var local = finished("local", "FG-LOCAL", "kg");
        var localEdge = productionEdge(local, BATCH_ID);
        var foreignEdge = productionEdge(local, 42L);
        foreignEdge.setFactoryId("OTHER");
        when(lineage.findByFactoryIdAndSourceIdAndSourceType(FACTORY, "41", "PRODUCTION_BATCH"))
                .thenReturn(List.of(localEdge));
        when(finishedGoodsBatchRepository.findByFactoryIdAndIdIn(FACTORY, java.util.Set.of("local")))
                .thenReturn(List.of(local, foreign));
        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any())).thenReturn(List.of(localEdge, foreignEdge));
        planGoods(List.of(source));

        var trace = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(List.of("FG-LOCAL", "PB-41"), trace.finishedBatches().stream()
                .map(FactoryRecallDTO.FinishedBatchTrace::batchNumber).toList());
        assertEquals(FactoryRecallDTO.MatchStatus.MATCHED, trace.status());
        verify(finishedGoodsBatchRepository).findByFactoryIdAndIdIn(FACTORY, java.util.Set.of("local"));
    }

    @Test
    void intraFactoryTransferShowsDownstreamStockAndCustomersWithoutClaimingExactAttribution() {
        // Produced 10, delivered 2, and moved 8. At the next warehouse it sold 3 and moved all 5 left.
        source.setProducedQuantity(new BigDecimal("2"));
        source.setShippedQuantity(new BigDecimal("2"));
        source.setWarehouseId("WH-A");
        var child = finished("transfer-child", "TRF-FG-1", "kg");
        child.setWarehouseId("WH-B");
        child.setProducedQuantity(new BigDecimal("3"));
        child.setShippedQuantity(new BigDecimal("3"));
        var grandchild = finished("transfer-grandchild", "TRF-FG-2", "kg");
        grandchild.setWarehouseId("WH-C");
        grandchild.setProducedQuantity(new BigDecimal("5"));
        var moved = transfer("MOVE-8", source.getId(), child.getId(), TransferStatus.CONFIRMED);
        var crossFactory = transfer("CROSS", source.getId(), "foreign", TransferStatus.CONFIRMED);
        crossFactory.getTransfer().setTargetFactoryId("OTHER");
        when(transfers.findIntraFactoryFinishedGoodsConsumers(eq(Set.of(source.getId())), eq(FACTORY), any()))
                .thenReturn(List.of(moved, crossFactory));
        when(transfers.findIntraFactoryFinishedGoodsConsumers(eq(Set.of(child.getId())), eq(FACTORY), any()))
                .thenReturn(List.of(transfer("MOVE-5", child.getId(), grandchild.getId(), TransferStatus.CONFIRMED)));
        when(finishedGoodsBatchRepository.findByFactoryIdAndIdIn(FACTORY, Set.of(child.getId()))).thenReturn(List.of(child));
        when(finishedGoodsBatchRepository.findByFactoryIdAndIdIn(FACTORY, Set.of(grandchild.getId()))).thenReturn(List.of(grandchild));
        var rootSale = observedItem("ROOT-CUSTOMER", "kg", "2", SalesDeliveryStatus.SHIPPED);
        var childSale = observedItem("CHILD-CUSTOMER", "kg", "3", SalesDeliveryStatus.SHIPPED);
        childSale.setFinishedGoodsBatchId(child.getId());
        var lastSale = observedItem("LAST-CUSTOMER", "kg", "1", SalesDeliveryStatus.RETURNED);
        lastSale.setFinishedGoodsBatchId(grandchild.getId());
        when(salesDeliveryItemRepository.findLegacyShippedLinesForRecall(eq(FACTORY),
                eq(Set.of(source.getId(), child.getId(), grandchild.getId())), any()))
                .thenReturn(List.of(rootSale, childSale, lastSale));

        var preview = service.preview(FACTORY, BATCH_ID);
        var trace = preview.getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, trace.status());
        assertNull(trace.remainingInventory());
        assertEquals(2, trace.transfer().linkedDocuments());
        assertEquals("发现 2 单已记录的同厂成品调拨、0 单可能关联的调拨，召回追溯范围不全", preview.getTraceWarning());
        assertEquals(List.of("PB-41", "TRF-FG-1", "TRF-FG-2"),
                trace.finishedBatches().stream().map(FactoryRecallDTO.FinishedBatchTrace::batchNumber).toList());
        var root = trace.finishedBatches().get(0);
        assertEquals(BigDecimal.ZERO, root.remainingInventory());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.INCOMPLETE, root.shipmentCoverage());
        assertEquals("ROOT-CUSTOMER", root.shipments().get(0).shipmentNumber());
        var downstream = trace.finishedBatches().get(1);
        assertEquals(FactoryRecallDTO.MatchBasis.TRANSFER_CHILD, downstream.basis());
        assertEquals("MOVE-8", downstream.transferNumber());
        assertEquals("CHILD-CUSTOMER", downstream.shipments().get(0).shipmentNumber());
        var last = trace.finishedBatches().get(2);
        assertEquals(new BigDecimal("4"), last.remainingInventory());
        assertEquals("LAST-CUSTOMER", last.shipments().get(0).shipmentNumber());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.COMPLETE, last.shipmentCoverage());
        verify(salesDeliveryItemRepository, times(1)).findLegacyShippedLinesForRecall(anyString(), any(), any());
        verify(allocationRepository, times(1)).findByFactoryIdAndFinishedGoodsBatchIdIn(anyString(), any());
    }

    @Test
    void incompleteTransferGivesMatchedTraceAnExplanation() {
        source.setWarehouseId("WH-A");
        var before = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.MATCHED, before.status());
        assertNull(before.reason());
        when(transfers.findPossibleIntraFactoryFinishedGoodsConsumers(eq(FACTORY), eq(Set.of("SKU-A")), any()))
                .thenReturn(List.of(new PossibleTransfer("other-lot", "other-target", "POSSIBLE", "SKU-A", "WH-A")));

        var after = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, after.status());
        assertEquals(1, after.transfer().possibleDocuments());
        assertEquals("调拨信息不完整，召回追溯范围待核对", after.reason());
    }

    @Test
    void entireLotAndUnrecordedMultiSourceAreDistinguishedFromCancelledTransfers() {
        source.setProducedQuantity(BigDecimal.ZERO);
        source.setWarehouseId("WH-A");
        when(transfers.findIntraFactoryFinishedGoodsConsumers(eq(Set.of(source.getId())), eq(FACTORY), any()))
                .thenReturn(List.of(
                        transfer("SHIPPED", source.getId(), null, TransferStatus.SHIPPED),
                        transfer("RECEIVED", source.getId(), null, TransferStatus.RECEIVED),
                        transfer("CONFIRMED", source.getId(), "unknown-target", TransferStatus.CONFIRMED),
                        transfer("CANCELLED", source.getId(), null, TransferStatus.CANCELLED),
                        transfer("REJECTED", source.getId(), null, TransferStatus.REJECTED)));
        when(transfers.findPossibleIntraFactoryFinishedGoodsConsumers(eq(FACTORY), eq(Set.of("SKU-A")), any()))
                .thenReturn(List.of(new PossibleTransfer("first-lot", "target-lot", "MULTI-SOURCE", "SKU-A", "WH-A"),
                        new PossibleTransfer("different-warehouse", "target-elsewhere", "UNRELATED", "SKU-A", "WH-Z")));

        var preview = service.preview(FACTORY, BATCH_ID);
        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, preview.getTrace().status());
        assertEquals(new FactoryRecallDTO.TransferTrace(3, 1, 1, 1, 1, 1, 1, 0, false), preview.getTrace().transfer());
        assertEquals(List.of(source.getId()), preview.getTrace().finishedBatches().stream()
                .map(FactoryRecallDTO.FinishedBatchTrace::id).toList());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.INCOMPLETE, preview.getTrace().finishedBatches().get(0).shipmentCoverage());

        source.setProducedQuantity(BigDecimal.TEN);
        when(transfers.findPossibleIntraFactoryFinishedGoodsConsumers(eq(FACTORY), any(), any())).thenReturn(List.of());
        when(transfers.findIntraFactoryFinishedGoodsConsumers(eq(Set.of(source.getId())), eq(FACTORY), any()))
                .thenReturn(List.of(transfer("CANCELLED", source.getId(), null, TransferStatus.CANCELLED),
                        transfer("REJECTED", source.getId(), null, TransferStatus.REJECTED)));
        var cancelled = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.MATCHED, cancelled.status());
        assertEquals(new FactoryRecallDTO.TransferTrace(0, 0, 0, 0, 0, 1, 1, 0, false), cancelled.transfer());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.COMPLETE, cancelled.finishedBatches().get(0).shipmentCoverage());
    }

    @Test
    void reversedTransferKeepsLiveSiblingAndHistoricalChildEvidence() {
        batch.setProductTypeId("SKU-B");
        source.setProductTypeId("SKU-B");
        source.setProducedQuantity(new BigDecimal("2"));
        source.setShippedQuantity(new BigDecimal("2"));
        var child = finished("y1", "TRF-FG-Y1", "kg");
        child.setProducedQuantity(new BigDecimal("8"));
        child.setShippedQuantity(new BigDecimal("3"));
        var y = transfer("T-REVERSED", source.getId(), child.getId(), TransferStatus.REVERSED);
        var x = transfer("T-REVERSED", "x", "x1", TransferStatus.REVERSED);
        x.setTransfer(y.getTransfer());
        var document = List.of(x, y);
        lenient().when(transfers.findIntraFactoryFinishedGoodsConsumers(any(), eq(FACTORY), any()))
                .thenAnswer(call -> {
                    java.util.Collection<String> ids = call.getArgument(0);
                    java.util.Collection<TransferStatus> statuses = call.getArgument(2);
                    return document.stream().filter(line -> ids.contains(line.getSourceBatchId())
                            && statuses.contains(line.getTransfer().getStatus())).toList();
                });
        lenient().when(finishedGoodsBatchRepository.findByFactoryIdAndIdIn(FACTORY, Set.of(child.getId())))
                .thenReturn(List.of(child));
        var rootSale = observedItem("ROOT-SALE", "kg", "2", SalesDeliveryStatus.SHIPPED);
        var childSale = observedItem("Y1-SALE", "kg", "3", SalesDeliveryStatus.SHIPPED);
        childSale.setFinishedGoodsBatchId(child.getId());
        lenient().when(salesDeliveryItemRepository.findLegacyShippedLinesForRecall(eq(FACTORY), any(), any()))
                .thenAnswer(call -> {
                    java.util.Collection<String> ids = call.getArgument(1);
                    return List.of(rootSale, childSale).stream().filter(item -> ids.contains(item.getFinishedGoodsBatchId())).toList();
                });

        var preview = service.preview(FACTORY, BATCH_ID);
        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, preview.getTrace().status());
        assertNull(preview.getTrace().remainingInventory());
        assertEquals(1, preview.getTrace().transfer().reversedDocuments());
        assertTrue(preview.getTraceWarning().contains("实物去向需核实"));
        assertEquals(List.of(source.getId(), child.getId()), preview.getTrace().finishedBatches().stream()
                .map(FactoryRecallDTO.FinishedBatchTrace::id).toList());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.INCOMPLETE, preview.getTrace().finishedBatches().get(0).shipmentCoverage());
        var live = preview.getTrace().finishedBatches().get(1);
        assertEquals(FactoryRecallDTO.MatchBasis.TRANSFER_CHILD, live.basis());
        assertEquals(new BigDecimal("5"), live.remainingInventory());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.INCOMPLETE, live.shipmentCoverage());
        assertEquals("Y1-SALE", live.shipments().get(0).shipmentNumber());

        child.setProducedQuantity(BigDecimal.ZERO);
        child.setShippedQuantity(BigDecimal.ZERO);
        child.setStatus(FinishedGoodsBatch.Status.REVERSED);
        var historical = service.preview(FACTORY, BATCH_ID).getTrace().finishedBatches().get(1);
        assertEquals(FactoryRecallDTO.MatchBasis.HISTORICAL_BATCH, historical.basis());
        assertEquals("T-REVERSED", historical.transferNumber());
        assertNull(historical.remainingInventory());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.INCOMPLETE, historical.shipmentCoverage());
        assertEquals("Y1-SALE", historical.shipments().get(0).shipmentNumber());

        y.setTargetBatchId(null);
        var missing = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, missing.status());
        assertEquals(1, missing.transfer().unresolvedDocuments());
        assertEquals(1, missing.finishedBatches().size());
    }

    @Test
    void reversedTransferFindsPotentialLaterSourceWithoutShowingItsChildAsAttributed() {
        source.setWarehouseId("WH-A");
        source.setProducedQuantity(BigDecimal.ZERO);
        when(transfers.findPossibleIntraFactoryFinishedGoodsConsumers(eq(FACTORY), eq(Set.of("SKU-A")), any()))
                .thenAnswer(call -> {
                    java.util.Collection<TransferStatus> statuses = call.getArgument(2);
                    return statuses.contains(TransferStatus.REVERSED)
                            ? List.of(new PossibleTransfer("first-4", "reversed-child", "MOVE-4-PLUS-6",
                                "SKU-A", "WH-A", TransferStatus.REVERSED))
                            : List.of();
                });
        var preview = service.preview(FACTORY, BATCH_ID);
        var trace = preview.getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, trace.status());
        assertTrue(preview.getTraceWarning().contains("实物去向需核实"));
        assertEquals(1, trace.transfer().reversedDocuments());
        assertEquals(0, trace.transfer().linkedDocuments());
        assertEquals(List.of(source.getId()), trace.finishedBatches().stream().map(FactoryRecallDTO.FinishedBatchTrace::id).toList());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.INCOMPLETE, trace.finishedBatches().get(0).shipmentCoverage());
    }

    @Test
    void emptiedCandidateInAnotherWarehouseMakesCoveragePartialWithoutClaimingOwnership() {
        batch.setProductionPlanId("plan-a");
        source.setProductionPlanId("plan-a");
        source.setWarehouseId("WH-A");
        var candidate = finished("empty-candidate", "FG-EMPTY-CANDIDATE", "kg");
        candidate.setWarehouseId("WH-B");
        candidate.setProducedQuantity(BigDecimal.ZERO);
        candidate.setShippedQuantity(BigDecimal.ZERO);
        planGoods(List.of(source, candidate), new Producer(42L, "PB-42", "plan-a", true));
        when(transfers.findIntraFactoryFinishedGoodsConsumers(eq(Set.of(source.getId(), candidate.getId())), eq(FACTORY), any()))
                .thenReturn(List.of(transfer("CANDIDATE-MOVE", candidate.getId(), "unattributed-child", TransferStatus.CONFIRMED)));

        var trace = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, trace.status());
        assertEquals(1, trace.transfer().possibleDocuments());
        assertEquals(List.of(candidate.getId(), source.getId()),
                trace.finishedBatches().stream().map(FactoryRecallDTO.FinishedBatchTrace::id).toList());
        var row = trace.finishedBatches().get(0);
        assertEquals(FactoryRecallDTO.MatchBasis.CANDIDATE, row.basis());
        assertNull(row.remainingInventory());
        assertTrue(row.shipments().isEmpty());
    }

    @Test
    void repeatedTransferTargetStopsTraversal() {
        var child = finished("child", "TRF-FG-1", "kg");
        when(transfers.findIntraFactoryFinishedGoodsConsumers(eq(Set.of(source.getId())), eq(FACTORY), any()))
                .thenReturn(List.of(transfer("OUT", source.getId(), child.getId(), TransferStatus.CONFIRMED)));
        when(finishedGoodsBatchRepository.findByFactoryIdAndIdIn(FACTORY, Set.of(child.getId()))).thenReturn(List.of(child));
        when(transfers.findIntraFactoryFinishedGoodsConsumers(eq(Set.of(child.getId())), eq(FACTORY), any()))
                .thenReturn(List.of(transfer("LOOP", child.getId(), source.getId(), TransferStatus.CONFIRMED)));

        var trace = service.preview(FACTORY, BATCH_ID).getTrace();
        assertTrue(trace.transfer().traversalLimited());
        assertEquals(2, trace.finishedBatches().size());
        verify(transfers, times(2)).findIntraFactoryFinishedGoodsConsumers(anySet(), eq(FACTORY), any());
    }

    @Test
    void positiveAllocationAndMalformedAndForeignItemsChangeCoverageIndependently() {
        source.setShippedQuantity(new BigDecimal("6"));
        var shipment = observedItem("ALLOCATION", "千克", "99", SalesDeliveryStatus.SHIPPED);
        shipment.setId(61L);
        var valid = traceAllocation(FACTORY, "61", "6");
        when(salesDeliveryItemRepository.findRecallAllocationLines(FACTORY, Set.of(61L))).thenReturn(List.of(shipment));
        when(allocationRepository.findByFactoryIdAndFinishedGoodsBatchIdIn(FACTORY, Set.of(source.getId())))
                .thenReturn(List.of(valid), List.of(valid, traceAllocation(FACTORY, "bad-id", "2")),
                        List.of(valid, traceAllocation("OTHER", "61", "1")));

        var complete = service.preview(FACTORY, BATCH_ID).getTrace().finishedBatches().get(0);
        assertEquals(FactoryRecallDTO.ShipmentCoverage.COMPLETE, complete.shipmentCoverage());
        assertEquals(1, complete.shipments().size());
        assertEquals(new BigDecimal("6"), complete.shipments().get(0).quantity());
        assertEquals("kg", complete.shipments().get(0).unit());
        var malformed = service.preview(FACTORY, BATCH_ID).getTrace().finishedBatches().get(0);
        assertEquals(complete.shipments(), malformed.shipments());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.INCOMPLETE, malformed.shipmentCoverage());
        var foreign = service.preview(FACTORY, BATCH_ID).getTrace().finishedBatches().get(0);
        assertEquals(complete.shipments(), foreign.shipments());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.INCOMPLETE, foreign.shipmentCoverage());
    }

    @Test
    void masterDeliveryIsExcludedEvenWithAValidAllocationAndComparableQuantity() {
        var master = observedItem("MASTER-DLV", "kg", "4", SalesDeliveryStatus.SHIPPED);
        master.setId(61L);
        master.getDeliveryRecord().setRecordRole("MASTER");
        when(salesDeliveryItemRepository.findRecallAllocationLines(FACTORY, Set.of(61L))).thenReturn(List.of(master));
        when(allocationRepository.findByFactoryIdAndFinishedGoodsBatchIdIn(FACTORY, Set.of(source.getId())))
                .thenReturn(List.of(traceAllocation(FACTORY, "61", "4")));
        var lot = service.preview(FACTORY, BATCH_ID).getTrace().finishedBatches().get(0);
        assertEquals(List.of(), lot.shipments());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.COMPLETE, lot.shipmentCoverage());
    }

    @Test
    void exactNumberWithoutLineageRequiresAgreementWithRecordedPlan() {
        batch.setProductionPlanId("plan-a");
        source.setProductionPlanId("other-plan");
        var trace = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.UNMATCHED, trace.status());
        assertTrue(trace.finishedBatches().isEmpty());
    }

    @Test
    void missingLiveLineageTargetIsPartialButDeletedEdgeAndKnownReversalAreNot() {
        var absent = finished("other-fg", "FG-OTHER", "kg");
        var edge = productionEdge(absent, BATCH_ID);
        when(lineage.findByFactoryIdAndSourceIdAndSourceType(FACTORY, "41", "PRODUCTION_BATCH"))
                .thenReturn(List.of(edge));
        assertEquals(FactoryRecallDTO.MatchStatus.PARTIAL, service.preview(FACTORY, BATCH_ID).getTrace().status());

        absent.setStatus(FinishedGoodsBatch.Status.REVERSED);
        absent.setProducedQuantity(BigDecimal.ZERO);
        when(finishedGoodsBatchRepository.findByFactoryIdAndIdIn(FACTORY, Set.of(absent.getId())))
                .thenReturn(List.of(absent), List.of());
        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any())).thenReturn(List.of(edge));
        var reversed = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.MATCHED, reversed.status());
        assertEquals(1, reversed.finishedBatches().size());

        edge.setDeletedAt(LocalDateTime.now());
        var deleted = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.MATCHED, deleted.status());
        assertEquals(1, deleted.finishedBatches().size());
    }

    @Test
    void removedIncomingEdgeDoesNotDisqualifyExactNumber() {
        var deleted = productionEdge(source, 42L);
        deleted.setDeletedAt(LocalDateTime.now());
        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any())).thenReturn(List.of(deleted));
        assertEquals(FactoryRecallDTO.MatchBasis.BATCH_NUMBER,
                service.preview(FACTORY, BATCH_ID).getTrace().finishedBatches().get(0).basis());
    }

    @Test
    void knownReversedLineageDoesNotDisqualifyAnActiveUniquePlanOutput() {
        batch.setProductionPlanId("plan-a");
        source.setProductionPlanId("plan-a");
        source.setStatus(FinishedGoodsBatch.Status.REVERSED);
        source.setProducedQuantity(BigDecimal.ZERO);
        var other = finished("active", "ACTIVE-FG", "kg");
        planGoods(List.of(source, other));
        var reversedEdge = productionEdge(source, BATCH_ID);
        when(lineage.findByFactoryIdAndSourceIdAndSourceType(FACTORY, "41", "PRODUCTION_BATCH"))
                .thenReturn(List.of(reversedEdge));
        when(finishedGoodsBatchRepository.findByFactoryIdAndIdIn(FACTORY, Set.of(source.getId())))
                .thenReturn(List.of(source));
        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any())).thenReturn(List.of(reversedEdge));
        var trace = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.MATCHED, trace.status());
        assertEquals(List.of(FactoryRecallDTO.MatchBasis.UNIQUE_PLAN), trace.finishedBatches().stream()
                .map(FactoryRecallDTO.FinishedBatchTrace::basis).toList());
    }

    @Test
    void onlyHistoricalIneligibleProducerDoesNotConfirmPlanFallback() {
        batch.setProductionPlanId("plan-a");
        source.setBatchNumber("FG-PLAN");
        source.setProductionPlanId("plan-a");
        when(productionBatchRepository.findRecallProducerIdentities(eq(FACTORY), eq("plan-a"), any()))
                .thenReturn(List.of(new Producer(BATCH_ID, batch.getBatchNumber(), "plan-a", false)));
        var trace = service.preview(FACTORY, BATCH_ID).getTrace();
        assertEquals(FactoryRecallDTO.MatchStatus.AMBIGUOUS, trace.status());
        assertEquals(FactoryRecallDTO.MatchBasis.CANDIDATE, trace.finishedBatches().get(0).basis());
    }

    @Test
    void exactReversedOrZeroBatchKeepsHistoricalShipmentEvidence() {
        var old = observedItem("HISTORIC", "kg", "3", SalesDeliveryStatus.RETURNED);
        source.setProducedQuantity(BigDecimal.ZERO);
        source.setShippedQuantity(BigDecimal.ZERO);
        when(salesDeliveryItemRepository.findLegacyShippedLinesForRecall(eq(FACTORY), eq(Set.of(source.getId())), any()))
                .thenReturn(List.of(old));
        for (var status : List.of(FinishedGoodsBatch.Status.REVERSED, FinishedGoodsBatch.Status.DEPLETED)) {
            source.setStatus(status);
            var lot = service.preview(FACTORY, BATCH_ID).getTrace().finishedBatches().get(0);
            assertEquals(FactoryRecallDTO.MatchBasis.HISTORICAL_BATCH, lot.basis());
            assertNull(lot.remainingInventory());
            assertEquals("HISTORIC", lot.shipments().get(0).shipmentNumber());
        }
    }

    @Test
    void workflowWarningsDistinguishStatusScopeUnitQuantityMissingWorkflowAndCoverage() {
        source.setProducedQuantity(BigDecimal.TEN);
        source.setShippedQuantity(BigDecimal.TEN);
        var reference = delivery.getItems().get(0);
        reference.setDeliveryRecord(delivery);
        var unrelated = observedItem("UNSUPPORTED", "kg", "10", SalesDeliveryStatus.SHIPPED);
        var differentUnit = observedItem(delivery.getDeliveryNumber(), "盒", "10", SalesDeliveryStatus.SHIPPED);
        differentUnit.getDeliveryRecord().setId(delivery.getId());
        var differentQuantity = observedItem(delivery.getDeliveryNumber(), "kg", "8", SalesDeliveryStatus.SHIPPED);
        differentQuantity.getDeliveryRecord().setId(delivery.getId());
        when(salesDeliveryItemRepository.findLegacyShippedLinesForRecall(eq(FACTORY), eq(Set.of(source.getId())), any()))
                .thenReturn(List.of(), List.of(unrelated), List.of(differentUnit), List.of(differentQuantity),
                        List.of(reference), List.of(reference));
        assertEquals("现有召回流程关联的出货单缺少完整成品出货凭据", service.preview(FACTORY, BATCH_ID).getTraceWarning());
        for (int i = 0; i < 2; i++) {
            assertEquals("已查到出货记录，现有召回流程暂不能处理全部出货或相关单位", service.preview(FACTORY, BATCH_ID).getTraceWarning());
        }
        assertEquals("已查到出货记录，现有召回流程的出货数量与追溯记录不一致", service.preview(FACTORY, BATCH_ID).getTraceWarning());
        source.setShippedQuantity(new BigDecimal("9"));
        assertEquals("成品出货范围不全，请核对已发数量与出货明细", service.preview(FACTORY, BATCH_ID).getTraceWarning());
        source.setShippedQuantity(BigDecimal.TEN);
        assertNull(service.preview(FACTORY, BATCH_ID).getTraceWarning());

        var extra = finished("extra", "FG-EXTRA", "kg");
        var edge = productionEdge(extra, BATCH_ID);
        when(lineage.findByFactoryIdAndSourceIdAndSourceType(FACTORY, "41", "PRODUCTION_BATCH")).thenReturn(List.of(edge));
        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any())).thenReturn(List.of(edge));
        when(finishedGoodsBatchRepository.findByFactoryIdAndIdIn(FACTORY, Set.of(extra.getId())))
                .thenReturn(List.of(extra), List.of());
        var expanded = service.preview(FACTORY, BATCH_ID);
        assertTrue(expanded.getScopeIncomplete());
        assertTrue(expanded.getTraceWarning().contains("召回范围不全"));
        assertEquals(List.of("FG-EXTRA", "PB-41"), expanded.getScopedBatches().stream()
                .map(FactoryRecallDTO.ScopedBatch::batchNumber).toList());
        assertEquals("成品追溯范围仍需核对。召回操作以现有流程的库存和出货证据为准", service.preview(FACTORY, BATCH_ID).getTraceWarning());
    }

    @Test
    void getKeepsTraceAndEventOnEvidenceConflictAndCompletedHasNoOperationWarning() {
        var event = linkedEvent("FROZEN");
        var observed = delivery.getItems().get(0);
        observed.setDeliveryRecord(delivery);
        observed.setUnitPrice(null);
        when(salesDeliveryItemRepository.findLegacyShippedLinesForRecall(eq(FACTORY), eq(Set.of(source.getId())), any()))
                .thenReturn(List.of(observed));
        var detail = assertDoesNotThrow(() -> service.get(FACTORY, event.getId()));
        assertEquals(event.getId(), detail.getId());
        assertEquals(event.getEventCode(), detail.getEventCode());
        assertEquals("FROZEN", detail.getStatus());
        assertEquals("RECALL_SHIPMENT_PRICE_AMBIGUOUS", detail.getBlockers().get(0).getCode());
        assertEquals(detail.getBlockers().get(0).getMessage(), detail.getOperationBlockedReason());
        assertTrue(detail.getShipments().isEmpty());
        assertEquals("SO-DEL-1", detail.getTrace().finishedBatches().get(0).shipments().get(0).shipmentNumber());

        event.setStatus("COMPLETED");
        assertNull(service.get(FACTORY, event.getId()).getOperationBlockedReason());
        observed.setUnitPrice(BigDecimal.ONE);
        var completed = service.get(FACTORY, event.getId());
        assertFalse(completed.getBlockers().isEmpty());
        assertNull(completed.getOperationBlockedReason());
    }

    @Test
    void listKeepsMatchedLotsButDoesNotReadOrExposeShipmentEvidence() {
        var event = linkedEvent("FROZEN");
        var link = new BusinessLink();
        link.setOwnerType("RECALL_EVENT");
        link.setOwnerId(event.getId().toString());
        link.setTargetType("PRODUCTION_BATCH");
        link.setTargetId(BATCH_ID.toString());
        when(linkArrayService.getInboundLinks(FACTORY, "PRODUCTION_BATCH", BATCH_ID.toString())).thenReturn(List.of(link));
        var lot = service.list(FACTORY, BATCH_ID).get(0).getTrace().finishedBatches().get(0);
        assertTrue(lot.shipments().isEmpty());
        assertEquals(FactoryRecallDTO.ShipmentCoverage.NOT_CHECKED, lot.shipmentCoverage());
        verifyNoInteractions(allocationRepository, salesDeliveryItemRepository, salesDeliveryRecordRepository, traceabilityService);
    }

    private RecallEvent linkedEvent(String status) {
        var event = RecallEvent.builder().id(101L).factoryId(FACTORY).eventCode("RECALL-101").status(status).build();
        var link = new BusinessLink();
        link.setTargetType("PRODUCTION_BATCH");
        link.setTargetId(BATCH_ID.toString());
        when(recallEventRepository.findById(101L)).thenReturn(Optional.of(event));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "101")).thenReturn(List.of(link));
        return event;
    }

    private SalesDeliveryItemBatchAllocation traceAllocation(String factoryId, String itemId, String quantity) {
        var allocation = new SalesDeliveryItemBatchAllocation();
        allocation.setFactoryId(factoryId);
        allocation.setDeliveryItemId(itemId);
        allocation.setFinishedGoodsBatchId(source.getId());
        allocation.setAllocatedQty(new BigDecimal(quantity));
        allocation.setUnit("kg");
        return allocation;
    }

    private record PossibleTransfer(String getSourceBatchId, String getTargetBatchId, String getTransferId,
                                    String getProductTypeId, String getWarehouseId, TransferStatus getStatus)
            implements InternalTransferItemRepository.PossibleFinishedGoodsConsumer {
        private PossibleTransfer(String sourceBatch, String targetBatch, String transfer, String sku, String warehouse) {
            this(sourceBatch, targetBatch, transfer, sku, warehouse, TransferStatus.CONFIRMED);
        }

        @Override
        public java.time.LocalDateTime getShippedAt() {
            return null;
        }

        @Override
        public java.time.LocalDateTime getReceivedAt() {
            return null;
        }

        @Override
        public java.time.LocalDateTime getConfirmedAt() {
            return null;
        }
    }

    private InternalTransferItem transfer(String number, String sourceId, String targetId, TransferStatus status) {
        var order = new InternalTransfer();
        order.setId(number);
        order.setTransferNumber(number);
        order.setSourceFactoryId(FACTORY);
        order.setTargetFactoryId(FACTORY);
        order.setStatus(status);
        var item = new InternalTransferItem();
        item.setTransfer(order);
        item.setSourceBatchId(sourceId);
        item.setTargetBatchId(targetId);
        return item;
    }

    private void planGoods(List<FinishedGoodsBatch> goods, Producer... otherProducers) {
        when(finishedGoodsBatchRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(FACTORY, "plan-a"))
                .thenReturn(goods);
        var producers = new java.util.ArrayList<ProductionBatchRepository.RecallProducer>();
        producers.add(new Producer(BATCH_ID, "PB-41", "plan-a", true));
        producers.addAll(List.of(otherProducers));
        when(productionBatchRepository.findRecallProducerIdentities(eq(FACTORY), eq("plan-a"), any()))
                .thenReturn(producers);
    }

    private SalesDeliveryItem observedItem(String number, String unit, String quantity, SalesDeliveryStatus status) {
        SalesDeliveryRecord record = new SalesDeliveryRecord();
        record.setId(number);
        record.setDeliveryNumber(number);
        record.setFactoryId(FACTORY);
        record.setStatus(status);
        record.setCustomerId("customer-1");
        record.setSalesOrderId("order-" + number);
        SalesDeliveryItem item = new SalesDeliveryItem();
        item.setFinishedGoodsBatchId(source.getId());
        item.setProductTypeId(source.getProductTypeId());
        item.setUnit(unit);
        item.setUnitPrice(BigDecimal.ONE);
        item.setDeliveredQuantity(new BigDecimal(quantity));
        item.setDeliveryRecord(record);
        record.setItems(List.of(item));
        return item;
    }

    private void assertCreateAllowed(FactoryRecallDTO.RecallView preview) {
        assertNull(preview.getOperationBlockedReason());
        if (batch.getProductionPlanId() != null) {
            when(productionBatchRepository.lockAllIdsInPlan(FACTORY, batch.getProductionPlanId()))
                    .thenReturn(List.of(BATCH_ID));
        }
        when(recallEventRepository.saveAndFlush(any(RecallEvent.class))).thenAnswer(invocation -> {
            RecallEvent saved = invocation.getArgument(0);
            saved.setId(901L);
            return saved;
        });
        assertEquals(901L, service.create(FACTORY, BATCH_ID, "test", 9L).getId());
        verify(recallEventRepository).saveAndFlush(any(RecallEvent.class));
    }

    private FinishedGoodsBatch finished(String id, String number, String unit) {
        FinishedGoodsBatch fg = new FinishedGoodsBatch();
        fg.setId(id);
        fg.setFactoryId(FACTORY);
        fg.setProductTypeId(batch.getProductTypeId());
        fg.setProductionPlanId(batch.getProductionPlanId());
        fg.setBatchNumber(number);
        fg.setUnit(unit);
        fg.setProducedQuantity(BigDecimal.TEN);
        fg.setShippedQuantity(BigDecimal.ONE);
        return fg;
    }

    private BatchLineageEdge productionEdge(FinishedGoodsBatch fg, Long producerId) {
        BatchLineageEdge edge = new BatchLineageEdge();
        edge.setFactoryId(FACTORY);
        edge.setEdgeType("PRODUCTION_TO_FINISHED");
        edge.setSourceType("PRODUCTION_BATCH");
        edge.setSourceId(producerId.toString());
        edge.setTargetType("FINISHED_BATCH");
        edge.setTargetId(fg.getId());
        return edge;
    }

    @Test
    void createFreezesSourceAndKeepsProductionBatchIdInRecallAction() {
        RecallEvent saved = RecallEvent.builder().id(901L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-ABC12345").status("FROZEN")
                .triggerReason("pathogen").build();
        when(recallEventRepository.findByEventCode(anyString())).thenReturn(Optional.empty());
        when(recallEventRepository.saveAndFlush(any(RecallEvent.class))).thenReturn(saved);
        when(recallActionRepository.save(any(RecallAction.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        FactoryRecallDTO.RecallView view = service.create(FACTORY, BATCH_ID, "pathogen", 7L);

        assertEquals("FROZEN", view.getStatus());
        assertEquals(FinishedGoodsBatch.Status.DEFECTIVE, source.getStatus());
        verify(linkArrayService).link(eq(FACTORY), eq("RECALL_EVENT"), eq("901"),
                eq("produce"), eq("PRODUCTION_BATCH"), eq(String.valueOf(BATCH_ID)),
                anyString(), eq("7"));
        verify(recallActionRepository).save(argThat(action ->
                "FREEZE_INVENTORY".equals(action.getActionType())
                        && BATCH_ID.equals(action.getTargetEntityId())));
    }

    /** 缺口 11 审查中 5: 召回冻结覆盖待检批次 —— 否则召回中的批次之后被质检放行成可售。 */
    @Test
    void createFreezesPendingInspectionSourceToo() {
        source.setStatus(FinishedGoodsBatch.Status.PENDING_INSPECTION);
        RecallEvent saved = RecallEvent.builder().id(902L).factoryId(FACTORY)
                .eventCode("RECALL-20261027-QC000001").status("FROZEN").triggerReason("ccp").build();
        when(recallEventRepository.findByEventCode(anyString())).thenReturn(Optional.empty());
        when(recallEventRepository.saveAndFlush(any(RecallEvent.class))).thenReturn(saved);
        when(recallActionRepository.save(any(RecallAction.class))).thenAnswer(invocation -> invocation.getArgument(0));

        service.create(FACTORY, BATCH_ID, "ccp", 7L);

        assertEquals(FinishedGoodsBatch.Status.DEFECTIVE, source.getStatus());
    }

    /** 阴性对照: 已耗尽 (DEPLETED) 的源批次不被冻结改写 —— 冻结只针对还能流出去的可售 / 待检。 */
    @Test
    void createLeavesDepletedSourceAlone() {
        source.setStatus(FinishedGoodsBatch.Status.DEPLETED);
        RecallEvent saved = RecallEvent.builder().id(903L).factoryId(FACTORY)
                .eventCode("RECALL-20261027-QC000002").status("FROZEN").triggerReason("ccp").build();
        when(recallEventRepository.findByEventCode(anyString())).thenReturn(Optional.empty());
        when(recallEventRepository.saveAndFlush(any(RecallEvent.class))).thenReturn(saved);
        when(recallActionRepository.save(any(RecallAction.class))).thenAnswer(invocation -> invocation.getArgument(0));

        service.create(FACTORY, BATCH_ID, "ccp", 7L);

        assertEquals(FinishedGoodsBatch.Status.DEPLETED, source.getStatus());
    }

    @Test
    void unmanagedLegacyEventDoesNotActivateReleaseGuard() {
        RecallEvent event = RecallEvent.builder().id(902L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-LEGACY").status("FROZEN").build();
        when(recallEventRepository.findById(902L)).thenReturn(Optional.of(event));

        assertFalse(service.isManagedRecall(FACTORY, 902L));
        verify(linkArrayService).getOutboundLinks(FACTORY, "RECALL_EVENT", "902");
    }

    @Test
    void managedRecallRequiresFactoryOwnedProductionBatchLink() {
        RecallEvent event = RecallEvent.builder().id(903L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-MANAGED").status("FROZEN").build();
        BusinessLink batchLink = new BusinessLink();
        batchLink.setTargetType("PRODUCTION_BATCH");
        batchLink.setTargetId(String.valueOf(BATCH_ID));
        when(recallEventRepository.findById(903L)).thenReturn(Optional.of(event));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "903"))
                .thenReturn(List.of(batchLink));

        assertTrue(service.isManagedRecall(FACTORY, 903L));

        event.setStatus("COMPLETED");
        assertTrue(service.isManagedRecall(FACTORY, 903L));
    }

    /** Q4: 处置放行读这个答案 —— 召回结束 (COMPLETED) 之后那批货仍是召回货, 别厂的事件不算。 */
    @Test
    void recallRecordCountsActiveAndCompletedEventsOfThisFactoryOnly() {
        BusinessLink inbound = new BusinessLink();
        inbound.setOwnerType("RECALL_EVENT");
        inbound.setOwnerId("904");
        RecallEvent event = RecallEvent.builder().id(904L).factoryId(FACTORY)
                .eventCode("RECALL-20261109-Q4").status("FROZEN").build();
        when(linkArrayService.getInboundLinks(FACTORY, "PRODUCTION_BATCH", String.valueOf(BATCH_ID)))
                .thenReturn(List.of(inbound));
        when(recallEventRepository.findById(904L)).thenReturn(Optional.of(event));

        assertTrue(service.hasRecallRecord(FACTORY, BATCH_ID));
        event.setStatus("COMPLETED");
        assertTrue(service.hasRecallRecord(FACTORY, BATCH_ID));
        event.setFactoryId("OTHER-FACTORY");
        assertFalse(service.hasRecallRecord(FACTORY, BATCH_ID));
        assertFalse(service.hasRecallRecord(FACTORY, BATCH_ID + 1));
    }

    @Test
    void releaseGuardLocksBatchBeforeCheckingManagedRecall() {
        service.assertReleaseAllowed(FACTORY, BATCH_ID);

        verify(productionBatchRepository).findByIdAndFactoryIdForUpdate(BATCH_ID, FACTORY);
        verify(linkArrayService).getInboundLinks(FACTORY, "PRODUCTION_BATCH", String.valueOf(BATCH_ID));
    }

    @Test
    void closeIgnoresUnrelatedSkuItemsWhenReadingBackReturnInventory() {
        RecallEvent event = RecallEvent.builder().id(911L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-MULTISKU").status("FROZEN").build();
        when(recallEventRepository.findById(911L)).thenReturn(Optional.of(event));
        when(recallEventRepository.saveAndFlush(event)).thenReturn(event);
        BusinessLink batchLink = new BusinessLink();
        batchLink.setTargetType("PRODUCTION_BATCH");
        batchLink.setTargetId(String.valueOf(BATCH_ID));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "911"))
                .thenReturn(List.of(batchLink));
        RecallAction ack = RecallAction.builder().actionType("CUSTOMER_REPLY")
                .executionNotes("{\"shipmentId\":\"delivery-1\"}").build();
        when(recallActionRepository.findByRecallEventIdOrderByCreatedAtAsc(911L))
                .thenReturn(List.of(ack));
        ReturnOrder completed = returnOrder("rtn-multi", ReturnOrderStatus.COMPLETED,
                new BigDecimal("10"));
        ReturnOrderItem stable = completed.getItems().get(0);
        stable.setId(110L);
        stable.setReturnOrderId(completed.getId());
        stable.setSourceFinishedGoodsBatchId(source.getId());
        ReturnOrderItem unrelated = new ReturnOrderItem();
        unrelated.setProductTypeId("SKU-B");
        unrelated.setBatchNumber("PB-B");
        unrelated.setQuantity(new BigDecimal("99"));
        completed.setItems(List.of(completed.getItems().get(0), unrelated));
        when(returnOrderRepository.findByFactoryIdAndReturnTypeAndSourceOrderIdOrderByCreatedAtDesc(
                eq(FACTORY), eq(ReturnType.SALES_RETURN), eq("sales-order-1")))
                .thenReturn(List.of(completed));
        FinishedGoodsBatch returned = new FinishedGoodsBatch();
        returned.setFactoryId(FACTORY);
        returned.setId("returned-multi");
        returned.setReturnOrderItemId(110L);
        returned.setBatchNumber("RTN-RTN-1-1");
        returned.setProductTypeId("SKU-A");
        returned.setUnit("kg");
        returned.setProducedQuantity(new BigDecimal("10.0000"));
        returned.setShippedQuantity(BigDecimal.ZERO);
        returned.setReservedQuantity(BigDecimal.ZERO);
        returned.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
        when(finishedGoodsBatchRepository.findByFactoryIdAndReturnOrderItemId(FACTORY, 110L))
                .thenReturn(List.of(returned));
        when(finishedGoodsBatchRepository.findByFactoryIdOrderByCreatedAtDesc(eq(FACTORY), any()))
                .thenReturn(new PageImpl<>(List.of(returned)));
        source.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);

        when(lineage.findByFactoryIdAndTargetIdIn(eq(FACTORY), any()))
                .thenReturn(List.of(productionEdge(source, BATCH_ID), productionEdge(source, 42L)));
        var read = service.get(FACTORY, 911L);
        assertTrue(read.getCanClose());
        assertNull(read.getOperationBlockedReason());
        assertNotNull(read.getTraceWarning());
        assertFalse(read.getShipments().isEmpty());
        FactoryRecallDTO.RecallView view = service.close(FACTORY, 911L, "done", 7L);

        assertEquals("COMPLETED", view.getStatus());
        verify(recallEventRepository).saveAndFlush(event);
    }

    @Test
    void closeUsesStableReturnItemLinkForMultiLineReturnInventory() {
        RecallEvent event = RecallEvent.builder().id(920L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-STABLE-LINE").status("FROZEN").build();
        when(recallEventRepository.findById(920L)).thenReturn(Optional.of(event));
        BusinessLink batchLink = new BusinessLink();
        batchLink.setOwnerType("RECALL_EVENT");
        batchLink.setTargetType("PRODUCTION_BATCH");
        batchLink.setTargetId(String.valueOf(BATCH_ID));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "920"))
                .thenReturn(List.of(batchLink));
        RecallAction ack = RecallAction.builder().actionType("CUSTOMER_REPLY")
                .executionNotes("{\"shipmentId\":\"delivery-1\"}").build();
        when(recallActionRepository.findByRecallEventIdOrderByCreatedAtAsc(920L))
                .thenReturn(List.of(ack));

        ReturnOrder order = returnOrder("stable-lines", ReturnOrderStatus.COMPLETED,
                new BigDecimal("10"));
        order.setSourceOrderId("sales-order-1");
        ReturnOrderItem stable = order.getItems().get(0);
        stable.setId(220L);
        stable.setReturnOrderId(order.getId());
        stable.setSourceFinishedGoodsBatchId(source.getId());
        ReturnOrderItem unrelated = new ReturnOrderItem();
        unrelated.setId(221L);
        unrelated.setProductTypeId("SKU-OTHER");
        unrelated.setBatchNumber("PB-OTHER");
        unrelated.setQuantity(new BigDecimal("4"));
        order.setItems(List.of(stable, unrelated));
        when(returnOrderRepository.findByFactoryIdAndReturnTypeAndSourceOrderIdOrderByCreatedAtDesc(
                FACTORY, ReturnType.SALES_RETURN, "sales-order-1")).thenReturn(List.of(order));

        FinishedGoodsBatch returned = new FinishedGoodsBatch();
        returned.setId("returned-stable");
        returned.setFactoryId(FACTORY);
        returned.setBatchNumber("RTN-stable-lines-1");
        returned.setReturnOrderItemId(220L);
        returned.setProductTypeId("SKU-A");
        returned.setUnit("kg");
        returned.setProducedQuantity(new BigDecimal("10"));
        returned.setShippedQuantity(BigDecimal.ZERO);
        returned.setReservedQuantity(BigDecimal.ZERO);
        returned.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
        when(finishedGoodsBatchRepository.findByFactoryIdAndReturnOrderItemId(FACTORY, 220L))
                .thenReturn(List.of(returned));
        when(finishedGoodsBatchRepository.findByFactoryIdOrderByCreatedAtDesc(eq(FACTORY), any()))
                .thenReturn(new PageImpl<>(List.of(returned)));
        source.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
        when(recallEventRepository.saveAndFlush(any(RecallEvent.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        FactoryRecallDTO.RecallView result = service.close(FACTORY, 920L, "stable source", 7L);

        assertEquals("COMPLETED", result.getStatus());
        // close() validates the return before saving, then eventView() rebuilds
        // the blockers/shipments for the returned response. Both reads are the
        // same stable ReturnOrderItem -> RTN child lookup.
        verify(finishedGoodsBatchRepository, times(2))
                .findByFactoryIdAndReturnOrderItemId(FACTORY, 220L);
        verify(recallEventRepository).saveAndFlush(any(RecallEvent.class));
    }

    @Test
    void closeAcceptsFullyDisposedReturnedBatchOnlyWithExactScrapEvidence() {
        RecallEvent event = RecallEvent.builder().id(912L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-DISPOSED").status("FROZEN").build();
        when(recallEventRepository.findById(912L)).thenReturn(Optional.of(event));
        when(recallEventRepository.saveAndFlush(event)).thenReturn(event);
        BusinessLink batchLink = new BusinessLink();
        batchLink.setOwnerType("RECALL_EVENT");
        batchLink.setTargetType("PRODUCTION_BATCH");
        batchLink.setTargetId(String.valueOf(BATCH_ID));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "912"))
                .thenReturn(List.of(batchLink));
        RecallAction ack = RecallAction.builder().actionType("CUSTOMER_REPLY")
                .executionNotes("{\"shipmentId\":\"delivery-1\"}").build();
        when(recallActionRepository.findByRecallEventIdOrderByCreatedAtAsc(912L))
                .thenReturn(List.of(ack));
        ReturnOrder completed = returnOrder("rtn-disposed", ReturnOrderStatus.COMPLETED,
                new BigDecimal("10"));
        when(returnOrderRepository.findByFactoryIdAndReturnTypeAndSourceOrderIdOrderByCreatedAtDesc(
                eq(FACTORY), eq(ReturnType.SALES_RETURN), eq("sales-order-1")))
                .thenReturn(List.of(completed));
        FinishedGoodsBatch returned = new FinishedGoodsBatch();
        returned.setId("returned-disposed");
        returned.setFactoryId(FACTORY);
        returned.setBatchNumber("RTN-RTN-1-1");
        returned.setProductTypeId("SKU-A");
        returned.setUnit("kg");
        returned.setProducedQuantity(BigDecimal.ZERO);
        returned.setShippedQuantity(BigDecimal.ZERO);
        returned.setReservedQuantity(BigDecimal.ZERO);
        returned.setStatus(FinishedGoodsBatch.Status.DEPLETED);
        when(finishedGoodsBatchRepository.findByFactoryIdOrderByCreatedAtDesc(eq(FACTORY), any()))
                .thenReturn(new PageImpl<>(List.of(returned)));
        source.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
        FinishedGoodsAdjustmentLog scrap = FinishedGoodsAdjustmentLog.builder()
                .id(1201L).factoryId(FACTORY).batchId(returned.getId())
                .adjustmentQuantity(new BigDecimal("-10"))
                .beforeProduced(new BigDecimal("10"))
                .afterProduced(BigDecimal.ZERO)
                .reason("报损审批 [id=6101] 类型: SCRAP; unitCostBefore=6.4165; unitCostAfter=6.4165; unit=kg")
                .referenceType("SCRAP")
                .operatorId(7L)
                .createdAt(LocalDateTime.of(2026, 10, 16, 12, 0))
                .build();
        when(finishedGoodsAdjustmentLogRepository.findByBatchIdOrderByCreatedAtDesc(returned.getId()))
                .thenReturn(List.of(scrap));
        DisposalRecord disposal = DisposalRecord.builder()
                .id(6101L).factoryId(FACTORY).finishedGoodsBatchId(returned.getId())
                .disposalQuantity(new BigDecimal("10"))
                .isApproved(true).approvalStatus("APPROVED").approvedBy(7)
                .approvalDate(LocalDateTime.of(2026, 10, 16, 12, 1)).build();
        when(disposalRecordRepository.findById(6101L)).thenReturn(Optional.of(disposal));

        FactoryRecallDTO.RecallView view = service.close(FACTORY, 912L, "done", 7L);

        assertEquals("COMPLETED", view.getStatus());
        verify(recallEventRepository).saveAndFlush(event);
    }

    @Test
    void closeRejectsDisposedReturnedBatchWithoutExactScrapEvidence() {
        RecallEvent event = RecallEvent.builder().id(913L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-DISPOSED-NOLOG").status("FROZEN").build();
        when(recallEventRepository.findById(913L)).thenReturn(Optional.of(event));
        BusinessLink batchLink = new BusinessLink();
        batchLink.setOwnerType("RECALL_EVENT");
        batchLink.setTargetType("PRODUCTION_BATCH");
        batchLink.setTargetId(String.valueOf(BATCH_ID));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "913"))
                .thenReturn(List.of(batchLink));
        RecallAction ack = RecallAction.builder().actionType("CUSTOMER_REPLY")
                .executionNotes("{\"shipmentId\":\"delivery-1\"}").build();
        when(recallActionRepository.findByRecallEventIdOrderByCreatedAtAsc(913L))
                .thenReturn(List.of(ack));
        ReturnOrder completed = returnOrder("rtn-disposed-no-log", ReturnOrderStatus.COMPLETED,
                new BigDecimal("10"));
        when(returnOrderRepository.findByFactoryIdAndReturnTypeAndSourceOrderIdOrderByCreatedAtDesc(
                eq(FACTORY), eq(ReturnType.SALES_RETURN), eq("sales-order-1")))
                .thenReturn(List.of(completed));
        FinishedGoodsBatch returned = new FinishedGoodsBatch();
        returned.setId("returned-disposed-no-log");
        returned.setFactoryId(FACTORY);
        returned.setBatchNumber("RTN-RTN-1-1");
        returned.setProductTypeId("SKU-A");
        returned.setUnit("kg");
        returned.setProducedQuantity(BigDecimal.ZERO);
        returned.setShippedQuantity(BigDecimal.ZERO);
        returned.setReservedQuantity(BigDecimal.ZERO);
        returned.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
        when(finishedGoodsBatchRepository.findByFactoryIdOrderByCreatedAtDesc(eq(FACTORY), any()))
                .thenReturn(new PageImpl<>(List.of(returned)));
        source.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.close(FACTORY, 913L, "done", 7L));

        assertEquals("RECALL_CLOSE_BLOCKED", ex.getErrorCode());
        verify(recallEventRepository, never()).saveAndFlush(event);
    }

    @Test
    void closeRejectsScrapEvidenceFromWrongFactoryOrNonScrapSource() {
        FinishedGoodsBatch returned = stubDisposedClose(914L, "returned-disposed-source");
        FinishedGoodsAdjustmentLog wrongFactory = scrapLog(1401L, "OTHER-FACTORY", returned.getId(),
                "SCRAP", new BigDecimal("10"), BigDecimal.ZERO);
        when(finishedGoodsAdjustmentLogRepository.findByBatchIdOrderByCreatedAtDesc(returned.getId()))
                .thenReturn(List.of(wrongFactory));

        BusinessException wrongFactoryError = assertThrows(BusinessException.class,
                () -> service.close(FACTORY, 914L, "done", 7L));
        assertEquals("RECALL_CLOSE_BLOCKED", wrongFactoryError.getErrorCode());

        FinishedGoodsAdjustmentLog otherSource = scrapLog(1402L, FACTORY, returned.getId(),
                "MANUAL_ADJUSTMENT", new BigDecimal("10"), BigDecimal.ZERO);
        when(finishedGoodsAdjustmentLogRepository.findByBatchIdOrderByCreatedAtDesc(returned.getId()))
                .thenReturn(List.of(otherSource));

        BusinessException otherSourceError = assertThrows(BusinessException.class,
                () -> service.close(FACTORY, 914L, "done", 7L));
        assertEquals("RECALL_CLOSE_BLOCKED", otherSourceError.getErrorCode());

        FinishedGoodsAdjustmentLog positive = scrapLog(1403L, FACTORY, returned.getId(),
                "SCRAP", BigDecimal.ZERO, new BigDecimal("10"));
        when(finishedGoodsAdjustmentLogRepository.findByBatchIdOrderByCreatedAtDesc(returned.getId()))
                .thenReturn(List.of(positive));
        BusinessException positiveError = assertThrows(BusinessException.class,
                () -> service.close(FACTORY, 914L, "done", 7L));
        assertEquals("RECALL_CLOSE_BLOCKED", positiveError.getErrorCode());

        FinishedGoodsAdjustmentLog pendingApproval = scrapLog(1404L, FACTORY, returned.getId(),
                "SCRAP", new BigDecimal("10"), BigDecimal.ZERO);
        pendingApproval.setOperatorId(7L);
        when(finishedGoodsAdjustmentLogRepository.findByBatchIdOrderByCreatedAtDesc(returned.getId()))
                .thenReturn(List.of(pendingApproval));
        DisposalRecord pendingDisposal = DisposalRecord.builder()
                .id(7404L).factoryId(FACTORY).finishedGoodsBatchId(returned.getId())
                .disposalQuantity(new BigDecimal("10")).isApproved(true)
                .approvalStatus("PENDING").approvedBy(7).build();
        when(disposalRecordRepository.findById(7404L)).thenReturn(Optional.of(pendingDisposal));
        BusinessException pendingError = assertThrows(BusinessException.class,
                () -> service.close(FACTORY, 914L, "done", 7L));
        assertEquals("RECALL_CLOSE_BLOCKED", pendingError.getErrorCode());

        pendingDisposal.setApprovalStatus("APPROVED");
        pendingDisposal.setApprovedBy(8);
        pendingDisposal.setApprovalDate(LocalDateTime.of(2026, 10, 16, 13, 1));
        BusinessException wrongOperatorError = assertThrows(BusinessException.class,
                () -> service.close(FACTORY, 914L, "done", 7L));
        assertEquals("RECALL_CLOSE_BLOCKED", wrongOperatorError.getErrorCode());
        verify(recallEventRepository, never()).saveAndFlush(any());
    }

    @Test
    void closeAcceptsReturnedCustomerGoodsHandedBackToCustomer() {
        // Steve 2026-10-28: 客户自有退回货「退还客户」与报废同样算处置完成; 但扣减类型必须与单据一致
        FinishedGoodsBatch returned = stubDisposedClose(915L, "returned-customer-goods");
        FinishedGoodsAdjustmentLog handBack = scrapLog(1501L, FACTORY, returned.getId(),
                "RETURN_TO_CUSTOMER", new BigDecimal("10"), BigDecimal.ZERO);
        handBack.setOperatorId(7L);
        when(finishedGoodsAdjustmentLogRepository.findByBatchIdOrderByCreatedAtDesc(returned.getId()))
                .thenReturn(List.of(handBack));
        DisposalRecord scrapRecord = DisposalRecord.builder()
                .id(7501L).factoryId(FACTORY).finishedGoodsBatchId(returned.getId())
                .disposalType("SCRAP").disposalQuantity(new BigDecimal("10")).build();
        scrapRecord.approve(7, "财务");
        when(disposalRecordRepository.findById(7501L)).thenReturn(Optional.of(scrapRecord));

        BusinessException mismatch = assertThrows(BusinessException.class,
                () -> service.close(FACTORY, 915L, "done", 7L));
        assertEquals("RECALL_CLOSE_BLOCKED", mismatch.getErrorCode());

        scrapRecord.setDisposalType("RETURN_TO_CUSTOMER");
        RecallEvent event = recallEventRepository.findById(915L).orElseThrow();
        when(recallEventRepository.saveAndFlush(event)).thenReturn(event);

        FactoryRecallDTO.RecallView view = service.close(FACTORY, 915L, "handed back", 7L);

        assertEquals("COMPLETED", view.getStatus());
    }

    @Test
    void createReturnRejectsQuantityAboveShipmentWithoutCreatingSalesReturn() {
        RecallEvent event = RecallEvent.builder().id(901L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-ABC12345").status("FROZEN").build();
        when(recallEventRepository.findById(901L)).thenReturn(Optional.of(event));
        BusinessLink batchLink = new BusinessLink();
        batchLink.setOwnerType("RECALL_EVENT");
        batchLink.setTargetType("PRODUCTION_BATCH");
        batchLink.setTargetId(String.valueOf(BATCH_ID));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "901"))
                .thenReturn(List.of(batchLink));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.createReturn(FACTORY, 901L, "delivery-1",
                        new BigDecimal("10.01"), "damage", 7L));

        assertEquals("RECALL_RETURN_QUANTITY_EXCEEDED", ex.getErrorCode());
        verifyNoInteractions(returnOrderService);
    }

    @Test
    void samePendingQuantityIsIdempotentBeforeRemainingLimit() {
        RecallEvent event = RecallEvent.builder().id(901L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-ABC12345").status("FROZEN").build();
        when(recallEventRepository.findById(901L)).thenReturn(Optional.of(event));
        BusinessLink batchLink = new BusinessLink();
        batchLink.setOwnerType("RECALL_EVENT");
        batchLink.setTargetType("PRODUCTION_BATCH");
        batchLink.setTargetId(String.valueOf(BATCH_ID));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "901"))
                .thenReturn(List.of(batchLink));
        ReturnOrder pending = returnOrder("rtn-1", ReturnOrderStatus.DRAFT, new BigDecimal("10"));
        when(returnOrderRepository.findByFactoryIdAndReturnTypeAndSourceOrderIdOrderByCreatedAtDesc(
                eq(FACTORY), eq(ReturnType.SALES_RETURN), eq("sales-order-1")))
                .thenReturn(List.of(pending));

        FactoryRecallDTO.ReturnOrderSummary summary = service.createReturn(
                FACTORY, 901L, "delivery-1", new BigDecimal("10"), "damage", 7L);

        assertEquals("rtn-1", summary.getId());
        verifyNoInteractions(returnOrderService);
        verify(entityManager).lock(event, LockModeType.PESSIMISTIC_WRITE);
        verify(entityManager).refresh(event);
    }

    @Test
    void writeStopsWhenPessimisticRecallLockFails() {
        RecallEvent event = RecallEvent.builder().id(904L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-LOCK").status("FROZEN").build();
        when(recallEventRepository.findById(904L)).thenReturn(Optional.of(event));
        doThrow(new IllegalStateException("lock unavailable"))
                .when(entityManager).lock(event, LockModeType.PESSIMISTIC_WRITE);

        assertThrows(IllegalStateException.class, () -> service.createReturn(
                FACTORY, 904L, "delivery-1", new BigDecimal("2"), "damage", 7L));
        verifyNoInteractions(returnOrderService, linkArrayService);
        verify(entityManager, never()).refresh(any());
    }

    @Test
    void newReturnUsesRegistrationDateRatherThanShipmentDate() {
        RecallEvent event = RecallEvent.builder().id(901L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-ABC12345").status("FROZEN").build();
        when(recallEventRepository.findById(901L)).thenReturn(Optional.of(event));
        BusinessLink batchLink = new BusinessLink();
        batchLink.setOwnerType("RECALL_EVENT");
        batchLink.setTargetType("PRODUCTION_BATCH");
        batchLink.setTargetId(String.valueOf(BATCH_ID));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "901"))
                .thenReturn(List.of(batchLink));
        ReturnOrder created = returnOrder("rtn-2", ReturnOrderStatus.DRAFT, new BigDecimal("2"));
        when(returnOrderService.createReturnOrder(eq(FACTORY), any(CreateReturnOrderRequest.class), eq(7L)))
                .thenReturn(created);

        service.createReturn(FACTORY, 901L, "delivery-1", new BigDecimal("2"), "damage", 7L);

        verify(returnOrderService).createReturnOrder(eq(FACTORY), argThat(request ->
                LocalDate.now().equals(request.getReturnDate())), eq(7L));
    }

    @Test
    void historicalReturnOverageBlocksAnotherReturn() {
        RecallEvent event = RecallEvent.builder().id(905L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-OVER").status("FROZEN").build();
        when(recallEventRepository.findById(905L)).thenReturn(Optional.of(event));
        BusinessLink batchLink = new BusinessLink();
        batchLink.setOwnerType("RECALL_EVENT");
        batchLink.setTargetType("PRODUCTION_BATCH");
        batchLink.setTargetId(String.valueOf(BATCH_ID));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "905"))
                .thenReturn(List.of(batchLink));
        when(returnOrderRepository.findByFactoryIdAndReturnTypeAndSourceOrderIdOrderByCreatedAtDesc(
                eq(FACTORY), eq(ReturnType.SALES_RETURN), eq("sales-order-1")))
                .thenReturn(List.of(returnOrder("rtn-over", ReturnOrderStatus.COMPLETED,
                        new BigDecimal("11"))));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.createReturn(FACTORY, 905L, "delivery-1",
                        new BigDecimal("1"), "damage", 7L));

        assertEquals("RECALL_RETURN_OVERAGE", ex.getErrorCode());
        verifyNoInteractions(returnOrderService);
    }

    @Test
    void refundOnlyOrderDoesNotCountAsPhysicallyReturnedGoods() {
        RecallEvent event = RecallEvent.builder().id(907L).factoryId(FACTORY).status("FROZEN").build();
        when(recallEventRepository.findById(907L)).thenReturn(Optional.of(event));
        BusinessLink batchLink = new BusinessLink();
        batchLink.setTargetType("PRODUCTION_BATCH");
        batchLink.setTargetId(String.valueOf(BATCH_ID));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "907"))
                .thenReturn(List.of(batchLink));
        ReturnOrder refund = returnOrder("refund-only", ReturnOrderStatus.COMPLETED, new BigDecimal("10"));
        refund.setWithGoods(false);
        when(returnOrderRepository.findByFactoryIdAndReturnTypeAndSourceOrderIdOrderByCreatedAtDesc(
                FACTORY, ReturnType.SALES_RETURN, "sales-order-1")).thenReturn(List.of(refund));

        FactoryRecallDTO.ShipmentView shipment = service.get(FACTORY, 907L).getShipments().get(0);

        assertEquals(0, shipment.getReturnedQuantity().compareTo(BigDecimal.ZERO));
        assertEquals(0, shipment.getRemainingReturnQuantity().compareTo(new BigDecimal("10")));
        assertTrue(shipment.getReturnOrders().isEmpty());
    }

    @Test
    void closeRejectsRecallWithoutQuantifiableShipmentEvidence() {
        RecallEvent event = RecallEvent.builder().id(906L).factoryId(FACTORY)
                .eventCode("RECALL-20261016-NOSHIP").status("FROZEN").build();
        when(recallEventRepository.findById(906L)).thenReturn(Optional.of(event));
        BusinessLink batchLink = new BusinessLink();
        batchLink.setOwnerType("RECALL_EVENT");
        batchLink.setTargetType("PRODUCTION_BATCH");
        batchLink.setTargetId(String.valueOf(BATCH_ID));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", "906"))
                .thenReturn(List.of(batchLink));
        source.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
        when(traceabilityService.getFullTrace(FACTORY, "PB-41"))
                .thenReturn(TraceabilityDTO.FullTraceResponse.builder().shipments(List.of()).build());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.close(FACTORY, 906L, "none", 7L));

        assertEquals("RECALL_CLOSE_BLOCKED", ex.getErrorCode());
        verify(recallEventRepository, never()).saveAndFlush(any());
    }

    @Test
    void closeRejectsTwoContinuousLogsReusingOneApprovedDisposal() {
        FinishedGoodsBatch returned = stubDisposedClose(918L, "returned-duplicate-disposal");
        FinishedGoodsAdjustmentLog first = scrapLog(2001L, FACTORY, returned.getId(),
                "SCRAP", new BigDecimal("10"), new BigDecimal("5"));
        FinishedGoodsAdjustmentLog second = scrapLog(2002L, FACTORY, returned.getId(),
                "SCRAP", new BigDecimal("5"), BigDecimal.ZERO);
        first.setOperatorId(7L);
        second.setOperatorId(7L);
        second.setReason(first.getReason());
        when(finishedGoodsAdjustmentLogRepository.findByBatchIdOrderByCreatedAtDesc(returned.getId()))
                .thenReturn(List.of(second, first));
        when(disposalRecordRepository.findById(8001L))
                .thenReturn(Optional.of(approvedFiveUnitDisposal(8001L, returned.getId())));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.close(FACTORY, 918L, "done", 7L));
        assertEquals("RECALL_CLOSE_BLOCKED", error.getErrorCode());
        verify(recallEventRepository, never()).saveAndFlush(any());

        // Only the second approval identity changes: two distinct approved
        // five-unit disposals now prove all ten units were actually handled.
        second.setReason("报损审批 [id=8002] 类型: SCRAP");
        when(disposalRecordRepository.findById(8002L))
                .thenReturn(Optional.of(approvedFiveUnitDisposal(8002L, returned.getId())));
        when(recallEventRepository.saveAndFlush(any(RecallEvent.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        assertEquals("COMPLETED", service.close(FACTORY, 918L, "evidence corrected", 7L).getStatus());
        verify(recallEventRepository).saveAndFlush(any(RecallEvent.class));
    }

    @Test
    void closeRejectsContinuousScrapChainEndingOutsideCurrentInventory() {
        FinishedGoodsBatch returned = stubDisposedClose(919L, "returned-wrong-chain-tail");
        FinishedGoodsAdjustmentLog first = scrapLog(2011L, FACTORY, returned.getId(),
                "SCRAP", new BigDecimal("11"), new BigDecimal("6"));
        FinishedGoodsAdjustmentLog second = scrapLog(2012L, FACTORY, returned.getId(),
                "SCRAP", new BigDecimal("6"), BigDecimal.ONE);
        first.setOperatorId(7L);
        second.setOperatorId(7L);
        when(finishedGoodsAdjustmentLogRepository.findByBatchIdOrderByCreatedAtDesc(returned.getId()))
                .thenReturn(List.of(second, first));
        when(disposalRecordRepository.findById(8011L))
                .thenReturn(Optional.of(approvedFiveUnitDisposal(8011L, returned.getId())));
        when(disposalRecordRepository.findById(8012L))
                .thenReturn(Optional.of(approvedFiveUnitDisposal(8012L, returned.getId())));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.close(FACTORY, 919L, "done", 7L));
        assertEquals("RECALL_CLOSE_BLOCKED", error.getErrorCode());
        verify(recallEventRepository, never()).saveAndFlush(any());

        // Keep both approvals and quantities; anchor the chain to current zero
        // stock to prove the endpoint mismatch is the reason for rejection.
        first.setBeforeProduced(new BigDecimal("10"));
        first.setAfterProduced(new BigDecimal("5"));
        second.setBeforeProduced(new BigDecimal("5"));
        second.setAfterProduced(BigDecimal.ZERO);
        when(recallEventRepository.saveAndFlush(any(RecallEvent.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        assertEquals("COMPLETED", service.close(FACTORY, 919L, "evidence corrected", 7L).getStatus());
        verify(recallEventRepository).saveAndFlush(any(RecallEvent.class));
    }

    private DisposalRecord approvedFiveUnitDisposal(long id, String batchId) {
        DisposalRecord record = DisposalRecord.builder().id(id).factoryId(FACTORY)
                .finishedGoodsBatchId(batchId).disposalQuantity(new BigDecimal("5")).build();
        record.approve(7, "财务");
        return record;
    }

    private ReturnOrder returnOrder(String id, ReturnOrderStatus status, BigDecimal quantity) {
        ReturnOrder order = new ReturnOrder();
        order.setId(id);
        order.setReturnNumber("RTN-1");
        order.setReturnType(ReturnType.SALES_RETURN);
        order.setStatus(status);
        ReturnOrderItem item = new ReturnOrderItem();
        item.setProductTypeId("SKU-A");
        item.setBatchNumber("PB-41");
        item.setQuantity(quantity);
        order.setItems(List.of(item));
        return order;
    }

    @Test
    void reversedZeroSourceDoesNotBlockRecallCloseButAvailableSourceDoes() {
        FinishedGoodsBatch returned = stubDisposedClose(925L, "returned-925");
        source.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        assertTrue(service.get(FACTORY, 925L).getBlockers().stream()
                .anyMatch(b -> "ORIGINAL_STOCK_NOT_ISOLATED".equals(b.getCode())));
        source.setStatus(FinishedGoodsBatch.Status.REVERSED);
        assertTrue(service.get(FACTORY, 925L).getBlockers().stream()
                .anyMatch(b -> "ORIGINAL_STOCK_NOT_ISOLATED".equals(b.getCode())));
        source.setProducedQuantity(BigDecimal.ZERO);
        assertFalse(service.get(FACTORY, 925L).getBlockers().stream()
                .anyMatch(b -> "ORIGINAL_STOCK_NOT_ISOLATED".equals(b.getCode())));
        FinishedGoodsAdjustmentLog scrap = scrapLog(2501L, FACTORY, returned.getId(),
                "SCRAP", BigDecimal.TEN, BigDecimal.ZERO);
        scrap.setOperatorId(7L);
        when(finishedGoodsAdjustmentLogRepository.findByBatchIdOrderByCreatedAtDesc(returned.getId()))
                .thenReturn(List.of(scrap));
        DisposalRecord disposal = DisposalRecord.builder().id(8501L).factoryId(FACTORY)
                .finishedGoodsBatchId(returned.getId()).disposalQuantity(BigDecimal.TEN).build();
        disposal.approve(7, "财务");
        when(disposalRecordRepository.findById(8501L)).thenReturn(Optional.of(disposal));
        when(recallEventRepository.saveAndFlush(any(RecallEvent.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        assertEquals("COMPLETED", service.close(FACTORY, 925L, "done", 7L).getStatus());
        verify(recallEventRepository).saveAndFlush(any(RecallEvent.class));
    }

    private FinishedGoodsBatch stubDisposedClose(long eventId, String returnedId) {
        RecallEvent event = RecallEvent.builder().id(eventId).factoryId(FACTORY)
                .eventCode("RECALL-20261016-DISPOSED-" + eventId).status("FROZEN").build();
        when(recallEventRepository.findById(eventId)).thenReturn(Optional.of(event));
        BusinessLink batchLink = new BusinessLink();
        batchLink.setTargetType("PRODUCTION_BATCH");
        batchLink.setTargetId(String.valueOf(BATCH_ID));
        when(linkArrayService.getOutboundLinks(FACTORY, "RECALL_EVENT", String.valueOf(eventId)))
                .thenReturn(List.of(batchLink));
        RecallAction ack = RecallAction.builder().actionType("CUSTOMER_REPLY")
                .executionNotes("{\"shipmentId\":\"delivery-1\"}").build();
        when(recallActionRepository.findByRecallEventIdOrderByCreatedAtAsc(eventId))
                .thenReturn(List.of(ack));
        when(returnOrderRepository.findByFactoryIdAndReturnTypeAndSourceOrderIdOrderByCreatedAtDesc(
                eq(FACTORY), eq(ReturnType.SALES_RETURN), eq("sales-order-1")))
                .thenReturn(List.of(returnOrder("rtn-disposed-" + eventId,
                        ReturnOrderStatus.COMPLETED, new BigDecimal("10"))));
        FinishedGoodsBatch returned = new FinishedGoodsBatch();
        returned.setId(returnedId);
        returned.setFactoryId(FACTORY);
        returned.setBatchNumber("RTN-RTN-1-1");
        returned.setProductTypeId("SKU-A");
        returned.setUnit("kg");
        returned.setProducedQuantity(BigDecimal.ZERO);
        returned.setShippedQuantity(BigDecimal.ZERO);
        returned.setReservedQuantity(BigDecimal.ZERO);
        returned.setStatus(FinishedGoodsBatch.Status.DEPLETED);
        when(finishedGoodsBatchRepository.findByFactoryIdOrderByCreatedAtDesc(eq(FACTORY), any()))
                .thenReturn(new PageImpl<>(List.of(returned)));
        source.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
        return returned;
    }

    private FinishedGoodsAdjustmentLog scrapLog(long id, String factoryId, String batchId,
                                                 String referenceType, BigDecimal before,
                                                 BigDecimal after) {
        return FinishedGoodsAdjustmentLog.builder()
                .id(id).factoryId(factoryId).batchId(batchId)
                .adjustmentQuantity(after.subtract(before))
                .beforeProduced(before).afterProduced(after)
                .reason("报损审批 [id=" + (6000 + id) + "] 类型: SCRAP")
                .referenceType(referenceType)
                .createdAt(LocalDateTime.of(2026, 10, 16, 13, 0))
                .build();
    }
}
