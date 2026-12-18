package com.cretas.aims.service.orchestration;

import com.cretas.aims.repository.product.ProductPackagingSpecRepository;
import com.cretas.aims.service.inventory.FinishedGoodsPackagingSnapshot;

import com.cretas.aims.dto.orchestration.*;
import com.cretas.aims.entity.*;
import com.cretas.aims.entity.config.FactoryTriggerChain;
import com.cretas.aims.entity.enums.*;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.event.*;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.config.FactoryTriggerChainRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.BatchConsumptionService;
import com.cretas.aims.service.LinkArrayService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.QualityInspectionService;
import com.cretas.aims.service.inventory.FgQuantityUnitConverter;
import com.cretas.aims.service.sales.SellableLineDomainResolver;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

/**
 * 供应链联动编排服务
 *
 * <p>监听 Spring ApplicationEvent，驱动跨模块的供应链自动化流程：
 * <ul>
 *   <li>正向链：SO确认 → 库存检查 → 生产计划 → BOM展开 → 采购建议</li>
 *   <li>反向链：报工完成 → 成品入库 → 生产计划更新 → SO通知</li>
 *   <li>物料链：原辅料入库 → 重新检查待匹配PP的物料充足性</li>
 * </ul>
 *
 * <p>所有监听方法均包含异常隔离：联动失败不影响触发方的主流程。
 *
 * @author Cretas Team
 * @since 2026-02-19
 */
@Service
@RequiredArgsConstructor
public class SupplyChainOrchestrator {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.inventory.FinishedGoodsReservationLock finishedGoodsReservationLock;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.asyncops.AsyncTaskFailureLedger asyncTaskFailureLedger;

    private static final Logger log = LoggerFactory.getLogger(SupplyChainOrchestrator.class);

    /** 已结束的订单不再预留、不再建计划。 */
    private static final java.util.Set<SalesOrderStatus> TERMINAL_ORDER_STATUSES = java.util.Set.of(
            SalesOrderStatus.COMPLETED, SalesOrderStatus.CANCELLED, SalesOrderStatus.SHORT_CLOSED);

    private final InventoryMatchingService inventoryMatchingService;
    private final BomExpansionService bomExpansionService;
    private final ProcurementSuggestionService procurementSuggestionService;
    private final ProductionPlanRepository productionPlanRepository;
    private final ProductionBatchRepository productionBatchRepository;
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.production.CompletionInspectionGuard completionInspectionGuard;
    private final FinishedGoodsBatchRepository finishedGoodsBatchRepository;

    @Autowired(required = false)
    private ProductPackagingSpecRepository productPackagingSpecRepository;
    private final ApplicationEventPublisher applicationEventPublisher;

    @Autowired(required = false)
    private com.cretas.aims.service.production.SecondaryPlanFeedService secondaryPlanFeedService;

    @Autowired(required = false)
    private com.cretas.aims.service.scheduling.CancelledPlanScheduleCascade planScheduleCascade;
    private final QualityInspectionService qualityInspectionService;
    private final BatchConsumptionService batchConsumptionService;
    private final ProductTypeRepository productTypeRepository;
    private final SalesOrderRepository salesOrderRepository;
    private final ProductionPlanService productionPlanService;

    /**
     * 订单行卖的是成品 / 物料 / 主数据已缺失 —— 判定收敛在这一个类里。
     * 发货扣库存那条路（{@code SalesServiceImpl}）调的是同一个 bean，⛔ 不要在这里再抄一份判据。
     */
    private final SellableLineDomainResolver sellableLineDomainResolver;

    /**
     * PRODUCTION_TO_FINISHED 血缘边接线点。字段注入 (required=false) 不改构造器 ——
     * 本类构造器被单测按位置参数直接 new。
     *
     * <p>⚠️ 这是三个成品入库写点里<b>唯一</b>手里直接握着 ProductionBatch 的那个，
     * 所以它走 {@code recordProductionToFinished} 精确写边，不需要 plan→batch 对齐。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.lineage.LineageEdgeRecorder lineageEdgeRecorder;

    /** B291: 成品入库流水 (每次新建成品批次 / 追加实收在同一事务里写一行)。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.inventory.FinishedGoodsInboundLedgerService finishedGoodsInboundLedger;

    /**
     * doomed-tx 隔离 (2026-08-01 incident) — 见 {@link #expandBomAndCheckMaterialIsolated}.
     * 不用 {@code @Transactional(REQUIRES_NEW)} 私有方法(同类 self-invocation 绕过 AOP 代理不生效),
     * 改用 {@link org.springframework.transaction.support.TransactionTemplate} 编程式开子事务。
     */
    private final org.springframework.transaction.PlatformTransactionManager transactionManager;

    /**
     * B461: whether an order line is sold in its packaging unit is decided by the unit contract
     * (箱 / case are one unit). Field injection keeps the positional constructor used by unit tests;
     * it is required in the application context, and a missing bean fails loudly, never falls back.
     */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.production.SalesOrderPlanQuantityNormalizer salesOrderPlanQuantityNormalizer;

    /** D1 双仓流转 (2026-05-10 spec, PR #309 A1=A) — production output 默认 WH-WKS. */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.factory.WarehouseResolver warehouseResolver;

    @Autowired(required = false)
    private FactoryTriggerChainRepository triggerChainRepository;

    /**
     * 纪律排查 A7: 「完工必须先结单」的唯一读取处 (工厂开关, 默认开)。批次完工这条路也必须问它,
     * 否则批次级完工 / AI 完工会绕过结单把计划改成完工。未注入 (只在单测里) 按默认开。
     */
    @Autowired(required = false)
    private com.cretas.aims.service.discipline.FactoryDisciplinePolicy disciplinePolicy;

    /** 质检放行 (缺口 11/13): 生产完工自动入成品时叠加「待检」; 未注入 = 旧行为 AVAILABLE。 */
    @Autowired(required = false)
    private com.cretas.aims.service.quality.release.QcInspectionPolicy qcInspectionPolicy;

    /** Sprint 3 Track-F (C-LINKARRAY-1): unified link service for auto-cascade path. */
    @Autowired(required = false)
    private LinkArrayService linkArrayService;

    /**
     * @deprecated Bug #296 design fix (2026-04-18): the "skip hardcoded if chain
     * exists" semantics was fundamentally wrong — a configured chain adding one
     * side-effect (e.g. auto-QC task) would silently disable all other core
     * invariants (auto-FG, auto-BOM 扣料, 库存预留, PP 创建 etc). Chains are now
     * treated as purely ADDITIVE via {@code TriggerChainExecutor}. Hardcoded
     * handlers always run. Do NOT re-introduce early-return-on-configured-chain
     * without a per-handler opt-out flag on the chain itself. See commit log.
     */
    @Deprecated
    @SuppressWarnings("unused")
    private boolean hasConfiguredChain(String factoryId, String eventType) {
        if (triggerChainRepository == null) return false;
        List<FactoryTriggerChain> chains = triggerChainRepository
                .findByFactoryIdAndEventTypeAndEnabledTrue(factoryId, eventType);
        if (!chains.isEmpty()) return true;
        chains = triggerChainRepository.findGlobalByEventType(eventType);
        return !chains.isEmpty();
    }

    // ═══════════ 正向链：SO → 财务审核 → 库存 → 生产 → 采购 ═══════════

    /**
     * 节点①b: SO确认 → 仅记录日志（供应链联动已移至财务审核通过后）
     *
     * <p>保留此监听器用于日志/通知，但不再触发库存检查和生产计划创建。
     * 供应链联动由 {@link #onSalesOrderFinanceApproved} 驱动。
     */
    @EventListener
    @Transactional
    public void onSalesOrderConfirmed(SalesOrderConfirmedEvent event) {
        // Bug #296 design fix: trigger chains (via TriggerChainExecutor) run additively
        // alongside hardcoded handlers — not as replacements. Hardcoded logic is the
        // business baseline (auto-FG, auto-BOM 扣料, auto-QC 任务, 库存预留, PP 创建
        // 等 core invariants) and must always run. Chains can EXTEND behavior, never
        // SKIP it. See commit 9259cc5ee root cause analysis.
        log.info("═══ 供应链通知: SO确认(等待财务审核) ═══ factoryId={}, SO={}",
                event.getFactoryId(), event.getSalesOrderId());
        // 供应链联动已移至 onSalesOrderFinanceApproved，此处仅做记录
    }

    /**
     * 节点②: 财务审核通过后 → 检查成品库存 → 满足则预留，不足则创建PP
     *
     * <p>收到 {@link SalesOrderFinanceApprovedEvent} 后：
     * <ol>
     *   <li>逐行检查订单商品在成品库中的可用量</li>
     *   <li>在库的部分 → {@code reserveStock} 预留（不超过需求）</li>
     *   <li>需求 − 实际预留 &gt; 0 → {@code createProductionPlanFromSO} 按差额创建PENDING状态的PP草稿，并触发BOM展开</li>
     * </ol>
     *
     * <p>业务规则变更（2026-03-26）：生产计划只有在财务审核通过后才可创建，
     * 确保每笔订单的预估成本和利润已经过财务确认。
     *
     * <p>B1 性能修复 (2026-06-04): 加 {@link org.springframework.scheduling.annotation.Async}
     * 让供应链联动在 Spring 公共线程池执行，不阻塞财务审核 HTTP 响应。
     * 原来 publishEvent 后 Spring 同步调用本方法（同 HTTP 线程），库存检查 + PP 创建
     * 全部串行完成才返回给前端，造成"通过点击后卡很久"。
     * 审批提交后再分派异步任务，回滚的审批不会触发联动。REQUIRES_NEW 保持联动使用独立事务。
     */
    @org.springframework.scheduling.annotation.Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onSalesOrderFinanceApproved(SalesOrderFinanceApprovedEvent event) {
        // Bug #296 design fix: chains are additive, not replacements. See onSalesOrderConfirmed.
        log.info("═══ 供应链联动: 财务审核通过 ═══ factoryId={}, SO={}, approvedBy={}",
                event.getFactoryId(), event.getSalesOrderId(), event.getApprovedBy());

        try {
            if (finishedGoodsReservationLock != null) {
                finishedGoodsReservationLock.beforeReservation(event.getFactoryId());
            }
            // 与取消、收款、建发货单拿同一把行锁。首次读取就加锁，避免 Hibernate 缓存等待锁前的版本。
            // 取消先提交时读到 CANCELLED；联动先持锁时取消会等到计划提交后再检查下游。
            SalesOrder sourceOrder = salesOrderRepository
                    .findByIdAndFactoryIdForUpdate(event.getSalesOrderId(), event.getFactoryId())
                    .orElse(null);
            if (sourceOrder == null) {
                log.warn("销售订单不存在或不属于当前工厂，跳过供应链联动: factoryId={}, SO={}",
                        event.getFactoryId(), event.getSalesOrderId());
                return;
            }
            if (TERMINAL_ORDER_STATUSES.contains(sourceOrder.getStatus())) {
                log.info("销售订单已结束，跳过供应链联动: factoryId={}, SO={}, status={}",
                        event.getFactoryId(), event.getSalesOrderId(), sourceOrder.getStatus());
                return;
            }
            if (sourceOrder.getMaterialSupplyMode() == MaterialSupplyMode.CUSTOMER_SUPPLIED) {
                if (sourceOrder.getCustomerStockFulfillmentMode()
                        == CustomerStockFulfillmentMode.PRESTOCKED) {
                    var lockedBatches = inventoryMatchingService.lockReservationCandidates(sourceOrder);
                    StockCheckResult result = inventoryMatchingService.checkAvailability(
                            event.getFactoryId(), event.getSalesOrderId(), lockedBatches);
                    if (result == null || result.getLineItems() == null) {
                        log.warn("客户已有库存检查返回空结果: SO={}", event.getSalesOrderId());
                        return;
                    }
                    for (LineItemMatch match : result.getLineItems()) {
                        if (recordMissingOrderUnit(sourceOrder, match)) continue;
                        if (!match.isFullySatisfied()) {
                            log.warn("客户已有成品库存不足，不占用公司库存且不自动生产: SO={}, product={}, shortfall={}",
                                    event.getSalesOrderId(), match.getProductTypeId(), match.getShortfallQuantity());
                            continue;
                        }
                        inventoryMatchingService.reserveStock(
                                event.getFactoryId(),
                                event.getSalesOrderId(),
                                match.getSalesOrderItemId(),
                                match.getProductTypeId(),
                                match.getRequiredQuantity(),
                                lockedBatches.getOrDefault(String.valueOf(match.getSalesOrderItemId()), List.of()));
                    }
                    return;
                }
                // 客供料由仓储统一待收货任务驱动。这里禁止占用公司成品库存、自动生成
                // 采购建议或公司应付；后续生产计划必须从该销售订单显式创建并冻结归属。
                log.info("客供料销售订单跳过公司库存/采购联动，等待仓储客供收货: SO={}",
                        event.getSalesOrderId());
                return;
            }
            var lockedBatches = inventoryMatchingService.lockReservationCandidates(sourceOrder);
            StockCheckResult result = inventoryMatchingService.checkAvailability(
                    event.getFactoryId(), event.getSalesOrderId(), lockedBatches);

            if (result == null || result.getLineItems() == null) {
                log.warn("库存检查返回空结果, 跳过联动: SO={}", event.getSalesOrderId());
                return;
            }

            // The order is locked. Anchor replay protection to a line, including repeated SKUs.
            var plannedLines = productionPlanRepository
                    .findByFactoryIdAndSourceOrderId(event.getFactoryId(), event.getSalesOrderId()).stream()
                    .filter(plan -> plan.getSourceType() == PlanSourceType.CUSTOMER_ORDER
                            && plan.getStatus() != ProductionPlanStatus.CANCELLED)
                    .map(ProductionPlan::getSourceOrderItemId).filter(java.util.Objects::nonNull)
                    .collect(java.util.stream.Collectors.toSet());
            for (LineItemMatch match : result.getLineItems()) {
                if (plannedLines.contains(match.getSalesOrderItemId())) continue;
                // 物料行 / 主数据缺失行既不预留也不建计划。
                if (!match.isFullySatisfied()
                        && !canBecomeAProductionPlan(event.getFactoryId(), event.getSalesOrderId(), match)) {
                    continue;
                }
                if (recordMissingOrderUnit(sourceOrder, match)) continue;
                // ③a 在库有多少预留多少 (per-SO 台账)，否则下一张单会拿走本单没占住的那部分。
                BigDecimal reserved = inventoryMatchingService.reserveStock(
                        event.getFactoryId(), event.getSalesOrderId(), match.getSalesOrderItemId(),
                        match.getProductTypeId(), match.getRequiredQuantity(),
                        lockedBatches.getOrDefault(String.valueOf(match.getSalesOrderItemId()), List.of()));
                log.info("成品预留: product={}, 需求={}, 预留={}",
                        match.getProductTypeId(), match.getRequiredQuantity(), reserved);
                // ③b 差额按实际预留算：进循环前的 shortfall 看不到同单前面的行已占走的量。
                BigDecimal shortfall = match.getRequiredQuantity().subtract(reserved);
                // planned_quantity 落库两位小数：差额四舍五入后是 0.00 就不建。
                if (shortfall.setScale(2, java.math.RoundingMode.HALF_UP).signum() <= 0) {
                    continue;
                }
                boolean plannable = !match.isFullySatisfied()
                        || canBecomeAProductionPlan(event.getFactoryId(), event.getSalesOrderId(), match);
                if (plannable) {
                    // 创建生产计划草稿
                    // approvedBy 一路传到 setCreatedBy —— 事件自带审批人, 不要再写死用户 id。
                    // 系统自动审批时没有审批人, 用事件自带的触发人 (见 planCreatorOf)。
                    try {
                        createProductionPlanFromSO(
                                event.getFactoryId(), sourceOrder, match.getSalesOrderItemId(),
                                match.getProductTypeId(), match.getProductTypeName(), shortfall, match.getMatchingUnit(),
                                planCreatorOf(event), autoApprovalNoteOf(event));
                    } catch (BusinessException e) {
                        if (!"PRODUCT_UOM_UNCONFIGURED".equals(e.getErrorCode())) throw e;
                        recordOrderUnitIssue("createProductionPlanFromSO", sourceOrder, match, e,
                                "supply_chain.order_uom.plan_pending");
                    }
                }
            }
        } catch (Exception e) {
            // Approval already committed. Preserve the reason for the async failure ledger.
            if (e instanceof BusinessException problem && "FG_ALLOCATION_UNKNOWN".equals(problem.getErrorCode())) {
                throw problem;
            }
            log.error("财务审核通过联动失败(不影响审批状态): SO={}", event.getSalesOrderId(), e);
        }
    }

    private boolean recordMissingOrderUnit(SalesOrder order, LineItemMatch match) {
        if (match.getMatchingUnit() != null && !match.getMatchingUnit().isBlank()) return false;
        recordOrderUnitIssue("onSalesOrderFinanceApproved", order, match,
                productUnitIssue(ErrorMessages.text("supply_chain.order_uom.missing_source")),
                "supply_chain.order_uom.match_pending");
        return true;
    }

    private void recordOrderUnitIssue(String operation, SalesOrder order, LineItemMatch match,
                                      BusinessException issue, String messageKey) {
        String lineLabel = match.getProductTypeName();
        var items = order.getItems();
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i);
            if (String.valueOf(item.getId()).equals(match.getSalesOrderItemId())) {
                lineLabel = ErrorMessages.text("supply_chain.order_uom.line", "line", String.valueOf(i + 1),
                        "product", item.getProductName(), "unit", item.getUnit());
                break;
            }
        }
        recordUnitIssue(operation, order.getFactoryId(), order.getId() + ":" + match.getSalesOrderItemId(), issue);
        raiseUnitTask(order.getFactoryId(), null, match.getProductTypeName(),
                ErrorMessages.text(messageKey, "order", order.getOrderNumber(),
                        "line", lineLabel, "hint", issue.getActionHint()));
    }

    /**
     * 这一行缺货了，但它<b>能不能</b>变成一张生产计划？
     *
     * <h2>🔴 2026-08-19: 它原来不问这个问题</h2>
     *
     * <p>{@code sales_order_items.product_type_id} <b>没有外键</b>，
     * {@code production_plans.product_type_id} <b>有</b>
     * （{@code fkde8i961fabdlo5u4g6xiaqmyy → product_types(id)}）。
     * 原来的 {@code else} 分支把订单行的 id 原样透传去建计划，于是
     * 「订单行上任何一个不在 {@code product_types} 里的 id」都会在建计划时撞外键。
     *
     * <p>prod 实证（error 流全量，口径「提及约束名的行」/「带 Key 明细的 DETAIL 行」）：
     * <b>40 / 38</b> 次，全部落在 2026-08-13 一天，撞的 id 有 <b>5</b> 个 ——
     * 4 个是物料（{@code RMT_*}：牛外脊 / 李锦记生抽 / 鸡油 / 温氏黄油鸡），
     * 1 个（{@code b4f16b12-…}）两张表都查不到。
     *
     * <h2>后果不止是「这一行没建成计划」</h2>
     *
     * <p>建计划的异常会一路抛回 {@link #onSalesOrderFinanceApproved} 的
     * {@code catch}，而那个 catch 在 {@code for} 循环<b>外面</b> ——
     * 于是这一单里排在物料行<b>后面</b>的成品行，连库存预留都不会执行。
     * prod 上 {@code SO-20260813-0001}(LIUSHANMEN) 就是「温氏黄油鸡(物料) + 吸塑盒(物料)」，
     * {@code SO-20260813-0003} 是「牛外脊(物料) + 食用盐(物料)」—— 混单一旦出现就会连坐。
     *
     * <h2>⚠️ 登记：跳过之后，这两件事<b>没人做</b>（等 owner 定，本次不替他拍板）</h2>
     *
     * <ol>
     *   <li><b>物料行不预留库存。</b> 成品行财审通过即按 FEFO 在成品批次上占位；
     *       物料行的货在 {@code material_batches}，这里不去占它。
     *       ⇒ 财审通过到发货之间，同一批物料可能被别的单先领走。
     *       <b>不是本次引入的回归</b> —— 在此之前这一行是直接抛异常，同样没有预留，
     *       而且还连累了同单的后续行。</li>
     *   <li><b>物料缺口不生成采购建议。</b> {@code ProcurementSuggestionService.generateSuggestions}
     *       的签名要求一个 {@code productionPlanId}（它把计划 id 写进采购单备注做追溯），
     *       而「直接卖给客户的原料」根本没有计划。要接这条路得先决定
     *       「为销售订单的物料缺口建采购单」的单据语义（归属谁、走不走财审、备注写什么）。</li>
     * </ol>
     *
     * <p>⛔ 所以这里<b>只</b>做「不要撞外键、不要连累同单其它行」，不静默地假装做了别的事。
     * 两条缺口写成 WARN 打出来，而不是只留在这段注释里 —— 注释不会进日志，缺口要看得见。
     *
     * @return {@code true} 表示这一行是成品、可以进 {@code production_plans}
     */
    private boolean canBecomeAProductionPlan(String factoryId, String salesOrderId, LineItemMatch match) {
        SellableLineDomainResolver.SellableDomain domain =
                sellableLineDomainResolver.resolve(factoryId, match.getProductTypeId());

        switch (domain) {
            case FINISHED_GOOD:
                return true;
            case MATERIAL:
                log.warn("销售订单行卖的是物料, 不建生产计划(生产计划造的是成品): "
                                + "SO={}, id={}, 名称={}, 缺口={} —— "
                                + "⚠️ 该行既未预留 material_batches 库存, 也未生成采购建议, "
                                + "两者都需要先定单据语义, 见 canBecomeAProductionPlan 文档",
                        salesOrderId, match.getProductTypeId(), match.getProductTypeName(),
                        match.getShortfallQuantity());
                return false;
            case UNKNOWN:
            default:
                log.error("销售订单行的 id 在 product_types / raw_material_types 里都查不到, 跳过建计划: "
                                + "SO={}, id={}, 名称={} —— 主数据缺失(被删或从未建过), "
                                + "这一行事后无法从行本身还原, 需人工核查",
                        salesOrderId, match.getProductTypeId(), match.getProductTypeName());
                return false;
        }
    }

    /**
     * 节点⑤d: 原辅料入库 → 检查待匹配PP的原料是否到齐
     *
     * <p>收到 {@link MaterialReceivedEvent} 后，遍历所有 PENDING 且未完全匹配的PP，
     * 重新做BOM物料可用性校验；如果全部到位则将 {@code isFullyMatched} 置为 true，
     * 通知调度员可以开始排产。
     */
    /**
     * doomed-tx 修复 (2026-06-12, 第4次复发): 改 AFTER_COMMIT + REQUIRES_NEW.
     *
     * <p>旧 {@code @EventListener @Transactional} 在 confirmReceive 的同一事务内同步执行,
     * 内层 {@code recheckAvailability} (@Transactional readOnly) 抛 BOM 单位换算 BusinessException
     * 时, Spring tx 拦截器 mark 共享事务 rollback-only —— 即使本方法 catch 吞掉异常, confirmReceive
     * commit 时仍抛 UnexpectedRollbackException 500, 收货整体回滚 (实测吸塑盒2014-3.5 BOM单位 g vs
     * 库存 件 触发). 供应链联动是收货的"下游通知"副作用, 绝不应回滚物理收货.
     *
     * <p>AFTER_COMMIT: 等 confirmReceive 真正提交后才跑, 看到已落库的批次. REQUIRES_NEW: 本联动
     * 在独立事务执行, 它的任何失败 (BOM/乐观锁) 只回滚自身, 与收货物理隔离. 与 PurchaseOrderVoucherListener
     * 既有 AFTER_COMMIT 模式一致.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onMaterialReceived(MaterialReceivedEvent event) {
        // Bug #296 design fix: chains are additive, not replacements. See onSalesOrderConfirmed.
        log.info("═══ 供应链联动: 物料入库 ═══ factoryId={}, material={}, qty={}",
                event.getFactoryId(), event.getMaterialTypeId(), event.getReceivedQuantity());

        // 查找所有未完全匹配的 PENDING 生产计划
        List<ProductionPlan> waitingPlans = productionPlanRepository
                .findByFactoryIdAndStatus(event.getFactoryId(), ProductionPlanStatus.PENDING);

        for (ProductionPlan plan : waitingPlans) {
            if (Boolean.TRUE.equals(plan.getIsFullyMatched())) continue;
            // 注: recheckAvailability 现在对单位不可换算的 BOM 返回 false (软探针, 不抛),
            // 故单个坏 BOM 的计划不会再 doom 本独立事务; 仍保留 per-plan catch 作纵深防御.
            try {
                boolean allReady = bomExpansionService.recheckAvailability(plan);
                if (allReady) {
                    plan.setIsFullyMatched(true);
                    productionPlanRepository.save(plan);
                    log.info("原料到齐: PP={}, 可以开始生产", plan.getPlanNumber());
                }
            } catch (Exception e) {
                log.error("物料入库联动单计划失败(跳过, 不影响收货): PP={}, material={}",
                        plan.getId(), event.getMaterialTypeId(), e);
            }
        }
    }

    // ═══════════ 反向链：报工 → 成品 → SO → 出库 ═══════════

    /**
     * 节点⑦: 生产批次完成 → 自动创建成品批次 + 更新PP进度 + 通知SO
     *
     * <p>收到 {@link BatchCompletedEvent} 后：
     * <ol>
     *   <li>良品数量 &gt; 0 → 创建 {@link FinishedGoodsBatch} 入库</li>
     *   <li>关联PP存在 → 累加 actualQuantity，检查PP下所有PB是否完成</li>
     *   <li>PP来自SO → 发布 {@link FinishedGoodsCreatedEvent} 通知出库模块</li>
     * </ol>
     */
    // doomed-tx 修复 (2026-06-12, 同 onMaterialReceived): 改 AFTER_COMMIT + REQUIRES_NEW.
    // 旧 @EventListener @Transactional 同步加入报工(批次完成)事务. autoConsume 虽已 REQUIRES_NEW 隔离(#396),
    // 但 createFinishedGoodsFromBatch / updateProductionPlanProgress / createQualityInspectionFromBatch 仍在
    // 父事务内 —— 任一经嵌套 @Transactional 抛异常即 mark 报工事务 rollback-only, catch 吞掉但已 doom →
    // 报工 commit 抛 UnexpectedRollbackException. FG入库/计划更新/质检建单是完工的下游副作用, 绝不应回滚物理报工.
    // AFTER_COMMIT: 报工真提交后才跑(看到已落库批次); REQUIRES_NEW: 独立事务, 任何失败只回滚自身.
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onBatchCompleted(BatchCompletedEvent event) {
        ProductionBatch batch = event.getBatch();
        // Bug #296 design fix: chains are additive, not replacements. See onSalesOrderConfirmed.
        log.info("═══ 供应链联动: 批次完成 ═══ factoryId={}, batchId={}, goodQty={}",
                batch.getFactoryId(), batch.getId(), batch.getGoodQuantity());

        try {
            // 纪律排查 A7: 本厂要求完工先结单时, 原料扣减与成品入库都归结单 (结单按实际领用明细过账、仓库确认实收建成品)。
            // 批次完工这里再按 BOM 理论量扣一次 = 同一批料扣两次 (A7 默认开之后所有工厂都会走到), 所以整段跳过。
            boolean settlementMode = requiresProductionSettlement(batch.getFactoryId());

            // ⑦-AUTO: BOM自动扣料
            if (settlementMode) {
                log.info("本厂要求先结单, 批次完工不自动扣料 (由结单按实际领用扣减): factoryId={}, batchId={}",
                        batch.getFactoryId(), batch.getId());
            } else {
                try {
                    consumeBatchMaterials(batch);
                    log.info("自动扣料成功: batchId={}", batch.getId());
                } catch (Exception e) {
                    log.error("自动扣料失败(已整段回滚, 挂待办; 不影响后续流程): batchId={}", batch.getId(), e);
                    // 排查 2026-11-10 A9: 扣料事务整段回滚 (一克没扣), 挂待办让人按实际领用补录, ⛔ 不只写日志
                    try {
                        String description = e instanceof BusinessException unitIssue
                                && ("PRODUCT_UOM_UNCONFIGURED".equals(unitIssue.getErrorCode())
                                    || "MATERIAL_UOM_UNCONFIGURED".equals(unitIssue.getErrorCode()))
                                ? unitIssue.getMessage() + " " + unitIssue.getActionHint()
                                : "批次 " + batch.getBatchNumber()
                                    + " 完工自动扣料失败, 已整单撤销 (库存未扣、成本未计): " + e.getMessage()
                                    + "。请检查批次后按实际领用补录消耗";
                        batchConsumptionService.raiseAutoConsumeAlert(batch, "CRITICAL", description);
                    } catch (Exception alertFailure) {
                        // 待办挂不上也不能挡住后面的成品入库 / 计划进度 (独立审查 M5); 响亮地记一行
                        log.error("自动扣料失败的待办没挂上, 需人工核对: batchId={}", batch.getId(), alertFailure);
                    }
                }
            }

            // ⑦a 独立提交成品入库，仓储写入失败也能继续推进计划。
            boolean finishedGoodsStepSucceeded = true;
            BigDecimal output = outputQuantity(batch);
            if (!settlementMode && output != null && output.signum() > 0) {
                finishedGoodsStepSucceeded = receiveFinishedGoods(batch);
            }
            // ⑦b 累加产量，独立判断这一计划是否完工。
            if (batch.getProductionPlanId() != null) {
                updateProductionPlanProgress(batch, settlementMode, finishedGoodsStepSucceeded);
            }

            // ⑦c Fix-6: 自动创建质检任务（PENDING状态）
            createQualityInspectionFromBatch(batch);
        } catch (Exception e) {
            log.error("批次完成联动失败(不影响报工): batchId={}", batch.getId(), e);
        }
    }

    private void consumeBatchMaterials(ProductionBatch batch) {
        BigDecimal actual = batch.getActualQuantity();
        if (actual == null || actual.signum() <= 0) {
            batchConsumptionService.autoConsumeForBatch(batch);
            return;
        }
        ProductType product = findBatchProduct(batch);
        BigDecimal actualInProductUnit = convertQuantity(
                actual, batch.getUnit(), product.getUnit(), product.getGramsPerUnit());
        batchConsumptionService.autoConsumeForBatch(batch, actualInProductUnit);
    }

    private void recordUnitIssue(String operation, String factoryId, String rowKey, BusinessException issue) {
        log.warn("供应链单位配置问题: operation={}, row={}, reason={}", operation, rowKey, issue.getMessage());
        if (asyncTaskFailureLedger != null) {
            try {
                asyncTaskFailureLedger.record(SupplyChainOrchestrator.class.getName() + "." + operation,
                        factoryId, rowKey, issue, issue.getActionHint());
            } catch (RuntimeException ledgerFailure) {
                log.error("供应链单位问题台账事务失败: operation={}, row={}", operation, rowKey, ledgerFailure);
            }
        }
    }

    private void raiseUnitTask(String factoryId, Long batchId, String productName, String description) {
        try {
            batchConsumptionService.raiseUnitConfigurationAlert(factoryId, batchId, productName, description);
        } catch (RuntimeException alertFailure) {
            log.error("供应链单位待办创建失败: factoryId={}, description={}", factoryId, description, alertFailure);
        }
    }

    private BusinessException productUnitIssue(String hint) {
        return new BusinessException(409, ErrorMessages.text("supply_chain.product_uom.reason"))
                .withCode("PRODUCT_UOM_UNCONFIGURED")
                .withHint(hint);
    }

    /**
     * 节点⑩: 收到回款 → 检查是否有等待发货的SO
     *
     * <p>Phase C 占位：回款门控出库逻辑将在此处实现。
     */
    @EventListener
    @Transactional
    public void onPaymentReceived(PaymentReceivedEvent event) {
        // Bug #296 design fix: chains are additive, not replacements. See onSalesOrderConfirmed.
        log.info("═══ 供应链联动: 回款 ═══ factoryId={}, counterparty={}, amount={}",
                event.getFactoryId(), event.getCounterpartyId(), event.getAmount());
        // TODO: Phase C — 回款门控出库
        // salesService.checkPaymentGateForPendingDeliveries(event.getFactoryId(), event.getCounterpartyId());
    }

    // ═══════════ 内部方法 ═══════════

    /**
     * 根据SO缺口创建 PENDING 状态的生产计划草稿，并触发 BOM 展开与采购建议生成。
     *
     * @param factoryId         工厂ID
     * @param salesOrderId      销售订单ID
     * @param productTypeId     产品类型ID
     * @param productTypeName   产品类型名称（用于冗余记录）
     * @param shortfallQuantity 库存缺口数量
     * @param createdBy         建计划归给谁 —— 用财审事件自带的 {@code approvedBy}
     */
    /**
     * 自动生成的生产计划记谁为建单人。
     *
     * <p>人工审批: 审批人 ({@code approvedBy})。系统自动审批 (D-SO-AUTOPLAN-NOAPPROVER, 2026-11-10):
     * OA 审批流命中自动通过条件时没有人点「通过」, {@code approvedBy} 为 null —— 原来直接把 null 传下去,
     * 建计划抛「缺少审批人」, 订单通过了计划却没生成 (prod F006 SO-20261110-0005/0014/0015, error.log 10 条)。
     * 此时用事件自带的 {@code triggeredBy} (提交审批、触发这次自动通过的人), 它是真实发生的那次操作的主体,
     * 不是挑出来的某个真人 id。两者都没有才是真的「不知道是谁」, 返回 null 交给下面显式失败。
     */
    static Long planCreatorOf(SalesOrderFinanceApprovedEvent event) {
        if (event.getApprovedBy() != null) {
            return event.getApprovedBy();
        }
        return event.isSystemAutoApproved() ? event.getTriggeredBy() : null;
    }

    /** 系统自动审批时写进计划备注的一句话 (可追溯「系统自动审批」); 人工审批返回 null。 */
    static String autoApprovalNoteOf(SalesOrderFinanceApprovedEvent event) {
        if (!event.isSystemAutoApproved()) {
            return null;
        }
        String reason = event.getAutoApprovalReason() != null && !event.getAutoApprovalReason().isBlank()
                ? event.getAutoApprovalReason() : "系统自动审批通过";
        return "订单为系统自动审批通过（" + reason + "），无人工审批人；计划创建人记为提交审批的用户 "
                + event.getTriggeredBy();
    }

    private void createProductionPlanFromSO(String factoryId, SalesOrder sourceOrder, String sourceOrderItemId,
                                            String productTypeId, String productTypeName,
                                            BigDecimal shortfallQuantity, String shortfallUnit,
                                            Long createdBy, String autoApprovalNote) {
        String salesOrderId = sourceOrder.getId();
        // 创建PP草稿（PENDING状态，需调度员确认后排产）
        ProductionPlan plan = new ProductionPlan();
        plan.setId(UUID.randomUUID().toString());
        plan.setFactoryId(factoryId);
        plan.setPlanNumber(generatePlanNumber(factoryId));
        plan.setProductTypeId(productTypeId);
        ProductType product = productTypeRepository.findByIdAndFactoryId(productTypeId, factoryId)
                .orElseThrow(() -> productUnitIssue(ErrorMessages.text("supply_chain.product_uom.missing_product")));
        String planUnit = product.getUnit();
        BigDecimal plannedQuantity = convertQuantity(shortfallQuantity, shortfallUnit, planUnit, product.getGramsPerUnit());
        if (plannedQuantity.setScale(2, RoundingMode.HALF_UP).signum() <= 0) {
            return;
        }
        plan.setPlannedQuantity(plannedQuantity);
        plan.setPlannedUnit(planUnit);
        plan.setSourceType(PlanSourceType.CUSTOMER_ORDER);
        plan.setSourceOrderId(salesOrderId);
        plan.setSourceOrderItemId(sourceOrderItemId);
        // Remaining-to-plan is measured in order units. Matching expands packaging before reserving.
        for (var line : sourceOrder.getItems()) {
            if (!String.valueOf(line.getId()).equals(sourceOrderItemId)) continue;
            if (salesOrderPlanQuantityNormalizer == null) {
                throw new IllegalStateException("SalesOrderPlanQuantityNormalizer is not wired");
            }
            boolean packaged = salesOrderPlanQuantityNormalizer.isSoldInPackagingUnit(factoryId, line);
            plan.setSourceDisplayQuantity(packaged
                    ? shortfallQuantity.divide(line.getPackagingFactor(), 6, RoundingMode.HALF_UP)
                    : shortfallQuantity);
            plan.setSourceDisplayUnit(line.getUnit());
            break;
        }
        plan.setCustomerId(sourceOrder.getCustomerId());
        plan.setProcessingMode(sourceOrder.getProcessingMode());
        plan.setMaterialSupplyMode(sourceOrder.getMaterialSupplyMode());
        if (sourceOrder.getProcessingMode() == null && sourceOrder.getMaterialSupplyMode() == null) {
            plan.setOutputOwnership(null);
        } else if (sourceOrder.getProcessingMode() == null || sourceOrder.getMaterialSupplyMode() == null) {
            throw new IllegalStateException("自动创建生产计划的销售合同不完整: SO=" + salesOrderId);
        } else {
            plan.setOutputOwnership(sourceOrder.getProcessingMode() == SalesProcessingMode.TOLL_PROCESSING
                    ? InventoryOwnership.CUSTOMER_OWNED
                    : InventoryOwnership.COMPANY_OWNED);
        }
        log.info("[AUTO_PLAN_SALES_CONTRACT] SO={} customer={} processing={} materialSupply={} outputOwnership={}",
                salesOrderId, plan.getCustomerId(), plan.getProcessingMode(), plan.getMaterialSupplyMode(),
                plan.getOutputOwnership());
        plan.setStatus(ProductionPlanStatus.PENDING);
        // D-S411-03 (2026-11-10): 订单交期 → 计划的预计完成日 (排程候选列表与「交期早的先排」都按这个字段)。
        //    原来这里一个日期都不设, 自动计划不出现在「按日产能自动排程」的候选里, 生产经理得先进计划编辑手填。
        //    只用订单上真实的交期; 订单没填交期就保持为空 (候选列表把「未定日期」的待处理计划单独列出),
        //    ⛔ 不凭空编开始日期 / 完成日期。
        plan.setExpectedCompletionDate(sourceOrder.getRequiredDeliveryDate());
        plan.setIsFullyMatched(false);
        // ProductionPlan 无 productName 字段；productTypeName 冗余记录在 sourceCustomerName 旁
        // 如业务需要，可将 productTypeName 写入 notes 字段
        plan.setNotes("自动创建：来自销售订单 " + salesOrderId + "，产品 " + productTypeName
                + (autoApprovalNote != null ? "；" + autoApprovalNote : ""));
        // 🔴 2026-08-19: 这里原来写死 `plan.setCreatedBy(1L)`, 注释是
        //    「使用 factory_admin1 的 user ID (1L)，避免外键违约」。
        //
        //    那个用户在 2026-08-07 12:20:45 被 V20261029_68__purge_nonkept_factory_tenants
        //    连同 F001 租户一起物理删掉了 (备份 schema 里还躺着: tenant_purge_68.users
        //    id=1 | factory_admin1 | F001)。3 小时 57 分之后, 16:17:28 出现第一次
        //    `Key (created_by)=(1) is not present in table "users"` —— 此后一直在发生
        //    (8-07/8-10/8-12/8-17/8-18/8-19, 全在 SimpleAsyncTaskExecutor 线程上)。
        //
        //    ⚠️ 后果是**静默**的: finance-approve 返回 200「销售订单财务审核通过」,
        //    订单状态照常推进, 而生产计划根本没建出来。prod 实证: 8-07 至今
        //    `production_plans` 里 `PP-AUTO-%` 一行都没有 (purge 前的备份里有 3 张,
        //    全部 created_by=1)。8-19 那天有人在自动链路失败 15 秒 / 5 分钟后手工补建了
        //    两张计划 —— 是人肉发现的。
        //
        //    ⛔ 不要换一个新的写死 id。这次的教训正是**写死的 user id 有保质期**:
        //    租户清理、账号停用、库重建都会让它失效, 而失效方式是异步线程里的静默失败。
        //    审批人就在事件里 (SalesOrderFinanceApprovedEvent.approvedBy), 用它。
        //
        //    ✅ 2026-08-19 更新(原来这里登记着「另有 5 处 setCreatedBy(1L) 暂不改」):
        //    那批已经逐处判过了。全仓写死 actor id 的**真实代码点**是 8 个
        //    (⚠️ 文本 grep 会数出 9 个, 其中 3 个是注释和 javadoc —— 包括上面这几行),
        //    现在 5 改 3 留:
        //      改: ProcurementSuggestionService(SYSTEM_USER_ID=0L, 撞过 13 次) /
        //          ProductTypeServiceImpl:1163 / FactoryBlueprintServiceImpl 产品与规则两处 /
        //          本文件下方 fg.setCreatedBy(0L)
        //      留: RawMaterialTypeServiceImpl 两处 + SupplierServiceImpl 一处 ——
        //          三处均已核实**代码不可达**(不是「日志里没报错」), 理由逐条写在
        //          HardcodedActorIdContractTest.KNOWN_HARDCODED 上, 由那道棘轮闸冻结。
        //    ⇒ 「还有几处没改」这件事从此由闸回答, 不再由这段注释回答(注释会过期)。
        if (createdBy == null) {
            // 形态 A¹⁰: 兜底一个假 id 会把「不知道是谁」写成「就是那个人」, 而且下次
            // 那个人被删掉时又是一次静默失败。宁可在这里明说, 由上层 catch 记进日志。
            throw new IllegalStateException(
                    "自动创建生产计划缺少建单人 (审批人 approvedBy 与系统自动审批的触发人 triggeredBy 都为空): SO="
                            + salesOrderId
                            + " —— production_plans.created_by 是 NOT NULL 且有外键指向 users, "
                            + "⛔ 不要用写死的 user id 兜底 (上一个写死的 1L 已随 F001 租户被清理而失效)");
        }
        plan.setCreatedBy(createdBy);

        boolean authorityPinned = productionPlanService
                .pinNewPlanToCurrentAuthorityIfAvailable(factoryId, plan);
        if (!authorityPinned) {
            log.warn("自动生产计划暂未冻结 Workflow/BOM 权威: SO={}, product={}，"
                            + "保留 PENDING 计划用于缺料与采购建议，配置工艺后须先更新到当前配方再下发",
                    salesOrderId, productTypeId);
        }

        // 🔴 saveAndFlush 而不是 save —— 这一行是本次普查里**最贵的一条假读数**。
        //    JPA 批处理让 INSERT 一直拖到事务提交才 flush, 而提交由 @Transactional(REQUIRES_NEW)
        //    代理在本方法(连同它外层的 catch)**返回之后**才执行。于是外键违例既躲开了 catch,
        //    也躲开了下面这条 log —— 日志照常打「自动创建生产计划: PP=PP-AUTO-…」。
        //    prod 实证(2026-08-17): 这句话打了 28 次, `production_plans` 里 `PP-AUTO-%` **0 行**;
        //    紧接着还打「BOM展开/采购建议生成失败(不影响PP创建)」—— 而 PP 压根没创建。
        //    用户是自己发现计划没出来, 在 15:58 / 16:01 / 19:15 手工点了三次「以销定产」。
        //    flush 之后再打日志, 这条 log 才是「它真的落库了」而不是「我提交了一个意图」。
        ProductionPlan saved = productionPlanRepository.saveAndFlush(plan);
        log.info("自动创建生产计划: PP={}, product={}, qty={}, sourceOrder={}, expectedCompletionDate={}",
                saved.getPlanNumber(), productTypeId, plannedQuantity, salesOrderId,
                saved.getExpectedCompletionDate() != null ? saved.getExpectedCompletionDate() : "未定日期(订单无交期)");

        // Sprint 3 Track-F (C-LINKARRAY-1): unified BusinessLink for auto-cascade path.
        // This path bypasses ProductionPlanService.createProductionPlan, so the link()
        // call in that service does NOT fire here — must replicate.
        if (linkArrayService != null && salesOrderId != null && !salesOrderId.isBlank()) {
            try {
                linkArrayService.link(factoryId,
                        "PRODUCTION_PLAN", saved.getId(),
                        "sale",
                        "SALES_ORDER", salesOrderId,
                        "财务审批自动触发",
                        "1");
            } catch (Exception e) {
                log.warn("BusinessLink double-write failed for auto-created PP {}: {}",
                        saved.getId(), e.getMessage());
            }
        }

        // ④ BOM展开 + ⑤ 原辅料检查
        // doomed-tx 修复 (2026-08-01 incident, 见 expandBomAndCheckMaterialIsolated 文档):
        // expandBOM/checkMaterialAvailability 在独立 REQUIRES_NEW 子事务里跑, 产品无已激活
        // BOM 抛异常时只回滚子事务, 不会把本方法所在的联动事务标记 rollback-only —— 上面
        // 已 save 的 PP(saved) + BusinessLink 才能安全提交(2026-08-01 前: 日志打印"自动创建
        // 生产计划"但库里查无此行, 就是子事务隔离缺失导致联动事务被牵连回滚)。
        try {
            MaterialCheckResult materialResult = expandBomAndCheckMaterialIsolated(
                    factoryId, productTypeId, plannedQuantity);

            for (int i = 0; i < materialResult.getUnconfiguredMaterials().size(); i++) {
                var issue = materialResult.getUnconfiguredMaterials().get(i);
                recordUnitIssue("expandBomAndCheckMaterialIsolated", factoryId, saved.getId() + ":" + i,
                        new BusinessException(409, issue.reason())
                                .withCode("MATERIAL_UOM_UNCONFIGURED")
                                .withHint(ErrorMessages.text("supply_chain.material_uom.hint")));
            }
            if (materialResult.isAllSatisfied()) {
                saved.setIsFullyMatched(true);
                productionPlanRepository.save(saved);
                log.info("原辅料充足: PP={}", saved.getPlanNumber());
            } else if (!materialResult.getShortfalls().isEmpty()) {
                // ⑤b 生成采购建议
                // createdBy 与上面建计划用的是同一个人(事件自带的 approvedBy) ——
                // purchase_orders.created_by 也是 NOT NULL + 外键指向 users,
                // 它原来写死 0L(SYSTEM_USER_ID), 而 users 表里没有 id=0, 撞了 13 次。
                generateSuggestionsAfterCommit(factoryId, salesOrderId, saved.getId(), saved.getPlanNumber(),
                        materialResult.getShortfalls(), createdBy);
            }
        } catch (Exception e) {
            log.error("BOM展开/采购建议生成失败(不影响PP创建): PP={}", saved.getPlanNumber(), e);
        }
    }

    private void generateSuggestionsAfterCommit(String factoryId, String orderId, String planId, String planNumber,
                                                 List<MaterialShortfall> shortfalls, Long createdBy) {
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            generateSuggestionsIsolated(factoryId, orderId, planId, planNumber, shortfalls, createdBy);
                        } catch (Exception e) {
                            log.error("采购建议生成失败（已提交生产计划）: PP={}", planNumber, e);
                            // The plan is committed, so the async boundary cannot see this failure.
                            if (asyncTaskFailureLedger != null) {
                                asyncTaskFailureLedger.record(
                                        SupplyChainOrchestrator.class.getName() + ".generateSuggestionsAfterCommit",
                                        factoryId, planId, e,
                                        "生产计划 " + planNumber + " 已建但采购建议没有生成，请按该计划的缺料清单补建采购单");
                            }
                        }
                    }
                });
    }

    /**
     * doomed-tx 隔离 · 采购建议 (2026-08-24 incident)。
     *
     * <h2>为什么 2026-08-01 那次隔离没兜住这一次</h2>
     *
     * <p>{@link #expandBomAndCheckMaterialIsolated} 的文档写着「<b>刻意保持隔离范围小</b>,
     * 只包住纯读+计算的 expandBOM/checkMaterialAvailability, 后续对 {@code saved} 的写入
     * (isFullyMatched / generateSuggestions 关联 planId) 仍留在调用方的联动事务里」。
     * 对 {@code isFullyMatched} 这个理由成立(它写的就是联动事务里那行未提交的 PP);
     * 但对 {@code generateSuggestions} <b>不成立</b> —— 它只把 planId 拼进 remark 文本,
     * {@code purchase_orders} 里既<b>没有</b> plan 列也<b>没有</b>指向 production_plans 的外键
     * (prod 实测: 该表只有 fk_po_created_by / fk_po_factory / fk_po_supplier 三条外键)。
     *
     * <h2>2026-08-24 prod 实测的因果链</h2>
     *
     * <pre>
     * 13:38:31.397  自动创建生产计划: PP=PP-AUTO-20260824-0001      &lt;- PP 建成了
     * 13:38:31.446  insert into purchase_orders 撞 fk_po_supplier   &lt;- 占位 supplier_id="PENDING"
     * 13:38:31.452  日志: "BOM展开/采购建议生成失败(不影响PP创建)"   &lt;- 这句话是假的
     * 13:38:31.470  UnexpectedRollbackException                     &lt;- 整个联动事务回滚, PP 一起没了
     * </pre>
     *
     * <p>⚠️ 关键点: {@code catch} <b>吞得掉异常, 抹不掉 rollback-only 标记</b>。
     * 子事务在自己的 AOP 边界上把共享事务标记成 rollback-only 之后, 调用方即使正常返回,
     * 提交时仍会抛 {@code UnexpectedRollbackException}。⇒ 「catch 住了」≠「不影响」。
     *
     * <p>后果不只是丢一张 PP: 六膳门(真实客户)8-24 两张单
     * (SO-20260824-0001 ¥33,500 / SO-20260824-0002 ¥58,760)财审通过后既没生产计划也没库存预留,
     * 而接口<b>返回 200</b> —— 用户侧完全无感, 之后就再没用过 ERP 侧功能。
     *
     * <p>⇒ 把 generateSuggestions 也放进独立物理事务: 它失败时只回滚自己,
     * 上面已 save 的 PP + BusinessLink 能正常提交, 那句「不影响PP创建」才成立。
     */
    private void generateSuggestionsIsolated(String factoryId, String orderId,
                                             String productionPlanId, String planNumber,
                                             List<MaterialShortfall> shortfalls, Long createdBy) {
        org.springframework.transaction.support.TransactionTemplate isolated =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        isolated.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        isolated.setName("SupplyChainOrchestrator.generateSuggestionsIsolated");
        isolated.executeWithoutResult(status -> {
            // Serialize the PO-AUTO number allocator for this factory, then
            // recheck the committed sales order and plan in cancellation order.
            if (finishedGoodsReservationLock != null) {
                finishedGoodsReservationLock.beforeBackgroundMultiBatchWrite(factoryId);
            }
            var order = salesOrderRepository.findByIdAndFactoryIdForUpdate(orderId, factoryId).orElse(null);
            if (order == null || TERMINAL_ORDER_STATUSES.contains(order.getStatus())) {
                return;
            }
            var plan = productionPlanRepository.findByIdForUpdate(productionPlanId)
                    .filter(p -> factoryId.equals(p.getFactoryId()) && orderId.equals(p.getSourceOrderId()))
                    .orElse(null);
            if (plan == null || plan.getStatus() == ProductionPlanStatus.CANCELLED) {
                return;
            }
            procurementSuggestionService.generateSuggestions(factoryId, productionPlanId, shortfalls, createdBy);
            log.info("原辅料不足，已生成采购建议: PP={}, 缺口种类={}", planNumber, shortfalls.size());
        });
    }

    /**
     * doomed-tx 隔离 (2026-08-01 incident): 在独立 {@code REQUIRES_NEW} 子事务里跑
     * {@code bomExpansionService.expandBOM} + {@code checkMaterialAvailability}。
     *
     * <p><b>根因</b>(2026-08-01 prod 全链路日志追出, 非猜测): {@code BomExpansionService
     * .expandBOM} 自身 {@code @Transactional(readOnly=true)}, propagation 默认 REQUIRED —— 旧代码
     * 直接调用时会 JOIN 本 orchestrator 所在的 {@code onSalesOrderFinanceApproved}
     * {@code @Transactional(REQUIRES_NEW)} 联动事务。产品无已激活 BOM 配方时 expandBOM 抛
     * {@code BusinessException}("产品尚无已激活的新版 BOM 配方"), Spring tx 拦截器在 expandBOM
     * 自己的 AOP 边界上就把"共享事务"标记 rollback-only —— 即使调用方 {@code
     * createProductionPlanFromSO} 的 try/catch 把异常吞掉、正常返回, 联动事务 commit 时仍会
     * 抛 {@code UnexpectedRollbackException}, 把本次联动事务里已经 {@code save} 的
     * ProductionPlan + BusinessLink 一并回滚 —— prod 日志显示"自动创建生产计划: PP=..."却查无
     * 此行, 正是这个机制(与 {@link #onMaterialReceived}/{@link #onBatchCompleted} 2026-06-12
     * "doomed-tx 第4次复发" 同一套 Spring AOP 语义, 这次触发点在 REQUIRES_NEW 内部嵌套调用,
     * 而不是 REQUIRES_NEW 外层的发布方事务)。
     *
     * <p>不能用同类里加 {@code @Transactional(REQUIRES_NEW)} 的私有方法 —— self-invocation
     * 绕过 Spring AOP 代理, 注解不生效。改用 {@link TransactionTemplate} 编程式在本方法体内
     * 显式开一个独立物理事务: 它抛异常时只标记/回滚自己, 调用方(本类的联动事务)不受牵连。
     *
     * <p><b>刻意保持隔离范围小</b>: 只包住"纯读+计算"的 expandBOM/checkMaterialAvailability。
     * 后续对 {@code saved}(本次联动事务里刚 save、尚未提交的 PP 实体)的写入
     * (isFullyMatched / generateSuggestions 关联 planId) 仍留在调用方的联动事务里 ——
     * 若也塞进这个独立子事务, 子事务是另一条物理连接, 在 READ COMMITTED 隔离级别下看不到
     * 联动事务里还未提交的 PP 行, 对 {@code saved} 的写入/FK 关联会静默落空或违反外键约束。
     */
    private MaterialCheckResult expandBomAndCheckMaterialIsolated(
            String factoryId, String productTypeId, BigDecimal shortfallQuantity) {
        org.springframework.transaction.support.TransactionTemplate isolated =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        isolated.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        isolated.setName("SupplyChainOrchestrator.expandBomAndCheckMaterialIsolated");
        return isolated.execute(status -> {
            List<MaterialRequirement> requirements = bomExpansionService.expandBOM(
                    factoryId, productTypeId, shortfallQuantity);
            return bomExpansionService.reportPickableAvailability(factoryId, requirements);
        });
    }

    /**
     * 根据完成的生产批次创建成品批次入库记录。
     *
     * <p>优先按产品单位入库。缺换算配置时保留报工单位和数量。
     *
     * @param batch 已完成的生产批次
     * @return 成品入库步骤是否成功
     */
    private boolean receiveFinishedGoods(ProductionBatch batch) {
        org.springframework.transaction.support.TransactionTemplate isolated =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        isolated.setPropagationBehavior(Propagation.REQUIRES_NEW.value());
        isolated.setName("SupplyChainOrchestrator.receiveFinishedGoods");
        try {
            FinishedGoodsReceipt receipt = isolated.execute(status -> createFinishedGoodsFromBatch(batch));
            if (receipt != null) {
                FinishedGoodsBatch fg = receipt.batch();
                log.info("自动创建成品: batchNumber={}, qty={}", fg.getBatchNumber(), fg.getProducedQuantity());
                if (receipt.unitIssue() != null) {
                    recordUnitIssue("receiveFinishedGoods", batch.getFactoryId(),
                            String.valueOf(batch.getId()), receipt.unitIssue());
                    raiseUnitTask(batch.getFactoryId(), batch.getId(), batch.getProductName(),
                            ErrorMessages.text("supply_chain.product_uom.received_native",
                                    "batch", batch.getBatchNumber(), "quantity", fg.getProducedQuantity().toPlainString(),
                                    "unit", fg.getUnit(), "hint", receipt.unitIssue().getActionHint()));
                }
            }
            return true;
        } catch (RuntimeException failure) {
            if (failure instanceof BusinessException issue && "PRODUCT_UOM_UNCONFIGURED".equals(issue.getErrorCode())) {
                recordUnitIssue("receiveFinishedGoods", batch.getFactoryId(), String.valueOf(batch.getId()), issue);
                raiseUnitTask(batch.getFactoryId(), batch.getId(), batch.getProductName(),
                        ErrorMessages.text("supply_chain.product_uom.receipt_pending",
                                "batch", batch.getBatchNumber(), "hint", issue.getActionHint()));
            }
            log.error("成品自动入库失败: batchId={}", batch.getId(), failure);
            return false;
        }
    }

    private record FinishedGoodsReceipt(FinishedGoodsBatch batch, BusinessException unitIssue) {}

    private FinishedGoodsReceipt createFinishedGoodsFromBatch(ProductionBatch batch) {
        // 幂等性：同一 batch 不重复创建成品
        String fgBatchNumber = generateFGBatchNumber(batch);
        if (finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(batch.getFactoryId(), fgBatchNumber).isPresent()) {
            log.warn("成品批次已存在，跳过: batchNumber={}", fgBatchNumber);
            return null;
        }

        ProductType productType = findBatchProduct(batch);
        String fgUnit = productType.getUnit();
        BigDecimal nativeQty = outputQuantity(batch);
        if (nativeQty==null || nativeQty.signum()<=0) return null;
        BigDecimal producedQty;
        BusinessException unitIssue = null;
        try {
            producedQty = convertOutput(batch, fgUnit, productType.getGramsPerUnit());
        } catch (BusinessException issue) {
            if (!"PRODUCT_UOM_UNCONFIGURED".equals(issue.getErrorCode())
                    || batch.getUnit() == null || batch.getUnit().isBlank()) throw issue;
            fgUnit = batch.getUnit();
            producedQty = nativeQty;
            unitIssue = issue;
        }
        String conversionRemark = "kg".equals(batch.getUnit()) && "盒".equals(fgUnit)
                ? "[P4]原kg=" + nativeQty.toPlainString()
                    + ", gramsPerUnit=" + productType.getGramsPerUnit().toPlainString()
                    + ", 换算=" + producedQty.toPlainString() + "盒"
                : null;

        FinishedGoodsBatch fg = new FinishedGoodsBatch();
        fg.setFactoryId(batch.getFactoryId());
        fg.setProductTypeId(batch.getProductTypeId());
        fg.setProductName(batch.getProductName());
        fg.setProducedQuantity(producedQty);
        // Unplanned outputs can change stock units (e.g. kg to boxes). Preserve the total value.
        if (batch.getProductionPlanId()==null && batch.getUnitCost()!=null
                && batch.getUnitCost().signum()>0 && producedQty.signum()>0) {
            fg.setUnitCost(batch.getUnitCost().multiply(nativeQty)
                    .divide(producedQty,4,java.math.RoundingMode.HALF_UP));
        }
        fg.setBatchNumber(fgBatchNumber);
        fg.setProductionDate(LocalDate.now());
        fg.setExpireDate(LocalDate.now().plusDays(180));
        // 🔴 2026-08-25 prod 实测: 这里原来把一句**来源描述**写进了 storage_location。
        //    F006 的 18 条成品批次里 16 条因此躺着 "默认仓位" 这类文字, 与本厂
        //    WAREHOUSE_LAYOUT 里配置的位置编码匹配数为 0 ⇒ 仓储空间的位置筛选、
        //    位置卡片「N 批」、countAt() 在生产数据上恒为 0 —— 核心功能被这一行掏空。
        //    ⛔ 来源本来就记在 productionPlanId 等字段上, 不需要借位置字段再存一份(形态 D)。
        //    ⇒ 留 null: 「未分配位置」是**真的**, 而一个假位置会让下游全部读错。
        //       仓管在「仓储空间 → 现场盘点 → 调整位置」里填真实位置, 后端已校验它必须
        //       存在于本厂配置(见 WarehouseLayoutController#moveFinishedGoods)。
        // (不再写入 storage_location)
        // 🔴 2026-08-19: 原来是写死的 `fg.setCreatedBy(0L)`。users 表里没有 id=0
        //    (prod 实测 min(id)=1309), 所以那个 0 从来不指向任何人 —— 它只是「没人填」
        //    伪装成了一个用户 id。
        //    ⚠️ 与 production_plans / purchase_orders 那两处不同, 这里**不**抛异常:
        //    finished_goods_batches.created_by 在 prod 是**可空**且**没有**外键指向 users,
        //    所以 null 是合法值, 而且成品入库是报工完成的下游副作用, 为了归属不明就
        //    拒绝入库会把「货已经产出来了」这件事丢掉 —— 那比归属为空糟得多。
        //    归给这批货的生产批次负责人; 没有就如实留空, ⛔ 不再兜底一个假 id。
        fg.setCreatedBy(resolveBatchActor(batch));
        fg.setStatus("AVAILABLE");
        if (qcInspectionPolicy != null) {
            // 质检放行 (缺口 11/13): 需检产品 / 有未处理 CCP 偏离 ⇒ 待检。
            fg.setStatus(qcInspectionPolicy.finishedGoodsStatusForOutput(batch.getFactoryId(),
                    batch.getProductTypeId(), batch.getProductionPlanId(), fg.getStatus(),
                    fgBatchNumber, batch.getBatchNumber()));
        }
        fg.setUnit(fgUnit);
        FinishedGoodsPackagingSnapshot.freeze(fg, productPackagingSpecRepository);
        if (conversionRemark != null) {
            fg.setRemark(conversionRemark);
        }
        if (batch.getProductionPlanId() != null) {
            fg.setProductionPlanId(batch.getProductionPlanId());
        }
        // SP10 §RD-1: 试制批次 (is_trial=true) 产出进研发/中试库 (WH-RD), 不进可售车间仓 (WH-WKS).
        // 研发库成品不参与备货看板 / 销售出货，仅供研发查阅。
        // D1: 常规批次产出默认 WH-WKS (车间仓). per PR #310 spec — finished goods born on workshop floor;
        // 反向调拨 (BRANCH_TO_HQ) 后才到 WH-LOG.
        boolean isTrial = Boolean.TRUE.equals(batch.getIsTrial());
        if (isTrial) {
            fg.setWarehouseId(warehouseResolver.resolveRdId(batch.getFactoryId()));
            String trialRemark = "[RD-1] 试制批次 — 研发/中试库，不计入可售库存";
            fg.setRemark(fg.getRemark() != null ? fg.getRemark() + "; " + trialRemark : trialRemark);
            log.info("试制批次产出进研发库(WH-RD): batchId={}, qty={}", batch.getId(), producedQty);
        } else {
            fg.setWarehouseId(warehouseResolver.resolveWorkshopId(batch.getFactoryId()));
        }
        FinishedGoodsBatch saved = finishedGoodsBatchRepository.save(fg);
        // B291: 报工完工自动入库 = 生产首次实收。
        com.cretas.aims.service.inventory.FinishedGoodsInboundLedgerService.recordVia(finishedGoodsInboundLedger, saved, saved.getProducedQuantity(),
                com.cretas.aims.entity.inventory.FinishedGoodsInboundLedger.SourceType.PRODUCTION_RECEIPT, "PRODUCTION_BATCH", batch.getBatchNumber(), saved.getCreatedBy());
        if (lineageEdgeRecorder != null) {
            java.util.Map<String, Object> meta = new java.util.HashMap<>();
            meta.put("origin", "SUPPLY_CHAIN_ORCHESTRATOR");
            meta.put("finishedBatchNumber", saved.getBatchNumber());
            lineageEdgeRecorder.recordProductionToFinished(
                    saved.getFactoryId(), batch.getId(), saved.getId(),
                    saved.getProducedQuantity(), saved.getUnit(), saved.getCreatedBy(),
                    "finishedBatch:" + saved.getId(), meta);
        }
        return new FinishedGoodsReceipt(saved, unitIssue);
    }

    private BigDecimal convertOutput(ProductionBatch batch, String targetUnit, BigDecimal gramsPerUnit) {
        String sourceUnit = batch.getUnit();
        BigDecimal converted = convertQuantity(outputQuantity(batch), sourceUnit, targetUnit, gramsPerUnit);
        return "kg".equals(sourceUnit) && "盒".equals(targetUnit)
                ? converted.setScale(2, RoundingMode.HALF_UP) : converted;
    }

    private static BigDecimal outputQuantity(ProductionBatch batch) {
        return batch.getGoodQuantity()==null && batch.getProductionPlanId()==null
                ? batch.getActualQuantity() : batch.getGoodQuantity();
    }

    private ProductType findBatchProduct(ProductionBatch batch) {
        return productTypeRepository.findByIdAndFactoryId(batch.getProductTypeId(), batch.getFactoryId())
                .orElseThrow(() -> productUnitIssue(ErrorMessages.text("supply_chain.product_uom.missing_product")));
    }

    private BigDecimal convertQuantity(BigDecimal quantity, String sourceUnit, String targetUnit,
                                       BigDecimal gramsPerUnit) {
        if (sourceUnit == null || sourceUnit.isBlank() || targetUnit == null || targetUnit.isBlank()) {
            throw productUnitIssue(ErrorMessages.text(sourceUnit == null || sourceUnit.isBlank()
                    ? "supply_chain.product_uom.missing_source" : "supply_chain.product_uom.missing_target"));
        }
        BigDecimal converted = FgQuantityUnitConverter.convert(
                quantity, sourceUnit.trim(), targetUnit.trim(), gramsPerUnit);
        if (converted == null) {
            String source = sourceUnit.trim();
            String target = targetUnit.trim();
            String hintKey = "supply_chain.product_uom.missing_conversion";
            if (FgQuantityUnitConverter.convert(BigDecimal.ONE, source, target, BigDecimal.ONE) != null) {
                hintKey = "supply_chain.product_uom.missing_grams";
            } else if (isCartonUnit(source) || isCartonUnit(target)) {
                hintKey = "supply_chain.product_uom.missing_packaging";
            }
            throw productUnitIssue(ErrorMessages.text(hintKey, "source", source, "target", target));
        }
        return converted;
    }

    private static boolean isCartonUnit(String unit) {
        return "箱".equals(com.cretas.aims.service.unit.impl.UnitContractServiceImpl.crossLanguageCode(unit));
    }

    /**
     * 「这批货是谁做出来的」—— 本类里所有需要给生产产出标 actor 的地方<b>只认这一个答案</b>。
     *
     * <p>生产负责人优先，没有则退到批次建单人，两个都没有就<b>如实返回 null</b>。
     *
     * <p>⛔ 不许兜底成 0L 或任何写死的 id（形态 A¹⁰：兜底会把「不知道是谁」写成
     * 「就是那个人」，而且下次那个人被删掉时又是一次静默失败）。prod 实测
     * {@code users.min(id) = 1309}，{@code id <= 10} 一行都没有 —— 0 从来不指向任何人。
     *
     * <p>⚠️ 抽成一个方法是因为它<b>已经有两个调用点</b>
     * （{@code fg.setCreatedBy} 与 {@code ProductionCompletedEvent.completedBy}）。
     * 形态 D：同一个口径有两份，它一定会漂 —— 上一次这种复制粘贴让「毛利」对上了
     * 而「毛利率」还是两个数。
     *
     * @param batch 已完成的生产批次
     * @return 负责人 / 建单人 / {@code null}，三者之一
     */
    private static Long resolveBatchActor(ProductionBatch batch) {
        if (batch == null) {
            return null;
        }
        return batch.getSupervisorId() != null ? batch.getSupervisorId() : batch.getCreatedBy();
    }

    /**
     * 累加生产批次的良品产量到关联PP，并在PP下所有PB都完成后将PP状态更新为COMPLETED。
     * 如果PP来自客户订单，则发布 {@link FinishedGoodsCreatedEvent}。
     *
     * @param batch 已完成的生产批次
     */
    private void updateProductionPlanProgress(ProductionBatch batch, boolean settlementMode,
                                              boolean finishedGoodsStepSucceeded) {
        String planId = batch.getProductionPlanId();
        String factoryId = batch.getFactoryId();
        ProductionPlan plan = productionPlanRepository.lockStatusForUpdate(planId, factoryId)
                .flatMap(status -> productionPlanRepository.findByIdAndFactoryId(planId, factoryId))
                .orElse(null);
        if (plan == null) {
            log.warn("批次关联的PP不存在: planId={}, batchId={}", planId, batch.getId());
            return;
        }

        if (plan.getStatus() == ProductionPlanStatus.CANCELLED) {
            return;
        }
        accumulatePlanOutput(batch, plan);
        completePlanIfReady(batch, plan, settlementMode, finishedGoodsStepSucceeded);
    }

    private void accumulatePlanOutput(ProductionBatch batch, ProductionPlan plan) {
        if (batch.getGoodQuantity() == null || batch.getGoodQuantity().signum() == 0) return;
        BigDecimal totalActual = plan.getActualQuantity() != null ? plan.getActualQuantity() : BigDecimal.ZERO;
        try {
            String planUnit = plan.getPlannedUnit();
            BigDecimal gramsPerUnit = java.util.Objects.equals(
                    batch.getUnit() == null ? null : batch.getUnit().trim(),
                    planUnit == null ? null : planUnit.trim()) ? null
                    : productTypeRepository.findByIdAndFactoryId(batch.getProductTypeId(), batch.getFactoryId())
                            .map(ProductType::getGramsPerUnit).orElse(null);
            plan.setActualQuantity(totalActual.add(convertOutput(batch, planUnit, gramsPerUnit)));
        } catch (BusinessException issue) {
            if (!"PRODUCT_UOM_UNCONFIGURED".equals(issue.getErrorCode())) throw issue;
            recordUnitIssue("accumulatePlanOutput", batch.getFactoryId(), String.valueOf(batch.getId()), issue);
            raiseUnitTask(batch.getFactoryId(), batch.getId(), batch.getProductName(),
                    ErrorMessages.text("supply_chain.product_uom.plan_output_pending",
                            "batch", batch.getBatchNumber(), "plan", plan.getPlanNumber(), "hint", issue.getActionHint()));
        }
    }

    private void completePlanIfReady(ProductionBatch batch, ProductionPlan plan, boolean settlementMode,
                                     boolean finishedGoodsStepSucceeded) {
        boolean wasCompleted = plan.getStatus() == ProductionPlanStatus.COMPLETED;
        // 检查该PP下是否还有未完成的PB
        long incompleteBatches = productionBatchRepository
                .countByProductionPlanIdAndStatusNot(batch.getProductionPlanId(), ProductionBatchStatus.COMPLETED);

        boolean planJustCompleted = false;
        if (incompleteBatches == 0 && (settlementMode || completionInspectionGuard.blocksAutomaticCompletion(batch.getFactoryId(), plan))) {
            // 纪律排查 A7: 本厂要求完工先结单 —— 批次全部完工也不替结单把计划改成完工, 计划保持原状态等「核对结单」
            // (结单会把计划改成完工、入成品库并发完工事件)。⛔ 不在这里自己改 COMPLETED。
            log.info("批次全部完工, 因结单要求或质检未完成，计划不自动完工: PP={}, actualQty={}",
                    plan.getPlanNumber(), plan.getActualQuantity());
        } else if (incompleteBatches == 0) {
            // 批次完工直接把计划结束, 不走结单: 返工计划没用掉的来源半成品占用在这里还回去
            if ("SECONDARY".equals(plan.getPlanSourceType()) && plan.getSecondarySourceWipId() != null) {
                if (secondaryPlanFeedService == null) {
                    throw new IllegalStateException("二次加工服务未初始化, 无法还回半成品占用");
                }
                secondaryPlanFeedService.closeHold(batch.getFactoryId(), plan, resolveBatchActor(batch));
            }
            plan.setStatus(ProductionPlanStatus.COMPLETED);
            plan.setEndTime(java.time.LocalDateTime.now());
            planJustCompleted = true;
            log.info("生产计划全部完成: PP={}, actualQty={}", plan.getPlanNumber(), plan.getActualQuantity());
        }

        productionPlanRepository.save(plan);
        if (!wasCompleted && planJustCompleted && planScheduleCascade != null) {
            planScheduleCascade.cascadeCompletion(batch.getFactoryId(), plan.getId());
        }

        // 如果PP来自SO → 发布 FinishedGoodsCreatedEvent 通知出库/发货模块
        // 纪律排查 A7: 本厂要求先结单时批次完工没有建成品 (成品在仓库确认实收时才建), ⛔ 不发「成品已生成」
        if (plan.getSourceOrderId() != null && PlanSourceType.CUSTOMER_ORDER == plan.getSourceType()
                && !settlementMode && finishedGoodsStepSucceeded) {
            applicationEventPublisher.publishEvent(new FinishedGoodsCreatedEvent(
                    this,
                    batch.getFactoryId(),
                    plan.getSourceOrderId(),
                    batch.getProductTypeId(),
                    batch.getGoodQuantity(),
                    null  // batchId: 由下游模块通过sourceOrderId查询
            ));
        }

        // D1 反向调拨自动触发 (PR #309 A3=A, 2026-05-10 spec):
        // 生产计划整体完成 → 发布 ProductionCompletedEvent → ReverseTransferService
        // 创建 DRAFT BRANCH_TO_HQ 调拨单 (WH-WKS → WH-LOG, items = WH-WKS 余料 + plan 在 WH-WKS 的成品批次)
        if (planJustCompleted) {
            applicationEventPublisher.publishEvent(new ProductionCompletedEvent(
                    this,
                    plan.getFactoryId(),
                    plan.getId(),
                    plan.getPlanNumber(),
                    plan.getProductTypeId(),
                    plan.getActualQuantity(),
                    // 🔴 2026-08-19: 这个事件原来不带操作人, 于是它的两个监听器各自发明了一个
                    //    SYSTEM_USER_ID = 0L —— 而 prod 的 users 表里没有 id=0 (min(id)=1309)。
                    //    D1 自动反向调拨因此在 F006 落了 2 行 requested_by=0 的调拨草稿,
                    //    详情页「申请人」是空的。两个下游列都可空无外键, 所以它不炸, 只是躺着。
                    //    ⛔ 不换新的写死 id: 写死的 user id 有保质期。人就在批次里, 带下去。
                    resolveBatchActor(batch)
            ));
        }
    }

    /**
     * 生成PP编号，格式: {@code PP-AUTO-yyyyMMdd-XXXX}
     *
     * @param factoryId 工厂ID
     * @return 唯一的PP编号
     */
    private String generatePlanNumber(String factoryId) {
        String dateStr = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        long count = productionPlanRepository.countByFactoryId(factoryId);
        return String.format("PP-AUTO-%s-%04d", dateStr, (count % 10000) + 1);
    }

    /**
     * 生成成品批次编号，格式: {@code FG-AUTO-yyyyMMdd-{batchId}}
     *
     * @param batch 来源生产批次
     * @return 唯一的成品批次编号
     */
    private String generateFGBatchNumber(ProductionBatch batch) {
        String dateStr = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        return String.format("FG-AUTO-%s-%s", dateStr, batch.getId());
    }

    /** 纪律排查 A7: 与 ProductionPlanServiceImpl 同一个工厂开关, ⛔ 不再看 skip_process_reporting_default / 写死 F006。 */
    private boolean requiresProductionSettlement(String factoryId) {
        return disciplinePolicy == null || disciplinePolicy.requireSettlementBeforeComplete(factoryId);
    }

    /**
     * Fix-6: 批次完成 → 自动创建 PENDING 状态质检任务
     *
     * <p>所有完成的批次都应进行质检，确保出厂品质。质检记录为 PENDING 状态，
     * 等待质检员登录后查看并完成实际检验。
     *
     * @param batch 已完成的生产批次
     */
    private void createQualityInspectionFromBatch(ProductionBatch batch) {
        try {
            BigDecimal totalQty = batch.getActualQuantity() != null ? batch.getActualQuantity() : BigDecimal.ZERO;
            if (totalQty.compareTo(BigDecimal.ZERO) <= 0) {
                return; // 无产出，不需要质检
            }

            // Bug #296 fix: inspector_id=0L violates FK to users.id (0 isn't a valid user),
            // causing transaction rollback on commit — which also dropped the FG we just created.
            // Prefer batch supervisor (always a valid user); skip auto-QC creation if no supervisor.
            Long inspectorId = batch.getSupervisorId() != null ? batch.getSupervisorId().longValue() : null;
            if (inspectorId == null) {
                log.info("跳过自动创建质检任务: batchId={} 无 supervisorId (无候选质检员)", batch.getId());
                return;
            }

            QualityInspection inspection = QualityInspection.builder()
                    .factoryId(batch.getFactoryId())
                    .productionBatchId(batch.getId())
                    .inspectorId(inspectorId)
                    .inspectionDate(LocalDate.now())
                    .sampleSize(totalQty)
                    .passCount(BigDecimal.ZERO)
                    .failCount(BigDecimal.ZERO)
                    .result("PENDING")
                    .notes("批次完成自动创建质检任务，产品: " +
                            (batch.getProductName() != null ? batch.getProductName() : "未知") +
                            "，产量: " + totalQty)
                    .build();

            qualityInspectionService.createInspection(batch.getFactoryId(), inspection);
            log.info("自动创建质检任务: batchId={}, qty={}, inspectorId={}", batch.getId(), totalQty, inspectorId);
        } catch (Exception e) {
            log.warn("自动创建质检任务失败(不影响批次完成): batchId={}, error={}", batch.getId(), e.getMessage());
        }
    }
}
