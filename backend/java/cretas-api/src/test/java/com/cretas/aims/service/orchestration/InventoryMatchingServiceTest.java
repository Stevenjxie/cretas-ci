package com.cretas.aims.service.orchestration;

import com.cretas.aims.dto.orchestration.StockCheckResult;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.factory.FactoryWarehouse.WarehouseType;
import com.cretas.aims.entity.factory.WarehouseCodes;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.enums.CustomerStockFulfillmentMode;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseDefaultRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.factory.WarehouseResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * D1 双仓流转 — InventoryMatchingService 单元测试 (2026-05-10 spec, PR #309 A1=A).
 *
 * <p>验证 D5 销售从 WH-LOG 出货语义:
 * <ol>
 *   <li>未指定来源仓 → 全部可售仓 (排除 WH-RD)；指定 → 只认该仓，与发货一致</li>
 *   <li>reserveStock 只用锁定的候选</li>
 *   <li>crossFactoryEnabled=true 仍仅 WH-LOG (D5 2026-05-11: 集团池但只总仓出货)</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("InventoryMatchingService D1 单元测试")
class InventoryMatchingServiceTest {

    @Mock
    private SalesOrderRepository salesOrderRepository;

    @Mock
    private FinishedGoodsBatchRepository finishedGoodsBatchRepository;

    @Mock
    private FactoryWarehouseRepository factoryWarehouseRepository;

    @Mock
    private FactoryWarehouseDefaultRepository factoryWarehouseDefaultRepository;

    @Mock
    private com.cretas.aims.service.inventory.FgReservationLedgerService reservationLedgerService;

    @Mock
    private com.cretas.aims.service.sales.SalesDeliveryBatchAllocationService deliveryAllocations;

    private WarehouseResolver warehouseResolver;

    private InventoryMatchingService service;

    private static final String FACTORY_ID = "F001";
    private static final String WH_LOG_ID = "wh-log-uuid-001";
    private static final String WH_FG_ID = "wh-fg-uuid-001";
    private static final String PRODUCT_TYPE_ID = "PT-001";

    @BeforeEach
    void setUp() {
        // Real WarehouseResolver wired to mock repos (no default-warehouse config → hardcoded fallback)
        warehouseResolver = new WarehouseResolver(factoryWarehouseRepository, factoryWarehouseDefaultRepository);

        // Use ReflectionTestUtils since Lombok @RequiredArgsConstructor builds the ctor
        service = new InventoryMatchingService(salesOrderRepository, finishedGoodsBatchRepository,
                warehouseResolver, reservationLedgerService, deliveryAllocations);
        ReflectionTestUtils.setField(service, "crossFactoryEnabled", false);

        FactoryWarehouse whLog = new FactoryWarehouse();
        whLog.setId(WH_LOG_ID);
        whLog.setFactoryId(FACTORY_ID);
        whLog.setCode(WarehouseCodes.WH_LOG);
        whLog.setType(WarehouseType.LOGISTICS);
        whLog.setIsActive(true);

        FactoryWarehouse whFg = warehouse(WH_FG_ID, WarehouseCodes.WH_FG);
        FactoryWarehouse whRd = warehouse("wh-rd-uuid-001", WarehouseCodes.WH_RD);
        Mockito.lenient().when(factoryWarehouseRepository.findByFactoryIdAndDeletedAtIsNullOrderByCodeAsc(FACTORY_ID))
                .thenReturn(List.of(whFg, whLog, whRd));
    }

    private static FactoryWarehouse warehouse(String id, String code) {
        FactoryWarehouse warehouse = new FactoryWarehouse();
        warehouse.setId(id);
        warehouse.setFactoryId(FACTORY_ID);
        warehouse.setCode(code);
        return warehouse;
    }

    private static FinishedGoodsBatch available(String id, String warehouseId, String quantity) {
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setId(id);
        batch.setProductTypeId(PRODUCT_TYPE_ID);
        batch.setWarehouseId(warehouseId);
        batch.setUnit("kg");
        batch.setProducedQuantity(new BigDecimal(quantity));
        batch.setShippedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(BigDecimal.ZERO);
        return batch;
    }

    @Test
    @DisplayName("checkAvailability: 未指定来源仓看全部可售仓，指定来源仓只看该仓")
    void checkAvailability_singleFactory_usesWarehouseFilter() {
        SalesOrderItem item = new SalesOrderItem();
        item.setProductTypeId(PRODUCT_TYPE_ID);
        item.setProductName("产品A");
        item.setUnit("kg");
        item.setQuantity(new BigDecimal("100"));
        item.setDeliveredQuantity(BigDecimal.ZERO);

        SalesOrder so = new SalesOrder();
        so.setId("SO-001");
        so.setFactoryId(FACTORY_ID);
        so.setItems(List.of(item));

        when(salesOrderRepository.findById("SO-001")).thenReturn(Optional.of(so));
        when(finishedGoodsBatchRepository.findReservationCandidates(
                FACTORY_ID, List.of(PRODUCT_TYPE_ID), java.util.Set.of(WH_FG_ID, WH_LOG_ID), false,
                WarehouseCodes.WH_LOG, "COMPANY", null, "SO-001"))
                .thenReturn(List.of(available("FG", WH_FG_ID, "90"), available("LOG", WH_LOG_ID, "60")));

        StockCheckResult result = service.checkAvailability(FACTORY_ID, "SO-001");

        assertTrue(result.isAllSatisfied(), "两仓合计 150 ≥ 100");
        item.setSourceWarehouseCode(WarehouseCodes.WH_LOG);
        when(finishedGoodsBatchRepository.findReservationCandidates(
                FACTORY_ID, List.of(PRODUCT_TYPE_ID), java.util.Set.of(WH_LOG_ID), false,
                WarehouseCodes.WH_LOG, "COMPANY", null, "SO-001"))
                .thenReturn(List.of(available("LOG", WH_LOG_ID, "60")));
        assertTrue(new BigDecimal("40").compareTo(service.checkAvailability(FACTORY_ID, "SO-001")
                .getLineItems().get(0).getShortfallQuantity()) == 0, "指定来源仓只认该仓");
    }

    @Test
    @DisplayName("checkAvailability: crossFactoryEnabled=true 跨工厂仍仅 WH-LOG (D5 集团池+总仓过滤)")
    void checkAvailability_crossFactoryEnabled_skipsWarehouseFilter() {
        ReflectionTestUtils.setField(service, "crossFactoryEnabled", true);

        SalesOrderItem item = new SalesOrderItem();
        item.setProductTypeId(PRODUCT_TYPE_ID);
        item.setProductName("产品A");
        item.setUnit("kg");
        item.setQuantity(new BigDecimal("100"));
        item.setDeliveredQuantity(BigDecimal.ZERO);

        SalesOrder so = new SalesOrder();
        so.setId("SO-002");
        so.setFactoryId(FACTORY_ID);
        so.setItems(List.of(item));

        when(salesOrderRepository.findById("SO-002")).thenReturn(Optional.of(so));
        when(finishedGoodsBatchRepository.findReservationCandidates(
                FACTORY_ID, List.of(PRODUCT_TYPE_ID), java.util.Set.of(), true,
                WarehouseCodes.WH_LOG, "COMPANY", null, "SO-002"))
                .thenReturn(List.of(available("GROUP", "any", "200")));

        StockCheckResult result = service.checkAvailability(FACTORY_ID, "SO-002");
        assertTrue(result.isAllSatisfied());
        assertEquals(0, new BigDecimal("200").compareTo(result.getLineItems().get(0).getAvailableQuantity()));
        item.setUnit(null);
        assertFalse(service.checkAvailability(FACTORY_ID, "SO-002").isAllSatisfied(), "单位未知时不可直接累加");
        item.setUnit("kg");
        item.setQuantity(new BigDecimal("201"));
        assertFalse(service.checkAvailability(FACTORY_ID, "SO-002").isAllSatisfied());
    }

    @Test
    @DisplayName("reserveStock: 只在锁定的候选批次上预留")
    void reserveStock_singleFactory_usesWarehouseFilter() {
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setId("FGB-001");
        batch.setBatchNumber("FGB-2026-001");
        batch.setProductTypeId(PRODUCT_TYPE_ID);
        batch.setProducedQuantity(new BigDecimal("100"));
        batch.setShippedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(BigDecimal.ZERO);
        batch.setWarehouseId(WH_LOG_ID);

        SalesOrderItem item = new SalesOrderItem();
        item.setProductTypeId(PRODUCT_TYPE_ID);
        item.setQuantity(new BigDecimal("50"));
        item.setDeliveredQuantity(BigDecimal.ZERO);
        SalesOrder order = new SalesOrder();
        order.setId("SO-LOCK");
        order.setFactoryId(FACTORY_ID);
        order.setItems(List.of(item));
        when(finishedGoodsBatchRepository.lockReservationCandidates(
                FACTORY_ID, List.of(PRODUCT_TYPE_ID), java.util.Set.of(WH_FG_ID, WH_LOG_ID), false,
                WarehouseCodes.WH_LOG, "COMPANY", null, "SO-LOCK")).thenReturn(List.of(batch));

        var locked = service.lockReservationCandidates(order);
        service.reserveStock(FACTORY_ID, "SO-LOCK", null, PRODUCT_TYPE_ID, new BigDecimal("50"),
                locked.get("null"));

        verify(reservationLedgerService).reserve(FACTORY_ID, "SO-LOCK", null, batch, new BigDecimal("50"));
        // 预留只用锁定的候选, 不再另查一遍没锁的批次
        verify(finishedGoodsBatchRepository, never())
                .findAvailableBatchesByWarehouse(anyString(), anyString(), anyString());
        verify(finishedGoodsBatchRepository, never())
                .findAvailableBatches(anyString(), anyString());
    }

    @Test
    @DisplayName("PRESTOCKED 客户订单只检查并预留同客户未绑定订单的成品")
    void prestockedCustomerOrder_usesUnassignedCustomerOwnedFinishedGoods() {
        SalesOrderItem item = new SalesOrderItem();
        item.setId(99L);
        item.setProductTypeId(PRODUCT_TYPE_ID);
        item.setProductName("客户预生产产品");
        item.setQuantity(new BigDecimal("20"));
        item.setDeliveredQuantity(BigDecimal.ZERO);
        item.setUnit("kg");

        SalesOrder order = new SalesOrder();
        order.setId("SO-PRESTOCKED");
        order.setFactoryId(FACTORY_ID);
        order.setCustomerId("CUSTOMER-1");
        order.setCustomerStockFulfillmentMode(CustomerStockFulfillmentMode.PRESTOCKED);
        order.setItems(List.of(item));

        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setWarehouseId(WH_FG_ID);
        batch.setId("FG-CUSTOMER-1");
        batch.setFactoryId(FACTORY_ID);
        batch.setBatchNumber("FG-CUSTOMER-1");
        batch.setProductTypeId(PRODUCT_TYPE_ID);
        batch.setProducedQuantity(new BigDecimal("25"));
        batch.setShippedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(BigDecimal.ZERO);
        batch.setUnit("kg");

        when(salesOrderRepository.findById("SO-PRESTOCKED")).thenReturn(Optional.of(order));
        when(finishedGoodsBatchRepository.findReservationCandidates(
                FACTORY_ID, List.of(PRODUCT_TYPE_ID), java.util.Set.of(WH_FG_ID, WH_LOG_ID), false,
                WarehouseCodes.WH_LOG, "PRESTOCKED", "CUSTOMER-1", "SO-PRESTOCKED")).thenReturn(List.of(batch));

        StockCheckResult result = service.checkAvailability(FACTORY_ID, "SO-PRESTOCKED");
        assertTrue(result.isAllSatisfied());

        service.reserveStock(
                FACTORY_ID, "SO-PRESTOCKED", "99", PRODUCT_TYPE_ID, new BigDecimal("20"), List.of(batch));

        verify(reservationLedgerService).reserve(
                FACTORY_ID, "SO-PRESTOCKED", "99", batch, new BigDecimal("20"));
        verify(finishedGoodsBatchRepository, never())
                .findAvailableBatchesByWarehouse(anyString(), anyString(), anyString());
    }
}
