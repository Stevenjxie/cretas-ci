package com.cretas.aims.service.quality.sample;

import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.production.ProductionPlanListFilter;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.Candidates;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.RegisterRequest;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.View;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.quality.QcSampleConsumption;
import com.cretas.aims.entity.quality.QcSampleConsumption.Disposition;
import com.cretas.aims.entity.quality.QcSampleConsumption.SampleType;
import com.cretas.aims.entity.quality.QcSampleConsumption.Status;
import com.cretas.aims.entity.quality.QcSampleConsumption.StockPortion;
import com.cretas.aims.entity.quality.QcSampleConsumption.StockType;
import com.cretas.aims.entity.quality.QcSampleStockMovement;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.quality.QcSampleConsumptionRepository;
import com.cretas.aims.repository.quality.QcSampleStockMovementRepository;
import com.cretas.aims.service.inventory.FgQuantityUnitConverter;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions;
import com.cretas.aims.service.quality.release.MaterialQcRejectionGuard;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.UnitDisplayNames;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * 消耗性抽样: 登记 → 样品确认不回库时扣库存 → 样品退回时冲销 (Steve 2026-11-23)。
 *
 * <p>默认不扣: 工厂没把这个检验类型配成「消耗」就不能登记, 什么都不写。扣减与登记状态、流水在同一事务;
 * 锁的顺序固定为「登记 → 库存批次 → 待检分笔」。只记实物流转, ⛔ 不生成财务凭证、不写成本。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QcSampleConsumptionService {

    static final String CODE_NOT_CONSUMING = "QC_SAMPLE_NOT_CONSUMING";
    static final String CODE_SOURCE_UNRELATED = "QC_SAMPLE_SOURCE_UNRELATED";
    static final String CODE_UNIT = "QC_SAMPLE_UNIT_UNCONVERTIBLE";
    static final String CODE_DUPLICATE = "QC_SAMPLE_DUPLICATE";
    static final String CODE_STATE = "QC_SAMPLE_STATE";
    static final String CODE_ALREADY_RETAINED = "QC_SAMPLE_ALREADY_RETAINED_IN_REPORT";

    private final QcSampleConsumptionRepository repository;
    private final QcSampleStockMovementRepository movementRepository;
    private final QcSampleConsumptionPolicy policy;
    private final QcSampleSources sources;
    private final QcSampleStock stock;
    private final ProductionReportRepository reportRepository;
    private final UnitContractService unitContractService;
    private final ProcessSecretAggregateExclusions aggregateExclusions;

    @Transactional(readOnly = true)
    public Set<SampleType> consumingTypes(String factoryId) {
        return policy.consumingTypes(factoryId);
    }

    @Transactional(readOnly = true)
    public Candidates candidates(String factoryId, SampleType type, String recordId) {
        QcSampleSources.Source source = sources.resolve(factoryId, type, recordId);
        assertVisible(factoryId, source);
        boolean consuming = policy.consumes(factoryId, type);
        return new Candidates(type, recordId, consuming, source.batchNumber(), source.productName(),
                consuming ? stock.candidates(factoryId, source, sources.related(factoryId, source), sources) : List.of(),
                repository.findByFactoryIdAndSampleTypeAndSourceRecordIdOrderByIdDesc(factoryId, type, recordId)
                        .stream().map(View::of).toList());
    }

    @Transactional(readOnly = true)
    public PageResponse<View> list(String factoryId, SampleType type, Status status, String batchNumber, int page, int size) {
        String batch = batchNumber == null || batchNumber.isBlank() ? "%"
                : "%" + ProductionPlanListFilter.escapeLike(batchNumber.trim().toLowerCase(Locale.ROOT)) + "%";
        var excluded = aggregateExclusions.forCurrentCaller(factoryId, "quality sample consumptions");
        Page<QcSampleConsumption> found = repository.search(factoryId,
                type == null ? List.of(SampleType.values()) : List.of(type),
                status == null ? List.of(Status.values()) : List.of(status), batch,
                excluded.productTypeIdsOrSentinel(), excluded.planIdsOrSentinel(), PageRequest.of(page - 1, size));
        return PageResponse.of(found.getContent().stream().map(View::of).toList(), page, size, found.getTotalElements());
    }

    @Transactional
    public View register(String factoryId, RegisterRequest request, Long operatorId) {
        QcSampleConsumption existing = repository.findByFactoryIdAndRequestId(factoryId, request.requestId()).orElse(null);
        if (existing == null) {
            return registerNew(factoryId, request, operatorId);
        }
        assertSameRequest(existing, request);
        return request.disposition() != null && existing.getStatus() == Status.REGISTERED
                ? confirm(factoryId, existing.getId(), request.disposition(), operatorId) : View.of(existing);
    }

    private View registerNew(String factoryId, RegisterRequest request, Long operatorId) {
        if (!policy.consumes(factoryId, request.sampleType())) {
            throw new BusinessException(409, "本厂没有把这种检验配置为消耗抽样，不扣库存")
                    .withCode(CODE_NOT_CONSUMING)
                    .withHint("需要扣库存时，请工厂管理员在抽样消耗设置里把该检验类型改为「消耗」")
                    .withHintTarget("sampleType");
        }
        QcSampleSources.Source source = sources.resolve(factoryId, request.sampleType(), request.sourceRecordId());
        assertVisible(factoryId, source);
        // 先锁批次再判: 别厂的批次在这里就 404, 同一批次的并发登记从这里开始排队
        QcSampleStock.Locked locked = stock.lock(factoryId, request.stockType(), request.stockId());
        if (!sources.related(factoryId, source).contains(request.stockType(), request.stockId())) {
            throw new BusinessException(409, "批次 " + locked.batchNumber() + " 和这条检验记录查不到业务关系，不能作为样品来源")
                    .withCode(CODE_SOURCE_UNRELATED)
                    .withHint("请从列出的来源批次里选择；列表为空时先补齐领料、报工或入库记录")
                    .withHintTarget("stockId");
        }
        // 锁内再查一次: 并发的同一请求此时已经提交
        QcSampleConsumption raced = repository.findByFactoryIdAndRequestId(factoryId, request.requestId()).orElse(null);
        if (raced != null) {
            assertSameRequest(raced, request);
            return View.of(raced);   // 已持批次锁, 不再回头锁登记行 (锁序: 登记 → 批次)
        }
        repository.findInStatus(factoryId, request.sampleType(), request.sourceRecordId(), request.stockType(),
                request.stockId(), List.of(Status.REGISTERED, Status.DEDUCTED)).ifPresent(active -> {
                    throw new BusinessException(409, "这条检验记录已登记过从批次 " + active.getStockBatchNumber()
                            + " 取样 " + active.getQuantity().stripTrailingZeros().toPlainString()
                            + UnitDisplayNames.display(active.getUnit()))
                            .withCode(CODE_DUPLICATE)
                            .withHint("请查看已有登记 #" + active.getId() + "；数量填错时先取消或冲销再重新登记")
                            .withHintTarget("stockId");
                });
        boolean semi = request.stockType() == StockType.SEMI_FINISHED;
        StockPortion portion = semi ? request.stockPortion() : null;
        Long lotId = portion == StockPortion.PENDING_LOT ? request.holdLotId() : null;
        BigDecimal quantity = convert(factoryId, request, locked);
        stock.assertTakeable(factoryId, locked, source, portion, lotId, quantity);
        if (request.sampleType() == SampleType.FOOD_SAMPLE) {
            assertNotRetainedInReport(factoryId, source.productionBatchId(), locked);
        }
        QcSampleConsumption saved = repository.saveAndFlush(QcSampleConsumption.builder()
                .factoryId(factoryId)
                .requestId(request.requestId())
                .sampleType(request.sampleType())
                .sourceRecordId(request.sourceRecordId())
                .productionBatchId(source.productionBatchId())
                .productionPlanId(source.productionPlanId())
                .productTypeId(source.productTypeId())
                .stockType(request.stockType())
                .stockId(request.stockId())
                .stockBatchNumber(locked.batchNumber())
                .itemName(itemName(factoryId, locked, source))
                .stockPortion(portion)
                .holdLotId(lotId)
                .quantity(request.quantity())
                .unit(request.unit().trim())
                .stockQuantity(quantity)
                .stockUnit(locked.unit())
                .consumesStock(true)
                .status(Status.REGISTERED)
                .registeredBy(operatorId)
                .registeredAt(LocalDateTime.now())
                .build());
        log.info("[抽样登记] factory={} id={} {}:{} {}{}", factoryId, saved.getId(), saved.getStockType(),
                saved.getStockId(), saved.getStockQuantity(), saved.getStockUnit());
        return request.disposition() == null ? View.of(saved)
                : confirm(factoryId, saved.getId(), request.disposition(), operatorId);
    }

    /** 样品确认拆毁 / 留样移出 / 送检不回库: 扣库存。同一条重复确认只扣一次。 */
    @Transactional
    public View confirm(String factoryId, Long id, Disposition disposition, Long operatorId) {
        QcSampleConsumption c = lockOwn(factoryId, id);
        if (c.getStatus() == Status.DEDUCTED && c.getDisposition() == disposition) {
            return View.of(c);
        }
        // 看登记时的快照, 不看现在的配置: 登记之后改配置不影响这一条
        if (c.getStatus() != Status.REGISTERED || !Boolean.TRUE.equals(c.getConsumesStock())) {
            throw wrongState(c, "不能确认扣减");
        }
        QcSampleStock.Locked locked = stock.lock(factoryId, c.getStockType(), c.getStockId());
        if (disposition == Disposition.RETAINED_OUT) {
            assertNotRetainedInReport(factoryId, c.getProductionBatchId(), locked);
        }
        if (!sameUnit(factoryId, c.getStockUnit(), locked.unit())) {
            throw new BusinessException(409, "批次 " + locked.batchNumber() + " 的单位在登记后变了，不能按原登记扣减")
                    .withCode(CODE_UNIT)
                    .withHint("请取消这条登记，按现在的单位重新登记");
        }
        stock.assertTakeable(factoryId, locked, sourceOf(c), c.getStockPortion(), c.getHoldLotId(), c.getStockQuantity());
        QcSampleStock.Posting posting = stock.deduct(c, locked, operatorId);
        LocalDateTime now = LocalDateTime.now();
        movementRepository.saveAndFlush(movement(c, operatorId, now, posting)
                .movementType(QcSampleStockMovement.CONSUMPTION)
                .quantity(c.getStockQuantity().negate())
                .build());
        c.setStatus(Status.DEDUCTED);
        c.setDisposition(disposition);
        c.setConfirmedBy(operatorId);
        c.setConfirmedAt(now);
        log.info("[抽样扣减] factory={} id={} {}:{} {}{}", factoryId, id, c.getStockType(), c.getStockId(),
                c.getStockQuantity(), c.getStockUnit());
        return View.of(repository.saveAndFlush(c));
    }

    /** 样品实物退回: 写反向流水并指向原流水。重复冲销只冲一次。 */
    @Transactional
    public View reverse(String factoryId, Long id, String reason, Long operatorId) {
        QcSampleConsumption c = lockOwn(factoryId, id);
        if (c.getStatus() == Status.REVERSED) {
            return View.of(c);
        }
        if (c.getStatus() != Status.DEDUCTED) {
            throw wrongState(c, "没有扣过库存，不能冲销");
        }
        QcSampleStockMovement original = movementRepository.findByFactoryIdAndConsumptionIdAndMovementType(
                        factoryId, id, QcSampleStockMovement.CONSUMPTION)
                .orElseThrow(() -> new IllegalStateException("抽样登记 " + id + " 已扣减但没有扣减流水"));
        QcSampleStock.Posting posting = stock.giveBack(c, operatorId);
        LocalDateTime now = LocalDateTime.now();
        movementRepository.saveAndFlush(movement(c, operatorId, now, posting)
                .movementType(QcSampleStockMovement.REVERSAL)
                .quantity(original.getQuantity().negate())
                .reversalOfId(original.getId())
                .returnQuarantined(posting.returnQuarantined() ? Boolean.TRUE : null)
                .build());
        c.setStatus(Status.REVERSED);
        c.setClosedBy(operatorId);
        c.setClosedAt(now);
        c.setCloseReason(reason.trim());
        log.info("[抽样冲销] factory={} id={} {}:{} {}{}", factoryId, id, c.getStockType(), c.getStockId(),
                c.getStockQuantity(), c.getStockUnit());
        return View.of(repository.saveAndFlush(c), posting.stockActionHint());
    }

    /** 还没扣减的登记作废 (填错批次 / 数量)。 */
    @Transactional
    public View cancel(String factoryId, Long id, String reason, Long operatorId) {
        QcSampleConsumption c = lockOwn(factoryId, id);
        if (c.getStatus() == Status.CANCELLED) {
            return View.of(c);
        }
        if (c.getStatus() != Status.REGISTERED) {
            throw wrongState(c, "不能取消");
        }
        c.setStatus(Status.CANCELLED);
        c.setClosedBy(operatorId);
        c.setClosedAt(LocalDateTime.now());
        c.setCloseReason(reason.trim());
        return View.of(repository.saveAndFlush(c));
    }

    // ------------------------------------------------------------------ 内部

    private QcSampleConsumption lockOwn(String factoryId, Long id) {
        QcSampleConsumption c = stock.lockConsumption(factoryId, id);
        if (c == null) {
            throw new BusinessException(404, "抽样登记不存在或不属于当前工厂")
                    .withCode("QC_SAMPLE_NOT_FOUND").withHint("请刷新列表后重试");
        }
        assertVisible(factoryId, sourceOf(c));
        return c;
    }

    private static QcSampleSources.Source sourceOf(QcSampleConsumption c) {
        return new QcSampleSources.Source(c.getSampleType(), c.getSourceRecordId(), c.getProductionBatchId(),
                c.getProductionPlanId(), c.getProductTypeId(), null, null, null);
    }

    /** 工艺保密产品: 与过程抽检列表同一排除口径, 看不到的也不能登记 / 操作。 */
    private void assertVisible(String factoryId, QcSampleSources.Source source) {
        var excluded = aggregateExclusions.forCurrentCaller(factoryId, "quality sample consumptions");
        if ((source.productTypeId() != null && excluded.productTypeIdsOrSentinel().contains(source.productTypeId()))
                || (source.productionPlanId() != null && excluded.planIdsOrSentinel().contains(source.productionPlanId()))) {
            throw new BusinessException(403, "当前账号没有查看该产品工艺记录的权限")
                    .withCode("PROCESS_SECRET_FORBIDDEN").withHint("请联系工厂管理员授权");
        }
    }

    private BigDecimal convert(String factoryId, RegisterRequest request, QcSampleStock.Locked locked) {
        String unit = request.unit().trim();
        BigDecimal converted = sameUnit(factoryId, unit, locked.unit()) ? request.quantity()
                : FgQuantityUnitConverter.convert(request.quantity(), unit, locked.unit(), null);
        if (converted == null) {
            throw new BusinessException(409, "实取单位「" + UnitDisplayNames.display(unit) + "」和批次单位「"
                    + UnitDisplayNames.display(locked.unit()) + "」不能可靠换算")
                    .withCode(CODE_UNIT)
                    .withHint("请按批次单位「" + UnitDisplayNames.display(locked.unit()) + "」填实取数量；系统不猜件、盒、公斤之间的换算")
                    .withHintTarget("unit");
        }
        if (converted.stripTrailingZeros().scale() > locked.scale()) {
            throw new BusinessException(409, "实取数量换成批次单位后是 " + converted.stripTrailingZeros().toPlainString()
                    + UnitDisplayNames.display(locked.unit()) + "，超出该库存账的精度（" + locked.scale() + " 位小数）")
                    .withCode(CODE_UNIT)
                    .withHint("请把实取数量填到该账能记的精度，不做四舍五入")
                    .withHintTarget("quantity");
        }
        return converted.setScale(locked.scale(), RoundingMode.UNNECESSARY);
    }

    /** 同一个单位 (登记过的别名按单位契约; 没登记的自由文本按字面)。 */
    private boolean sameUnit(String factoryId, String first, String second) {
        if (first == null || second == null) {
            return false;
        }
        BigDecimal one = FgQuantityUnitConverter.convert(BigDecimal.ONE, first.trim(), second.trim(), null);
        return unitContractService.areEquivalent(factoryId, first, second)
                || (one != null && one.compareTo(BigDecimal.ONE) == 0);
    }

    /** 报工里已经登记过留样的产出: 那部分没进库存, 再扣就是扣两次。 */
    private void assertNotRetainedInReport(String factoryId, Long productionBatchId, QcSampleStock.Locked locked) {
        boolean output = !(locked.row() instanceof MaterialBatch batch) || MaterialQcRejectionGuard.isWipBatch(batch);
        if (productionBatchId == null || !output) {
            return;
        }
        int retained = reportRepository.findYieldReportsByBatch(factoryId, productionBatchId).stream()
                .map(ProductionReport::getSampleRetainQuantity).filter(Objects::nonNull)
                .mapToInt(Integer::intValue).sum();
        if (retained > 0) {
            throw new BusinessException(409, "报工已登记留样 " + retained + "，这部分没有入库，不能再从库存扣留样")
                    .withCode(CODE_ALREADY_RETAINED)
                    .withHint("留样以报工登记为准；确实另外从库存取样时，请先更正报工里的留样数");
        }
    }

    private String itemName(String factoryId, QcSampleStock.Locked locked, QcSampleSources.Source source) {
        String name = locked.row() instanceof MaterialBatch batch ? sources.itemName(factoryId, batch)
                : sources.productName(factoryId, locked.productTypeId());
        return name != null ? name : source.productName();
    }

    private static QcSampleStockMovement.QcSampleStockMovementBuilder<?, ?> movement(
            QcSampleConsumption c, Long operatorId, LocalDateTime now, QcSampleStock.Posting posting) {
        return QcSampleStockMovement.builder()
                .factoryId(c.getFactoryId())
                .consumptionId(c.getId())
                .stockType(c.getStockType())
                .stockId(c.getStockId())
                .materialTypeId(posting.materialTypeId())
                .productionBatchId(c.getProductionBatchId())
                .unit(c.getStockUnit())
                .balanceBefore(posting.before())
                .balanceAfter(posting.after())
                .operatorId(operatorId)
                .occurredAt(now);
    }

    private void assertSameRequest(QcSampleConsumption c, RegisterRequest r) {
        boolean same = c.getSampleType() == r.sampleType() && c.getSourceRecordId().equals(r.sourceRecordId())
                && c.getStockType() == r.stockType() && c.getStockId().equals(r.stockId())
                && c.getQuantity().compareTo(r.quantity()) == 0 && sameUnit(c.getFactoryId(), c.getUnit(), r.unit())
                && (c.getStockType() != StockType.SEMI_FINISHED || (c.getStockPortion() == r.stockPortion()
                        && (c.getStockPortion() != StockPortion.PENDING_LOT || Objects.equals(c.getHoldLotId(), r.holdLotId()))));
        if (!same) {
            throw new BusinessException(409, "这个请求标识已用于另一条抽样登记 #" + c.getId())
                    .withCode(CODE_DUPLICATE).withHint("请刷新页面后重新填写");
        }
    }

    private static BusinessException wrongState(QcSampleConsumption c, String what) {
        String now = switch (c.getStatus()) {
            case REGISTERED -> "已登记";
            case DEDUCTED -> "已扣减";
            case REVERSED -> "已冲销";
            case CANCELLED -> "已取消";
        };
        return new BusinessException(409, "这条抽样登记" + now + "，" + what)
                .withCode(CODE_STATE).withHint("请刷新后按当前状态处理");
    }
}
