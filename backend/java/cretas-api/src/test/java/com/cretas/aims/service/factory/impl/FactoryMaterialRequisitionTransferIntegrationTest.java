package com.cretas.aims.service.factory.impl;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.factory.FactoryMaterialRequisition;
import com.cretas.aims.entity.factory.FactoryMaterialRequisition.Status;
import com.cretas.aims.entity.factory.FactoryMaterialRequisitionItem;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.production.ProductionMaterialReturn;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.factory.FactoryMaterialRequisitionItemRepository;
import com.cretas.aims.repository.factory.FactoryMaterialRequisitionRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.production.ProductionMaterialReturnRepository;
import com.cretas.aims.service.inventory.TransferService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("FactoryMaterialRequisition transfer (physical WH-LOG→WH-WKS move) and returns")
class FactoryMaterialRequisitionTransferIntegrationTest {

    private static final String FACTORY_ID = "F001";
    private static final String MR_ID = "mr-001";
    private static final String PLAN_ID = "plan-001";
    private static final String WH_LOGISTICS = "wh-logistics";
    private static final String WH_WORKSHOP = "wh-workshop";
    private static final Long OPERATOR = 99L;

    @Mock
    private FactoryMaterialRequisitionRepository repository;
    @Mock
    private FactoryMaterialRequisitionItemRepository itemRepository;
    @Mock
    private ProductionPlanRepository productionPlanRepository;
    @Mock
    private BomRecipeItemRepository bomItemRepository;
    @Mock
    private TransferService transferService;
    @Mock
    private FactoryWarehouseRepository warehouseRepository;
    @Mock
    private MaterialBatchRepository materialBatchRepository;
    @Mock
    private MaterialConsumptionRepository materialConsumptionRepository;
    @Mock
    private ProductionMaterialReturnRepository productionMaterialReturnRepository;
    @Mock
    private RawMaterialTypeRepository rawMaterialTypeRepository;

    @InjectMocks
    private FactoryMaterialRequisitionServiceImpl service;

    /** Simulated persistent batch store so we can assert both-warehouse quantities after a move. */
    private final Map<String, MaterialBatch> batchStore = new HashMap<>();

    @BeforeEach
    void setup() {
        // 排查 C3: cancel / transferToFactory 改成加行锁读 (findByIdAndFactoryIdForUpdate); 桩照非锁版本作答
        org.mockito.Mockito.lenient().when(repository.findByIdAndFactoryIdForUpdate(
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> repository.findByIdAndFactoryIdAndDeletedAtIsNull(inv.getArgument(0), inv.getArgument(1)));
        batchStore.clear();
        ProductionPlan companyPlan = new ProductionPlan();
        companyPlan.setId(PLAN_ID);
        companyPlan.setFactoryId(FACTORY_ID);
        lenient().when(productionPlanRepository.findByIdAndFactoryIdForUpdate(PLAN_ID, FACTORY_ID))
                .thenAnswer(inv -> productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID));
        lenient().when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(companyPlan));
        InternalTransfer stubTransfer = new InternalTransfer();
        stubTransfer.setId("tr-stub-1");
        lenient().when(transferService.createTransfer(any(), any(), any())).thenReturn(stubTransfer);
        lenient().when(materialBatchRepository.findByIdAndFactoryIdForUpdate(any(), eq(FACTORY_ID)))
                .thenAnswer(inv -> Optional.ofNullable(batchStore.get(inv.getArgument(0, String.class))));
        lenient().when(materialBatchRepository.save(any())).thenAnswer(inv -> {
            MaterialBatch b = inv.getArgument(0);
            batchStore.put(b.getId(), b);
            return b;
        });
        lenient().when(materialConsumptionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(productionMaterialReturnRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        // 注意: @InjectMocks 只做构造器注入（@RequiredArgsConstructor 的 final 字段），
        // 不会再做字段注入 —— rawMaterialTypeRepository 是 @Autowired(required=false) 非-final
        // 字段，必须手动回填，否则 @Mock 定义了也不会被接上。
        ReflectionTestUtils.setField(service, "rawMaterialTypeRepository", rawMaterialTypeRepository);
    }

    // ==================== transferToFactory: physical move ====================

    @Test
    @DisplayName("transferToFactory relocates picked stock: WH-LOG down, WH-WKS batch created, valid enum")
    void transferToFactory_movesStockToWorkshop() {
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50"));
        batchStore.put("batch-2", batch("batch-2", "MAT-002", WH_LOGISTICS, "5.00", "0.00", "2.00"));

        FactoryMaterialRequisition mr = buildMrInPicking();
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR);
        verify(productionPlanRepository).findByIdAndFactoryIdForUpdate(PLAN_ID, FACTORY_ID);

        // status + issued
        assertEquals(Status.TRANSFERRED, mr.getStatus());
        assertEquals(new BigDecimal("10.00"), mr.getItems().get(0).getIssuedQty());

        // WH-LOG source deducted by moved qty
        assertEquals(new BigDecimal("10.00"), batchStore.get("batch-1").getUsedQuantity());
        assertEquals(new BigDecimal("0.00"), batchStore.get("batch-1").getCurrentQuantity());
        assertEquals(MaterialBatchStatus.DEPLETED, batchStore.get("batch-1").getStatus());
        assertEquals(new BigDecimal("0.50"), batchStore.get("batch-2").getUsedQuantity());

        // A new WH-WKS batch exists for each material, price/unit preserved
        MaterialBatch wks1 = findWorkshopBatch("MAT-001");
        assertNotNull(wks1, "workshop batch for MAT-001 must be created");
        assertEquals(WH_WORKSHOP, wks1.getWarehouseId());
        assertEquals(new BigDecimal("10.00"), wks1.getReceiptQuantity());
        assertEquals(new BigDecimal("10.00"), wks1.getCurrentQuantity());
        assertEquals(new BigDecimal("3.50"), wks1.getUnitPrice());
        assertEquals("kg", wks1.getQuantityUnit());
        MaterialBatch wks2 = findWorkshopBatch("MAT-002");
        assertNotNull(wks2);
        assertEquals(new BigDecimal("0.50"), wks2.getReceiptQuantity());

        // workshopBatchId recorded on the item batch rows (for reversal)
        Object recorded = mr.getItems().get(0).getBatchNumbers().get(0).get("workshopBatchId");
        assertNotNull(recorded);
        assertEquals(wks1.getId(), recorded);

        // 🔒🔒 bug #3 双扣防呆: 领料只做物理迁移, 绝不再创建一张可被仓管「走完」的备料调出 InternalTransfer.
        // 若创建 DRAFT transfer, 仓管 提交→审批→发货 会二次 deductSourceInventory (FEFO 扣真实库存) +
        // 签收再建生产仓批次 = 原料双扣 + 生产仓重复批次, 全程 HTTP 200 零拦截 (#1177 后被触发).
        verify(transferService, never()).createTransfer(any(), any(), any());
        assertNull(mr.getOutboundTransferId(), "领料迁移不得留下可走完的备料调出单");
        // 源仓恰好扣一次 (batch-1 used=10, 上方已断言), 生产仓 MAT-001 恰好一张新批次 — 无重复入库
        long mat001WorkshopBatches = batchStore.values().stream()
                .filter(b -> WH_WORKSHOP.equals(b.getWarehouseId()))
                .filter(b -> "MAT-001".equals(b.getMaterialTypeId()))
                .count();
        assertEquals(1L, mat001WorkshopBatches, "MAT-001 生产仓批次必须恰好一张 (无重复入库)");
    }

    @Test
    @DisplayName("customer inventory production picks only unassigned stock for the same customer and preserves ownership")
    void transferToFactory_customerInventoryPreservesOwnership() {
        MaterialBatch source1 = customerBatch(
                batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50"),
                "CUSTOMER-1", null);
        MaterialBatch source2 = customerBatch(
                batch("batch-2", "MAT-002", WH_LOGISTICS, "5.00", "0.00", "2.00"),
                "CUSTOMER-1", null);
        batchStore.put(source1.getId(), source1);
        batchStore.put(source2.getId(), source2);

        FactoryMaterialRequisition mr = buildMrInPicking();
        mr.getItems().forEach(item -> item.setBatchNumbers(new ArrayList<>()));
        ProductionPlan plan = customerInventoryPlan("CUSTOMER-1");
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID))
                .thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(materialBatchRepository.findAvailableUnassignedCustomerOwnedBatchesFEFOByWarehouseForUpdate(
                FACTORY_ID, "MAT-001", WH_LOGISTICS, "CUSTOMER-1"))
                .thenReturn(List.of(source1));
        when(materialBatchRepository.findAvailableUnassignedCustomerOwnedBatchesFEFOByWarehouseForUpdate(
                FACTORY_ID, "MAT-002", WH_LOGISTICS, "CUSTOMER-1"))
                .thenReturn(List.of(source2));

        service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR);

        MaterialBatch workshop1 = findWorkshopBatch("MAT-001");
        assertNotNull(workshop1);
        assertEquals(InventoryOwnership.CUSTOMER_OWNED, workshop1.getOwnership());
        assertEquals("CUSTOMER-1", workshop1.getOwnerCustomerId());
        assertNull(workshop1.getSourceSalesOrderId());
        assertNull(workshop1.getSourceSalesOrderItemId());
        assertEquals(WH_WORKSHOP, workshop1.getWarehouseId());
        verify(materialBatchRepository, never())
                .findAvailableBatchesFEFOByWarehouse(FACTORY_ID, "MAT-001", WH_LOGISTICS);
        verify(materialBatchRepository, never())
                .findAvailableBatchesFEFO(FACTORY_ID, "MAT-001");
    }

    @Test
    @DisplayName("🔒 阳性对照 (真实产品入口): 来料加工计划下辅料/包材领料改用工厂自有库存, 调拨成功")
    void transferToFactory_tollProcessingPlanUsesCompanyStockForAuxiliaryAndPackaging() {
        // MAT-001=辅料(冰水), MAT-002=包材(L1纸箱) —— 与 LIUSHANMEN PLAN-1788280683352-34F8CD82 实例同形。
        RawMaterialType auxiliary = new RawMaterialType();
        auxiliary.setId("MAT-001");
        auxiliary.setFactoryId(FACTORY_ID);
        auxiliary.setCategory("辅料"); // setCategory 会连带算出 mainCategory=辅料, 与生产回填口径一致
        when(rawMaterialTypeRepository.findByIdAndFactoryId("MAT-001", FACTORY_ID))
                .thenReturn(Optional.of(auxiliary));
        RawMaterialType packaging = new RawMaterialType();
        packaging.setId("MAT-002");
        packaging.setFactoryId(FACTORY_ID);
        packaging.setCategory("包材");
        when(rawMaterialTypeRepository.findByIdAndFactoryId("MAT-002", FACTORY_ID))
                .thenReturn(Optional.of(packaging));

        // 源批次是工厂自有库存 (COMPANY_OWNED, batch() 默认值) —— 阳性对照的关键: 不伪装成客供。
        MaterialBatch companySource1 = batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50");
        MaterialBatch companySource2 = batch("batch-2", "MAT-002", WH_LOGISTICS, "5.00", "0.00", "2.00");
        batchStore.put(companySource1.getId(), companySource1);
        batchStore.put(companySource2.getId(), companySource2);

        FactoryMaterialRequisition mr = buildMrInPicking();
        mr.getItems().forEach(item -> item.setBatchNumbers(new ArrayList<>())); // 触发自动分批, 走 findEligibleSourceBatches
        ProductionPlan plan = customerInventoryPlan("CUSTOMER-1"); // 来料加工: 客户供主料, 计划仍是 CUSTOMER_SUPPLIED
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID))
                .thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(materialBatchRepository.findAvailableBatchesFEFOByWarehouse(FACTORY_ID, "MAT-001", WH_LOGISTICS))
                .thenReturn(List.of(companySource1));
        when(materialBatchRepository.findAvailableBatchesFEFOByWarehouse(FACTORY_ID, "MAT-002", WH_LOGISTICS))
                .thenReturn(List.of(companySource2));

        // 修复前: 这里会抛 PRODUCTION_REQUISITION_TRANSFER_INSUFFICIENT_STOCK
        // ("原料仓可用库存不足以领出 …") —— candidate set 为空, 不是真的库存不足。
        service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR);

        MaterialBatch workshop1 = findWorkshopBatch("MAT-001");
        assertNotNull(workshop1, "辅料调拨必须成功产出生产仓批次");
        assertEquals(InventoryOwnership.COMPANY_OWNED, workshop1.getOwnership(), "工厂自有库存搬仓后仍是工厂自有");
        assertEquals(WH_WORKSHOP, workshop1.getWarehouseId());

        MaterialBatch workshop2 = findWorkshopBatch("MAT-002");
        assertNotNull(workshop2, "包材调拨必须成功产出生产仓批次");
        assertEquals(InventoryOwnership.COMPANY_OWNED, workshop2.getOwnership());

        assertEquals(Status.TRANSFERRED, mr.getStatus());
    }

    @Test
    @DisplayName("customer inventory production rejects an explicitly supplied batch owned by another customer")
    void transferToFactory_customerInventoryRejectsOtherCustomerBatch() {
        // 🔒 显式钉死 MAT-001 大类=原料(RAW) —— 证明「辅料/包材可用工厂自有库存」这条放宽
        // 完全不影响 RAW 的严格路径 (不依赖 rawMaterialTypeRepository 未打桩时的默认 null)。
        RawMaterialType raw = new RawMaterialType();
        raw.setId("MAT-001");
        raw.setFactoryId(FACTORY_ID);
        raw.setCategory("原料");
        lenient().when(rawMaterialTypeRepository.findByIdAndFactoryId("MAT-001", FACTORY_ID))
                .thenReturn(Optional.of(raw));

        MaterialBatch wrongCustomer = customerBatch(
                batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50"),
                "CUSTOMER-2", null);
        batchStore.put(wrongCustomer.getId(), wrongCustomer);
        batchStore.put("batch-2", customerBatch(
                batch("batch-2", "MAT-002", WH_LOGISTICS, "5.00", "0.00", "2.00"),
                "CUSTOMER-1", null));
        FactoryMaterialRequisition mr = buildMrInPicking();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(customerInventoryPlan("CUSTOMER-1")));
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID))
                .thenReturn(Optional.of(mr));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR));

        assertEquals("CUSTOMER_SUPPLIED_MATERIAL_SCOPE_MISMATCH", error.getErrorCode());
        verify(repository, never()).save(any());
        assertNull(findWorkshopBatch("MAT-001"));
    }

    @Test
    @DisplayName("customer inventory production rejects stock already bound to a sales order")
    void transferToFactory_customerInventoryRejectsSalesOrderBoundBatch() {
        MaterialBatch bound = customerBatch(
                batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50"),
                "CUSTOMER-1", "SO-OTHER");
        batchStore.put(bound.getId(), bound);
        batchStore.put("batch-2", customerBatch(
                batch("batch-2", "MAT-002", WH_LOGISTICS, "5.00", "0.00", "2.00"),
                "CUSTOMER-1", null));
        FactoryMaterialRequisition mr = buildMrInPicking();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(customerInventoryPlan("CUSTOMER-1")));
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID))
                .thenReturn(Optional.of(mr));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR));

        assertEquals("CUSTOMER_SUPPLIED_MATERIAL_SCOPE_MISMATCH", error.getErrorCode());
        verify(repository, never()).save(any());
        assertNull(findWorkshopBatch("MAT-001"));
    }

    @Test
    @DisplayName("transferToFactory is idempotent: re-move skips rows already carrying workshopBatchId")
    void transferToFactory_idempotentOnAlreadyMovedRows() {
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "10.00", "3.50"));
        batchStore.put("batch-2", batch("batch-2", "MAT-002", WH_LOGISTICS, "5.00", "0.00", "2.00"));
        MaterialBatch existingWks = batch("wks-existing", "MAT-001", WH_WORKSHOP, "10.00", "0.00", "3.50");
        batchStore.put("wks-existing", existingWks);

        FactoryMaterialRequisition mr = buildMrInPicking();
        // it-1 already moved (row carries workshopBatchId)
        Map<String, Object> movedRow = new LinkedHashMap<>();
        movedRow.put("batchId", "batch-1");
        movedRow.put("qty", "10.00");
        movedRow.put("workshopBatchId", "wks-existing");
        mr.getItems().get(0).setBatchNumbers(new ArrayList<>(List.of(movedRow)));
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR);

        // batch-1 must NOT be deducted again (still fully used = 10, no double move)
        assertEquals(new BigDecimal("10.00"), batchStore.get("batch-1").getUsedQuantity());
        // it-2 still moved normally
        assertEquals(new BigDecimal("0.50"), batchStore.get("batch-2").getUsedQuantity());
        assertEquals("wks-existing", mr.getItems().get(0).getBatchNumbers().get(0).get("workshopBatchId"));
    }

    @Test
    @DisplayName("transferToFactory blocks when source stock is insufficient (honest, no partial move)")
    void transferToFactory_insufficientStock_blocks() {
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "9.00", "3.50")); // avail 1 < 10
        batchStore.put("batch-2", batch("batch-2", "MAT-002", WH_LOGISTICS, "5.00", "0.00", "2.00"));
        FactoryMaterialRequisition mr = buildMrInPicking();
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR));
        assertTrue(ex.getMessage().contains("不足"));
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("交接单 11-11 二.1: 来源批次是不良品 / 质检中 → 409, 不新建可用的生产仓批次, 来源库存不动")
    void transferToFactory_blockedSourceBatch_blocks() {
        for (com.cretas.aims.entity.enums.MaterialBatchStatus st : new com.cretas.aims.entity.enums.MaterialBatchStatus[]{
                com.cretas.aims.entity.enums.MaterialBatchStatus.DEFECTIVE,
                com.cretas.aims.entity.enums.MaterialBatchStatus.INSPECTING}) {
            MaterialBatch bad = batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50");
            bad.setStatus(st);
            batchStore.put("batch-1", bad);
            batchStore.put("batch-2", batch("batch-2", "MAT-002", WH_LOGISTICS, "5.00", "0.00", "2.00"));
            FactoryMaterialRequisition mr = buildMrInPicking();
            when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));

            BusinessException ex = assertThrows(BusinessException.class,
                    () -> service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR), st.name());
            assertEquals("PRODUCTION_REQUISITION_BATCH_NOT_USABLE", ex.getErrorCode(), st.name());
            assertTrue(ex.getMessage().contains(st.getDisplayName()), ex.getMessage());
            assertEquals(st, bad.getStatus());
            assertEquals(0, bad.getUsedQuantity().compareTo(java.math.BigDecimal.ZERO), "来源库存不动");
            assertNull(findWorkshopBatch("MAT-001"), "不能新建生产仓批次");
        }
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("transferToFactory blocks (no false success) when picking was never confirmed")
    void transferToFactory_withoutConfirmedPicking_blocks() {
        FactoryMaterialRequisition mr = buildMrInPicking();
        // 仓管跳过「确认领料」直接点调拨: picked_qty 全为 null
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            it.setPickedQty(null);
            it.setBatchNumbers(new ArrayList<>());
        }
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR));
        assertTrue(ex.getMessage().contains("确认领料"), "message must tell 仓管 to confirm picking first");
        // no state change, no phantom success
        assertEquals(Status.PICKING, mr.getStatus());
        verify(repository, never()).save(any());
        verify(transferService, never()).createTransfer(any(), any(), any());
    }

    /**
     * Sheet 第 45 行的下游守卫。generateFromPlan 现在对「BOM 只登记配方资格、没有参考用量」的行
     * 留 {@code requiredQty=null} 而不是拦单 —— 拦单指向的「去 BOM 填标准用量」在产品上不存在。
     *
     * <p>放开之后短料风险落在这里: 上面的 {@code anyPicked} 是 <b>anyMatch</b>, 只要有一行填了
     * 就放行; 而没填的那行 {@code issuedQty=null} 会被 autoAllocate/relocate 两个循环整个 skip ——
     * 料没搬, 状态却推到 TRANSFERRED 返 200。有参考用量的行至少能在打印单上看出漏了多少,
     * 待定行连对照数字都没有, 只能 loud-block。
     */
    @Test
    @DisplayName("Sheet 第45行: 用量待定的行没录实际领用就调拨 → 指名那味料拦下, 不静默漏搬")
    void transferToFactory_pendingQtyRowNotPicked_blocksNamingTheMaterial() {
        // 关键: 库存备齐 —— 这样「没有守卫」时整笔调拨会**成功**而不是因缺批次报错,
        // 变异检验才能证明守卫拦下的是真会发生的静默漏搬, 而不是撞上别的报错。
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50"));
        batchStore.put("batch-2", batch("batch-2", "MAT-002", WH_LOGISTICS, "5.00", "0.00", "2.00"));

        FactoryMaterialRequisition mr = buildMrInPicking();
        // it-1 是正常行 (有参考用量, 仓管也录了); it-2 是「用量待定」行且仓管漏录。
        mr.getItems().get(0).setRequiredQty(new BigDecimal("10.00"));
        mr.getItems().get(1).setRequiredQty(null);
        mr.getItems().get(1).setPickedQty(null);
        mr.getItems().get(1).setBatchNumbers(new ArrayList<>());
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR));

        assertEquals(Integer.valueOf(409), ex.getCode());
        assertTrue(ex.getMessage().contains("Material B"),
                "必须指名是哪一味料漏录, 否则仓管无从下手; 实际: " + ex.getMessage());
        assertFalse(ex.getMessage().contains("Material A"),
                "已录数量的行不该被点名; 实际: " + ex.getMessage());
        // 不是「没确认领料」那条 —— 那条是全表都没录, 这条是漏了待定的那几行
        assertFalse(ex.getMessage().contains("尚未确认领料数量"));
        assertEquals(Status.PICKING, mr.getStatus(), "拦下就不能改状态");
        verify(repository, never()).save(any());
        verify(transferService, never()).createTransfer(any(), any(), any());
    }

    @Test
    @DisplayName("Sheet 第45行: 用量待定的行录了实际领用 → 照常调拨")
    void transferToFactory_pendingQtyRowPicked_proceeds() {
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50"));
        batchStore.put("batch-2", batch("batch-2", "MAT-002", WH_LOGISTICS, "5.00", "0.00", "2.00"));

        FactoryMaterialRequisition mr = buildMrInPicking();
        mr.getItems().get(1).setRequiredQty(null);   // 待定, 但仓管称重录了 0.50
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR);

        assertEquals(new BigDecimal("0.50"), mr.getItems().get(1).getIssuedQty(),
                "待定行录的数量必须真的发出去");

        assertEquals(Status.TRANSFERRED, mr.getStatus(),
                "待定行只要录了数量就该照常走完 —— 守卫拦的是漏录, 不是「待定」本身");
    }

    /**
     * 🔴 2026-09-02 owner 卡点 (#469 追加, 与前端 list.vue submitConfirm 的 missingPending
     * 同一套语义, ⛔ 两侧不许各自演化):
     *
     * <pre>
     *   null / 未设置 → 我不知道领了多少 → 仍然 loud-block (见上面
     *                    transferToFactory_pendingQtyRowNotPicked_blocksNamingTheMaterial,
     *                    那条就是这条的阴性对照 —— 同一个错误码, 未受此次改动影响)
     *   0             → 这次一个都不领, 是明确的事实, 不是「不知道」→ 放行,
     *                    issuedQty 记为字面 0 (不是 null, 不是被吞掉/跳过)
     *   > 0           → 正常领用, 照旧 (Material A 同单出现, 作阳性对照)
     * </pre>
     *
     * LIUSHANMEN 现场 7 味辅料 + L1 纸箱库存全是 0, 修复前旧判据
     * ({@code pickedQty == null || <= 0}) 把这一行也当成"漏录"拒收, 卡在调拨这一步 ——
     * 前端 missingPending 那道闸放行之后, 用户点得下去调拨, 这里又拒一次, 整段演示不了。
     */
    @Test
    @DisplayName("Sheet 第45行 + #469: 用量待定的行显式录了 0 (这次一个都不领) → 放行, 记为字面 0")
    void transferToFactory_pendingQtyRowExplicitZero_proceedsAndRecordsLiteralZero() {
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50"));

        FactoryMaterialRequisition mr = buildMrInPicking();
        // it-1 (Material A) 正常领用, 作阳性对照; it-2 (Material B) 是「用量待定」行,
        // 仓管如实称重录了 0 —— 这次一个都不领, 不是没填。
        mr.getItems().get(1).setRequiredQty(null);
        mr.getItems().get(1).setPickedQty(new BigDecimal("0.00"));
        mr.getItems().get(1).setBatchNumbers(new ArrayList<>()); // 没领 = 没有批次可选
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR);

        // 判据 1: 调拨成功, 不再被 PRODUCTION_REQUISITION_PENDING_QTY_NOT_PICKED 拒收
        assertEquals(Status.TRANSFERRED, mr.getStatus(),
                "显式录 0 是「这次不领」的明确事实, 不该被当成「漏录」拦下");

        // issuedQty 必须是字面 0 (而不是 null / 未设置) —— 这就是「记为本次未领」的持久化留痕:
        // 与"待定行没录"(issuedQty=null, 上面那条测试)在存量上分得清清楚楚。
        BigDecimal it2Issued = mr.getItems().get(1).getIssuedQty();
        assertNotNull(it2Issued, "0 必须被记成字面 0, 不能退化成 null (那就和「没填」分不清了)");
        assertEquals(0, it2Issued.compareTo(BigDecimal.ZERO), "issuedQty 必须真的是 0");

        // 明确跳过: 这一行不该产生任何生产仓批次或库存移动 (0 无料可搬)
        assertNull(findWorkshopBatch("MAT-002"), "0 的行不该凭空搬出一批库存");
        verify(materialBatchRepository, never())
                .findAvailableBatchesFEFOByWarehouse(eq(FACTORY_ID), eq("MAT-002"), any());

        // 阳性对照: 同单里正常领用的 Material A 完全不受影响, 照常搬到生产仓
        assertEquals(new BigDecimal("10.00"), mr.getItems().get(0).getIssuedQty());
        MaterialBatch wks1 = findWorkshopBatch("MAT-001");
        assertNotNull(wks1, "正常领用的行不该被这次改动连带影响");
        assertEquals(new BigDecimal("10.00"), wks1.getReceiptQuantity());
    }

    @Test
    @DisplayName("transferToFactory auto-allocates batches (FEFO) when 仓管 only entered picked qty, then moves stock")
    void transferToFactory_autoAllocatesBatchesWhenMissing_movesStock() {
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50"));
        batchStore.put("batch-2", batch("batch-2", "MAT-002", WH_LOGISTICS, "5.00", "0.00", "2.00"));

        FactoryMaterialRequisition mr = buildMrInPicking();
        // confirm-picking 只录了数量 (picked_qty 已存在), 未选批次 → batch_numbers 空
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            it.setBatchNumbers(new ArrayList<>());
        }
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        // 系统按 FEFO 从原料仓自动分配领料批次
        when(materialBatchRepository.findAvailableBatchesFEFOByWarehouse(FACTORY_ID, "MAT-001", WH_LOGISTICS))
                .thenReturn(List.of(batchStore.get("batch-1")));
        when(materialBatchRepository.findAvailableBatchesFEFOByWarehouse(FACTORY_ID, "MAT-002", WH_LOGISTICS))
                .thenReturn(List.of(batchStore.get("batch-2")));

        service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR);

        assertEquals(Status.TRANSFERRED, mr.getStatus());
        // WH-LOG source deducted (auto-picked batch划出)
        assertEquals(new BigDecimal("10.00"), batchStore.get("batch-1").getUsedQuantity());
        assertEquals(MaterialBatchStatus.DEPLETED, batchStore.get("batch-1").getStatus());
        assertEquals(new BigDecimal("0.50"), batchStore.get("batch-2").getUsedQuantity());
        // WH-WKS batch created for the auto-allocated material
        MaterialBatch wks1 = findWorkshopBatch("MAT-001");
        assertNotNull(wks1, "workshop batch created from auto-allocated picking");
        assertEquals(WH_WORKSHOP, wks1.getWarehouseId());
        assertEquals(new BigDecimal("10.00"), wks1.getReceiptQuantity());
        // the auto-allocated batchId is recorded on the item rows (for downstream reversal)
        assertEquals("batch-1", mr.getItems().get(0).getBatchNumbers().get(0).get("batchId"));
        assertNotNull(mr.getItems().get(0).getBatchNumbers().get(0).get("workshopBatchId"));
    }

    @Test
    @DisplayName("transferToFactory auto-allocation blocks honestly when raw stock cannot cover picked qty")
    void transferToFactory_autoAllocationInsufficient_blocks() {
        // only 3 available for MAT-001 but picked 10
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "7.00", "3.50"));
        FactoryMaterialRequisition mr = buildMrInPicking();
        for (FactoryMaterialRequisitionItem it : mr.getItems()) {
            it.setBatchNumbers(new ArrayList<>());
        }
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(materialBatchRepository.findAvailableBatchesFEFOByWarehouse(FACTORY_ID, "MAT-001", WH_LOGISTICS))
                .thenReturn(List.of(batchStore.get("batch-1")));
        lenient().when(materialBatchRepository.findAvailableBatchesFEFO(FACTORY_ID, "MAT-001"))
                .thenReturn(List.of(batchStore.get("batch-1")));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR));
        assertTrue(ex.getMessage().contains("不足"));
        verify(repository, never()).save(any());
    }

    // ==================== 缺陷 47 (owner 2026-09-02 裁定「它没有所谓的库存一说」): 自备料 ====================

    /**
     * 阳性对照: 自备料 (冰水) 在需求单上是「待定行」(requiredQty=null, pickedQty=null, 无批次),
     * 库存零 (batchStore 里根本没有 MAT-002 的批次) —— 修复前这个形状必定撞两道墙:
     * ① transferToFactory 的 unpickedPendingRows (待定行没录数量, "确认领料"拦下)
     * ② 就算①放过, autoAllocatePickedBatchesIfMissing 也会因为查不到批次报「库存不足」
     * 缺陷 47 要求两道墙都不出现: 调拨照常成功, 且这一行完全不产生批次查找/库存消耗。
     */
    @Test
    @DisplayName("缺陷 47 阳性对照: 自备料(冰水) 待定+零库存 → 调拨照常成功, 不查库存不产生消耗")
    void transferToFactory_selfSuppliedRow_skipsStockAndBlank() {
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50"));
        // MAT-002 (冰水) 故意不放入 batchStore —— 库存为 0, 证明确实没有被查找过。

        RawMaterialType iceWater = new RawMaterialType();
        iceWater.setId("MAT-002");
        iceWater.setFactoryId(FACTORY_ID);
        iceWater.setCategory("辅料");
        iceWater.setSelfSupplied(true);
        lenient().when(rawMaterialTypeRepository.findByIdAndFactoryId("MAT-002", FACTORY_ID))
                .thenReturn(Optional.of(iceWater));

        FactoryMaterialRequisition mr = buildMrInPicking();
        // it-2 (Material B / MAT-002) 是自备料的配方提醒行: 没有需求量参考, 仓管留空未称重,
        // 也没有批次(自备料压根不需要批次)。
        mr.getItems().get(1).setSelfSupplied(true);
        mr.getItems().get(1).setRequiredQty(null);
        mr.getItems().get(1).setPickedQty(null);
        mr.getItems().get(1).setBatchNumbers(new ArrayList<>());
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR);

        assertEquals(Status.TRANSFERRED, mr.getStatus(),
                "自备料留空不该被 unpickedPendingRows 拦下 (「没有库存一说」不是「漏录」)");

        // 判据: 自备料这一行完全没有产生批次查找/库存消耗 (material_consumptions / batch used 不变)。
        assertNull(findWorkshopBatch("MAT-002"), "自备料不该凭空搬出一批生产仓库存");
        verify(materialBatchRepository, never())
                .findAvailableBatchesFEFOByWarehouse(eq(FACTORY_ID), eq("MAT-002"), any());
        verify(materialBatchRepository, never())
                .findAvailableBatchesFEFO(eq(FACTORY_ID), eq("MAT-002"));

        // 阳性对照: 同单里正常物料 (MAT-001) 完全不受影响, 照常搬到生产仓 —— 证明自备料标记
        // 不会「泄漏」到别的行 (只在这一条 materialTypeId 上生效)。
        assertEquals(new BigDecimal("10.00"), mr.getItems().get(0).getIssuedQty());
        MaterialBatch wks1 = findWorkshopBatch("MAT-001");
        assertNotNull(wks1, "同单里的正常物料不该被自备料标记连带影响");
        assertEquals(new BigDecimal("10.00"), wks1.getReceiptQuantity());
    }

    /**
     * 阳性对照 (正数 issued 变体): 与上面那条不同, 这条的仓管**填了正数**(前端把调料按
     * dosage 比例算出的参考量预填/确认成了 0.80) —— 证明自备料的跳过是**无条件**的, 不是
     * 靠 issuedQty<=0 顺带跳过的巧合。若 autoAllocatePickedBatchesIfMissing /
     * relocatePickedMaterialToWorkshop 里的自备料 continue 被去掉, 这条会转而撞上
     * PRODUCTION_REQUISITION_TRANSFER_BATCH_REQUIRED (issued>0 却没有批次)。
     */
    @Test
    @DisplayName("缺陷 47 阳性对照(正数 issued): 自备料录了正数参考量仍不查库存、不建批次")
    void transferToFactory_selfSuppliedRowWithPositiveIssuedQty_stillSkipsBatchLookup() {
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50"));
        // MAT-002 (冰水) 故意不放入 batchStore —— 就算 issued>0, 也不该有任何批次查找。

        RawMaterialType iceWater = new RawMaterialType();
        iceWater.setId("MAT-002");
        iceWater.setFactoryId(FACTORY_ID);
        iceWater.setCategory("辅料");
        iceWater.setSelfSupplied(true);
        lenient().when(rawMaterialTypeRepository.findByIdAndFactoryId("MAT-002", FACTORY_ID))
                .thenReturn(Optional.of(iceWater));

        FactoryMaterialRequisition mr = buildMrInPicking();
        mr.getItems().get(1).setSelfSupplied(true);
        mr.getItems().get(1).setRequiredQty(new BigDecimal("0.80")); // 按 dosage 比例算出的参考量
        mr.getItems().get(1).setPickedQty(new BigDecimal("0.80"));   // 仓管确认了这个参考量
        mr.getItems().get(1).setBatchNumbers(new ArrayList<>());     // 自备料从没被分配过批次
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR);

        assertEquals(Status.TRANSFERRED, mr.getStatus());
        assertNull(findWorkshopBatch("MAT-002"), "自备料即使 issued>0 也不该产生生产仓批次");
        verify(materialBatchRepository, never())
                .findAvailableBatchesFEFOByWarehouse(eq(FACTORY_ID), eq("MAT-002"), any());
        verify(materialBatchRepository, never())
                .findAvailableBatchesFEFO(eq(FACTORY_ID), eq("MAT-002"));
    }

    /**
     * 阴性对照: 与上面同一物料形状 (待定 + 零库存), 唯一区别是 selfSupplied=false ——
     * 必须仍然按修复前 (#469) 的既有行为被拦, 证明本次改动没有放宽对非自备料的保护。
     */
    @Test
    @DisplayName("缺陷 47 阴性对照: 同形但 self_supplied=false → 仍照 #469 既有行为被拦")
    void transferToFactory_pendingRowNotSelfSupplied_stillBlocked() {
        RawMaterialType notSelfSupplied = new RawMaterialType();
        notSelfSupplied.setId("MAT-002");
        notSelfSupplied.setFactoryId(FACTORY_ID);
        notSelfSupplied.setCategory("辅料");
        notSelfSupplied.setSelfSupplied(false);
        lenient().when(rawMaterialTypeRepository.findByIdAndFactoryId("MAT-002", FACTORY_ID))
                .thenReturn(Optional.of(notSelfSupplied));

        FactoryMaterialRequisition mr = buildMrInPicking();
        mr.getItems().get(1).setSelfSupplied(false);
        mr.getItems().get(1).setRequiredQty(null);
        mr.getItems().get(1).setPickedQty(null);
        mr.getItems().get(1).setBatchNumbers(new ArrayList<>());
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR));

        assertEquals("PRODUCTION_REQUISITION_PENDING_QTY_NOT_PICKED", ex.getErrorCode(),
                "非自备料的待定行留空必须仍然被拦, 不能被这次改动误放行");
        assertEquals(Status.PICKING, mr.getStatus());
        verify(repository, never()).save(any());
    }

    /**
     * 缺陷 47 终审追加 (2026-09-02, 快照 vs 活值双源): 钉住这两行分叉是**设计决定**,
     * 不是巧合 —— 领料侧判据是「快照 OR 活值」(单向加宽, {@code isEffectivelySelfSupplied}),
     * 报工侧 ({@code ProductionStockAllocationServiceImpl#planNative}) 只认活值(它不持久化
     * 快照, 每次报工都从当前 BOM 动态展开自备料需求)。
     *
     * <pre>
     *   行1 (MAT-002/Material B): 快照 false (领料单在 owner 勾选之前生成) + 活值 true
     *                (owner 已勾选) → 领料侧必须跳过 (走 || 的活值分支) —— 这正是终审揪出
     *                的缺口: b 修复前, 这一行会被 unpickedPendingRows 收走, 卡在「确认领料」,
     *                报工那道豁免根本走不到。
     *   行2 (MAT-003/Material C): 快照 true (老单当初就是按自备料展开) + 活值 false (owner
     *                事后把这个物料的自备料标记取消了) → 领料侧**仍然**跳过 (单向加宽: 快照
     *                已经定格的老单不因活值改回 false 而被追溯重新扣库存/拦截, 迁移注释的审计
     *                意图保住) —— 报工侧对同一个「活值 false」场景仍然报短缺, 见
     *                {@link com.cretas.aims.service.processentry.ProductionStockAllocationServiceTest
     *                #planNativeStillReportsShortageWhenMaterialIsNotSelfSupplied} —— 两处判据
     *                不同源, 各自正确 (报工没有快照可读, 只能读活值)。
     * </pre>
     *
     * 变异 (删掉 {@code isEffectivelySelfSupplied} 里的 `||` 活值分支, 只剩快照): 行1 判据
     * 从 true 退化成 false → unpickedPendingRows 收走它 → 调拨在行1这里先炸 → 断言
     * {@code Status.TRANSFERRED} 那一句先红 (第一条), 而行2(单靠快照就够)不受影响 ——
     * 精确定位是哪个分支失守。
     */
    @Test
    @DisplayName("缺陷 47 终审: 快照/活值分叉是决定不是巧合 —— 快照false+活值true 与 快照true+活值false 都必须领料侧放行")
    void transferToFactory_snapshotAndLiveValueDivergence_bothCombinationsSkipOnRequisitionSide() {
        // MAT-001 (Material A) 正常物料, 阳性对照, buildMrInPicking() 默认状态保持不变 —— 但仍要
        // 备好它的源批次, 否则 assertPickedBatchesAllInSourceWarehouse 会报「批次不存在」,
        // 那是这条测试的仪器缺口, 不是被测行为。
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "0.00", "3.50"));

        // 行1: MAT-002 (Material B) 快照 false + 活值 true。
        RawMaterialType liveSelfSupplied = new RawMaterialType();
        liveSelfSupplied.setId("MAT-002");
        liveSelfSupplied.setFactoryId(FACTORY_ID);
        liveSelfSupplied.setCategory("辅料");
        liveSelfSupplied.setSelfSupplied(true);

        // 行2: MAT-003 (Material C) 快照 true + 活值 false。
        RawMaterialType liveNotSelfSupplied = new RawMaterialType();
        liveNotSelfSupplied.setId("MAT-003");
        liveNotSelfSupplied.setFactoryId(FACTORY_ID);
        liveNotSelfSupplied.setCategory("辅料");
        liveNotSelfSupplied.setSelfSupplied(false);

        // resolveLiveSelfSuppliedMaterialTypeIds 批量查, 一次 findByIdIn 覆盖本单出现的物料
        // (⛔ N+1 防呆: 不逐行 findByIdAndFactoryId)。
        lenient().when(rawMaterialTypeRepository.findByIdIn(any()))
                .thenReturn(List.of(liveSelfSupplied, liveNotSelfSupplied));

        FactoryMaterialRequisition mr = buildMrInPicking();
        // 行1 (MAT-002 / it-2): 快照 false (默认), 待定 + 留空 —— 只有活值能救它。
        mr.getItems().get(1).setSelfSupplied(false);
        mr.getItems().get(1).setRequiredQty(null);
        mr.getItems().get(1).setPickedQty(null);
        mr.getItems().get(1).setBatchNumbers(new ArrayList<>());

        // 行2 (MAT-003 / it-3): 快照 true, 待定 + 留空 —— 活值救不了它, 但快照本身够了。
        FactoryMaterialRequisitionItem it3 = new FactoryMaterialRequisitionItem();
        it3.setId("it-3");
        it3.setRequisition(mr);
        it3.setMaterialTypeId("MAT-003");
        it3.setMaterialName("Material C");
        it3.setSelfSupplied(true);
        it3.setRequiredQty(null);
        it3.setPickedQty(null);
        it3.setUnit("kg");
        it3.setBatchNumbers(new ArrayList<>());
        mr.getItems().add(it3);

        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.transferToFactory(FACTORY_ID, MR_ID, OPERATOR);

        assertEquals(Status.TRANSFERRED, mr.getStatus(),
                "两行(快照false+活值true / 快照true+活值false)都必须在领料侧放行, 调拨才能成功");
        assertNull(findWorkshopBatch("MAT-002"), "行1(活值救的)不该产生批次消耗");
        assertNull(findWorkshopBatch("MAT-003"), "行2(快照救的)不该产生批次消耗");
        verify(materialBatchRepository, never())
                .findAvailableBatchesFEFOByWarehouse(eq(FACTORY_ID), eq("MAT-002"), any());
        verify(materialBatchRepository, never())
                .findAvailableBatchesFEFOByWarehouse(eq(FACTORY_ID), eq("MAT-003"), any());

        // 阳性对照: 同单里的正常物料不受影响。
        assertEquals(new BigDecimal("10.00"), mr.getItems().get(0).getIssuedQty());
        assertNotNull(findWorkshopBatch("MAT-001"));
    }

    // ==================== close: return + workshop drawdown ====================

    @Test
    @DisplayName("close restores WH-LOG and draws down WH-WKS batch, keeping inventory balanced")
    void close_withReturnedQty_balancesBothWarehouses() {
        // Post-transfer state: LOG source fully issued out (used 10), WKS batch received 10, prod consumed 8
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "10.00", "3.50"));
        batchStore.put("wks-1", batch("wks-1", "MAT-001", WH_WORKSHOP, "10.00", "8.00", "3.50"));

        FactoryMaterialRequisition mr = buildMrInIssued(
                new BigDecimal("10.00"), new BigDecimal("8.00"),
                new BigDecimal("0.50"), new BigDecimal("0.50"), "wks-1", null);
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.close(FACTORY_ID, MR_ID, OPERATOR, List.of());

        assertEquals(new BigDecimal("2.00"), mr.getItems().get(0).getReturnedQty());

        // WH-LOG restored by returned (10 - 2 = 8)
        assertEquals(new BigDecimal("8.00"), batchStore.get("batch-1").getUsedQuantity());
        // WH-WKS drawn down by returned (used 8 → 10, current 0) — no phantom stock left
        assertEquals(new BigDecimal("10.00"), batchStore.get("wks-1").getUsedQuantity());
        assertEquals(new BigDecimal("0.00"), batchStore.get("wks-1").getCurrentQuantity());

        // 🔒🔒 bug #3 同因: 退料只做物理回库 (executeMaterialReturn 减回原料仓 + drawDown 划平生产仓),
        // 不再创建一张可被走完的退料调入 InternalTransfer (否则退料被处理两遍).
        verify(transferService, never()).createTransfer(any(), any(), any());
        assertNull(mr.getReturnTransferId(), "退料回库不得留下可走完的退料调入单");

        // trace + return records preserved
        ArgumentCaptor<MaterialConsumption> consumptionCaptor = ArgumentCaptor.forClass(MaterialConsumption.class);
        verify(materialConsumptionRepository).save(consumptionCaptor.capture());
        assertEquals(new BigDecimal("-2.00"), consumptionCaptor.getValue().getQuantity());
        assertEquals("MATERIAL_RETURN", consumptionCaptor.getValue().getSourceType());
        assertEquals("batch-1", consumptionCaptor.getValue().getBatchId());

        ArgumentCaptor<ProductionMaterialReturn> returnCaptor = ArgumentCaptor.forClass(ProductionMaterialReturn.class);
        verify(productionMaterialReturnRepository).save(returnCaptor.capture());
        assertEquals(ProductionMaterialReturn.ReturnStatus.EXECUTED, returnCaptor.getValue().getReturnStatus());
        assertEquals(new BigDecimal("2.00"), returnCaptor.getValue().getReturnQuantity());
    }

    @Test
    @DisplayName("bug #1: close derives return from WKS balance (issued 100, consumed 60 → return EXACTLY 40, no phantom) even with consumedQty unset")
    void close_derivesReturnFromWorkshopBalance_noPhantom() {
        // 领料 100 → 调拨 (WKS 建批 100) → 报工/小结 consume 60 (WKS used 60 → remaining 40) → 关单 wastage 0。
        batchStore.put("raw-1", batch("raw-1", "MAT-001", WH_LOGISTICS, "100.00", "100.00", "3.00"));
        batchStore.put("wks-1", batch("wks-1", "MAT-001", WH_WORKSHOP, "100.00", "60.00", "3.00"));

        FactoryMaterialRequisition mr = new FactoryMaterialRequisition();
        mr.setId(MR_ID);
        mr.setFactoryId(FACTORY_ID);
        mr.setProductionPlanId(PLAN_ID);
        mr.setStatus(Status.ISSUED);
        mr.setSourceWarehouseId(WH_LOGISTICS);
        mr.setTargetWarehouseId(WH_WORKSHOP);
        FactoryMaterialRequisitionItem it = new FactoryMaterialRequisitionItem();
        it.setId("it-1");
        it.setRequisition(mr);
        it.setMaterialTypeId("MAT-001");
        it.setMaterialName("Material A");
        it.setUnit("kg");
        it.setIssuedQty(new BigDecimal("100.00"));
        it.setConsumedQty(null); // dead field, deliberately unset — proves fix does not rely on it
        it.setBatchNumbers(new ArrayList<>(List.of(mutableRow("raw-1", "100.00", "wks-1"))));
        List<FactoryMaterialRequisitionItem> items = new ArrayList<>();
        items.add(it);
        mr.setItems(items);

        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.close(FACTORY_ID, MR_ID, OPERATOR, List.of());

        // returned = WKS remaining (40) − wastage (0) = 40 (NOT the buggy full issued 100)
        assertEquals(new BigDecimal("40.00"), mr.getItems().get(0).getReturnedQty());
        // consumed derived from physical WKS balance (100 − 40) and written back into the dead field
        assertEquals(new BigDecimal("60.00"), mr.getItems().get(0).getConsumedQty());
        // WH-RAW restored by EXACTLY 40 (used 100 → 60) — NO phantom +40
        assertEquals(new BigDecimal("60.00"), batchStore.get("raw-1").getUsedQuantity());
        // WKS drawn to zero (used 60 → 100, current 0)
        assertEquals(new BigDecimal("0.00"), batchStore.get("wks-1").getCurrentQuantity());

        // return trace = -40 against the raw source batch
        ArgumentCaptor<MaterialConsumption> consumptionCaptor = ArgumentCaptor.forClass(MaterialConsumption.class);
        verify(materialConsumptionRepository).save(consumptionCaptor.capture());
        assertEquals(new BigDecimal("-40.00"), consumptionCaptor.getValue().getQuantity());
        assertEquals("raw-1", consumptionCaptor.getValue().getBatchId());
    }

    @Test
    @DisplayName("close draws down WH-WKS by returned + wastage so the workshop batch zeroes out")
    void close_wastage_alsoDrawsDownWorkshop() {
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "10.00", "3.50"));
        // WKS received 10, prod consumed 8 → 2 remaining = returned(1.25) + wastage(0.75)
        batchStore.put("wks-1", batch("wks-1", "MAT-001", WH_WORKSHOP, "10.00", "8.00", "3.50"));

        FactoryMaterialRequisition mr = buildMrInIssued(
                new BigDecimal("10.00"), new BigDecimal("8.00"),
                new BigDecimal("0.50"), new BigDecimal("0.50"), "wks-1", null);
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.close(FACTORY_ID, MR_ID, OPERATOR,
                List.of(Map.of("itemId", "it-1", "wastageQty", "0.75")));

        assertEquals(new BigDecimal("0.75"), mr.getItems().get(0).getWastageQty());
        assertEquals(new BigDecimal("1.25"), mr.getItems().get(0).getReturnedQty());
        // WKS drawn by returned(1.25) + wastage(0.75) = 2.0 → used 8 → 10, current 0
        assertEquals(new BigDecimal("0.00"), batchStore.get("wks-1").getCurrentQuantity());
        // LOG restored by returned only (10 - 1.25 = 8.75)
        assertEquals(new BigDecimal("8.75"), batchStore.get("batch-1").getUsedQuantity());
    }

    @Test
    @DisplayName("close rejects negative returns when wastage exceeds the WKS unconsumed remainder")
    void close_shouldRejectWhenConsumedAndWastageExceedIssued() {
        // WKS received 10, prod consumed 9.5 → remaining 0.5; wastage 1.0 > 0.5 → returned -0.5 → honest-fail.
        batchStore.put("wks-1", batch("wks-1", "MAT-001", WH_WORKSHOP, "10.00", "9.50", "3.50"));
        FactoryMaterialRequisition mr = buildMrInIssued(
                new BigDecimal("10.00"), new BigDecimal("9.50"),
                new BigDecimal("0.50"), new BigDecimal("0.50"), "wks-1", null);
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));

        assertThrows(BusinessException.class, () -> service.close(FACTORY_ID, MR_ID, OPERATOR,
                List.of(Map.of("itemId", "it-1", "wastageQty", "1.00"))));

        verify(repository, never()).save(any());
        verify(transferService, never()).createTransfer(any(), any(), any());
        verify(materialConsumptionRepository, never()).save(any());
        verify(productionMaterialReturnRepository, never()).save(any());
    }

    @Test
    @DisplayName("close is fail-closed when material return persistence fails")
    void close_shouldPropagateMaterialReturnPersistenceFailure() {
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "10.00", "3.50"));
        batchStore.put("wks-1", batch("wks-1", "MAT-001", WH_WORKSHOP, "10.00", "8.00", "3.50"));
        FactoryMaterialRequisition mr = buildMrInIssued(
                new BigDecimal("10.00"), new BigDecimal("8.00"),
                new BigDecimal("0.50"), new BigDecimal("0.50"), "wks-1", null);
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        doThrow(new RuntimeException("return ledger write failed"))
                .when(productionMaterialReturnRepository).save(any(ProductionMaterialReturn.class));

        assertThrows(RuntimeException.class, () -> service.close(FACTORY_ID, MR_ID, OPERATOR, List.of()));

        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("close without returned material does not create return transfer")
    void close_withoutReturnedQty_shouldNotCreateTransfer() {
        FactoryMaterialRequisition mr = buildMrInIssued(
                new BigDecimal("10.00"), new BigDecimal("10.00"),
                new BigDecimal("0.50"), new BigDecimal("0.50"), "wks-1", "wks-2");
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.close(FACTORY_ID, MR_ID, OPERATOR, List.of());

        verify(transferService, never()).createTransfer(any(), any(), any());
        verify(materialBatchRepository, never()).save(any());
        verify(materialConsumptionRepository, never()).save(any());
        verify(productionMaterialReturnRepository, never()).save(any());
        assertNull(mr.getReturnTransferId());
    }

    // ==================== close-before-settle guard (🔴🔒🔒 phantom + 409-deadlock) ====================

    @Test
    @DisplayName("bug: close BEFORE settle is loud-blocked (unsettled 报工 consumption on WKS batch) — no phantom return, no 409-deadlock")
    void close_beforeSettle_isBlocked_noPhantom() {
        // Deferred-deduction: 领料 issue 10 → 报工 consume 6 (MaterialConsumption unposted, batchId=wks-1),
        // but WKS still used=0/current=10 pre-settle (deduction not yet applied). Closing now would
        // (bug) return full 10 to raw (+6 phantom) + drain WKS, then settle would 409 forever.
        batchStore.put("raw-1", batch("raw-1", "MAT-001", WH_LOGISTICS, "100.00", "10.00", "3.00"));
        batchStore.put("wks-1", batch("wks-1", "MAT-001", WH_WORKSHOP, "10.00", "0.00", "3.00"));

        FactoryMaterialRequisition mr = new FactoryMaterialRequisition();
        mr.setId(MR_ID);
        mr.setFactoryId(FACTORY_ID);
        mr.setProductionPlanId(PLAN_ID);
        mr.setStatus(Status.ISSUED);
        mr.setSourceWarehouseId(WH_LOGISTICS);
        mr.setTargetWarehouseId(WH_WORKSHOP);
        FactoryMaterialRequisitionItem it = new FactoryMaterialRequisitionItem();
        it.setId("it-1");
        it.setRequisition(mr);
        it.setMaterialTypeId("MAT-001");
        it.setMaterialName("Material A");
        it.setUnit("kg");
        it.setIssuedQty(new BigDecimal("10.00"));
        it.setBatchNumbers(new ArrayList<>(List.of(mutableRow("raw-1", "10.00", "wks-1"))));
        List<FactoryMaterialRequisitionItem> items = new ArrayList<>();
        items.add(it);
        mr.setItems(items);

        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        // 存货生产 (SAFETY_STOCK) 计划 — 唯一有「小结-待结算」窗口的计划族, 守卫才对其生效。
        stubPlanSourceType(PlanSourceType.SAFETY_STOCK);
        // 1 unsettled 报工 consumption still references the WKS batch → close must be blocked.
        when(materialConsumptionRepository.countUnsettledConsumptionByBatchIds(FACTORY_ID, List.of("wks-1")))
                .thenReturn(1L);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.close(FACTORY_ID, MR_ID, OPERATOR, List.of()));
        assertTrue(ex.getMessage().contains("未小结"), "message must tell 仓管 to settle first: " + ex.getMessage());
        assertEquals("PRODUCTION_REQUISITION_CLOSE_BEFORE_SETTLE", ex.getErrorCode());

        // No state change: status stays ISSUED, no phantom return, no batch mutation, no return ledger.
        assertEquals(Status.ISSUED, mr.getStatus());
        assertEquals(new BigDecimal("10.00"), batchStore.get("raw-1").getUsedQuantity()); // NOT restored (no phantom +10)
        assertEquals(new BigDecimal("10.00"), batchStore.get("wks-1").getCurrentQuantity()); // NOT drained
        verify(repository, never()).save(any());
        verify(materialBatchRepository, never()).save(any());
        verify(materialConsumptionRepository, never()).save(any());
        verify(productionMaterialReturnRepository, never()).save(any());
    }

    @Test
    @DisplayName("settled-then-close still works: guard queries WKS batch ids, count 0 → close proceeds (no regression on #1202 good path)")
    void close_afterSettle_stillWorks() {
        // Post-settle: WKS used=8 (deduction landed), current=2 → returned = 2 − 0 = 2 (correct #1202 path).
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "10.00", "3.50"));
        batchStore.put("wks-1", batch("wks-1", "MAT-001", WH_WORKSHOP, "10.00", "8.00", "3.50"));

        FactoryMaterialRequisition mr = buildMrInIssued(
                new BigDecimal("10.00"), new BigDecimal("8.00"),
                new BigDecimal("0.50"), new BigDecimal("0.50"), "wks-1", null);
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        // 存货生产计划 → 守卫生效; all consumption already settled → 0 unsettled on the WKS batch.
        stubPlanSourceType(PlanSourceType.SAFETY_STOCK);
        when(materialConsumptionRepository.countUnsettledConsumptionByBatchIds(FACTORY_ID, List.of("wks-1")))
                .thenReturn(0L);

        service.close(FACTORY_ID, MR_ID, OPERATOR, List.of());

        // guard consulted with the WKS batch ids; close proceeded down the correct post-settle path.
        verify(materialConsumptionRepository).countUnsettledConsumptionByBatchIds(FACTORY_ID, List.of("wks-1"));
        assertEquals(Status.CLOSED, mr.getStatus());
        assertEquals(new BigDecimal("2.00"), mr.getItems().get(0).getReturnedQty());
        assertEquals(new BigDecimal("0.00"), batchStore.get("wks-1").getCurrentQuantity());
    }

    @Test
    @DisplayName("F1 narrow (#1215 over-block fix): 结单-family plan (CUSTOMER_ORDER) with unsettled MC → close PROCEEDS, guard never consulted (not permanently stuck)")
    void close_nonStockPlan_notBlocked_guardGatedToSafetyStock() {
        // 结单-family: consumption is deducted immediately at 结单 (WKS used=8/current=2), interimSettledAt
        // is NEVER stamped for this family → its MC rows stay interimSettledAt IS NULL forever. If the guard
        // fired on family-agnostic `interimSettledAt IS NULL`, this requisition would be stuck ISSUED forever
        // (its 小结 path 400s: 仅存货生产可小结). The narrowed guard must NOT fire for non-SAFETY_STOCK plans.
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "10.00", "3.50"));
        batchStore.put("wks-1", batch("wks-1", "MAT-001", WH_WORKSHOP, "10.00", "8.00", "3.50"));

        FactoryMaterialRequisition mr = buildMrInIssued(
                new BigDecimal("10.00"), new BigDecimal("8.00"),
                new BigDecimal("0.50"), new BigDecimal("0.50"), "wks-1", null);
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        // 结单-family plan → guard gated out entirely.
        stubPlanSourceType(PlanSourceType.CUSTOMER_ORDER);

        service.close(FACTORY_ID, MR_ID, OPERATOR, List.of());

        // Close proceeded (WKS current already reflects consumption at 结单 → returned = 2), and the
        // unsettled-count guard was NEVER consulted for a 结单-family plan.
        assertEquals(Status.CLOSED, mr.getStatus());
        assertEquals(new BigDecimal("2.00"), mr.getItems().get(0).getReturnedQty());
        verify(materialConsumptionRepository, never()).countUnsettledConsumptionByBatchIds(any(), any());
    }

    @Test
    @DisplayName("排查 C6: 结单族计划 (CUSTOMER_ORDER) 逐道录入消耗 4 (未结单, 生产仓还没扣) 时关单 → 409 先结单; 不按全额 10 退回原料仓")
    void close_nonStockPlan_withPendingClerkConsumption_isBlocked_noPhantomReturn() {
        // 领料 10 → 逐道录入消耗 4 (ClerkProcessEntry.writeConsumption: 写 MaterialConsumption, interimSettledAt IS NULL,
        // 不扣 WKS.usedQuantity; 结单 settleProduction 才扣)。此刻 WKS 现存仍是 10。
        // 修复前: 守卫只看存货生产计划, 结单族直接按 WKS 现存 10 全额退回原料仓 ⇒ 原料仓多出已经用掉的 4。
        batchStore.put("raw-1", batch("raw-1", "MAT-001", WH_LOGISTICS, "100.00", "10.00", "3.00"));
        batchStore.put("wks-1", batch("wks-1", "MAT-001", WH_WORKSHOP, "10.00", "0.00", "3.00"));

        FactoryMaterialRequisition mr = new FactoryMaterialRequisition();
        mr.setId(MR_ID);
        mr.setFactoryId(FACTORY_ID);
        mr.setRequisitionNo("MR-C6");
        mr.setProductionPlanId(PLAN_ID);
        mr.setStatus(Status.ISSUED);
        mr.setSourceWarehouseId(WH_LOGISTICS);
        mr.setTargetWarehouseId(WH_WORKSHOP);
        FactoryMaterialRequisitionItem it = new FactoryMaterialRequisitionItem();
        it.setId("it-1");
        it.setRequisition(mr);
        it.setMaterialTypeId("MAT-001");
        it.setMaterialName("Material A");
        it.setUnit("kg");
        it.setIssuedQty(new BigDecimal("10.00"));
        it.setBatchNumbers(new ArrayList<>(List.of(mutableRow("raw-1", "10.00", "wks-1"))));
        List<FactoryMaterialRequisitionItem> items = new ArrayList<>();
        items.add(it);
        mr.setItems(items);

        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        stubPlanSourceType(PlanSourceType.CUSTOMER_ORDER);
        // 生产仓批次上有 4 待扣 (逐道录入, 还没结单) —— 与盘点同一个查询口径 (只算逐道录入的延迟扣减行)
        List<Object[]> pending = new ArrayList<>();
        pending.add(new Object[]{"wks-1", new BigDecimal("4.00")});
        when(materialConsumptionRepository.sumUnsettledConsumptionGroupedByBatch(FACTORY_ID, List.of("wks-1")))
                .thenReturn(pending);

        com.cretas.aims.repository.ProductionSettlementRepository settlements =
                org.mockito.Mockito.mock(com.cretas.aims.repository.ProductionSettlementRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "productionSettlementRepository", settlements);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.close(FACTORY_ID, MR_ID, OPERATOR, List.of()));
        assertEquals("PRODUCTION_REQUISITION_CLOSE_BEFORE_SETTLEMENT", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("结单"), ex.getMessage());
        assertNotNull(ex.getActionHint());

        assertEquals(Status.ISSUED, mr.getStatus());
        assertEquals(new BigDecimal("10.00"), batchStore.get("raw-1").getUsedQuantity(), "原料仓不能多出已用掉的料");
        assertEquals(new BigDecimal("10.00"), batchStore.get("wks-1").getCurrentQuantity(), "生产仓不能被划空");
        verify(productionMaterialReturnRepository, never()).save(any());
    }

    @Test
    @DisplayName("排查 C6 阴性对照: 计划已结单 (结单不能再做) 却还挂着未打戳的消耗行 → 不拦关单, 否则永久死路 (prod MR20261104-0002 同形)")
    void close_nonStockPlan_alreadySettled_isNotDeadlocked() {
        batchStore.put("batch-1", batch("batch-1", "MAT-001", WH_LOGISTICS, "10.00", "10.00", "3.00"));
        batchStore.put("wks-1", batch("wks-1", "MAT-001", WH_WORKSHOP, "10.00", "8.00", "3.00"));
        FactoryMaterialRequisition mr = buildMrInIssued(
                new BigDecimal("10.00"), new BigDecimal("8.00"),
                new BigDecimal("0.00"), new BigDecimal("0.00"), "wks-1", null);
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        stubPlanSourceType(PlanSourceType.CUSTOMER_ORDER);
        List<Object[]> pending = new ArrayList<>();
        pending.add(new Object[]{"wks-1", new BigDecimal("0.46")});
        when(materialConsumptionRepository.sumUnsettledConsumptionGroupedByBatch(FACTORY_ID, List.of("wks-1")))
                .thenReturn(pending);
        com.cretas.aims.repository.ProductionSettlementRepository settlements =
                org.mockito.Mockito.mock(com.cretas.aims.repository.ProductionSettlementRepository.class);
        when(settlements.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(FACTORY_ID, PLAN_ID))
                .thenReturn(Optional.of(new com.cretas.aims.entity.ProductionSettlement()));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "productionSettlementRepository", settlements);

        service.close(FACTORY_ID, MR_ID, OPERATOR, List.of());
        assertEquals(Status.CLOSED, mr.getStatus());
    }

    @Test
    @DisplayName("排查 C3: 料已调到生产仓 (已调拨 / 已签收 / 生产中) 的领料单不能取消 → 409 指向关单退料; 阴性对照: 备料中照常取消")
    void cancel_afterTransfer_isBlocked() {
        for (Status st : List.of(Status.TRANSFERRED, Status.ISSUED, Status.IN_USE)) {
            FactoryMaterialRequisition mr = buildMrInPicking();
            mr.setStatus(st);
            when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(mr));
            BusinessException ex = assertThrows(BusinessException.class,
                    () -> service.cancel(FACTORY_ID, MR_ID, OPERATOR, "不要了"), st.name());
            assertEquals("PRODUCTION_REQUISITION_CANCEL_AFTER_TRANSFER", ex.getErrorCode(), st.name());
            assertTrue(ex.getActionHint() != null && ex.getActionHint().contains("关单"), st.name());
            assertEquals(st, mr.getStatus(), st.name());
        }
        verify(repository, never()).save(any());

        FactoryMaterialRequisition picking = buildMrInPicking();
        when(repository.findByIdAndFactoryIdAndDeletedAtIsNull(MR_ID, FACTORY_ID)).thenReturn(Optional.of(picking));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        service.cancel(FACTORY_ID, MR_ID, OPERATOR, "不要了");
        assertEquals(Status.CANCELLED, picking.getStatus());
    }

    // ==================== builders ====================

    /** 存根本单关联生产计划的来源类型 (F1 守卫的计划族门控)。 */
    private void stubPlanSourceType(PlanSourceType sourceType) {
        ProductionPlan plan = new ProductionPlan();
        plan.setId(PLAN_ID);
        plan.setFactoryId(FACTORY_ID);
        plan.setSourceType(sourceType);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
    }

    private ProductionPlan customerInventoryPlan(String customerId) {
        ProductionPlan plan = new ProductionPlan();
        plan.setId(PLAN_ID);
        plan.setFactoryId(FACTORY_ID);
        plan.setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        plan.setCustomerId(customerId);
        plan.setSourceOrderId(null);
        plan.setSourceOrderItemId(null);
        return plan;
    }

    private FactoryMaterialRequisition buildMrInPicking() {
        FactoryMaterialRequisition mr = new FactoryMaterialRequisition();
        mr.setId(MR_ID);
        mr.setFactoryId(FACTORY_ID);
        mr.setProductionPlanId(PLAN_ID);
        mr.setRequisitionNo("MR-20260411-0001");
        mr.setStatus(Status.PICKING);
        mr.setSourceWarehouseId(WH_LOGISTICS);
        mr.setTargetWarehouseId(WH_WORKSHOP);

        FactoryMaterialRequisitionItem it1 = new FactoryMaterialRequisitionItem();
        it1.setId("it-1");
        it1.setRequisition(mr);
        it1.setMaterialTypeId("MAT-001");
        it1.setMaterialName("Material A");
        it1.setPickedQty(new BigDecimal("10.00"));
        it1.setUnit("kg");
        it1.setBatchNumbers(new ArrayList<>(List.of(mutableRow("batch-1", "10.00", null))));

        FactoryMaterialRequisitionItem it2 = new FactoryMaterialRequisitionItem();
        it2.setId("it-2");
        it2.setRequisition(mr);
        it2.setMaterialTypeId("MAT-002");
        it2.setMaterialName("Material B");
        it2.setPickedQty(new BigDecimal("0.50"));
        it2.setUnit("kg");
        it2.setBatchNumbers(new ArrayList<>(List.of(mutableRow("batch-2", "0.50", null))));

        List<FactoryMaterialRequisitionItem> items = new ArrayList<>();
        items.add(it1);
        items.add(it2);
        mr.setItems(items);
        return mr;
    }

    private FactoryMaterialRequisition buildMrInIssued(BigDecimal it1Issued, BigDecimal it1Consumed,
                                                       BigDecimal it2Issued, BigDecimal it2Consumed,
                                                       String wks1Id, String wks2Id) {
        FactoryMaterialRequisition mr = buildMrInPicking();
        mr.setStatus(Status.ISSUED);
        mr.getItems().get(0).setIssuedQty(it1Issued);
        mr.getItems().get(0).setConsumedQty(it1Consumed);
        mr.getItems().get(0).setBatchNumbers(new ArrayList<>(List.of(mutableRow("batch-1", "10.00", wks1Id))));
        mr.getItems().get(1).setIssuedQty(it2Issued);
        mr.getItems().get(1).setConsumedQty(it2Consumed);
        mr.getItems().get(1).setBatchNumbers(new ArrayList<>(List.of(mutableRow("batch-2", "0.50", wks2Id))));
        return mr;
    }

    private Map<String, Object> mutableRow(String batchId, String qty, String workshopBatchId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("batchId", batchId);
        row.put("qty", qty);
        if (workshopBatchId != null) {
            row.put("workshopBatchId", workshopBatchId);
        }
        return row;
    }

    private MaterialBatch findWorkshopBatch(String materialTypeId) {
        return batchStore.values().stream()
                .filter(b -> WH_WORKSHOP.equals(b.getWarehouseId()))
                .filter(b -> materialTypeId.equals(b.getMaterialTypeId()))
                .filter(b -> !b.getId().startsWith("wks-existing"))
                .findFirst()
                .orElse(null);
    }

    private MaterialBatch batch(String id, String materialTypeId, String warehouseId,
                                String receiptQty, String usedQty, String unitPrice) {
        MaterialBatch batch = new MaterialBatch();
        batch.setId(id);
        batch.setFactoryId(FACTORY_ID);
        batch.setMaterialTypeId(materialTypeId);
        batch.setBatchNumber(id + "-no");
        batch.setWarehouseId(warehouseId);
        batch.setReceiptDate(LocalDate.now());
        batch.setReceiptQuantity(new BigDecimal(receiptQty));
        batch.setUsedQuantity(new BigDecimal(usedQty));
        batch.setReservedQuantity(BigDecimal.ZERO);
        batch.setQuantityUnit("kg");
        batch.setUnitPrice(new BigDecimal(unitPrice));
        batch.setStatus(MaterialBatchStatus.AVAILABLE);
        batch.setCreatedBy(OPERATOR);
        return batch;
    }

    private MaterialBatch customerBatch(MaterialBatch batch, String customerId, String salesOrderId) {
        batch.setOwnership(InventoryOwnership.CUSTOMER_OWNED);
        batch.setOwnerCustomerId(customerId);
        batch.setSourceSalesOrderId(salesOrderId);
        return batch;
    }
}
