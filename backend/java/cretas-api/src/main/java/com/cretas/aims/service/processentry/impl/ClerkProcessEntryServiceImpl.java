package com.cretas.aims.service.processentry.impl;

import com.cretas.aims.dto.processentry.LaborSegment;
import com.cretas.aims.dto.processentry.MaterializeContext;
import com.cretas.aims.dto.processentry.MaterializedBatch;
import com.cretas.aims.dto.processentry.ProcessChainEntryRequest;
import com.cretas.aims.dto.processentry.ProcessChainEntryRequest.BatchEntry;
import com.cretas.aims.dto.processentry.ProcessChainEntryRequest.RawInput;
import com.cretas.aims.dto.processentry.ProcessChainEntryRequest.StepEntry;
import com.cretas.aims.dto.processentry.ProcessChainEntryRequest.UpstreamSource;
import com.cretas.aims.dto.processentry.ProcessChainEntryResult;
import com.cretas.aims.dto.processentry.ResolvedEdge;
import com.cretas.aims.entity.workprocess.ProcessParamCheck;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.ProcessEntryIdempotency;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductWorkProcess;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.WorkProcess;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ReportMode;
import com.cretas.aims.entity.factory.WarehouseCodes;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.entity.config.FactoryCostSettings;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProcessEntryIdempotencyRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductWorkProcessRepository;
import com.cretas.aims.repository.WorkProcessRepository;
import com.cretas.aims.repository.config.FactoryCostSettingsRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.quality.QcSampleStockMovementRepository;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.bom.BomSeasoningItem;
import com.cretas.aims.constant.SeasoningProcessCategory;
import com.cretas.aims.entity.bom.BomProcessInjectionConfig;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.bom.BomSeasoningItemRepository;
import com.cretas.aims.repository.bom.BomProcessInjectionConfigRepository;
import com.cretas.aims.service.processentry.ClerkProcessEntryService;
import com.cretas.aims.service.quality.sample.QcSampleNet;
import com.cretas.aims.service.recipe.RecipeCostCalculator;
import com.cretas.aims.service.recipe.SeasoningCost;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 文员逐道录入物化编排 — SP-B1 Task 3.
 *
 * <h3>核心算法</h3>
 * <ol>
 *   <li>拓扑排序: finished=false 批次先于 finished=true，保证混锅来源已物化。</li>
 *   <li>逐批逐道写 MaterialConsumption (原料/调料/混锅)，成本 = qty × 上游单价。</li>
 *   <li>半成品批产出 → MaterialBatch(sourceDocType=PRODUCTION_BATCH, sourceDocId=batchId)，
 *       供 OrderCostBreakdownService.traceCost 按比例回溯。</li>
 *   <li>幂等: 同 (factoryId, planId, idempotencyKey) 命中 → 返回缓存结果，不重复写入。</li>
 * </ol>
 *
 * <h3>与 submitReport 的关系</h3>
 * submitReport 要求 workProcessTaskId (WorkProcess 基础设施) 且批次须 IN_PROGRESS —— 这是
 * 操作员手机端报工的路径，文员录入走的是快捷录入路径，直接写 MaterialConsumption + ProductionBatch，
 * 不经过 WorkProcess 路由。ProductionBatch 被创建为 IN_PROGRESS 状态（文员录入意味着工作已完成）。
 *
 * <h3>warehouseId</h3>
 * MaterialBatch.warehouseId NOT NULL —— 半成品批产出放 WH-WKS（车间仓）；
 * 若工厂无 WH-WKS，退回第一个可用仓库 id。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ClerkProcessEntryServiceImpl implements ClerkProcessEntryService {

    /** 逐道录入把返工计划翻成生产中时占用来源半成品; @Lazy 断开经 WIP 服务绕回的环。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.cretas.aims.service.production.SecondaryPlanFeedService secondaryPlanFeedService;

    // ¥26/工时 兜底 (当 factory_cost_settings 未配置时使用)
    private static final BigDecimal LABOR_RATE_DEFAULT = new BigDecimal("26");

    private final ProductionBatchRepository batchRepo;
    private final MaterialBatchRepository materialBatchRepo;
    private final MaterialConsumptionRepository consumptionRepo;
    private final ProcessEntryIdempotencyRepository idempotencyRepo;
    private final FactoryWarehouseRepository warehouseRepo;
    /** BOM 配方是调料成本唯一真值。 */
    private final BomRecipeRepository bomRecipeRepo;
    private final BomSeasoningItemRepository bomSeasoningItemRepo;
    private final ProductionReportRepository reportRepo;
    private final ObjectMapper objectMapper;
    /** SP-C: 工时单价配置 repo; null-tolerant (兼容测试 @InjectMocks 未注入时走 fallback). */
    private final FactoryCostSettingsRepository costSettingsRepository;
    /** SP-D Fix 2: 跨租户守卫 — 验证 planId 归属 factoryId. null-tolerant (测试 @InjectMocks 未注入时 skip check). */
    private final ProductionPlanRepository planRepository;
    /** headed-audit 修复 (2026-07-03): 批次创建时解析产品名称. null-tolerant (测试 @InjectMocks 未注入时 skip). */
    private final ProductTypeRepository productTypeRepository;

    /**
     * 副产落生产仓的接线点。字段注入 (required=false) 不改构造器, 与本类既有依赖装配方式一致。
     * 未注入时不落库 = 本次接线前的行为(报工只记副产, 不进 material_batches)。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.processentry.ByproductBatchMaterializer byproductBatchMaterializer;
    /** 原料来源归属判断取物料大类 (#1606 审查 M4)。required=false: 未注入按最严格口径 (等同原料)。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.RawMaterialTypeRepository rawMaterialTypeRepository;
    /**
     * F3: 逐工序自定义字段 schema 校验 —— chain 路径 (recordChain) 复用与 sheet 路径同一诚实-400 契约。
     * null-tolerant (测试 @InjectMocks 未注入时 skip 校验; 校验只在 step.customFields 非空时触发, 极少查库)。
     */
    private final ProductWorkProcessRepository productWorkProcessRepository;
    private final WorkProcessRepository workProcessRepository;

    /** 工艺参数产品标准: 读计划锁定的工艺版本快照; 未注入 = 旧行为。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.ProductProcessWorkflowRevisionRepository workflowRevisionRepository;
    /** 每道注射工序的绝对注射量配置。 */
    private final BomProcessInjectionConfigRepository bomProcessInjectionConfigRepository;

    /**
     * RAW_TO_PRODUCTION 血缘边接线点。字段注入 (required=false) 不改构造器 ——
     * 本类的构造器被 50+ 测试文件按位置参数直接 new，加一个必需依赖会把它们全打红，
     * 而血缘边是审计旁路，不该有那么大的爆炸半径（与上面 byproductBatchMaterializer 同款）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.lineage.LineageEdgeRecorder lineageEdgeRecorder;

    /**
     * 质检放行 (缺口 11/13): 在制半成品批次产出时判「要不要扣成待检」。同上字段注入 required=false ——
     * 未注入 (既有按位置 new 的单测) ⇒ 从不扣 = 旧行为。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.quality.release.QcInspectionPolicy qcInspectionPolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private QcSampleStockMovementRepository sampleMovementRepository;

    @PersistenceContext
    private EntityManager entityManager;

    /**
     * S4-08 缺料开工闸: 逐道录入把待处理计划翻成生产中, 等于开工 —— 与 startProduction 过同一道闸。
     * 同上字段注入 required=false (既有按位置 new 的单测不受影响); 闸本身默认关 (工厂开关)。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.shortage.ShortageStartGate shortageStartGate;
    /** 1551-11 开工被拦时说清在等谁批 (只影响措辞); 字段注入理由同上。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.production.ForceInsertApproverDescriber forceInsertApproverDescriber;

    /**
     * D-W-01: 建批时判「计划单位与产出单位是不是同一个」(kg / 千克 / 公斤 是同一个)。同上字段注入
     * required=false; 未注入时按字面记计划单位 —— 写法不同但其实相同的单位会让效率留空, 不会算出假数。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.unit.UnitContractService unitContractService;

    /** Process-parameter deviation hook; optional so existing constructor-based unit fixtures remain valid. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.shortage.ProcessParamDeviationCaseService processParamDeviationCaseService;

    /** 在制批次 (逐道录入 CLK-W) 这次产出要不要扣成待检。 */
    private boolean holdWipOutput(String factoryId, ProductionBatch batch, String outputProductId) {
        if (qcInspectionPolicy == null) {
            return false;
        }
        return qcInspectionPolicy.shouldHoldSemi(factoryId,
                new com.cretas.aims.service.quality.release.QcInspectionPolicy.OutputRef(
                        outputProductId, null,
                        com.cretas.aims.service.quality.release.QcInspectionPolicy.batchNumbers(
                                batch == null ? null : batch.getBatchNumber()),
                        batch == null ? null : batch.getProductionPlanId(),
                        batch == null ? null : batch.getId()));
    }

    // ─────────────────────────────────────────────────────────────
    // Public API
    // ─────────────────────────────────────────────────────────────

    @Override
    @Transactional
    public ProcessChainEntryResult recordChain(String factoryId, String planId,
                                               ProcessChainEntryRequest req, Long operatorId) {
        if (planId == null || planId.isBlank()) throw new BusinessException(400, "planId 必填");
        if (operatorId == null) {
            throw new BusinessException(401, "未登录，无法录入报工 (operatorId 为 null)");
        }

        // SP-D Fix 2: 跨租户守卫 — planId 必须归属本 factoryId
        // null-tolerant: planRepository 为 null 时 (测试 @InjectMocks 未注入) 跳过, 不 NPE.
        com.cretas.aims.entity.ProductionPlan ownerPlan = null;
        if (planRepository != null) {
            ownerPlan = planRepository.findByIdAndFactoryId(planId, factoryId)
                    .orElseThrow(() -> new BusinessException(404, "生产计划不存在: " + planId));
        }

        // 1. 幂等检查
        Optional<ProcessEntryIdempotency> cached = idempotencyRepo
                .findByFactoryIdAndPlanIdAndIdempotencyKey(factoryId, planId, req.getIdempotencyKey());
        if (cached.isPresent()) {
            ProcessChainEntryResult result = deserializeResult(cached.get().getResultJson());
            result.setIdempotentReplay(true);
            return result;
        }

        // 2. 拓扑排序: WIP 批次(finished=false)先于成品批次(finished=true)
        List<BatchEntry> ordered = new ArrayList<>(req.getBatches());
        ordered.sort(Comparator.comparing(BatchEntry::isFinished)); // false(0) < true(1)

        // WIP identity 属于各 BatchEntry 的产出对象。先于任何写入 fail-fast，禁止从后续 RAW/SEMI
        // provenance 中猜 first；这样同一组投入无论顺序如何都不会改变 B/D 等产出身份。
        for (BatchEntry be : ordered) {
            if (!be.isFinished()) {
                requireOutputMaterialIdentity(be.getProductTypeId(), be.getClientBatchKey());
            }
        }

        // 2.5 F3: 自定义字段 schema 校验 (fail-fast, 在任何物化写入之前) —— chain 路径此前无校验,
        //   任意 key 静默落库违背诚实-400 契约。逐批逐道校验 step.customFields (仅非空时查库)。
        for (BatchEntry be : ordered) {
            if (be.getSteps() == null) continue;
            for (StepEntry st : be.getSteps()) {
                validateStepCustomFields(factoryId, planId, be.getProductTypeId(), st);
            }
        }

        // BOM/调料配方归属的成品 SKU: BOM 只挂成品, WIP 批次的 productTypeId 是该道产出的
        // 半成品, 拿它查 BOM 必然落空(见 MaterializeContext#recipeProductTypeId)。
        String recipeProductTypeId = resolveRecipeProductTypeId(planId);

        Map<String, Long> batchIdsByKey = new LinkedHashMap<>();
        Map<String, String> batchNumbersByKey = new LinkedHashMap<>();
        // clientBatchKey → WIP 产出 MaterialBatch.id (供下游混锅消耗)
        Map<String, String> wipMbIdByKey = new HashMap<>();
        String finishedBatchNumber = null;
        int consumptionsWritten = 0;
        int wipMaterialized = 0;
        List<String> warnings = new ArrayList<>();

        // SP-C: 工时单价 — 每次 recordChain 只查一次配置 (避免 N+1)
        BigDecimal laborRate = resolveLaborRate(factoryId, warnings);

        // WH-WKS id for this factory (WIP 产出放车间仓)
        String wksWarehouseId = resolveWarehouseId(factoryId, WarehouseCodes.WH_WKS, warnings);

        for (BatchEntry be : ordered) {
            // 3. 上游边解析 (CALLER 职责) —— recordChain 用 in-memory wipMbIdByKey map 解析混锅来源.
            //    新的逐行 caller 将改用 PERSISTED 批次号解析, 故 resolution 留在 caller, 不进 materializeBatch.
            //    保留拓扑预排序 (WIP 先于成品), 使 map 按序填充, 混锅来源已物化.
            List<ResolvedEdge> edges = new ArrayList<>();

            for (StepEntry st : be.getSteps()) {
                // 4a. 原料边 (首道领料) —— 抓取 factory-scoped raw MaterialBatch.
                if (st.getRawMaterialInputs() != null) {
                    for (RawInput ri : st.getRawMaterialInputs()) {
                        MaterialBatch rawMb = materialBatchRepo.findByIdAndFactoryId(
                                        ri.getMaterialBatchId(), factoryId)
                                .orElseThrow(() -> new BusinessException(404,
                                        "原料批次不存在: " + ri.getMaterialBatchId()));
                        // 排查 2026-11-10 A4 (清点补出的同类入口): 逐道录入的原料来源不许是待检 / 报废 / 不良品
                        // (事后补录: 领出后才过期的不拦, 见 assertReportable)
                        com.cretas.aims.service.gate.MaterialBatchStateGate.assertReportable(rawMb);
                        // #1606 审查 M4: 原料来源的归属与领料同一口径 (客户料只进该客户订单的计划)。
                        // planRepository 只在手工构造的旧单测里为 null (同上方跨租户守卫), prod 恒注入。
                        if (planRepository != null) {
                            com.cretas.aims.service.processentry.ProductionInventoryOwnershipGuard.assertRawSourceAllowed(
                                    ownerPlan, rawMb, rawMainCategory(factoryId, rawMb), "原料批次");
                        }
                        // ⛔ 刻意<b>不做单位换算</b>: ri.getQuantity() 按契约已经是 rawMb 自己的
                        //    库存单位 (RawInput 连 unit 字段都没有, 见 ProcessChainEntryRequest.RawInput)。
                        //    这里原样入边 → MaterialConsumption.quantity → 小结时
                        //    InterimSettleServiceImpl 的 `usedQuantity += quantity`, 全链同一单位。
                        // ⚠️ 别"顺手补一个 kg 换算": ProcessSheetServiceImpl#resolveEdges 之所以折算,
                        //    是因为<b>它收的是报工单位且带 unit 上来</b>; 这条路径没有报工单位可折。
                        //    加了换算会按补的方向错 1000 倍, <b>两个方向都危险</b>:
                        //      当 kg 折成 g (×1000) → <b>多扣</b>, 小结时 BATCH_INSUFFICIENT 会拦 (响的);
                        //      当 g 折成 kg (÷1000) → <b>少扣</b>, 无人拦截, 留下幻库存 (哑的, 更糟)。
                        //    契约由 ClerkRawInputUnitContractTest 钉住(两个方向各一条断言) —— 加了换算它就红。
                        edges.add(new ResolvedEdge(rawMb, nz(ri.getQuantity()), "RAW_MATERIAL"));
                    }
                }

                // 4b. 混锅来源边 (SEMI_FINISHED) —— 经 in-memory map 解析上游 WIP MaterialBatch.
                if (st.getUpstreamSources() != null) {
                    for (UpstreamSource us : st.getUpstreamSources()) {
                        String srcKey = us.getSourceClientBatchKey();
                        String srcMbId = wipMbIdByKey.get(srcKey);
                        if (srcMbId == null) {
                            throw new BusinessException(400,
                                    "混锅来源批次尚未录入: clientBatchKey=" + srcKey
                                            + "。请确保上游半成品批次(finished=false)排在前面");
                        }
                        MaterialBatch srcMb = materialBatchRepo.findByIdAndFactoryId(srcMbId, factoryId)
                                .orElseThrow(() -> new BusinessException(404,
                                        "WIP 批次 MaterialBatch 不存在: " + srcMbId));
                        edges.add(new ResolvedEdge(srcMb, nz(us.getFeedQuantityKg()), "SEMI_FINISHED"));
                    }
                }
            }

            // 4. 物化 WRITE 逻辑 (共享 seam) —— 建批 + 写消耗 + 调料/人工 + WIP 产出.
            MaterializeContext ctx = new MaterializeContext(
                    factoryId, planId, be.getProductTypeId(),
                    recipeProductTypeId != null ? recipeProductTypeId : be.getProductTypeId(),
                    be.getBatchNumber(), be.isFinished(), laborRate, wksWarehouseId,
                    be.isFinished() ? null
                            : requireOutputMaterialIdentity(be.getProductTypeId(), be.getClientBatchKey()),
                    operatorId);
            ctx.setForceStartReason(req.getForceStartReason());

            MaterializedBatch mat = materializeBatch(ctx, be.getSteps(), edges, warnings);

            batchIdsByKey.put(be.getClientBatchKey(), mat.getProductionBatchId());
            batchNumbersByKey.put(be.getClientBatchKey(), mat.getBatchNumber());
            consumptionsWritten += mat.getConsumptionsWritten();
            if (mat.getWipMaterialBatchId() != null) {
                wipMbIdByKey.put(be.getClientBatchKey(), mat.getWipMaterialBatchId());
                wipMaterialized++;
            }
            if (be.isFinished()) {
                finishedBatchNumber = mat.getBatchNumber();
            }
        }

        // 6. 构造结果
        ProcessChainEntryResult result = new ProcessChainEntryResult();
        result.setIdempotentReplay(false);
        result.setBatchIdsByKey(batchIdsByKey);
        result.setBatchNumbersByKey(batchNumbersByKey);
        result.setFinishedBatchNumber(finishedBatchNumber);
        result.setConsumptionsWritten(consumptionsWritten);
        result.setWipBatchesMaterialized(wipMaterialized);
        result.setWarnings(warnings);

        // 7. 幂等保存
        saveIdempotency(factoryId, planId, req.getIdempotencyKey(), result);

        return result;
    }

    // ─────────────────────────────────────────────────────────────
    // Shared materialization seam (SP-F Task 1.3 KEYSTONE)
    // ─────────────────────────────────────────────────────────────

    /**
     * 物化单批 WRITE 逻辑 —— edges/ctx 全部由 caller 预解析 (上游/仓库/工时单价 hoisted out)。
     * 见接口 Javadoc。recordChain 与未来逐行 caller 共享此方法; 后者用持久化批次号解析上游边。
     */
    @Override
    public MaterializedBatch materializeBatch(MaterializeContext ctx,
                                              List<StepEntry> steps,
                                              List<ResolvedEdge> edges,
                                              List<String> warnings) {
        // 1. 建 ProductionBatch (IN_PROGRESS — 文员录入意味着生产已完成)
        ProductionBatch batch = createProductionBatch(ctx, steps);

        BigDecimal batchMaterialCost = BigDecimal.ZERO;
        BigDecimal batchLaborCost = BigDecimal.ZERO;
        BigDecimal batchTotalCost = BigDecimal.ZERO;
        int consumptionsWritten = 0;
        BigDecimal firstInputQty = firstPositiveInput(steps);
        // 🔒 honest-null: 任一消耗源 unitPrice==null (成本未知, 非 0) → 批次 ROLL-UP 成本不可知。
        //   区分 null(未知) vs 0(真免费): 仅 null 触发诚实置 null; genuinely-free 源 (unitPrice=0) 不触发。
        boolean anyUncosted = false;
        boolean actualSeasoningCosted = edges.stream()
                .anyMatch(edge -> "SEASONING".equals(edge.getSourceType()));

        // 2. 写每条已解析上游消耗边 (RAW + SEMI_FINISHED); 成本 = feedKg × 上游单价.
        //    ⛔ 不访问任何 in-memory map —— edges 是唯一上游输入.
        for (ResolvedEdge e : edges) {
            MaterialBatch src = e.getSourceBatch();
            BigDecimal resolvedUnitPrice = edgeUnitPrice(e);
            if (resolvedUnitPrice == null) {
                anyUncosted = true;  // 未计价源: edgeCost 仍写 0 (consumption 行), 但 ROLL-UP 诚实 null
            }
            BigDecimal unitPrice = nz(resolvedUnitPrice);
            BigDecimal qty = nz(e.getFeedQuantityKg());
            BigDecimal edgeCost = unitPrice.multiply(qty).setScale(2, RoundingMode.HALF_UP);
            writeConsumption(ctx.getFactoryId(), consumptionPlanId(ctx), batch.getId(),
                    src.getId(), inventoryIdentity(src),
                    qty, unitPrice, edgeCost, e.getSourceType(), ctx.getUserId());
            batchMaterialCost = batchMaterialCost.add(edgeCost);
            batchTotalCost = batchTotalCost.add(edgeCost);
            consumptionsWritten++;
        }

        // 3. 调料 + 人工 + 产出量 —— 逐工序计算 (上游消耗已由 edges 替代).
        BigDecimal lastOutputQty = BigDecimal.ZERO;
        BigDecimal lastYieldOutputQty = BigDecimal.ZERO;
        String lastOutputUnit = "kg";
        for (StepEntry st : steps) {
            // 3a. 调料成本 (熟制道，使用 RecipeCostCalculator)
            // 写 ProductionReport 行 (costCategory=SEASONING)，让 OrderCostBreakdownService
            // 通过 yieldReportService.getYield → steps[i].materialCost 读取。
            // 禁止写 SEASONING_VIRTUAL MaterialConsumption：traceCost() 只递归真实 MaterialBatch，
            // 虚拟占位符会误入 raw 成本桶导致分桶错乱。
            // 同道产出/投入只能由一条报工承载 (见 writeLaborReport): 调料报工已写 output 时, 人工报工不再写。
            boolean stepOutputWrittenBySeasoning = false;
            if (!actualSeasoningCosted
                    && isSeasoningStep(ctx.getFactoryId(), ctx.getRecipeProductTypeId(), st)) {
                BigDecimal seasoningCost = computeSeasoningCost(ctx.getFactoryId(), ctx.getRecipeProductTypeId(), st, warnings);
                if (seasoningCost.signum() > 0) {
                    writeSeasoningReport(ctx.getFactoryId(), batch.getId(), st, seasoningCost, ctx.getUserId());
                    stepOutputWrittenBySeasoning = true;
                    batchMaterialCost = batchMaterialCost.add(seasoningCost);
                    batchTotalCost = batchTotalCost.add(seasoningCost);
                }
            } else if (!actualSeasoningCosted
                    && st.getUpstreamSources() != null && !st.getUpstreamSources().isEmpty()) {
                // SP-D Fix 3: 混锅/熟制工序未被识别为调料步骤时给出警告
                // 防止 processCategory=SEASONING 未配置或 potCount 缺失导致调料成本静默丢失 (计入¥0).
                // 2026-06-29 修: 只对"看起来像熟制/调味"的工序(名含 熟/卤/煮/腌/注射/入味/调味)警告,
                //   否则每个有上游的中间道(修油/滚揉/焯水)都误报"调料成本未计入", 满屏噪音且误导。
                String processName = st.getProcessName() != null ? st.getProcessName() : ("工序" + st.getProcessOrder());
                if (processName != null && processName.matches(".*(熟|卤|煮|腌|注射|入味|调味).*")) {
                    warnings.add("工序「" + processName + "」有上游来源但未识别为调味步骤" +
                            "(缺 processCategory=SEASONING 或锅数)，调料成本未计入 — 请配置工序成本类别");
                }
            }

            // 3b. 人工成本 (不写 MaterialConsumption，直接计入批次总成本)
            // SP-F: per-row caller 携带多时段 laborSegments → 求和; recordChain 永不设此字段 (null)
            // → 回退单段 (laborStartTime/laborEndTime/workerCount) 路径, recordChain labor 行为不变。
            BigDecimal laborCost = (st.getLaborSegments() != null && !st.getLaborSegments().isEmpty())
                    ? computeLaborCost(st.getLaborSegments(), ctx.getLaborRate())
                    : computeLaborCost(st, ctx.getLaborRate());
            batchLaborCost = batchLaborCost.add(laborCost);
            batchTotalCost = batchTotalCost.add(laborCost);
            // SP-F ①a: 人工写一条 ProductionReport(costCategory=LABOR), 让 OrderCostBreakdownService
            // 经 getYield → totalLaborCost 读取。否则人工只折进 WIP unitPrice, 成本拆分里 laborCost=0。
            // carryQuantities: 调料报工没写 output 时由人工报工承载 (纯人工道); 已写则 false (防 2× 双计)。
            if (laborCost.signum() > 0) {
                writeLaborReport(ctx.getFactoryId(), batch.getId(), st, laborCost, ctx.getUserId(),
                        !stepOutputWrittenBySeasoning);
            }

            writeRemainingYieldDetails(ctx, batch.getId(), st, stepOutputWrittenBySeasoning || laborCost.signum() > 0);

            // 追踪产出量 (取最后一道有产出的 step)
            if (st.getOutputQuantity() != null && st.getOutputQuantity().signum() > 0) {
                lastOutputQty = st.getOutputQuantity();
                lastYieldOutputQty = yieldOutputQuantity(st);
                lastOutputUnit = outputUnitOf(st);
            }
        }

        // 4. 半成品批产出 → MaterialBatch(priced, PRODUCTION_BATCH 来源)
        String wipMbId = null;
        if (!ctx.isFinished() && lastOutputQty.signum() > 0) {
            // 🔒 honest-null: 未计价源存在 → WIP 单价不可知 (null), 供下游复用时其 getUnitPrice()==null
            //   再次触发 anyUncosted, 诚实链完整传播 (不把未知成本以 0 假造进复用批单价)。
            BigDecimal wipUnitPrice = anyUncosted ? null
                    : (batchTotalCost.signum() > 0 && lastOutputQty.signum() > 0
                    ? batchTotalCost.divide(lastOutputQty, 4, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO);
            wipMbId = createWipMaterialBatch(
                    ctx.getFactoryId(), batch,
                    requireOutputMaterialIdentity(ctx.getRawMaterialTypeId(), batch.getBatchNumber()),
                    lastOutputQty, lastOutputUnit, wipUnitPrice, ctx.getWarehouseId(), ctx.getUserId());
            recordWipStockLineage(ctx.getFactoryId(), batch.getId(), wipMbId,
                    lastOutputQty, lastOutputUnit, ctx.getUserId(), "CLERK_PROCESS_ENTRY");
        }
        applyBatchCostSummary(batch, batchMaterialCost, batchLaborCost, batchTotalCost,
                firstInputQty, lastOutputQty, lastYieldOutputQty, anyUncosted);

        return new MaterializedBatch(batch.getId(), batch.getBatchNumber(),
                wipMbId, anyUncosted ? null : batchTotalCost, consumptionsWritten);
    }

    /**
     * SP-F Task 1.6: 原地重物化 —— 见接口 Javadoc。
     *
     * <p>镜像 {@link #materializeBatch} 的成本计算 (消耗边 + 调料/人工)，但写入对象是
     * caller 传入的 {@code existingBatchId}，并<b>更新</b>现有 WIP MaterialBatch + ProductionBatch
     * (factory-scoped 加载)，而非新建。保 id 防止悬挂下游引用 (🔒 成本图完整性)。
     */
    @Override
    @Transactional
    public MaterializedBatch rematerializeInPlace(MaterializeContext ctx, Long existingBatchId,
                                                  String existingWipMbId, List<StepEntry> steps,
                                                  List<ResolvedEdge> edges, List<String> warnings) {
        MaterialBatch wip = null;
        if (existingWipMbId != null) {
            wip = materialBatchRepo.findByIdAndFactoryId(existingWipMbId, ctx.getFactoryId())
                    .orElseThrow(() -> new BusinessException(404,
                            "WIP 批次不存在或无权访问: " + existingWipMbId));
            QcSampleNet.lockMaterial(entityManager, ctx.getFactoryId(), wip);
            QcSampleNet.assertNoOutstandingMaterial(sampleMovementRepository, ctx.getFactoryId(), wip);
        }
        BigDecimal batchMaterialCost = BigDecimal.ZERO;
        BigDecimal batchLaborCost = BigDecimal.ZERO;
        BigDecimal batchTotalCost = BigDecimal.ZERO;
        int consumptionsWritten = 0;
        BigDecimal firstInputQty = firstPositiveInput(steps);
        BigDecimal lastYieldOutputQty = BigDecimal.ZERO;
        // 🔒 honest-null: 镜像 materializeBatch — 任一消耗源 unitPrice==null → ROLL-UP 成本诚实 null。
        boolean anyUncosted = false;
        boolean actualSeasoningCosted = edges.stream()
                .anyMatch(edge -> "SEASONING".equals(edge.getSourceType()));

        // 1. 重写每条已解析上游消耗边 (RAW + SEMI_FINISHED); 成本 = feedKg × 上游单价.
        //    与 materializeBatch 同算式 (setScale(2,HALF_UP)), 写入 existingBatchId.
        for (ResolvedEdge e : edges) {
            MaterialBatch src = e.getSourceBatch();
            BigDecimal resolvedUnitPrice = edgeUnitPrice(e);
            if (resolvedUnitPrice == null) {
                anyUncosted = true;  // 未计价源: edgeCost 仍写 0, 但 ROLL-UP 诚实 null
            }
            BigDecimal unitPrice = nz(resolvedUnitPrice);
            BigDecimal qty = nz(e.getFeedQuantityKg());
            BigDecimal edgeCost = unitPrice.multiply(qty).setScale(2, RoundingMode.HALF_UP);
            writeConsumption(ctx.getFactoryId(), consumptionPlanId(ctx), existingBatchId,
                    src.getId(), inventoryIdentity(src),
                    qty, unitPrice, edgeCost, e.getSourceType(), ctx.getUserId());
            batchMaterialCost = batchMaterialCost.add(edgeCost);
            batchTotalCost = batchTotalCost.add(edgeCost);
            consumptionsWritten++;
        }

        // 2. 调料 + 人工 + 产出量 —— 逐工序计算 (镜像 materializeBatch).
        BigDecimal lastOutputQty = BigDecimal.ZERO;
        for (StepEntry st : steps) {
            // 同道产出/投入只能由一条报工承载 (镜像 materializeBatch): 调料报工已写 output 时人工报工不再写。
            boolean stepOutputWrittenBySeasoning = false;
            if (!actualSeasoningCosted
                    && isSeasoningStep(ctx.getFactoryId(), ctx.getRecipeProductTypeId(), st)) {
                BigDecimal seasoningCost = computeSeasoningCost(ctx.getFactoryId(), ctx.getRecipeProductTypeId(), st, warnings);
                if (seasoningCost.signum() > 0) {
                    writeSeasoningReport(ctx.getFactoryId(), existingBatchId, st, seasoningCost, ctx.getUserId());
                    stepOutputWrittenBySeasoning = true;
                    batchMaterialCost = batchMaterialCost.add(seasoningCost);
                    batchTotalCost = batchTotalCost.add(seasoningCost);
                }
            } else if (!actualSeasoningCosted
                    && st.getUpstreamSources() != null && !st.getUpstreamSources().isEmpty()) {
                // 2026-06-29 修(审计补): rematerializeInPlace 路径 — 首版 fix 漏改的孪生 (审计抓到)。
                //   同 materializeBatch: 只对熟制/调味道警告, 否则 re-save 时每个有上游的中间道误报。
                String processName = st.getProcessName() != null ? st.getProcessName() : ("工序" + st.getProcessOrder());
                if (processName != null && processName.matches(".*(熟|卤|煮|腌|注射|入味|调味).*")) {
                    warnings.add("工序「" + processName + "」有上游来源但未识别为调味步骤" +
                            "(缺 processCategory=SEASONING 或锅数)，调料成本未计入 — 请配置工序成本类别");
                }
            }

            BigDecimal laborCost = (st.getLaborSegments() != null && !st.getLaborSegments().isEmpty())
                    ? computeLaborCost(st.getLaborSegments(), ctx.getLaborRate())
                    : computeLaborCost(st, ctx.getLaborRate());
            batchLaborCost = batchLaborCost.add(laborCost);
            batchTotalCost = batchTotalCost.add(laborCost);
            // SP-F ①a: 重物化也写人工 ProductionReport (镜像 materializeBatch)。
            // caller 已软删旧报工 (含旧人工行), 这里重新写入保持 getYield 可读。
            // carryQuantities: 同 materializeBatch — 调料报工已写 output 则 false, 防同道 2× 双计。
            if (laborCost.signum() > 0) {
                writeLaborReport(ctx.getFactoryId(), existingBatchId, st, laborCost, ctx.getUserId(),
                        !stepOutputWrittenBySeasoning);
            }

            writeRemainingYieldDetails(ctx, existingBatchId, st, stepOutputWrittenBySeasoning || laborCost.signum() > 0);

            if (st.getOutputQuantity() != null && st.getOutputQuantity().signum() > 0) {
                lastOutputQty = st.getOutputQuantity();
                lastYieldOutputQty = yieldOutputQuantity(st);
            }
        }

        // 3. 更新现有 WIP MaterialBatch (保 id) —— 重置 receiptQuantity + unitPrice.
        if (wip != null) {
            wip.setReceiptQuantity(lastOutputQty);
            wip.setMaterialTypeId(null);
            wip.setProductTypeId(requireOwnedOutputProduct(
                    ctx.getFactoryId(), ctx.getRawMaterialTypeId(), wip.getBatchNumber()));
            // 🔒 honest-null: 镜像 materializeBatch — 未计价源存在 → WIP 单价诚实 null。
            BigDecimal wipUnitPrice = anyUncosted ? null
                    : ((batchTotalCost.signum() > 0 && lastOutputQty.signum() > 0)
                    ? batchTotalCost.divide(lastOutputQty, 4, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO);
            wip.setUnitPrice(wipUnitPrice);
            // 质检放行: 重存改了产出量 = 一笔新的产出, 已放行的在制批次重新待检 (只动 AVAILABLE)。
            if (qcInspectionPolicy != null && holdWipOutput(ctx.getFactoryId(),
                    batchRepo.findByIdAndFactoryId(existingBatchId, ctx.getFactoryId()).orElse(null),
                    wip.getProductTypeId())) {
                wip.setStatus(com.cretas.aims.service.quality.release.QcInspectionPolicy
                        .wipBatchStatusAfterOutput(wip.getStatus(), true));
            }
            // 立即 flush，确保身份/FK 错误在写审计日志前暴露，避免污染 Hibernate Session。
            materialBatchRepo.saveAndFlush(wip);
            // 重物化保 id: 边的幂等键只看库存批 id, 已有边 ⇒ ALREADY_EXISTS (不重复写);
            // 本次接线前物化、从没有边的存量批次在这里补上。
            recordWipStockLineage(ctx.getFactoryId(), existingBatchId, existingWipMbId,
                    lastOutputQty, wip.getQuantityUnit(), ctx.getUserId(), "CLERK_PROCESS_ENTRY_REMATERIALIZE");
        }

        // 4. 更新 ProductionBatch.quantity (保 id) —— factory-scoped (🔒).
        ProductionBatch pb = batchRepo.findByIdAndFactoryId(existingBatchId, ctx.getFactoryId())
                .orElseThrow(() -> new BusinessException(404,
                        "生产批次不存在或无权访问: " + existingBatchId));
        if (lastOutputQty.signum() > 0) {
            // D-W-01 (L4): 数量换成这次末道产出, 单位必须跟着换 —— 否则「3」还挂着上次的单位,
            // 与建批路径 (createProductionBatch 用同一个 resolveBatchOutputUnit) 不一致。
            String outputUnit = resolveBatchOutputUnit(steps);
            refreshPlannedSideOnRematerialize(ctx.getFactoryId(), pb, lastOutputQty, outputUnit);
            pb.setQuantity(lastOutputQty);
            pb.setUnit(outputUnit);
        }
        applyBatchCostSummary(pb, batchMaterialCost, batchLaborCost, batchTotalCost,
                firstInputQty, lastOutputQty, lastYieldOutputQty, anyUncosted);
        batchRepo.save(pb);

        return new MaterializedBatch(existingBatchId, pb.getBatchNumber(),
                existingWipMbId, anyUncosted ? null : batchTotalCost, consumptionsWritten);
    }

    // ─────────────────────────────────────────────────────────────
    // Batch creation
    // ─────────────────────────────────────────────────────────────

    /** 批次所挂的本厂计划; 没挂计划 / 单测没注入仓库 / 查不到 ⇒ null (守卫放行)。 */
    private com.cretas.aims.entity.ProductionPlan ownerPlanOf(MaterializeContext ctx) {
        if (planRepository == null || ctx.getPlanId() == null) {
            return null;
        }
        return planRepository.findByIdAndFactoryId(ctx.getPlanId(), ctx.getFactoryId()).orElse(null);
    }

    private ProductionBatch createProductionBatch(MaterializeContext ctx, List<StepEntry> steps) {
        // 1551-11 (独立审查 B2): 待审批 / 已驳回 / 已取消的计划都不能经文员录入或工序表 (ProcessSheetServiceImpl
        //    直接调 materializeBatch, 不经 recordChain) 建出生产中批次。必须在下面「计划还是待处理」的过滤之外判:
        //    驳回后计划是 CANCELLED, 过滤会把它筛掉, 守卫就跑不到。放在本方法任何写入之前。
        com.cretas.aims.service.production.PendingApprovalStartGuard.check(
                ownerPlanOf(ctx), forceInsertApproverDescriber);
        String batchNumber = ctx.getBatchNumber() != null && !ctx.getBatchNumber().isBlank()
                ? ctx.getBatchNumber()
                : generateBatchNumber(ctx.getFactoryId(), ctx.isFinished());

        // Ensure uniqueness; DB UNIQUE(batch_number) 兜底并发
        if (batchRepo.existsByFactoryIdAndBatchNumber(ctx.getFactoryId(), batchNumber)) {
            batchNumber = batchNumber + "-" + (System.currentTimeMillis() % 10000);
        }

        // Determine planned / actual quantity from last step output
        Optional<BigDecimal> lastOutputOpt = steps == null ? Optional.empty()
                : steps.stream()
                .filter(s -> s.getOutputQuantity() != null && s.getOutputQuantity().signum() > 0)
                .reduce((a, b) -> b)  // last step
                .map(StepEntry::getOutputQuantity);
        BigDecimal qty;
        if (ctx.isFinished()) {
            // For FINISHED batches, missing output quantity is an error — not a silent fallback
            qty = lastOutputOpt.orElseThrow(() ->
                    new BusinessException(400, "成品批次无有效产出数量, 无法核算单盒成本"));
        } else {
            qty = lastOutputOpt.orElse(BigDecimal.ONE);
        }

        ProductionBatch batch = new ProductionBatch();
        batch.setFactoryId(ctx.getFactoryId());
        // 2026-08-11: WIP(中间半成品)批次**也挂计划**。原先只给 FINISHED 挂, 理由是
        // OrderCostBreakdownService.compute() 会重复计 WIP 的原料成本 (WIP 成本已经沿
        // MaterialConsumption 边被成品批次 traceCost() 回溯计入)。那个顾虑仍然成立,
        // 但**解法换到了读取侧** —— ProductionBatchRepository 里三个按 planId 查批次的方法
        // 已统一排除 batch_type='CLERK_WIP' (与该仓储已有 8+ 处同样写法一致)。
        //
        // ⛔ 为什么必须挂: DB 触发器 pin_production_batch_workflow_selection() 把
        // "production_plan_id IS NULL" 当作 LEGACY 老路的判据, 不挂计划的批次一律拒绝
        // (V20261029_77, LEGACY 老路已于 2026-08-09 下架)。于是中间半成品批次两头不是人 ——
        // 既不许挂 planId, 又因为没挂 planId 被判 LEGACY 拒绝, 任何
        // "原料→工序A→半成品→工序B→成品" 的画布在**第一道工序就 500**
        // (prod F006 wf=163 实撞, traceId E528806C)。
        //
        // ⚠️ 别再改回 (finished ? planId : null): 那条路已经试过并撤回 —— 曾想在触发器侧
        // 放行无计划的 CLERK_WIP (V20261029_82), 但那样批次会拿到列默认
        // workflow_selection_mode='LEGACY', 而 Java 枚举 WorkflowSelectionMode 只剩 WORKFLOW
        // 一个值, 行插得进去却读不回来 (V20261029_83 已撤回)。
        batch.setProductionPlanId(ctx.getPlanId());
        batch.setProductTypeId(ctx.getProductTypeId());
        batch.setBatchNumber(batchNumber);
        batch.setQuantity(qty);
        // headed-audit 修复 (2026-07-03): 文员逐道录入建的批次此前没写 productName/plannedQuantity,
        // 导致 生产批次 列表显示 GUID + 空数量列 (ProcessingServiceImpl.enrichBatchDisplayFields 是
        // 读时兜底, 这里把写时的根因也修掉, 保持与 ProcessingServiceImpl.createBatch /
        // ProductionPlanServiceImpl.createBatchFromPlan 同样"创建时就写对"的一致性)。
        // null-tolerant: productTypeRepository 为 null 时 (测试 @InjectMocks 未注入) 跳过, 不 NPE
        // (同文件既有 planRepository/costSettingsRepository null-tolerant 惯例)。
        if (productTypeRepository != null && ctx.getProductTypeId() != null) {
            productTypeRepository.findById(ctx.getProductTypeId())
                    .ifPresent(pt -> batch.setProductName(pt.getName()));
        }
        // plannedQuantity: FINISHED 批次已挂 planId → 取计划的真实计划数量;
        // WIP 批次 (无 planId 语义) 或计划已不存在 → 退回本批次的产出数量 qty。
        com.cretas.aims.entity.ProductionPlan sourcePlan = null;
        if (planRepository != null && ctx.getPlanId() != null) {
            sourcePlan = planRepository.findById(ctx.getPlanId()).orElse(null);
        }
        BigDecimal plannedQty = sourcePlan == null ? null : sourcePlan.getPlannedQuantity();
        String outputUnit = resolveBatchOutputUnit(steps);
        batch.setPlannedQuantity(plannedQty != null ? plannedQty : qty);
        // D-W-01: 计划量从计划拷来 ⇒ 它按计划单位计 (例: 计划 0.3 kg, 批次产出按袋)。把计划单位记在批次上,
        // 之后任何一次 save 重算效率都知道这是两个单位, 留 null 而不是 3 袋 ÷ 0.3 kg 裸除。
        // 退回 qty 时计划量就是产出量, 记产出单位。
        batch.setPlannedUnit(plannedQty != null ? plannedUnitForBatch(ctx.getFactoryId(),
                sourcePlan.getPlannedUnit(), outputUnit) : outputUnit);
        // 母计划状态同步 (2026-07 修复): 逐工序录入建 FINISHED 批次时 (ctx.planId 非空) 只建了
        // ProductionBatch(IN_PROGRESS), 从未回写母 ProductionPlan.status → 计划永远卡在 PENDING,
        // 即便生产已实际进行/完成 (看板/统计按 production_plans.status 过滤 IN_PROGRESS/PENDING 因此口径错)。
        // 只做状态 + startTime 的最小 sync, 不调用 ProductionPlanServiceImpl.startProduction():
        // 后者还有 runConfiguredValidation("START") 前置审批门 —— 文员录入代表生产已完成的事后记录
        // (见本方法起始注释), 不该在事后补录时重新触发。所以这里只 sync 状态, 再补上开工占用:
        // 返工计划在这里翻成生产中也是开工, 与 /start 同一笔占用 (同一计划只占一次, 结单时全部还回再按实际投料扣)。
        // factory-scoped 查找 (🔒 防跨租户写): 与 plannedQty 读取分开一次查询, 不改动上面既有读取行为。
        if (planRepository != null && ctx.getPlanId() != null) {
            planRepository.findByIdAndFactoryId(ctx.getPlanId(), ctx.getFactoryId())
                    .filter(p -> p.getStatus() == com.cretas.aims.entity.enums.ProductionPlanStatus.PENDING)
                    .ifPresent(p -> {
                        // 1551-11: 待审批 / 已驳回的判定在本方法开头 (不受这个 PENDING 过滤影响)
                        // S4-08: 这里也会把计划翻成生产中, 所以与开工入口过同一道缺料闸 (开关默认关 = N1);
                        //    拦下时整次录入回滚, 带原因放行时原因记入缺料实例处理记录。
                        if (shortageStartGate != null) {
                            shortageStartGate.check(ctx.getFactoryId(), p, ctx.getForceStartReason(), ctx.getUserId());
                        }
                        if (secondaryPlanFeedService != null) {
                            secondaryPlanFeedService.takeHold(ctx.getFactoryId(), p, ctx.getUserId());
                        }
                        p.setStatus(com.cretas.aims.entity.enums.ProductionPlanStatus.IN_PROGRESS);
                        if (p.getStartTime() == null) {
                            p.setStartTime(LocalDateTime.now());
                        }
                        planRepository.save(p);
                    });
        }
        batch.setUnit(outputUnit);
        batch.setStatus(ProductionBatchStatus.IN_PROGRESS);  // 文员录入 = 生产进行中
        // SP-D Fix 1a: 区分 CLERK_WIP 与 REGULAR 批次
        // CLK-W- 前缀 = isFinished=false 中间批次, 不计入仪表盘; CLK-B- 前缀 = 成品批次.
        batch.setBatchType(ctx.isFinished() ? "REGULAR" : "CLERK_WIP");
        applyProductionWindow(batch, steps);
        batch.setCreatedAt(LocalDateTime.now());

        return batchRepo.save(batch);
    }

    /**
     * Transitional note: {@link MaterializeContext#getRawMaterialTypeId()} keeps its legacy field name,
     * but WIP materialization now carries the stable output product identity in that slot. Input batches
     * remain independent provenance edges and are never used as an identity fallback.
     */
    private static String requireOutputMaterialIdentity(String outputIdentity, String outputRef) {
        if (outputIdentity == null || outputIdentity.isBlank()) {
            throw new BusinessException(400, "半成品产出缺少稳定物料身份，无法物化 WIP")
                    .withCode("WIP_OUTPUT_MATERIAL_IDENTITY_REQUIRED")
                    .withHint("请为产出 Cell 绑定明确的半成品产品后重试")
                    .withHintTarget(outputRef != null ? outputRef : "WIP")
                    .withSeverity("BLOCKING");
        }
        return outputIdentity.trim();
    }

    /** 把逐产出工时时段投影到批次起止时间；跨午夜的结束时间自动顺延一天。 */
    private void applyProductionWindow(ProductionBatch batch, List<StepEntry> steps) {
        if (steps == null || steps.isEmpty()) return;
        StepEntry step = steps.stream()
                .filter(candidate -> candidate.getLaborSegments() != null
                        && !candidate.getLaborSegments().isEmpty())
                .reduce((left, right) -> right)
                .orElse(null);
        if (step == null) {
            // 🔴 2026-08-02: 没有工时段时也要把**生产日期**落下来。
            //
            // 此前直接 return → batch.start_time 保持 null → 下游工序选上游批次时显示
            // 「无生产日期」(prod 实测: CLK-W-20260802-14936 当天刚报的工却显示无日期)。
            // 而报工行**明明带着 processDate** —— 逐道录入默认「工时稍后补录」是常态,
            // 于是常态路径反而丢掉了已知的日期。
            //
            // ⛔ 只落日期不编小时: 用 atStartOfDay(), 不拿 now() 冒充实际开工时刻 ——
            //    工时补录后 applyProductionWindow 会用真实时段覆盖它。
            LocalDate fallbackDate = steps.stream()
                    .map(StepEntry::getProcessDate)
                    .filter(java.util.Objects::nonNull)
                    .reduce((left, right) -> right)
                    .orElse(null);
            if (fallbackDate != null && batch.getStartTime() == null) {
                batch.setStartTime(fallbackDate.atStartOfDay());
            }
            return;
        }
        LocalDate date = step.getProcessDate() != null ? step.getProcessDate() : LocalDate.now();
        LocalDateTime earliest = null;
        LocalDateTime latest = null;
        for (LaborSegment segment : step.getLaborSegments()) {
            try {
                java.time.LocalTime startTime = java.time.LocalTime.parse(segment.getStartTime().trim());
                java.time.LocalTime endTime = java.time.LocalTime.parse(segment.getEndTime().trim());
                LocalDateTime start = date.atTime(startTime);
                LocalDateTime end = date.atTime(endTime);
                if (end.isBefore(start)) end = end.plusDays(1);
                if (earliest == null || start.isBefore(earliest)) earliest = start;
                if (latest == null || end.isAfter(latest)) latest = end;
            } catch (Exception e) {
                throw new BusinessException(400, "工时时间格式无效，无法保存批次起止时间")
                        .withCode("PROCESS_SHEET_OUTPUT_LABOR_TIME_INVALID")
                        .withHint("请使用 HH:mm 格式")
                        .withSeverity("BLOCKING");
            }
        }
        batch.setStartTime(earliest);
        batch.setEndTime(latest);
    }

    private BigDecimal firstPositiveInput(List<StepEntry> steps) {
        if (steps == null) {
            return BigDecimal.ZERO;
        }
        return steps.stream()
                .map(StepEntry::getInputQuantity)
                .filter(q -> q != null && q.signum() > 0)
                .findFirst()
                .orElse(BigDecimal.ZERO);
    }

    private BigDecimal yieldOutputQuantity(StepEntry step) {
        if (step == null) {
            return BigDecimal.ZERO;
        }
        if (step.getProductWeight() != null && step.getProductWeight().signum() > 0) {
            return step.getProductWeight();
        }
        return nz(step.getOutputQuantity());
    }

    private void applyBatchCostSummary(ProductionBatch batch,
                                       BigDecimal materialCost,
                                       BigDecimal laborCost,
                                       BigDecimal totalCost,
                                       BigDecimal inputQty,
                                       BigDecimal outputQty,
                                       BigDecimal yieldOutputQty,
                                       boolean anyUncosted) {
        BigDecimal material = nz(materialCost);
        BigDecimal labor = nz(laborCost);
        BigDecimal total = nz(totalCost);
        batch.setMaterialCost(material.setScale(2, RoundingMode.HALF_UP));
        batch.setLaborCost(labor.signum() > 0 ? labor.setScale(2, RoundingMode.HALF_UP) : null);
        // 🔒 honest-null: 任一消耗源未计价 (unitPrice==null, 成本未知而非 0) → 批次总成本/单价不可知,
        // 写 null 而非 nz-求和后的低估值 (与纯 SFI 投料路径 ProcessSheetServiceImpl:151 「成本诚实 null」一致)。
        // materialCost/laborCost 仍写已知分量, 仅 ROLL-UP totalCost/unitCost 诚实置 null。
        // costIncomplete 必须持久化: 实体 @PreUpdate (calculateMetrics) 会用分项重新求和, 只置 null 会在
        // save 时被改回「原料按 0 计的已知数」(S3-13 实测批次 10998: total_cost 114.80 / unit_cost 空)。
        batch.setCostIncomplete(anyUncosted);
        if (anyUncosted) {
            batch.setTotalCost(null);
            batch.setUnitCost(null);
        } else {
            batch.setTotalCost(total.setScale(2, RoundingMode.HALF_UP));
            if (outputQty != null && outputQty.signum() > 0) {
                batch.setUnitCost(total.divide(outputQty, 4, RoundingMode.HALF_UP));
            } else {
                batch.setUnitCost(null);
            }
        }
        if (inputQty != null && inputQty.signum() > 0 && yieldOutputQty != null) {
            batch.setYieldRate(yieldOutputQty.multiply(new BigDecimal("100"))
                    .divide(inputQty, 2, RoundingMode.HALF_UP));
        } else {
            batch.setYieldRate(null);
        }
    }

    private String generateBatchNumber(String factoryId, boolean finished) {
        String prefix = finished ? "CLK-B-" : "CLK-W-";
        String date = LocalDate.now().toString().replace("-", "");
        return prefix + date + "-" + (System.currentTimeMillis() % 100000);
    }

    // ─────────────────────────────────────────────────────────────
    // WIP MaterialBatch materialization
    // ─────────────────────────────────────────────────────────────

    private String createWipMaterialBatch(String factoryId, ProductionBatch batch,
                                           String outputMaterialIdentity, BigDecimal outputQty,
                                           String outputUnit, BigDecimal unitPrice, String warehouseId,
                                           Long operatorId) {
        String mbId = UUID.randomUUID().toString();
        String mbNumber = "WIP-" + batch.getBatchNumber();
        // Ensure uniqueness
        if (materialBatchRepo.findByBatchNumber(mbNumber).isPresent()) {
            mbNumber = mbNumber + "-" + (System.currentTimeMillis() % 10000);
        }

        MaterialBatch mb = new MaterialBatch();
        mb.setId(mbId);
        mb.setFactoryId(factoryId);
        mb.setBatchNumber(mbNumber);
        // WIP identity belongs to ProductType. Raw inputs remain in MaterialConsumption
        // provenance and must never be written into the raw_material_types FK column.
        mb.setMaterialTypeId(null);
        mb.setProductTypeId(requireOwnedOutputProduct(factoryId, outputMaterialIdentity, mbNumber));
        mb.setWarehouseId(warehouseId);
        mb.setReceiptQuantity(outputQty);
        mb.setQuantityUnit(outputUnit);
        mb.setUsedQuantity(BigDecimal.ZERO);
        mb.setReservedQuantity(BigDecimal.ZERO);
        mb.setUnitPrice(unitPrice);
        // 质检放行: 需检半成品 (或批次/计划有未处理 CCP 偏离) 产出即「质检中」, 下道投料被
        // QcInspectionGuard.assertWipBatchDrawable 拦住; 其余与以前一样 AVAILABLE。
        mb.setStatus(com.cretas.aims.service.quality.release.QcInspectionPolicy.wipBatchInitialStatus(
                holdWipOutput(factoryId, batch, mb.getProductTypeId())));
        mb.setSourceDocType("PRODUCTION_BATCH");
        mb.setSourceDocId(String.valueOf(batch.getId()));
        mb.setCreatedBy(operatorId);
        mb.setReceiptDate(LocalDate.now());

        // Flush before the caller writes the audit log. A persistence failure must surface as
        // the primary exception instead of poisoning the Session and being masked by logChange.
        materialBatchRepo.saveAndFlush(mb);
        return mbId;
    }

    private String inventoryIdentity(MaterialBatch batch) {
        if (batch.getMaterialTypeId() != null && !batch.getMaterialTypeId().isBlank()) {
            return batch.getMaterialTypeId();
        }
        if (batch.getProductTypeId() != null && !batch.getProductTypeId().isBlank()) {
            return batch.getProductTypeId();
        }
        throw new BusinessException(422,
                "库存批次缺少物料或产品身份，无法记录消耗: " + batch.getBatchNumber());
    }

    private String requireOwnedOutputProduct(String factoryId, String outputProductId, String batchNumber) {
        String productId = requireOutputMaterialIdentity(outputProductId, batchNumber);
        productTypeRepository.findByIdAndFactoryId(productId, factoryId)
                .orElseThrow(() -> new BusinessException(422,
                        "半成品产出不属于当前工厂或产品不存在: " + productId));
        return productId;
    }

    // ─────────────────────────────────────────────────────────────
    // MaterialConsumption write
    // ─────────────────────────────────────────────────────────────

    /**
     * 消耗行的 planId —— **有意与批次的 planId 不同**。
     *
     * <p>2026-08-11 起 ProductionBatch 无论成品/WIP 都挂 planId (DB 触发器
     * {@code pin_production_batch_workflow_selection} 把"无计划"当 LEGACY 老路拒绝)。
     * 但 {@link com.cretas.aims.entity.MaterialConsumption} 没有这个约束, 其
     * {@code production_plan_id} 继续保持"非成品道为 null"的原语义, 一个字节都不动:
     *
     * <ul>
     *   <li>小结扣减走 {@code findByFactoryIdAndProductionBatchIdInAndInterimSettledAtIsNull}
     *       (按批次定位), 不依赖消耗行的 planId;</li>
     *   <li>但撤销小结等路径仍有按 {@code productionPlanId} 查消耗的方法。若把在制道消耗
     *       也挂上 planId, 这些查询会突然多命中一批以前查不到的行 —— 影响面没验过,
     *       而修报工根本不需要动它。</li>
     * </ul>
     *
     * <p>⛔ 别为了"一致性"把这里改成 {@code ctx.getPlanId()}: 批次挂计划是触发器逼的,
     * 消耗行挂计划是纯粹的行为变更, 两者不是同一件事。
     */
    private static String consumptionPlanId(MaterializeContext ctx) {
        return ctx.isFinished() ? ctx.getPlanId() : null;
    }

    private void writeConsumption(String factoryId, String planId, Long batchId,
                                   String upstreamBatchId, String materialTypeId,
                                   BigDecimal qty, BigDecimal unitPrice, BigDecimal totalCost,
                                   String sourceType, Long operatorId) {
        MaterialConsumption c = new MaterialConsumption();
        c.setFactoryId(factoryId);
        c.setProductionPlanId(planId);
        c.setProductionBatchId(batchId);
        c.setBatchId(upstreamBatchId);
        c.setMaterialTypeId(materialTypeId);
        c.setQuantity(qty);
        c.setUnitPrice(unitPrice);
        c.setTotalCost(totalCost);
        c.setSourceType(sourceType);
        c.setConsumptionTime(LocalDateTime.now());
        c.setConsumedAt(LocalDateTime.now());
        c.setRecordedBy(operatorId);
        consumptionRepo.save(c);
        recordRawLineage(factoryId, upstreamBatchId, batchId, qty, sourceType, operatorId, c.getId());
    }

    /**
     * 文员录入这条路上唯一的原料→生产批次血缘边写点。
     *
     * <p>放在 {@link #writeConsumption} 里而不是它的两个调用方
     * （{@code materializeBatch} / {@code rematerializeInPlace}）里：那两处是同一件事的两份实现，
     * 边写在哪一份上另一份就漏（形态 D）。这里是它们的汇合点。
     */
    private void recordRawLineage(String factoryId, String upstreamBatchId, Long productionBatchId,
                                  BigDecimal qty, String sourceType, Long operatorId, Integer consumptionId) {
        if (lineageEdgeRecorder == null) {
            return;
        }
        Map<String, Object> meta = new HashMap<>();
        meta.put("consumptionSourceType", sourceType);
        meta.put("origin", "CLERK_PROCESS_ENTRY");
        lineageEdgeRecorder.recordRawToProduction(factoryId, upstreamBatchId, productionBatchId,
                qty, null, operatorId,
                consumptionId == null ? null : "consumption:" + consumptionId, meta);
    }

    /**
     * 生产批次 → 它产出的在制库存批 (PRODUCTION_TO_WIP) —— 文员录入这条路上唯一的写点。
     *
     * <p>🔴 2026-10-24 prod 实测: 中间道产出的 WIP 库存批只用 {@code source_doc_id} 指回生产批,
     * 没有边 ⇒ 闭包在每一道中间产出处断开 (10 道工序的批只追到 depth 1)。下一道投入它时的
     * RAW_TO_PRODUCTION 一直有, 缺的就是这一跳。
     *
     * <p>新建 ({@link #materializeBatch}) 与原地重物化 ({@link #rematerializeInPlace}) 两条路都调这里 ——
     * 两份实现写在哪一份上另一份就漏 (形态 D)。幂等键 = 库存批 id (与回填同一个键)。
     */
    private void recordWipStockLineage(String factoryId, Long productionBatchId, String wipMaterialBatchId,
                                       BigDecimal quantity, String unit, Long operatorId, String origin) {
        if (lineageEdgeRecorder == null || wipMaterialBatchId == null) {
            return;
        }
        Map<String, Object> meta = new HashMap<>();
        meta.put("origin", origin);
        lineageEdgeRecorder.recordProductionToWipStock(factoryId, productionBatchId, wipMaterialBatchId,
                quantity, unit, operatorId,
                com.cretas.aims.service.lineage.LineageEdgeRecorder.wipStockRefKey(wipMaterialBatchId), meta);
    }

    // ─────────────────────────────────────────────────────────────
    // Seasoning ProductionReport write
    // ─────────────────────────────────────────────────────────────

    /**
     * 将调料成本写入 ProductionReport (costCategory=SEASONING)。
     * OrderCostBreakdownService.compute() 经 yieldReportService.getYield → steps[i].materialCost
     * 路径读取，resolveCostBucket 对 costCategory=SEASONING 返回 "SEASONING" 桶。
     */
    // getYield() 按 batchId 聚合, 不过滤 workProcessTaskId, 故无 task 的调料报工可见 (T1 验证)
    private void writeSeasoningReport(String factoryId, Long productionBatchId,
                                       StepEntry st, BigDecimal seasoningCost, Long operatorId) {
        ProductionReport report = new ProductionReport();
        report.setFactoryId(factoryId);
        report.setBatchId(productionBatchId);
        report.setWorkerId(operatorId);
        report.setReportType("YIELD");
        report.setReportMode(ReportMode.MODE_1);
        report.setReportDate(resolveReportDate(st));
        report.setCostCategory("SEASONING");
        report.setMaterialCost(seasoningCost);
        report.setProcessOrder(st.getProcessOrder());
        setClerkReportQuantities(report, st);
        report.setCustomFields(processEntryCustomFields(st));
        reportRepo.save(report);
        recordProcessParamDeviationCase(report);
    }

    /**
     * SP-F ①a: 将本道人工成本写入 ProductionReport (costCategory=LABOR, laborCost 字段)。
     *
     * <p>镜像 {@link #writeSeasoningReport}, 但成本落 {@code laborCost} 而非 {@code materialCost} ——
     * OrderCostBreakdownService 经 {@code yieldReportService.getYield → BatchYieldDTO.totalLaborCost}
     * 读取 (该聚合 Σ 所有道 ProductionReport.laborCost)。materialCost 留 null, 不进 resolveCostBucket
     * 的材料分桶 (避免误计入原料/调料/包装)。
     *
     * <p>文员录入无 workProcessTaskId —— getYield 的 calculateSteps 按 taskId(null) 分组, 本批
     * 全部人工/调料报工归一组, totalLaborCost Σ 全组 laborCost, 正确。
     */
    private void writeLaborReport(String factoryId, Long productionBatchId,
                                   StepEntry st, BigDecimal laborCost, Long operatorId,
                                   boolean carryQuantities) {
        ProductionReport report = new ProductionReport();
        report.setFactoryId(factoryId);
        report.setBatchId(productionBatchId);
        report.setWorkerId(operatorId);
        report.setReportType("YIELD");
        report.setReportMode(ReportMode.MODE_1);
        report.setReportDate(resolveReportDate(st));
        report.setCostCategory("LABOR");
        report.setLaborCost(laborCost);
        report.setProcessOrder(st.getProcessOrder());
        // 2026-06-30: 产出/投入只能由本道**一条**报工承载。同道既有调料(SEASONING)又有人工时,
        // 产出/投入已由 writeSeasoningReport 写入 → 这里必须留 null, 否则
        // YieldCalculationServiceImpl.calculateSteps 同组 Σ 两条 output/input (L144/L152) →
        // 该道 getYield totalOutput/totalInput 虚高 2× (与 writeYieldAuxReport L682-685 同一防呆)。
        // carryQuantities=false 仅当本道已写调料报工; 纯人工道 (无调料报工) 仍 true, 产出由人工报工承载。
        if (carryQuantities) {
            setClerkReportQuantities(report, st);
        }
        report.setCustomFields(processEntryCustomFields(st));
        reportRepo.save(report);
        recordProcessParamDeviationCase(report);
    }

    // ─────────────────────────────────────────────────────────────
    // SP-G G3a: Byproducts / SampleRetain / PackagingDetail YIELD report
    // ─────────────────────────────────────────────────────────────

    private boolean hasAuxFields(StepEntry st) {
        return (st.getByproducts() != null && !st.getByproducts().isEmpty())
                || st.getSampleRetainQuantity() != null
                || (st.getPackagingDetail() != null && !st.getPackagingDetail().isEmpty())
                // G2: 自定义字段值非空也需写 YIELD 辅助报工 (否则 hasAuxFields=false → writeYieldAuxReport
                // 不被调用 → customFields 静默丢失, 即使该行没有副产/留样/包装明细)。
                || (st.getCustomFields() != null && !st.getCustomFields().isEmpty());
    }

    private void writeRemainingYieldDetails(MaterializeContext ctx, Long batchId, StepEntry step,
                                            boolean quantitiesAlreadyReported) {
        boolean carryQuantities = !quantitiesAlreadyReported
                && (step.getInputQuantity() != null || step.getOutputQuantity() != null);
        boolean hasAux = hasAuxFields(step);
        if (carryQuantities || hasAux) {
            writeYieldAuxReport(ctx, batchId, step, carryQuantities, !hasAux);
        }
    }

    /**
     * SP-G G3a: 将副产物/留样/包装明细写入 ProductionReport (reportType=YIELD, costCategory=null)，
     * 让 YieldCalculationServiceImpl.getYield → StepYieldDTO 读取，
     * 进而 OrderCostBreakdownService.computeByBatch 消费。
     *
     * <p>packagingDetail 模板继承 (从 ProductWorkProcess 继承) 仅在 YieldReportServiceImpl 操作员
     * 手机端报工路径中执行 (需要 workProcessTaskId + pwpConfig 查找)。文员逐道录入无 WorkProcess
     * 基础设施，故降级：仅在 req 显式提供 packagingDetail 时写入，不尝试模板继承。
     * 若将来需要继承，应在 SP-G 后续子项中为 ClerkProcessEntryService 引入 ProductWorkProcess 查找。
     */
    private void writeYieldAuxReport(MaterializeContext ctx, Long productionBatchId, StepEntry st,
                                     boolean carryQuantities, boolean quantityOnly) {
        ProductionReport report = new ProductionReport();
        report.setFactoryId(ctx.getFactoryId());
        report.setBatchId(productionBatchId);
        report.setWorkerId(ctx.getUserId());
        report.setReportType("YIELD");
        report.setReportMode(ReportMode.MODE_1);
        report.setReportDate(resolveReportDate(st));
        report.setProcessOrder(st.getProcessOrder());
        Map<String, Object> fields = processEntryCustomFields(st);
        if (quantityOnly) {
            fields.put(ProductionReport.CLERK_QUANTITY_LEDGER_KEY, true);
        }
        report.setCustomFields(fields);
        // 每道工序只允许一条报工承载投入和产出。没有调料或人工报工时，由这条记录承载数量。
        if (carryQuantities) {
            setClerkReportQuantities(report, st);
        }
        if (st.getByproducts() != null && !st.getByproducts().isEmpty()) {
            report.setByproducts(toByproductMaps(st.getByproducts()));
        }
        report.setSampleRetainQuantity(st.getSampleRetainQuantity());
        if (st.getPackagingDetail() != null && !st.getPackagingDetail().isEmpty()) {
            report.setPackagingDetail(st.getPackagingDetail());
        }
        reportRepo.save(report);
        recordProcessParamDeviationCase(report);
        // 🔴 副产落**生产仓**: 只把名字/重量记在报工里是不够的 —— 不落 material_batches 的话
        // 盘点看不到它, 抵扣就永远没有输入。buildByproductBatch 早写好了但一直没人调
        // (2026-08-01 走查发现, prod 895 条批次里 BYPRODUCT 0 条), 这里是它的接线点。
        // 匹配不上 BOM 声明的副产会被跳过而不是拦住报工, 理由见 materializer 类注释。
        if (byproductBatchMaterializer != null && report.getByproducts() != null
                && !report.getByproducts().isEmpty()) {
            byproductBatchMaterializer.materialize(
                    ctx.getFactoryId(), ctx.getProductTypeId(), report.getId(), report.getByproducts());
        }
    }

    /**
     * F3: 校验 chain 路径单个 step 的自定义字段 key 白名单 (与 sheet 路径同一诚实-400 契约)。
     *
     * <p>只在 {@code st.getCustomFields()} 非空时查库解析 (factory, productTypeId, processOrder) →
     * WorkProcess.customFieldSchema, 再调共享 {@link ProcessCustomFieldValidation#checkKeys}。
     * null-tolerant: repos 未注入 (测试 @InjectMocks) / 缺定位信息 / 找不到工序配置 → skip (放行),
     * 与 sheet 路径 {@code ProcessSheetServiceImpl.validateCustomFields} 的兜底语义一致。
     */
    private void validateStepCustomFields(String factoryId, String planId, String productTypeId, StepEntry st) {
        Map<String, Object> cf = st.getCustomFields();
        if (cf == null || cf.isEmpty()) {
            return; // 无自定义字段 —— 最常见路径, 提前返回避免查库
        }
        if (productWorkProcessRepository == null || workProcessRepository == null) {
            return; // 测试 @InjectMocks 未注入这两个 repo —— 放行 (与其它 null-tolerant 依赖一致)
        }
        if (productTypeId == null || st.getProcessOrder() == null) {
            return; // 无法定位该道 WorkProcess —— 防御性放行
        }
        List<ProductWorkProcess> pwps = productWorkProcessRepository
                .findByFactoryIdAndProductTypeIdOrderByProcessOrderAsc(factoryId, productTypeId);
        ProductWorkProcess pwp = pwps.stream()
                .filter(p -> st.getProcessOrder().equals(p.getProcessOrder()))
                .findFirst()
                .orElse(null);
        if (pwp == null || pwp.getWorkProcessId() == null) {
            return; // 找不到对应工序配置 —— 无 schema 可校验, 放行
        }
        WorkProcess wp = workProcessRepository.findById(pwp.getWorkProcessId()).orElse(null);
        if (wp == null) {
            return;
        }
        ProcessCustomFieldValidation.checkKeys(wp.getCustomFieldSchema(), cf.keySet(), wp.getProcessName());
        // 产品标准: 本计划锁定的那一版画布里该工序节点配的参数覆盖同名字段的标准; 没配/没锁定 = 原 schema
        st.setParamChecks(ProcessParamCheck.evaluate(
                standardsSchema(factoryId, planId, wp), cf));
    }

    /** 工序 schema + 计划锁定的产品工艺版本(selectedWorkflowRevision)里同工序唯一节点的画布参数标准。 */
    private List<Map<String, Object>> standardsSchema(String factoryId, String planId, WorkProcess wp) {
        List<Map<String, Object>> schema = wp.getCustomFieldSchema();
        if (schema == null || planId == null || planRepository == null || workflowRevisionRepository == null) {
            return schema;
        }
        return planRepository.findByIdAndFactoryId(planId, factoryId)
                .map(com.cretas.aims.entity.ProductionPlan::getSelectedWorkflowRevisionId)
                .flatMap(id -> id == null ? Optional.<com.cretas.aims.entity.ProductProcessWorkflowRevision>empty()
                        : workflowRevisionRepository.findByIdAndFactoryId(id, factoryId))
                .map(rev -> com.cretas.aims.entity.workprocess.ProcessParamStandards.overlay(schema,
                        com.cretas.aims.entity.workprocess.ProcessParamStandards.paramsOf(
                                rev.getNodesJson(), null, wp.getId())))
                .orElse(schema);
    }

    /** 将 ProcessChainEntryRequest.Byproduct 列表转换为 jsonb-ready Map 列表 (mirror YieldReportServiceImpl). */
    private static void setClerkReportQuantities(ProductionReport report, StepEntry step) {
        report.setClerkQuantityPrecision(true);
        report.setInputQuantity(step.getInputQuantity());
        report.setOutputQuantity(step.getOutputQuantity());
        report.setInputUnit(inputUnitOf(step));
        report.setOutputUnit(outputUnitOf(step));
    }

    private Map<String, Object> processEntryCustomFields(StepEntry st) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("processEntryStepKey", processEntryStepKey(st));
        if (st.getProcessName() != null && !st.getProcessName().isBlank()) {
            fields.put("processEntryProcessName", st.getProcessName());
        }
        if (st.getProcessCategory() != null && !st.getProcessCategory().isBlank()) {
            fields.put("processEntryProcessCategory", st.getProcessCategory());
        }
        // G2 KEYSTONE (materialize-land): 用户自定义字段值 (波美度/添加剂量/备注等, WorkProcess
        // .customFieldSchema 配置驱动) 落 ProductionReport.customFields。命名空间隔离
        // ("clerkCustomFields" 子 key) —— 不能与上面的内部记账 key 拍平合并: processEntryStepKey
        // 被 YieldCalculationServiceImpl 读取用于按 (order|name|category) 去重分组, 直接
        // fields.putAll(st.getCustomFields()) 会有把用户字段名撞上未来新增内部 key 的风险,
        // 也让"哪些是内部记账 / 哪些是用户填的"混在一起不可辨识。
        if (st.getCustomFields() != null && !st.getCustomFields().isEmpty()) {
            fields.put("clerkCustomFields", st.getCustomFields());
        }
        // 工艺标准参数快照 (当时的标准值/上下限 + 判定), 只有配了上下限且填了值才有。
        if (st.getParamChecks() != null && !st.getParamChecks().isEmpty()) {
            fields.put("paramChecks", st.getParamChecks());
        }
        return fields;
    }

    private void recordProcessParamDeviationCase(ProductionReport report) {
        if (processParamDeviationCaseService != null) {
            // Clerk fan-out rows do not otherwise carry product_type_id. Resolve it
            // from the factory-scoped batch so secrecy filtering can remain useful;
            // an unresolved batch deliberately stays null and is fail-closed on read.
            if (report.getProductTypeId() == null && batchRepo != null && report.getBatchId() != null) {
                batchRepo.findByIdAndFactoryId(report.getBatchId(), report.getFactoryId())
                        .map(ProductionBatch::getProductTypeId)
                        .ifPresent(report::setProductTypeId);
            }
            processParamDeviationCaseService.recordReport(report);
        }
    }

    private String processEntryStepKey(StepEntry st) {
        return (st.getProcessOrder() == null ? 0 : st.getProcessOrder())
                + "|" + safeKeyPart(st.getProcessName())
                + "|" + safeKeyPart(st.getProcessCategory());
    }

    private String safeKeyPart(String value) {
        return value == null ? "" : value.trim();
    }

    private List<Map<String, Object>> toByproductMaps(List<ProcessChainEntryRequest.Byproduct> bps) {
        if (bps == null || bps.isEmpty()) return null;
        List<Map<String, Object>> result = new ArrayList<>();
        for (ProcessChainEntryRequest.Byproduct b : bps) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", b.getName());
            m.put("quantity", b.getQuantity());
            if (b.getUnit() != null) m.put("unit", b.getUnit());
            // 副产回收价 (¥/单位): 必须写进报工, 否则 computeByBatch 的 accumulateByproducts
            // 读不到 unitPrice → value=0 → 副产回收=0 (严格测试 2026-06-24 抓到)。
            if (b.getUnitPrice() != null) m.put("unitPrice", b.getUnitPrice());
            result.add(m);
        }
        return result;
    }

    // ─────────────────────────────────────────────────────────────
    // Seasoning cost (SP-A RecipeCostCalculator)
    // ─────────────────────────────────────────────────────────────

    /**
     * 调料配方按工序 (2026-07-13): 优先按工序的 WorkProcess.processCategory (熟制/注射) 识别调味步,
     * 跨 legacy/workflow 两模式都 work; 解析不到时回退原名字正则/SEASONING/potCount 兜底 (零回归)。
     */
    private boolean isSeasoningStep(String factoryId, String productTypeId, StepEntry st) {
        // audit Finding 1 修复: 仅当该步"真配了 per-工序 调料"才按新路径认调味步。
        // ⛔ 不能单凭工序类别=熟制/注射 就认 —— 那会让一个"被重新归类为熟制"的共享工序(未配调料)
        //    误触发下方旧整-SKU 回退, 把整个 SKU 调料成本再算一遍 → double-count(无配置即触发)。
        //    有配置的步 → computePerProcessSeasoningCost 返非 null 独占核算, 不碰旧回退。
        if (hasPerProcessSeasoningConfig(factoryId, productTypeId, st)) {
            return true;
        }
        return isSeasoningStep(st);
    }

    /**
     * 该报工步是否已配 per-工序 调料或注射绝对量。
     * 决定是否走工序绑定路径；未配置时只允许读取同一 BOM 下的整 SKU 调料绑定。
     */
    private boolean hasPerProcessSeasoningConfig(String factoryId, String productTypeId, StepEntry st) {
        if (bomRecipeRepo == null || bomSeasoningItemRepo == null || bomProcessInjectionConfigRepository == null) {
            return false;
        }
        WorkProcess wp = resolveStepWorkProcess(factoryId, productTypeId, st);
        if (wp == null || wp.getId() == null) return false;
        Optional<BomRecipe> bomOpt = bomRecipeRepo
                .findByFactoryIdAndProductTypeIdAndIsCurrentTrue(factoryId, productTypeId);
        if (bomOpt.isEmpty()) return false;
        String recipeId = bomOpt.get().getId();
        String wpId = wp.getId();
        if (!bomSeasoningItemRepo.findByRecipeIdAndWorkProcessIdOrderBySeqAsc(recipeId, wpId).isEmpty()) {
            return true;
        }
        return bomProcessInjectionConfigRepository
                .findByRecipeIdAndWorkProcessIdAndDeletedAtIsNull(recipeId, wpId).isPresent();
    }

    /**
     * 跨模式定位报工步对应的 WorkProcess: 优先按工序名 (legacy+workflow 通用), 名字不唯一时按
     * processOrder (legacy 链) 消歧; 名字缺失回退 processOrder。解析不到返 null。
     */
    /** 物料大类 (原料/辅料/包材); 查不到传 null = 按最严格口径。 */
    private String rawMainCategory(String factoryId, MaterialBatch rawMb) {
        if (rawMaterialTypeRepository == null || rawMb.getMaterialTypeId() == null) {
            return null;
        }
        return rawMaterialTypeRepository.findByIdAndFactoryId(rawMb.getMaterialTypeId(), factoryId)
                .map(com.cretas.aims.entity.RawMaterialType::getMainCategory).orElse(null);
    }

    /**
     * 解析 BOM/调料配方归属的成品 SKU —— 取所属生产计划的产品。
     *
     * <p>BOM 只挂成品; WIP 批次拿自己产出的半成品去查 BOM 必然落空。解析不到(无 planId /
     * 计划不存在 / repo 未注入)时返 null, 调用方回落各批自己的 productTypeId, 与旧行为一致。
     */
    private String resolveRecipeProductTypeId(String planId) {
        if (planId == null || planId.isBlank() || planRepository == null) {
            return null;
        }
        return planRepository.findById(planId)
                .map(ProductionPlan::getProductTypeId)
                .filter(id -> id != null && !id.isBlank())
                .orElse(null);
    }

    private WorkProcess resolveStepWorkProcess(String factoryId, String productTypeId, StepEntry st) {
        if (workProcessRepository == null) return null;
        String pn = st.getProcessName();
        if (pn != null && !pn.isBlank()) {
            List<WorkProcess> byName = workProcessRepository.findByFactoryIdAndProcessName(factoryId, pn.trim());
            if (byName.size() == 1) return byName.get(0);
            if (byName.size() > 1) {
                WorkProcess viaOrder = resolveViaProductWorkProcess(factoryId, productTypeId, st);
                if (viaOrder != null) {
                    for (WorkProcess w : byName) {
                        if (w.getId() != null && w.getId().equals(viaOrder.getId())) return viaOrder;
                    }
                }
                return byName.get(0);
            }
        }
        return resolveViaProductWorkProcess(factoryId, productTypeId, st);
    }

    private WorkProcess resolveViaProductWorkProcess(String factoryId, String productTypeId, StepEntry st) {
        if (productWorkProcessRepository == null || workProcessRepository == null) return null;
        if (productTypeId == null || st.getProcessOrder() == null) return null;
        List<ProductWorkProcess> pwps = productWorkProcessRepository
                .findByFactoryIdAndProductTypeIdOrderByProcessOrderAsc(factoryId, productTypeId);
        ProductWorkProcess pwp = pwps.stream()
                .filter(p -> st.getProcessOrder().equals(p.getProcessOrder()))
                .findFirst().orElse(null);
        if (pwp == null || pwp.getWorkProcessId() == null) return null;
        return workProcessRepository.findById(pwp.getWorkProcessId()).orElse(null);
    }

    private boolean isSeasoningStep(StepEntry st) {
        if ("SEASONING".equals(st.getProcessCategory())) {
            return true;
        }
        if (st.getProcessCategory() == null && st.getPotCount() != null) {
            return true;
        }
        // 2026-06-30: 熟制/卤制/注射等道按工序名识别为调味道 (与"未识别为调味"警告同正则)。
        //   实测 F006 熟制道 processCategory='加工' 且熟制 grid 无 potCount 字段 → 此前 isSeasoningStep
        //   恒 false → 调料成本结构性恒 0 (配了调料配方也不流入)。按名识别后让配方调料成本自动流入,
        //   无需每个 熟制 process 手动配 processCategory=SEASONING。
        //   安全: 无配方时 computeSeasoningCost 仍返 0 + warning (无成本变化);
        //   buildPotRawKgs 单锅=整批投入 → dosage×投料量 (投料-based) 计算正确。
        String pn = st.getProcessName();
        return pn != null && pn.matches(".*(熟|卤|煮|腌|注射|入味|调味).*");
    }

    /**
     * 跨天: 报工日期取该工序实际操作日 ({@code st.processDate})；未填回退当天。
     * 让焯水/熟制等工序跨天时, 成本报工归到各自真实日期 (成本按日归集正确)。
     */
    private LocalDate resolveReportDate(StepEntry st) {
        return st.getProcessDate() != null ? st.getProcessDate() : LocalDate.now();
    }

    /**
     * 调料配方按工序 (2026-07-13) 的成本核算. 返 null 表示"该步不走 per-工序 路径"
     * (repos 未注入 / 解析不到工序 / 该工序未配 per-工序 调料) → 调用方落原整-SKU 逻辑, 零回归。
     *
     * <p>注射工序: 成本 = 配置的绝对注射量(kg) × 注射内容(INJECTION 段)每kg单价 (Steve 2026-07-13 绝对量口径)。
     * 熟制工序: 成本 = 逐锅原料 × 熟制/kg × (第一锅×1, 后续×该工序第二锅比例)。
     * 各工序只读自己 workProcessId 名下的调料明细 → 天然不跨工序重复计。
     */
    private BigDecimal computePerProcessSeasoningCost(String factoryId, String productTypeId,
                                                      StepEntry st, List<BigDecimal> potRawKgs,
                                                      List<String> warnings) {
        if (bomRecipeRepo == null || bomSeasoningItemRepo == null || bomProcessInjectionConfigRepository == null) {
            return null; // 仅供不完整 Mockito fixture；Spring 运行时依赖均为必注入。
        }
        WorkProcess wp = resolveStepWorkProcess(factoryId, productTypeId, st);
        if (wp == null || wp.getId() == null) return null;
        Optional<BomRecipe> bomOpt = bomRecipeRepo
                .findByFactoryIdAndProductTypeIdAndIsCurrentTrue(factoryId, productTypeId);
        if (bomOpt.isEmpty()) return null;
        String recipeId = bomOpt.get().getId();
        String wpId = wp.getId();

        List<BomSeasoningItem> lines = bomSeasoningItemRepo
                .findByRecipeIdAndWorkProcessIdOrderBySeqAsc(recipeId, wpId);
        if (SeasoningProcessCategory.INJECTION.equals(wp.getProcessCategory())) {
            Optional<BomProcessInjectionConfig> configOpt = bomProcessInjectionConfigRepository
                    .findByRecipeIdAndWorkProcessIdAndDeletedAtIsNull(recipeId, wpId);
            if (lines.isEmpty() && configOpt.isEmpty()) {
                return null;
            }
            // 注射: 绝对注射量 × 注射内容每kg单价; potRawKgs=null → 熟制段成本 0
            BigDecimal injectionAmountKg = configOpt
                    .map(BomProcessInjectionConfig::getInjectionAmountKg).orElse(null);
            if (injectionAmountKg == null) {
                // audit Finding 3 修复: 配了注射内容但没填注射量 → 不静默 0, 明确 warning 指向配置位置
                String pn = st.getProcessName() == null ? String.valueOf(st.getProcessOrder()) : st.getProcessName();
                warnings.add("注射工序「" + pn + "」已配注射内容但未填注射量(kg)，注射调料成本暂记 0；"
                        + "请在「生产 → BOM 配方 → 调料配方」补该工序注射量。");
                return BigDecimal.ZERO;
            }
            SeasoningCost sc = RecipeCostCalculator.compute(lines, injectionAmountKg, null);
            warnUnpricedSeasoning(sc, warnings);
            return sc.getTotal();
        }
        if (lines.isEmpty()) {
            return null;
        }
        // 熟制只读每条调料 binding 的锅序比例；不存在 process/header fallback。
        SeasoningCost sc = RecipeCostCalculator.computeBindingPotRules(lines, potRawKgs);
        warnUnpricedSeasoning(sc, warnings);
        return sc.getTotal();
    }

    /**
     * 调料工作区 2026-09-02 起允许绑定没有成本价的物料; 算法把它们按 0 计入并登记名字,
     * 这里必须把「按 0 计了」说出来 —— 与本文件其它「暂记 0 + warning」同一口径, ⛔ 不静默。
     */
    private static void warnUnpricedSeasoning(SeasoningCost sc, List<String> warnings) {
        if (sc == null || sc.getUnpricedNames() == null || sc.getUnpricedNames().isEmpty()) {
            return;
        }
        warnings.add("调料「" + String.join("、", sc.getUnpricedNames())
                + "」缺少成本价，其调料成本暂记 0；请在「物料主数据」维护移动平均库存成本或未税采购参考价后重新核算。");
    }

    private BigDecimal computeSeasoningCost(String factoryId, String productTypeId,
                                             StepEntry st, List<String> warnings) {
        BigDecimal injectionRawKg = nz(st.getInputQuantity());
        List<BigDecimal> potRawKgs = buildPotRawKgs(st);

        // 调料配方按工序：仅当该报工步能解析到工序且该工序已配置时按工序计算。
        BigDecimal perProcess = computePerProcessSeasoningCost(factoryId, productTypeId, st, potRawKgs, warnings);
        if (perProcess != null) {
            return perProcess;
        }

        // 整 SKU 调料也只读当前 BOM；缺失配置时明确告警，不再读取旧表。
        if (bomRecipeRepo != null && bomSeasoningItemRepo != null) {
            Optional<BomRecipe> bomOpt = bomRecipeRepo
                    .findByFactoryIdAndProductTypeIdAndIsCurrentTrue(factoryId, productTypeId);
            if (bomOpt.isPresent()) {
                // 整-SKU 路径只取未绑定工序的明细；按工序明细由上方路径独占核算。
                List<BomSeasoningItem> bomSeasoning =
                        bomSeasoningItemRepo.findByRecipeIdAndWorkProcessIdIsNullOrderBySeqAsc(bomOpt.get().getId());
                if (!bomSeasoning.isEmpty()) {
                    SeasoningCost sc = RecipeCostCalculator.compute(
                            bomSeasoning, injectionRawKg, potRawKgs);
                    warnUnpricedSeasoning(sc, warnings);
                    return sc.getTotal();
                }
                warnings.add("产品 " + productTypeId + " 的当前 BOM 无调料明细，调料成本暂记 0；"
                        + "请核对「生产 → BOM 配方 → 调料配方」。");
                return BigDecimal.ZERO;
            }
        } else {
            log.error("[SEASONING-COST] BOM repositories unavailable (factory={}, sku={})",
                    factoryId, productTypeId);
            warnings.add("BOM 调料配置服务不可用，调料成本暂记 0；请联系管理员检查服务配置。");
            return BigDecimal.ZERO;
        }

        warnings.add("产品 " + productTypeId + " 未设置当前 BOM 调料配方，调料成本暂记 0；"
                + "请在「生产 → BOM 配方 → 调料配方」完成配置后重新核算。");
        return BigDecimal.ZERO;
    }

    private List<BigDecimal> buildPotRawKgs(StepEntry st) {
        int n = st.getPotCount() != null && st.getPotCount() > 0 ? st.getPotCount() : 1;
        // SP-F Fix 1: N > 1 时必须逐锅填写原料投入量，不允许静默等分。
        // 沉默等分会在各锅原料量不同时（这是 N>1 的典型场景）产生错误的调料成本。
        if (n > 1) {
            List<BigDecimal> supplied = st.getPotRawKgs();
            if (supplied == null || supplied.isEmpty() || supplied.size() != n) {
                throw new BusinessException(400,
                        "N 锅生产必须逐锅填写原料投入量 (锅数=" + n + ", 已填=" +
                                (supplied == null ? 0 : supplied.size()) + ")");
            }
            return supplied;
        }
        // N == 1 (单锅或未指定锅数): 沿用原逻辑 — 有 potRawKgs 用 potRawKgs，否则用整批投入量。
        if (st.getPotRawKgs() != null && !st.getPotRawKgs().isEmpty()) {
            return st.getPotRawKgs();
        }
        BigDecimal input = nz(st.getInputQuantity());
        return List.of(input);
    }

    // ─────────────────────────────────────────────────────────────
    // Labor cost calculation
    // ─────────────────────────────────────────────────────────────

    /**
     * SP-C: 从 factory_cost_settings 读工时单价; 未配置则回退 LABOR_RATE_DEFAULT 并记 warning.
     * null-tolerant: costSettingsRepository 为 null 时(测试 @InjectMocks 未注入)直接走 fallback.
     * public for testing — mirrors minutesBetween visibility pattern.
     * SP-F: 提升到接口 (ClerkProcessEntryService) 供 ProcessSheetService 复用。
     */
    @Override
    public BigDecimal resolveLaborRate(String factoryId, List<String> warnings) {
        if (costSettingsRepository == null) {
            return LABOR_RATE_DEFAULT;   // 测试环境 @InjectMocks 未注入 repo → 静默 fallback, 不 NPE
        }
        return costSettingsRepository.findByFactoryId(factoryId)
                .map(FactoryCostSettings::getLaborHourlyRate)
                .filter(r -> r != null && r.signum() > 0)
                .orElseGet(() -> {
                    warnings.add("工时单价未配置, 本批人工成本按默认 " + LABOR_RATE_DEFAULT
                            + " 元/工时计入; 如需覆盖请在工厂成本设置中配置工时单价");
                    return LABOR_RATE_DEFAULT;
                });
    }

    private BigDecimal computeLaborCost(StepEntry st, BigDecimal laborRate) {
        if (st.getLaborStartTime() == null || st.getLaborEndTime() == null
                || st.getWorkerCount() == null || st.getWorkerCount() <= 0) {
            return BigDecimal.ZERO;
        }
        int minutes = minutesBetween(st.getLaborStartTime(), st.getLaborEndTime());
        if (minutes <= 0) return BigDecimal.ZERO;
        BigDecimal workerHours = new BigDecimal(minutes)
                .divide(new BigDecimal("60"), 4, RoundingMode.HALF_UP)
                .multiply(new BigDecimal(st.getWorkerCount()));
        return workerHours.multiply(laborRate).setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * SP-F Task 1.4: 多段工时求和版本。
     *
     * <p>每段: (end-start 分钟 / 60) × workerCount → 小时数 (scale 4, HALF_UP)。
     * 所有段求和后 × rate, 最终 setScale(2, HALF_UP)。
     * 与单段方法的舍入形状完全一致 (per-segment divide then multiply)。
     *
     * <p>public, 供测试及未来 ProcessSheetServiceImpl 调用。
     */
    @Override
    public BigDecimal computeLaborCost(List<LaborSegment> segs, BigDecimal rate) {
        if (segs == null || segs.isEmpty()) return BigDecimal.ZERO;
        BigDecimal hours = segs.stream()
                .map(s -> {
                    int minutes = minutesBetween(s.getStartTime(), s.getEndTime());
                    if (minutes <= 0) return BigDecimal.ZERO;
                    int workers = s.getWorkerCount() == null ? 0 : s.getWorkerCount();
                    if (workers <= 0) return BigDecimal.ZERO;
                    return new BigDecimal(minutes)
                            .divide(new BigDecimal("60"), 4, RoundingMode.HALF_UP)
                            .multiply(new BigDecimal(workers));
                })
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return hours.multiply(rate).setScale(2, RoundingMode.HALF_UP);
    }

    /** Parse "HH:mm" → integer minutes. Handles overnight spans (end < start → +24h). */
    public int minutesBetween(String hhmmStart, String hhmmEnd) {
        try {
            int[] s = parseHHMM(hhmmStart);
            int[] e = parseHHMM(hhmmEnd);
            int startMin = s[0] * 60 + s[1];
            int endMin = e[0] * 60 + e[1];
            if (endMin < startMin) endMin += 24 * 60;
            return endMin - startMin;
        } catch (Exception ex) {
            log.warn("无法解析人工时间段: start={}, end={}", hhmmStart, hhmmEnd);
            return 0;
        }
    }

    private int[] parseHHMM(String hhmm) {
        String[] parts = hhmm.trim().split(":");
        return new int[]{ Integer.parseInt(parts[0]), Integer.parseInt(parts[1]) };
    }

    // ─────────────────────────────────────────────────────────────
    // Warehouse lookup
    // ─────────────────────────────────────────────────────────────

    /**
     * SP-F: 提升到接口 (ClerkProcessEntryService) 供 ProcessSheetService 复用 (单一真相)。
     */
    @Override
    public String resolveWarehouseId(String factoryId, String code, List<String> warnings) {
        return warehouseRepo.findByFactoryIdAndCodeAndDeletedAtIsNull(factoryId, code)
                .map(w -> w.getId())
                .orElseGet(() -> {
                    // Fallback: any warehouse in this factory (factory-scoped, no cross-tenant scan)
                    return warehouseRepo.findFirstByFactoryIdAndDeletedAtIsNull(factoryId)
                            .map(w -> {
                                warnings.add("工厂 " + factoryId + " 无 " + code + " 仓库，使用第一个可用仓库");
                                return w.getId();
                            })
                            .orElseGet(() -> {
                                warnings.add("工厂 " + factoryId + " 无任何仓库，warehouseId 使用 placeholder");
                                return "WH-DEFAULT";
                            });
                });
    }

    // ─────────────────────────────────────────────────────────────
    // Idempotency store/load
    // ─────────────────────────────────────────────────────────────

    private void saveIdempotency(String factoryId, String planId,
                                  String idempotencyKey, ProcessChainEntryResult result) {
        try {
            Map<String, Object> json = objectMapper.convertValue(result, new TypeReference<>() {});
            ProcessEntryIdempotency record = new ProcessEntryIdempotency();
            record.setFactoryId(factoryId);
            record.setPlanId(planId);
            record.setIdempotencyKey(idempotencyKey);
            record.setResultJson(json);
            record.setCreatedAt(LocalDateTime.now());
            idempotencyRepo.save(record);
        } catch (Exception e) {
            log.warn("幂等结果保存失败 (非致命，下次同 key 会重新录入): {}", e.getMessage());
        }
    }

    private ProcessChainEntryResult deserializeResult(Map<String, Object> json) {
        try {
            return objectMapper.convertValue(json, ProcessChainEntryResult.class);
        } catch (Exception e) {
            log.warn("幂等结果反序列化失败，重新录入: {}", e.getMessage());
            return new ProcessChainEntryResult();
        }
    }

    // ─────────────────────────────────────────────────────────────
    // Utilities
    // ─────────────────────────────────────────────────────────────

    private static String inputUnitOf(StepEntry step) {
        return firstNonBlank(step.getInputUnit(), step.getUnit(), "kg");
    }

    private static String outputUnitOf(StepEntry step) {
        return firstNonBlank(step.getOutputUnit(), step.getUnit(), "kg");
    }

    private static String resolveBatchOutputUnit(List<StepEntry> steps) {
        if (steps != null) {
            for (int i = steps.size() - 1; i >= 0; i--) {
                StepEntry step = steps.get(i);
                if (step != null) {
                    String unit = firstNonBlank(step.getOutputUnit(), step.getUnit());
                    if (unit != null) return unit;
                }
            }
        }
        return "kg";
    }

    /**
     * D-W-01 (L1): 原地重物化要换批次的产出单位时, 计划量那一侧按建批时的同一条规则重认一次。
     *
     * <ul>
     *   <li>计划量 = 计划的计划量 ⇒ 来自计划: 计划单位 (与新产出单位等价就记产出写法);</li>
     *   <li>计划没给数、计划量 = 上次的产出量 ⇒ 建批时退回了产出量: 跟着这次的产出走 (数量与单位一起);</li>
     *   <li>都对不上 ⇒ 认不出, 不动 —— 已记的 plannedUnit 本来就描述没变的 plannedQuantity;
     *       存量 null 留给实体按计划单位判 (不同就不算)。</li>
     * </ul>
     */
    private void refreshPlannedSideOnRematerialize(String factoryId, ProductionBatch pb,
                                                   BigDecimal newQuantity, String newUnit) {
        BigDecimal planned = pb.getPlannedQuantity();
        if (planned == null) {
            return;
        }
        com.cretas.aims.entity.ProductionPlan plan = planRepository == null || pb.getProductionPlanId() == null
                ? null : planRepository.findById(pb.getProductionPlanId()).orElse(null);
        BigDecimal planQuantity = plan == null ? null : plan.getPlannedQuantity();
        if (planQuantity != null && planned.compareTo(planQuantity) == 0) {
            pb.setPlannedUnit(plannedUnitForBatch(factoryId, plan.getPlannedUnit(), newUnit));
        } else if (planQuantity == null && pb.getQuantity() != null && planned.compareTo(pb.getQuantity()) == 0) {
            pb.setPlannedQuantity(newQuantity);
            pb.setPlannedUnit(newUnit);
        }
    }

    /**
     * D-W-01: 从计划拷来的计划量按哪个单位计。与产出单位是同一个单位 (单位契约判, ⛔ 不比字符串)
     * 就记成产出单位的写法, 实体按同单位算效率; 否则记计划单位, 实体判跨单位、效率留 null。
     * 计划没写单位 = 判不了, 不记 (旧行为)。
     */
    private String plannedUnitForBatch(String factoryId, String planUnit, String outputUnit) {
        String planned = firstNonBlank(planUnit);
        if (planned == null) {
            return null;
        }
        if (unitContractService != null && outputUnit != null
                && unitContractService.areEquivalent(factoryId, planned, outputUnit)) {
            return outputUnit;
        }
        return planned;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value.trim();
        }
        return null;
    }

    private static BigDecimal edgeUnitPrice(ResolvedEdge edge) {
        if (edge.getResolvedUnitPrice() != null) {
            return edge.getResolvedUnitPrice();
        }
        MaterialBatch source = edge.getSourceBatch();
        if (source.getUnitPrice() == null
                && source.getOwnership() == com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED) {
            // 客户自带料对本厂是「已知 0」(加工口径, 见结单 describeCustomerSuppliedNote), 不是「未知」;
            // 只有本厂自有料缺单价才让批次成本不完整。
            return BigDecimal.ZERO;
        }
        return source.getUnitPrice();
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
