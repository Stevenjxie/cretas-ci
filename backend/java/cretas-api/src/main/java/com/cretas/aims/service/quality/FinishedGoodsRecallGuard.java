package com.cretas.aims.service.quality;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.common.BusinessLink;
import com.cretas.aims.entity.foodsafety.RecallAction;
import com.cretas.aims.entity.foodsafety.RecallEvent;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.repository.BusinessLinkRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.foodsafety.RecallActionRepository;
import com.cretas.aims.repository.foodsafety.RecallEventRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Component
@RequiredArgsConstructor
public class FinishedGoodsRecallGuard {
    private static final JsonMapper JSON = new JsonMapper();

    private final BusinessLinkRepository links;
    private final RecallEventRepository events;
    private final RecallActionRepository actions;
    private final ProductionBatchRepository productionBatches;

    /**
     * Before changing stock, call under the finished-goods row's write lock.
     * Recall creation uses that same lock before recording the association.
     * Read-only reporting can use a repeatable-read snapshot instead.
     */
    public boolean hasRecallRecord(FinishedGoodsBatch stock) {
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
