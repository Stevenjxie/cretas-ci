package com.cretas.aims.service.quality;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.common.BusinessLink;
import com.cretas.aims.entity.foodsafety.RecallAction;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.foodsafety.RecallEvent;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.entity.inventory.WarehouseTransferMovement;
import com.cretas.aims.repository.BusinessLinkRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.foodsafety.RecallActionRepository;
import com.cretas.aims.repository.foodsafety.RecallEventRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.InternalTransferItemRepository;
import com.cretas.aims.repository.inventory.WarehouseTransferMovementRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

@Component
@RequiredArgsConstructor
public class FinishedGoodsRecallGuard {
    private static final JsonMapper JSON = new JsonMapper();
    /** Same bound as the recall transfer walk (FactoryRecallTransferReader.MAX_DEPTH). */
    private static final int MAX_TRANSFER_DEPTH = 8;
    private static final Set<TransferStatus> MOVED = Set.of(
            TransferStatus.SHIPPED, TransferStatus.RECEIVED, TransferStatus.CONFIRMED, TransferStatus.REVERSED);

    private final BusinessLinkRepository links;
    private final RecallEventRepository events;
    private final RecallActionRepository actions;
    private final ProductionBatchRepository productionBatches;
    private final InternalTransferItemRepository transferItems;
    private final WarehouseTransferMovementRepository transferMovements;
    private final FinishedGoodsBatchRepository finishedGoods;

    /**
     * Before changing stock, call under the finished-goods row's write lock.
     * Recall creation uses that same lock before recording the association.
     * Read-only reporting can use a repeatable-read snapshot instead.
     *
     * <p>B325: a batch created by a transfer-in has no recall link of its own (the event lives in the
     * source factory and links are factory-scoped). It inherits the judgement of its sources through
     * the transfer line's targetBatchId, so disposal-to-empty and a later stocktake gain still see it.
     */
    public boolean hasRecallRecord(FinishedGoodsBatch stock) {
        return hasRecallRecord(stock, new HashSet<>(), 0);
    }

    /**
     * F4-RECALL-LINK-1202 F-3: 补量恢复入口 (报损扣空后盘盈、投料还回、同批号追加入库、手工加量) 的判定。
     * 召回关联批之外, 隔离仓专门通道 (QUARANTINE_CHANNEL) 移入的不合格新批也不能从 DEPLETED 洗回可售:
     * 它的来源批不一定有召回, B325 的调拨来源回溯认不出它。调用方须已锁行。
     */
    public boolean staysDefectiveOnRestore(FinishedGoodsBatch stock) {
        return hasRecallRecord(stock) || quarantineChannelBatch(stock);
    }

    private boolean quarantineChannelBatch(FinishedGoodsBatch stock) {
        return stock != null && stock.getId() != null && transferItems.countQuarantineChannelTransferIns(
                stock.getFactoryId(), stock.getId(),
                com.cretas.aims.service.quality.quarantine.QuarantineMoveService.transferRemark(
                        com.cretas.aims.service.discipline.FactoryDisciplinePolicy.QuarantineMoveMode.QUARANTINE_CHANNEL)) > 0;
    }

    private boolean hasRecallRecord(FinishedGoodsBatch stock, Set<String> visited, int depth) {
        if (stock == null || !visited.add(stock.getFactoryId() + "|" + stock.getId())) {
            return false;
        }
        if (ownRecallRecord(stock)) {
            return true;
        }
        if (stock.getReturnOrderItemId() != null || depth >= MAX_TRANSFER_DEPTH) {
            return false;
        }
        for (FinishedGoodsBatch source : transferSources(stock)) {
            if (hasRecallRecord(source, visited, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    /** Actual dispatched lots of each transfer line that created this batch; the line's first lot otherwise. */
    private List<FinishedGoodsBatch> transferSources(FinishedGoodsBatch target) {
        List<FinishedGoodsBatch> sources = new java.util.ArrayList<>();
        for (InternalTransferItem line : transferItems.findFinishedGoodsTransferInLines(
                target.getFactoryId(), target.getId(), MOVED)) {
            String sourceFactoryId = line.getTransfer().getSourceFactoryId();
            Set<String> ids = new TreeSet<>();
            transferMovements.findByTransferIdAndKindOrderByIdAsc(
                            line.getTransferId(), WarehouseTransferMovement.Kind.DISPATCH).stream()
                    .filter(movement -> Objects.equals(line.getId(), movement.getTransferItemId())
                            && Objects.equals(sourceFactoryId, movement.getFactoryId()))
                    .map(WarehouseTransferMovement::getSourceBatchId).filter(Objects::nonNull).forEach(ids::add);
            if (ids.isEmpty() && line.getSourceBatchId() != null) {
                ids.add(line.getSourceBatchId());
            }
            if (!ids.isEmpty()) {
                sources.addAll(finishedGoods.findByFactoryIdAndIdIn(sourceFactoryId, ids));
            }
        }
        return sources;
    }

    private boolean ownRecallRecord(FinishedGoodsBatch stock) {
        String factoryId = stock.getFactoryId();
        if (!linkedEvents(events, factoryId, links.findByFactoryIdAndTargetTypeAndTargetId(
                factoryId, FactoryRecallService.FINISHED_BATCH_TARGET, stock.getId())).isEmpty()) {
            return true;
        }
        if (stock.getReturnOrderItemId() != null) {
            return false;
        }
        return productionBatches.findByFactoryIdAndBatchNumber(factoryId, stock.getBatchNumber())
                .map(production -> linkedEvents(events, factoryId, links.findByFactoryIdAndTargetTypeAndTargetId(
                        factoryId, FactoryRecallService.BATCH_TARGET, production.getId().toString()))
                        .stream().anyMatch(event -> includesSameNumberStock(event, production, stock)))
                .orElse(false);
    }

    /** A production ancestor is an explicit lineage node, independent of any legacy batch-number match. */
    public boolean hasProductionRecall(String factoryId, Long productionId) {
        return links.findByFactoryIdAndTargetTypeAndTargetId(
                        factoryId, FactoryRecallService.BATCH_TARGET, productionId.toString()).stream()
                .filter(link -> FactoryRecallService.EVENT_OWNER.equals(link.getOwnerType()))
                .map(BusinessLink::getOwnerId).map(FactoryRecallService::parseLong)
                .filter(Objects::nonNull)
                .anyMatch(id -> events.findByIdAndFactoryId(id, factoryId).isPresent());
    }

    private boolean includesSameNumberStock(RecallEvent event, ProductionBatch production, FinishedGoodsBatch stock) {
        for (RecallAction action : actions.findByRecallEventIdOrderByCreatedAtAsc(event.getId())) {
            if (!FactoryRecallService.FREEZE_ACTION.equals(action.getActionType())
                    || action.getExecutionNotes() == null || action.getExecutionNotes().isBlank()) {
                continue;
            }
            try {
                JsonNode scope = JSON.readTree(action.getExecutionNotes()).path("scope");
                if (!scope.isMissingNode() && !scope.isNull()) {
                    return scope.path("legacy").asBoolean()
                            && scope.path("batches").findValuesAsText("id").contains(stock.getId());
                }
            } catch (JsonProcessingException ignored) {
                // The production link can still identify old same-number stock.
            }
            break;
        }
        // Older same-number events linked only the production row. An event with
        // explicit finished-goods targets must use those IDs.
        boolean hasExplicitScope = links.findByFactoryIdAndOwnerTypeAndOwnerId(
                stock.getFactoryId(), FactoryRecallService.EVENT_OWNER, event.getId().toString()).stream()
                .anyMatch(link -> FactoryRecallService.FINISHED_BATCH_TARGET.equals(link.getTargetType()));
        return !hasExplicitScope && FactoryRecallService.strictSameNumber(stock.getFactoryId(), production, stock);
    }

    static List<RecallEvent> linkedEvents(RecallEventRepository events, String factoryId, List<BusinessLink> links) {
        return links.stream()
                .filter(link -> FactoryRecallService.EVENT_OWNER.equals(link.getOwnerType()))
                .map(BusinessLink::getOwnerId).map(FactoryRecallService::parseLong)
                .filter(Objects::nonNull).map(events::findById).flatMap(Optional::stream)
                .filter(event -> Objects.equals(factoryId, event.getFactoryId())).toList();
    }
}
