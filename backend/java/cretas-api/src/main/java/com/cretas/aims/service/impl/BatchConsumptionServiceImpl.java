package com.cretas.aims.service.impl;

import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.dto.orchestration.MaterialAllocation;
import com.cretas.aims.dto.orchestration.MaterialCheckResult;
import com.cretas.aims.dto.orchestration.MaterialRequirement;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.service.BatchConsumptionService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.orchestration.BomExpansionService;
import com.cretas.aims.util.InventoryExpiry;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class BatchConsumptionServiceImpl implements BatchConsumptionService {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.security.DataScopeResolver previewScopes;

    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.material.MaterialPreviewPrices previewPrices;

    @Override
    @Transactional(readOnly = true)
    public Map<String, Object> previewAdjustment(String factoryId, Long batchId, String materialTypeId,
                                                  BigDecimal actualQuantity, String reason, Long actor) {
        var batch = productionBatchRepository.findByIdAndFactoryId(batchId, factoryId)
                .orElseThrow(() -> new ResourceNotFoundException("生产批次", "id", batchId));
        var type = rawMaterialTypeRepository.findByIdAndFactoryId(materialTypeId, factoryId)
                .orElseThrow(() -> new BusinessException("原料类型不存在"));
        if (actualQuantity == null || actualQuantity.signum() < 0) {
            throw new IllegalArgumentException("实际消耗量不能为负数");
        }
        var existing = consumptionRepository.findByProductionBatchIdAndMaterialTypeId(batchId, materialTypeId);
        BigDecimal total = adjustmentBase(existing);
        BigDecimal delta = actualQuantity.subtract(total);
        var before = new LinkedHashMap<String, Object>();
        before.put("batchId", batchId);
        before.put("batchNumber", batch.getBatchNumber());
        before.put("productionPlanId", batch.getProductionPlanId());
        before.put("materialName", type.getName());
        before.put("unit", type.getUnit());
        before.put("actualQuantity", total);
        var after = new LinkedHashMap<>(before);
        after.put("actualQuantity", actualQuantity);
        after.put("reason", reason);
        var rows = new ArrayList<Map<String, Object>>();
        var prices = previewPrices.forActor(factoryId, actor);
        BigDecimal fallback = delta.signum() == 0 ? null : adjustmentPrice(existing, materialTypeId, factoryId);
        BigDecimal costDelta = BigDecimal.ZERO;
        if (delta.signum() > 0) {
            var candidates = materialBatchRepository.findAvailableBatchesFEFOByWarehouse(
                    factoryId, materialTypeId, warehouseResolver.resolveWorkshopId(factoryId));
            LocalDate today = InventoryExpiry.today();
            BigDecimal remaining = delta;
            for (var stock : candidates) {
                if (remaining.signum() == 0) break;
                if (InventoryExpiry.isExpired(stock.getExpireDate(), today)) continue;
                BigDecimal take = remaining.min(stock.getCurrentQuantity());
                if (take.signum() <= 0) continue;
                com.cretas.aims.security.DataScopeResolver.requireRecordAccess(
                        previewScopes, factoryId, stock.getCreatedBy(), "material_batches");
                com.cretas.aims.service.gate.MaterialBatchStateGate.assertUsable(stock);
                BigDecimal price = stock.getUnitPrice() != null ? stock.getUnitPrice() : fallback;
                costDelta = costDelta.add(addAdjustment(rows, stock, take, price, prices));
                remaining = remaining.subtract(take);
            }
            if (remaining.signum() > 0) throw new BusinessException(409, "车间可用库存不足，无法完整调整消耗量")
                    .withHint(ErrorMessages.text("material.previewStockHint"));
        } else if (delta.signum() < 0) {
            // A reversal appends a negative consumption only. It does not put stock back.
            var stock = materialBatchRepository.findByIdAndFactoryId(existing.get(0).getBatchId(), factoryId)
                    .orElseThrow(() -> new BusinessException("原材料批次不存在"));
            costDelta = addAdjustment(rows, stock, delta, fallback, prices);
        }
        // Confirmation rechecks currentValues. Bind the ordered FEFO allocation as well as the total.
        before.put("stockRows", rows.stream().map(row -> {
            var prior = new LinkedHashMap<>(row);
            prior.keySet().removeIf(key -> key.endsWith("After") || key.equals("consumptionDelta") || key.equals("totalCost"));
            return prior;
        }).toList());
        if (delta.signum() != 0) {
            BigDecimal priorCost = MaterialConsumptionCostTotals.forBatch(consumptionRepository, batchId, factoryId);
            before.put("ledgerCost", prices.display(priorCost));
            after.put("costDelta", prices.display(costDelta));
            after.put("materialCost", prices.display(priorCost.add(costDelta)));
        }
        after.put("adjustments", rows);
        after.put("recalculateBatchCost", delta.signum() != 0);
        return Map.of("status", "PREVIEW", "currentValues", before, "newValues", after,
                "message", "请逐行核对生产批次耗料差异，确认后执行。");
    }

    private BigDecimal adjustmentPrice(List<MaterialConsumption> existing, String materialTypeId, String factoryId) {
        return existing.isEmpty() ? getMovingAvgPrice(materialTypeId, factoryId) : existing.get(0).getUnitPrice();
    }

    private static BigDecimal adjustmentCost(BigDecimal quantity, BigDecimal price) {
        if (price == null) throw new BusinessException("原料单价缺失");
        return quantity.multiply(price).setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal addAdjustment(List<Map<String, Object>> rows, MaterialBatch stock, BigDecimal delta,
                                     BigDecimal price, com.cretas.aims.service.material.MaterialPreviewPrices.View prices) {
        BigDecimal cost = adjustmentCost(delta, price);
        var row = new LinkedHashMap<String, Object>();
        row.put("materialBatchId", stock.getId());
        row.put("batchNumber", stock.getBatchNumber());
        row.put("unit", stock.getQuantityUnit());
        row.put("consumptionDelta", delta);
        row.put("availableBefore", stock.getCurrentQuantity());
        row.put("availableAfter", stock.getCurrentQuantity().subtract(delta.max(BigDecimal.ZERO)));
        row.put("usedBefore", stock.getUsedQuantity());
        row.put("usedAfter", stock.getUsedQuantity().add(delta.max(BigDecimal.ZERO)));
        row.put("statusBefore", stock.getStatus());
        row.put("statusAfter", delta.signum() > 0 && stock.getCurrentQuantity().compareTo(delta) == 0
                ? com.cretas.aims.entity.enums.MaterialBatchStatus.whenExhausted(stock.getStatus(),
                        com.cretas.aims.entity.enums.MaterialBatchStatus.USED_UP) : stock.getStatus());
        row.put("unitPrice", prices.display(price));
        row.put("totalCost", prices.display(cost));
        rows.add(row);
        return cost;
    }

    private BigDecimal adjustmentBase(List<MaterialConsumption> existing) {
        return existing.stream()
                .filter(c -> !"ADJUSTMENT".equals(c.getSourceType()) || c.getQuantity().compareTo(BigDecimal.ZERO) > 0)
                .map(MaterialConsumption::getQuantity)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static final Logger log = LoggerFactory.getLogger(BatchConsumptionServiceImpl.class);

    private static final String SOURCE_AUTO_BOM = "AUTO_BOM";
    private static final String SOURCE_ADJUSTMENT = "ADJUSTMENT";

    private final BomExpansionService bomExpansionService;
    private final MaterialBatchService materialBatchService;
    private final MaterialBatchRepository materialBatchRepository;
    private final MaterialConsumptionRepository consumptionRepository;
    private final ProductionBatchRepository productionBatchRepository;
    private final RawMaterialTypeRepository rawMaterialTypeRepository;
    private final WarehouseResolver warehouseResolver;

    /**
     * RAW_TO_PRODUCTION 血缘边接线点。字段注入 (required=false) 而非构造器参数 ——
     * 本类构造器被单测按位置参数直接 new，加必需依赖会把它们打红；血缘边是审计旁路。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.lineage.LineageEdgeRecorder lineageEdgeRecorder;

    /**
     * 排查 2026-11-10 A9: 自动扣料没扣成 (无实际产量 / 某批扣失败 / 缺料) 时挂一条 ACTIVE 生产告警当待办,
     * ⛔ 不再只写日志。字段注入不改构造器 (单测按位置参数 new); 要挂待办却没注入时直接报错。
     */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.repository.ProductionAlertRepository productionAlertRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher alertEventPublisher;

    /**
     * 经 Spring 代理调自己的 {@link #raiseAutoConsumeAlert} —— 本类内部直接调用会绕过代理,
     * REQUIRES_NEW 不生效, 待办会跟着扣料事务一起回滚 (独立审查 M5)。单测没注入时退回直接调用。
     */
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private BatchConsumptionService self;

    private BatchConsumptionService alerts() {
        return self != null ? self : this;
    }

    /** 告警类型: 批次完工自动扣料没扣 / 没扣全, 需要人工按实际领用补录。 */
    public static final String ALERT_AUTO_CONSUME = "AUTO_BOM_CONSUME_PENDING";

    @Override
    // REQUIRES_NEW: 自动扣料失败必须真正"不影响后续流程". 调用方 onBatchCompleted 是 @Transactional,
    // 若本方法用默认 REQUIRED 会加入同一事务, 任一 save 失败(FK/缺料 shortfall 等)就把整个事务标记
    // rollback-only 并污染 Session, 导致调用方后续自动入库 createFinishedGoodsFromBatch flush 失败而
    // 成品静默不创建 (prod E2E 实测). 独立事务隔离扣料失败, 入库在调用方干净事务里照常进行.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void autoConsumeForBatch(ProductionBatch batch) {
        autoConsumeForBatch(batch, batch.getActualQuantity());
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void autoConsumeForBatch(ProductionBatch batch, BigDecimal productionQty) {
        String factoryId = batch.getFactoryId();
        // recorded_by 是 NOT NULL + FK 到 users; 硬编码 0L 是无效用户, save 会抛 FK 违例并污染
        // Hibernate Session, 导致同事务后续 createFinishedGoodsFromBatch 无法 flush -> 自动入库静默失败
        // (prod E2E 抓到: 凡有 BOM 的成品 plain-complete 都不会自动建成品批次). 用批次主管/创建人兜底.
        Long recordedBy = batch.getSupervisorId() != null ? batch.getSupervisorId()
                : (batch.getCreatedBy() != null ? batch.getCreatedBy() : 1L);
        // 排查 2026-11-10 A9: 只按实际产量扣。⛔ 不拿计划量冒充实际 —— 没有实际产量就不扣, 挂待办让人按实际领用补录。
        if (productionQty == null || productionQty.compareTo(BigDecimal.ZERO) <= 0) {
            // 产品没配 BOM 本来就不会自动扣料 —— 那种情况不挂待办 (独立审查 M6: 误报的待办会让人不再信它)
            if (bomExpansionService.expandBOM(factoryId, batch.getProductTypeId(), BigDecimal.ONE).isEmpty()) {
                log.info("批次没有实际产量且产品无 BOM, 不自动扣料: batchId={}", batch.getId());
                return;
            }
            log.warn("批次没有实际产量, 不自动扣料, 已挂待办: batchId={}", batch.getId());
            alerts().raiseAutoConsumeAlert(batch, "WARNING", "批次 " + batch.getBatchNumber()
                    + " 完工时没有填实际产量, 系统没有按配方自动扣料。请补填实际产量后按实际领用补录消耗 (未扣料, 成本未计)");
            return;
        }

        // 幂等检查：已有AUTO_BOM记录则跳过
        List<MaterialConsumption> existing = consumptionRepository
                .findByProductionBatchIdAndSourceType(batch.getId(), SOURCE_AUTO_BOM);
        if (!existing.isEmpty()) {
            log.info("批次已执行过自动扣料，跳过: batchId={}, existingRecords={}", batch.getId(), existing.size());
            return;
        }

        // 1. BOM展开
        List<MaterialRequirement> requirements = bomExpansionService.expandBOM(
                factoryId, batch.getProductTypeId(), productionQty);
        if (requirements.isEmpty()) {
            log.info("产品无BOM配置，跳过自动扣料: batchId={}, productTypeId={}",
                    batch.getId(), batch.getProductTypeId());
            return;
        }

        // 2. 物料检查 + FEFO分配
        MaterialCheckResult checkResult = bomExpansionService.checkMaterialAvailability(
                factoryId, requirements);

        // 构建物料需求的快速查询map
        Map<String, MaterialRequirement> reqMap = requirements.stream()
                .collect(Collectors.toMap(MaterialRequirement::getMaterialTypeId, r -> r));

        BigDecimal totalMaterialCost = BigDecimal.ZERO;
        boolean wroteConsumption = false;

        // 3. 按分配方案逐批次消耗
        // 按materialTypeId分组allocations
        Map<String, List<MaterialAllocation>> allocationsByType = checkResult.getAllocations().stream()
                .collect(Collectors.groupingBy(MaterialAllocation::getMaterialTypeId));

        for (Map.Entry<String, List<MaterialAllocation>> entry : allocationsByType.entrySet()) {
            String materialTypeId = entry.getKey();
            List<MaterialAllocation> allocations = entry.getValue();
            MaterialRequirement req = reqMap.get(materialTypeId);
            BigDecimal plannedQtyForType = req != null ? req.getRequiredQuantity() : BigDecimal.ZERO;

            for (MaterialAllocation alloc : allocations) {
                {
                    // 扣减物料批次库存
                    materialBatchService.useBatchQuantity(
                            factoryId, alloc.getMaterialBatchId(), alloc.getAllocatedQuantity());

                    // 获取批次单价
                    BigDecimal unitPrice = getUnitPrice(alloc.getMaterialBatchId(), materialTypeId, factoryId);
                    BigDecimal cost = alloc.getAllocatedQuantity().multiply(unitPrice)
                            .setScale(2, RoundingMode.HALF_UP);

                    // 创建消耗记录
                    MaterialConsumption consumption = new MaterialConsumption();
                    consumption.setFactoryId(factoryId);
                    consumption.setProductionPlanId(batch.getProductionPlanId());
                    consumption.setProductionBatchId(batch.getId());
                    consumption.setBatchId(alloc.getMaterialBatchId());
                    consumption.setMaterialTypeId(materialTypeId);
                    consumption.setQuantity(alloc.getAllocatedQuantity());
                    consumption.setPlannedQuantity(plannedQtyForType);
                    consumption.setUnitPrice(unitPrice);
                    consumption.setTotalCost(cost);
                    consumption.setConsumptionTime(LocalDateTime.now());
                    consumption.setConsumedAt(LocalDateTime.now());
                    consumption.setRecordedBy(recordedBy); // 系统自动 (批次主管/创建人, 不用无效 0L)
                    consumption.setSourceType(SOURCE_AUTO_BOM);
                    consumption.setNotes("BOM自动扣料");

                    consumptionRepository.save(consumption);
                    wroteConsumption = true;
                    recordRawLineage(factoryId, alloc.getMaterialBatchId(), batch.getId(),
                            alloc.getAllocatedQuantity(), SOURCE_AUTO_BOM, recordedBy, consumption.getId());
                    totalMaterialCost = totalMaterialCost.add(cost);

                    // 同一物料类型的后续批次，plannedQuantity置0（计划量只在首条记录上）
                    plannedQtyForType = BigDecimal.ZERO;
                }
                // 排查 2026-11-10 A9: 某批扣失败 ⇒ 异常直接抛出, 本方法 REQUIRES_NEW 事务整段回滚 (不留「扣一半」),
                // 调用方 SupplyChainOrchestrator 捕获后挂待办 (raiseAutoConsumeAlert)。⛔ 不再 catch 后只写日志继续。
            }
        }

        // 4. 库存不足的物料: 只记账不落库 —— 缺料没有可写的 batch_id
        //
        // 🔴 2026-08-19 修复 (prod 实测, 2026-06-26 起 412 次):
        //   原实现写 `consumption.setBatchId("SHORTFALL")` 当缺料标记, 而 material_consumptions.batch_id
        //   是 NOT NULL + FK 到 material_batches(id) (约束 fkpw2b6lau9b8kipm0jrg0mgsvy)。
        //   "SHORTFALL" 不是任何一个批次的 id ⇒ 这条 INSERT **在任何输入下都不可能成功**。
        //
        //   代价不是"少了一条缺料记录", 是**整段自动扣料被回滚**: 本方法是
        //   @Transactional(REQUIRES_NEW), 第 3 步已经 save 成功的那些消耗记录、
        //   useBatchQuantity 扣减的库存、第 5 步的 batch.materialCost 全部随之失效,
        //   而调用方 SupplyChainOrchestrator.onBatchCompleted 把异常吞掉只打一行
        //   "自动扣料失败(不影响后续流程)" ⇒ 用户侧报工/日结显示成功, 静默零扣料。
        //   实测: material_consumptions 表里 source_type='AUTO_BOM' 的行数为 0。
        //
        // ⛔ 为什么不是"把这行改成能写进去"(改 FK / 置 null / 挑个真批次):
        //   缺料分支拿不到任何 allocation (BomExpansionService 是 else-if: 库存不足的物料
        //   **不进 allocations**), 也从不调 useBatchQuantity ⇒ 库存一克没动。
        //   把它落库 = 记一笔**从未发生过的消耗**, 并把这笔钱计进 materialCost ——
        //   那是比丢记录更坏的账。⇒ 缺料只报警, 不记消耗、不计成本。
        //
        //   要保留"计划要多少 / 实际差多少"的台账, 是独立需求, 应该有自己的表
        //   (不复用 material_consumptions 这张"实际消耗"表), 交由 owner 决定。
        StringBuilder shortText = new StringBuilder();
        for (var shortfall : checkResult.getShortfalls()) {
            log.warn("BOM自动扣料缺料(未记消耗, 未计成本): batchId={}, materialTypeId={}, 名称={}, "
                            + "需={}, 可用={}, 缺={}",
                    batch.getId(), shortfall.getMaterialTypeId(), shortfall.getMaterialTypeName(),
                    shortfall.getRequiredQuantity(), shortfall.getAvailableQuantity(),
                    shortfall.getShortfallQuantity());
            shortText.append(shortText.length() == 0 ? "" : "; ")
                    .append(shortfall.getMaterialTypeName() != null ? shortfall.getMaterialTypeName() : shortfall.getMaterialTypeId())
                    .append(" 缺 ").append(shortfall.getShortfallQuantity());
        }
        if (shortText.length() > 0) {
            // 排查 2026-11-10 A9: 缺料部分没扣、成本没计 —— 挂待办, ⛔ 不只写日志
            alerts().raiseAutoConsumeAlert(batch, "WARNING", "批次 " + batch.getBatchNumber()
                    + " 按配方自动扣料时库存不足, 以下物料没有扣 (成本未计): " + shortText
                    + "。请按实际领用补录消耗");
        }

        // 5. 更新批次物料成本：读取本批次、本工厂已持久化的 signed totalCost，
        // 使 AUTO_BOM 不覆盖手工领料或既有调整成本。
        List<MaterialConsumption> persistedConsumptions = consumptionRepository
                .findByProductionBatchIdAndFactoryId(batch.getId(), factoryId);
        if (wroteConsumption && (persistedConsumptions == null || persistedConsumptions.isEmpty())) {
            throw new BusinessException(500,
                    "自动扣料已写入但无法读取本批次已持久化成本，拒绝伪造物料成本");
        }
        batch.setMaterialCost(MaterialConsumptionCostTotals.sum(persistedConsumptions));
        batch.calculateMetrics();
        productionBatchRepository.save(batch);

        log.info("自动扣料完成: batchId={}, 物料种类={}, 总成本={}",
                batch.getId(), allocationsByType.size() + checkResult.getShortfalls().size(),
                totalMaterialCost);
    }

    /**
     * 自动扣料没扣成 / 没扣全的待办 (ACTIVE 生产告警)。REQUIRES_NEW: 调用方的扣料事务回滚了也要留下这条。
     * 仓储没注入直接报错 —— 待办挂不上就等于又回到「只写日志」。
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void raiseAutoConsumeAlert(ProductionBatch batch, String level, String description) {
        saveProductionAlert(batch.getFactoryId(), batch.getId(), null, ALERT_AUTO_CONSUME,
                "auto_bom_consumption", level, description);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void raiseUnitConfigurationAlert(String factoryId, Long batchId, String productName, String description) {
        String alertType = batchId == null
                ? com.cretas.aims.event.ProductionAlertEvent.ORDER_UNIT_CONFIGURATION
                : com.cretas.aims.event.ProductionAlertEvent.BATCH_UNIT_CONFIGURATION;
        saveProductionAlert(factoryId, batchId, productName, alertType,
                "supply_chain_unit", "CRITICAL", description);
    }

    private void saveProductionAlert(String factoryId, Long batchId, String productName, String alertType,
                                     String metricName, String level, String description) {
        if (productionAlertRepository == null) {
            throw new IllegalStateException("生产告警仓储未注入，待办无法创建");
        }
        com.cretas.aims.entity.ProductionAlert saved = productionAlertRepository.save(
                com.cretas.aims.entity.ProductionAlert.builder()
                        .factoryId(factoryId)
                        .alertType(alertType)
                        .level(level)
                        .status("ACTIVE")
                        .metricName(metricName)
                        .batchId(batchId)
                        .productName(productName)
                        .description(description)
                        .build());
        if (alertEventPublisher != null) {
            alertEventPublisher.publishEvent(new com.cretas.aims.event.ProductionAlertEvent(this, saved.getId(),
                    saved.getFactoryId(), saved.getAlertType(), saved.getLevel(), saved.getDescription()));
        }
    }

    @Override
    @Transactional
    public void adjustConsumption(String factoryId, Long batchId, String materialTypeId,
                                  BigDecimal actualQuantity, String reason) {
        // 查找现有消耗记录
        List<MaterialConsumption> existing = consumptionRepository
                .findByProductionBatchIdAndMaterialTypeId(batchId, materialTypeId);

        BigDecimal currentTotal = adjustmentBase(existing);

        BigDecimal delta = actualQuantity.subtract(currentTotal);
        if (delta.compareTo(BigDecimal.ZERO) == 0) {
            return; // 无差异
        }

        BigDecimal unitPrice = adjustmentPrice(existing, materialTypeId, factoryId);

        ProductionBatch batch = productionBatchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("生产批次", "id", batchId));
        if (!factoryId.equals(batch.getFactoryId())) {
            throw new BusinessException(403, "无权操作该批次")
                    .withHint("请切换到该批次所属的工厂后再操作");
        }

        if (delta.compareTo(BigDecimal.ZERO) > 0) {
            // D1: warehouse strategy per PR #310 §5 — 报工消耗 WH-WKS fixed (报工只在车间).
            String warehouseId = warehouseResolver.resolveWorkshopId(factoryId);
            List<MaterialBatch> fefoBatches = materialBatchRepository
                    .findAvailableBatchesFEFOByWarehouse(factoryId, materialTypeId, warehouseId);
            BigDecimal remaining = delta;
            LocalDate expiryToday = InventoryExpiry.today();

            for (MaterialBatch mb : fefoBatches) {
                if (remaining.compareTo(BigDecimal.ZERO) <= 0) break;
                // 过期批不扣 (到期次日 00:00–02:05 状态还是 AVAILABLE, 且 FEFO 排在最前)
                if (InventoryExpiry.isExpired(mb.getExpireDate(), expiryToday)) continue;

                BigDecimal available = mb.getReceiptQuantity()
                        .subtract(mb.getUsedQuantity() != null ? mb.getUsedQuantity() : BigDecimal.ZERO)
                        .subtract(mb.getReservedQuantity() != null ? mb.getReservedQuantity() : BigDecimal.ZERO);
                BigDecimal alloc = remaining.min(available);

                if (alloc.compareTo(BigDecimal.ZERO) > 0) {
                    materialBatchService.useBatchQuantity(factoryId, mb.getId(), alloc);
                    BigDecimal batchUnitPrice = mb.getUnitPrice() != null ? mb.getUnitPrice() : unitPrice;

                    MaterialConsumption adj = new MaterialConsumption();
                    adj.setFactoryId(factoryId);
                    adj.setProductionPlanId(batch.getProductionPlanId());
                    adj.setProductionBatchId(batchId);
                    adj.setBatchId(mb.getId());
                    adj.setMaterialTypeId(materialTypeId);
                    adj.setQuantity(alloc);
                    adj.setPlannedQuantity(BigDecimal.ZERO);
                    adj.setUnitPrice(batchUnitPrice);
                    adj.setTotalCost(adjustmentCost(alloc, batchUnitPrice));
                    adj.setConsumptionTime(LocalDateTime.now());
                    adj.setConsumedAt(LocalDateTime.now());
                    adj.setRecordedBy(1L);
                    adj.setSourceType(SOURCE_ADJUSTMENT);
                    adj.setNotes("差异调整(+): " + reason);
                    consumptionRepository.save(adj);
                    // 正向差异调整 = 真的又从某个原料批次扣了料进这个生产批次
                    // (上面刚调过 useBatchQuantity)，所以它是一条真实的 RAW_TO_PRODUCTION 边。
                    // ⚠️ 与之相对，下面那条负数调整是**冲销**，append-only 的边表达不了「减少」，
                    //    recorder 会按 quantity<=0 判 SKIPPED —— 两者都在 PR 描述里登记。
                    recordRawLineage(factoryId, mb.getId(), batchId, alloc, SOURCE_ADJUSTMENT,
                            adj.getRecordedBy(), adj.getId());

                    remaining = remaining.subtract(alloc);
                }
            }
        } else {
            // 退回: 创建负数调整记录
            //
            // 🔴 2026-08-19: 同一个类里 SHORTFALL 那处 (见上方第 4 步) 的**第二处同形**。
            //   原写法是 `existing.isEmpty() ? "ADJUSTMENT" : existing.get(0).getBatchId()` ——
            //   "ADJUSTMENT" 同样不是任何 material_batches.id, 走到就必然 FK 违例。
            //   prod 实测该分支从未触发 (error 流里 `Key (batch_id)=(ADJUSTMENT)` 计数为 0,
            //   同一把尺子量 SHORTFALL 是 412), 因为 existing 为空时 currentTotal=0 ⇒
            //   delta<0 需要调用方传负的 actualQuantity。属**潜伏**同形, 不是在飞事故。
            //
            //   语义上"退回一笔从来没有过的消耗"本身就不成立 ⇒ 显式拒绝, 不再构造不可能落库的行。
            if (existing.isEmpty()) {
                log.warn("差异调整跳过: 没有可退回的既有消耗记录, batchId={}, materialTypeId={}, delta={}, reason={}",
                        batchId, materialTypeId, delta, reason);
                return;
            }
            MaterialConsumption adj = new MaterialConsumption();
            adj.setFactoryId(factoryId);
            adj.setProductionPlanId(batch.getProductionPlanId());
            adj.setProductionBatchId(batchId);
            adj.setBatchId(existing.get(0).getBatchId());
            adj.setMaterialTypeId(materialTypeId);
            adj.setQuantity(delta); // 负数
            adj.setPlannedQuantity(BigDecimal.ZERO);
            adj.setUnitPrice(unitPrice);
            adj.setTotalCost(adjustmentCost(delta, unitPrice));
            adj.setConsumptionTime(LocalDateTime.now());
            adj.setConsumedAt(LocalDateTime.now());
            adj.setRecordedBy(1L);
            adj.setSourceType(SOURCE_ADJUSTMENT);
            adj.setNotes("差异调整(-): " + reason);
            consumptionRepository.save(adj);
        }

        // 重算批次成本
        BigDecimal newCost = MaterialConsumptionCostTotals.forBatch(
                consumptionRepository, batchId, factoryId);
        batch.setMaterialCost(newCost);
        batch.calculateMetrics();
        productionBatchRepository.save(batch);

        log.info("差异调整完成: batchId={}, materialType={}, delta={}, newCost={}",
                batchId, materialTypeId, delta, newCost);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, Object> getConsumptionSummary(String factoryId, Long batchId) {
        List<MaterialConsumption> consumptions = consumptionRepository
                .findByProductionBatchIdAndFactoryId(batchId, factoryId);

        // 按物料类型聚合
        Map<String, List<MaterialConsumption>> byType = consumptions.stream()
                .filter(c -> c.getMaterialTypeId() != null)
                .collect(Collectors.groupingBy(MaterialConsumption::getMaterialTypeId));

        // 批量查询物料类型名称
        Set<String> typeIds = byType.keySet();
        Map<String, String> typeNameMap = new HashMap<>();
        if (!typeIds.isEmpty()) {
            for (String typeId : typeIds) {
                rawMaterialTypeRepository.findById(typeId)
                        .ifPresent(t -> typeNameMap.put(typeId, t.getName()));
            }
        }

        List<Map<String, Object>> items = new ArrayList<>();
        BigDecimal totalPlannedCost = BigDecimal.ZERO;
        BigDecimal totalActualCost = BigDecimal.ZERO;

        for (Map.Entry<String, List<MaterialConsumption>> entry : byType.entrySet()) {
            String typeId = entry.getKey();
            List<MaterialConsumption> typeConsumptions = entry.getValue();

            BigDecimal plannedQty = typeConsumptions.stream()
                    .map(c -> c.getPlannedQuantity() != null ? c.getPlannedQuantity() : BigDecimal.ZERO)
                    .max(BigDecimal::compareTo)
                    .orElse(BigDecimal.ZERO);

            BigDecimal actualQty = typeConsumptions.stream()
                    .map(MaterialConsumption::getQuantity)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            BigDecimal cost = typeConsumptions.stream()
                    .map(c -> c.getTotalCost() != null ? c.getTotalCost() : BigDecimal.ZERO)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            // Weighted average unit price = totalCost / totalActualQty
            BigDecimal weightedUnitPrice = actualQty.compareTo(BigDecimal.ZERO) > 0
                    ? cost.divide(actualQty, 4, RoundingMode.HALF_UP)
                    : typeConsumptions.stream()
                        .map(MaterialConsumption::getUnitPrice)
                        .filter(Objects::nonNull)
                        .findFirst()
                        .orElse(BigDecimal.ZERO);

            // ⚠️ 同一方法里的第二处「算不出来就给个数」: 没有计划量时偏差**没有定义**,
            //   而 0% 会被读成「正好按计划」—— 恰恰是最让人放心的那个值。
            //   ⇒ null。消费端目前只有 RN 的可选类型声明, 没有渲染点(已数)。
            BigDecimal variancePercent = plannedQty.compareTo(BigDecimal.ZERO) > 0
                    ? actualQty.subtract(plannedQty)
                        .divide(plannedQty, 4, RoundingMode.HALF_UP)
                        .multiply(BigDecimal.valueOf(100))
                        .setScale(1, RoundingMode.HALF_UP)
                    : null;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("materialTypeId", typeId);
            item.put("materialTypeName", typeNameMap.getOrDefault(typeId, typeId));
            // 含 BOM 自动扣料 / 报工自动带出行: 实际量就是配比算出的量 (独立审查 V2.1 M4)
            item.put("automatic", typeConsumptions.stream().anyMatch(c -> com.cretas.aims.service.processsecret.ProcessSecretRecipeDerived.isAutomaticConsumption(c.getSourceType())));
            item.put("plannedQty", plannedQty);
            item.put("actualQty", actualQty);
            item.put("variancePercent", variancePercent);
            item.put("unitPrice", weightedUnitPrice);
            item.put("cost", cost);
            items.add(item);

            BigDecimal plannedCost = plannedQty.multiply(weightedUnitPrice).setScale(2, RoundingMode.HALF_UP);
            totalPlannedCost = totalPlannedCost.add(plannedCost);
            totalActualCost = totalActualCost.add(cost);
        }

        // 🔴 2026-08-28 逐屏走查: 这里原本在 totalPlannedCost == 0 时返回 100。
        //
        // 实拍(f006 →「生产管理 / BOM达成率分析」): 8 个批次里 **7 个**「计划总量 0 /
        // 实际总量 19.75~152.13」, 达成率一律显示 **100%**, 而顶部四张 KPI 卡
        // (平均达成率 100% / 超耗批次数 0 / 最低达成率 100%)**全部由这些 100 推出来** ——
        // 用户读到的是「8 个批次执行完美、零超耗」, 真相是 7 个批次**根本没有计划数据**。
        //
        // ▎没有计划成本时, 达成率**不是 100%, 是没有定义**。
        // ▎兜底成 100 把「我不知道」翻译成了「满分」, 比翻译成 0 更糟 —— 0 至少会引人去查。
        //
        // ⇒ 返回 null。消费端(web-admin / RN)一律渲染成「—」并说明原因,
        //   参照同仓 SKU毛利率分析那屏的做法:「为避免误导, 明细暂不展示估算数据」。
        BigDecimal achievementRate = null;
        if (totalPlannedCost.compareTo(BigDecimal.ZERO) > 0) {
            BigDecimal deviation = totalActualCost.subtract(totalPlannedCost).abs()
                    .divide(totalPlannedCost, 4, RoundingMode.HALF_UP);
            achievementRate = BigDecimal.ONE.subtract(deviation)
                    .max(BigDecimal.ZERO)
                    .multiply(BigDecimal.valueOf(100))
                    .setScale(1, RoundingMode.HALF_UP);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("totalPlannedCost", totalPlannedCost);
        result.put("totalActualCost", totalActualCost);
        result.put("overallAchievementRate", achievementRate);
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    public BigDecimal calculateBatchMaterialCost(Long batchId) {
        return consumptionRepository.calculateTotalCostByProductionBatch(batchId);
    }

    // ===== 内部方法 =====

    /** BOM 自动扣料 / 正向差异调整的原料→生产批次血缘边写点（本类唯一一处）。 */
    private void recordRawLineage(String factoryId, String materialBatchId, Long productionBatchId,
                                  BigDecimal quantity, String sourceType, Long operatorId,
                                  Integer consumptionId) {
        if (lineageEdgeRecorder == null) {
            return;
        }
        Map<String, Object> meta = new HashMap<>();
        meta.put("consumptionSourceType", sourceType);
        meta.put("origin", "BATCH_CONSUMPTION");
        lineageEdgeRecorder.recordRawToProduction(factoryId, materialBatchId, productionBatchId,
                quantity, null, operatorId,
                consumptionId == null ? null : "consumption:" + consumptionId, meta);
    }

    private BigDecimal getUnitPrice(String materialBatchId, String materialTypeId, String factoryId) {
        return materialBatchRepository.findById(materialBatchId)
                .filter(b -> b.getUnitPrice() != null)
                .map(MaterialBatch::getUnitPrice)
                .orElseGet(() -> getMovingAvgPrice(materialTypeId, factoryId));
    }

    private BigDecimal getMovingAvgPrice(String materialTypeId, String factoryId) {
        return rawMaterialTypeRepository.findById(materialTypeId)
                .map(t -> {
                    if (t.getMovingAvgPrice() != null) return t.getMovingAvgPrice();
                    if (t.getUnitPrice() != null) return t.getUnitPrice();
                    return BigDecimal.ZERO;
                })
                .orElse(BigDecimal.ZERO);
    }
}
