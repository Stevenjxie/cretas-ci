package com.cretas.aims.service.bom;

import com.cretas.aims.dto.ProductProcessWorkflowDTO;
import com.cretas.aims.dto.bom.BomWorkflowRevisionPinRequest;
import com.cretas.aims.dto.workflow.WorkflowRevisionCandidateDTO;
import com.cretas.aims.entity.ProductProcessWorkflow;
import com.cretas.aims.entity.ProductProcessWorkflowActivation;
import com.cretas.aims.dto.bom.CreateBomRecipeRequest;
import com.cretas.aims.entity.ProductProcessWorkflowRevision;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.ProductProcessWorkflowActivationRepository;
import com.cretas.aims.repository.ProductProcessWorkflowRepository;
import com.cretas.aims.repository.ProductProcessWorkflowRevisionRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.service.validation.ProductProcessWorkflowCatalogValidator;
import com.cretas.aims.service.validation.ProductProcessWorkflowValidator;
import com.cretas.aims.service.workflow.PinnedWorkflowGraph;
import com.cretas.aims.service.workflow.WorkflowRevisionSnapshotService;
import com.cretas.aims.service.workflow.WorkflowActualIoSemantics;
import com.cretas.aims.service.workflow.WorkflowByproductNodes;
import com.cretas.aims.service.workflow.WorkflowControlledReturnEdges;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.LockTimeoutException;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.PessimisticLockException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Stable Workflow revision selection and exact target-SKU graph slicing for BOM drafts. */
@Service
@RequiredArgsConstructor
public class BomWorkflowRevisionService {

    private static final Set<String> OUTPUT_ROLES = Set.of("MAIN", "CO_PRODUCT", "BY_PRODUCT");

    private final BomRecipeRepository recipeRepository;
    private final ProductProcessWorkflowRepository workflowRepository;
    private final ProductProcessWorkflowRevisionRepository revisionRepository;
    private final ProductProcessWorkflowActivationRepository activationRepository;
    private final ProductProcessWorkflowValidator validator;
    private final ProductProcessWorkflowCatalogValidator catalogValidator;
    private final WorkflowRevisionSnapshotService revisionSnapshotService;
    private final ObjectMapper objectMapper;
    private final ProductTypeRepository productTypeRepository;

    @PersistenceContext
    private EntityManager entityManager;

    /**
     * The BOM recipe version that was pinned to the revisions of one Workflow row, i.e. the recipe a
     * historical Workflow version was actually built with. Empty when nothing was ever pinned to it:
     * callers must say so instead of falling back to today's recipe (a traceability view must never
     * show the current recipe as history). The newest such recipe version wins.
     */
    @Transactional(readOnly = true)
    public Optional<BomRecipe> findRecipePinnedToWorkflow(String factoryId, String productTypeId, Long workflowId) {
        if (workflowId == null || workflowRepository.findByIdAndFactoryId(workflowId, factoryId).isEmpty()) {
            return Optional.empty();
        }
        List<Long> revisionIds = revisionRepository.findByFactoryIdAndWorkflowId(factoryId, workflowId).stream()
                .map(ProductProcessWorkflowRevision::getId).toList();
        if (revisionIds.isEmpty()) return Optional.empty();
        Optional<BomRecipe> recipe = recipeRepository
                .findByFactoryIdAndProductTypeIdAndWorkflowRevisionIdInOrderByVersionDesc(
                        factoryId, productTypeId, revisionIds).stream()
                // 草稿从没生效过, 不是这个历史版本「当时用的」配方: prod 实测 v1 上挂着一份在 v2 发布前建的草稿 v2,
                // 取最新版会把它当成 v1 的配方 (带着后来才加的辅料)。只认生效过的 (ACTIVE / ARCHIVED)。
                .filter(item -> item.getStatus() != BomRecipe.Status.DRAFT)
                .findFirst();
        recipe.ifPresent(found -> found.getItems().size());
        return recipe;
    }

    @Transactional(readOnly = true)
    public List<WorkflowRevisionCandidateDTO> listCompatible(String factoryId, String recipeId) {
        BomRecipe recipe = requireRecipe(factoryId, recipeId);
        Optional<ProductProcessWorkflowActivation> activation = activationRepository
                .findByFactoryIdAndProductTypeId(factoryId, recipe.getProductTypeId())
                .filter(row -> Boolean.TRUE.equals(row.getEnabled()));

        List<WorkflowRevisionCandidateDTO> result = new ArrayList<>();
        Set<String> represented = new HashSet<>();
        for (ProductProcessWorkflowRevision revision : revisionRepository.findCurrentFactoryDraftRevisions(factoryId)) {
            represented.add(revision.getWorkflowId() + ":" + revision.getRevisionHash());
            result.add(toCandidate(revision, recipe.getProductTypeId(), activation));
        }
        if (recipe.getWorkflowRevisionId() != null) {
            revisionRepository.findByIdAndFactoryId(recipe.getWorkflowRevisionId(), factoryId)
                    .filter(revision -> represented.add(revision.getWorkflowId() + ":" + revision.getRevisionHash()))
                    .ifPresent(revision -> result.add(toCandidate(revision, recipe.getProductTypeId(), activation)));
        }

        // Existing deployments have published/draft rows created before the revision table. Expose them
        // read-only without a data backfill; an explicit user pin captures the immutable revision atomically.
        for (ProductProcessWorkflow workflow : workflowRepository
                .findByFactoryIdAndProductTypeIdOrderByDefinitionVersionDesc(factoryId, recipe.getProductTypeId())) {
            String hash = revisionSnapshotService.hash(workflow);
            if (represented.add(workflow.getId() + ":" + hash)) {
                result.add(toLegacyCandidate(workflow, hash, recipe.getProductTypeId(), activation));
            }
        }

        result.sort(Comparator
                .comparing(WorkflowRevisionCandidateDTO::isCompatible).reversed()
                .thenComparing(Comparator.comparing(
                        (WorkflowRevisionCandidateDTO row) -> "DRAFT".equals(row.getStatus())).reversed())
                .thenComparing(WorkflowRevisionCandidateDTO::getSavedAt,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(WorkflowRevisionCandidateDTO::getDefinitionVersion,
                        Comparator.nullsLast(Comparator.reverseOrder())));
        result.stream().filter(WorkflowRevisionCandidateDTO::isCompatible).findFirst()
                .ifPresent(candidate -> candidate.setRecommended(true));
        return result;
    }

    /**
     * Resolve exactly one current, saved, structurally complete Workflow DRAFT for a new BOM.
     * The factory-wide search is intentional: a Workflow owner can be an upstream material while
     * the target BOM belongs to any terminal output SKU.
     */
    @Transactional
    public WorkflowBinding autoBindUniqueDraft(String factoryId, BomRecipe recipe) {
        if (!factoryId.equals(recipe.getFactoryId()) || recipe.getStatus() != BomRecipe.Status.DRAFT) {
            throw invalid(409, ErrorMessages.text("bom.currentActiveOnly"), "BOM_WORKFLOW_AUTO_BIND_READ_ONLY");
        }
        List<WorkflowBinding> matches = new ArrayList<>();
        List<BusinessException> targetFailures = new ArrayList<>();
        for (ProductProcessWorkflowRevision storedRevision :
                revisionRepository.findCurrentFactoryDraftRevisions(factoryId)) {
            ProductProcessWorkflowRevision revision =
                    repairCurrentDraftRevisionIfNeeded(factoryId, storedRevision);
            try {
                matches.add(binding(revision, recipe.getProductTypeId()));
            } catch (BusinessException error) {
                // Incompatible revisions are not candidates; ambiguity is evaluated after the full scan.
                if (containsFinishedSku(revision, recipe.getProductTypeId())) {
                    targetFailures.add(error);
                }
            }
        }
        if (matches.isEmpty()) {
            if (targetFailures.size() == 1) {
                throw targetFailures.getFirst();
            }
            throw invalid(409,
                    ErrorMessages.text("bom.draftNotFound"),
                    "BOM_WORKFLOW_DRAFT_NOT_FOUND").withHint(ErrorMessages.text("bom.terminalMissingHint"));
        }
        Long activeBomWorkflowId = recipeRepository
                .findByFactoryIdAndProductTypeIdAndIsCurrentTrueAndStatus(
                        factoryId, recipe.getProductTypeId(), BomRecipe.Status.ACTIVE)
                .map(BomRecipe::getWorkflowId)
                .orElse(null);
        Optional<ProductProcessWorkflowActivation> enabledActivation = activationRepository
                .findByFactoryIdAndProductTypeId(factoryId, recipe.getProductTypeId())
                .filter(row -> Boolean.TRUE.equals(row.getEnabled()));
        WorkflowBinding authoritative = uniqueLineageBinding(
                matches, activeBomWorkflowId);
        if (authoritative == null) {
            authoritative = uniqueLineageBinding(
                    matches,
                    enabledActivation.map(ProductProcessWorkflowActivation::getActiveWorkflowId)
                            .orElse(null));
        }
        if (authoritative != null) {
            applyBinding(recipe, authoritative);
            recipeRepository.saveAndFlush(recipe);
            return authoritative;
        }
        if (matches.size() > 1) {
            String versions = matches.stream()
                    .map(match -> "v" + match.revision().getDefinitionVersion())
                    .collect(Collectors.joining(", "));
            throw invalid(409,
                    ErrorMessages.text("bom.draftAmbiguous"),
                    "BOM_WORKFLOW_DRAFT_AMBIGUOUS")
                    .withHint(ErrorMessages.text("bom.draftAmbiguousHint", "versions", versions))
                    .withHintTarget("workflow");
        }
        WorkflowBinding match = matches.getFirst();
        applyBinding(recipe, match);
        recipeRepository.saveAndFlush(recipe);
        return match;
    }

    private WorkflowBinding uniqueLineageBinding(
            List<WorkflowBinding> matches,
            Long workflowId) {
        if (workflowId == null) return null;
        List<WorkflowBinding> lineageMatches = matches.stream()
                .filter(match -> Objects.equals(workflowId, match.revision().getWorkflowId()))
                .toList();
        if (lineageMatches.size() > 1) {
            throw invalid(409,
                    ErrorMessages.text("bom.draftAuthorityConflict"),
                    "BOM_WORKFLOW_AUTHORITY_CONFLICT")
                    .withHint(ErrorMessages.text("bom.draftAuthorityConflictHint"))
                    .withHintTarget("workflow");
        }
        return lineageMatches.stream().findFirst().orElse(null);
    }

    /**
     * A historical rollout could leave a mutable draft pointing at a stale/corrupt
     * revision identity. Never rewrite that immutable row: recapture the current
     * draft content and move only the draft pointer to the new valid revision.
     */
    @Transactional
    public ProductProcessWorkflowRevision repairCurrentDraftRevisionIfNeeded(
            String factoryId, ProductProcessWorkflowRevision revision) {
        if (Objects.equals(revision.getRevisionHash(), revisionSnapshotService.hash(revision))) {
            return revision;
        }
        ProductProcessWorkflow workflow = workflowRepository
                .findByIdAndFactoryId(revision.getWorkflowId(), factoryId)
                .filter(candidate -> candidate.getStatus() == ProductProcessWorkflow.Status.DRAFT)
                .filter(candidate -> Objects.equals(candidate.getCurrentRevisionId(), revision.getId()))
                .orElseThrow(() -> invalid(
                        409,
                        ErrorMessages.text("bom.damagedVersionNotCurrent"),
                        "BOM_WORKFLOW_REVISION_HASH_INVALID").withHint(ErrorMessages.text("bom.versionSupportHint")));
        ProductProcessWorkflowRevision repaired;
        String workflowHash = revisionSnapshotService.hash(workflow);
        if (Objects.equals(workflowHash, revision.getRevisionHash())) {
            boolean referenced = java.util.Arrays.stream(BomRecipe.Status.values())
                    .anyMatch(status -> !recipeRepository
                            .findByFactoryIdAndWorkflowRevisionIdAndStatusOrderByProductTypeIdAsc(
                                    factoryId, revision.getId(), status)
                            .isEmpty());
            if (referenced) {
                throw invalid(409,
                        ErrorMessages.text("bom.pinnedVersionDamaged"),
                        "BOM_WORKFLOW_REVISION_HASH_INVALID").withHint(ErrorMessages.text("bom.versionSupportHint"));
            }
            // This row never represented its advertised hash and has no consumer.
            // Repair the invalid DRAFT snapshot in place without touching history.
            revision.setProductTypeId(workflow.getProductTypeId());
            revision.setDefinitionVersion(workflow.getDefinitionVersion());
            revision.setSchemaVersion(workflow.getSchemaVersion());
            revision.setNodesJson(workflow.getNodesJson());
            revision.setEdgesJson(workflow.getEdgesJson());
            revision.setViewportJson(workflow.getViewportJson());
            ProductProcessWorkflowDTO repairedDefinition =
                    revisionSnapshotService.definition(revision);
            revision.setProcessCount((int) repairedDefinition.getNodes().stream()
                    .filter(node -> "PROCESS".equals(node.getKind()))
                    .count());
            try {
                validator.validateStructureComplete(repairedDefinition);
                revision.setStructurallyComplete(true);
                revision.setValidationMessage(null);
            } catch (BusinessException error) {
                revision.setStructurallyComplete(false);
                revision.setValidationMessage(error.getMessage());
            }
            repaired = revisionRepository.saveAndFlush(revision);
        } else {
            repaired = revisionSnapshotService.capture(workflow);
        }
        if (!Objects.equals(repaired.getRevisionHash(), revisionSnapshotService.hash(repaired))) {
            throw invalid(409, ErrorMessages.text("bom.recapturedVersionDamaged"),
                    "BOM_WORKFLOW_REVISION_HASH_INVALID").withHint(ErrorMessages.text("bom.versionSupportHint"));
        }
        workflow.setCurrentRevisionId(repaired.getId());
        workflow.setCurrentRevisionHash(repaired.getRevisionHash());
        workflowRepository.saveAndFlush(workflow);
        return repaired;
    }

    private boolean containsFinishedSku(
            ProductProcessWorkflowRevision revision,
            String productTypeId) {
        try {
            return revisionSnapshotService.definition(revision).getNodes().stream()
                    .filter(node -> "FINISHED_GOOD".equals(node.getKind()))
                    .anyMatch(node -> productTypeId.equals(string(node.getData(), "skuId")));
        } catch (BusinessException invalidRevision) {
            return false;
        }
    }

    @Transactional
    public WorkflowBinding bindExactRevision(String factoryId, BomRecipe recipe, Long revisionId) {
        ProductProcessWorkflowRevision revision = revisionRepository.findByIdAndFactoryId(revisionId, factoryId)
                .orElseThrow(() -> invalid(409, ErrorMessages.text("bom.pinnedVersionMissing"),
                        "BOM_WORKFLOW_REVISION_NOT_FOUND").withHint(ErrorMessages.text("bom.refreshVersionHint")));
        WorkflowBinding match = binding(revision, recipe.getProductTypeId());
        applyBinding(recipe, match);
        recipeRepository.saveAndFlush(recipe);
        return match;
    }

    @Transactional(readOnly = true)
    public WorkflowBinding resolveExactBinding(
            String factoryId, BomRecipe recipe, Long revisionId) {
        if (!factoryId.equals(recipe.getFactoryId())) {
            throw invalid(404, "BOM 不存在于当前工厂", "BOM_WORKFLOW_RECIPE_NOT_FOUND");
        }
        ProductProcessWorkflowRevision revision = revisionRepository
                .findByIdAndFactoryId(revisionId, factoryId)
                .orElseThrow(() -> invalid(409,
                        ErrorMessages.text("bom.targetVersionMissing"),
                        "BOM_WORKFLOW_REVISION_NOT_FOUND").withHint(ErrorMessages.text("bom.refreshVersionHint")));
        return binding(revision, recipe.getProductTypeId());
    }

    @Transactional
    public void requireCurrentSeasoningRepairRevision(String factoryId, Long revisionId, String revisionHash) {
        if (revisionId == null || revisionHash == null || revisionHash.isBlank()) {
            throw staleSeasoningRepair();
        }
        ProductProcessWorkflowRevision requested = revisionRepository.findByIdAndFactoryId(revisionId, factoryId)
                .orElseThrow(BomWorkflowRevisionService::staleSeasoningRepair);
        String ownerProduct = requested.getProductTypeId();
        // Workflow writes lock the canvas owner first, while BOM writes may lock multiple
        // SKUs in ID order. Fail immediately on a busy product to avoid waiting across those orders.
        Set<String> productIds = new java.util.TreeSet<>();
        productIds.add(ownerProduct);
        resolveTerminalOutputsForRevision(factoryId, requested).stream()
                .map(TerminalOutput::productTypeId).forEach(productIds::add);
        for (String productId : List.copyOf(productIds)) {
            for (BomRecipe.Status status : List.of(BomRecipe.Status.DRAFT, BomRecipe.Status.ACTIVE)) {
                recipeRepository.findIdsByFactoryIdAndProductTypeIdAndStatus(factoryId, productId, status).stream()
                        .flatMap(recipeId -> recipeRepository.findFamilyProductTypeIds(factoryId, recipeId).stream())
                        .filter(Objects::nonNull)
                        .forEach(productIds::add);
            }
        }
        try {
            for (String productId : productIds) {
                var product = productTypeRepository.findByIdAndFactoryId(productId, factoryId)
                        .orElseThrow(BomWorkflowRevisionService::staleSeasoningRepair);
                entityManager.refresh(product, LockModeType.PESSIMISTIC_WRITE, Map.of("jakarta.persistence.lock.timeout", 0));
            }
        } catch (PessimisticLockException | LockTimeoutException busy) {
            throw staleSeasoningRepair();
        }
        workflowRepository.findFirstByFactoryIdAndProductTypeIdAndStatusOrderByDefinitionVersionDesc(
                        factoryId, ownerProduct, ProductProcessWorkflow.Status.DRAFT)
                .filter(workflow -> revisionId.equals(workflow.getCurrentRevisionId())
                        && revisionHash.equals(workflow.getCurrentRevisionHash()))
                .orElseThrow(BomWorkflowRevisionService::staleSeasoningRepair);
    }

    public static BusinessException staleSeasoningRepair() {
        return new BusinessException(409, ErrorMessages.text("bom.seasoningRepairStale"))
                .withCode("BOM_SEASONING_REPAIR_STALE")
                .withHint(ErrorMessages.text("bom.seasoningRepairStaleHint"));
    }

    @Transactional(readOnly = true)
    public Optional<ProductProcessWorkflowRevision> findNewerCompatibleDraft(
            String factoryId, BomRecipe recipe) {
        if (recipe.getWorkflowId() == null || recipe.getWorkflowRevisionId() == null) return Optional.empty();
        List<ProductProcessWorkflowRevision> candidates = revisionRepository.findCurrentFactoryDraftRevisions(factoryId)
                .stream()
                .filter(revision -> Objects.equals(recipe.getWorkflowId(), revision.getWorkflowId()))
                .filter(revision -> !Objects.equals(recipe.getWorkflowRevisionId(), revision.getId()))
                .filter(revision -> incompatibility(revision, recipe.getProductTypeId()) == null)
                .toList();
        if (candidates.size() > 1) {
            throw invalid(409, ErrorMessages.text("bom.upgradeAmbiguous"),
                    "BOM_WORKFLOW_UPGRADE_AMBIGUOUS");
        }
        return candidates.stream().findFirst();
    }

    /**
     * Explicit upgrade only succeeds when every persisted identity in the old target slice still
     * exists with the same stable node/port/edge identity and unit contract.
     */
    @Transactional
    public WorkflowBinding upgradeToLatestCompatibleDraft(String factoryId, BomRecipe recipe) {
        ProductProcessWorkflowRevision target = findNewerCompatibleDraft(factoryId, recipe)
                .orElseThrow(() -> invalid(409, ErrorMessages.text("bom.upgradeUnavailable"),
                        "BOM_WORKFLOW_UPGRADE_NOT_AVAILABLE"));
        ProductProcessWorkflowDTO oldDefinition = definitionFromRecipe(recipe);
        PinnedWorkflowGraph oldGraph = resolveTargetGraph(
                recipe.getWorkflowRevisionId(), oldDefinition, recipe.getProductTypeId());
        WorkflowBinding targetBinding = binding(target, recipe.getProductTypeId());
        validateStableUpgrade(oldDefinition, oldGraph, targetBinding.definition(), targetBinding.graph());
        applyBinding(recipe, targetBinding);
        recipeRepository.saveAndFlush(recipe);
        return targetBinding;
    }

    @Transactional
    public BomRecipe pin(String factoryId, String recipeId, BomWorkflowRevisionPinRequest request) {
        BomRecipe recipe = recipeRepository.lockByIdAndFactoryId(recipeId, factoryId)
                .orElseThrow(() -> invalid(404, "BOM 不存在于当前工厂", "BOM_WORKFLOW_RECIPE_NOT_FOUND"));
        if (recipe.getStatus() != BomRecipe.Status.DRAFT) {
            throw invalid(409, ErrorMessages.text("bom.draftOnlyPin"), "BOM_WORKFLOW_PIN_READ_ONLY");
        }
        ProductProcessWorkflowRevision revision = resolveRequestedRevision(factoryId, recipe, request);
        WorkflowBinding match = binding(revision, recipe.getProductTypeId());
        PinnedWorkflowGraph graph = match.graph();
        if (graph.processes().isEmpty()) {
            throw invalid(409, ErrorMessages.text("bom.noProcess"), "BOM_WORKFLOW_REVISION_HAS_NO_PROCESS");
        }

        applyBinding(recipe, match);
        return recipeRepository.saveAndFlush(recipe);
    }

    @Transactional(readOnly = true)
    public PinnedWorkflowGraph resolvePinnedGraph(String factoryId, BomRecipe recipe) {
        if (!factoryId.equals(recipe.getFactoryId())) {
            throw invalid(404, "BOM 不存在于当前工厂", "BOM_WORKFLOW_RECIPE_NOT_FOUND");
        }
        if (recipe.getWorkflowRevisionHash() == null
                || recipe.getWorkflowNodesSnapshotJson() == null
                || recipe.getWorkflowEdgesSnapshotJson() == null) {
            throw invalid(409, ErrorMessages.text("bom.versionRequired"), "BOM_WORKFLOW_REVISION_REQUIRED");
        }
        ProductProcessWorkflowDTO definition = definitionFromRecipe(recipe);
        // 🔴 2026-08-10: 与 requireCompatible 同形状 —— 先切片, 再校验。
        //
        // 这条路是**辅料工作台**进门就走的那条(BomSeasoningWorkspaceServiceImpl#getWorkspace),
        // 只做 requireCompatible 修不好那块屏: 打开辅料编辑器仍会跑一次全图目录检查, 画布上
        // 不相干的工序照样把配置入口关掉。入参是单个 BomRecipe、校验 recipe.getProductTypeId(),
        // 构造上就是单目标, 没有全图调用方。
        PinnedWorkflowGraph graph = resolveTargetGraph(
                recipe.getWorkflowRevisionId(), definition, recipe.getProductTypeId());
        ProductProcessWorkflowDTO slice = sliceOf(definition, graph);
        validateStructureForBom(slice);
        catalogValidator.validateForBomConfiguration(factoryId, recipe.getProductTypeId(), slice);
        return graph;
    }

    @Transactional(readOnly = true)
    public List<TerminalOutput> resolvePinnedTerminalOutputs(String factoryId, BomRecipe recipe) {
        resolvePinnedGraph(factoryId, recipe);
        return resolveTerminalOutputs(definitionFromRecipe(recipe));
    }

    /**
     * Resolve the exact terminal membership of every process from stable node identities.
     * A process may belong to all outputs, one output, or a strict subset of three-plus outputs.
     */
    @Transactional(readOnly = true)
    public Map<String, CostScopeProfile> resolveProcessCostProfiles(String factoryId, BomRecipe recipe) {
        PinnedWorkflowGraph targetGraph = resolvePinnedGraph(factoryId, recipe);
        ProductProcessWorkflowDTO definition = definitionFromRecipe(recipe);
        Map<String, CostScopeProfile> profiles = processCostProfiles(
                recipe.getWorkflowRevisionId(), definition, resolveTerminalOutputs(definition));
        return targetGraph.processes().stream().collect(Collectors.toUnmodifiableMap(
                PinnedWorkflowGraph.ProcessStep::processNodeId, process -> profiles.get(process.processNodeId())));
    }

    public Map<String, CostScopeProfile> resolveProcessCostProfiles(WorkflowBinding binding) {
        return processCostProfiles(binding.revision().getId(), binding.definition(), binding.terminalOutputs());
    }

    private Map<String, CostScopeProfile> processCostProfiles(
            Long revisionId, ProductProcessWorkflowDTO definition, List<TerminalOutput> outputs) {
        Map<String, LinkedHashSet<TerminalOutput>> memberships = new HashMap<>();
        for (TerminalOutput output : outputs) {
            resolveTargetGraph(revisionId, definition, output.productTypeId())
                    .processes().stream()
                    .map(PinnedWorkflowGraph.ProcessStep::processNodeId)
                    .distinct()
                    .forEach(processNodeId -> memberships
                            .computeIfAbsent(processNodeId, ignored -> new LinkedHashSet<>())
                            .add(output));
        }
        LinkedHashMap<String, CostScopeProfile> profiles = new LinkedHashMap<>();
        for (var entry : memberships.entrySet()) {
            List<TerminalOutput> members = entry.getValue().stream()
                    .sorted(Comparator.comparing(TerminalOutput::terminalNodeId))
                    .toList();
            String scope = members.size() == outputs.size()
                    ? "SHARED"
                    : members.size() == 1 ? "OUTPUT_EXCLUSIVE" : "OUTPUT_GROUP";
            profiles.put(entry.getKey(), new CostScopeProfile(
                    scope,
                    members.stream().map(TerminalOutput::terminalNodeId).toList(),
                    members.stream().map(TerminalOutput::productTypeId).toList()));
        }
        return Map.copyOf(profiles);
    }

    @Transactional(readOnly = true)
    public Map<String, String> resolveProcessCostScopes(String factoryId, BomRecipe recipe) {
        return resolveProcessCostProfiles(factoryId, recipe).entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(
                        Map.Entry::getKey,
                        entry -> entry.getValue().costScope()));
    }

    public static String canonicalCostScopeKey(List<String> terminalNodeIds) {
        return terminalNodeIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .collect(Collectors.joining(","));
    }

    @Transactional(readOnly = true)
    public ProductProcessWorkflowRevision requireExactPublishedRevisionForActiveBom(
            String factoryId, Long workflowId, String productTypeId) {
        ProductProcessWorkflow workflow = workflowRepository.findByIdAndFactoryId(workflowId, factoryId)
                .filter(row -> productTypeId.equals(row.getProductTypeId()))
                .filter(row -> row.getStatus() == ProductProcessWorkflow.Status.PUBLISHED)
                .orElseThrow(() -> invalid(409, ErrorMessages.text("bom.workflowNotPublished"), "WORKFLOW_NOT_PUBLISHED"));
        Long revisionId = workflow.getCurrentRevisionId();
        if (revisionId == null || workflow.getCurrentRevisionHash() == null) {
            throw invalid(409, ErrorMessages.text("bom.publishedVersionMissing"),
                    "WORKFLOW_PUBLISHED_REVISION_MISSING");
        }
        ProductProcessWorkflowRevision revision = revisionRepository.findByIdAndFactoryId(revisionId, factoryId)
                .filter(row -> workflowId.equals(row.getWorkflowId()))
                .filter(row -> productTypeId.equals(row.getProductTypeId()))
                .filter(row -> workflow.getCurrentRevisionHash().equals(row.getRevisionHash()))
                .orElseThrow(() -> invalid(409, ErrorMessages.text("bom.currentVersionMismatch"), "WORKFLOW_REVISION_IDENTITY_MISMATCH").withHint(ErrorMessages.text("bom.versionSupportHint")));
        requireCompleteActiveFamily(factoryId, revision);
        return revision;
    }

    /**
     * Publication gate: the active BOM must already pin the exact immutable revision
     * that is about to be published. The revision is still DRAFT at this point, so
     * this check deliberately does not require a published workflow status.
     */
    @Transactional(readOnly = true)
    public BomRecipe requireActiveBomPinsRevision(
            String factoryId,
            String productTypeId,
            ProductProcessWorkflowRevision revision) {
        if (revision == null
                || !factoryId.equals(revision.getFactoryId())
                || !productTypeId.equals(revision.getProductTypeId())) {
            throw invalid(409, ErrorMessages.text("bom.revisionScopeInvalid"),
                    "WORKFLOW_REVISION_SCOPE_INVALID").withHint(ErrorMessages.text("bom.refreshVersionHint"));
        }
        return requireCompleteActiveFamily(factoryId, revision);
    }

    /**
     * BOM Family 的<b>结构锚点</b>产品 —— ⚠️ 名字里的 "Main" 是历史称呼，它回答的是
     * 「这一族 BOM 挂在哪张记录上」，<b>不是「谁承担全部联合成本」</b>。
     *
     * <p>{@code REPORTED_MASS} 兜底口径下（多产出、没人声明过角色/比例），这条返回的
     * 那个 {@code MAIN} 的 {@code costAllocationRatio} 是 {@code null} —— 它拿不到任何钱，
     * 只是共享投入槽的持有者。见 {@link #resolveTerminalOutputs} 的口径说明。</p>
     */
    @Transactional(readOnly = true)
    public String resolveMainOutputProductTypeId(
            String factoryId,
            ProductProcessWorkflowRevision revision) {
        if (revision == null || !factoryId.equals(revision.getFactoryId())) {
            throw invalid(409, ErrorMessages.text("bom.revisionFactoryInvalid"),
                    "WORKFLOW_REVISION_SCOPE_INVALID").withHint(ErrorMessages.text("bom.refreshVersionHint"));
        }
        return resolveTerminalOutputs(revisionSnapshotService.definition(revision)).stream()
                .filter(output -> output.outputRole() == BomRecipe.OutputRole.MAIN)
                .map(TerminalOutput::productTypeId)
                .findFirst()
                .orElseThrow(() -> invalid(409, ErrorMessages.text("bom.mainOutputMissing"),
                        "BOM_WORKFLOW_MAIN_OUTPUT_REQUIRED").withHint(ErrorMessages.text("bom.mainOutputHint")));
    }

    @Transactional(readOnly = true)
    public List<String> findRemovedPublishedBomOutputs(
            String factoryId, ProductProcessWorkflowRevision target) {
        String canvasProduct = target.getProductTypeId();
        Optional<Long> previousRevisionId = activationRepository.findByFactoryIdAndProductTypeId(factoryId, canvasProduct)
                .filter(activation -> Boolean.TRUE.equals(activation.getEnabled()))
                .flatMap(activation -> workflowRepository.findByIdAndFactoryId(activation.getActiveWorkflowId(), factoryId))
                .filter(workflow -> canvasProduct.equals(workflow.getProductTypeId()))
                .or(() -> workflowRepository.findFirstByFactoryIdAndProductTypeIdAndStatusOrderByDefinitionVersionDesc(
                        factoryId, canvasProduct, ProductProcessWorkflow.Status.PUBLISHED))
                .map(ProductProcessWorkflow::getCurrentRevisionId);
        if (previousRevisionId.isEmpty() || Objects.equals(previousRevisionId.get(), target.getId())) return List.of();
        List<BomRecipe> previousFamily = recipeRepository.findByFactoryIdAndWorkflowRevisionIdAndStatusOrderByProductTypeIdAsc(
                factoryId, previousRevisionId.get(), BomRecipe.Status.ACTIVE);
        if (previousFamily.isEmpty()) return List.of();

        Set<String> targetProducts = resolveTerminalOutputsForRevision(factoryId, target).stream()
                .map(TerminalOutput::productTypeId)
                .collect(Collectors.toSet());
        return previousFamily.stream()
                .filter(member -> Boolean.TRUE.equals(member.getIsCurrent()))
                .map(BomRecipe::getProductTypeId)
                .filter(product -> !targetProducts.contains(product))
                .toList();
    }

    /**
     * 该配方钉住的那个产出, 其<b>生产工序</b>是不是「实际产出语义」({@code ACTUAL_IO})。
     *
     * <p>🔴 为什么需要问这个: {@link #resolveTerminalOutputs} 在 ACTUAL_IO 下<b>曾经</b>按
     * 节点 id 顺序自动给产出编号 —— {@code terminalIndex == 0 ? "MAIN" : "BY_PRODUCT"},
     * 并注明这只是「compatibility-only storage metadata, <b>not authored or shown to users</b>」。
     * 也就是说这种模式下的 {@code BY_PRODUCT} <b>不是用户标的副产品</b>, 只是个占位值。</p>
     *
     * <p>⚠️ 2026-08-18(坎 3)起<b>不再产出这种占位 {@code BY_PRODUCT}</b>: 没人声明时改成
     * 全族 {@code CO_PRODUCT} + {@code ratio = null}({@code REPORTED_MASS})。
     * <b>但本方法必须留着</b> —— prod 已经存了一批占位行
     * (2026-08-18 实测 {@code BY_PRODUCT} 15 行, ratio 全 0.0000, NRV 全 null),
     * 它们从 {@code bom_recipes} 读出来仍然是老形状。<b>这是历史数据的判据，不是当前写入路径的。</b></p>
     *
     * <p>客户 2026-07-31 现场: 一对多 workflow(两个都是正经成品)生成 BOM 后点「检查并生效」,
     * 被 {@code BomRecipeServiceImpl#validateByProductCreditRules} 拦下要求填
     * 「单位可变现净值」—— 一个他从没被问过、界面上也找不到的字段。</p>
     *
     * <p>⚠️ 认不出时返回 {@code false}(= 当作用户真标的副产品, 保持原校验), 这是保守方向:
     * 宁可多校验, 不可把真副产品放过去。</p>
     */
    @Transactional(readOnly = true)
    public boolean targetProducedUnderActualIoSemantics(String factoryId, BomRecipe recipe) {
        if (recipe == null || recipe.getWorkflowRevisionId() == null
                || recipe.getTargetTerminalNodeId() == null
                || recipe.getTargetTerminalNodeId().isBlank()) {
            return false;
        }
        return revisionRepository.findByIdAndFactoryId(recipe.getWorkflowRevisionId(), factoryId)
                .map(revision -> {
                    try {
                        ProductProcessWorkflowDTO definition = revisionSnapshotService.definition(revision);
                        String producerNodeId = resolveTerminalOutputs(definition).stream()
                                .filter(output -> recipe.getTargetTerminalNodeId()
                                        .equals(output.terminalNodeId()))
                                .map(TerminalOutput::producerProcessNodeId)
                                .findFirst()
                                .orElse(null);
                        if (producerNodeId == null || definition.getNodes() == null) {
                            return false;
                        }
                        return definition.getNodes().stream()
                                .filter(node -> producerNodeId.equals(node.getId()))
                                .anyMatch(WorkflowActualIoSemantics::enabled);
                    } catch (RuntimeException ignored) {
                        // 快照解析不出来时不猜 —— 保持原有校验
                        return false;
                    }
                })
                .orElse(false);
    }

    /**
     * 🔴 <b>「这个产出的成本口径是什么」的唯一权威出口。</b> 三个消费方都必须问它, 不许各自判。
     *
     * <p>成因(2026-08-18): 同一个问题「这是不是副产物」在仓里长出了<b>两份判据</b> ——
     * {@code BomRecipeServiceImpl} 那两处会先问 {@link #targetProducedUnderActualIoSemantics}
     * 把自动编号出来的占位 {@code BY_PRODUCT} 豁免掉; 而
     * {@code ProductionPlanServiceImpl#persistWorkflowSettlementOutputs} 只判
     * {@code outputRole == BY_PRODUCT}, <b>没有</b> ACTUAL_IO 这一层。
     * 而 {@link com.cretas.aims.service.workflow.WorkflowActualIoSemantics#normalizeDraft}
     * 保证今天新建的每个 workflow 都是 ACTUAL_IO ⇒ 净效果是:
     * <b>按当前授权入口做出来的多成品计划, NRV 被结单闸要求、被 BOM 闸禁止, 结不了单。</b></p>
     *
     * <p>⚠️ 三态而不是布尔: 把它写成「是不是副产物」会漏掉第三种情况, 而漏掉的后果是
     * <b>把拒答从一道闸挪到下一道</b> —— ACTUAL_IO 的非首个终端自动拿到 {@code ratio = 0},
     * 只豁免 NRV 那道闸的话, 它下一步就会撞上
     * {@code OUTPUT_COST_ALLOCATION_RATIO_REQUIRED}(要求 ratio &gt; 0), 用户看到的仍然是结不了单。</p>
     */
    @Transactional(readOnly = true)
    public OutputCostPolicy resolveOutputCostPolicy(String factoryId, BomRecipe recipe) {
        // ⚠️ 顺序是刻意的: 先用【便宜】的 outputRole 判, 再问【贵】的那一问。
        //    targetProducedUnderActualIoSemantics 要读 revision 并解析整张 workflow 快照,
        //    倒过来写会让每个 MAIN 产出也白解析一次快照(结算链路上逐产出行调用)。
        // ⚠️ 两种顺序对【能存在的每一种形状】结果相同 —— 2026-08-18(坎 1/坎 3)之后重新核过一遍:
        //    · 历史行(prod 已落库): MAIN ratio=100 (36/36) / BY_PRODUCT ratio=0 + NRV null (15/15)。
        //      MAIN 走 ALLOCATION_RATIO 放行; BY_PRODUCT 才去问贵的那一问, 判成 ACTUAL_IO_PLACEHOLDER。
        //    · 新写入行: 声明过 → 用户自己填的 MAIN/CO_PRODUCT/BY_PRODUCT + 合计 100%;
        //      没声明 → 全族 CO_PRODUCT(锚点那个仍叫 MAIN) + ratio=null(REPORTED_MASS)。
        //    ⛔ 原来这里写着「CO_PRODUCT 在 ACTUAL_IO 下根本产生不出来(prod 全库 0 行)」——
        //      那句话在坎 1 修好之后【不再成立】, 已删。CO_PRODUCT 现在是正常可达形状,
        //      它 role != BY_PRODUCT ⇒ 走 ALLOCATION_RATIO; ratio 为 null 时由结单闸
        //      OUTPUT_COST_ALLOCATION_RATIO_REQUIRED 拒答并说下一步 —— 与行级形态
        //      settlementLineCostPolicy(CO_PRODUCT, null) = ALLOCATION_RATIO 完全一致。
        //    这个顺序还让它与下面的行级形态【结构上并排】, 少一处会漂的地方。
        if (recipe == null || recipe.getOutputRole() != BomRecipe.OutputRole.BY_PRODUCT) {
            return OutputCostPolicy.ALLOCATION_RATIO;
        }
        // 角色与比例都是 resolveTerminalOutputs 自动编号出来的占位值, 用户从没被问过 ——
        // 既不能要 NRV, 也不能要 ratio > 0。
        return targetProducedUnderActualIoSemantics(factoryId, recipe)
                ? OutputCostPolicy.ACTUAL_IO_PLACEHOLDER
                : OutputCostPolicy.BY_PRODUCT_NRV;
    }

    /** 该产出是否<b>真的</b>按副产品净值抵扣计价(= 用户真标的副产品)。 */
    @Transactional(readOnly = true)
    public boolean creditsAsByProduct(String factoryId, BomRecipe recipe) {
        return resolveOutputCostPolicy(factoryId, recipe) == OutputCostPolicy.BY_PRODUCT_NRV;
    }

    /**
     * 同一条语义的<b>行级</b>形态: 结单产出行已经落库, 手里只有 (role, nrv), 拿不到 workflow 快照。
     *
     * <p>⚠️ 放在这里而不是散在 {@code ProductionPlanServiceImpl} 里, 是因为本仓的账很清楚:
     * <b>同一个东西有两份, 它一定会漂</b> —— 坎 4 本身就是这么来的。两个形态一屏之内并排放,
     * 并由 {@code MultiOutputCostPolicyContractTest} 钉住「对 :3090 能落库的每一种形状, 两者给出同一答案」。</p>
     *
     * <p>两者为什么等价(不是巧合, 是构造保证的):</p>
     * <ul>
     *   <li>{@code BY_PRODUCT_NRV} ⇒ 结单闸要求 {@code nrv &gt; 0} 才放行 ⇒ 落库行必有正 NRV</li>
     *   <li>{@code ACTUAL_IO_PLACEHOLDER} ⇒ BOM 侧
     *       ({@code BomRecipeServiceImpl} 的 {@code BOM_NON_BY_PRODUCT_NRV_FORBIDDEN} 分支)
     *       会把 NRV 主动置 null 并禁止填 ⇒ 落库行必然 NRV 为 null</li>
     *   <li>{@code ALLOCATION_RATIO}(MAIN / CO_PRODUCT) ⇒ 与 NRV 无关, 两个形态都只看
     *       {@code role != BY_PRODUCT} 这一个条件 ⇒ 恒等。2026-08-18(坎 3)新增的
     *       {@code CO_PRODUCT + ratio=null} 落在这一支: 它<b>不是</b>占位角色,
     *       所以照常被结单闸问要比例, ⛔ 不许被误认成 {@code ACTUAL_IO_PLACEHOLDER} 而静默放行 ——
     *       那等于把「算不出」当成「不用算」。</li>
     * </ul>
     */
    public static OutputCostPolicy settlementLineCostPolicy(
            BomRecipe.OutputRole outputRole, BigDecimal byproductNrvUnitPrice) {
        if (outputRole != BomRecipe.OutputRole.BY_PRODUCT) {
            return OutputCostPolicy.ALLOCATION_RATIO;
        }
        return byproductNrvUnitPrice != null && byproductNrvUnitPrice.signum() > 0
                ? OutputCostPolicy.BY_PRODUCT_NRV
                : OutputCostPolicy.ACTUAL_IO_PLACEHOLDER;
    }

    /** 一个终端产出的成本口径。 */
    public enum OutputCostPolicy {
        /** 用户真标的副产品: 必须有单位可变现净值(NRV), 不参与比例分摊。 */
        BY_PRODUCT_NRV,
        /** 用户授权的主产出/联产品: 必须有大于 0 的成本分摊比例。 */
        ALLOCATION_RATIO,
        /** ACTUAL_IO 自动编号出来的占位角色/比例: 两样都不能要, 用户没被问过。 */
        ACTUAL_IO_PLACEHOLDER
    }

    @Transactional(readOnly = true)
    public List<TerminalOutput> resolveTerminalOutputsForRevision(
            String factoryId,
            ProductProcessWorkflowRevision revision) {
        if (revision == null || !factoryId.equals(revision.getFactoryId())) {
            throw invalid(409, ErrorMessages.text("bom.revisionFactoryInvalid"),
                    "WORKFLOW_REVISION_SCOPE_INVALID").withHint(ErrorMessages.text("bom.refreshVersionHint"));
        }
        return resolveTerminalOutputs(revisionSnapshotService.definition(revision));
    }

    String outputProductLabel(String factoryId, String productTypeId) {
        return productTypeRepository.findByIdAndFactoryId(productTypeId, factoryId)
                .map(product -> StringUtils.hasText(product.getName()) ? product.getName() : product.getCode())
                .filter(StringUtils::hasText)
                .orElseGet(() -> ErrorMessages.text("bom.unnamedOutput"));
    }

    /**
     * 🔴 <b>「两侧的成本分摊比例是不是同一个值」—— 唯一判据。null 与 null 算相等。</b>
     *
     * <p>2026-08-18(坎 3) 起, 「≥2 个都不是副产的终端」这一支刻意返回 {@code ratio = null}
     * ({@code REPORTED_MASS}, 设计期不可判, ⛔ 不兜一个假数)。于是快照侧与 BOM 行两边
     * <b>一致地</b>是 null —— 那是「一致」, 不是「不一致」, 更不该 NPE。
     *
     * <p>🔴 2026-08-19 prod 实测: {@code requireCompleteActiveFamily} 原来直接
     * {@code output.costAllocationRatio().compareTo(...)}, 发布多产出工作流当场
     * {@code NullPointerException} → 500「系统处理异常」。
     * 同语义的 helper 当时**已经存在**于 {@code BomRecipeServiceImpl}, 只是没用到这一处 ——
     * 典型的「只改一处」。现在收敛到这里, 那边委托过来。
     */
    public static boolean sameAllocationRatio(BigDecimal left, BigDecimal right) {
        if (left == null || right == null) {
            return left == null && right == null;
        }
        return left.compareTo(right) == 0;
    }

    private BomRecipe requireCompleteActiveFamily(
            String factoryId, ProductProcessWorkflowRevision revision) {
        ProductProcessWorkflowDTO definition = requireCompatible(
                revision, resolveTerminalOutputs(revisionSnapshotService.definition(revision)).stream()
                        .filter(output -> output.outputRole() == BomRecipe.OutputRole.MAIN)
                        .map(TerminalOutput::productTypeId)
                        .findFirst()
                        .orElseThrow());
        List<TerminalOutput> requiredOutputs = resolveTerminalOutputs(definition);
        List<BomRecipe> activeRows = recipeRepository
                .findByFactoryIdAndWorkflowRevisionIdAndStatusOrderByProductTypeIdAsc(
                        factoryId, revision.getId(), BomRecipe.Status.ACTIVE)
                .stream()
                .filter(recipe -> Boolean.TRUE.equals(recipe.getIsCurrent()))
                .filter(recipe -> Objects.equals(revision.getWorkflowId(), recipe.getWorkflowId()))
                .filter(recipe -> Objects.equals(revision.getRevisionHash(), recipe.getWorkflowRevisionHash()))
                .toList();
        Map<String, BomRecipe> activeByProduct = activeRows.stream().collect(Collectors.toMap(
                BomRecipe::getProductTypeId, Function.identity(), (left, right) -> left));
        for (TerminalOutput output : requiredOutputs) {
            BomRecipe active = activeByProduct.get(output.productTypeId());
            if (active == null
                    || !Objects.equals(output.terminalNodeId(), active.getTargetTerminalNodeId())
                    || output.outputRole() != active.getOutputRole()
                    // 🔴 2026-08-19: 原来直接 compareTo —— REPORTED_MASS 下两边都是 null,
                    //    发布多产出工作流当场 NPE → 500。判据收敛到 sameAllocationRatio。
                    || !sameAllocationRatio(output.costAllocationRatio(), active.getCostAllocationRatio())) {
                String productName = outputProductLabel(factoryId, output.productTypeId());
                throw invalid(409, ErrorMessages.text("bom.activeRevisionMismatch", "product", productName),
                        "WORKFLOW_ACTIVE_BOM_REVISION_MISMATCH")
                        .withHint(ErrorMessages.text("bom.reviewAndApplyWorkflowHint"))
                        .withHintTarget("bom");
            }
            resolvePinnedGraph(factoryId, active);
        }
        Set<String> familyIds = activeRows.stream().map(BomRecipe::getBomFamilyId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        if (requiredOutputs.size() > 1 && (familyIds.size() != 1 || activeRows.size() != requiredOutputs.size())) {
            throw invalid(409, ErrorMessages.text("bom.activeFamilyIncomplete"),
                    "WORKFLOW_ACTIVE_BOM_FAMILY_INCOMPLETE")
                    .withHint(ErrorMessages.text("bom.outputMissingHint"))
                    .withHintTarget("bom");
        }
        return activeByProduct.get(requiredOutputs.stream()
                .filter(output -> output.outputRole() == BomRecipe.OutputRole.MAIN)
                .findFirst().orElseThrow().productTypeId());
    }

    private ProductProcessWorkflowRevision resolveRequestedRevision(
            String factoryId, BomRecipe recipe, BomWorkflowRevisionPinRequest request) {
        if (request == null) {
            throw invalid(400, "请选择 Workflow 修订", "BOM_WORKFLOW_REVISION_REQUIRED");
        }
        if (request.getRevisionId() != null) {
            ProductProcessWorkflowRevision revision = revisionRepository
                    .findByIdAndFactoryId(request.getRevisionId(), factoryId)
                    .orElseThrow(() -> invalid(400, ErrorMessages.text("bom.revisionFactoryInvalid"),
                            "BOM_WORKFLOW_REVISION_SCOPE_INVALID"));
            if (request.getRevisionHash() != null
                    && !request.getRevisionHash().equals(revision.getRevisionHash())) {
                throw invalid(409, ErrorMessages.text("bom.revisionChanged"), "BOM_WORKFLOW_REVISION_STALE");
            }
            return revision;
        }
        if (request.getWorkflowId() == null || request.getRevisionHash() == null) {
            throw invalid(400, "请选择带稳定修订标识的 Workflow", "BOM_WORKFLOW_REVISION_REQUIRED");
        }
        ProductProcessWorkflow workflow = workflowRepository.findByIdAndFactoryId(request.getWorkflowId(), factoryId)
                .orElseThrow(() -> invalid(400, "Workflow 不属于当前工厂",
                        "BOM_WORKFLOW_REVISION_SCOPE_INVALID"));
        if (!request.getRevisionHash().equals(revisionSnapshotService.hash(workflow))) {
            throw invalid(409, ErrorMessages.text("bom.draftChanged"), "BOM_WORKFLOW_REVISION_STALE");
        }
        ProductProcessWorkflowRevision revision = revisionSnapshotService.capture(workflow);
        workflow.setCurrentRevisionId(revision.getId());
        workflow.setCurrentRevisionHash(revision.getRevisionHash());
        workflowRepository.save(workflow);
        return revision;
    }

    private WorkflowRevisionCandidateDTO toCandidate(
            ProductProcessWorkflowRevision revision,
            String targetProductTypeId,
            Optional<ProductProcessWorkflowActivation> activation) {
        String reason = incompatibility(revision, targetProductTypeId);
        return WorkflowRevisionCandidateDTO.builder()
                .revisionId(revision.getId())
                .workflowId(revision.getWorkflowId())
                .definitionVersion(revision.getDefinitionVersion())
                .revisionNumber(revision.getRevisionNumber())
                .revisionHash(revision.getRevisionHash())
                .status(revision.getStatus().name())
                .savedAt(revision.getCreatedAt())
                .processCount(revision.getProcessCount())
                .enabled(isEnabled(activation, revision.getWorkflowId()))
                .compatible(reason == null)
                .incompatibilityReason(reason)
                .build();
    }

    private WorkflowRevisionCandidateDTO toLegacyCandidate(
            ProductProcessWorkflow workflow,
            String hash,
            String targetProductTypeId,
            Optional<ProductProcessWorkflowActivation> activation) {
        ProductProcessWorkflowRevision transientRevision = new ProductProcessWorkflowRevision();
        transientRevision.setFactoryId(workflow.getFactoryId());
        transientRevision.setProductTypeId(workflow.getProductTypeId());
        transientRevision.setWorkflowId(workflow.getId());
        transientRevision.setDefinitionVersion(workflow.getDefinitionVersion());
        transientRevision.setRevisionHash(hash);
        transientRevision.setSchemaVersion(workflow.getSchemaVersion());
        transientRevision.setNodesJson(workflow.getNodesJson());
        transientRevision.setEdgesJson(workflow.getEdgesJson());
        transientRevision.setViewportJson(workflow.getViewportJson());
        transientRevision.setStatus(workflow.getStatus() == ProductProcessWorkflow.Status.PUBLISHED
                ? ProductProcessWorkflowRevision.Status.PUBLISHED
                : ProductProcessWorkflowRevision.Status.DRAFT);
        ProductProcessWorkflowDTO definition = revisionSnapshotService.definition(transientRevision);
        String reason = incompatibility(transientRevision, targetProductTypeId);
        int processCount = (int) definition.getNodes().stream()
                .filter(node -> "PROCESS".equals(node.getKind())).count();
        return WorkflowRevisionCandidateDTO.builder()
                .workflowId(workflow.getId())
                .definitionVersion(workflow.getDefinitionVersion())
                .revisionHash(hash)
                .status(workflow.getStatus().name())
                .savedAt(workflow.getUpdatedAt())
                .processCount(processCount)
                .enabled(isEnabled(activation, workflow.getId()))
                .compatible(reason == null)
                .incompatibilityReason(reason)
                .build();
    }

    private String incompatibility(ProductProcessWorkflowRevision revision, String targetProductTypeId) {
        try {
            requireCompatible(revision, targetProductTypeId);
            return null;
        } catch (BusinessException error) {
            return error.getMessage();
        }
    }

    private ProductProcessWorkflowDTO requireCompatible(
            ProductProcessWorkflowRevision revision, String targetProductTypeId) {
        if (!Objects.equals(revision.getRevisionHash(), revisionSnapshotService.hash(revision))) {
            throw invalid(409, ErrorMessages.text("bom.revisionDamaged"), "BOM_WORKFLOW_REVISION_HASH_INVALID").withHint(ErrorMessages.text("bom.versionSupportHint"));
        }
        ProductProcessWorkflowDTO definition = revisionSnapshotService.definition(revision);
        // 🔴 2026-08-10: 先切片, 再校验 —— 顺序不能反。
        //
        // 过去两道校验都吃整张 definition, 于是画布上任何一处不完整/不一致都会把**全图**的
        // BOM 配置入口一起关掉: 一道工序的产出类型与目录不符, 连不相干工序的辅料 cell 都
        // 加不了辅料(表现为「标准用量状态尚未确定」这句与真因无关的灰态提示)。
        //
        // resolveTargetGraph 本来就返回目标 SKU 的反向切片(PinnedWorkflowGraph javadoc:
        // "Target-SKU reverse slice"), 把它提前, 后面两道校验只吃这个切片即可。
        PinnedWorkflowGraph targetGraph = resolveTargetGraph(
                revision.getId(), definition, targetProductTypeId);
        ProductProcessWorkflowDTO slice = sliceOf(definition, targetGraph);
        validateStructureForBom(slice);
        catalogValidator.validateForBomConfiguration(
                revision.getFactoryId(), targetProductTypeId, slice);
        return definition;
    }

    /**
     * 用目标切片的节点/边组一份新的 DTO 交给校验器。
     *
     * <p>⛔ viewport 必须从原 definition 带过来: validateForDraft 会校验缩放值落在
     * 0.35~1.80, 传 null 会当场判非法 —— 那是「切片没带全上下文」而不是「图有问题」。
     * <p>⛔ 返回值只用于校验, <b>不要</b>拿它替换 requireCompatible 的返回值 ——
     * 调用方拿到的必须仍是整张 definition。
     */
    private ProductProcessWorkflowDTO sliceOf(
            ProductProcessWorkflowDTO full, PinnedWorkflowGraph graph) {
        Map<String, ProductProcessWorkflowDTO.Node> byId = full.getNodes().stream()
                .collect(Collectors.toMap(ProductProcessWorkflowDTO.Node::getId,
                        Function.identity(), (left, right) -> left, LinkedHashMap::new));
        LinkedHashMap<String, ProductProcessWorkflowDTO.Node> keep = new LinkedHashMap<>();
        graph.nodes().forEach(node -> keep.put(node.getId(), node));
        // 🔴 2026-08-10 修正: 工序的**同胞产出**必须一起带进切片。
        //
        // resolveTargetGraph 只回溯目标终端, 会把同一道工序的另一个产出排除在外
        // (matrixC 明确断言了这个行为), 但工序节点的 ports 仍然引用它 ——
        // validateGraphSemantics 会判「工序端口必须引用已存在的物料 Cell」,
        // 结果是**任何切片里含多产出工序的图, BOM 一点都配不了**(matrixD 2进2出
        // 原本是绿的), 比要修的 bug 更糟。
        //
        // 带上同胞不削弱本次收窄: 同一道工序一锅同时产出的东西, 本来就属于这个目标的
        // 工艺契约。要拆掉的是**不相干链**的连坐, 不是同一道工序内部的。
        for (ProductProcessWorkflowDTO.Node node : List.copyOf(keep.values())) {
            if (!"PROCESS".equals(node.getKind()) || node.getData() == null) continue;
            if (!(node.getData().get("ports") instanceof List<?> ports)) continue;
            for (Object rawPort : ports) {
                if (!(rawPort instanceof Map<?, ?> port)) continue;
                Object ref = port.get("materialNodeId");
                if (ref == null) continue;
                ProductProcessWorkflowDTO.Node sibling = byId.get(String.valueOf(ref));
                if (sibling != null) keep.putIfAbsent(sibling.getId(), sibling);
            }
        }
        // ⛔ 边要从 full 重算, 不能用 graph.edges() —— 节点集合已经扩大了。
        List<ProductProcessWorkflowDTO.Edge> sliceEdges = full.getEdges().stream()
                .filter(edge -> keep.containsKey(edge.getSource())
                        && keep.containsKey(edge.getTarget()))
                .toList();

        ProductProcessWorkflowDTO slice = new ProductProcessWorkflowDTO();
        slice.setId(full.getId());
        slice.setFactoryId(full.getFactoryId());
        slice.setProductTypeId(full.getProductTypeId());
        slice.setSchemaVersion(full.getSchemaVersion());
        slice.setStatus(full.getStatus());
        slice.setVersion(full.getVersion());
        slice.setRevisionId(full.getRevisionId());
        slice.setRevisionHash(full.getRevisionHash());
        slice.setViewport(full.getViewport());
        slice.setNodes(List.copyOf(keep.values()));
        slice.setEdges(sliceEdges);
        return slice;
    }

    private void validateStructureForBom(ProductProcessWorkflowDTO definition) {
        try {
            validator.validateStructureComplete(definition);
        } catch (BusinessException error) {
            if ("PRODUCT_PROCESS_WORKFLOW_OUTPUT_CONTRACT_REQUIRED".equals(error.getErrorCode())) {
                throw invalid(409, error.getMessage(), "BOM_WORKFLOW_MULTI_OUTPUT_CONTRACT_REQUIRED").withHint(ErrorMessages.text("bom.outputRolesHint"));
            }
            if ("PRODUCT_PROCESS_WORKFLOW_OUTPUT_CONTRACT_INVALID".equals(error.getErrorCode())) {
                throw invalid(409, error.getMessage(), "BOM_WORKFLOW_MULTI_OUTPUT_CONTRACT_INVALID").withHint(ErrorMessages.text("bom.outputRolesHint"));
            }
            throw error;
        }
    }

    private WorkflowBinding binding(
            ProductProcessWorkflowRevision revision, String targetProductTypeId) {
        ProductProcessWorkflowDTO definition = requireCompatible(revision, targetProductTypeId);
        PinnedWorkflowGraph graph = resolveTargetGraph(revision.getId(), definition, targetProductTypeId);
        List<TerminalOutput> outputs = resolveTerminalOutputs(definition);
        TerminalOutput target = outputs.stream()
                .filter(output -> targetProductTypeId.equals(output.productTypeId()))
                .findFirst()
                .orElseThrow(() -> invalid(409, ErrorMessages.text("bom.terminalMissing"),
                        "BOM_WORKFLOW_TARGET_TERMINAL_INVALID").withHint(ErrorMessages.text("bom.terminalMissingHint")));
        return new WorkflowBinding(revision, definition, graph, outputs, target);
    }

    private void applyBinding(BomRecipe recipe, WorkflowBinding binding) {
        ProductProcessWorkflowRevision revision = binding.revision();
        recipe.setWorkflowRevisionId(revision.getId());
        recipe.setWorkflowId(revision.getWorkflowId());
        recipe.setWorkflowDefinitionVersion(revision.getDefinitionVersion());
        recipe.setWorkflowRevisionHash(revision.getRevisionHash());
        recipe.setWorkflowSchemaVersion(revision.getSchemaVersion());
        recipe.setWorkflowNodesSnapshotJson(revision.getNodesJson());
        recipe.setWorkflowEdgesSnapshotJson(revision.getEdgesJson());
        recipe.setTargetTerminalNodeId(binding.target().terminalNodeId());
        recipe.setOutputRole(binding.target().outputRole());
        recipe.setCostAllocationRatio(binding.target().costAllocationRatio());
    }

    private ProductProcessWorkflowDTO definitionFromRecipe(BomRecipe recipe) {
        ProductProcessWorkflowDTO dto = new ProductProcessWorkflowDTO();
        dto.setId(recipe.getWorkflowId());
        dto.setFactoryId(recipe.getFactoryId());
        dto.setProductTypeId(recipe.getProductTypeId());
        dto.setSchemaVersion(recipe.getWorkflowSchemaVersion());
        dto.setStatus("PINNED");
        dto.setVersion(recipe.getWorkflowDefinitionVersion());
        dto.setRevisionId(recipe.getWorkflowRevisionId());
        dto.setRevisionHash(recipe.getWorkflowRevisionHash());
        dto.setNodes(read(recipe.getWorkflowNodesSnapshotJson(), new TypeReference<>() {}, "nodes"));
        dto.setEdges(read(recipe.getWorkflowEdgesSnapshotJson(), new TypeReference<>() {}, "edges"));
        dto.setViewport(new ProductProcessWorkflowDTO.Viewport(0D, 0D, 1D));
        return dto;
    }

    /** Shared exact target-SKU reverse-DAG resolver used by BOM draft and ACTIVE runtime paths. */
    public static PinnedWorkflowGraph resolveTargetGraph(
            Long revisionId, ProductProcessWorkflowDTO definition, String targetProductTypeId) {
        Map<String, ProductProcessWorkflowDTO.Node> nodeById = definition.getNodes().stream()
                .collect(Collectors.toMap(ProductProcessWorkflowDTO.Node::getId, Function.identity(),
                        (left, right) -> left, LinkedHashMap::new));
        Map<String, List<ProductProcessWorkflowDTO.Edge>> incoming = new HashMap<>();
        Map<String, List<ProductProcessWorkflowDTO.Edge>> outgoing = new HashMap<>();
        for (ProductProcessWorkflowDTO.Edge edge : definition.getEdges()) {
            if (WorkflowControlledReturnEdges.isClosedReturn(edge, nodeById, definition.getEdges())) {
                continue;
            }
            incoming.computeIfAbsent(edge.getTarget(), ignored -> new ArrayList<>()).add(edge);
            outgoing.computeIfAbsent(edge.getSource(), ignored -> new ArrayList<>()).add(edge);
        }
        List<ProductProcessWorkflowDTO.Node> terminals = definition.getNodes().stream()
                .filter(node -> "FINISHED_GOOD".equals(node.getKind()))
                .filter(node -> targetProductTypeId.equals(string(node.getData(), "skuId")))
                .filter(node -> outgoing.getOrDefault(node.getId(), List.of()).isEmpty())
                .toList();
        if (terminals.size() != 1) {
            throw invalid(409, terminals.isEmpty()
                            ? ErrorMessages.text("bom.terminalMissing")
                            : ErrorMessages.text("bom.terminalDuplicate"),
                    "BOM_WORKFLOW_TARGET_TERMINAL_INVALID")
                    .withHint(terminals.isEmpty() ? ErrorMessages.text("bom.terminalMissingHint")
                            : ErrorMessages.text("bom.terminalDuplicateHint"));
        }

        Set<String> ancestors = new LinkedHashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.add(terminals.getFirst().getId());
        while (!pending.isEmpty()) {
            String nodeId = pending.removeFirst();
            if (!ancestors.add(nodeId)) continue;
            for (ProductProcessWorkflowDTO.Edge edge : incoming.getOrDefault(nodeId, List.of())) {
                pending.addLast(edge.getSource());
            }
        }
        List<ProductProcessWorkflowDTO.Edge> sliceEdges = definition.getEdges().stream()
                .filter(edge -> !WorkflowControlledReturnEdges.isClosedReturn(edge, nodeById, definition.getEdges()))
                .filter(edge -> ancestors.contains(edge.getSource()) && ancestors.contains(edge.getTarget()))
                .toList();
        List<ProductProcessWorkflowDTO.Node> rawRoots = ancestors.stream()
                .map(nodeById::get)
                .filter(Objects::nonNull)
                .filter(node -> "RAW_MATERIAL".equals(node.getKind()))
                .filter(node -> incoming.getOrDefault(node.getId(), List.of()).stream()
                        .noneMatch(edge -> ancestors.contains(edge.getSource())))
                .toList();
        List<String> rootMaterialTypeIds = rawRoots.stream()
                .map(node -> string(node.getData(), "skuId"))
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (rawRoots.isEmpty() || rootMaterialTypeIds.size() != rawRoots.size()) {
            throw invalid(409, ErrorMessages.text("bom.rootInputInvalid"),
                    "BOM_WORKFLOW_ROOT_INPUT_INVALID").withHint(ErrorMessages.text("bom.rawInputMissingHint"));
        }

        validateMultiOutputContracts(ancestors, nodeById);

        Map<String, Integer> indegree = new LinkedHashMap<>();
        Map<String, List<String>> sliceOutgoing = new HashMap<>();
        ancestors.forEach(id -> indegree.put(id, 0));
        for (ProductProcessWorkflowDTO.Edge edge : sliceEdges) {
            sliceOutgoing.computeIfAbsent(edge.getSource(), ignored -> new ArrayList<>()).add(edge.getTarget());
            indegree.merge(edge.getTarget(), 1, Integer::sum);
        }
        Comparator<String> nodeOrder = Comparator
                .comparingDouble((String id) -> coordinate(nodeById.get(id), true))
                .thenComparingDouble(id -> coordinate(nodeById.get(id), false))
                .thenComparing(Function.identity());
        ArrayDeque<String> ready = indegree.entrySet().stream()
                .filter(entry -> entry.getValue() == 0)
                .map(Map.Entry::getKey)
                .sorted(nodeOrder)
                .collect(Collectors.toCollection(ArrayDeque::new));
        List<ProductProcessWorkflowDTO.Node> orderedNodes = new ArrayList<>();
        List<PinnedWorkflowGraph.ProcessStep> processes = new ArrayList<>();
        while (!ready.isEmpty()) {
            String current = ready.removeFirst();
            ProductProcessWorkflowDTO.Node node = nodeById.get(current);
            orderedNodes.add(node);
            if ("PROCESS".equals(node.getKind())) {
                String workProcessId = string(node.getData(), "workProcessId");
                if (workProcessId == null) {
                    throw invalid(409, ErrorMessages.text("bom.processIdentityMissing"),
                            "BOM_WORKFLOW_PROCESS_IDENTITY_MISSING").withHint(ErrorMessages.text("bom.processIdentityMissingHint"));
                }
                processes.add(new PinnedWorkflowGraph.ProcessStep(
                        node.getId(), workProcessId, processes.size() + 1));
            }
            sliceOutgoing.getOrDefault(current, List.of()).stream().sorted(nodeOrder).forEach(target -> {
                int remaining = indegree.merge(target, -1, Integer::sum);
                if (remaining == 0) ready.addLast(target);
            });
        }
        if (orderedNodes.size() != ancestors.size()) {
            throw invalid(409, ErrorMessages.text("bom.targetCycle"), "BOM_WORKFLOW_TARGET_SLICE_CYCLE").withHint(ErrorMessages.text("bom.targetCycleHint"));
        }
        return new PinnedWorkflowGraph(revisionId, definition.getId(), definition.getVersion(),
                definition.getRevisionHash(), targetProductTypeId, terminals.getFirst().getId(),
                rootMaterialTypeIds, List.copyOf(processes), List.copyOf(orderedNodes), List.copyOf(sliceEdges));
    }

    private static void validateMultiOutputContracts(
            Set<String> ancestors, Map<String, ProductProcessWorkflowDTO.Node> nodeById) {
        for (String nodeId : ancestors) {
            ProductProcessWorkflowDTO.Node node = nodeById.get(nodeId);
            if (node == null || !"PROCESS".equals(node.getKind()) || node.getData() == null) continue;
            if (WorkflowActualIoSemantics.enabled(node)) continue;
            Object rawPorts = node.getData().get("ports");
            if (!(rawPorts instanceof List<?> ports)) continue;
            List<Map<?, ?>> outputs = ports.stream()
                    .filter(Map.class::isInstance).<Map<?, ?>>map(value -> (Map<?, ?>) value)
                    .filter(port -> "OUTPUT".equals(String.valueOf(port.get("direction"))))
                    .toList();
            if (outputs.size() <= 1) continue;
            BigDecimal total = BigDecimal.ZERO;
            int mainCount = 0;
            for (Map<?, ?> output : outputs) {
                String role = value(output.get("outputRole"));
                BigDecimal ratio = decimal(output.get("costAllocationRatio"));
                if (role == null || !OUTPUT_ROLES.contains(role) || ratio == null
                        || ("BY_PRODUCT".equals(role) ? ratio.signum() != 0 : ratio.signum() <= 0)) {
                    throw invalid(409, ErrorMessages.text("bom.outputRolesRequired"),
                            "BOM_WORKFLOW_MULTI_OUTPUT_CONTRACT_REQUIRED").withHint(ErrorMessages.text("bom.outputRolesHint"));
                }
                if ("MAIN".equals(role)) mainCount++;
                total = total.add(ratio);
            }
            if (mainCount != 1 || total.compareTo(new BigDecimal("100")) != 0) {
                throw invalid(409, ErrorMessages.text("bom.outputRolesInvalid"),
                        "BOM_WORKFLOW_MULTI_OUTPUT_CONTRACT_INVALID").withHint(ErrorMessages.text("bom.outputRolesHint"));
            }
        }
    }

    /**
     * Exact terminal output contract of one immutable Workflow revision.
     *
     * <h3>🔴 2026-08-18 修（坎 3）: 谁拿 100% 不再由节点 id 的字典序决定</h3>
     *
     * <p>这里原来在 ACTUAL_IO 下写着
     * {@code roleValue = terminalIndex == 0 ? "MAIN" : "BY_PRODUCT"} /
     * {@code ratio = terminalIndex == 0 ? 100 : 0}，而 {@code terminals} 是按
     * {@code Node::getId} 排的 —— <b>「哪个成品承担全部联合成本」这件事，由节点 id 的字典序
     * 裁定</b>。同一批产出在报工侧走的是实测质量占比（{@code ProcessSheetServiceImpl}
     * 的 {@code basis=MASS}，prod 实测 甲 80% / 乙 20%），两个子系统对同一个问题给出
     * 两个互相矛盾的答案。</p>
     *
     * <h3>现在的口径：副产走既有标记，其余按报工实测兜底</h3>
     *
     * <ol>
     *   <li><b>终端物料节点带 {@code data.isByproduct}</b> → {@code BY_PRODUCT} / 比例 0。
     *       这<b>是</b>用户的声明，而且是通过一个真实存在的入口做的（画布「＋ 副产 Cell」）。
     *       判据走 {@link WorkflowByproductNodes#isByproductFlag} —— 全仓唯一那条，
     *       ⛔ 不在这里重写一遍 truthiness。</li>
     *   <li><b>只有一个非副产终端</b> → {@code MAIN} / 100%，{@code basis = DECLARED}。
     *       唯一的计价产出拿全部联合成本是恒等式，不是裁定。</li>
     *   <li><b>两个及以上非副产终端</b>（客户 2026-07-31 现场那种「两个都是正经成品」）
     *       → 锚点 {@code MAIN} + 其余 {@code CO_PRODUCT}，比例<b>全留 null</b>，
     *       {@code basis = REPORTED_MASS}。⛔ 不再编一个 100/0 出来。</li>
     *   <li>非 ACTUAL_IO 的历史快照仍按端口上已声明的角色/比例读（那些快照是当年存下来的，
     *       {@code validateMultiOutputContracts} 当年要求它们成套）。</li>
     * </ol>
     *
     * <h3>⛔ 为什么不是「让用户在端口上声明 outputRole / costAllocationRatio」</h3>
     *
     * <p>2026-08-18 一度按那个方向做过，是错的。{@code ProcessPort.outputRole} 是
     * <b>已弃用载体</b>：web-admin {@code workflow/types.ts} 明写「那个字段已弃用，
     * 不要用它表达副产」，画布编辑器目录下它<b>只有类型声明和测试，生产 view 0 处 v-model</b>。
     * 而 {@code normalizeDraft} 每次保存都会把它从 PROCESS 端口上删掉 ——
     * 「换载体到物料节点」正是为了绕开那次清洗。
     * ⇒ 放开它等于造一个前端没有入口的字段，然后在报错里让用户去填它。</p>
     *
     * <h3>为什么 MASS 兜底不能在这一层算出来（如实标注不可判，⛔ 不兜一个假数）</h3>
     *
     * <p>本方法是<b>纯设计期</b>函数：入参只有一张 workflow 定义图。实测质量是
     * <b>运行期</b>产物 —— 报工时每条产出行的 {@code productWeight} / 数量，
     * 由 {@code ProcessSheetServiceImpl#resolveCostAllocationPlan} 裁定
     * （{@code EXPLICIT_RATIO} → {@code MASS} → {@code QUANTITY}，都不成立则拒答）。
     * 那条路上「用户显式填比例」是<b>有真实入口</b>的：
     * {@code ProcessOutputTable.vue} 每个产出行的 {@code v-model="line.costAllocationRatio"}。
     * 设计期没有任何一条边能拿到它。</p>
     *
     * <p>⇒ 这里唯一诚实的动作是<b>把「不可判」标出来</b>（{@code ratio == null} +
     * {@code basis = REPORTED_MASS}），让需要一个数的下游据此选择：
     * BOM 成本试算走 {@code markFamilyCostIncomplete}（诚实留空，⛔ 不塌成 ¥0），
     * 结单闸 {@code OUTPUT_COST_ALLOCATION_RATIO_REQUIRED} 拒答。</p>
     *
     * <p>⚠️ {@code REPORTED_MASS} 下仍然有一个 {@code MAIN}：那是 <b>BOM Family 的结构锚点</b>
     * （谁持有 {@code sharedRecipeId}、谁挂共享投入槽），<b>不是成本裁定</b> —— 它的
     * {@code costAllocationRatio} 是 null，拿不到任何钱。锚点必须确定性可复现，
     * 所以取排序后的第一个非副产终端；<b>字典序只决定「哪张 BOM 记录当锚」，不再决定「谁拿钱」。</b></p>
     */
    public static List<TerminalOutput> resolveTerminalOutputs(ProductProcessWorkflowDTO definition) {
        Map<String, ProductProcessWorkflowDTO.Node> nodesById = definition.getNodes().stream()
                .collect(Collectors.toMap(ProductProcessWorkflowDTO.Node::getId, Function.identity(),
                        (left, right) -> left, LinkedHashMap::new));
        Map<String, List<ProductProcessWorkflowDTO.Edge>> outgoing = definition.getEdges().stream()
                .filter(edge -> !WorkflowControlledReturnEdges.isClosedReturn(edge, nodesById, definition.getEdges()))
                .collect(Collectors.groupingBy(ProductProcessWorkflowDTO.Edge::getSource));
        Map<String, List<ProductProcessWorkflowDTO.Edge>> incoming = definition.getEdges().stream()
                .filter(edge -> !WorkflowControlledReturnEdges.isClosedReturn(edge, nodesById, definition.getEdges()))
                .collect(Collectors.groupingBy(ProductProcessWorkflowDTO.Edge::getTarget));
        List<ProductProcessWorkflowDTO.Node> terminals = definition.getNodes().stream()
                .filter(node -> "FINISHED_GOOD".equals(node.getKind()))
                .filter(node -> outgoing.getOrDefault(node.getId(), List.of()).isEmpty())
                .sorted(Comparator.comparing(ProductProcessWorkflowDTO.Node::getId))
                .toList();
        if (terminals.isEmpty()) {
            throw invalid(409, ErrorMessages.text("bom.terminalOutputRequired"), "BOM_WORKFLOW_TERMINAL_OUTPUT_REQUIRED")
                    .withHint(ErrorMessages.text("bom.terminalOutputRequiredHint"));
        }

        // 「这个终端是不是副产」——⛔ 不新造判据, 走全仓唯一那条(物料节点 data.isByproduct)。
        // ⚠️ 与 WorkflowTopologyClassifier 的差别是刻意的: 那边把副产【排除出】终端产出清单
        //    (它回答「这条工艺产出哪些成品」), 这里把副产【留在】清单里但标成 BY_PRODUCT
        //    (它回答「每个终端各要一张什么角色的 BOM 行」)。两个问题, 一份判据。
        List<Boolean> byproductFlags = terminals.stream()
                .map(terminal -> terminal.getData() != null
                        && WorkflowByproductNodes.isByproductFlag(terminal.getData().get("isByproduct")))
                .toList();
        long costBearingCount = byproductFlags.stream().filter(flag -> !flag).count();
        // 锚点 = 排序后第一个【非副产】终端。它只决定哪张 BOM 记录当 Family 的结构锚,
        // ⛔ 不决定谁拿钱 —— 多联产品时它的比例同样是 null。
        int anchorIndex = byproductFlags.indexOf(Boolean.FALSE);

        List<TerminalOutput> outputs = new ArrayList<>();
        for (int terminalIndex = 0; terminalIndex < terminals.size(); terminalIndex++) {
            ProductProcessWorkflowDTO.Node terminal = terminals.get(terminalIndex);
            String productTypeId = string(terminal.getData(), "skuId");
            List<ProductProcessWorkflowDTO.Edge> producerEdges = incoming.getOrDefault(terminal.getId(), List.of());
            if (productTypeId == null || producerEdges.size() != 1) {
                throw invalid(409, ErrorMessages.text("bom.terminalOutputInvalid"),
                        "BOM_WORKFLOW_TERMINAL_OUTPUT_INVALID").withHint(ErrorMessages.text("bom.terminalOutputInvalidHint"));
            }
            ProductProcessWorkflowDTO.Edge producerEdge = producerEdges.getFirst();
            ProductProcessWorkflowDTO.Node process = nodesById.get(producerEdge.getSource());
            Map<?, ?> outputPort = processPort(process, producerEdge.getSourceHandle(), "OUTPUT");
            String roleValue = value(outputPort.get("outputRole"));
            BigDecimal ratio = decimal(outputPort.get("costAllocationRatio"));
            CostAllocationBasis basis = CostAllocationBasis.DECLARED;
            if (WorkflowActualIoSemantics.enabled(process)) {
                // ⛔ 这里原来是 terminalIndex == 0 ? (MAIN,100) : (BY_PRODUCT,0) —— 字典序发钱,
                //    而且把第 2 个正经成品无声标成副产品(客户 2026-07-31 现场就撞在这上面)。
                if (byproductFlags.get(terminalIndex)) {
                    roleValue = "BY_PRODUCT";
                    ratio = BigDecimal.ZERO;
                } else if (costBearingCount == 1) {
                    roleValue = "MAIN";
                    ratio = new BigDecimal("100");
                } else {
                    // 两个及以上都是正经成品 ⇒ 联产品。设计期算不出各自占比, 如实留空。
                    roleValue = terminalIndex == anchorIndex ? "MAIN" : "CO_PRODUCT";
                    ratio = null;
                    basis = CostAllocationBasis.REPORTED_MASS;
                }
            } else if (terminals.size() == 1) {
                roleValue = roleValue == null ? "MAIN" : roleValue;
                ratio = ratio == null ? new BigDecimal("100") : ratio;
            }
            boolean ratioContractOk = basis == CostAllocationBasis.REPORTED_MASS
                    ? ratio == null
                    : ratio != null
                            && ("BY_PRODUCT".equals(roleValue) ? ratio.signum() == 0 : ratio.signum() > 0);
            if (roleValue == null || !OUTPUT_ROLES.contains(roleValue) || !ratioContractOk) {
                throw invalid(409, ErrorMessages.text("bom.outputRolesRequired"),
                        "BOM_WORKFLOW_MULTI_OUTPUT_CONTRACT_REQUIRED").withHint(ErrorMessages.text("bom.outputRolesHint"));
            }
            String unit = value(outputPort.get("unit"));
            if (unit == null) unit = string(terminal.getData(), "baseUnit");
            if (unit == null) {
                throw invalid(409, ErrorMessages.text("bom.terminalUnitMissing"),
                        "BOM_WORKFLOW_TERMINAL_UNIT_REQUIRED").withHint(ErrorMessages.text("bom.terminalUnitMissingHint"));
            }
            outputs.add(new TerminalOutput(
                    terminal.getId(),
                    productTypeId,
                    producerEdge.getSource(),
                    producerEdge.getSourceHandle(),
                    BomRecipe.OutputRole.valueOf(roleValue),
                    ratio,
                    unit,
                    basis));
        }
        long mainCount = outputs.stream().filter(output -> output.outputRole() == BomRecipe.OutputRole.MAIN).count();
        boolean reportedMass = outputs.stream()
                .anyMatch(output -> output.costAllocationBasis() == CostAllocationBasis.REPORTED_MASS);
        if (reportedMass) {
            // 兜底口径下每个终端只允许两种形态, ⛔ 不许混进第三种:
            //   · 副产: BY_PRODUCT + 比例 0 (用户标的, 走 NRV 抵扣, 不参与分摊)
            //   · 计价产出: MAIN(锚点)/CO_PRODUCT + 比例 null (设计期不可判)
            // 「合计 100%」在这一支无意义 —— ⛔ 不能把 null 当 0 加起来凑那个数。
            boolean shapeOk = outputs.stream().allMatch(output ->
                    output.outputRole() == BomRecipe.OutputRole.BY_PRODUCT
                            ? output.costAllocationBasis() == CostAllocationBasis.DECLARED
                                    && output.costAllocationRatio() != null
                                    && output.costAllocationRatio().signum() == 0
                            : output.costAllocationBasis() == CostAllocationBasis.REPORTED_MASS
                                    && output.costAllocationRatio() == null);
            if (!shapeOk || mainCount != 1) {
                throw invalid(409, ErrorMessages.text("bom.outputRolesInvalid"),
                        "BOM_WORKFLOW_MULTI_OUTPUT_CONTRACT_INVALID").withHint(ErrorMessages.text("bom.outputRolesHint"));
            }
            return List.copyOf(outputs);
        }
        BigDecimal total = outputs.stream().map(TerminalOutput::costAllocationRatio)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (mainCount != 1 || total.compareTo(new BigDecimal("100")) != 0) {
            throw invalid(409, ErrorMessages.text("bom.outputRolesInvalid"),
                    "BOM_WORKFLOW_MULTI_OUTPUT_CONTRACT_INVALID").withHint(ErrorMessages.text("bom.outputRolesHint"));
        }
        return List.copyOf(outputs);
    }

    /** Logical raw input slots generated from the exact target-SKU reverse slice. */
    public static List<InputSlot> resolveInputSlots(PinnedWorkflowGraph graph) {
        Map<String, ProductProcessWorkflowDTO.Node> nodesById = graph.nodes().stream()
                .collect(Collectors.toMap(ProductProcessWorkflowDTO.Node::getId, Function.identity(),
                        (left, right) -> left, LinkedHashMap::new));
        List<InputSlot> slots = new ArrayList<>();
        int order = 0;
        for (ProductProcessWorkflowDTO.Edge edge : graph.edges()) {
            ProductProcessWorkflowDTO.Node source = nodesById.get(edge.getSource());
            ProductProcessWorkflowDTO.Node target = nodesById.get(edge.getTarget());
            if (source == null || target == null
                    || !"RAW_MATERIAL".equals(source.getKind())
                    || !"PROCESS".equals(target.getKind())) {
                continue;
            }
            Map<?, ?> port = processPort(target, edge.getTargetHandle(), "INPUT");
            slots.add(new InputSlot(
                    source.getId(),
                    string(source.getData(), "skuId"),
                    target.getId(),
                    edge.getTargetHandle(),
                    edge.getId(),
                    value(port.get("unit")),
                    ++order));
        }
        if (slots.isEmpty()) {
            // 🔴 2026-08-26: 这条原来<b>只有 message、没有 actionHint</b>, 结果是用户
            // 什么都看不到 —— 不是「看到了一条读不懂的话」, 是<b>整条被吞掉</b>:
            //
            //   web-admin/src/api/request.ts
            //     const isVanillaOptimisticLock = status === 409
            //         && !rich.actionHint && !rich.hintTarget;      // ← 双空即判乐观锁
            //     if (!_silent && !isVanillaOptimisticLock && ...) showRichError(...)
            //
            // 而 hintTarget 就算填了也到不了前端: ApiResponse.errorWithCode(...) 没有
            // hintTarget 形参(见 dto/common/ApiResponse.java), 凡是带 errorCode 的异常
            // 一律把它丢掉。⇒ 判据落在 actionHint 一个字段上, 它空 = 这条报错不可见。
            //
            // ✅ 2026-08-27 订正: 上面这段**已经不成立了** —— PR #194 给
            //    ApiResponse.errorWithCode 加了 6 参重载并让 GlobalExceptionHandler
            //    透传 e.getHintTarget()。当时全仓有 380 条 throw 同时设了 errorCode 和
            //    hintTarget, 那个 hintTarget 全被丢掉, 用户看到的是一个点了没反应的
            //    「去处理」按钮。现在 hintTarget 到得了前端了。
            //    ⚠️ 保留原文是为了留痕(它准确描述了写它那天的事实), 但**别再照它下结论**。
            // 发布链路更彻底: ProductProcessWorkflowEditor 的 isWorkflowBomSyncRace
            // 按 `BOM_WORKFLOW_` 前缀匹配后 return 且不补 toast, 两头同时静默。
            //
            // ⚠️ 措辞同时要改。原文「目标 SKU 路径没有可配置的原料投入槽」三个词全是黑话
            // (目标 SKU 路径 / 可配置 / 投入槽), 判据是「用户能不能照着这句话做对下一步」,
            // 所以说清**缺什么**(工艺图上一根原料都没接) 和 **去哪补**(回工艺图连到工序投入口)。
            throw invalid(409, ErrorMessages.text("bom.rawInputMissing"),
                    "BOM_WORKFLOW_INPUT_SLOT_REQUIRED")
                    .withHint(ErrorMessages.text("bom.rawInputMissingHint"))
                    .withHintTarget("workflow");
        }
        return List.copyOf(slots);
    }

    private void validateStableUpgrade(
            ProductProcessWorkflowDTO oldDefinition,
            PinnedWorkflowGraph oldGraph,
            ProductProcessWorkflowDTO newDefinition,
            PinnedWorkflowGraph newGraph) {
        List<String> conflicts = new ArrayList<>();
        List<InputSlot> oldSlots = resolveInputSlots(oldGraph);
        List<InputSlot> newSlots = resolveInputSlots(newGraph);
        Map<String, List<InputSlot>> newByMaterial = newSlots.stream()
                .collect(Collectors.groupingBy(
                        InputSlot::materialTypeId,
                        LinkedHashMap::new,
                        Collectors.toList()));
        for (Map.Entry<String, List<InputSlot>> entry : newByMaterial.entrySet()) {
            if (entry.getKey() == null || entry.getValue().size() != 1) {
                conflicts.add(ErrorMessages.text("bom.upgradeDuplicateInput", "material", inputMaterialLabel(newGraph, entry.getValue().getFirst())));
            }
        }
        for (InputSlot oldSlot : oldSlots) {
            List<InputSlot> candidates = newByMaterial.getOrDefault(oldSlot.materialTypeId(), List.of());
            if (candidates.size() != 1) {
                conflicts.add(ErrorMessages.text("bom.upgradeUnmappedInput", "material", inputMaterialLabel(oldGraph, oldSlot)));
                continue;
            }
            if (!sameUnit(oldSlot.unit(), candidates.getFirst().unit())) {
                conflicts.add(ErrorMessages.text("bom.upgradeUnitMismatch", "material", inputMaterialLabel(oldGraph, oldSlot)));
            }
        }
        if (!conflicts.isEmpty()) {
            String detail = conflicts.stream().limit(6).collect(Collectors.joining(" / "));
            throw invalid(409, ErrorMessages.text("bom.upgradeConflict", "details", detail),
                    "BOM_WORKFLOW_UPGRADE_CONFLICT")
                    .withHint(ErrorMessages.text("bom.upgradeConflictHint"));
        }
    }

    private static String inputMaterialLabel(PinnedWorkflowGraph graph, InputSlot slot) {
        return graph.nodes().stream()
                .filter(node -> Objects.equals(slot.materialNodeId(), node.getId()))
                .map(node -> string(node.getData(), "name"))
                .filter(StringUtils::hasText)
                .findFirst()
                .orElseGet(() -> ErrorMessages.text("bom.unnamedMaterial"));
    }

    public static boolean unitsCompatible(String left, String right) {
        return sameUnit(left, right);
    }

    private static Map<String, Map<?, ?>> processPorts(ProductProcessWorkflowDTO.Node process) {
        if (process == null || process.getData() == null
                || !(process.getData().get("ports") instanceof List<?> ports)) {
            return Map.of();
        }
        LinkedHashMap<String, Map<?, ?>> result = new LinkedHashMap<>();
        for (Object raw : ports) {
            if (raw instanceof Map<?, ?> port && value(port.get("id")) != null) {
                result.put(value(port.get("id")), port);
            }
        }
        return result;
    }

    private static Map<?, ?> processPort(
            ProductProcessWorkflowDTO.Node process, String portId, String direction) {
        Map<?, ?> port = processPorts(process).get(portId);
        if (port == null || !direction.equals(value(port.get("direction")))) {
            throw invalid(409, ErrorMessages.text("bom.portBindingInvalid"),
                    "BOM_WORKFLOW_PORT_BINDING_INVALID").withHint(ErrorMessages.text("bom.portBindingInvalidHint"));
        }
        return port;
    }

    private static boolean sameUnit(String left, String right) {
        if (left == null || right == null) return false;
        return canonicalUnit(left).equals(canonicalUnit(right));
    }

    /**
     * Workflow snapshots historically store display labels while BOM rows store canonical codes,
     * so both sides go through the unit contract before deciding that a material input disappeared
     * during slot re-keying.
     *
     * <p>⚠️ 这里原来是**手抄的一份** 21 组别名表。抄出来的表会漂，而且已经漂了:
     * 权威表里 {@code crate} 的别名是「框、筐」，抄本写的是「筐、篮」——「框」在抄本里落 default
     * 成了它自己，「篮」则是抄本独有。改成直接问权威表，从此不会再漂。</p>
     *
     * <p>NFKC 归一保留: 快照里出现过全角/兼容字符, 权威表的 key 是半角的。</p>
     */
    private static String canonicalUnit(String value) {
        // NFKC 先做: 快照里出现过全角/兼容字符, 权威表的 key 是半角的。
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC);
        // ⚠️ 这一处**刻意**用 canonicalCodeOrRaw (把 件/个/只 一并折成 pcs), 而不是
        // crossLanguageCode。快照 slot re-keying 判的是「这个投入槽位还在不在」, 本就要认
        // 本地化写法 —— 见 BomWorkflowRevisionServiceTest
        // #localizedCountUnitMatchesCanonicalBomUnitDuringStableSlotRekeying:
        //     unitsCompatible("pcs","只") / ("个","只") 都断言为 true。
        // #1976「一只 ≠ 一件」管的是**数量/库存换算**(见 ProductionStockAllocationServiceImpl),
        // 不管槽位匹配; 两者别混。
        return com.cretas.aims.service.unit.impl.UnitContractServiceImpl.canonicalCodeOrRaw(normalized);
    }

    private static BigDecimal decimal(Object value) {
        if (value instanceof Number number) return new BigDecimal(number.toString());
        if (value instanceof String text) {
            try { return new BigDecimal(text); } catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }

    private static double coordinate(ProductProcessWorkflowDTO.Node node, boolean x) {
        if (node == null || node.getPosition() == null) return Double.MAX_VALUE;
        Double value = x ? node.getPosition().getX() : node.getPosition().getY();
        return value == null ? Double.MAX_VALUE : value;
    }

    private static String string(Map<String, Object> data, String key) {
        return data == null ? null : value(data.get(key));
    }

    private static String value(Object value) {
        if (value == null) return null;
        String text = String.valueOf(value).trim();
        return text.isEmpty() || "null".equalsIgnoreCase(text) ? null : text;
    }

    private boolean isEnabled(Optional<ProductProcessWorkflowActivation> activation, Long workflowId) {
        return activation.map(row -> workflowId.equals(row.getActiveWorkflowId())).orElse(false);
    }

    private BomRecipe requireRecipe(String factoryId, String recipeId) {
        return recipeRepository.findById(recipeId)
                .filter(recipe -> factoryId.equals(recipe.getFactoryId()))
                .orElseThrow(() -> invalid(404, "BOM 不存在于当前工厂", "BOM_WORKFLOW_RECIPE_NOT_FOUND"));
    }

    private <T> T read(String json, TypeReference<T> type, String field) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException error) {
            throw new BusinessException(500, "BOM 固定的 Workflow " + field + " 快照损坏", error)
                    .withCode("BOM_WORKFLOW_SNAPSHOT_INVALID");
        }
    }

    private static BusinessException invalid(int status, String message, String code) {
        return new BusinessException(status, message).withCode(code).withSeverity("warning");
    }

    /**
     * 这一条终端产出的成本比例<b>是谁定的</b> —— 来源标记，不是又一份口径。
     *
     * <p>本仓的账：<b>每条读数都要带来源标记，否则分不清「相等」是因为真的相等，
     * 还是因为它们本来就是同一个东西。</b>这里的具体表现是：
     * {@code costAllocationRatio == null} 单看有两种可能 ——「用户没配」和「设计期不可判」，
     * 而这两种的下一步完全不同。把来源写出来，下游就不用猜。</p>
     */
    public enum CostAllocationBasis {
        /** 端口上显式声明的比例（或单产出的 100% 恒等式）。合计必须是 100%。 */
        DECLARED,
        /**
         * 设计期不可判：谁分多少要看<b>报工实测</b>。
         * {@code costAllocationRatio} 必然为 {@code null} —— ⛔ 不许在这一层兜一个数。
         *
         * <p>实际那个数由 {@code ProcessSheetServiceImpl#resolveCostAllocationPlan} 在报工时算：
         * 优先实测质量（{@code basis=MASS}），拿不到质量退同单位数量（{@code QUANTITY}），
         * 两者都不成立就拒答并要求人工填比例。</p>
         */
        REPORTED_MASS
    }

    public record TerminalOutput(
            String terminalNodeId,
            String productTypeId,
            String producerProcessNodeId,
            String outputPortId,
            BomRecipe.OutputRole outputRole,
            BigDecimal costAllocationRatio,
            String outputUnit,
            CostAllocationBasis costAllocationBasis) { }

    public record CostScopeProfile(
            String costScope,
            List<String> terminalNodeIds,
            List<String> productTypeIds) {
        public String costScopeKey() {
            return canonicalCostScopeKey(terminalNodeIds);
        }
    }

    public record InputSlot(
            String materialNodeId,
            String materialTypeId,
            String processNodeId,
            String inputPortId,
            String edgeId,
            String unit,
            int order) { }

    public record WorkflowBinding(
            ProductProcessWorkflowRevision revision,
            ProductProcessWorkflowDTO definition,
            PinnedWorkflowGraph graph,
            List<TerminalOutput> terminalOutputs,
            TerminalOutput target) { }
}
