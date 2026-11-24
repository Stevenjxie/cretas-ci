package com.cretas.aims.service.bom;

import com.cretas.aims.dto.workflow.WorkflowBomSyncPreflightResponse;
import com.cretas.aims.entity.ProductProcessWorkflowRevision;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.bom.BomRecipeItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class WorkflowBomSynchronizationService {

    private final BomRecipeRepository recipeRepository;
    private final BomRecipeItemRepository itemRepository;
    private final BomWorkflowRevisionService revisionService;
    private final BomRecipeService recipeService;

    @Transactional(readOnly = true)
    public WorkflowBomSyncPreflightResponse preflight(String factoryId, String productTypeId) {
        return preflight(factoryId, productTypeId, null);
    }

    @Transactional(readOnly = true)
    public WorkflowBomSyncPreflightResponse preflight(
            String factoryId,
            String productTypeId,
            ProductProcessWorkflowRevision requestedTarget) {
        String mainOutputProductTypeId = requestedTarget == null
                ? productTypeId
                : revisionService.resolveMainOutputProductTypeId(factoryId, requestedTarget);
        if (requestedTarget != null) {
            // Check the current canvas lineage before lookup by the incoming main SKU.
            // Replacing that SKU must not take the first-publish projection path.
            List<WorkflowBomSyncPreflightResponse.SyncIssue> removedOutputs =
                    revisionService.findRemovedPublishedBomOutputs(factoryId, requestedTarget).stream()
                            .map(id -> removedOutput(factoryId, id)).toList();
            if (!removedOutputs.isEmpty()) {
                return WorkflowBomSyncPreflightResponse.builder()
                        .classification(WorkflowBomSyncPreflightResponse.Classification.CONFLICT)
                        .targetWorkflowRevisionId(requestedTarget.getId())
                        .conflicts(removedOutputs)
                        .canCompleteAutomatically(false)
                        .build();
            }
        }
        BomRecipe active = recipeRepository
                .findByFactoryIdAndProductTypeIdAndIsCurrentTrueAndStatus(
                        factoryId, mainOutputProductTypeId, BomRecipe.Status.ACTIVE)
                .orElse(null);
        if (active == null) {
            List<WorkflowBomSyncPreflightResponse.SyncIssue> draftIssues = requestedTarget == null ? List.of()
                    : recipeRepository.findByFactoryIdAndProductTypeIdOrderByVersionDesc(
                                    factoryId, mainOutputProductTypeId).stream()
                            .filter(recipe -> recipe.getStatus() == BomRecipe.Status.DRAFT)
                            .findFirst()
                            .map(recipe -> recipeService.findRetainedCostIssues(factoryId, recipe, requestedTarget.getId()))
                            .orElseGet(List::of);
            // 2026-08-07 阶段 3-3: 没有生效 BOM 不再拦发布 —— 同步时会从画布定义投影出一份
            // (见 BomRecipeServiceImpl#projectActiveBomFromRevision)。
            //
            // ⛔ 这里必须跟着改, 不能只改 synchronize: 一个规则两处承载, 只改一处的结果是
            //    「后端能同步了但前端仍被 preflight 挡住」—— 用户看到的还是老样子。
            //    canCompleteAutomatically=true 是关键: workflowPublishGate 只放行
            //    classification ∈ {READY, AUTO_MIGRATABLE} 且该标志为 true 的情况。
            return WorkflowBomSyncPreflightResponse.builder()
                    .classification(draftIssues.isEmpty()
                            ? WorkflowBomSyncPreflightResponse.Classification.AUTO_MIGRATABLE
                            : WorkflowBomSyncPreflightResponse.Classification.USER_INPUT_REQUIRED)
                    .targetWorkflowRevisionId(
                            requestedTarget == null ? null : requestedTarget.getId())
                    .missingItems(draftIssues)
                    .conflicts(draftIssues)
                    .canCompleteAutomatically(draftIssues.isEmpty())
                    .build();
        }

        ProductProcessWorkflowRevision target = requestedTarget == null
                ? revisionService.findNewerCompatibleDraft(factoryId, active).orElse(null)
                : requestedTarget;
        if (target == null) {
            revisionService.resolvePinnedGraph(factoryId, active);
            return WorkflowBomSyncPreflightResponse.builder()
                    .classification(WorkflowBomSyncPreflightResponse.Classification.READY)
                    .activeBomVersion(active.getVersion())
                    .activeBomWorkflowRevisionId(active.getWorkflowRevisionId())
                    .targetWorkflowRevisionId(active.getWorkflowRevisionId())
                    .preservedItems(familyItems(factoryId, active).stream()
                            .map(BomRecipeItem::getMaterialName)
                            .filter(Objects::nonNull).distinct().toList())
                    .canCompleteAutomatically(true)
                    .build();
        }
        // 🔴 2026-08-08 移除:这里曾按 workflow **记录 id** 相等来判「同一工艺版本线」,
        // 不等就直接 CONFLICT + canCompleteAutomatically=false。
        //
        // 它挡死的是最普通的维护动作:改画布(改辅料克数 / 加副产)时,saveDraft 会**按设计**
        // 分叉出一条新的 workflow 记录(definitionVersion +1,真机实测 154 → 157),
        // 而生效 BOM 仍钉着旧记录 → 从第二次编辑起,发布必然撞这条闸。UI 提供的补救
        // 「生效该草稿」也解不开(activate 不重钉 workflowId,实测 activeBomVersion 1→2 而
        // activeBomWorkflowRevisionId 仍是 264)。结果:配方一旦生效过,就再也改不动。
        //
        // 而这里根本不需要这条闸:
        //  1. active 是用 resolveMainOutputProductTypeId(target) 反查出来的,与 target
        //     天然同厂同产品 —— 走到这里的「workflowId 不等」只可能是版本分叉,不存在"张冠李戴";
        //  2. 下面那台迁移引擎按**产出 productTypeId + 投入槽位**做映射,全程不引用 workflowId,
        //     并且自带三态定级:能映射→AUTO_MIGRATABLE / 有料对不上→USER_INPUT_REQUIRED /
        //     产出被删→CONFLICT(BOM_FAMILY_OUTPUT_REMOVED)。真正的安全网在它那里,
        //     这条闸只是把它挡在门外,让本可自动完成的迁移变成死路。
        if (Objects.equals(active.getWorkflowRevisionId(), target.getId())
                && Objects.equals(active.getWorkflowRevisionHash(), target.getRevisionHash())) {
            try {
                revisionService.requireActiveBomPinsRevision(
                        factoryId, productTypeId, target);
            } catch (BusinessException error) {
                return WorkflowBomSyncPreflightResponse.builder()
                        .classification(WorkflowBomSyncPreflightResponse.Classification.CONFLICT)
                        .activeBomVersion(active.getVersion())
                        .activeBomWorkflowRevisionId(active.getWorkflowRevisionId())
                        .targetWorkflowRevisionId(target.getId())
                        .conflicts(List.of(issue(
                                error.getErrorCode() == null
                                        ? "WORKFLOW_ACTIVE_BOM_FAMILY_INCOMPLETE"
                                        : error.getErrorCode(),
                                null, null, null, "bomFamily",
                                error.getMessage(),
                                error.getActionHint() == null
                                        ? ErrorMessages.text("bom.syncUnavailableHint")
                                        : error.getActionHint())))
                        .canCompleteAutomatically(false)
                        .build();
            }
            return WorkflowBomSyncPreflightResponse.builder()
                    .classification(WorkflowBomSyncPreflightResponse.Classification.READY)
                    .activeBomVersion(active.getVersion())
                    .activeBomWorkflowRevisionId(active.getWorkflowRevisionId())
                    .targetWorkflowRevisionId(target.getId())
                    .preservedItems(familyItems(factoryId, active).stream()
                            .map(BomRecipeItem::getMaterialName)
                            .filter(Objects::nonNull).distinct().toList())
                    .canCompleteAutomatically(true)
                    .build();
        }

        List<BomRecipe> family = familyRecipes(factoryId, active);
        List<BomRecipeItem> items = familyItems(family);
        List<WorkflowBomSyncPreflightResponse.AutomaticMapping> mappings = new ArrayList<>();
        List<WorkflowBomSyncPreflightResponse.SyncIssue> missing = new ArrayList<>();
        List<WorkflowBomSyncPreflightResponse.SyncIssue> conflicts = new ArrayList<>();
        List<BomWorkflowRevisionService.TerminalOutput> outputs =
                revisionService.resolveTerminalOutputsForRevision(factoryId, target);
        Map<String, BomRecipe> familyByProduct = new LinkedHashMap<>();
        for (BomRecipe member : family) {
            familyByProduct.put(member.getProductTypeId(), member);
        }
        Set<String> targetOutputProductIds = outputs.stream()
                .map(BomWorkflowRevisionService.TerminalOutput::productTypeId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        for (BomRecipe member : family) {
            if (!targetOutputProductIds.contains(member.getProductTypeId())) {
                conflicts.add(removedOutput(factoryId, member.getProductTypeId()));
            }
        }
        if (conflicts.isEmpty()) {
            for (var issue : recipeService.findRetainedCostIssues(factoryId, active, target.getId())) {
                if (requiresSeasoningInput(issue)) {
                    missing.add(issue);
                } else {
                    conflicts.add(issue);
                }
            }
        }
        Map<String, String> targetTerminalByRecipeId = new LinkedHashMap<>();
        Map<String, BomWorkflowRevisionService.InputSlot> representativeSlots =
                new LinkedHashMap<>();
        Map<String, LinkedHashSet<BomRecipe>> targetsBySlot = new LinkedHashMap<>();
        for (BomWorkflowRevisionService.TerminalOutput output : outputs) {
            BomRecipe member = familyByProduct.get(output.productTypeId());
            if (member == null) {
                String productName = revisionService.outputProductLabel(factoryId, output.productTypeId());
                missing.add(issue(
                        "BOM_FAMILY_OUTPUTS_INCOMPLETE",
                        null, productName, output.producerProcessNodeId(),
                        "bomFamily",
                        ErrorMessages.text("bom.outputMissing", "product", productName),
                        ErrorMessages.text("bom.outputMissingHint")));
                continue;
            }
            targetTerminalByRecipeId.put(member.getId(), output.terminalNodeId());
            BomWorkflowRevisionService.WorkflowBinding binding =
                    revisionService.resolveExactBinding(factoryId, member, target.getId());
            for (BomWorkflowRevisionService.InputSlot slot :
                    BomWorkflowRevisionService.resolveInputSlots(binding.graph())) {
                String slotKey = slotKey(slot);
                representativeSlots.putIfAbsent(slotKey, slot);
                targetsBySlot.computeIfAbsent(slotKey, ignored -> new LinkedHashSet<>())
                        .add(member);
            }
        }
        BomRecipe main = outputs.stream()
                .filter(output -> output.outputRole() == BomRecipe.OutputRole.MAIN)
                .map(output -> familyByProduct.get(output.productTypeId()))
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(active);
        List<TargetSlotProfile> profiles = new ArrayList<>();
        for (Map.Entry<String, BomWorkflowRevisionService.InputSlot> entry :
                representativeSlots.entrySet()) {
            List<BomRecipe> targets = targetsBySlot.get(entry.getKey()).stream()
                    .sorted(Comparator.comparing(
                            member -> targetTerminalByRecipeId.get(member.getId())))
                    .toList();
            String costScope = targets.size() == outputs.size()
                    ? "SHARED"
                    : targets.size() == 1 ? "OUTPUT_EXCLUSIVE" : "OUTPUT_GROUP";
            BomRecipe owner = "SHARED".equals(costScope) ? main : targets.getFirst();
            String costScopeKey = BomWorkflowRevisionService.canonicalCostScopeKey(
                    targets.stream()
                            .map(member -> targetTerminalByRecipeId.get(member.getId()))
                            .toList());
            profiles.add(new TargetSlotProfile(
                    entry.getValue(), owner, costScope, costScopeKey));
        }
        Map<String, Long> profileMultiplicity = profiles.stream()
                .collect(Collectors.groupingBy(
                        profile -> profile.owner().getId() + "\u0000"
                                + profile.slot().materialTypeId(),
                        LinkedHashMap::new,
                        Collectors.counting()));
        for (TargetSlotProfile profile : profiles) {
            BomWorkflowRevisionService.InputSlot slot = profile.slot();
            String profileMaterialKey = profile.owner().getId() + "\u0000"
                    + slot.materialTypeId();
            if (slot.materialTypeId() == null
                    || profileMultiplicity.getOrDefault(profileMaterialKey, 0L) != 1L) {
                conflicts.add(issue(
                        "BOM_WORKFLOW_UPGRADE_SLOT_AMBIGUOUS",
                        slot.materialTypeId(), null, slot.processNodeId(),
                        "workflowInputPortId",
                        ErrorMessages.text("bom.syncSlotAmbiguous"),
                        ErrorMessages.text("bom.syncSlotAmbiguousHint")));
                continue;
            }
            List<BomRecipeItem> matches = items.stream()
                    .filter(item -> !"PACKAGING".equalsIgnoreCase(item.getMaterialCategory())
                            || matchesSlot(item, slot))
                    .filter(item -> Objects.equals(item.getRecipeId(), profile.owner().getId()))
                    .filter(item -> Objects.equals(item.getMaterialTypeId(), slot.materialTypeId()))
                    .toList();
            if (matches.size() > 1) {
                conflicts.add(issue(
                        "BOM_WORKFLOW_UPGRADE_MATERIAL_AMBIGUOUS",
                        slot.materialTypeId(), null, slot.processNodeId(), "materialTypeId",
                        ErrorMessages.text("bom.syncMaterialAmbiguous"),
                        ErrorMessages.text("bom.syncMaterialAmbiguousHint")));
                continue;
            }
            if (matches.isEmpty()) {
                missing.add(issue(
                        "BOM_WORKFLOW_INPUT_ITEM_MISSING",
                        slot.materialTypeId(), null, slot.processNodeId(), "materialTypeId",
                        ErrorMessages.text("bom.syncInputMissing"),
                        ErrorMessages.text("bom.syncInputMissingHint")));
                continue;
            }
            BomRecipeItem item = matches.getFirst();
            if (!BomWorkflowRevisionService.unitsCompatible(item.getUnit(), slot.unit())) {
                conflicts.add(issue(
                        "BOM_WORKFLOW_UPGRADE_UNIT_INCOMPATIBLE",
                        item.getMaterialTypeId(), item.getMaterialName(), slot.processNodeId(), "unit",
                        ErrorMessages.text("bom.syncUnitIncompatible"),
                        ErrorMessages.text("bom.syncUnitIncompatibleHint")));
                continue;
            }
            mappings.add(WorkflowBomSyncPreflightResponse.AutomaticMapping.builder()
                    .materialTypeId(item.getMaterialTypeId())
                    .materialName(item.getMaterialName())
                    .fromNodeId(item.getWorkflowMaterialNodeId())
                    .toNodeId(slot.materialNodeId())
                    .toProcessNodeId(slot.processNodeId())
                    .toInputPortId(slot.inputPortId())
                    .toEdgeId(slot.edgeId())
                    .ownerRecipeId(profile.owner().getId())
                    .costScope(profile.costScope())
                    .costScopeKey(profile.costScopeKey())
                    .build());
        }

        // 🔴 2026-09-02 LIUSHANMEN 死锁: 四个单成品 BOM 各自一个 family, 改成一张联产图后
        //    这里永远报「终端缺少生效 BOM」, 而草稿激活又要求工艺已启用 —— 谁也不能先走。
        //    出路: 只要有一个钉在目标修订上的 DRAFT family 覆盖了全部终端, 就当它是要收编的那份,
        //    发布时由 synchronizeForPublish 整体激活(publishingWorkflowId 让 lineage 闸放行)。
        String adoptableDraftRecipeId = null;
        // 只要缺的是「终端没有生效 BOM」且没有冲突, 就找可收编的草稿 family; 收编成立时旧 family 上的
        // 其它缺项(它的行怎么映射到新端口)一并作废 —— 那些行不会被迁移, 迁移结果就是这个 DRAFT family 本身。
        // A prepared target-revision draft also resolves a newly-added input.
        // Looking only at the old ACTIVE recipe would otherwise make an upgrade
        // impossible even after the operator completed the new draft's BOM.
        if (conflicts.isEmpty()
                && missing.stream().anyMatch(item -> "BOM_FAMILY_OUTPUTS_INCOMPLETE".equals(item.getCode())
                        || "BOM_WORKFLOW_INPUT_ITEM_MISSING".equals(item.getCode())
                        || requiresSeasoningInput(item))) {
            List<String> adoptable = findAdoptableDraftFamilies(
                    factoryId, target, active.getProductTypeId(), targetOutputProductIds);
            if (adoptable.size() > 1) {
                // 终审 #509: 两个都合格时 ⛔ 不按 OrderByProductTypeIdAsc 静默择一 —— 报冲突让人选
                conflicts.add(issue(
                        "BOM_FAMILY_ADOPTION_AMBIGUOUS",
                        null, null, null,
                        "bomFamily",
                        ErrorMessages.text("bom.syncDraftAmbiguous", "count", String.valueOf(adoptable.size())),
                        ErrorMessages.text("bom.syncDraftAmbiguousHint")));
            } else if (adoptable.size() == 1) {
                adoptableDraftRecipeId = adoptable.getFirst();
                missing.clear();
            }
        }
        WorkflowBomSyncPreflightResponse.Classification classification =
                !conflicts.isEmpty()
                        ? WorkflowBomSyncPreflightResponse.Classification.CONFLICT
                        : !missing.isEmpty()
                        ? WorkflowBomSyncPreflightResponse.Classification.USER_INPUT_REQUIRED
                        : WorkflowBomSyncPreflightResponse.Classification.AUTO_MIGRATABLE;
        return WorkflowBomSyncPreflightResponse.builder()
                .classification(classification)
                .activeBomVersion(active.getVersion())
                .syncDraftVersion(recipeRepository.findMaxVersion(
                        factoryId, mainOutputProductTypeId) + 1)
                .activeBomWorkflowRevisionId(active.getWorkflowRevisionId())
                .targetWorkflowRevisionId(target.getId())
                .preservedItems(items.stream().map(BomRecipeItem::getMaterialName)
                        .filter(Objects::nonNull).toList())
                .automaticMappings(mappings)
                .missingItems(missing)
                // Keep the original missingItems contract for existing clients.
                .conflicts(classification == WorkflowBomSyncPreflightResponse.Classification.USER_INPUT_REQUIRED
                        ? missing : conflicts)
                .canCompleteAutomatically(classification
                        == WorkflowBomSyncPreflightResponse.Classification.AUTO_MIGRATABLE)
                .adoptableDraftRecipeId(adoptableDraftRecipeId)
                .build();
    }

    private WorkflowBomSyncPreflightResponse.SyncIssue removedOutput(String factoryId, String productTypeId) {
        String productName = revisionService.outputProductLabel(factoryId, productTypeId);
        return issue("BOM_FAMILY_OUTPUT_REMOVED", null, productName, null, "bomFamily",
                ErrorMessages.text("bom.outputRemoved", "product", productName),
                ErrorMessages.text("bom.restoreRemovedOutputHint"));
    }

    private boolean matchesSlot(BomRecipeItem item, BomWorkflowRevisionService.InputSlot slot) {
        return slot.materialNodeId().equals(item.getWorkflowMaterialNodeId())
                && slot.inputPortId().equals(item.getWorkflowInputPortId())
                && slot.edgeId().equals(item.getWorkflowEdgeId());
    }

    private boolean requiresSeasoningInput(WorkflowBomSyncPreflightResponse.SyncIssue issue) {
        return "BOM_SEASONING_PROCESS_INVALID".equals(issue.getCode())
                || "BOM_SUBSTITUTE_CYCLE".equals(issue.getCode());
    }

    private List<BomRecipe> familyRecipes(String factoryId, BomRecipe active) {
        return active.getBomFamilyId() == null
                ? List.of(active)
                : recipeRepository.findByFactoryIdAndBomFamilyIdAndStatusOrderByProductTypeIdAsc(
                        factoryId, active.getBomFamilyId(), BomRecipe.Status.ACTIVE);
    }

    private List<BomRecipeItem> familyItems(String factoryId, BomRecipe active) {
        return familyItems(familyRecipes(factoryId, active));
    }

    private List<BomRecipeItem> familyItems(List<BomRecipe> family) {
        return family.stream()
                .flatMap(member -> itemRepository
                        .findByRecipeIdOrderBySortOrderAsc(member.getId()).stream())
                .toList();
    }

    private String slotKey(BomWorkflowRevisionService.InputSlot slot) {
        return slot.materialNodeId() + "\u0000"
                + slot.inputPortId() + "\u0000" + slot.edgeId();
    }

    private record TargetSlotProfile(
            BomWorkflowRevisionService.InputSlot slot,
            BomRecipe owner,
            String costScope,
            String costScopeKey) {
    }

    @Transactional
    public BomRecipe synchronizeForPublish(
            String factoryId,
            String productTypeId,
            ProductProcessWorkflowRevision targetRevision,
            Long operatorId) {
        // 收编: 钉在本修订上的完整 DRAFT family ⇒ 直接整体激活(带 publishingWorkflowId, 旧 lineage 闸放行),
        //       ⛔ 不再从旧 ACTIVE 克隆一份「同步草稿」—— 那会和收编的 family 撞出第二份草稿。
        WorkflowBomSyncPreflightResponse preflight = preflight(factoryId, productTypeId, targetRevision);
        preflight.getConflicts().stream()
                .filter(issue -> "BOM_FAMILY_OUTPUT_REMOVED".equals(issue.getCode()))
                .findFirst().ifPresent(issue -> {
                    throw new BusinessException(409, issue.getMessage())
                            .withCode("BOM_WORKFLOW_TARGET_OUTPUT_REMOVED")
                            .withHint(issue.getAction()).withHintTarget(issue.getField());
                });
        if (preflight.getAdoptableDraftRecipeId() != null) {
            return recipeService.activateRecipe(
                    factoryId, preflight.getAdoptableDraftRecipeId(), operatorId, targetRevision.getWorkflowId());
        }
        return recipeService.synchronizeActiveBomToWorkflowRevision(
                factoryId, productTypeId, targetRevision, operatorId);
    }

    /**
     * 钉在 {@code target} 上的 DRAFT 配方按 family 分组, 找出<b>每一个</b>产品集合 ⊇ 全部终端的 family,
     * 各返回其锚点产品那份(没有就第一份)的 id。空 = 真的缺员; 多于一个 = 调用方报冲突, ⛔ 不择一。
     */
    List<String> findAdoptableDraftFamilies(
            String factoryId,
            ProductProcessWorkflowRevision target,
            String anchorProductTypeId,
            Set<String> requiredProductTypeIds) {
        List<BomRecipe> drafts = recipeRepository
                .findByFactoryIdAndWorkflowRevisionIdAndStatusOrderByProductTypeIdAsc(
                        factoryId, target.getId(), BomRecipe.Status.DRAFT);
        Map<String, List<BomRecipe>> byFamily = new LinkedHashMap<>();
        for (BomRecipe draft : drafts) {
            if (draft.getBomFamilyId() == null || draft.getBomFamilyId().isBlank()) continue;
            byFamily.computeIfAbsent(draft.getBomFamilyId(), k -> new ArrayList<>()).add(draft);
        }
        List<String> hits = new ArrayList<>();
        for (List<BomRecipe> family : byFamily.values()) {
            Set<String> products = family.stream()
                    .map(BomRecipe::getProductTypeId)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (products.size() != family.size() || !products.equals(requiredProductTypeIds)) continue;
            String anchorId = family.stream()
                    .filter(d -> Objects.equals(d.getProductTypeId(), anchorProductTypeId))
                    .findFirst().orElse(family.getFirst()).getId();
            BomRecipe anchor = family.stream().filter(member -> anchorId.equals(member.getId())).findFirst().orElseThrow();
            if (!recipeService.findRetainedCostIssues(factoryId, anchor, target.getId()).isEmpty()) {
                continue;
            }
            try {
                recipeService.validateDraftForPublish(factoryId, anchorId, target);
                hits.add(anchorId);
            } catch (BusinessException invalidDraft) {
                // Keep the original missing-input/output result. A header-only
                // draft is not evidence that publication can complete.
            }
        }
        return hits;
    }

    private static WorkflowBomSyncPreflightResponse.SyncIssue issue(
            String code,
            String materialTypeId,
            String materialName,
            String processNodeId,
            String field,
            String message,
            String action) {
        return WorkflowBomSyncPreflightResponse.SyncIssue.builder()
                .code(code)
                .materialTypeId(materialTypeId)
                .materialName(materialName)
                .processNodeId(processNodeId)
                .field(field)
                .message(message)
                .action(action)
                .build();
    }
}
