package com.cretas.aims.service.quality;

import com.cretas.aims.dto.quality.FactoryRecallDTO.TransferTrace;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.InternalTransferItemRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
class FactoryRecallTransferReader {
    private static final int MAX_DEPTH = 8;
    private static final int MAX_BATCHES = 300;
    private static final Set<TransferStatus> MOVED = Set.of(
            TransferStatus.SHIPPED, TransferStatus.RECEIVED, TransferStatus.CONFIRMED, TransferStatus.REVERSED);
    private static final Set<TransferStatus> DISPLAYED = Set.of(
            TransferStatus.SHIPPED, TransferStatus.RECEIVED, TransferStatus.CONFIRMED, TransferStatus.REVERSED,
            TransferStatus.CANCELLED, TransferStatus.REJECTED);

    private final InternalTransferItemRepository items;
    private final FinishedGoodsBatchRepository batches;

    Result read(String factoryId, Map<String, FinishedGoodsBatch> roots,
                Map<String, FinishedGoodsBatch> emptyCandidates) {
        Map<String, Child> children = new LinkedHashMap<>();
        Set<String> affected = new HashSet<>();
        Set<String> visited = new HashSet<>(roots.keySet());
        Map<String, FinishedGoodsBatch> frontier = new LinkedHashMap<>(roots);
        frontier.putAll(emptyCandidates);
        Documents documents = new Documents();
        boolean limited = false;

        for (int depth = 0; !frontier.isEmpty(); depth++) {
            var consumers = items.findIntraFactoryFinishedGoodsConsumers(frontier.keySet(), factoryId, DISPLAYED);
            List<InternalTransferItem> linked = new ArrayList<>();
            for (var item : consumers) {
                var transfer = item.getTransfer();
                if (!factoryId.equals(transfer.getSourceFactoryId()) || !factoryId.equals(transfer.getTargetFactoryId())
                        || !frontier.containsKey(item.getSourceBatchId())) continue;
                switch (transfer.getStatus()) {
                    case CANCELLED -> documents.cancelled.add(transfer.getId());
                    case REJECTED -> documents.rejected.add(transfer.getId());
                    case SHIPPED, RECEIVED, CONFIRMED, REVERSED -> {
                        affected.add(item.getSourceBatchId());
                        boolean candidate = depth == 0 && emptyCandidates.containsKey(item.getSourceBatchId());
                        if (TransferStatus.REVERSED == transfer.getStatus()) {
                            documents.reversed.add(transfer.getId());
                        } else if (candidate) {
                            documents.possible.add(transfer.getId());
                        } else {
                            documents.linked.add(transfer.getId());
                        }
                        // Uncertain origin is a warning only. Do not attribute the child to this producer.
                        if (candidate) continue;
                        if (hasText(item.getTargetBatchId())) {
                            linked.add(item);
                        } else {
                            documents.withoutChild(item);
                        }
                    }
                    default -> { /* No stock movement. */ }
                }
            }
            if (linked.isEmpty()) break;
            Set<String> targetIds = linked.stream().map(InternalTransferItem::getTargetBatchId)
                    .collect(Collectors.toSet());
            targetIds.removeAll(visited);
            if (depth == MAX_DEPTH || targetIds.size() > MAX_BATCHES - visited.size()) {
                limited = true;
                break;
            }
            Map<String, FinishedGoodsBatch> targets = targetIds.isEmpty() ? Map.of() :
                    batches.findByFactoryIdAndIdIn(factoryId, targetIds).stream().collect(Collectors.toMap(
                            FinishedGoodsBatch::getId, batch -> batch));
            Map<String, FinishedGoodsBatch> next = new LinkedHashMap<>();
            for (var item : linked) {
                String targetId = item.getTargetBatchId();
                if (visited.contains(targetId)) {
                    limited = true;
                    continue;
                }
                var target = targets.get(targetId);
                if (target == null || !factoryId.equals(target.getFactoryId()) || target.getReturnOrderItemId() != null
                        || !Objects.equals(frontier.get(item.getSourceBatchId()).getProductTypeId(), target.getProductTypeId())) {
                    documents.withoutChild(item);
                    continue;
                }
                if (next.putIfAbsent(targetId, target) != null) {
                    limited = true;
                    continue;
                }
                children.put(targetId, new Child(target, item.getTransfer().getTransferNumber()));
                if (TransferStatus.REVERSED == item.getTransfer().getStatus()) affected.add(targetId);
            }
            visited.addAll(next.keySet());
            frontier = next;
        }

        checkPossibleDocuments(factoryId, roots.values(), emptyCandidates.values(), children.values(), affected, documents);
        documents.possible.removeAll(documents.linked);
        documents.possible.removeAll(documents.reversed);
        TransferTrace summary = new TransferTrace(documents.linked.size(), documents.possible.size(), documents.shipped.size(),
                documents.received.size(), documents.unresolved.size(), documents.cancelled.size(),
                documents.rejected.size(), documents.reversed.size(), limited);
        return new Result(children.values(), affected, summary.affectsCoverage()
                || summary.cancelledDocuments() > 0 || summary.rejectedDocuments() > 0 ? summary : null);
    }

    private void checkPossibleDocuments(String factoryId, Collection<FinishedGoodsBatch> roots,
                                        Collection<FinishedGoodsBatch> emptyCandidates, Collection<Child> children,
                                        Set<String> affected, Documents documents) {
        Map<String, List<FinishedGoodsBatch>> byProduct = new LinkedHashMap<>();
        roots.forEach(batch -> addByProduct(byProduct, batch));
        emptyCandidates.forEach(batch -> addByProduct(byProduct, batch));
        children.forEach(child -> addByProduct(byProduct, child.batch()));
        if (byProduct.isEmpty()) return;
        for (var item : items.findPossibleIntraFactoryFinishedGoodsConsumers(factoryId, byProduct.keySet(), MOVED)) {
            for (var batch : byProduct.getOrDefault(item.getProductTypeId(), List.of())) {
                // The transfer stores only the first lot. Even a different recorded source
                // leaves this lot a candidate when the SKU and warehouse could agree.
                if (!batch.getId().equals(item.getSourceBatchId())
                        && !batch.getId().equals(item.getTargetBatchId())
                        && (!hasText(batch.getWarehouseId()) || !hasText(item.getWarehouseId())
                            || Objects.equals(batch.getWarehouseId(), item.getWarehouseId()))) {
                    if (TransferStatus.REVERSED == item.getStatus()) {
                        documents.reversed.add(item.getTransferId());
                    } else {
                        documents.possible.add(item.getTransferId());
                    }
                    affected.add(batch.getId());
                }
            }
        }
    }

    private static void addByProduct(Map<String, List<FinishedGoodsBatch>> byProduct, FinishedGoodsBatch batch) {
        if (hasText(batch.getProductTypeId())) {
            byProduct.computeIfAbsent(batch.getProductTypeId(), ignored -> new ArrayList<>()).add(batch);
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    record Child(FinishedGoodsBatch batch, String transferNumber) { }
    record Result(Collection<Child> children, Set<String> affected, TransferTrace summary) { }

    private static class Documents {
        private final Set<String> linked = new HashSet<>();
        private final Set<String> possible = new HashSet<>();
        private final Set<String> reversed = new HashSet<>();
        private final Set<String> shipped = new HashSet<>();
        private final Set<String> received = new HashSet<>();
        private final Set<String> unresolved = new HashSet<>();
        private final Set<String> cancelled = new HashSet<>();
        private final Set<String> rejected = new HashSet<>();

        void withoutChild(InternalTransferItem item) {
            var transfer = item.getTransfer();
            switch (transfer.getStatus()) {
                case SHIPPED -> shipped.add(transfer.getId());
                case RECEIVED -> received.add(transfer.getId());
                default -> unresolved.add(transfer.getId());
            }
        }
    }
}
