package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.inventory.CreateTransferRequest;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.TransferItemType;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.enums.TransferType;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.mapper.MaterialBatchMapper;
import com.cretas.aims.repository.MaterialBatchAdjustmentRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.MaterialPackagingHierarchyRepository;
import com.cretas.aims.repository.ProductionPlanBatchUsageRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.InternalTransferItemRepository;
import com.cretas.aims.repository.inventory.InternalTransferRepository;
import com.cretas.aims.service.FuturePlanMatchingService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.impl.MaterialBatchServiceImpl;
import com.cretas.aims.service.inventory.cost.MaterialMovingAverageCalculator;
import com.cretas.aims.service.uom.MaterialUomConverter;
import com.cretas.aims.utils.ExcelUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * TRANSFER-PROBE-1201: 调拨服务里「先裸按编号取、再比工厂」的三处查找。
 *
 * <ol>
 *   <li>建单校验原料 (normalizeRawTransferPackaging): 本厂查不到与别厂真实 id 必须是同一个 404,
 *       经 {@link GlobalExceptionHandler} 映射后的响应逐字段相同, 且不读别厂原料行。</li>
 *   <li>选批校验 (validateBatchForItem): 不存在与别厂真实批次同一个 409。</li>
 *   <li>调入重算移动均价 (createTargetInventory): 只按调入方本厂查类型、只用调入方本厂批次重算;
 *       别厂同名同编码的类型与价格不污染, 跨厂调入不读也不写调出方的类型行。</li>
 * </ol>
 *
 * <p>为什么用内存仓储而不是真 PG: 被改的是「服务调哪个仓储方法、带哪个工厂」, 判据是同一份数据下
 * 本厂 / 别厂 / 不存在三种输入的响应与副作用。仓储桩按真实语义实现 (按工厂过滤的方法真过滤,
 * 裸 findById 真能取到别厂行), 所以把修复改回裸查时桩会如实交出别厂数据、断言变红 (见变异记录)。
 * 均价用真实 {@link MaterialBatchServiceImpl} + {@link MaterialMovingAverageCalculator} 计算,
 * 不是桩。派生查询 findByIdAndFactoryId 的 SQL 由 Spring Data 按方法名生成, 已在其他路径上线使用。
 */
@DisplayName("TRANSFER-PROBE-1201 调拨跨厂探测与均价串厂")
class TransferCrossFactoryProbeContractTest {

    private static final String OWN = "F001";
    private static final String TARGET = "F006";
    private static final String OTHER = "F099";

    private final Map<String, RawMaterialType> types = new LinkedHashMap<>();
    private final List<MaterialBatch> batches = new ArrayList<>();
    private final Map<String, FinishedGoodsBatch> fgBatches = new LinkedHashMap<>();
    private final List<String> savedTypeIds = new ArrayList<>();

    private InternalTransferRepository transferRepository;
    private InternalTransferItemRepository transferItemRepository;
    private MaterialBatchRepository materialBatchRepository;
    private FinishedGoodsBatchRepository finishedGoodsBatchRepository;
    private RawMaterialTypeRepository rawMaterialTypeRepository;
    private TransferServiceImpl service;

    @BeforeEach
    void setUp() {
        transferRepository = mock(InternalTransferRepository.class);
        transferItemRepository = mock(InternalTransferItemRepository.class);
        materialBatchRepository = mock(MaterialBatchRepository.class);
        finishedGoodsBatchRepository = mock(FinishedGoodsBatchRepository.class);
        rawMaterialTypeRepository = mock(RawMaterialTypeRepository.class);

        // ---- 原料类型: 按工厂查真过滤; 裸 findById 真能取到别厂行 (变异时会如实交出) ----
        lenient().when(rawMaterialTypeRepository.findByIdAndFactoryId(anyString(), anyString()))
                .thenAnswer(inv -> Optional.ofNullable(types.get((String) inv.getArgument(0)))
                        .filter(t -> Objects.equals(t.getFactoryId(), inv.getArgument(1))));
        lenient().when(rawMaterialTypeRepository.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(types.get((String) inv.getArgument(0))));
        lenient().when(rawMaterialTypeRepository.save(any(RawMaterialType.class))).thenAnswer(inv -> {
            RawMaterialType t = inv.getArgument(0);
            savedTypeIds.add(t.getId());
            return t;
        });

        // ---- 原料批次 ----
        lenient().when(materialBatchRepository.findByIdAndFactoryId(anyString(), anyString()))
                .thenAnswer(inv -> batches.stream()
                        .filter(b -> b.getId().equals(inv.getArgument(0)) && b.getFactoryId().equals(inv.getArgument(1)))
                        .findFirst());
        lenient().when(materialBatchRepository.findById(anyString()))
                .thenAnswer(inv -> batches.stream().filter(b -> b.getId().equals(inv.getArgument(0))).findFirst());
        lenient().when(materialBatchRepository.findByFactoryIdAndMaterialTypeId(anyString(), anyString()))
                .thenAnswer(inv -> batches.stream()
                        .filter(b -> b.getFactoryId().equals(inv.getArgument(0))
                                && b.getMaterialTypeId().equals(inv.getArgument(1)))
                        .toList());
        lenient().when(materialBatchRepository.findAvailableBatchesFEFOByWarehouse(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> batches.stream()
                        .filter(b -> b.getFactoryId().equals(inv.getArgument(0))
                                && b.getMaterialTypeId().equals(inv.getArgument(1))
                                && Objects.equals(b.getWarehouseId(), inv.getArgument(2))
                                && b.getCurrentQuantity().signum() > 0)
                        .toList());
        lenient().when(materialBatchRepository.saveAndFlush(any(MaterialBatch.class))).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(materialBatchRepository.save(any(MaterialBatch.class))).thenAnswer(inv -> {
            MaterialBatch b = inv.getArgument(0);
            if (batches.stream().noneMatch(x -> x == b)) batches.add(b);
            return b;
        });

        // ---- 成品批次 ----
        lenient().when(finishedGoodsBatchRepository.findByIdAndFactoryIdForUpdate(anyString(), anyString()))
                .thenAnswer(inv -> Optional.ofNullable(fgBatches.get((String) inv.getArgument(0)))
                        .filter(b -> Objects.equals(b.getFactoryId(), inv.getArgument(1))));
        lenient().when(finishedGoodsBatchRepository.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(fgBatches.get((String) inv.getArgument(0))));

        lenient().when(transferRepository.save(any(InternalTransfer.class))).thenAnswer(inv -> {
            InternalTransfer t = inv.getArgument(0);
            if (t.getId() == null) t.setId("TR-PROBE-NEW");
            return t;
        });
        lenient().when(transferItemRepository.save(any(InternalTransferItem.class))).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(transferItemRepository.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));

        // 真实均价服务: 与调拨服务共用同一份类型 / 批次仓储
        MaterialBatchServiceImpl materialBatchService = new MaterialBatchServiceImpl(
                materialBatchRepository,
                mock(MaterialBatchAdjustmentRepository.class),
                rawMaterialTypeRepository,
                mock(MaterialBatchMapper.class),
                mock(MaterialConsumptionRepository.class),
                mock(ProductionPlanBatchUsageRepository.class),
                mock(ExcelUtil.class),
                mock(FuturePlanMatchingService.class));
        MaterialUomConverter converter = new MaterialUomConverter(
                mock(MaterialPackagingHierarchyRepository.class),
                mock(com.cretas.aims.repository.material.MaterialPackagingSpecRepository.class),
                rawMaterialTypeRepository,
                com.cretas.aims.service.unit.TestUnitContractFactory.legacyFacade());
        ReflectionTestUtils.setField(materialBatchService, "materialMovingAverageCalculator",
                new MaterialMovingAverageCalculator(converter));

        service = new TransferServiceImpl(transferRepository, transferItemRepository, materialBatchRepository,
                finishedGoodsBatchRepository, mock(ApplicationEventPublisher.class), materialBatchService,
                rawMaterialTypeRepository);
        ReflectionTestUtils.setField(service, "inventoryLowStockEventPublisher",
                mock(InventoryLowStockEventPublisher.class));

        // 同名同编码的「猪肉」三个厂各一条; 只有 OWN 的那条属于建单方
        type("MT-OWN", OWN, "10");
        type("MT-OTHER", OTHER, "99");
    }

    // =====================================================================
    // 1. 建单校验原料: 不存在 vs 别厂真实 id → 同一个 404
    // =====================================================================

    @Test
    @DisplayName(":662 正向 — 本厂原料正常建单")
    void ownFactoryMaterial_createsDraft() {
        InternalTransfer created = service.createTransfer(OWN, rawRequest("MT-OWN"), 9L);

        assertThat(created.getStatus()).isEqualTo(TransferStatus.DRAFT);
        assertThat(created.getSourceFactoryId()).isEqualTo(OWN);
        assertThat(created.getItems()).singleElement().satisfies(item -> {
            assertThat(item.getMaterialTypeId()).isEqualTo("MT-OWN");
            assertThat(item.getUnit()).isEqualTo("kg");
            assertThat(item.getQuantity()).isEqualByComparingTo("10");
        });
        verify(rawMaterialTypeRepository).findByIdAndFactoryId("MT-OWN", OWN);
    }

    @Test
    @DisplayName(":662 负向 — 不存在的 id 与别厂真实 id 都是 404, 响应逐字段相同, 不读别厂行、不落库")
    void missingAndOtherFactoryMaterial_areIndistinguishable404() {
        assertThat(types.get("MT-OTHER")).as("阳性对照: 别厂原料真实存在").isNotNull();

        BusinessException missing = catchThrowableOfType(
                () -> service.createTransfer(OWN, rawRequest("MT-NOPE"), 9L), BusinessException.class);
        BusinessException foreign = catchThrowableOfType(
                () -> service.createTransfer(OWN, rawRequest("MT-OTHER"), 9L), BusinessException.class);

        assertThat(missing).isNotNull();
        assertThat(foreign).as("别厂真实 id 必须被拒").isNotNull();
        assertThat(missing.getCode()).isEqualTo(404);
        assertThat(foreign.getCode()).isEqualTo(404);
        assertSameResponse(missing, foreign);
        assertThat(foreign.getMessage()).doesNotContain("MT-OTHER").doesNotContain(OTHER);

        verify(rawMaterialTypeRepository, never()).findById(anyString());
        verify(transferRepository, never()).save(any());
        assertThat(types.get("MT-OTHER").getMovingAvgPrice()).isEqualByComparingTo("99");
    }

    // =====================================================================
    // 2. 选批校验: 不存在 vs 别厂真实批次 → 同一个 409
    // =====================================================================

    @Test
    @DisplayName("选批 正向 — 调出方本厂本仓批次可选")
    void ownFactoryBatch_canBePreselected() {
        batches.add(batch("B-OWN", OWN, "WH_A", "MT-OWN", "100", "0", "10"));
        InternalTransfer t = approvedRawTransfer(OWN, OWN, "WH_A", "MT-OWN", "10");

        InternalTransferItem updated = service.updateItemSourceBatch(OWN, t.getId(), 11L, "B-OWN");

        assertThat(updated.getSourceBatchId()).isEqualTo("B-OWN");
        verify(materialBatchRepository).findByIdAndFactoryId("B-OWN", OWN);
    }

    @Test
    @DisplayName("选批 负向 — 原料: 不存在与别厂真实批次同一个 409, 预选不落库")
    void missingAndOtherFactoryMaterialBatch_areIndistinguishable409() {
        batches.add(batch("B-FOREIGN", OTHER, "WH_A", "MT-OWN", "100", "0", "10"));
        InternalTransfer t = approvedRawTransfer(OWN, OWN, "WH_A", "MT-OWN", "10");

        BusinessException missing = catchThrowableOfType(
                () -> service.updateItemSourceBatch(OWN, t.getId(), 11L, "B-NOPE"), BusinessException.class);
        BusinessException foreign = catchThrowableOfType(
                () -> service.updateItemSourceBatch(OWN, t.getId(), 11L, "B-FOREIGN"), BusinessException.class);

        assertThat(missing).isNotNull();
        assertThat(foreign).isNotNull();
        assertThat(foreign.getCode()).isEqualTo(409);
        assertSameResponse(missing, foreign);
        assertThat(foreign.getActionHint()).as("409 必须带提示").isNotBlank();
        assertThat(t.getItems().get(0).getSourceBatchId()).isNull();
        verify(materialBatchRepository, never()).findById(anyString());
        verify(transferItemRepository, never()).save(any());
    }

    @Test
    @DisplayName("选批 负向 — 成品: 不存在与别厂真实批次同一个 409")
    void missingAndOtherFactoryFinishedGoodsBatch_areIndistinguishable409() {
        FinishedGoodsBatch foreignFg = new FinishedGoodsBatch();
        foreignFg.setId("FG-FOREIGN");
        foreignFg.setFactoryId(OTHER);
        foreignFg.setWarehouseId("WH_A");
        foreignFg.setProductTypeId("PT-1");
        fgBatches.put(foreignFg.getId(), foreignFg);

        InternalTransferItem item = new InternalTransferItem();
        item.setId(12L);
        item.setItemType(TransferItemType.FINISHED_GOODS);
        item.setProductTypeId("PT-1");
        item.setQuantity(BigDecimal.ONE);
        item.setUnit("box");
        InternalTransfer t = transfer("TR-FG", OWN, TARGET, "WH_A", TransferStatus.APPROVED, item);

        BusinessException missing = catchThrowableOfType(
                () -> service.updateItemSourceBatch(OWN, t.getId(), 12L, "FG-NOPE"), BusinessException.class);
        BusinessException foreign = catchThrowableOfType(
                () -> service.updateItemSourceBatch(OWN, t.getId(), 12L, "FG-FOREIGN"), BusinessException.class);

        assertThat(foreign).isNotNull();
        assertThat(foreign.getCode()).isEqualTo(409);
        assertSameResponse(missing, foreign);
        verify(finishedGoodsBatchRepository, never()).findById(anyString());
    }

    // =====================================================================
    // 3. 调入重算移动均价: 只按调入方本厂
    // =====================================================================

    @Test
    @DisplayName(":2585 正向 — 同厂调入按调入方本厂批次重算均价, 别厂同名同编码类型与批次不参与")
    void intraFactoryTransferIn_recalculatesFromReceivingFactoryOnly() {
        type("MT-T", TARGET, "10");
        type("MT-X", OTHER, "99");                                       // 别厂同名同编码
        batches.add(batch("SRC", TARGET, "WH_A", "MT-T", "100", "0", "10"));
        batches.add(batch("X-OWN-TYPE", OTHER, "WH_A", "MT-X", "100", "0", "99"));
        // 别厂里一条带着本厂类型 id 的批次 (此前 TARGET→OTHER 跨厂调出时就会这样落库)
        batches.add(batch("X-CARRIES-T", OTHER, "WH_A", "MT-T", "100", "0", "99"));

        InternalTransfer t = approvedRawTransfer(TARGET, TARGET, "WH_A", "MT-T", "50");
        t.getItems().get(0).setUnitPrice(new BigDecimal("20"));

        service.confirmTransfer(TARGET, t.getId(), 9L);

        MaterialBatch created = batches.stream()
                .filter(b -> t.getId().equals(b.getSourceDocId())).findFirst()
                .orElseThrow(() -> new AssertionError("必然产出: 调入批次没有建出来"));
        assertThat(created.getFactoryId()).isEqualTo(TARGET);
        assertThat(created.getWarehouseId()).isEqualTo("WH_B");
        assertThat(created.getReceiptQuantity()).isEqualByComparingTo("50");
        // SRC 剩 50@10 + 新批 50@20 → 15; 若把别厂两条 99 算进来就不是 15
        assertThat(types.get("MT-T").getMovingAvgPrice())
                .as("必然产出: 调入方均价被重算, 且只用本厂批次").isEqualByComparingTo("15");
        assertThat(types.get("MT-X").getMovingAvgPrice()).isEqualByComparingTo("99");
        assertThat(savedTypeIds).containsOnly("MT-T");
        verify(rawMaterialTypeRepository).findByIdAndFactoryId("MT-T", TARGET);
    }

    @Test
    @DisplayName(":2585 负向 — 跨厂调入: 不读调出方类型行, 两边均价都不被改写")
    void crossFactoryTransferIn_neitherReadsNorWritesSourceFactoryType() {
        type("MT-S", OWN, "99");                                         // 调出方类型, 均价哨兵 99
        type("MT-T", TARGET, "10");                                      // 调入方同名同编码类型
        batches.add(batch("S-LEFT", OWN, "WH_A", "MT-S", "100", "50", "10"));
        batches.add(batch("T-OLD", TARGET, "WH_B", "MT-T", "100", "0", "10"));

        InternalTransferItem item = rawItem(21L, "MT-S", "50");
        item.setUnitPrice(new BigDecimal("30"));
        InternalTransfer t = transfer("TR-X", OWN, TARGET, "WH_A", TransferStatus.RECEIVED, item);

        service.confirmTransfer(TARGET, t.getId(), 9L);

        assertThat(t.getStatus()).isEqualTo(TransferStatus.CONFIRMED);
        MaterialBatch created = batches.stream()
                .filter(b -> "TR-X".equals(b.getSourceDocId())).findFirst()
                .orElseThrow(() -> new AssertionError("必然产出: 调入批次没有建出来"));
        assertThat(created.getFactoryId()).isEqualTo(TARGET);
        assertThat(created.getReceiptQuantity()).isEqualByComparingTo("50");
        // 先断被守的行为 (不写、不改均价、不裸读), 再断判定确实执行过 —— 变异时由行为断言先红
        assertThat(savedTypeIds).as("不写任何一厂的类型行").isEmpty();
        assertThat(types.get("MT-S").getMovingAvgPrice()).as("调出方均价不被改写").isEqualByComparingTo("99");
        assertThat(types.get("MT-T").getMovingAvgPrice()).isEqualByComparingTo("10");
        verify(rawMaterialTypeRepository, never()).findById(anyString());
        verify(rawMaterialTypeRepository).findByIdAndFactoryId("MT-S", TARGET);   // 判定确实执行过
    }

    // =====================================================================

    private static void assertSameResponse(BusinessException a, BusinessException b) {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        ResponseEntity<ApiResponse<?>> ra = handler.handleBusinessException(a);
        ResponseEntity<ApiResponse<?>> rb = handler.handleBusinessException(b);
        assertThat(rb.getStatusCode()).isEqualTo(ra.getStatusCode());
        ApiResponse<?> x = Objects.requireNonNull(ra.getBody());
        ApiResponse<?> y = Objects.requireNonNull(rb.getBody());
        assertThat(y.getCode()).isEqualTo(x.getCode());
        assertThat(y.getMessage()).isEqualTo(x.getMessage());
        assertThat(y.getActionHint()).isEqualTo(x.getActionHint());
        assertThat(y.getErrorCode()).isEqualTo(x.getErrorCode());
        assertThat(y.getHintTarget()).isEqualTo(x.getHintTarget());
        assertThat(y.getSeverity()).isEqualTo(x.getSeverity());
        assertThat(y.getSuccess()).isEqualTo(x.getSuccess());
        assertThat(y.getData()).isEqualTo(x.getData());
    }

    private void type(String id, String factoryId, String avg) {
        RawMaterialType t = new RawMaterialType();
        t.setId(id);
        t.setFactoryId(factoryId);
        t.setCode("PORK");
        t.setName("猪肉");
        t.setUnit("kg");
        t.setMovingAvgPrice(new BigDecimal(avg));
        types.put(id, t);
    }

    private static MaterialBatch batch(String id, String factoryId, String warehouseId, String typeId,
                                       String receipt, String used, String price) {
        MaterialBatch b = new MaterialBatch();
        b.setId(id);
        b.setBatchNumber("BN-" + id);
        b.setFactoryId(factoryId);
        b.setWarehouseId(warehouseId);
        b.setMaterialTypeId(typeId);
        b.setReceiptQuantity(new BigDecimal(receipt));
        b.setUsedQuantity(new BigDecimal(used));
        b.setReservedQuantity(BigDecimal.ZERO);
        b.setQuantityUnit("kg");
        b.setUnitPrice(new BigDecimal(price));
        b.setExpireDate(LocalDate.now().plusDays(30));
        b.setStatus(MaterialBatchStatus.AVAILABLE);
        return b;
    }

    private static InternalTransferItem rawItem(Long id, String typeId, String qty) {
        InternalTransferItem item = new InternalTransferItem();
        item.setId(id);
        item.setItemType(TransferItemType.RAW_MATERIAL);
        item.setMaterialTypeId(typeId);
        item.setItemName("猪肉");
        item.setQuantity(new BigDecimal(qty));
        item.setUnit("kg");
        return item;
    }

    private InternalTransfer approvedRawTransfer(String source, String target, String sourceWh,
                                                 String typeId, String qty) {
        return transfer("TR-PROBE", source, target, sourceWh, TransferStatus.APPROVED, rawItem(11L, typeId, qty));
    }

    private InternalTransfer transfer(String id, String source, String target, String sourceWh,
                                      TransferStatus status, InternalTransferItem item) {
        InternalTransfer t = new InternalTransfer();
        t.setId(id);
        t.setTransferNumber("TRN-" + id);
        t.setSourceFactoryId(source);
        t.setTargetFactoryId(target);
        t.setSourceWarehouseId(sourceWh);
        t.setTargetWarehouseId("WH_B");
        t.setStatus(status);
        t.setTransferType(source.equals(target) ? TransferType.WAREHOUSE_TO_WAREHOUSE : TransferType.HQ_TO_BRANCH);
        item.setTransferId(id);
        t.getItems().add(item);
        lenient().when(transferRepository.findByIdAndEitherFactoryId(id, source)).thenReturn(Optional.of(t));
        lenient().when(transferRepository.findByIdAndEitherFactoryId(id, target)).thenReturn(Optional.of(t));
        return t;
    }

    private static CreateTransferRequest rawRequest(String typeId) {
        CreateTransferRequest.TransferItemDTO line = new CreateTransferRequest.TransferItemDTO();
        line.setItemType("RAW_MATERIAL");
        line.setMaterialTypeId(typeId);
        line.setItemName("猪肉");
        line.setQuantity(new BigDecimal("10"));
        line.setUnit("kg");
        line.setUnitPrice(new BigDecimal("5"));
        CreateTransferRequest request = new CreateTransferRequest();
        request.setTransferType("HQ_TO_BRANCH");
        request.setTargetFactoryId("F002");
        request.setTransferDate(LocalDate.now());
        request.setItems(List.of(line));
        return request;
    }
}
