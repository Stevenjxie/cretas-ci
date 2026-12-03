package com.cretas.aims.service.inventory;

import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.FinishedGoodsInboundLedger;
import com.cretas.aims.entity.inventory.FinishedGoodsInboundLedger.SourceType;
import com.cretas.aims.repository.inventory.FinishedGoodsInboundLedgerRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * B291 成品入库流水的唯一写入口。
 *
 * <p>{@link Propagation#MANDATORY}: 只能在调用方已经开着的事务里写 —— 流水和成品数量变化同生同死,
 * 流水写不进去, 调用方那次新建 / 追加实收也一起回滚; 没有事务直接报错, 不会悄悄另开一个事务各自提交。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FinishedGoodsInboundLedgerService {

    private final FinishedGoodsInboundLedgerRepository ledgerRepository;

    /**
     * 记一笔成品入库。quantity 为 0 时不写 (没有发生入库); 批次必须已保存 (有 id)。
     *
     * @return 写入的那一行; quantity 为 0 时为空
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<FinishedGoodsInboundLedger> record(FinishedGoodsBatch batch, BigDecimal quantity,
                                                       SourceType sourceType, String sourceRefType,
                                                       String sourceRefId, Long operatorId) {
        if (batch == null || batch.getId() == null || batch.getFactoryId() == null) {
            throw new IllegalStateException("成品入库流水: 批次尚未保存, 不能记流水");
        }
        if (sourceType == null) {
            throw new IllegalArgumentException("成品入库流水: sourceType 不能为空");
        }
        if (quantity == null || quantity.signum() == 0) {
            return Optional.empty();
        }
        FinishedGoodsInboundLedger row = FinishedGoodsInboundLedger.builder()
                .factoryId(batch.getFactoryId())
                .finishedGoodsBatchId(batch.getId())
                .batchNumber(batch.getBatchNumber())
                .productTypeId(batch.getProductTypeId())
                .quantity(quantity)
                .unit(batch.getUnit() == null ? "" : batch.getUnit())
                .sourceType(sourceType)
                .sourceRefType(truncate(sourceRefType, 50))
                .sourceRefId(truncate(sourceRefId, 191))
                .occurredAt(LocalDateTime.now())
                .createdBy(operatorId)
                .build();
        return Optional.of(ledgerRepository.save(row));
    }

    /**
     * 小结撤销后复活同一成品批次: 先作废这一批此前的有效流水, 再按复活这次记一笔生产首次实收。
     * 同一批次的入库量以复活那次为准, 不会被旧行和新行算两遍。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<FinishedGoodsInboundLedger> recordRevivedProduction(FinishedGoodsBatch batch, BigDecimal quantity,
                                                                        String sourceRefType, String sourceRefId,
                                                                        Long operatorId) {
        if (batch == null || batch.getId() == null || batch.getFactoryId() == null) {
            throw new IllegalStateException("成品入库流水: 批次尚未保存, 不能记流水");
        }
        ledgerRepository.supersedeActiveRows(batch.getFactoryId(), batch.getId(), LocalDateTime.now());
        return record(batch, quantity, SourceType.PRODUCTION_RECEIPT, sourceRefType, sourceRefId, operatorId);
    }

    /**
     * 写入点统一从这里调: 业务服务以 {@code @Autowired(required = false)} 字段持有本服务 (不改各服务的构造器,
     * 现有用 new / Mockito 构造的单测不受影响)。生产 Spring 上下文里本服务一定存在; 万一没注入, 响亮地记一条错误日志,
     * 不静默。
     */
    public static void recordVia(FinishedGoodsInboundLedgerService ledger, FinishedGoodsBatch batch,
                                 BigDecimal quantity, SourceType sourceType, String sourceRefType,
                                 String sourceRefId, Long operatorId) {
        if (ledger == null) {
            log.error("[fg-inbound-ledger] 流水服务未注入, 本次成品入库没有记流水: batchId={}, sourceType={}, qty={}",
                    batch == null ? null : batch.getId(), sourceType, quantity);
            return;
        }
        ledger.record(batch, quantity, sourceType, sourceRefType, sourceRefId, operatorId);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
