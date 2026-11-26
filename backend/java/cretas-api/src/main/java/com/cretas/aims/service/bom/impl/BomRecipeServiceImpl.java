package com.cretas.aims.service.bom.impl;

import com.cretas.aims.dto.bom.BomSeasoningResponse;
import com.cretas.aims.dto.bom.BomSeasoningSaveRequest;
import com.cretas.aims.dto.bom.BomFamilyOutputCostingResponse;
import com.cretas.aims.dto.bom.BomSeasoningSaveRequest.SeasoningItemDTO;
import com.cretas.aims.dto.bom.CreateBomRecipeRequest;
import com.cretas.aims.dto.bom.CreateBomRecipeRequest.BomRecipeItemDTO;
import com.cretas.aims.dto.bom.UpdateBomRecipeRequest;
import com.cretas.aims.dto.bom.UpdateBomFamilyOutputCostingRequest;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.dto.ProductProcessWorkflowDTO;
import com.cretas.aims.dto.workflow.WorkflowBomSyncPreflightResponse.SyncIssue;
import com.cretas.aims.entity.ProductProcessWorkflowRevision;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.bom.BomRecipeItem;
import com.cretas.aims.entity.bom.BomRecipeItemCostCorrection;
import com.cretas.aims.entity.bom.BomSeasoningItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductProcessWorkflowActivationRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.bom.BomRecipeItemCostCorrectionRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.bom.BomSeasoningItemRepository;
import com.cretas.aims.repository.bom.BomProcessInjectionConfigRepository;
import com.cretas.aims.repository.product.ProductPackagingSpecRepository;
import com.cretas.aims.entity.product.ProductPackagingSpec;
import com.cretas.aims.entity.bom.BomProcessInjectionConfig;
import com.cretas.aims.dto.bom.ProcessInjectionConfigDTO;
import com.cretas.aims.service.bom.BomRecipeHeadLocks;
import com.cretas.aims.service.bom.BomRecipeService;
import com.cretas.aims.service.bom.BomItemSubstituteService;
import com.cretas.aims.service.bom.BomWorkflowRevisionService;
import com.cretas.aims.service.bom.NestedBomCostService;
import com.cretas.aims.service.uom.MaterialUomConverter;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.UnitNormalizationResult;
import com.cretas.aims.service.validation.ProductConfigurationReadinessService;
import com.cretas.aims.service.workflow.PinnedWorkflowGraph;
import com.cretas.aims.blueprint.activation.AssemblyActivationActorResolver;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * BomRecipeService implementation (Track D1 / M-BOM-1).
 *
 * <p>状态机:
 * <pre>
 *   DRAFT ─→ ACTIVE (activate; 同产品其他 is_current=true 设为 false)
 *     │       │
 *     │       ↓
 *     └─→ ARCHIVED (archive; is_current=false)
 *
 *   DRAFT 可 delete (softDelete);
 *   ACTIVE/ARCHIVED 不可 delete (用 archive 替代).
 * </pre>
 *
 * @author Cretas Team / Track D1
 * @since 2026-05-14
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BomRecipeServiceImpl implements BomRecipeService {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AssemblyActivationActorResolver actorResolver;

    private static final DateTimeFormatter CODE_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final int MAX_VERSIONS_PER_PRODUCT = 10;
    private static final Set<String> ACTIVE_COST_CORRECTION_ROLES = Set.of(
            "factory_super_admin", "factory_admin", "finance_manager");

    private final BomRecipeRepository recipeRepo;
    private final BomRecipeItemRepository itemRepo;
    private final BomRecipeItemCostCorrectionRepository itemCostCorrectionRepo;
    private final ProductTypeRepository productTypeRepo;
    private final RawMaterialTypeRepository materialTypeRepo;
    private final MaterialUomConverter materialUomConverter;
    private final UnitContractService unitContractService;
    private final ProductPackagingSpecRepository packagingSpecRepository;
    private final ProductConfigurationReadinessService readinessService;
    private final BomWorkflowRevisionService bomWorkflowRevisionService;
    private final BomItemSubstituteService substituteService;
    /** SP1: 嵌套 BOM 成本聚合 (组合装/先做后用). */
    private final NestedBomCostService nestedBomCostService;
    /** U5: BOM 调料明细 repo (BOM 统管配方+锅序, 2026-06-24). */
    private final BomSeasoningItemRepository seasoningItemRepo;
    private final BomProcessInjectionConfigRepository processInjectionConfigRepo;
    /** 🔴 2026-08-09: 激活 BOM 前要确认它钉的工艺就是当前启用的那条(见 requireDraftMatchesEnabledWorkflow)。 */
    private final ProductProcessWorkflowActivationRepository workflowActivationRepo;

    @PersistenceContext
    private EntityManager entityManager;

    @Override
    @Transactional
    public BomRecipe ensureDraft(String factoryId, String productTypeId) {
        return ensureDraft(factoryId, productTypeId, null);
    }

    @Override
    @Transactional
    public BomRecipe ensureDraft(
            String factoryId, String productTypeId, Long workflowRevisionId) {
        return ensureDraft(factoryId, productTypeId, workflowRevisionId, false);
    }

    @Override
    @Transactional
    public BomRecipe ensureDraftForSeasoningRepair(
            String factoryId, String productTypeId, Long workflowRevisionId, String workflowRevisionHash) {
        bomWorkflowRevisionService.requireCurrentSeasoningRepairRevision(
                factoryId, workflowRevisionId, workflowRevisionHash);
        return ensureDraft(factoryId, productTypeId, workflowRevisionId);
    }

    @Override
    @Transactional
    public BomRecipe ensureDraft(
            String factoryId, String productTypeId, Long workflowRevisionId,
            boolean dropObsoleteInputs) {
        ProductType product = loadProductForUpdate(factoryId, productTypeId);
        validateProductOutputMetadata(product);
        // 红线 3 锁序「产品 → 草稿整族配方头」: 草稿会被对齐骨架 / 改绑 / 归档并重算整族成本, 先锁再读。
        for (String draftId : recipeRepo.findIdsByFactoryIdAndProductTypeIdAndStatus(
                factoryId, productTypeId, BomRecipe.Status.DRAFT)) {
            BomRecipeHeadLocks.lockWithFamily(entityManager, recipeRepo, factoryId, draftId);
        }

        List<BomRecipe> versions = recipeRepo
                .findByFactoryIdAndProductTypeIdOrderByVersionDesc(factoryId, productTypeId);
        List<BomRecipe> drafts = versions.stream()
                .filter(recipe -> recipe.getStatus() == BomRecipe.Status.DRAFT)
                .toList();
        List<BomRecipe> currentActive = versions.stream()
                .filter(recipe -> recipe.getStatus() == BomRecipe.Status.ACTIVE)
                .filter(recipe -> Boolean.TRUE.equals(recipe.getIsCurrent()))
                .toList();
        if (currentActive.size() > 1) {
            throw bomError(409,
                    "该产品存在多个当前生效 BOM，无法安全继续编辑",
                    "BOM_CURRENT_ACTIVE_AMBIGUOUS",
                    "请先修复版本状态，确保只有一个 ACTIVE/current 版本",
                    "bomVersions");
        }
        if (currentActive.size() == 1 && !drafts.isEmpty()) {
            BomRecipe active = currentActive.getFirst();
            List<BomRecipe> obsoleteDrafts = drafts.stream()
                    .filter(draft -> isDraftSupersededByActive(draft, active))
                    .toList();
            for (BomRecipe obsoleteDraft : obsoleteDrafts) {
                if (obsoleteDraft.getStatus() == BomRecipe.Status.DRAFT) {
                    archiveSupersededDraftFamily(factoryId, obsoleteDraft, active);
                }
            }
            if (!obsoleteDrafts.isEmpty()) {
                recipeRepo.flush();
                drafts = versions.stream()
                        .filter(recipe -> recipe.getStatus() == BomRecipe.Status.DRAFT)
                        .toList();
            }
        }
        if (drafts.size() > 1) {
            throw bomError(409,
                    "该产品存在多个 BOM 草稿，无法判断应继续编辑哪一个",
                    "BOM_MULTIPLE_DRAFTS",
                    "请先保留一个草稿并归档或删除其余草稿后重试",
                    "bomVersions");
        }
        if (drafts.size() == 1) {
            BomRecipe draft = drafts.get(0);
            if (draft.getWorkflowRevisionHash() == null) {
                BomWorkflowRevisionService.WorkflowBinding binding =
                        bindDraftAuthority(factoryId, draft, workflowRevisionId);
                initializeFamilyAndInputSkeletons(factoryId, draft, binding);
            } else if (workflowRevisionId != null
                    && !Objects.equals(workflowRevisionId, draft.getWorkflowRevisionId())) {
                draft = rebindDraftFamilyToExactRevision(factoryId, draft, workflowRevisionId);
            } else {
                assertPinnedDraft(factoryId, draft);
                if (workflowRevisionId != null) {
                    BomWorkflowRevisionService.WorkflowBinding exact =
                            bomWorkflowRevisionService.resolveExactBinding(
                                    factoryId, draft, workflowRevisionId);
                    if (!Objects.equals(
                            exact.revision().getRevisionHash(), draft.getWorkflowRevisionHash())) {
                        throw bomError(409,
                                "BOM 草稿固定的 Workflow 修订内容与画布请求不一致",
                                "BOM_WORKFLOW_REVISION_STALE",
                                "请刷新 Workflow 画布后重新进入 BOM",
                                "workflow");
                    }
                }
                List<BomRecipe> family = activationFamily(factoryId, draft);
                reconcileUpgradedInputSkeletons(factoryId, family, dropObsoleteInputs);
                validateFamilyContracts(factoryId, family);
            }
            List<BomRecipeItem> freshItems = itemRepo.findByRecipeIdOrderBySortOrderAsc(draft.getId());
            draft.getItems().clear();
            draft.getItems().addAll(freshItems);
            return draft;
        }

        assertVersionCapacity(factoryId, productTypeId);
        // 🔴 2026-08-12 (Steve): 「哪怕没有 active 版本也应该可以改 BOM ——
        //    因为 BOM 是和 workflow 版本在一起的, 不该有自己独立的版本设计。」
        //
        // 原来这里只有 versions.isEmpty() 走投影, 有版本但 0 个 ACTIVE 会掉到下面那道
        // 「没有唯一的当前生效 BOM」上被拒。可是那道闸防的是**克隆哪一个**的歧义 ——
        // 而 >1 的歧义在本方法上方(BOM_CURRENT_ACTIVE_AMBIGUOUS)就已经拦掉了,
        // 能走到这里的 `!= 1` **只可能是 == 0**: 没有可克隆的生产基线。
        //
        // 「没有基线」和「一条版本都没有」是同一种局面 —— 都应该照**当前画布 revision**
        // 投一份新草稿, 而不是让用户先去别处「修复版本状态」(那个动作同样没有界面)。
        // 这也正是画布权威、BOM 是投影的口径: 基线缺失时权威仍在画布上。
        //
        // 真机撞到的形状: 产品有历史版本(被归档/退役), 但当前没有 ACTIVE ——
        // 画布搭好了却连辅料都加不了, 且提示指向一个用户做不到的动作。
        if (versions.isEmpty() || currentActive.isEmpty()) {
            Integer latestVersion = versions.isEmpty() ? null : versions.get(0).getVersion();
            int nextVersion = latestVersion == null ? 1 : latestVersion + 1;
            BomRecipe draft = new BomRecipe();
            draft.setFactoryId(factoryId);
            draft.setRecipeCode(generateRecipeCode(factoryId));
            draft.setProductTypeId(productTypeId);
            draft.setProductName(product.getName());
            draft.setVersion(nextVersion);
            draft.setIsCurrent(false);
            draft.setOverallYieldRate(null);
            applyProductOutputSnapshot(draft, product);
            draft.setStatus(BomRecipe.Status.DRAFT);
            draft.setSourceType(BomRecipe.SourceType.MANUAL);
            draft.setTotalMaterialCost(BigDecimal.ZERO);
            draft.setTotalCost(BigDecimal.ZERO);
            draft = recipeRepo.saveAndFlush(draft);
            BomWorkflowRevisionService.WorkflowBinding binding =
                    bindDraftAuthority(factoryId, draft, workflowRevisionId);
            return initializeFamilyAndInputSkeletons(factoryId, draft, binding);
        }

        // 走到这里必然 currentActive.size() == 1: 0 个已在上面走投影, >1 已在方法上方拦掉。
        BomRecipe cloned = cloneRecipe(factoryId, currentActive.get(0).getId());
        if (workflowRevisionId != null
                && !Objects.equals(workflowRevisionId, cloned.getWorkflowRevisionId())) {
            return rebindDraftFamilyToExactRevision(
                    factoryId, cloned, workflowRevisionId, dropObsoleteInputs);
        }
        return cloned;
    }

    /**
     * A draft created before the current ACTIVE version became authoritative cannot safely be
     * resumed: it was cloned from an older production baseline. Archive it (never delete it) so a
     * new draft can be cloned from the exact current ACTIVE family.
     */
    private boolean isDraftSupersededByActive(BomRecipe draft, BomRecipe active) {
        if (draft.getVersion() != null
                && active.getVersion() != null
                && draft.getVersion() <= active.getVersion()) {
            return true;
        }
        return draft.getCreatedAt() != null
                && active.getActivatedAt() != null
                && !draft.getCreatedAt().isAfter(active.getActivatedAt());
    }

    private void archiveSupersededDraftFamily(
            String factoryId, BomRecipe obsoleteDraft, BomRecipe active) {
        List<BomRecipe> family = obsoleteDraft.getBomFamilyId() == null
                ? List.of(obsoleteDraft)
                : recipeRepo.findByFactoryIdAndBomFamilyIdAndStatusOrderByProductTypeIdAsc(
                        factoryId, obsoleteDraft.getBomFamilyId(), BomRecipe.Status.DRAFT);
        for (BomRecipe member : family) {
            member.setStatus(BomRecipe.Status.ARCHIVED);
            member.setIsCurrent(false);
            recipeRepo.save(member);
        }
        log.info(
                "Archived superseded BOM draft family before cloning current ACTIVE: factory={}, "
                        + "product={}, obsoleteDraft={}, obsoleteVersion={}, active={}, activeVersion={}, members={}",
                factoryId,
                obsoleteDraft.getProductTypeId(),
                obsoleteDraft.getId(),
                obsoleteDraft.getVersion(),
                active.getId(),
                active.getVersion(),
                family.size());
    }

    private BomWorkflowRevisionService.WorkflowBinding bindDraftAuthority(
            String factoryId, BomRecipe draft, Long workflowRevisionId) {
        return workflowRevisionId == null
                ? bomWorkflowRevisionService.autoBindUniqueDraft(factoryId, draft)
                : bomWorkflowRevisionService.bindExactRevision(
                        factoryId, draft, workflowRevisionId);
    }

    @Override
    @Transactional
    public BomRecipe createRecipe(String factoryId, CreateBomRecipeRequest req) {
        log.info("Creating BOM recipe: factory={}, product={}, items={}",
                factoryId, req.getProductTypeId(), req.getItems().size());

        assertVersionCapacity(factoryId, req.getProductTypeId());
        ProductType product = loadProductForUpdate(factoryId, req.getProductTypeId());
        validateProductOutputMetadata(product);
        BomRecipe recipe = new BomRecipe();
        recipe.setFactoryId(factoryId);
        recipe.setRecipeCode(generateRecipeCode(factoryId));
        recipe.setProductTypeId(req.getProductTypeId());
        recipe.setProductName(product.getName());
        recipe.setVersion(recipeRepo.findMaxVersion(factoryId, req.getProductTypeId()) + 1);
        // 草稿不占用“当前生效”槽位；只有 activateRecipe 能设置 isCurrent=true。
        recipe.setIsCurrent(false);
        // 🔴 2026-09-06 订正: 新建配方头不接收整体出成率初始值 —— null 就是「还没配」。
        // ⛔ 旧注释写「由正式批次报工历史自动学习」, #594 删掉自动 apply 之后已经不成立:
        //    要填只能去「标准出成率」页面人工写(BomYieldEstimateServiceImpl#recalculateApply)。
        recipe.setOverallYieldRate(null);
        applyProductOutputSnapshot(recipe, product);
        recipe.setStatus(BomRecipe.Status.DRAFT);
        recipe.setSourceType(req.getSourceType() != null ? req.getSourceType() : BomRecipe.SourceType.MANUAL);
        recipe.setSourceSampleId(req.getSourceSampleId());
        recipe.setNotes(req.getNotes());

        // First persist parent (UUID assigned by @PrePersist) to get recipe.id for items.
        recipe = recipeRepo.saveAndFlush(recipe);
        BomWorkflowRevisionService.WorkflowBinding binding =
                bomWorkflowRevisionService.autoBindUniqueDraft(factoryId, recipe);
        recipe = initializeFamilyAndInputSkeletons(factoryId, recipe, binding);

        // Merge the caller's rows into server-owned Workflow skeletons. Required logical slots
        // retain their stable identity and cannot be erased by create/import full payloads.
        mergeRequestedItems(factoryId, recipe, req.getItems());

        // Initial cost calculation (material cost only; labor/overhead deferred to Day 5).
        recomputeFamilyCosts(recipe);
        return recipeRepo.save(recipe);
    }

    @Override
    @Transactional
    public BomRecipe updateRecipe(String factoryId, String recipeId, UpdateBomRecipeRequest req) {
        BomRecipe recipe = lockProductsThenFamily(factoryId, recipeId);
        if (recipe.getStatus() != BomRecipe.Status.DRAFT) {
            throw new IllegalStateException(
                    "只有 DRAFT 状态的 BOM 配方可以修改; 当前 status=" + recipe.getStatus()
                    + ", 请克隆为新版本后再改");
        }
        assertPinnedDraft(factoryId, recipe);

        if (req.getProductName() != null) recipe.setProductName(req.getProductName());
        // 🔴 2026-09-06 订正: overallYieldRate 不是「系统学习字段」(#594 之后系统只出 PENDING 建议)。
        // 它是人工维护的标准值, 只是**不在这个入口**改 —— 走「标准出成率」页面
        // (BomYieldEstimateServiceImpl#recalculateApply, 带 BomChangeLog + 操作人 + 乐观锁)。
        ProductType product = loadProductForUpdate(factoryId, recipe.getProductTypeId());
        validateProductOutputMetadata(product);
        applyProductOutputSnapshot(recipe, product);
        if (req.getNotes() != null) recipe.setNotes(req.getNotes());

        // PUT replaces manual rows while merging server-owned Workflow input skeletons.
        if (req.getItems() != null) {
            if (familyForStatus(recipe).size() > 1) {
                throw bomError(409,
                        "多产出 BOM 不能从单个产出执行整表覆盖",
                        "BOM_FAMILY_FULL_REPLACE_FORBIDDEN",
                        "请逐条编辑物料；批量导入需使用支持完整 BOM Family 的专用入口",
                        "bomItems");
            }
            mergeRequestedItems(factoryId, recipe, req.getItems());
        }

        recomputeFamilyCosts(recipe);
        return recipeRepo.save(recipe);
    }

    @Override
    @Transactional
    public BomRecipe activateRecipe(String factoryId, String recipeId, Long operatorId) {
        // 对外入口(手动「生效该草稿」/ AI 工具 / Controller)一律没有「正在发布的工艺」。
        return activateRecipe(factoryId, recipeId, operatorId, null);
    }

    @Override
    @Transactional
    public BomRecipe activateRecipeAsActor(String factoryId, String recipeId,
                                            com.cretas.aims.security.ActorRef actor) {
        java.util.Objects.requireNonNull(actor, "Activation actor is required");
        if (actorResolver == null) {
            throw new BusinessException(403, "平台建厂配方转正服务未启用").withCode("ASSEMBLY_ACTIVATION_FORBIDDEN");
        }
        actorResolver.authorize(actor, factoryId, java.util.Set.of("factory-blueprint:activation:workflow"));
        BomRecipe activated = activateRecipe(factoryId, recipeId, actor.factoryUserId());
        // Audit the actual ACTIVE family, including members seen by activation
        // under READ COMMITTED. DRAFT members no longer exist after the transition.
        List<BomRecipe> family = activated.getBomFamilyId() == null ? List.of(activated)
                : recipeRepo.findByFactoryIdAndBomFamilyIdAndStatusOrderByProductTypeIdAsc(
                        factoryId, activated.getBomFamilyId(), BomRecipe.Status.ACTIVE);
        if (family.stream().noneMatch(member -> member.getId().equals(activated.getId()))) {
            throw bomError(409, "激活后的 BOM Family 未包含目标配方",
                    "BOM_FAMILY_ACTIVE_REQUIRED", "请刷新配方后重试", "bomFamily");
        }
        // Platform ids are deliberately never projected into activated_by (users.id).
        // The typed audit columns are the authoritative actor namespace.
        for (BomRecipe member : family) {
            if (member.getActivatedActorType() == null || member.getActivatedActorId() == null) {
                member.setActivationActor(actor);
                recipeRepo.save(member);
            }
        }
        return recipeRepo.findById(recipeId).orElse(activated);
    }

    /**
     * @param publishingWorkflowId 仅发布链路传入 —— 见
     *        {@link #requireDraftMatchesEnabledWorkflow(String, List, Long)}。
     */
    @Override
    @Transactional   // 终审 #509: 提成接口后自己必须带事务, 否则下一个非事务调用方会留下「2 ACTIVE + 2 DRAFT」半状态
    public BomRecipe activateRecipe(
            String factoryId, String recipeId, Long operatorId, Long publishingWorkflowId) {
        // 红线 3: 产品 (id 升序) → 整族配方头 (id 升序), 在第一次读配方之前。
        BomRecipe recipe = lockProductsThenFamily(factoryId, recipeId);
        if (recipe.getStatus() == BomRecipe.Status.ACTIVE && Boolean.TRUE.equals(recipe.getIsCurrent())) {
            throw new IllegalStateException("当前 BOM 已经生效，无需重复激活");
        }

        List<BomRecipe> family = activationFamily(factoryId, recipe);
        Map<String, Optional<ProductProcessWorkflowRevision>> upgrades = family.stream()
                .collect(java.util.stream.Collectors.toMap(
                        BomRecipe::getId,
                        member -> bomWorkflowRevisionService.findNewerCompatibleDraft(factoryId, member)));
        if (upgrades.values().stream().anyMatch(Optional::isPresent)) {
            Set<Long> targetRevisionIds = upgrades.values().stream()
                    .flatMap(Optional::stream)
                    .map(ProductProcessWorkflowRevision::getId)
                    .collect(java.util.stream.Collectors.toSet());
            if (upgrades.values().stream().anyMatch(Optional::isEmpty)
                    || targetRevisionIds.size() != 1) {
                throw bomError(409,
                        "同一 BOM Family 无法整体迁移到唯一 Workflow 修订",
                        "BOM_WORKFLOW_FAMILY_UPGRADE_INCONSISTENT",
                        "请刷新 Workflow 与 BOM Family 后重试",
                        "workflow");
            }
            for (BomRecipe member : family) {
                bomWorkflowRevisionService.upgradeToLatestCompatibleDraft(factoryId, member);
            }
        }
        // 🔴 2026-08-09 真机事故: 「生效该草稿」不校验版本线, 激活后系统进入不可用且无出口的状态。
        //
        // 上面的 findNewerCompatibleDraft 只在**同一条 workflow 记录内**找更新的修订。而改画布会按设计
        // 分叉出新的 workflow 记录(154 → 157 → 158), 于是遗留草稿仍钉着旧记录, 升级逻辑找不到、
        // 也不报错, 就带着旧钉子激活了。后果(真机复现):
        //   · 建生产计划 → 409 No active BOM family covers the exact Workflow revision and terminal set
        //   · 画布上发布按钮禁用(无改动)、另存为版本报「没有可另存的草稿」、页面无任何告警
        //   → 三条路全堵死, 只能改库救回来。
        //
        // 判据取 activation.activeWorkflowId(该产品当前启用的工艺记录), 与草稿钉的 workflowId 比对。
        // ⛔ fail closed: 宁可在这里拦住(用户还能回画布重新发布), 也不要激活出一个建不了计划的状态。
        requireDraftMatchesEnabledWorkflow(factoryId, family, publishingWorkflowId);

        // Also repair same-revision legacy drafts before validation. This is deterministic only:
        // exact stable tuple, a unique deleted predecessor, or a unique material+unit slot.
        reconcileUpgradedInputSkeletons(factoryId, family);
        validateFamilyContracts(factoryId, family);
        if (publishingWorkflowId != null) {
            var binding = bomWorkflowRevisionService.resolveExactBinding(
                    factoryId, recipe, recipe.getWorkflowRevisionId());
            RetainedCosts retained = planRetainedCosts(factoryId, recipe, family, binding);
            retainedCostIssues(factoryId, family, retained).stream().findFirst()
                    .ifPresent(issue -> { throw bomError(409, issue.getMessage(), issue.getCode(),
                            issue.getAction(), issue.getField()); });
            retained.items().stream()
                    .filter(row -> isNonPackagingSharedItem(row.item()))
                    .forEach(row -> row.item().setCostScopeKey(row.key()));
        }
        validateByProductCreditRules(family);
        recomputeFamilyCosts(recipe);
        for (BomRecipe member : family) {
            ProductType product = loadProductForUpdate(factoryId, member.getProductTypeId());
            validateProductOutputMetadata(product);
            validateRecipeOutputContract(factoryId, member, product);
            // 🔴 2026-08-03 (P4): 副产品成员<b>按设计没有自己的原料行</b>, 两道闸都要豁免。
            //
            // validateByProductCreditRules 就在上面几行, 白纸黑字规定副产品
            // 「不参与共享成本比例分摊, 分摊比例必须为 0%」+「必须填可变现净值做成本抵扣」——
            // 也就是<b>它不消耗自己的原料, 成本走 NRV 抵扣</b>。可这里却逐成员要求 ≥1 行原辅料,
            // 等于索要一份设计上就不该存在的数据 → 副产品成员必然撞
            // 「BOM 还没有任何原辅料或包材, 不能激活」。
            //
            // prod 实证 (2026-08-03): 全库 output_role=BY_PRODUCT 只有 1 份且仍是 DRAFT,
            // 而 MAIN 有 6 份 ACTIVE —— <b>这条产品路径从上线至今没走通过一次</b>。
            //
            // ⚠️ 两道闸都得豁免: validateActivatableItems 与
            // readinessService.requireBomCompleteForActivation(后者同样要求「至少配置一项主原料」)。
            // 只改一道还是过不去 —— 一个规则两处承载, 今晚已经踩过几次。
            // 主产出仍照常校验: family 循环里 MAIN 那条把关, 空 BOM 依然激活不了。
            // 🔴 2026-08-19 回归修复: 原来这里写死 `== BY_PRODUCT`。那是「非锚点成员」的**代理** ——
            //    坎 3 删掉「按节点 id 字典序自动编号」之后, 两个都不是副产的终端拿到
            //    MAIN + CO_PRODUCT, 代理失效, CO_PRODUCT 不再被豁免 ⇒ 多产出工作流发布不了
            //    (BOM_ACTIVATION_ITEMS_REQUIRED)。判据收敛到 BomRecipe.bearsOwnInputRows。
            if (!BomRecipe.bearsOwnInputRows(member.getOutputRole())) {
                continue;
            }
            validateActivatableItems(member);
            readinessService.requireBomCompleteForActivation(factoryId, member);
        }

        // Archive competing versions for every terminal output before making the new family current.
        archiveCompetingVersions(factoryId, family);
        recipeRepo.flush();

        LocalDateTime activatedAt = LocalDateTime.now();
        for (BomRecipe member : family) {
            member.setStatus(BomRecipe.Status.ACTIVE);
            member.setIsCurrent(true);
            member.setActivatedAt(activatedAt);
            member.setActivatedBy(operatorId);
            recipeRepo.save(member);
        }
        return family.stream().filter(member -> member.getId().equals(recipeId)).findFirst().orElse(recipe);
    }

    /**
     * 归档被新族替换的旧 ACTIVE 版本 (锁序第 5 步: 按配方 id 升序加锁并刷新)。
     *
     * <p>红线 3: 旧版本可能刚被调价批准 / 包材更正改过成本 (它们只锁旧族, 不锁产品)。配方头整行 UPDATE,
     * 所以这里写回的必须是加锁后读到的那份 —— 同步链路里克隆时已无锁读进上下文的旧对象, FOR UPDATE 查询
     * 不会刷新它, 只能 {@code refresh(PESSIMISTIC_WRITE)}。按 id 升序, 与锁整族头的顺序一致, 不成环。</p>
     */
    private void archiveCompetingVersions(String factoryId, List<BomRecipe> family) {
        java.util.Set<String> competingIds = new java.util.LinkedHashSet<>();
        for (BomRecipe member : family) {
            for (BomRecipe other : recipeRepo.findCompetingVersionsForActivation(
                    factoryId, member.getProductTypeId(), member.getId(), BomRecipe.Status.ACTIVE)) {
                competingIds.add(other.getId());
            }
        }
        // 红线 3 后续: 一条 FOR UPDATE 按 PG 的 ORDER BY id 锁 (与族锁同一比较规则), 加锁前读到的旧对象会被刷新
        for (BomRecipe other : BomRecipeHeadLocks.lockHeadsInIdOrder(
                entityManager, recipeRepo, factoryId, competingIds).values()) {
            if (other.getStatus() != BomRecipe.Status.ACTIVE) {
                continue;   // 加锁等待期间已被别的事务归档
            }
            other.setStatus(BomRecipe.Status.ARCHIVED);
            other.setIsCurrent(false);
            recipeRepo.save(other);
        }
    }

    /**
     * 副产品成本抵扣三条校验 —— 只对<b>用户真标的</b>副产品生效。
     *
     * <p>🔴 客户 2026-07-31 现场: 一对多 workflow(成品C + 成品D, <b>两个都是正经成品</b>)
     * 生成 BOM 后点「检查并生效」, 被这里拦下要求填「单位可变现净值」。</p>
     *
     * <p>根因: 「实际产出语义」下 {@code BomWorkflowRevisionService} <b>曾经</b>按节点 id 顺序
     * 自动编号 ({@code terminalIndex == 0 ? "MAIN" : "BY_PRODUCT"}), 那段代码自己注明这只是
     * 「compatibility-only storage metadata, <b>not authored or shown to users</b>」——
     * 于是第 2 个产出被无声标成副产品, 然后这里拿它当真, 要求一个用户从没被问过、
     * 界面上也找不到的字段。</p>
     *
     * <p>⚠️ 2026-08-18(坎 3): 那条编号规则已删, 没人声明时改成全族 {@code CO_PRODUCT} +
     * {@code ratio = null}。<b>本豁免仍然必须留着</b> —— prod 已经存了 15 行占位
     * {@code BY_PRODUCT}(ratio 全 0.0000, NRV 全 null), 它们读出来还是老形状。</p>
     *
     * <p>为什么可以直接豁免而不必先定成本口径: <b>真正的成本分摊不在 BOM 阶段</b> ——
     * 在报工时按「用户填的比例 / 重量 / 数量」分({@code ProcessSheetServiceImpl} 多产出分摊),
     * 那段<b>从头到尾没读过 {@code outputRole}</b>; {@code getOutputRole()} 的消费者也只在
     * BOM 域内部。所以这个占位标签不影响任何成本计算, 唯独会把用户拦在门外。</p>
     *
     * <p>⚠️ 副产的正式模型(标注副产 → 原料字典建 SKU → 落生产仓记重量 → <b>盘点时</b>标注
     * 与主产品的关联并按副产价值抵扣, 算抵扣后成本与利润)是 Steve 2026-07-31 定的方向,
     * <b>另行立项</b>。注意抵扣发生在<b>盘点</b>且以关联为前提, 不是 BOM 生效前填死一个 NRV ——
     * 所以这里不该为了「以后要抵扣」保留一道生效前的必填。</p>
     */
    private void validateByProductCreditRules(List<BomRecipe> family) {
        for (BomRecipe member : family) {
            // 唯一权威出口 —— 与 creditingByproductIds / 结单闸同一条判据。
            if (!bomWorkflowRevisionService.creditsAsByProduct(member.getFactoryId(), member)) continue;
            if (member.getCostAllocationRatio() == null
                    || member.getCostAllocationRatio().compareTo(BigDecimal.ZERO) != 0) {
                throw bomError(409,
                        "副产品不参与共享成本比例分摊，分摊比例必须为 0%",
                        "BOM_BY_PRODUCT_ALLOCATION_MUST_BE_ZERO",
                        "请在 Workflow 中把副产品分摊比例设为 0",
                        "costAllocationRatio");
            }
            if (member.getByproductNrvUnitPrice() == null
                    || member.getByproductNrvUnitPrice().compareTo(BigDecimal.ZERO) <= 0) {
                throw bomError(409,
                        "副产品缺少单位可变现净值，无法计算成本抵扣",
                        "BOM_BY_PRODUCT_NRV_REQUIRED",
                        "请填写副产品预计售价扣除后续加工、销售费用后的单位净值",
                        "byproductNrvUnitPrice");
            }
            if (member.getOutputQuantityPerUnit() == null
                    || member.getOutputQuantityPerUnit().compareTo(BigDecimal.ZERO) <= 0) {
                throw bomError(409,
                        "副产品缺少本批次基准产出数量，无法计算成本抵扣",
                        "BOM_BY_PRODUCT_OUTPUT_QUANTITY_REQUIRED",
                        "请先补齐副产品的产出数量与单位",
                        "outputQuantityPerUnit");
            }
        }
    }

    @Override
    @Transactional
    public BomRecipe cloneRecipe(String factoryId, String recipeId) {
        // 红线 3 后续: 先按 id 升序锁整个源族再读。之后 cloneRelations 会逐个成员 (主产在前) 锁「源头 + 新克隆」,
        // 不先锁源族的话, 这个顺序与调价 / 包材更正等按 id 升序锁同一族的路径相反, PG 会判死锁。
        BomRecipe source = lockFamilyForCostWrite(factoryId, recipeId);
        if (source.getWorkflowRevisionHash() == null) {
            throw bomError(409, "历史 BOM 未固定可证明的 Workflow 修订，不能静默克隆",
                    "BOM_WORKFLOW_LEGACY_MIGRATION_REQUIRED",
                    "请先执行确定性迁移；存在歧义时返回 Workflow 人工处理", "workflow");
        }
        List<BomRecipe> family = source.getBomFamilyId() == null
                ? List.of(source)
                : recipeRepo.findByFactoryIdAndBomFamilyIdOrderByProductTypeIdAscVersionDesc(
                        factoryId, source.getBomFamilyId()).stream()
                        .filter(member -> Objects.equals(source.getWorkflowRevisionId(), member.getWorkflowRevisionId()))
                        .filter(member -> member.getStatus() == source.getStatus())
                        .toList();
        for (BomRecipe member : family) {
            assertVersionCapacity(factoryId, member.getProductTypeId());
        }
        String newFamilyId = UUID.randomUUID().toString();
        // 红线 3: 克隆出的是本事务新建的族, 别的事务看不见; 源族已在入口按 id 升序锁住 (复制的是锁内的已提交行)。
        BomRecipeHeadLocks.registerCreatedFamily(factoryId, newFamilyId);
        List<BomRecipe> ordered = family.stream()
                .sorted(Comparator.comparing((BomRecipe member) ->
                        member.getOutputRole() != BomRecipe.OutputRole.MAIN))
                .toList();
        BomRecipe mainClone = null;
        Map<String, BomRecipe> clonesBySourceId = new HashMap<>();
        for (BomRecipe member : ordered) {
            String sharedCloneId = mainClone == null ? null : mainClone.getId();
            BomRecipe clone = cloneRecipeInternal(factoryId, member, newFamilyId, sharedCloneId);
            if (member.getOutputRole() == BomRecipe.OutputRole.MAIN || ordered.size() == 1) {
                mainClone = clone;
                clone.setSharedRecipeId(clone.getId());
                recipeRepo.save(clone);
            }
            clonesBySourceId.put(member.getId(), clone);
        }
        BomRecipe selected = clonesBySourceId.get(source.getId());
        recomputeFamilyCosts(selected);
        return selected;
    }

    @Override
    @Transactional
    public BomRecipe upgradeWorkflowRevision(String factoryId, String recipeId) {
        // 红线 3: 草稿会被就地升级并重算整族; 生效版本则克隆 (新族) —— 统一先锁源族再读。
        BomRecipe source = lockFamilyForCostWrite(factoryId, recipeId);
        BomRecipe editable = source.getStatus() == BomRecipe.Status.DRAFT
                ? source : cloneRecipe(factoryId, recipeId);
        List<BomRecipe> family = editable.getBomFamilyId() == null
                ? List.of(editable)
                : recipeRepo.findByFactoryIdAndBomFamilyIdAndStatusOrderByProductTypeIdAsc(
                        factoryId, editable.getBomFamilyId(), BomRecipe.Status.DRAFT);
        for (BomRecipe member : family) {
            bomWorkflowRevisionService.upgradeToLatestCompatibleDraft(factoryId, member);
        }
        reconcileUpgradedInputSkeletons(factoryId, family);
        validateFamilyContracts(factoryId, family);
        recomputeFamilyCosts(editable);
        return recipeRepo.findById(editable.getId()).orElse(editable);
    }

    /**
     * Rebind a complete editable Family to the exact Workflow canvas revision.
     *
     * <p>The exact revision is authoritative. Existing output members are reused, newly introduced
     * outputs get a sibling draft, and removed outputs fail closed because silently discarding their
     * operator configuration is not safe. Input ownership and substitutes are reconciled together.
     */
    private BomRecipe rebindDraftFamilyToExactRevision(
            String factoryId, BomRecipe requested, Long targetRevisionId) {
        return rebindDraftFamilyToExactRevision(factoryId, requested, targetRevisionId, false);
    }

    private BomRecipe rebindDraftFamilyToExactRevision(
            String factoryId, BomRecipe requested, Long targetRevisionId,
            boolean dropObsoleteInputs) {
        if (requested.getStatus() != BomRecipe.Status.DRAFT) {
            throw bomError(409,
                    "只有 BOM 草稿可以切换 Workflow 修订",
                    "BOM_WORKFLOW_REBIND_DRAFT_REQUIRED",
                    "请先克隆完整 BOM Family",
                    "bomVersions");
        }
        BomWorkflowRevisionService.WorkflowBinding requestedBinding =
                bomWorkflowRevisionService.resolveExactBinding(
                        factoryId, requested, targetRevisionId);
        Map<String, BomWorkflowRevisionService.TerminalOutput> targetOutputs =
                terminalOutputsByProduct(requestedBinding);
        List<BomRecipe> originalFamily = familyForStatus(requested);
        Map<String, BomRecipe> membersByProduct = originalFamily.stream().collect(
                java.util.stream.Collectors.toMap(
                        BomRecipe::getProductTypeId,
                        member -> member,
                        (left, right) -> {
                            throw bomError(409,
                                    "BOM Family 存在重复终端 SKU 草稿",
                                    "BOM_FAMILY_DUPLICATE_OUTPUT",
                                    "请先归档冲突草稿",
                                    "bomVersions");
                        },
                        LinkedHashMap::new));
        List<String> removedOutputs = membersByProduct.keySet().stream()
                .filter(productTypeId -> !targetOutputs.containsKey(productTypeId))
                .toList();
        if (!removedOutputs.isEmpty()) {
            throw bomError(409,
                    "目标 Workflow 已移除 BOM Family 中的产出：" + String.join("、", removedOutputs),
                    "BOM_WORKFLOW_TARGET_OUTPUT_REMOVED",
                    ErrorMessages.text("bom.restoreRemovedOutputHint"),
                    "workflow");
        }

        String familyId = requested.getBomFamilyId() == null
                ? UUID.randomUUID().toString() : requested.getBomFamilyId();
        if (requested.getBomFamilyId() == null) {
            // 原来没有族的草稿 (调用方已锁住它自己): 新生成的族只在本事务里可见
            BomRecipeHeadLocks.registerCreatedFamily(factoryId, familyId);
        }
        for (String productTypeId : targetOutputs.keySet()) {
            if (membersByProduct.containsKey(productTypeId)) {
                continue;
            }
            List<BomRecipe> conflictingDrafts = recipeRepo
                    .findByFactoryIdAndProductTypeIdOrderByVersionDesc(factoryId, productTypeId)
                    .stream()
                    .filter(candidate -> candidate.getStatus() == BomRecipe.Status.DRAFT)
                    .toList();
            if (!conflictingDrafts.isEmpty()) {
                throw bomError(409,
                        "新增联产 SKU " + productTypeId + " 已有独立 BOM 草稿",
                        "BOM_FAMILY_EXISTING_DRAFT_CONFLICT",
                        "请先处理该 SKU 的独立草稿，再同步 Workflow",
                        "bomVersions");
            }
            ProductType product = loadProductForUpdate(factoryId, productTypeId);
            validateProductOutputMetadata(product);
            assertVersionCapacity(factoryId, productTypeId);
            BomRecipe newMember = createBareDraft(
                    factoryId, product, "由指定 Workflow 修订自动补齐联产 BOM");
            membersByProduct.put(productTypeId, newMember);
        }

        RetainedCosts retainedCosts = planRetainedCosts(factoryId, requested, originalFamily, requestedBinding);
        for (BomRecipe member : membersByProduct.values()) {
            bomWorkflowRevisionService.bindExactRevision(
                    factoryId, member, targetRevisionId);
        }
        BomRecipe main = membersByProduct.values().stream()
                .filter(member -> member.getOutputRole() == BomRecipe.OutputRole.MAIN)
                .findFirst()
                .orElseThrow(() -> bomError(409,
                        "目标 Workflow 缺少唯一主产出",
                        "BOM_FAMILY_MAIN_REQUIRED",
                        "请回到 Workflow 配置唯一主产出",
                        "workflow"));
        for (BomRecipe member : membersByProduct.values()) {
            member.setBomFamilyId(familyId);
            member.setSharedRecipeId(main.getId());
            recipeRepo.save(member);
        }
        recipeRepo.flush();

        List<BomRecipe> reboundFamily = new ArrayList<>(membersByProduct.values());
        retainedCosts.items().forEach(row -> row.item().setCostScopeKey(row.key()));
        applySeasoningRebindings(factoryId, membersByProduct, retainedCosts.seasoning());
        reconcileUpgradedInputSkeletons(factoryId, reboundFamily, dropObsoleteInputs);
        validateFamilyContracts(factoryId, reboundFamily);
        BomRecipe rebound = membersByProduct.get(requested.getProductTypeId());
        recomputeFamilyCosts(rebound);
        return recipeRepo.findById(rebound.getId()).orElse(rebound);
    }

    private Map<String, String> terminalRebindings(
            List<BomRecipe> originalFamily,
            Map<String, BomWorkflowRevisionService.TerminalOutput> targetOutputs) {
        Map<String, String> newTerminalByOldTerminal = new HashMap<>();
        for (BomRecipe member : originalFamily) {
            String oldTerminal = member.getTargetTerminalNodeId();
            if (hasText(oldTerminal) && newTerminalByOldTerminal.putIfAbsent(
                    oldTerminal, targetOutputs.get(member.getProductTypeId()).terminalNodeId()) != null) {
                throw invalidCostTarget();
            }
        }
        return newTerminalByOldTerminal;
    }

    @Override
    @Transactional(readOnly = true)
    public List<SyncIssue> findRetainedCostIssues(String factoryId, BomRecipe recipe, Long targetRevisionId) {
        var target = bomWorkflowRevisionService.resolveExactBinding(factoryId, recipe, targetRevisionId);
        List<BomRecipe> family = familyForStatus(recipe);
        Set<String> targetProducts = target.terminalOutputs().stream()
                .map(BomWorkflowRevisionService.TerminalOutput::productTypeId)
                .collect(java.util.stream.Collectors.toSet());
        List<SyncIssue> removed = family.stream()
                .filter(member -> !targetProducts.contains(member.getProductTypeId()))
                .map(member -> SyncIssue.builder().code("BOM_FAMILY_OUTPUT_REMOVED").field("bomFamily")
                        .message("目标 Workflow 已移除 BOM Family 中的产出：" + member.getProductTypeId())
                        .action(ErrorMessages.text("bom.restoreRemovedOutputHint")).build())
                .toList();
        if (!removed.isEmpty()) return removed;
        try {
            return retainedCostIssues(factoryId, family, planRetainedCosts(factoryId, recipe, family, target));
        } catch (BusinessException error) {
            if (!"BOM_COST_SCOPE_TARGET_INVALID".equals(error.getErrorCode())) throw error;
            return List.of(SyncIssue.builder().code(error.getErrorCode()).field(error.getHintTarget())
                    .message(error.getMessage()).action(error.getActionHint()).build());
        }
    }

    private List<SyncIssue> retainedCostIssues(String factoryId, List<BomRecipe> family, RetainedCosts retained) {
        List<SyncIssue> issues = new ArrayList<>(retained.issues());
        if (!retained.seasoning().isEmpty()) {
            Map<String, String> productByRecipe = family.stream().collect(java.util.stream.Collectors.toMap(
                    BomRecipe::getId, BomRecipe::getProductTypeId));
            Map<Long, SeasoningRebinding> editableSeasoning = retained.seasoning().stream()
                    .filter(binding -> binding.ownerProduct() != null)
                    .collect(java.util.stream.Collectors.toMap(binding -> binding.item().getId(), binding -> binding));
            Map<Long, String> newOwners = editableSeasoning.values().stream()
                    .collect(java.util.stream.Collectors.toMap(
                            binding -> binding.item().getId(), SeasoningRebinding::ownerProduct));
            for (var cycle : substituteService.findSubstituteCycles(factoryId, productByRecipe, newOwners)) {
                var issue = SyncIssue.builder().code("BOM_SUBSTITUTE_CYCLE").field("seasoning")
                        .message(ErrorMessages.text("bom.seasoningSubstituteCycle", "sku", cycle.productTypeId()))
                        .action(ErrorMessages.text("bom.seasoningSubstituteCycleHint"));
                if (cycle.editableSeasoningItemId() != null) {
                    var binding = editableSeasoning.get(cycle.editableSeasoningItemId());
                    // Older editors interpret a repairActionLabel as a request to delete invalid seasoning.
                    issue.repairProductTypeId(cycle.productTypeId())
                            .processNodeId(binding.processNodeId())
                            .materialTypeId(binding.item().getMaterialTypeId())
                            .materialName(binding.item().getName());
                }
                issues.add(issue.build());
            }
        }
        return issues;
    }

    private Map<String, BomWorkflowRevisionService.TerminalOutput> terminalOutputsByProduct(
            BomWorkflowRevisionService.WorkflowBinding target) {
        return target.terminalOutputs().stream()
                .collect(java.util.stream.Collectors.toMap(
                        BomWorkflowRevisionService.TerminalOutput::productTypeId,
                        output -> output,
                        (left, right) -> {
                            throw bomError(409,
                                    "目标 Workflow 存在重复终端 SKU",
                                    "BOM_WORKFLOW_TARGET_OUTPUT_DUPLICATE",
                                    "请回到 Workflow 修复终端产出",
                                    "workflow");
                        },
                        LinkedHashMap::new));
    }

    private RetainedCosts planRetainedCosts(
            String factoryId, BomRecipe recipe, List<BomRecipe> family,
            BomWorkflowRevisionService.WorkflowBinding target) {
        Map<String, BomWorkflowRevisionService.TerminalOutput> targetOutputs = terminalOutputsByProduct(target);
        Map<String, String> terminals = terminalRebindings(family, targetOutputs);
        String oldFamilyKey = BomWorkflowRevisionService.canonicalCostScopeKey(List.copyOf(terminals.keySet()));
        String newFamilyKey = BomWorkflowRevisionService.canonicalCostScopeKey(
                target.terminalOutputs().stream().map(BomWorkflowRevisionService.TerminalOutput::terminalNodeId).toList());
        List<ItemCostRebinding> itemRebindings = new ArrayList<>();
        for (BomRecipe member : family) {
            for (BomRecipeItem item : itemRepo.findByRecipeIdOrderBySortOrderAsc(member.getId())) {
                // Complete slot bindings, including packaging slots, are owned by the input reconciler.
                if (hasCompleteInputSlot(item) || !hasText(item.getCostScopeKey())) continue;
                boolean packaging = "PACKAGING".equalsIgnoreCase(item.getMaterialCategory());
                String key = rebindCostScopeKey(item.getCostScopeKey(), terminals);
                if (packaging && !targetOutputs.get(member.getProductTypeId()).terminalNodeId().equals(key)) {
                    throw invalidCostTarget();
                }
                if (isNonPackagingSharedItem(item)) {
                    // Older families can retain a subset key after a co-product was added.
                    key = newFamilyKey;
                }
                itemRebindings.add(new ItemCostRebinding(item, key));
            }
        }
        List<BomSeasoningItem> seasoning = family.stream()
                .flatMap(member -> seasoningItemRepo.findByRecipeIdOrderBySeqAsc(member.getId()).stream())
                .toList();
        boolean hasProcessBindings = seasoning.stream().anyMatch(row -> hasText(row.getWorkflowProcessNodeId()));
        Map<String, ProductProcessWorkflowDTO.Node> newProcesses = hasProcessBindings
                ? processNodes(target.definition()) : Map.of();
        Map<String, ProductProcessWorkflowDTO.Node> oldProcesses = newProcesses;
        if (hasProcessBindings && !Objects.equals(recipe.getWorkflowRevisionId(), target.revision().getId())) {
            oldProcesses = processNodes(bomWorkflowRevisionService.resolveExactBinding(
                    factoryId, recipe, recipe.getWorkflowRevisionId()).definition());
        }
        Map<String, BomWorkflowRevisionService.CostScopeProfile> profiles = hasProcessBindings
                ? bomWorkflowRevisionService.resolveProcessCostProfiles(target) : Map.of();
        List<SeasoningRebinding> rebindings = new ArrayList<>();
        List<SyncIssue> issues = new ArrayList<>();
        Map<String, String> productByRecipe = family.stream().collect(java.util.stream.Collectors.toMap(
                BomRecipe::getId, BomRecipe::getProductTypeId));
        for (BomSeasoningItem item : seasoning) {
            String originalId = item.getWorkflowProcessNodeId();
            var previous = hasText(originalId) ? oldProcesses.get(originalId) : null;
            String catalogId = hasText(item.getWorkProcessId()) ? item.getWorkProcessId() : catalogId(previous);
            String processId = hasText(originalId)
                    ? seasoningProcessForTarget(originalId, catalogId, oldProcesses, newProcesses) : null;
            var profile = processId == null ? null : profiles.get(processId);
            if (profile != null) {
                String ownerProduct = "SHARED".equals(profile.costScope())
                        ? target.terminalOutputs().stream().filter(output -> output.outputRole() == BomRecipe.OutputRole.MAIN)
                                .findFirst().orElseThrow().productTypeId()
                        : profile.productTypeIds().getFirst();
                rebindings.add(new SeasoningRebinding(item, processId, catalogId(newProcesses.get(processId)),
                        profile.costScope(), profile.costScopeKey(), ownerProduct));
            } else {
                if (hasText(originalId)) {
                    issues.add(invalidSeasoningProcess(item, previous, productByRecipe.get(item.getRecipeId())));
                }
                String key = retainedSeasoningCostKey(item.getCostScope(), item.getCostScopeKey(),
                        terminals, oldFamilyKey, newFamilyKey);
                rebindings.add(new SeasoningRebinding(item, originalId, catalogId, item.getCostScope(), key, null));
            }
        }
        return new RetainedCosts(itemRebindings, rebindings, issues);
    }

    private void applySeasoningRebindings(String factoryId, Map<String, BomRecipe> membersByProduct,
                                          List<SeasoningRebinding> rebindings) {
        for (SeasoningRebinding rebinding : rebindings) {
            BomSeasoningItem item = rebinding.item();
            String previousNode = item.getWorkflowProcessNodeId();
            String previousCatalog = item.getWorkProcessId();
            item.setWorkflowProcessNodeId(rebinding.processNodeId());
            item.setWorkProcessId(rebinding.catalogId());
            item.setCostScope(rebinding.scope());
            item.setCostScopeKey(rebinding.key());
            if (rebinding.ownerProduct() == null) continue;
            String previousOwner = item.getRecipeId();
            String newOwner = membersByProduct.get(rebinding.ownerProduct()).getId();
            if (!previousOwner.equals(newOwner) || !Objects.equals(previousNode, rebinding.processNodeId())
                    || !Objects.equals(previousCatalog, rebinding.catalogId())) {
                item.setRecipeId(newOwner);
                substituteService.rebindSeasoningItemRelations(
                        factoryId, previousOwner, newOwner, item.getId(), rebinding.processNodeId(), rebinding.catalogId());
            }
        }
    }

    private String retainedSeasoningCostKey(String scope, String key, Map<String, String> terminals,
                                            String oldFamilyKey, String newFamilyKey) {
        String rebound = rebindCostScopeKey(key, terminals);
        if ("SHARED".equals(scope) && hasText(key)
                && oldFamilyKey.equals(BomWorkflowRevisionService.canonicalCostScopeKey(List.of(key.split(",", -1))))) {
            return newFamilyKey;
        }
        return rebound;
    }

    private boolean hasCompleteInputSlot(BomRecipeItem item) {
        return hasText(item.getWorkflowMaterialNodeId())
                && hasText(item.getWorkflowInputPortId()) && hasText(item.getWorkflowEdgeId());
    }

    private boolean isNonPackagingSharedItem(BomRecipeItem item) {
        return "SHARED".equals(item.getCostScope()) && !"PACKAGING".equalsIgnoreCase(item.getMaterialCategory());
    }

    private Map<String, ProductProcessWorkflowDTO.Node> processNodes(ProductProcessWorkflowDTO definition) {
        return definition.getNodes().stream().filter(node -> "PROCESS".equals(node.getKind()))
                .collect(java.util.stream.Collectors.toMap(ProductProcessWorkflowDTO.Node::getId, node -> node));
    }

    private String catalogId(ProductProcessWorkflowDTO.Node node) {
        return node == null ? null : Objects.toString(node.getData().get("workProcessId"), null);
    }

    private String seasoningProcessForTarget(
            String originalId, String catalogId, Map<String, ProductProcessWorkflowDTO.Node> oldProcesses,
            Map<String, ProductProcessWorkflowDTO.Node> newProcesses) {
        if (!hasText(catalogId)) return null;
        if (catalogId.equals(catalogId(newProcesses.get(originalId)))) return originalId;
        List<String> oldMatches = processNodesWithCatalogId(oldProcesses, catalogId);
        List<String> newMatches = processNodesWithCatalogId(newProcesses, catalogId);
        return oldMatches.equals(List.of(originalId)) && newMatches.size() == 1 ? newMatches.getFirst() : null;
    }

    private List<String> processNodesWithCatalogId(Map<String, ProductProcessWorkflowDTO.Node> nodes, String catalogId) {
        return nodes.values().stream().filter(node -> catalogId.equals(catalogId(node)))
                .map(ProductProcessWorkflowDTO.Node::getId).toList();
    }

    private SyncIssue invalidSeasoningProcess(
            BomSeasoningItem item, ProductProcessWorkflowDTO.Node previous, String repairProductTypeId) {
        String processId = item.getWorkflowProcessNodeId();
        String name = previous == null ? processId : Objects.toString(previous.getData().get("processName"), processId);
        String seasoning = Objects.toString(item.getName(), Objects.toString(item.getMaterialTypeId(), ""));
        return SyncIssue.builder().code("BOM_SEASONING_PROCESS_INVALID")
                .materialTypeId(item.getMaterialTypeId()).materialName(seasoning).processNodeId(processId)
                .repairProductTypeId(repairProductTypeId).field("seasoning")
                .repairActionLabel(ErrorMessages.text("bom.removeInvalidSeasoning"))
                .message(ErrorMessages.text("bom.seasoningProcessInvalid", "seasoning", seasoning, "process", name))
                .action(ErrorMessages.text("bom.rebindSeasoningProcessHint")).build();
    }

    private record RetainedCosts(List<ItemCostRebinding> items, List<SeasoningRebinding> seasoning,
                                 List<SyncIssue> issues) { }

    private record ItemCostRebinding(BomRecipeItem item, String key) { }

    private record SeasoningRebinding(BomSeasoningItem item, String processNodeId, String catalogId,
                                      String scope, String key, String ownerProduct) { }

    private String rebindCostScopeKey(String key, Map<String, String> newTerminalByOldTerminal) {
        if (!hasText(key)) return key;
        List<String> targets = new ArrayList<>();
        for (String oldTerminal : key.split(",", -1)) {
            String target = newTerminalByOldTerminal.get(oldTerminal);
            if (target == null) throw invalidCostTarget();
            targets.add(target);
        }
        return BomWorkflowRevisionService.canonicalCostScopeKey(targets);
    }

    @Override
    @Transactional
    public BomRecipe synchronizeActiveBomToWorkflowRevision(
            String factoryId,
            String productTypeId,
            ProductProcessWorkflowRevision targetRevision,
            Long operatorId) {
        if (targetRevision == null
                || !factoryId.equals(targetRevision.getFactoryId())
                || !productTypeId.equals(targetRevision.getProductTypeId())) {
            throw bomError(409,
                    "目标 Workflow 修订不属于当前工厂或产品",
                    "WORKFLOW_REVISION_SCOPE_INVALID",
                    "请刷新当前产品的 Workflow 草稿后重试",
                    "workflow");
        }
        String mainOutputProductTypeId =
                bomWorkflowRevisionService.resolveMainOutputProductTypeId(factoryId, targetRevision);
        // 2026-08-07 阶段 3-3: 没有生效 BOM 不再是拦路虎, 而是「投影出一份」。
        //
        // ⛔ 原来这里抛 WORKFLOW_ACTIVE_BOM_REQUIRED —— 那正是 2026-08-05 那份
        //    「主料用量为空的 ACTIVE BOM」的来源: 为了让画布能发布, 有人手工凑了一份 BOM。
        //    方案 B 下画布是权威, BOM 是投影; 画布自己的发布前校验(validateWorkflow publish:
        //    每个非工序节点必须绑 SKU、端口必须连边且有单位)才是完整性的把关人。
        BomRecipe active = recipeRepo
                .findByFactoryIdAndProductTypeIdAndIsCurrentTrueAndStatus(
                        factoryId, mainOutputProductTypeId, BomRecipe.Status.ACTIVE)
                .orElseGet(() -> projectActiveBomFromRevision(
                        factoryId, mainOutputProductTypeId, targetRevision, operatorId));
        if (Objects.equals(active.getWorkflowRevisionId(), targetRevision.getId())
                && Objects.equals(active.getWorkflowRevisionHash(), targetRevision.getRevisionHash())) {
            bomWorkflowRevisionService.requireActiveBomPinsRevision(
                    factoryId, productTypeId, targetRevision);
            return active;
        }

        // Always clone the exact ACTIVE family. Reusing an arbitrary editable draft could
        // silently publish a different operator's unfinished BOM changes.
        BomRecipe syncDraft = cloneRecipe(factoryId, active.getId());
        if (!Objects.equals(syncDraft.getWorkflowRevisionId(), targetRevision.getId())
                || !Objects.equals(syncDraft.getWorkflowRevisionHash(), targetRevision.getRevisionHash())) {
            syncDraft = rebindDraftFamilyToExactRevision(
                    factoryId, syncDraft, targetRevision.getId());
        }
        if (!Objects.equals(syncDraft.getWorkflowRevisionId(), targetRevision.getId())
                || !Objects.equals(syncDraft.getWorkflowRevisionHash(), targetRevision.getRevisionHash())) {
            throw bomError(409,
                    "BOM 同步目标与当前 Workflow 修订不一致",
                    "BOM_WORKFLOW_SYNC_TARGET_STALE",
                    "请刷新 Workflow 后重新执行自动同步",
                    "workflow");
        }
        // 正在发布的就是 targetRevision 所属的那条 workflow 记录 —— 启用记录要等本方法返回后
        // 才被 publishAndActivate 切过去, 所以必须显式告诉版本线闸「它马上就是启用的那条」。
        BomRecipe activated = activateRecipe(
                factoryId, syncDraft.getId(), operatorId, targetRevision.getWorkflowId());
        bomWorkflowRevisionService.requireActiveBomPinsRevision(
                factoryId, productTypeId, targetRevision);
        return activated;
    }

    @Override
    @Transactional(readOnly = true)
    public BomFamilyOutputCostingResponse getFamilyOutputCosting(
            String factoryId, String recipeId) {
        BomRecipe reference = loadRecipe(factoryId, recipeId);
        return buildFamilyOutputCostingResponse(familyForStatus(reference));
    }

    @Override
    @Transactional
    public BomFamilyOutputCostingResponse updateFamilyOutputCosting(
            String factoryId,
            String recipeId,
            UpdateBomFamilyOutputCostingRequest request) {
        BomRecipe reference = lockFamilyForCostWrite(factoryId, recipeId);
        List<BomRecipe> family = familyForStatus(reference);
        if (family.stream().anyMatch(member -> member.getStatus() != BomRecipe.Status.DRAFT)) {
            throw bomError(409,
                    "已生效或历史 BOM 的产出成本配置不可修改",
                    "BOM_FAMILY_OUTPUT_COSTING_READ_ONLY",
                    "请先克隆为新版本再修改",
                    "bomVersions");
        }
        Map<String, UpdateBomFamilyOutputCostingRequest.OutputCostingInput> requested =
                request.getOutputs().stream().collect(java.util.stream.Collectors.toMap(
                        UpdateBomFamilyOutputCostingRequest.OutputCostingInput::getRecipeId,
                        item -> item,
                        (left, right) -> {
                            throw bomError(400,
                                    "同一产出不能重复提交",
                                    "BOM_FAMILY_OUTPUT_DUPLICATE",
                                    "请刷新产出成本配置后重试",
                                    "outputs");
                        }));
        Set<String> familyIds = family.stream().map(BomRecipe::getId).collect(
                java.util.stream.Collectors.toSet());
        if (!familyIds.equals(requested.keySet())) {
            throw bomError(409,
                    "产出成本配置必须一次覆盖当前 BOM Family 的全部产出",
                    "BOM_FAMILY_OUTPUT_SET_MISMATCH",
                    "请刷新页面后重新填写，不能新增、遗漏或替换产出",
                    "outputs");
        }
        // 与生效闸、成本重算用**同一条判据**: 自动编号出来的 BY_PRODUCT 是占位值, 不是用户标的
        // 副产品。少了这一处, 用户就会在这个弹窗里被要求给一个「正经成品」填单位可变现净值 ——
        // 正是 #2080 在生效闸上修掉的那种「被要求填一个从没被问过的字段」。
        Set<String> creditingByproducts = creditingByproductIds(family);
        for (BomRecipe member : family) {
            BigDecimal nrv = requested.get(member.getId()).getByproductNrvUnitPrice();
            if (creditingByproducts.contains(member.getId())) {
                if (nrv == null || nrv.compareTo(BigDecimal.ZERO) <= 0) {
                    throw bomError(400,
                            "副产品单位可变现净值必须大于 0",
                            "BOM_BY_PRODUCT_NRV_REQUIRED",
                            "请填写预计售价扣除后续加工、销售费用后的单位净值",
                            "byproductNrvUnitPrice");
                }
                member.setByproductNrvUnitPrice(nrv);
            } else {
                if (nrv != null) {
                    throw bomError(400,
                            "主产出和联产品不使用副产品净值抵扣",
                            "BOM_NON_BY_PRODUCT_NRV_FORBIDDEN",
                            "仅在副产品行填写单位可变现净值",
                            "byproductNrvUnitPrice");
                }
                member.setByproductNrvUnitPrice(null);
            }
            recipeRepo.save(member);
        }
        recomputeFamilyCosts(reference);
        return buildFamilyOutputCostingResponse(familyForStatus(reference));
    }

    private BomFamilyOutputCostingResponse buildFamilyOutputCostingResponse(
            List<BomRecipe> family) {
        BomFamilyOutputCostingResponse response = new BomFamilyOutputCostingResponse();
        response.setBomFamilyId(family.isEmpty() ? null : family.get(0).getBomFamilyId());
        response.setEditable(!family.isEmpty() && family.stream()
                .allMatch(member -> member.getStatus() == BomRecipe.Status.DRAFT));
        response.setOutputs(family.stream()
                .sorted(Comparator.comparing((BomRecipe member) ->
                                member.getOutputRole() != BomRecipe.OutputRole.MAIN)
                        .thenComparing(
                                BomRecipe::getProductName,
                                Comparator.nullsLast(String::compareTo)))
                .map(member -> new BomFamilyOutputCostingResponse.OutputCosting(
                        member.getId(),
                        member.getProductTypeId(),
                        member.getProductName(),
                        member.getOutputRole(),
                        member.getCostAllocationRatio(),
                        member.getOutputQuantityPerUnit(),
                        member.getOutputUnit(),
                        member.getByproductNrvUnitPrice()))
                .toList());
        return response;
    }

    private BomRecipe cloneRecipeInternal(String factoryId, BomRecipe source) {
        String familyId = UUID.randomUUID().toString();
        BomRecipeHeadLocks.registerCreatedFamily(factoryId, familyId);
        BomRecipe clone = cloneRecipeInternal(factoryId, source, familyId, null);
        clone.setSharedRecipeId(clone.getId());
        clone = recipeRepo.save(clone);
        recomputeFamilyCosts(clone);
        return clone;
    }

    private BomRecipe cloneRecipeInternal(
            String factoryId, BomRecipe source, String familyId, String sharedRecipeId) {
        Integer maxVersion = recipeRepo.findMaxVersion(factoryId, source.getProductTypeId());

        BomRecipe clone = new BomRecipe();
        clone.setId(UUID.randomUUID().toString());
        clone.setFactoryId(factoryId);
        clone.setRecipeCode(generateRecipeCode(factoryId));
        clone.setProductTypeId(source.getProductTypeId());
        clone.setProductName(source.getProductName());
        clone.setVersion(maxVersion + 1);
        clone.setIsCurrent(false);  // clone 不自动 current, 用户激活后才是
        clone.setOverallYieldRate(source.getOverallYieldRate());
        clone.setOutputQuantityPerUnit(source.getOutputQuantityPerUnit());
        clone.setOutputUnit(source.getOutputUnit());
        clone.setNetContentQuantity(source.getNetContentQuantity());
        clone.setNetContentUnit(source.getNetContentUnit());
        clone.setStatus(BomRecipe.Status.DRAFT);
        clone.setSourceType(BomRecipe.SourceType.MANUAL);
        clone.setNotes("克隆自 " + source.getRecipeCode() + " (v" + source.getVersion() + ")");
        clone.setWorkflowRevisionId(source.getWorkflowRevisionId());
        clone.setWorkflowId(source.getWorkflowId());
        clone.setWorkflowDefinitionVersion(source.getWorkflowDefinitionVersion());
        clone.setWorkflowRevisionHash(source.getWorkflowRevisionHash());
        clone.setWorkflowSchemaVersion(source.getWorkflowSchemaVersion());
        clone.setWorkflowNodesSnapshotJson(source.getWorkflowNodesSnapshotJson());
        clone.setWorkflowEdgesSnapshotJson(source.getWorkflowEdgesSnapshotJson());
        clone.setBomFamilyId(familyId);
        clone.setSharedRecipeId(sharedRecipeId);
        clone.setTargetTerminalNodeId(source.getTargetTerminalNodeId());
        clone.setOutputRole(source.getOutputRole());
        clone.setCostAllocationRatio(source.getCostAllocationRatio());
        clone.setByproductNrvUnitPrice(source.getByproductNrvUnitPrice());
        clone = recipeRepo.save(clone);

        // Copy items.
        List<BomRecipeItem> sourceItems = itemRepo.findByRecipeIdOrderBySortOrderAsc(source.getId());
        List<BomRecipeItem> clonedItems = new ArrayList<>();
        for (BomRecipeItem src : sourceItems) {
            BomRecipeItem item = new BomRecipeItem();
            item.setRecipeId(clone.getId());
            item.setFactoryId(factoryId);
            item.setMaterialTypeId(src.getMaterialTypeId());
            item.setMaterialName(src.getMaterialName());
            item.setStandardQuantity(src.getStandardQuantity());
            item.setYieldRate(src.getYieldRate());
            item.setActualQuantity(src.getActualQuantity());
            item.setUnit(src.getUnit());
            item.setUnitPrice(src.getUnitPrice());
            item.setPriceUnit(src.getPriceUnit() != null ? src.getPriceUnit() : src.getUnit());
            item.setQuantityToPriceFactor(src.getQuantityToPriceFactor() != null
                    ? src.getQuantityToPriceFactor() : BigDecimal.ONE);
            item.setTaxRate(src.getTaxRate());
            item.setItemCost(src.getItemCost());
            item.setMaterialCategory(src.getMaterialCategory());
            item.setSortOrder(src.getSortOrder());
            item.setIsOptional(src.getIsOptional());
            item.setSubstituteGroup(src.getSubstituteGroup());
            item.setRemark(src.getRemark());
            // SP4-T3: propagate per_portion + semi_finished_ref_code on clone
            item.setPerPortion(src.getPerPortion() != null ? src.getPerPortion() : false);
            item.setSemiFinishedRefCode(src.getSemiFinishedRefCode());
            item.setSubProductTypeId(src.getSubProductTypeId());
            item.setPrimaryCode(src.getPrimaryCode());
            item.setPrimaryCodeRef(src.getPrimaryCodeRef());
            item.setPackagingSpecId(src.getPackagingSpecId());
            item.setPackagingSpecNameSnapshot(src.getPackagingSpecNameSnapshot());
            item.setPackagingRole(src.getPackagingRole());
            item.setNaturalQuantity(src.getNaturalQuantity());
            item.setNaturalUnit(src.getNaturalUnit());
            item.setPackagingPackageUnitSnapshot(src.getPackagingPackageUnitSnapshot());
            item.setPackagingBaseUnitSnapshot(src.getPackagingBaseUnitSnapshot());
            item.setPackagingConversionFactorSnapshot(src.getPackagingConversionFactorSnapshot());
            item.setWorkflowMaterialNodeId(src.getWorkflowMaterialNodeId());
            item.setWorkflowInputPortId(src.getWorkflowInputPortId());
            item.setWorkflowEdgeId(src.getWorkflowEdgeId());
            item.setCostScope(src.getCostScope());
            item.setCostScopeKey(src.getCostScopeKey());
            clonedItems.add(item);
        }
        itemRepo.saveAll(clonedItems);
        Map<Long, Long> clonedRecipeItemIds = new HashMap<>();
        for (int i = 0; i < sourceItems.size(); i++) {
            clonedRecipeItemIds.put(sourceItems.get(i).getId(), clonedItems.get(i).getId());
        }
        // IMPORTANT: keep same Hibernate PersistentBag reference (clear+addAll, not setItems).
        clone.getItems().clear();
        clone.getItems().addAll(clonedItems);

        // Clone canonical binding-level seasoning rules and injection configs.
        List<BomSeasoningItem> sourceSeasoning = seasoningItemRepo.findByRecipeIdOrderBySeqAsc(source.getId());
        List<BomSeasoningItem> clonedSeasoning = new ArrayList<>();
        for (BomSeasoningItem s : sourceSeasoning) {
            BomSeasoningItem cs = new BomSeasoningItem();
            cs.setRecipeId(clone.getId());
            cs.setFactoryId(factoryId);
            cs.setMaterialTypeId(s.getMaterialTypeId());
            cs.setSection(s.getSection());
            cs.setSeq(s.getSeq());
            cs.setName(s.getName());
            cs.setDosagePerKgG(s.getDosagePerKgG());
            cs.setPriceSource1(s.getPriceSource1());
            cs.setPriceSource2(s.getPriceSource2());
            cs.setCountInSeasoning(s.getCountInSeasoning());
            cs.setRemark(s.getRemark());
            cs.setWorkProcessId(s.getWorkProcessId()); // 调料配方按工序 (2026-07-13): 保工序分配
            cs.setWorkflowProcessNodeId(s.getWorkflowProcessNodeId());
            cs.setCostScope(s.getCostScope());
            cs.setCostScopeKey(s.getCostScopeKey());
            cs.setSubsequentPotRatio(s.getSubsequentPotRatio());
            clonedSeasoning.add(cs);
        }
        seasoningItemRepo.saveAll(clonedSeasoning);
        Map<Long, Long> clonedSeasoningItemIds = new HashMap<>();
        for (int i = 0; i < sourceSeasoning.size(); i++) {
            clonedSeasoningItemIds.put(sourceSeasoning.get(i).getId(), clonedSeasoning.get(i).getId());
        }
        substituteService.cloneRelations(
                factoryId,
                source.getId(),
                clone.getId(),
                clonedRecipeItemIds,
                clonedSeasoningItemIds);

        List<BomProcessInjectionConfig> clonedConfigs = new ArrayList<>();
        for (BomProcessInjectionConfig p : processInjectionConfigRepo
                .findByRecipeIdAndDeletedAtIsNull(source.getId())) {
            BomProcessInjectionConfig cp = new BomProcessInjectionConfig();
            cp.setRecipeId(clone.getId());
            cp.setFactoryId(factoryId);
            cp.setWorkProcessId(p.getWorkProcessId());
            cp.setInjectionAmountKg(p.getInjectionAmountKg());
            cp.setNotes(p.getNotes());
            clonedConfigs.add(cp);
        }
        processInjectionConfigRepo.saveAll(clonedConfigs);

        return recipeRepo.save(clone);
    }

    private BomRecipe initializeFamilyAndInputSkeletons(
            String factoryId,
            BomRecipe requested,
            BomWorkflowRevisionService.WorkflowBinding requestedBinding) {
        List<BomWorkflowRevisionService.TerminalOutput> outputs = requestedBinding.terminalOutputs();
        String familyId = UUID.randomUUID().toString();
        // 新族只在本事务里可见; requested 若是已存在的无族草稿, 调用方 (ensureDraft) 已按产品 → 草稿锁住它
        BomRecipeHeadLocks.registerCreatedFamily(factoryId, familyId);
        Map<String, BomRecipe> membersByProduct = new HashMap<>();
        Map<String, BomWorkflowRevisionService.WorkflowBinding> bindingsByProduct = new HashMap<>();
        membersByProduct.put(requested.getProductTypeId(), requested);
        bindingsByProduct.put(requested.getProductTypeId(), requestedBinding);

        for (BomWorkflowRevisionService.TerminalOutput output : outputs) {
            if (membersByProduct.containsKey(output.productTypeId())) continue;
            List<BomRecipe> siblingDrafts = recipeRepo
                    .findByFactoryIdAndProductTypeIdOrderByVersionDesc(factoryId, output.productTypeId()).stream()
                    .filter(recipe -> recipe.getStatus() == BomRecipe.Status.DRAFT)
                    .toList();
            if (!siblingDrafts.isEmpty()) {
                throw bomError(409,
                        "联产 SKU " + output.productTypeId() + " 已有独立 BOM 草稿，无法安全合并为同一 Family",
                        "BOM_FAMILY_EXISTING_DRAFT_CONFLICT",
                        "请先保留或归档冲突草稿，再重新创建联产 BOM", "bomVersions");
            }
            ProductType product = loadProductForUpdate(factoryId, output.productTypeId());
            validateProductOutputMetadata(product);
            assertVersionCapacity(factoryId, output.productTypeId());
            BomRecipe member = createBareDraft(factoryId, product, "由联产 Workflow 自动创建");
            BomWorkflowRevisionService.WorkflowBinding memberBinding =
                    bomWorkflowRevisionService.bindExactRevision(
                            factoryId, member, requestedBinding.revision().getId());
            membersByProduct.put(output.productTypeId(), member);
            bindingsByProduct.put(output.productTypeId(), memberBinding);
        }

        BomRecipe main = outputs.stream()
                .filter(output -> output.outputRole() == BomRecipe.OutputRole.MAIN)
                .map(output -> membersByProduct.get(output.productTypeId()))
                .findFirst()
                .orElseThrow(() -> bomError(409, "联产 Workflow 缺少主产出",
                        "BOM_FAMILY_MAIN_REQUIRED", "请回到 Workflow 配置唯一主产出", "workflow"));
        for (BomRecipe member : membersByProduct.values()) {
            member.setBomFamilyId(familyId);
            member.setSharedRecipeId(main.getId());
            recipeRepo.save(member);
        }
        recipeRepo.flush();

        Map<String, List<BomWorkflowRevisionService.InputSlot>> slotsByRecipe = new LinkedHashMap<>();
        bindingsByProduct.forEach((productTypeId, binding) -> {
            List<BomWorkflowRevisionService.InputSlot> slots =
                    BomWorkflowRevisionService.resolveInputSlots(binding.graph());
            slotsByRecipe.put(membersByProduct.get(productTypeId).getId(), slots);
        });

        Map<String, List<BomRecipeItem>> skeletonsByOwner = new LinkedHashMap<>();
        for (InputCostProfile profile : resolveInputCostProfiles(
                new ArrayList<>(membersByProduct.values()), slotsByRecipe, main)) {
            List<BomRecipeItem> ownerItems = skeletonsByOwner.computeIfAbsent(
                    profile.owner().getId(), ignored -> new ArrayList<>());
            ownerItems.add(createInputSkeleton(
                    factoryId,
                    profile.owner(),
                    profile.slot(),
                    profile.costScope(),
                    profile.costScopeKey(),
                    ownerItems.size()));
        }
        for (BomRecipe member : membersByProduct.values()) {
            List<BomRecipeItem> skeletons =
                    skeletonsByOwner.getOrDefault(member.getId(), List.of());
            if (!skeletons.isEmpty()) itemRepo.saveAll(skeletons);
            member.getItems().clear();
            member.getItems().addAll(skeletons);
            recipeRepo.save(member);
        }
        recomputeFamilyCosts(requested);
        return recipeRepo.findById(requested.getId()).orElse(requested);
    }

    /**
     * 这个 Workflow 投入槽是不是<b>已经被别的行占着</b>（那一行带完整槽身份）。
     *
     * <p>占着 → 待删的这一行只是同物料的<b>重复行</b>，删掉不会让必需投入消失，应当允许删除。
     * 没被占 → 它确实是该槽在 BOM 里的唯一代表，删掉会让投入凭空消失，继续拦。
     */
    private boolean slotOccupiedByAnotherItem(
            BomRecipe recipe,
            BomRecipeItem candidate,
            BomWorkflowRevisionService.InputSlot slot) {
        for (BomRecipe member : familyForStatus(recipe)) {
            for (BomRecipeItem other : itemRepo.findByRecipeIdOrderBySortOrderAsc(member.getId())) {
                if (other.getDeletedAt() != null || Objects.equals(other.getId(), candidate.getId())) {
                    continue;
                }
                if (Objects.equals(other.getWorkflowMaterialNodeId(), slot.materialNodeId())
                        && Objects.equals(other.getWorkflowInputPortId(), slot.inputPortId())
                        && Objects.equals(other.getWorkflowEdgeId(), slot.edgeId())) {
                    return true;
                }
            }
        }
        return false;
    }

    private String slotKey(BomWorkflowRevisionService.InputSlot slot) {
        return slot.materialNodeId() + "\u0000"
                + slot.inputPortId() + "\u0000" + slot.edgeId();
    }

    /**
     * Preserve every mapped business row during an explicit Workflow upgrade and
     * append skeletons for genuinely new stable input slots. Moving an existing
     * row between family-shared and output-exclusive ownership is not guessed:
     * it requires an explicit topology correction before retrying the upgrade.
     */
    /**
     * 待激活的 BOM Family 必须钉在**当前启用的那条 workflow 记录**上。
     *
     * <p>没有启用记录(冷启动 / Workflow 已停用)时不拦 —— 那时不存在「版本线错位」这回事。
     *
     * <p>🔴 2026-08-11 真机: 发布链路上还要放行**本次事务正在发布的那条**。
     * {@code publishAndActivate} 的顺序是「同步 BOM(含激活) → 切换启用记录」, 所以走到这里时
     * 启用记录仍指向旧工艺; 而改画布会分叉出新的 workflow 记录(158 → 162), 同步草稿被重钉到 162
     * ⇒ 判据必然不等, **凡是「已有启用记录 + 重新发布」全部被拦**, 而拒绝提示写的正是
     * 「请回到画布点『自动同步并发布』」—— 出口指向被自己堵死的那个动作。
     * (prod 实证: 闸落地后成功发布 2 条全是首发 v1, 重发布 0 条, 3 个产品卡住。)
     *
     * <p>放行它是安全的: 发布成功后同一 {@code @Transactional} 内立刻把启用记录切到这条
     * (见 {@code ProductProcessWorkflowServiceImpl#publishAndActivate}), 读取侧看到的是一致状态;
     * 发布中途失败则整体回滚, 不会留下「BOM 已激活但工艺没启用」的中间态。
     *
     * @param publishingWorkflowId 本次事务正在发布的 workflow 记录 id; {@code null} 表示
     *                             手动「生效该草稿」路径 —— 那条路照旧严格按启用记录判。
     */
    private void requireDraftMatchesEnabledWorkflow(
            String factoryId, List<BomRecipe> family, Long publishingWorkflowId) {
        for (BomRecipe member : family) {
            Long pinnedWorkflowId = member.getWorkflowId();
            if (pinnedWorkflowId == null || pinnedWorkflowId.equals(publishingWorkflowId)) {
                continue;
            }
            Long enabledWorkflowId = workflowActivationRepo
                    .findByFactoryIdAndProductTypeId(factoryId, member.getProductTypeId())
                    .filter(row -> Boolean.TRUE.equals(row.getEnabled()))
                    .map(row -> row.getActiveWorkflowId())
                    .orElse(null);
            if (enabledWorkflowId == null || enabledWorkflowId.equals(pinnedWorkflowId)) {
                continue;
            }
            throw bomError(409,
                    "这份 BOM 草稿属于旧的工艺版本线，生效后将无法建生产计划",
                    "BOM_DRAFT_STALE_WORKFLOW_LINEAGE",
                    "请回到画布点「自动同步并发布」——系统会把配方迁移到当前启用的工艺版本上再生效",
                    "workflow");
        }
    }

    private void reconcileUpgradedInputSkeletons(String factoryId, List<BomRecipe> family) {
        reconcileUpgradedInputSkeletons(factoryId, family, false);
    }

    /**
     * @param dropObsoleteConfirmed 用户已在界面上逐行看过并确认「这些旧工艺遗留的投入行可以丢」。
     *
     * <p>🔴 2026-08-13 生产实测(F006「叮咚好食光红烧猪蹄 250g」): 下面那道
     * BOM_WORKFLOW_UPGRADE_OBSOLETE_INPUT 闸拦得对(不能悄悄丢掉用户填过的用量/成本),
     * 但它指的那个出口**结构上走不通** ——
     *
     * <ul>
     *   <li>闸在**建草稿**时触发, 此刻草稿还没建成, 那些行属于 ACTIVE 配方;</li>
     *   <li>而 {@code deleteItem} 第一件事就是 {@code status != DRAFT → 拒};</li>
     *   <li>就算配方是 DRAFT, {@code hasCompleteWorkflowIdentity} 也会拒 ——
     *       **而"绑着画布槽位"正是这些行被选中的判据**, 挑选条件与拒绝条件完全相同。</li>
     * </ul>
     *
     * 于是提示写着「请确认是否删除这些原料规则后再重试」, 而任何路径都删不掉它们。
     * 更别扭的是那句提示让人「先在 Workflow 中删除对应投入」—— 用户**早就删了**,
     * 那正是这些行成为孤儿的原因: 闸恰好对着"已经照它说的做过"的人开火。
     *
     * 处置: 不放宽 {@code deleteItem} 的任何一道闸(从 ACTIVE 里删行会直接改动生产成本,
     * 本就该走草稿→激活), 而是让**这里**在同一个事务里删掉它自己刚算出来的那几行。
     * 判定权始终在服务端 —— 客户端只送一个"用户已确认"的布尔, 不送要删哪几行。
     */
    private void reconcileUpgradedInputSkeletons(
            String factoryId, List<BomRecipe> family, boolean dropObsoleteConfirmed) {
        BomRecipe main = family.stream()
                .filter(member -> member.getOutputRole() == BomRecipe.OutputRole.MAIN)
                .findFirst()
                .orElseThrow(() -> bomError(409,
                        "升级后的 BOM Family 缺少主产出",
                        "BOM_FAMILY_MAIN_REQUIRED",
                        "请回到 Workflow 配置唯一主产出",
                        "workflow"));
        Map<String, List<BomWorkflowRevisionService.InputSlot>> slotsByRecipe = new LinkedHashMap<>();
        for (BomRecipe member : family) {
            PinnedWorkflowGraph graph = bomWorkflowRevisionService.resolvePinnedGraph(factoryId, member);
            List<BomWorkflowRevisionService.InputSlot> slots =
                    BomWorkflowRevisionService.resolveInputSlots(graph);
            slotsByRecipe.put(member.getId(), slots);
        }

        Map<String, BomRecipeItem> existingBySlot = new HashMap<>();
        List<BomRecipeItem> existingItems = new ArrayList<>();
        for (BomRecipe member : family) {
            for (BomRecipeItem item : itemRepo.findByRecipeIdOrderBySortOrderAsc(member.getId())) {
                existingItems.add(item);
                if (!hasText(item.getWorkflowMaterialNodeId())
                        || !hasText(item.getWorkflowInputPortId())
                        || !hasText(item.getWorkflowEdgeId())) {
                    continue;
                }
                String key = stableItemKey(item);
                if (existingBySlot.putIfAbsent(key, item) != null) {
                    throw bomError(409,
                            "升级时发现同一 Workflow 投入槽存在多条 BOM 明细",
                            "BOM_WORKFLOW_UPGRADE_SLOT_AMBIGUOUS",
                            "请先保留每个稳定投入槽唯一一条主料规则",
                            "bomItems");
                }
            }
        }

        List<InputCostProfile> inputProfiles =
                resolveInputCostProfiles(family, slotsByRecipe, main);
        Map<String, BomRecipeItem> recoveriesByDeletedPredecessor =
                resolveDeletedPredecessorRecoveries(family, existingItems, inputProfiles);
        Map<String, List<BomRecipeItem>> additionsByOwner = new LinkedHashMap<>();
        Set<Long> claimedItemIds = new HashSet<>();
        for (InputCostProfile profile : inputProfiles) {
            BomRecipeItem existing = existingBySlot.get(slotKey(profile.slot()));
            if (existing == null) {
                existing = recoveriesByDeletedPredecessor.get(slotKey(profile.slot()));
            }
            if (existing == null) {
                List<BomRecipeItem> ownerMaterialMatches = existingItems.stream()
                        .filter(item -> !claimedItemIds.contains(item.getId()))
                        .filter(item -> !"PACKAGING".equals(item.getMaterialCategory()))
                        .filter(item -> Objects.equals(
                                 item.getRecipeId(), profile.owner().getId()))
                        .filter(item -> Objects.equals(item.getMaterialTypeId(), profile.slot().materialTypeId()))
                        .filter(item -> BomWorkflowRevisionService.unitsCompatible(
                                item.getUnit(), profile.slot().unit()))
                        .toList();
                List<BomRecipeItem> materialMatches = ownerMaterialMatches.isEmpty()
                        ? existingItems.stream()
                                .filter(item -> !claimedItemIds.contains(item.getId()))
                                .filter(item -> !"PACKAGING".equals(item.getMaterialCategory()))
                                .filter(item -> Objects.equals(
                                        item.getMaterialTypeId(), profile.slot().materialTypeId()))
                                .filter(item -> BomWorkflowRevisionService.unitsCompatible(
                                        item.getUnit(), profile.slot().unit()))
                                .toList()
                        : ownerMaterialMatches;
                if (materialMatches.size() > 1) {
                    throw bomError(409,
                            "原料 " + profile.slot().materialTypeId() + " 存在多条可接管 BOM 明细",
                            "BOM_WORKFLOW_UPGRADE_MATERIAL_AMBIGUOUS",
                            "请保留该原料唯一一条主料规则后重试",
                            "bomItems");
                }
                if (materialMatches.size() == 1) {
                    existing = materialMatches.getFirst();
                    if (!BomWorkflowRevisionService.unitsCompatible(
                            existing.getUnit(), profile.slot().unit())) {
                        throw bomError(409,
                                "原料 " + existing.getMaterialName() + " 的 BOM 单位与目标工艺投入单位不兼容",
                                "BOM_WORKFLOW_UPGRADE_UNIT_INCOMPATIBLE",
                                "请统一该原料的 BOM 计量单位和工艺投入单位后重试",
                                "bomItems");
                    }
                }
            }
            if (existing != null) {
                String previousOwnerId = existing.getRecipeId();
                existing.setRecipeId(profile.owner().getId());
                existing.setWorkflowMaterialNodeId(profile.slot().materialNodeId());
                existing.setWorkflowInputPortId(profile.slot().inputPortId());
                existing.setWorkflowEdgeId(profile.slot().edgeId());
                existing.setCostScope(profile.costScope());
                existing.setCostScopeKey(profile.costScopeKey());
                itemRepo.save(existing);
                if (!Objects.equals(previousOwnerId, profile.owner().getId())) {
                    substituteService.reassignRecipeItemRelations(
                            factoryId,
                            previousOwnerId,
                            profile.owner().getId(),
                            existing.getId());
                }
                claimedItemIds.add(existing.getId());
                continue;
            }
            List<BomRecipeItem> additions = additionsByOwner.computeIfAbsent(
                    profile.owner().getId(), ignored -> new ArrayList<>());
            BomRecipeItem skeleton = createInputSkeleton(
                    factoryId,
                    profile.owner(),
                    profile.slot(),
                    profile.costScope(),
                    profile.costScopeKey(),
                    itemRepo.findByRecipeIdOrderBySortOrderAsc(profile.owner().getId()).size()
                            + additions.size());
            additions.add(skeleton);
            existingBySlot.put(slotKey(profile.slot()), skeleton);
        }
        List<BomRecipeItem> obsoleteBoundItems = existingItems.stream()
                .filter(item -> !claimedItemIds.contains(item.getId()))
                .filter(item -> !"PACKAGING".equals(item.getMaterialCategory()))
                .filter(item -> hasText(item.getWorkflowMaterialNodeId())
                        || hasText(item.getWorkflowInputPortId())
                        || hasText(item.getWorkflowEdgeId()))
                .toList();
        if (!obsoleteBoundItems.isEmpty()) {
            String materials = obsoleteBoundItems.stream()
                    .map(BomRecipeItem::getMaterialName)
                    .filter(Objects::nonNull)
                    .distinct()
                    .limit(6)
                    .collect(java.util.stream.Collectors.joining("、"));
            if (!dropObsoleteConfirmed) {
                throw bomError(409,
                        "旧工艺中的原料投入在目标工艺中已不存在：" + materials,
                        "BOM_WORKFLOW_UPGRADE_OBSOLETE_INPUT",
                        "请确认是否删除这些原料规则后再重试",
                        "bomItems");
            }
            // 用户已逐行确认。删的是**服务端自己刚算出来的** obsoleteBoundItems,
            // 不是客户端送来的 id 列表 —— 判定权不外移。
            log.warn("BOM 升级: 用户确认丢弃 {} 行旧工艺遗留投入 (factory={}, materials={})",
                    obsoleteBoundItems.size(), factoryId, materials);
            for (BomRecipeItem stale : obsoleteBoundItems) {
                stale.softDelete();
            }
            itemRepo.saveAll(obsoleteBoundItems);
        }
        for (BomRecipe member : family) {
            List<BomRecipeItem> additions =
                    additionsByOwner.getOrDefault(member.getId(), List.of());
            if (!additions.isEmpty()) itemRepo.saveAll(additions);
            refreshItemsInPlace(member);
        }
    }

    /**
     * Recover a legacy replacement row only when one soft-deleted predecessor proves its exact
     * logical slot. This closes the historical "delete generated row, add same material" gap
     * without guessing when a material appears in more than one process input.
     */
    @SuppressWarnings("unchecked")
    private Map<String, BomRecipeItem> resolveDeletedPredecessorRecoveries(
            List<BomRecipe> family,
            List<BomRecipeItem> activeItems,
            List<InputCostProfile> profiles) {
        if (entityManager == null) {
            return Map.of();
        }
        List<String> recipeIds = family.stream().map(BomRecipe::getId).toList();
        Map<String, BomRecipeItem> recovered = new HashMap<>();
        for (BomRecipeItem item : activeItems) {
            if ("PACKAGING".equalsIgnoreCase(item.getMaterialCategory())
                    // 回料行不来自 Workflow 投入槽, 没有「被删掉的前身」可认领;
                    // 而它的 material_type_id 是 NULL, 下面那句 `material_type_id = :materialTypeId`
                    // 会绑 NULL —— SQL 里 `= NULL` 恒不成立, 于是这次查询必然空手而归。
                    // 明写这一条不是为了改结果, 是为了让「它不参与」是**声明的**而不是碰巧的。
                    || BomRecipeItem.isSemiFinishedRow(item)
                    || hasText(item.getWorkflowMaterialNodeId())
                    || hasText(item.getWorkflowInputPortId())
                    || hasText(item.getWorkflowEdgeId())) {
                continue;
            }
            List<BomRecipeItem> predecessors = entityManager.createNativeQuery(
                            """
                            SELECT *
                              FROM bom_recipe_items
                             WHERE factory_id = :factoryId
                               AND recipe_id IN (:recipeIds)
                               AND material_type_id = :materialTypeId
                               AND deleted_at IS NOT NULL
                               AND workflow_material_node_id IS NOT NULL
                               AND workflow_input_port_id IS NOT NULL
                               AND workflow_edge_id IS NOT NULL
                             ORDER BY deleted_at DESC, id DESC
                            """,
                            BomRecipeItem.class)
                    .setParameter("factoryId", item.getFactoryId())
                    .setParameter("recipeIds", recipeIds)
                    .setParameter("materialTypeId", item.getMaterialTypeId())
                    .getResultList();
            List<BomRecipeItem> compatible = predecessors.stream()
                    .filter(predecessor -> BomWorkflowRevisionService.unitsCompatible(
                            predecessor.getUnit(), item.getUnit()))
                    .filter(predecessor -> profiles.stream().anyMatch(profile ->
                            slotKey(profile.slot()).equals(stableItemKey(predecessor))))
                    .toList();
            if (compatible.size() > 1) {
                throw bomError(409,
                        "原料 " + item.getMaterialName() + " 存在多个已删除的 Workflow 槽位前身",
                        "BOM_WORKFLOW_DELETED_PREDECESSOR_AMBIGUOUS",
                        "请明确选择该原料所属的工序投入槽",
                        "bomItems");
            }
            if (compatible.size() == 1) {
                String key = stableItemKey(compatible.getFirst());
                BomRecipeItem conflict = recovered.putIfAbsent(key, item);
                if (conflict != null && !Objects.equals(conflict.getId(), item.getId())) {
                    throw bomError(409,
                            "同一 Workflow 投入槽存在多条可恢复的 BOM 明细",
                            "BOM_WORKFLOW_RECOVERY_SLOT_AMBIGUOUS",
                            "请保留该投入槽唯一一条主料规则",
                            "bomItems");
                }
            }
        }
        return recovered;
    }

    private List<InputCostProfile> resolveInputCostProfiles(
            List<BomRecipe> family,
            Map<String, List<BomWorkflowRevisionService.InputSlot>> slotsByRecipe,
            BomRecipe main) {
        Map<String, BomWorkflowRevisionService.InputSlot> representativeSlots = new LinkedHashMap<>();
        Map<String, LinkedHashSet<BomRecipe>> targetsBySlot = new LinkedHashMap<>();
        for (BomRecipe member : family) {
            for (BomWorkflowRevisionService.InputSlot slot :
                    slotsByRecipe.getOrDefault(member.getId(), List.of())) {
                String key = slotKey(slot);
                representativeSlots.putIfAbsent(key, slot);
                targetsBySlot.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(member);
            }
        }
        List<InputCostProfile> profiles = new ArrayList<>();
        for (Map.Entry<String, BomWorkflowRevisionService.InputSlot> entry :
                representativeSlots.entrySet()) {
            List<BomRecipe> targets = targetsBySlot.get(entry.getKey()).stream()
                    .sorted(Comparator.comparing(BomRecipe::getTargetTerminalNodeId))
                    .toList();
            String costScope = targets.size() == family.size()
                    ? "SHARED"
                    : targets.size() == 1 ? "OUTPUT_EXCLUSIVE" : "OUTPUT_GROUP";
            BomRecipe owner = "SHARED".equals(costScope) ? main : targets.get(0);
            String costScopeKey = BomWorkflowRevisionService.canonicalCostScopeKey(
                    targets.stream().map(BomRecipe::getTargetTerminalNodeId).toList());
            profiles.add(new InputCostProfile(
                    entry.getValue(), targets, owner, costScope, costScopeKey));
        }
        profiles.sort(Comparator.comparingInt(profile -> profile.slot().order()));
        return profiles;
    }

    private String stableItemKey(BomRecipeItem item) {
        return item.getWorkflowMaterialNodeId() + "\u0000"
                + item.getWorkflowInputPortId() + "\u0000"
                + item.getWorkflowEdgeId();
    }

    private BomRecipe createBareDraft(String factoryId, ProductType product, String notes) {
        BomRecipe recipe = new BomRecipe();
        recipe.setId(UUID.randomUUID().toString());
        recipe.setFactoryId(factoryId);
        recipe.setRecipeCode(generateRecipeCode(factoryId));
        recipe.setProductTypeId(product.getId());
        recipe.setProductName(product.getName());
        recipe.setVersion(recipeRepo.findMaxVersion(factoryId, product.getId()) + 1);
        recipe.setIsCurrent(false);
        recipe.setOverallYieldRate(null);
        applyProductOutputSnapshot(recipe, product);
        recipe.setStatus(BomRecipe.Status.DRAFT);
        recipe.setSourceType(BomRecipe.SourceType.MANUAL);
        recipe.setNotes(notes);
        return recipeRepo.saveAndFlush(recipe);
    }

    private BomRecipeItem createInputSkeleton(
            String factoryId,
            BomRecipe recipe,
            BomWorkflowRevisionService.InputSlot slot,
            String costScope,
            String costScopeKey,
            int sortOrder) {
        RawMaterialType material = materialTypeRepo.findById(slot.materialTypeId())
                .filter(candidate -> factoryId.equals(candidate.getFactoryId()))
                .orElseThrow(() -> bomError(409,
                        "Workflow 原料入口未绑定当前工厂的有效原料档案: " + slot.materialTypeId(),
                        "BOM_WORKFLOW_INPUT_MATERIAL_INVALID",
                        "请回到 Workflow 修复该原料 Cell 后重新保存草稿", slot.materialNodeId()));
        BomRecipeItem item = new BomRecipeItem();
        item.setRecipeId(recipe.getId());
        item.setFactoryId(factoryId);
        item.setMaterialTypeId(material.getId());
        item.setMaterialName(material.getName());
        item.setStandardQuantity(null);
        item.setActualQuantity(null);
        item.setYieldRate(new BigDecimal("100.00"));
        item.setUnit(slot.unit() == null ? material.getUnit() : canonicalUnitOrThrow(
                factoryId, slot.unit(), "workflowInputUnit"));
        applyMaterialMasterPricing(item, material);
        item.setMaterialCategory(materialCategoryForSkeleton(material));
        item.setSortOrder(sortOrder);
        item.setIsOptional(false);
        item.setPerPortion(false);
        item.setWorkflowMaterialNodeId(slot.materialNodeId());
        item.setWorkflowInputPortId(slot.inputPortId());
        item.setWorkflowEdgeId(slot.edgeId());
        item.setCostScope(costScope);
        item.setCostScopeKey(costScopeKey);
        applyPrimaryCode(new BomRecipeItemDTO(), item, material);
        return item;
    }

    private String materialCategoryForSkeleton(RawMaterialType material) {
        String category = material.getCategory() == null ? "" : material.getCategory().trim();
        if ("PACKAGING".equalsIgnoreCase(category) || "包材".equals(category)) {
            return "PACKAGING";
        }
        if (Set.of("AUXILIARY", "SEASONING", "辅料", "调料", "调味料").stream()
                .anyMatch(value -> value.equalsIgnoreCase(category))) {
            return "AUXILIARY";
        }
        return "RAW";
    }

    private void assertPinnedDraft(String factoryId, BomRecipe recipe) {
        if (recipe.getWorkflowRevisionHash() == null) {
            throw bomError(409, "BOM 草稿尚未自动关联已保存的 Workflow 修订",
                    "BOM_WORKFLOW_REVISION_REQUIRED",
                    "请先保存结构完整的 Workflow 草稿，再重新进入 BOM", "workflow");
        }
        bomWorkflowRevisionService.resolvePinnedGraph(factoryId, recipe);
    }

    private List<BomRecipe> activationFamily(String factoryId, BomRecipe recipe) {
        if (recipe.getBomFamilyId() == null) return List.of(recipe);
        List<BomRecipe> drafts = recipeRepo.findByFactoryIdAndBomFamilyIdAndStatusOrderByProductTypeIdAsc(
                factoryId, recipe.getBomFamilyId(), BomRecipe.Status.DRAFT);
        if (drafts.stream().noneMatch(member -> member.getId().equals(recipe.getId()))) {
            throw bomError(409, "当前 BOM 不属于可激活的草稿 Family",
                    "BOM_FAMILY_DRAFT_REQUIRED", "请克隆完整 Family 后再激活", "bomFamily");
        }
        return drafts;
    }

    private void validateFamilyContracts(String factoryId, List<BomRecipe> family) {
        if (family.isEmpty()) {
            throw bomError(409, "BOM Family 为空", "BOM_FAMILY_EMPTY",
                    "请重新创建 BOM 草稿", "bomFamily");
        }
        BomRecipe reference = family.getFirst();
        if (reference.getWorkflowRevisionId() == null) {
            throw bomError(409, "BOM Family 尚未固定 Workflow 修订",
                    "BOM_WORKFLOW_REVISION_REQUIRED", "请重新创建 BOM 草稿", "workflow");
        }
        List<BomWorkflowRevisionService.TerminalOutput> outputs =
                bomWorkflowRevisionService.resolvePinnedTerminalOutputs(factoryId, reference);
        Map<String, BomRecipe> byProduct = family.stream().collect(java.util.stream.Collectors.toMap(
                BomRecipe::getProductTypeId,
                member -> member,
                (left, right) -> {
                    throw bomError(409, "同一 BOM Family 存在重复终端 SKU",
                            "BOM_FAMILY_DUPLICATE_OUTPUT", "请归档冲突草稿", "bomFamily");
                }));
        if (byProduct.size() != outputs.size()) {
            throw bomError(409, "BOM Family 的终端 Output Recipe 不完整",
                    "BOM_FAMILY_OUTPUTS_INCOMPLETE",
                    "请补齐 Workflow 要求的所有终端 SKU 配方", "bomFamily");
        }
        // 成本口径只有一份权威: workflow 快照里那一份。这里只验证
        // 「BOM 行与快照一致」, ⛔ 不在这里重新发明一遍口径。
        boolean reportedMass = outputs.stream().anyMatch(output -> output.costAllocationBasis()
                == BomWorkflowRevisionService.CostAllocationBasis.REPORTED_MASS);
        BigDecimal ratioTotal = BigDecimal.ZERO;
        int mainCount = 0;
        BomRecipe main = null;
        for (BomWorkflowRevisionService.TerminalOutput output : outputs) {
            BomRecipe member = byProduct.get(output.productTypeId());
            if (member == null
                    || !Objects.equals(reference.getWorkflowRevisionId(), member.getWorkflowRevisionId())
                    || !Objects.equals(reference.getWorkflowRevisionHash(), member.getWorkflowRevisionHash())
                    || !Objects.equals(output.terminalNodeId(), member.getTargetTerminalNodeId())
                    || output.outputRole() != member.getOutputRole()
                    || !sameRatio(output.costAllocationRatio(), member.getCostAllocationRatio())) {
                throw bomError(409, "终端 SKU " + output.productTypeId() + " 的工艺身份或分摊规则不一致",
                        "BOM_FAMILY_OUTPUT_CONTRACT_INVALID",
                        "请使用同一 Workflow 修订重新创建完整 Family", output.productTypeId());
            }
            if (member.getCostAllocationRatio() != null) {
                ratioTotal = ratioTotal.add(member.getCostAllocationRatio());
            }
            if (member.getOutputRole() == BomRecipe.OutputRole.MAIN) {
                mainCount++;
                main = member;
            }
        }
        // REPORTED_MASS: 比例整族为 null(设计期不可判), “合计 100%” 在这一支无意义 ——
        // ⛔ 不能把 null 当 0 去加, 也 ⛔ 不能在这里补一个 100 把它凑足。
        // 错过的那一道闸不是没人守: 结单闸(OUTPUT_COST_ALLOCATION_RATIO_REQUIRED)
        // 与成本池(BOM_FAMILY_COST_POOL_RATIO_INVALID) 会在真需要一个数时拒答并说下一步。
        boolean allocationInvalid = mainCount != 1
                || (!reportedMass && ratioTotal.compareTo(new BigDecimal("100")) != 0);
        if (allocationInvalid) {
            throw bomError(409, "BOM Family 必须有且仅有一个主产出，成本分摊合计必须为100%",
                    "BOM_FAMILY_ALLOCATION_INVALID",
                    "请回到 Workflow 修正多产出角色和分摊比例", "costAllocationRatio");
        }
        for (BomRecipe member : family) {
            if (!Objects.equals(main.getId(), member.getSharedRecipeId())) {
                throw bomError(409, "BOM Family 的共享配方来源不一致",
                        "BOM_FAMILY_SHARED_RECIPE_INVALID",
                        "请重新克隆完整 BOM Family", "sharedRecipe");
            }
            validateInputSlotCoverage(factoryId, member);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public void validateDraftForPublish(String factoryId, String recipeId, ProductProcessWorkflowRevision target) {
        BomRecipe recipe = loadRecipe(factoryId, recipeId);
        List<BomRecipe> family = activationFamily(factoryId, recipe);
        for (BomRecipe member : family) {
            if (member.getStatus() != BomRecipe.Status.DRAFT
                    || !Objects.equals(member.getWorkflowRevisionId(), target.getId())
                    || !Objects.equals(member.getWorkflowRevisionHash(), target.getRevisionHash())
                    || !Objects.equals(member.getWorkflowId(), target.getWorkflowId())) {
                throw bomError(409, "发布草稿与目标工艺修订不一致", "BOM_WORKFLOW_DRAFT_IDENTITY_INVALID",
                        "请刷新并完善目标工艺对应的配方草稿", "workflow");
            }
        }
        validateFamilyContracts(factoryId, family);
        validateByProductCreditRules(family);
        for (BomRecipe member : family) {
            ProductType product = productTypeRepo.findByIdAndFactoryId(member.getProductTypeId(), factoryId)
                    .orElseThrow(() -> bomError(404, "产品不存在或不属于当前工厂", "BOM_PRODUCT_MISSING",
                            "请先确认产出产品档案", "productTypeId"));
            validateProductOutputMetadata(product);
            validateRecipeOutputContract(factoryId, member, product);
            if (BomRecipe.bearsOwnInputRows(member.getOutputRole())) {
                validateActivatableItems(member);
                readinessService.requireBomCompleteForActivation(factoryId, member);
            }
        }
    }

    private void validateInputSlotCoverage(String factoryId, BomRecipe member) {
        List<BomWorkflowRevisionService.InputSlot> slots = BomWorkflowRevisionService.resolveInputSlots(
                bomWorkflowRevisionService.resolvePinnedGraph(factoryId, member));
        List<BomRecipe> family = familyForStatus(member);
        Map<String, BomRecipe> owners = family.stream().collect(java.util.stream.Collectors.toMap(
                BomRecipe::getId, candidate -> candidate));
        List<BomRecipeItem> available = family.stream()
                .flatMap(candidate -> itemRepo.findByRecipeIdOrderBySortOrderAsc(candidate.getId()).stream())
                .filter(item -> costRowAppliesTo(
                        item.getCostScope(),
                        item.getCostScopeKey(),
                        owners.get(item.getRecipeId()),
                        member,
                        family,
                        "PACKAGING".equalsIgnoreCase(item.getMaterialCategory())))
                .toList();
        for (BomWorkflowRevisionService.InputSlot slot : slots) {
            long matches = available.stream()
                    .filter(item -> Objects.equals(slot.materialNodeId(), item.getWorkflowMaterialNodeId()))
                    .filter(item -> Objects.equals(slot.inputPortId(), item.getWorkflowInputPortId()))
                    .filter(item -> Objects.equals(slot.edgeId(), item.getWorkflowEdgeId()))
                    .count();
            if (matches != 1) {
                throw bomError(409,
                        "Workflow 投入槽 " + slot.processNodeId() + "/" + slot.inputPortId()
                                + " 必须且只能配置一条主料关系",
                        "BOM_WORKFLOW_INPUT_SLOT_INCOMPLETE",
                        "请按系统生成的投入槽配置主料及替代料", slot.inputPortId());
            }
        }

        // 🔴 2026-08-03 新增反向断言 (槽→行 之外补上 行→槽)。
        //
        // 上面的循环只保证「每个槽恰好有 1 条明细」, 从不检查「每条带槽明细指向的槽是否真实存在」。
        // 于是这条路径一路绿灯: BOM v1 钉 rev A (图里有包材端口) → 之后把包材从图里去掉得到 rev B
        // → ensureDraft 克隆出 v2 时<b>原样抄走</b>槽字段 (cloneItems 逐字复制 node/port/edge)
        // → v2 钉 rev B, 但那两条包材行指着 rev B 里<b>已不存在</b>的节点 → 激活通过。
        // 几小时后在结单被翻译成一句完全看不出真因的「所选原料批次不属于该生产计划 BOM」(prod 实证 F006)。
        //
        // 补这道断言让问题在<b>激活 BOM 那一刻</b>就指名道姓地暴露, 而不是拖到结单换个名字爆出来。
        // 只针对<b>带槽</b>的行 —— 包材/辅料槽为 NULL 是正确模型 (reconcileUpgradedInputSkeletons
        // 显式把 PACKAGING 排除在槽认领之外), 不在此列。
        Set<String> validSlotKeys = slots.stream()
                .map(slot -> slot.materialNodeId() + "\0" + slot.inputPortId() + "\0" + slot.edgeId())
                .collect(java.util.stream.Collectors.toSet());
        for (BomRecipeItem item : available) {
            boolean slotBound = item.getWorkflowMaterialNodeId() != null
                    || item.getWorkflowInputPortId() != null
                    || item.getWorkflowEdgeId() != null;
            if (!slotBound) {
                continue;   // 包材/辅料等不挂槽的成本行, 合法
            }
            String key = item.getWorkflowMaterialNodeId() + "\0"
                    + item.getWorkflowInputPortId() + "\0" + item.getWorkflowEdgeId();
            if (!validSlotKeys.contains(key)) {
                throw bomError(409,
                        "配方项「" + item.getMaterialName() + "」绑定的 Workflow 投入槽在当前工艺版本中已不存在"
                                + " (节点 " + item.getWorkflowMaterialNodeId()
                                + " / 端口 " + item.getWorkflowInputPortId() + ")",
                        "BOM_WORKFLOW_ITEM_SLOT_ORPHANED",
                        "该物料已不在当前工艺图的投入端口上; 若它是包材/辅料请清空其工艺槽绑定, "
                                + "若它确实是工艺投入请回到 Workflow 补回对应端口后重新同步 BOM",
                        "bomItems");
            }
        }
    }

    @Override
    @Transactional
    public BomRecipe archiveRecipe(String factoryId, String recipeId) {
        BomRecipe recipe = loadRecipe(factoryId, recipeId);
        if (recipe.getStatus() == BomRecipe.Status.ARCHIVED) {
            return recipe;
        }
        recipe.setStatus(BomRecipe.Status.ARCHIVED);
        recipe.setIsCurrent(false);
        return recipeRepo.save(recipe);
    }

    @Override
    @Transactional
    public void deleteRecipe(String factoryId, String recipeId) {
        BomRecipe recipe = loadRecipe(factoryId, recipeId);
        if (recipe.getStatus() == BomRecipe.Status.ACTIVE) {
            throw new IllegalStateException("当前生效的 BOM 不能删除，请先激活其他版本");
        }
        recipe.softDelete();
        recipeRepo.save(recipe);
    }

    /**
     * 写配方族成本的入口锁 (红线 3): 先按 id 升序锁住整族配方头, 再读配方 —— 读到的是加锁后的值。
     * 所有会走到 {@link #recomputeFamilyCosts} 的对外入口都在<b>第一次读配方之前</b>调用它
     * (或 {@link #lockProductsThenFamily}); 本事务新建的族用 {@link BomRecipeHeadLocks#registerCreatedFamily}。
     */
    private BomRecipe lockFamilyForCostWrite(String factoryId, String recipeId) {
        BomRecipeHeadLocks.lockWithFamily(entityManager, recipeRepo, factoryId, recipeId);
        return loadRecipe(factoryId, recipeId);
    }

    /**
     * 先按产品 id 升序锁住目标配方及同族成员的产品行, 再锁整族配方头。激活 / 整表更新之后还要锁产品行,
     * 而 ensureDraft 是「产品 → 草稿族」; 这里不先锁产品就会形成「头 → 产品」与「产品 → 头」两个方向。
     */
    private BomRecipe lockProductsThenFamily(String factoryId, String recipeId) {
        List<String> productTypeIds = recipeRepo.findFamilyProductTypeIds(factoryId, recipeId).stream()
                .filter(Objects::nonNull)
                .sorted()
                .toList();
        for (String productTypeId : productTypeIds) {
            loadProductForUpdate(factoryId, productTypeId);
        }
        return lockFamilyForCostWrite(factoryId, recipeId);
    }

    /**
     * 明细行入口的锁序「整族配方头 → 明细行」: 先只取行所属配方 id (标量), 锁整族头, 再 FOR UPDATE 读行。
     * 行在两步之间被挪到别的配方 (同族骨架对齐) 时拒绝, 让调用方刷新重试 —— 不在没锁住的族上继续写。
     */
    private BomRecipeItem lockFamilyThenItem(String factoryId, Long itemId) {
        Optional<String> recipeId = itemRepo.findRecipeIdById(factoryId, itemId);
        recipeId.ifPresent(id -> BomRecipeHeadLocks.lockWithFamily(entityManager, recipeRepo, factoryId, id));
        BomRecipeItem item = itemRepo.findByIdForUpdate(factoryId, itemId)
                .orElseThrow(() -> bomError(404,
                        "这条 BOM 明细行不存在，可能已被其他人删除",
                        "BOM_ITEM_MISSING",
                        "请刷新页面后重试；若仍失败，到「生产配置 → BOM/配方维护」重新打开该配方核对明细。明细行ID: "
                                + itemId,
                        "bomItems"));
        if (recipeId.isPresent() && !recipeId.get().equals(item.getRecipeId())) {
            throw bomError(409,
                    "这条 BOM 明细刚被调整到其他产出，本次未做修改",
                    "BOM_ITEM_MOVED_CONCURRENTLY",
                    "请刷新页面后重试",
                    "bomItems");
        }
        return item;
    }

    private ProductType loadProductForUpdate(String factoryId, String productTypeId) {
        return productTypeRepo.findByIdAndFactoryIdForUpdate(productTypeId, factoryId)
                .orElseThrow(() -> bomError(404,
                        "产品不存在或不属于当前工厂，无法继续操作该 BOM",
                        "BOM_PRODUCT_MISSING",
                        "请到「生产配置 → SKU 管理」确认该产品是否仍存在；若产品已废弃，请删除对应的 BOM 版本。产品ID: "
                                + productTypeId,
                        "productTypeId"));
    }

    private void validateProductOutputMetadata(ProductType product) {
        if (product.getUnit() == null || product.getUnit().isBlank()) {
            throw bomError(409,
                    "SKU 未配置产出单位，不能创建或激活 BOM",
                    "BOM_SKU_UNIT_REQUIRED",
                    "请先在产品档案中填写基本单位",
                    "productUnit");
        }
        BigDecimal netContent = product.getNetContentQuantity() != null
                ? product.getNetContentQuantity() : product.getGramsPerUnit();
        String netContentUnit = product.getNetContentUnit() != null
                ? product.getNetContentUnit() : (product.getGramsPerUnit() == null ? null : "g");
        if (netContent == null || netContent.compareTo(BigDecimal.ZERO) <= 0 || netContentUnit == null) {
            throw bomError(409,
                    "SKU 未配置有效净含量，不能创建或激活 BOM",
                    "BOM_SKU_NET_CONTENT_REQUIRED",
                    "请先在产品档案中填写大于 0 的净含量及单位",
                    "netContentQuantity");
        }
    }

    private void applyProductOutputSnapshot(BomRecipe recipe, ProductType product) {
        UnitNormalizationResult outputUnit = unitContractService.normalize(product.getFactoryId(), product.getUnit());
        if (!outputUnit.recognized()) {
            throw bomError(409, "SKU 基本单位无法识别，不能创建或激活 BOM",
                    "BOM_SKU_UNIT_UNKNOWN", "请修正 SKU 基本单位", "productUnit");
        }
        recipe.setOutputQuantityPerUnit(BigDecimal.ONE);
        recipe.setOutputUnit(outputUnit.code());
        if (product.getNetContentQuantity() != null && product.getNetContentUnit() != null) {
            recipe.setNetContentQuantity(product.getNetContentQuantity());
            recipe.setNetContentUnit(product.getNetContentUnit());
        } else {
            recipe.setNetContentQuantity(product.getGramsPerUnit());
            recipe.setNetContentUnit(product.getGramsPerUnit() == null ? null : "g");
        }
    }

    private void validateRecipeOutputContract(String factoryId, BomRecipe recipe, ProductType product) {
        if (recipe.getOutputQuantityPerUnit() == null
                || recipe.getOutputQuantityPerUnit().compareTo(BigDecimal.ONE) != 0) {
            throw bomError(409,
                    "BOM 每单位产出必须是 1 个 SKU 基本单位，不能使用净含量作为产出数量",
                    "BOM_OUTPUT_QUANTITY_MISMATCH",
                    "请重新保存当前草稿，使每单位产出恢复为 1 " + product.getUnit(),
                    "outputQuantityPerUnit");
        }
        if (!unitContractService.areEquivalent(factoryId, recipe.getOutputUnit(), product.getUnit())) {
            throw bomError(409, "BOM 产出单位与 SKU 基本单位不一致",
                    "BOM_OUTPUT_UNIT_MISMATCH", "请按 SKU 基本单位保存 BOM", "outputUnit");
        }
        if (recipe.getNetContentQuantity() == null
                || recipe.getNetContentQuantity().compareTo(BigDecimal.ZERO) <= 0
                || recipe.getNetContentUnit() == null || recipe.getNetContentUnit().isBlank()) {
            throw bomError(409, "BOM 缺少可追溯的 SKU 净含量快照",
                    "BOM_NET_CONTENT_SNAPSHOT_REQUIRED", "请重新保存当前草稿后再激活", "netContentQuantity");
        }
    }

    /**
     * 阶段 3-3: 从画布定义投影出一份生效 BOM —— 只在「该产品还没有任何生效 BOM」时走。
     *
     * <h2>为什么这么做是安全的</h2>
     * 这条路径**只在没有 ACTIVE BOM 时触发**, 也就是说没有任何既有数据可被覆盖:
     * 没有 BOM ⇒ 没有生产计划钉过它 ⇒ 已排产批次的快照不可能受影响。
     * 有 ACTIVE BOM 时走的仍是原来的「克隆 + 重绑」, 一个字没改。
     *
     * <h2>投影什么</h2>
     * <ul>
     *   <li>RAW —— 画布上的 RAW_MATERIAL 节点。<b>用量留空</b>: 主料按报工实际重量走,
     *       这是既有口径(见 {@code validateActivatableItems} 的注释:
     *       「原料与工序辅料的 BOM 行表达资格/关系, 固定用量可留空」)。</li>
     *   <li>其余(辅料克数 / 包材 / 副产)不在这里投影 —— 它们各自已有写入路径,
     *       用户在画布上配好后照常落库。这里只负责把「BOM 存在」这件事补上,
     *       不去猜用户还没配的东西(禁止降级处理: 猜出来的数值会被当成用户意图)。</li>
     * </ul>
     *
     * <h2>⚠️ 为什么不投影用量</h2>
     * 投影一个编造的用量, 就是在重演它要消灭的那个问题 —— 2026-08-05 那份
     * 「主料用量为空的 ACTIVE BOM」之所以有害, 不是因为空, 而是因为**它是编的**。
     * 空用量在这条口径下是合法且诚实的表达。
     */
    private BomRecipe projectActiveBomFromRevision(
            String factoryId,
            String productTypeId,
            ProductProcessWorkflowRevision targetRevision,
            Long operatorId) {
        // ⛔ 复用 ensureDraft 而不是自己 createRecipe —— 两个理由:
        //
        // 1) **多产出**: 联合生产时一张图有多个终端 FINISHED_GOOD, 而
        //    validateFinishedOutputBoms 要求**每一个**都有 ACTIVE BOM。ensureDraft 一次
        //    为整个家族建草稿(真机实测: 一次调用建出 BOM-001/BOM-002 两份), 自己
        //    createRecipe 只能建主产出那一份, 副产出仍然过不了闸。
        // 2) **收敛**: ensureDraft 本来就会从画布播 RAW 行。我原来另写了一份
        //    projectRawMaterialItems, 同一件事两处实现, 早晚漂移 —— 已删除。
        //
        // 传 targetRevision.getId() 把草稿钉在这一版画布上, 而不是让它自己去猜。
        BomRecipe draft = ensureDraft(factoryId, productTypeId, targetRevision.getId());
        log.info("Projected BOM family from workflow revision: factory={}, product={}, revision={}, draft={}",
                factoryId, productTypeId, targetRevision.getId(), draft.getId());
        // activateRecipe 按家族激活(见其 family 循环), 所以联产的每个终端产出都会拿到 ACTIVE BOM。
        // 投影同样发生在发布事务内(启用记录尚未切换), 所以和上面的同步路径一样要放行正在发布的那条 ——
        // 首发时因为没有启用记录本来就不触发, 但「有启用记录却没有 ACTIVE BOM」(被归档/删过)会走到这里。
        return activateRecipe(
                factoryId, draft.getId(), operatorId, targetRevision.getWorkflowId());
    }

    private void validateActivatableItems(BomRecipe recipe) {
        List<BomRecipeItem> items = itemRepo.findByRecipeIdOrderBySortOrderAsc(recipe.getId());
        if (items.isEmpty()) {
            throw bomError(409,
                    "BOM 还没有任何原辅料或包材，不能激活",
                    "BOM_ACTIVATION_ITEMS_REQUIRED",
                    "请至少添加一条原料、辅料或包材明细",
                    "bomItems");
        }
        for (BomRecipeItem item : items) {
            // 半成品(回料)行的身份是 semiFinishedRefCode 而不是 materialTypeId ——
            // 对它要求「关联物料」等于要求它去原料仓建一个假档案, 那正是被否掉的方案。
            // 两列恰有一个非空由 DB 约束 chk_bri_material_ref_xor 钉死, 这里只挑该看的那一列。
            boolean semiFinished = BomRecipeItem.isSemiFinishedRow(item);
            if (!semiFinished
                    && (item.getMaterialTypeId() == null || item.getMaterialTypeId().isBlank())) {
                throw bomError(409,
                        "BOM 明细存在未关联物料的行，不能激活",
                        "BOM_ACTIVATION_MATERIAL_REQUIRED",
                        "请为每一行选择有效物料",
                        "bomItems");
            }
            boolean packagingMaterial = "PACKAGING".equalsIgnoreCase(item.getMaterialCategory());
            boolean invalidQuantity = item.getStandardQuantity() != null
                    && item.getStandardQuantity().compareTo(BigDecimal.ZERO) <= 0;
            // 原料与工序辅料的 BOM 行表达资格/关系，固定用量可留空；
            // 包材是确定性消耗，激活前必须有正数用量。
            boolean missingRequiredQuantity = packagingMaterial && item.getStandardQuantity() == null;
            if (invalidQuantity || missingRequiredQuantity) {
                String category = packagingMaterial ? "包材" : "原料/辅料";
                throw bomError(409,
                        category + "明细「" + displayItemName(item) + "」缺少有效数量，不能激活",
                        "BOM_ACTIVATION_QUANTITY_REQUIRED",
                        packagingMaterial
                                ? "请填写该包装规格下大于 0 的固定包材用量"
                                : "参考用量如填写必须大于 0；实际投料以生产计划和报工为准",
                        "standardQuantity");
            }
            if (item.getUnit() == null || item.getUnit().isBlank()) {
                throw bomError(409,
                        "BOM 明细「" + displayItemName(item) + "」缺少单位，不能激活",
                        "BOM_ACTIVATION_ITEM_UNIT_REQUIRED",
                        "请为该明细选择计量单位",
                        "unit");
            }
        }
        // Do not replace the Hibernate-managed orphanRemoval collection here.
        // The activation transaction only validates rows; replacing PersistentBag
        // causes a flush-time 500 even though every business condition is valid.
    }

    private String displayItemName(BomRecipeItem item) {
        if (item.getMaterialName() != null && !item.getMaterialName().isBlank()) {
            return item.getMaterialName();
        }
        // 回料行没有 materialTypeId, 兜到它的身份列; ⛔ 不返回 "null" 字面量。
        return item.getMaterialTypeId() != null
                ? item.getMaterialTypeId() : item.getSemiFinishedRefCode();
    }

    private BusinessException bomError(int status, String message, String code, String hint, String target) {
        return new BusinessException(status, message)
                .withCode(code)
                .withHint(hint)
                .withHintTarget(target)
                .withSeverity("BLOCKING");
    }

    private void assertVersionCapacity(String factoryId, String productTypeId) {
        long versionCount = recipeRepo.countByFactoryIdAndProductTypeId(factoryId, productTypeId);
        if (versionCount >= MAX_VERSIONS_PER_PRODUCT) {
            throw new BusinessException(409, "每个 SKU 最多保留 10 个 BOM 版本，请删除不再需要的草稿或历史版本后重试")
                    .withCode("BOM_VERSION_LIMIT_REACHED")
                    .withHint("当前未删除版本数为 " + versionCount + "，上限为 " + MAX_VERSIONS_PER_PRODUCT)
                    .withHintTarget("bomVersions");
        }
    }

    @Override
    public BomRecipe getRecipe(String factoryId, String recipeId) {
        BomRecipe recipe = loadRecipe(factoryId, recipeId);
        // 非 @Transactional 读路径: recipe 已 detached, items 是未初始化懒代理.
        // 必须用 setItems 替换字段引用 (而非 clear()+addAll) —— 后者会强制初始化
        // detached 懒代理 → LazyInitializationException (no Session).
        // orphanRemoval 异常只在 @Transactional 写方法 flush 时触发, 此处无 flush 无风险.
        List<BomRecipe> family = familyForStatus(recipe);
        Map<String, BomRecipe> owners = family.stream().collect(java.util.stream.Collectors.toMap(
                BomRecipe::getId, candidate -> candidate));
        List<BomRecipeItem> applicableItems = family.stream()
                .flatMap(member -> itemRepo.findByRecipeIdOrderBySortOrderAsc(member.getId()).stream())
                .filter(item -> costRowAppliesTo(
                        item.getCostScope(),
                        item.getCostScopeKey(),
                        owners.get(item.getRecipeId()),
                        recipe,
                        family,
                        "PACKAGING".equalsIgnoreCase(item.getMaterialCategory())))
                .sorted(Comparator.comparing(BomRecipeItem::getSortOrder)
                        .thenComparing(BomRecipeItem::getId))
                .toList();
        recipe.setItems(new ArrayList<>(applicableItems));
        return recipe;
    }

    @Override
    public Optional<BomRecipe> getCurrentRecipe(String factoryId, String productTypeId) {
        return recipeRepo.findByFactoryIdAndProductTypeIdAndIsCurrentTrueAndStatus(
                factoryId, productTypeId, BomRecipe.Status.ACTIVE);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<BomRecipe> findOwnedRecipe(String factoryId, String recipeId) {
        if (recipeId == null || recipeId.isBlank()) return Optional.empty();
        return recipeRepo.findById(recipeId)
                .filter(r -> factoryId != null && factoryId.equals(r.getFactoryId()));
    }

    @Override
    @Transactional(readOnly = true)
    public List<BomRecipeItem> getRecipeItems(String factoryId, String recipeId) {
        return findOwnedRecipe(factoryId, recipeId)
                .map(r -> itemRepo.findByRecipeIdOrderBySortOrderAsc(r.getId()))
                .orElseGet(List::of);
    }

    @Override
    public List<BomRecipe> getRecipeVersions(String factoryId, String productTypeId) {
        return recipeRepo.findByFactoryIdAndProductTypeIdOrderByVersionDesc(factoryId, productTypeId);
    }

    @Override
    public Page<BomRecipe> listRecipes(String factoryId, BomRecipe.Status status, Pageable pageable) {
        if (status == null) {
            return recipeRepo.findByFactoryId(factoryId, pageable);
        }
        return recipeRepo.findByFactoryIdAndStatus(factoryId, status, pageable);
    }

    @Override
    @Transactional
    public BomRecipe calculateCost(String factoryId, String recipeId) {
        // 红线 3: 「试算」会把重算结果写回整族配方头 (recipeRepo.save), 不是只读 —— 同样先锁整族。
        BomRecipe recipe = lockFamilyForCostWrite(factoryId, recipeId);
        if (recipe.getStatus() == BomRecipe.Status.DRAFT) {
            assertPinnedDraft(factoryId, recipe);
        }
        // IMPORTANT: use refreshItemsInPlace to keep Hibernate PersistentBag reference intact.
        refreshItemsInPlace(recipe);
        recomputeFamilyCosts(recipe);
        // labor/overhead 留 Day 5 BomCostCalculationService 接入.
        return recipeRepo.save(recipe);
    }

    @Override
    @Transactional
    public BomRecipeItem addItem(String factoryId, String recipeId, BomRecipeItemDTO dto) {
        // N1: 先按 id 锁整族配方头再读 —— 重算会读同族别的成员的行并改写全族的头
        BomRecipe recipe = lockFamilyForCostWrite(factoryId, recipeId);
        if (recipe.getStatus() != BomRecipe.Status.DRAFT) {
            throw new IllegalStateException(
                    "只有 DRAFT 状态可加 item; 当前 status=" + recipe.getStatus());
        }
        assertPinnedDraft(factoryId, recipe);
        BomRecipeItem existing = resolveExistingItemForRequest(factoryId, recipe, dto, Set.of());
        BomRecipeItem item = existing == null
                ? buildItem(factoryId, recipe, dto)
                : applyItemUpdate(factoryId, recipe, existing, dto);
        item = itemRepo.save(item);
        substituteService.replaceForRecipeItem(
                factoryId,
                recipeId,
                item.getId(),
                dto.getSubstitutes() == null ? List.of() : dto.getSubstitutes());
        // Touch recipe to mark updated + recompute cost.
        // IMPORTANT: must NOT replace the Hibernate-managed collection reference (orphanRemoval=true).
        // Using clear+addAll keeps the same List instance so Hibernate's orphan tracking stays intact.
        refreshItemsInPlace(recipe);
        recomputeFamilyCosts(recipe);
        recipeRepo.save(recipe);
        return item;
    }

    @Override
    @Transactional
    public BomRecipeItem updateItem(String factoryId, Long itemId, BomRecipeItemDTO dto) {
        // 锁序 (红线 3 统一, 与调价批准 / 包材成本更正相同): 整族配方头 (按 id) -> 行 FOR UPDATE -> 再读配方头
        BomRecipeItem item = lockFamilyThenItem(factoryId, itemId);
        if (!factoryId.equals(item.getFactoryId())) {
            throw new IllegalArgumentException("配方项不属于该工厂");
        }
        BomRecipe recipe = loadRecipe(factoryId, item.getRecipeId());
        if (recipe.getStatus() != BomRecipe.Status.DRAFT) {
            throw new IllegalStateException(
                    "只有 DRAFT 状态可改 item; 当前 status=" + recipe.getStatus());
        }
        assertPinnedDraft(factoryId, recipe);
        applyItemUpdate(factoryId, recipe, item, dto);
        item = itemRepo.save(item);
        if (dto.getSubstitutes() != null) {
            substituteService.replaceForRecipeItem(
                    factoryId, recipe.getId(), item.getId(), dto.getSubstitutes());
        }
        refreshItemsInPlace(recipe);
        recomputeFamilyCosts(recipe);
        recipeRepo.save(recipe);
        return item;
    }

    @Override
    @Transactional
    public BomRecipeItem correctActivePackagingItemCost(String factoryId, Long itemId,
                                                        String reason, Long operatorId, String callerRole) {
        String trimmedReason = reason == null ? "" : reason.trim();
        if (trimmedReason.isEmpty() || trimmedReason.length() > 255) {
            throw new BusinessException(400, trimmedReason.isEmpty()
                    ? "BOM 成本更正原因不能为空" : "BOM 成本更正原因不能超过 255 字")
                    .withHintTarget("reason");
        }
        String normalizedRole = callerRole == null ? "" : callerRole.toLowerCase();
        if (!ACTIVE_COST_CORRECTION_ROLES.contains(normalizedRole)) {
            throw new BusinessException(403, "更正已生效 BOM 成本需要财务经理或工厂管理员角色")
                    .withHint("该动作会改变历史生产成本，权限与批次估值更正同级")
                    .withHintTarget("unitPrice");
        }
        if (operatorId == null) {
            throw new BusinessException(401, "无法识别成本更正操作人");
        }

        // 锁序 (红线 3 统一, 与调价批准同一顺序): 整族配方头 (按 id 升序) -> 行 FOR UPDATE。
        BomRecipeItem item = lockFamilyThenItem(factoryId, itemId);
        if (!factoryId.equals(item.getFactoryId())) {
            throw new BusinessException(403, "无权更正其他工厂的 BOM 成本");
        }
        BomRecipe recipe = recipeRepo.findById(item.getRecipeId())
                .filter(found -> factoryId.equals(found.getFactoryId()))
                .orElseThrow(() -> bomError(404, "BOM 配方不存在", "BOM_RECIPE_MISSING",
                        "请刷新后重新打开 BOM。", "bomRecipe"));
        if (recipe.getStatus() != BomRecipe.Status.ACTIVE || !Boolean.TRUE.equals(recipe.getIsCurrent())) {
            throw new BusinessException(409, "只能更正当前生效 BOM 的包材成本")
                    .withCode("BOM_COST_CORRECTION_NOT_CURRENT_ACTIVE");
        }
        if (!"PACKAGING".equalsIgnoreCase(item.getMaterialCategory()) || item.getMaterialTypeId() == null) {
            throw new BusinessException(409, "该明细不是可更正的包材投入行")
                    .withCode("BOM_COST_CORRECTION_PACKAGING_ONLY");
        }

        RawMaterialType material = materialTypeRepo.findByIdAndFactoryId(item.getMaterialTypeId(), factoryId)
                .orElseThrow(() -> new BusinessException(409, "包材档案不存在或不属于当前工厂")
                        .withCode("BOM_COST_CORRECTION_MATERIAL_MISSING"));
        BigDecimal authoritativePrice = material.getMovingAvgPrice() != null
                && material.getMovingAvgPrice().signum() > 0
                ? material.getMovingAvgPrice() : material.getUnitPrice();
        if (authoritativePrice == null || authoritativePrice.signum() <= 0) {
            throw new BusinessException(409, "包材档案没有有效移动均价或未税采购参考价")
                    .withCode("BOM_COST_CORRECTION_PRICE_MISSING")
                    .withHint("请先到原料类型字典维护含税采购参考价");
        }

        BigDecimal oldUnitPrice = item.getUnitPrice();
        BigDecimal oldItemCost = item.getItemCost();
        item.setUnitPrice(authoritativePrice);
        applyPriceUnitContract(item, material.getUnit());
        item.setActualQuantity(item.calculateActualQuantity());
        item.setItemCost(item.computeItemCost());
        if (sameNumber(oldUnitPrice, item.getUnitPrice()) && sameNumber(oldItemCost, item.getItemCost())) {
            throw new BusinessException(400, "BOM 包材单价与单项成本没有变化")
                    .withCode("BOM_COST_CORRECTION_NO_CHANGE");
        }

        item = itemRepo.save(item);
        refreshItemsInPlace(recipe);
        recomputeFamilyCosts(recipe);
        recipeRepo.save(recipe);
        itemCostCorrectionRepo.save(BomRecipeItemCostCorrection.builder()
                .id(UUID.randomUUID().toString())
                .factoryId(factoryId)
                .bomRecipeId(recipe.getId())
                .bomRecipeItemId(item.getId())
                .materialTypeId(item.getMaterialTypeId())
                .oldUnitPrice(oldUnitPrice)
                .newUnitPrice(item.getUnitPrice())
                .oldItemCost(oldItemCost)
                .newItemCost(item.getItemCost())
                .reason(trimmedReason)
                .correctedBy(operatorId)
                .correctedByRole(callerRole)
                .correctedAt(LocalDateTime.now())
                .build());
        log.info("更正当前 ACTIVE BOM 包材成本 factory={} recipe={} item={} material={} unitPrice={} itemCost={} role={} operator={}",
                factoryId, recipe.getId(), item.getId(), item.getMaterialTypeId(), item.getUnitPrice(),
                item.getItemCost(), callerRole, operatorId);
        return item;
    }

    private static boolean sameNumber(BigDecimal left, BigDecimal right) {
        return left == null ? right == null : right != null && left.compareTo(right) == 0;
    }

    @Override
    @Transactional
    public void deleteItem(String factoryId, Long itemId) {
        // 锁序 (红线 3 统一, 与调价批准 / 包材成本更正相同): 整族配方头 (按 id) -> 行 FOR UPDATE -> 再读配方头
        BomRecipeItem item = lockFamilyThenItem(factoryId, itemId);
        if (!factoryId.equals(item.getFactoryId())) {
            throw new IllegalArgumentException("配方项不属于该工厂");
        }
        BomRecipe recipe = loadRecipe(factoryId, item.getRecipeId());
        if (recipe.getStatus() != BomRecipe.Status.DRAFT) {
            throw new IllegalStateException(
                    "只有 DRAFT 状态可删 item; 当前 status=" + recipe.getStatus());
        }
        assertPinnedDraft(factoryId, recipe);
        if (hasCompleteWorkflowIdentity(item)) {
            throw bomError(409,
                    "Workflow 必需投入槽不能从 BOM 中删除",
                    "BOM_WORKFLOW_REQUIRED_INPUT_DELETE_FORBIDDEN",
                    "如需取消该投入，请先在 Workflow 中删除对应投入并保存新修订",
                    "workflow");
        }
        if (hasAnyWorkflowIdentity(item)) {
            throw bomError(409,
                    "BOM 明细的 Workflow 投入槽标识不完整，不能执行删除",
                    "BOM_WORKFLOW_INPUT_SLOT_IDENTITY_INCOMPLETE",
                    "请先刷新或修复该 BOM 草稿",
                    "bomItems");
        }
        assertNotRequiredWorkflowInputByMaterial(factoryId, recipe, item);
        item.softDelete();
        itemRepo.save(item);
        refreshItemsInPlace(recipe);
        recomputeFamilyCosts(recipe);
        recipeRepo.save(recipe);
    }

    /**
     * Legacy screens could replace a generated skeleton with an unbound RAW row. A row that
     * still uniquely represents a required pinned Workflow input is not a manual row and must
     * not be deletable. More than one matching slot is intentionally fail-closed.
     */
    private void assertNotRequiredWorkflowInputByMaterial(
            String factoryId,
            BomRecipe recipe,
            BomRecipeItem item) {
        if ("PACKAGING".equalsIgnoreCase(item.getMaterialCategory())) {
            return;
        }
        Map<String, BomWorkflowRevisionService.InputSlot> matches = new LinkedHashMap<>();
        for (BomRecipe member : familyForStatus(recipe)) {
            for (BomWorkflowRevisionService.InputSlot slot :
                    BomWorkflowRevisionService.resolveInputSlots(
                            bomWorkflowRevisionService.resolvePinnedGraph(factoryId, member))) {
                if (Objects.equals(slot.materialTypeId(), item.getMaterialTypeId())
                        && BomWorkflowRevisionService.unitsCompatible(slot.unit(), item.getUnit())
                        // 🔴 该槽已被另一行「带身份地」占着时, 本行就不是它的代表, 而是**重复行** ——
                        // 这道闸的本意(见方法 Javadoc)是「它还唯一代表着一个必需投入时不许删」,
                        // 但从来没检查过槽有没有被占。于是历史遗留的重复行**永远删不掉**:
                        // 系统自己造出来的行, 它又不让你删, 用户在界面上没有任何出路。
                        // (2026-08-01 六膳门实测: BOM 里三个辅料各有两行, 带端口那行用量为空
                        //  卡住领料, 而没端口的那行删不了。)
                        && !slotOccupiedByAnotherItem(recipe, item, slot)) {
                    matches.putIfAbsent(slotKey(slot), slot);
                }
            }
        }
        if (matches.size() > 1) {
            throw bomError(409,
                    "该 BOM 明细可对应多个 Workflow 必需投入槽，系统不能猜测要删除哪一个",
                    "BOM_WORKFLOW_INPUT_SLOT_AMBIGUOUS",
                    "请先刷新 BOM 草稿并恢复稳定投入槽标识",
                    "bomItems");
        }
        if (matches.size() == 1) {
            throw bomError(409,
                    "Workflow 必需投入槽不能从 BOM 中删除",
                    "BOM_WORKFLOW_REQUIRED_INPUT_DELETE_FORBIDDEN",
                    "如需取消该投入，请先在 Workflow 中删除对应投入并保存新修订",
                    "workflow");
        }
    }

    // ========== U5: 调料配方 CRUD ==========

    @Override
    public BomSeasoningResponse getSeasoning(String factoryId, String recipeId) {
        BomRecipe recipe = loadRecipe(factoryId, recipeId);
        return buildSeasoningResponse(recipe, seasoningItemRepo.findByRecipeIdOrderBySeqAsc(recipeId));
    }

    @Override
    public Optional<BomSeasoningResponse> getSeasoningByProduct(String factoryId, String productTypeId) {
        Optional<BomRecipe> opt = recipeRepo.findByFactoryIdAndProductTypeIdAndIsCurrentTrueAndStatus(
                factoryId, productTypeId, BomRecipe.Status.ACTIVE);
        return opt.map(recipe ->
                buildSeasoningResponse(recipe, seasoningItemRepo.findByRecipeIdOrderBySeqAsc(recipe.getId())));
    }

    @Override
    @Transactional
    public BomSeasoningResponse saveSeasoning(String factoryId, String recipeId, BomSeasoningSaveRequest req) {
        BomRecipe recipe = lockFamilyForCostWrite(factoryId, recipeId);
        // DRAFT-only guard — mirror the same check used in addItem/updateItem/deleteItem.
        if (recipe.getStatus() != BomRecipe.Status.DRAFT) {
            throw new IllegalStateException(
                    "只有 DRAFT 状态可修改调料配方; 当前 status=" + recipe.getStatus()
                    + ", 请克隆为新版本后再改");
        }
        assertPinnedDraft(factoryId, recipe);

        // Validate sections and resolve authoritative material snapshots before any write.
        List<SeasoningItemDTO> items = req.getSeasoningItems();
        List<RawMaterialType> resolvedMaterials = new ArrayList<>();
        List<String> resolvedProcessNodeIds = new ArrayList<>();
        Set<String> processMaterialKeys = new HashSet<>();
        if (items != null) {
            for (SeasoningItemDTO dto : items) {
                if (!"INJECTION".equals(dto.getSection()) && !"COOKING".equals(dto.getSection())) {
                    throw new BusinessException(400,
                            "调料 section 只允许 INJECTION 或 COOKING, 收到: " + dto.getSection())
                            .withHint("请将 section 改为 INJECTION(注射段) 或 COOKING(熟制段)")
                            .withHintTarget("section");
                }
                if (!"COOKING".equals(dto.getSection()) && dto.getSubsequentPotRatio() != null) {
                    throw new BusinessException(400, "只有熟制调料绑定可以设置续锅比例")
                            .withHintTarget("subsequentPotRatio");
                }
                resolvedProcessNodeIds.add(resolveUniqueProcessNodeId(factoryId, recipe, dto.getWorkProcessId()));
                if (dto.getMaterialTypeId() == null || dto.getMaterialTypeId().isBlank()) {
                    throw new BusinessException(400, "调料必须关联物料档案")
                            .withHint("请从原辅料档案中选择调料")
                            .withHintTarget("materialTypeId");
                }
                RawMaterialType material = materialTypeRepo.findById(dto.getMaterialTypeId())
                        .orElseThrow(() -> new BusinessException(400,
                                "调料关联的物料不存在: " + dto.getMaterialTypeId())
                                .withHint("请重新选择有效的原辅料")
                                .withHintTarget("materialTypeId"));
                if (!factoryId.equals(material.getFactoryId())) {
                    throw new BusinessException(400, "调料物料不属于当前工厂: " + dto.getMaterialTypeId())
                            .withHint("只能选择当前工厂的原辅料")
                            .withHintTarget("materialTypeId");
                }
                if (!Boolean.TRUE.equals(material.getIsActive())) {
                    throw new BusinessException(400, "调料物料已停用: " + material.getName())
                            .withHint("请启用该物料或选择其他原辅料")
                            .withHintTarget("materialTypeId");
                }
                if (material.getMovingAvgPrice() == null) {
                    throw new BusinessException(400, "调料物料缺少移动平均价: " + material.getName())
                            .withHint("请先完成该物料的采购入库或维护移动平均价")
                            .withHintTarget("materialTypeId");
                }
                String processKey = (dto.getWorkProcessId() == null ? "" : dto.getWorkProcessId())
                        + "\u0000" + dto.getMaterialTypeId();
                if (!processMaterialKeys.add(processKey)) {
                    throw new BusinessException(400, "该工序已添加该调料: " + material.getName())
                            .withHint("同一工序内同一种调料只能添加一次")
                            .withHintTarget("materialTypeId");
                }
                resolvedMaterials.add(material);
            }
        }

        List<ProcessInjectionConfigDTO> injectionConfigs = req.getInjectionConfigs();
        if (injectionConfigs != null) {
            Set<String> injectionProcessIds = items == null ? Set.of() : items.stream()
                    .filter(item -> "INJECTION".equals(item.getSection()))
                    .map(SeasoningItemDTO::getWorkProcessId)
                    .filter(id -> id != null && !id.isBlank())
                    .collect(java.util.stream.Collectors.toSet());
            Set<String> seenWp = new HashSet<>();
            for (ProcessInjectionConfigDTO config : injectionConfigs) {
                validateProductWorkProcess(factoryId, recipe, config.getWorkProcessId());
                if (!seenWp.add(config.getWorkProcessId())) {
                    throw new BusinessException(400, "同一工序的注射配置重复: " + config.getWorkProcessId())
                            .withHint("每道注射工序只能有一条绝对注射量配置");
                }
                if (config.getInjectionAmountKg() == null
                        || config.getInjectionAmountKg().compareTo(BigDecimal.ZERO) <= 0) {
                    throw new BusinessException(400, "注射量必须大于 0")
                            .withHintTarget("injectionAmountKg");
                }
                if (!injectionProcessIds.contains(config.getWorkProcessId())) {
                    throw new BusinessException(400, "注射配置没有对应的注射调料绑定: "
                            + config.getWorkProcessId())
                            .withHint("请先为该工序配置 INJECTION 调料明细")
                            .withHintTarget("workProcessId");
                }
            }
        }

        // Full-replace: soft-delete existing seasoning items, then insert new ones.
        // Mirror the pattern from updateRecipe (oldItems.softDelete + saveAll).
        // ⚠️ 走 repo 直写, 不碰 recipe.getSeasoningItems() (LAZY 受管集合, orphanRemoval=true).
        //    切勿在本 tx 内 saveAll 之后再读/改 recipe.getSeasoningItems() — 受管集合是 flush 前的
        //    旧快照, flush 时 orphanRemoval 会把刚插入的行当孤儿删掉 (audit R4 latent trap).
        List<BomSeasoningItem> oldItems = seasoningItemRepo.findByRecipeIdOrderBySeqAsc(recipeId);
        for (BomSeasoningItem old : oldItems) {
            old.softDelete();
        }
        seasoningItemRepo.saveAll(oldItems);

        List<BomSeasoningItem> newItems = new ArrayList<>();
        if (items != null) {
            for (int i = 0; i < items.size(); i++) {
                SeasoningItemDTO dto = items.get(i);
                RawMaterialType material = resolvedMaterials.get(i);
                BomSeasoningItem si = new BomSeasoningItem();
                si.setRecipeId(recipeId);
                si.setFactoryId(factoryId);
                si.setMaterialTypeId(material.getId());
                si.setSection(dto.getSection());
                si.setSeq(dto.getSeq() != null ? dto.getSeq() : 0);
                si.setName(material.getName());
                si.setDosagePerKgG(dto.getDosagePerKgG());
                si.setPriceSource1(material.getMovingAvgPrice());
                si.setPriceSource2(null);
                si.setCountInSeasoning(dto.getCountInSeasoning() != null ? dto.getCountInSeasoning() : Boolean.TRUE);
                si.setRemark(dto.getRemark());
                si.setWorkProcessId(dto.getWorkProcessId()); // 调料配方按工序 (2026-07-13)
                si.setWorkflowProcessNodeId(resolvedProcessNodeIds.get(i));
                si.setCostScope("SHARED");
                si.setSubsequentPotRatio(dto.getSubsequentPotRatio());
                newItems.add(si);
            }
        }
        seasoningItemRepo.saveAll(newItems);

        List<BomProcessInjectionConfig> oldConfigs = processInjectionConfigRepo
                .findByRecipeIdAndDeletedAtIsNull(recipeId);
        for (BomProcessInjectionConfig old : oldConfigs) {
            old.softDelete();
        }
        processInjectionConfigRepo.saveAll(oldConfigs);
        List<BomProcessInjectionConfig> newConfigs = new ArrayList<>();
        if (injectionConfigs != null) {
            for (ProcessInjectionConfigDTO dto : injectionConfigs) {
                BomProcessInjectionConfig config = new BomProcessInjectionConfig();
                config.setRecipeId(recipeId);
                config.setFactoryId(factoryId);
                config.setWorkProcessId(dto.getWorkProcessId());
                config.setInjectionAmountKg(dto.getInjectionAmountKg());
                config.setNotes(dto.getNotes());
                newConfigs.add(config);
            }
        }
        processInjectionConfigRepo.saveAll(newConfigs);

        recomputeFamilyCosts(recipe);
        recipeRepo.save(recipe);

        return buildSeasoningResponse(recipe, newItems);
    }

    private void validateProductWorkProcess(String factoryId, BomRecipe recipe, String workProcessId) {
        resolveUniqueProcessNodeId(factoryId, recipe, workProcessId);
    }

    private String resolveUniqueProcessNodeId(String factoryId, BomRecipe recipe, String workProcessId) {
        if (workProcessId == null || workProcessId.isBlank()) {
            throw new BusinessException(400, "调料必须选择工序")
                    .withHint("请选择该 SKU 配置的有效工序")
                    .withHintTarget("workProcessId");
        }
        List<com.cretas.aims.service.workflow.PinnedWorkflowGraph.ProcessStep> matches =
                bomWorkflowRevisionService.resolvePinnedGraph(factoryId, recipe).processes().stream()
                .filter(process -> workProcessId.equals(process.workProcessId()))
                .toList();
        if (matches.size() != 1) {
            throw new BusinessException(400, matches.isEmpty()
                    ? "所选工序不是该 SKU 固定工艺中的有效工序: " + workProcessId
                    : "固定工艺中存在重复工序节点，旧接口无法无歧义绑定: " + workProcessId)
                    .withHint("请使用按 Workflow 工序节点保存的辅料工作区")
                    .withHintTarget("workProcessId");
        }
        return matches.getFirst().processNodeId();
    }

    private BomSeasoningResponse buildSeasoningResponse(BomRecipe recipe, List<BomSeasoningItem> seasoningItems) {
        BomSeasoningResponse resp = new BomSeasoningResponse();
        resp.setBomRecipeId(recipe.getId());
        resp.setProductTypeId(recipe.getProductTypeId());
        resp.setProductName(recipe.getProductName());
        resp.setStatus(recipe.getStatus());
        resp.setSeasoningItems(seasoningItems);
        List<ProcessInjectionConfigDTO> configs = new ArrayList<>();
        for (BomProcessInjectionConfig config : processInjectionConfigRepo
                .findByRecipeIdAndDeletedAtIsNull(recipe.getId())) {
            ProcessInjectionConfigDTO dto = new ProcessInjectionConfigDTO();
            dto.setWorkProcessId(config.getWorkProcessId());
            dto.setInjectionAmountKg(config.getInjectionAmountKg());
            dto.setNotes(config.getNotes());
            configs.add(dto);
        }
        resp.setInjectionConfigs(configs);
        return resp;
    }

    /**
     * Refresh the recipe's Hibernate-managed items collection in-place.
     *
     * <p>Calling {@code recipe.setItems(newList)} after an addItem/updateItem/deleteItem
     * replaces the Hibernate PersistentBag reference, which triggers:
     * {@code HibernateException: A collection with cascade="all-delete-orphan" was no longer
     * referenced by the owning entity instance}.
     *
     * <p>Using {@code clear()} + {@code addAll()} keeps the same collection instance so
     * Hibernate's orphan-removal tracking remains intact.
     */
    /**
     * BOM 调价建议批准后重算配方头成本 (与 {@link #correctActivePackagingItemCost} 写完行之后的三步相同)。
     * MANDATORY: 只能在调用方已持有行锁 / 头锁的事务里调用, 不自己开事务。
     */
    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void recomputeCostsAfterItemPriceChange(BomRecipe recipe) {
        refreshItemsInPlace(recipe);
        recomputeFamilyCosts(recipe);
        recipeRepo.save(recipe);
    }

    private void refreshItemsInPlace(BomRecipe recipe) {
        List<BomRecipeItem> fresh = itemRepo.findByRecipeIdOrderBySortOrderAsc(recipe.getId());
        recipe.getItems().clear();
        recipe.getItems().addAll(fresh);
    }

    // ========== Helpers ==========

    private BomRecipe loadRecipe(String factoryId, String recipeId) {
        BomRecipe recipe = recipeRepo.findById(recipeId)
                .orElseThrow(() -> bomError(404,
                        "这个 BOM 配方不存在，可能已被删除",
                        "BOM_RECIPE_MISSING",
                        "请到「生产配置 → BOM/配方维护」确认该配方是否仍在，列表刷新后重试。配方ID: "
                                + recipeId,
                        "bomRecipe"));
        if (!factoryId.equals(recipe.getFactoryId())) {
            throw new IllegalArgumentException("配方不属于该工厂");
        }
        return recipe;
    }

    private void mergeRequestedItems(
            String factoryId, BomRecipe recipe, List<BomRecipeItemDTO> requested) {
        List<BomRecipeItem> existingItems =
                itemRepo.findByRecipeIdOrderBySortOrderAsc(recipe.getId());
        Set<Long> claimed = new HashSet<>();
        List<BomRecipeItem> persisted = new ArrayList<>();
        for (BomRecipeItemDTO dto : requested) {
            BomRecipeItem existing =
                    resolveExistingItemForRequest(factoryId, recipe, dto, claimed);
            BomRecipeItem item = existing == null
                    ? buildItem(factoryId, recipe, dto)
                    : applyItemUpdate(factoryId, recipe, existing, dto);
            item = itemRepo.save(item);
            if (item.getId() != null) {
                claimed.add(item.getId());
            }
            if (dto.getSubstitutes() != null) {
                substituteService.replaceForRecipeItem(
                        factoryId, recipe.getId(), item.getId(), dto.getSubstitutes());
            }
            persisted.add(item);
        }

        for (BomRecipeItem existing : existingItems) {
            if (claimed.contains(existing.getId())) {
                continue;
            }
            if (hasAnyWorkflowIdentity(existing)) {
                // Required server skeletons survive full-payload create/update/import operations.
                persisted.add(existing);
                continue;
            }
            existing.softDelete();
            itemRepo.save(existing);
        }
        refreshItemsInPlace(recipe);
    }

    private BomRecipeItem resolveExistingItemForRequest(
            String factoryId,
            BomRecipe recipe,
            BomRecipeItemDTO dto,
            Set<Long> claimed) {
        // 回料行不来自 Workflow 投入槽 —— 这整个方法在做的事(把请求认领到一条骨架行上)
        // 对它没有意义。⛔ 更要紧的是下面那句 Objects.equals(item.getMaterialTypeId(),
        // dto.getMaterialTypeId()) 在两边都是 null 时**恒真**: 让回料行走进去,
        // 等于给「null == null」开了一扇门, 迟早认领到别的行上。明写这一条把门关上。
        if (isSemiFinishedDto(dto)) {
            return null;
        }
        List<BomRecipeItem> existingItems =
                itemRepo.findByRecipeIdOrderBySortOrderAsc(recipe.getId());
        int identityCount = stableFieldCount(dto);
        List<BomRecipeItem> matches;
        if (identityCount == 3) {
            matches = existingItems.stream()
                    .filter(item -> !claimed.contains(item.getId()))
                    .filter(item -> Objects.equals(
                            item.getWorkflowMaterialNodeId(), dto.getWorkflowMaterialNodeId()))
                    .filter(item -> Objects.equals(
                            item.getWorkflowInputPortId(), dto.getWorkflowInputPortId()))
                    .filter(item -> Objects.equals(
                            item.getWorkflowEdgeId(), dto.getWorkflowEdgeId()))
                    .toList();
        } else if (identityCount == 0 && !isOutputCategory(dto.getMaterialCategory())) {
            // 🔴 这里以前额外要求 materialCategory 必须是 RAW, 于是 AUXILIARY / PACKAGING 的行
            // 匹配不到骨架 → 新建一行, 而骨架行因带 workflow 身份被保留 → **同一物料两行并存**,
            // 骨架那行 standard_quantity 为空。
            //
            // 根因是**两套分类被当成了同一个东西**: Workflow 的 materialKind 说的是「这个格子里
            // 放的是什么料」(调料在 Workflow 里就是 RAW_MATERIAL), BOM 的 materialCategory 说的是
            // 「这一行在配方里算哪类成本」(同一个调料该记 AUXILIARY)。拿业务成本分类当骨架身份
            // 判据, 所有非 RAW 的投入行必然重复。身份应当只看 物料 + 单位兼容性。
            //
            // 用户侧表现: 保存成功、界面正常, 直到**领料**才被拦「未配置 BOM 用量」——
            // 而他明明填过; 界面上那行是好的, 坏的是另一行影子记录。
            // prod 实测 (六膳门 BOM-20260801-001): 提交 4 行落库 7 行, 三个 AUXILIARY 各多一空行。
            //
            // ⛔ 仍然排除产出类 (BYPRODUCT): 骨架来自**投入端口**, 产出行不该绑到投入槽上。
            matches = existingItems.stream()
                    .filter(item -> !claimed.contains(item.getId()))
                    .filter(this::hasCompleteWorkflowIdentity)
                    .filter(item -> Objects.equals(item.getMaterialTypeId(), dto.getMaterialTypeId()))
                    .filter(item -> BomWorkflowRevisionService.unitsCompatible(
                            item.getUnit(), dto.getUnit()))
                    .toList();
        } else {
            return null;
        }
        if (matches.size() > 1) {
            throw bomError(409,
                    "当前原料可匹配多个 Workflow 投入槽，不能自动选择",
                    "BOM_WORKFLOW_INPUT_SLOT_AMBIGUOUS",
                    "请从工序投入槽中明确选择要配置的位置",
                    "workflowInputPortId");
        }
        return matches.stream().findFirst().orElse(null);
    }

    private BomRecipeItem applyItemUpdate(
            String factoryId,
            BomRecipe recipe,
            BomRecipeItem item,
            BomRecipeItemDTO dto) {
        if (isSemiFinishedDto(dto)) {
            return applySemiFinishedItem(factoryId, item, dto);
        }
        RawMaterialType material = materialTypeRepo.findById(dto.getMaterialTypeId())
                .filter(candidate -> candidate.getDeletedAt() == null)
                .orElseThrow(() -> new IllegalArgumentException(
                        "原料类型不存在或已删除, 请从字典选择: materialTypeId="
                                + dto.getMaterialTypeId()));
        if (!factoryId.equals(material.getFactoryId())) {
            throw new IllegalArgumentException(
                    "原料类型不属于该工厂: materialTypeId=" + dto.getMaterialTypeId());
        }
        // 原始单位快照必须在归一之前取 —— 归一后 dto.unit 恒等于档案单位
        String requestedUnit1 = dto.getUnit();
        prepareItemUnit(factoryId, dto, material);
        checkBomUnitCompatible(material, dto.getUnit());
        bindUnidentifiedRawItemToUniqueSlot(factoryId, recipe, dto, item);
        validateStableItemBinding(factoryId, recipe, dto, item);
        item.setMaterialTypeId(material.getId());
        item.setMaterialName(material.getName());
        applyPrimaryCode(dto, item, material);
        applyPackagingLevel(factoryId, recipe.getProductTypeId(), dto, material, item, requestedUnit1);
        validateItemQuantity(dto);
        applyDtoToItem(dto, item);
        applyMaterialMasterPricing(item, material);
        return item;
    }

    /**
     * 这一条 DTO 是不是「半成品(回料)行」。
     *
     * <p>判据是 {@code semiFinishedRefCode} 非空 —— 与实体侧
     * {@link BomRecipeItem#isSemiFinishedRow} 和 DB 约束
     * {@code chk_bri_material_ref_xor} 同一条。⛔ 不按 {@code materialCategory}
     * 字符串判: 那是可以被写错的展示字段, 身份列才是权威。
     */
    private static boolean isSemiFinishedDto(BomRecipeItemDTO dto) {
        return dto != null && dto.getSemiFinishedRefCode() != null
                && !dto.getSemiFinishedRefCode().isBlank();
    }

    /**
     * 写一条半成品(回料)行 —— 不良品在下一批当回料重投, 需要在标准配方里占一行。
     *
     * <p>与原料行的三点不同, 都是<b>因为回料不在原料仓</b>:
     * <ol>
     *   <li>没有 {@code materialTypeId} (原料档案外键), 身份是 {@code semiFinishedRefCode}
     *       = {@code semi_finished_inventory.intermediate_batch_no};</li>
     *   <li>不做 {@code RawMaterialType} 查档 / 跨厂校验 / 单位维度校验 / 包装层级推导 ——
     *       没有档案可查, 强行套用只会拿到 404;</li>
     *   <li>不做 {@code applyMaterialMasterPricing}: 回料的成本来自 WIP 移动均价
     *       ({@link com.cretas.aims.service.bom.NestedBomCostService} 的「先做后用」),
     *       ⛔ 不从原料档案继承单价。</li>
     * </ol>
     *
     * <p>⚠️ <b>不校验该编码当前存不存在于 WIP</b>: 标准配方是在半成品被生产出来<b>之前</b>
     * 就要写好的, 要求先有批次等于永远配不上。取不到 WIP 时成本诚实返 null
     * (见 NestedBomCostService), ⛔ 不伪造 0。
     */
    private BomRecipeItem applySemiFinishedItem(
            String factoryId, BomRecipeItem item, BomRecipeItemDTO dto) {
        // 单位空/不可识别由 normalizeItemUnit 统一拦 —— ⛔ 不在这里再写一份判据 (形态 D)。
        normalizeItemUnit(factoryId, dto);
        item.setMaterialTypeId(null);
        item.setSemiFinishedRefCode(dto.getSemiFinishedRefCode().trim());
        item.setMaterialName(dto.getSemiFinishedRefCode().trim());
        // 包装层级只对包材有意义; 回料行一律清空, 免得从别的分支带进残值。
        item.setPackagingSpecId(null);
        item.setPackagingSpecNameSnapshot(null);
        item.setPackagingRole(null);
        item.setNaturalQuantity(null);
        item.setNaturalUnit(null);
        item.setPackagingPackageUnitSnapshot(null);
        item.setPackagingBaseUnitSnapshot(null);
        item.setPackagingConversionFactorSnapshot(null);
        item.setPrimaryCode(null);
        item.setPrimaryCodeRef(null);
        validateItemQuantity(dto);
        applyDtoToItem(dto, item);
        // applyDtoToItem 默认 RAW —— 回料行必须落到自己的类别, 否则下游 (领料分类、
        // 替代物料闸) 会把它当原料处理。
        item.setMaterialCategory(BomRecipeItem.CATEGORY_SEMI_FINISHED);
        item.setPriceUnit(item.getUnit());
        item.setQuantityToPriceFactor(BigDecimal.ONE);
        return item;
    }

    /** Build new item from DTO with material_name + default unit rehydrated from raw_material_types. */
    private BomRecipeItem buildItem(String factoryId, BomRecipe recipe, BomRecipeItemDTO dto) {
        BomRecipeItem item = new BomRecipeItem();
        item.setRecipeId(recipe.getId());
        item.setFactoryId(factoryId);
        if (isSemiFinishedDto(dto)) {
            return applySemiFinishedItem(factoryId, item, dto);
        }
        item.setMaterialTypeId(dto.getMaterialTypeId());

        // Pre-check material_type_id exists in dictionary (better UX than FK violation).
        Optional<RawMaterialType> mt = materialTypeRepo.findById(dto.getMaterialTypeId());
        if (mt.isEmpty() || mt.get().getDeletedAt() != null) {
            throw new IllegalArgumentException(
                    "原料类型不存在或已删除, 请从字典选择: materialTypeId=" + dto.getMaterialTypeId());
        }
        // Cross-factory guard.
        if (!factoryId.equals(mt.get().getFactoryId())) {
            throw new IllegalArgumentException(
                    "原料类型不属于该工厂: materialTypeId=" + dto.getMaterialTypeId());
        }
        item.setMaterialName(mt.get().getName());

        applyPrimaryCode(dto, item, mt.get());

        // The UI displays localized labels (盒/箱) while material masters may hold
        // English historical codes (box/case). Resolve both through the shared unit
        // contract and persist one canonical code before compatibility/pricing checks.
        // 同上: 归一前取快照
        String requestedUnit2 = dto.getUnit();
        prepareItemUnit(factoryId, dto, mt.get());

        // T159-B R3: UoM dimension guard at BOM write time.
        checkBomUnitCompatible(mt.get(), dto.getUnit());

        bindUnidentifiedRawItemToUniqueSlot(factoryId, recipe, dto, null);
        applyPackagingLevel(factoryId, recipe.getProductTypeId(), dto, mt.get(), item, requestedUnit2);

        validateItemQuantity(dto);
        validateStableItemBinding(factoryId, recipe, dto, null);
        applyDtoToItem(dto, item);
        applyMaterialMasterPricing(item, mt.get());
        return item;
    }

    /**
     * Canonicalize units before persistence. Packaging units are inherited
     * from the selected material master and cannot be independently selected
     * in a BOM row.
     */
    private void prepareItemUnit(String factoryId, BomRecipeItemDTO dto, RawMaterialType material) {
        if ("PACKAGING".equalsIgnoreCase(dto.getMaterialCategory())) {
            // 🔴 2026-08-03 (P7): 单位不匹配<b>不在这里抛</b>。
            //
            // 本方法在 applyPackagingLevel <b>之前</b>调用(2270/2277 与 2309/2315 两对),
            // 若在此直接抛, 用户永远先只看到「单位必须继承」这一条, 走不到后面
            // 「角色 + 自然用量」的聚合报错 —— 三条必填还是要来回试三次。
            // 判定与赋值留在这里(下游依赖 dto.unit 已归一), 报错交给 applyPackagingLevel 统一收齐。
            dto.setUnit(canonicalUnitOrThrow(factoryId, material.getUnit(), "unit"));
            return;
        }
        normalizeItemUnit(factoryId, dto);
    }

    private void validateItemQuantity(BomRecipeItemDTO dto) {
        String category = dto.getMaterialCategory() == null ? "RAW" : dto.getMaterialCategory();
        BigDecimal quantity = dto.getStandardQuantity();
        if ((quantity == null && "PACKAGING".equalsIgnoreCase(category))
                || (quantity != null && quantity.compareTo(BigDecimal.ZERO) <= 0)) {
            throw new IllegalArgumentException("包材用量必须大于 0；原料和工序辅料可由计划/报工确定实际用量");
        }
    }

    private void applyPackagingLevel(
            String factoryId,
            String productTypeId,
            BomRecipeItemDTO dto,
            RawMaterialType material,
            BomRecipeItem item,
            /**
             * 调用方传进来的<b>原始</b>单位快照 —— 必须在 prepareItemUnit 归一<b>之前</b>取。
             * 归一后 dto.unit 恒等于档案单位, 再比就永远相等, 「另选了单位」这条判据会失效。
             * 加成位置参数(而不是从 dto 里读)是为了让编译器把两个调用点都逼出来。
             */
            String requestedUnit) {
        if (!"PACKAGING".equalsIgnoreCase(dto.getMaterialCategory())) {
            item.setPackagingSpecId(null);
            item.setPackagingSpecNameSnapshot(null);
            item.setPackagingRole(null);
            item.setNaturalQuantity(null);
            item.setNaturalUnit(null);
            item.setPackagingPackageUnitSnapshot(null);
            item.setPackagingBaseUnitSnapshot(null);
            item.setPackagingConversionFactorSnapshot(null);
            return;
        }
        // 🔴 2026-08-03 (P7): 三条必填<b>一次收齐再报</b>, 不再逐条抛。
        //
        // 原来是三个连续的 if-throw: 角色 → 单位 → 自然用量。用户填一次只被告知一条,
        // 要来回试三次才凑齐, 而且第 2 条(不能另选单位)与第 3 条组合起来还反直觉 ——
        // 「不能另选」≠「可以不填」。三条本身都合理, 问题只在<b>一次只说一条</b>。
        String materialUnit = canonicalUnitOrThrow(factoryId, material.getUnit(), "unit");
        // 🔴 2026-08-27: 第三层兜底 —— 物料档案上的「每产品单位用量」(packQtyPerProduct)。
        //
        // 那个字段由 #759 (feat(bom): 包材规格参与BOM配比自动推算) 引入, 连同 Flyway DDL、
        // DTO、web-admin 输入框和 8 个单测。它当时喂的是 `BomRecipeServiceImpl
        // .applyPackagingSpecAutoInfer()` → dto.standardQuantity。
        // 本方法 (2026-08-03 P7) 把包材契约换成「包装层级 + 自然用量」之后,
        // standardQuantity 变成**推导值** (naturalQuantity ÷ 换算系数, 见下方),
        // 那个方法随之消失 —— 而**字段、DDL、输入框、Javadoc 承诺全留着**。
        //
        // ⇒ 用户在物料档案里配好了「每产品用量」, 建 BOM 行时仍被这里的三条必填
        //   拒绝, 要求他手填**同一个数**。生产实测: 484 个原料类型里 7 个填了这个字段。
        //
        // ⚠️ 接的是 naturalQuantity 而**不是** standardQuantity: 两者语义相同
        //   (都是「每成品单位需要多少个包材, 自然单位」), 而 standardQuantity 在下面会被
        //   naturalQuantity ÷ conversionFactor 覆盖 —— 塞那一层会双重换算。
        //
        // ⛔ 手填优先不变: 只有 naturalQuantity 和 standardQuantity **都**为空才取档案值。
        //
        // ⚠️ 它是怎么藏了这么久的: 那 8 个单测确实红着, 但红的原因是另一道后加的闸
        //   (assertPinnedDraft「BOM 草稿尚未自动关联已保存的 Workflow 修订」),
        //   一条都没跑到被测行为; 而这 8 条已登记进 known-failing-tests.txt。
        //   「机制没了」被「测试早就红着且已挂账」完全掩盖。
        BigDecimal naturalQuantity = dto.getNaturalQuantity() != null
                ? dto.getNaturalQuantity()
                : dto.getStandardQuantity() != null
                        ? dto.getStandardQuantity()
                        : material.getPackQtyPerProduct();

        List<String> packagingIssues = new ArrayList<>();
        List<String> packagingHints = new ArrayList<>();
        String firstCode = null;
        String firstTarget = null;
        if (dto.getPackagingRole() == null || dto.getPackagingRole().isBlank()) {
            packagingIssues.add("包材必须选择所在包装层级的业务角色");
            packagingHints.add("角色: 请选择成品容器、封装或外包装等");
            firstCode = "BOM_PACKAGING_ROLE_REQUIRED";
            firstTarget = "packagingRole";
        }
        // ⚠️ dto.unit 已被 prepareItemUnit 归一成档案单位, 这里再比就恒等 ——
        // 所以判据用调用方传进来的<b>原始</b>单位 requestedUnit(在 applyPackagingLevel 入口取快照)。
        if (requestedUnit != null && !requestedUnit.isBlank()
                && !unitContractService.areEquivalent(factoryId, requestedUnit, materialUnit)) {
            packagingIssues.add("包材单位必须继承物料档案，不能在 BOM 中另选");
            packagingHints.add("单位: 原样回传物料档案的「" + materialUnit + "」(必须回传, 不能省略)");
            if (firstCode == null) {
                firstCode = "BOM_PACKAGING_UNIT_MISMATCH";
                firstTarget = "unit";
            }
        }
        if (naturalQuantity == null || naturalQuantity.compareTo(BigDecimal.ZERO) <= 0) {
            packagingIssues.add("包材自然用量必须大于 0");
            packagingHints.add("自然用量: 每个当前包装规格所需的包材数量");
            if (firstCode == null) {
                firstCode = "BOM_PACKAGING_QUANTITY_REQUIRED";
                firstTarget = "naturalQuantity";
            }
        }
        if (!packagingIssues.isEmpty()) {
            throw bomError(400, String.join("；", packagingIssues),
                    packagingIssues.size() > 1 ? "BOM_PACKAGING_FIELDS_REQUIRED" : firstCode,
                    "请一次补齐: " + String.join("; ", packagingHints),
                    firstTarget);
        }
        dto.setUnit(materialUnit);

        item.setPackagingRole(dto.getPackagingRole().trim());
        item.setNaturalQuantity(naturalQuantity);
        item.setNaturalUnit(materialUnit);
        if (dto.getPackagingSpecId() == null || dto.getPackagingSpecId().isBlank()) {
            dto.setStandardQuantity(naturalQuantity);
            item.setPackagingSpecId(null);
            item.setPackagingSpecNameSnapshot("基本规格");
            item.setPackagingPackageUnitSnapshot(null);
            item.setPackagingBaseUnitSnapshot(null);
            item.setPackagingConversionFactorSnapshot(BigDecimal.ONE);
            return;
        }

        ProductPackagingSpec spec = packagingSpecRepository
                .findByIdAndFactoryIdAndProductTypeIdAndActiveTrue(
                        dto.getPackagingSpecId(), factoryId, productTypeId)
                .orElseThrow(() -> bomError(400, "所选包装规格不存在、已停用或不属于当前 SKU",
                        "BOM_PACKAGING_SPEC_INVALID", "请刷新 SKU 包装规格后重新选择", "packagingSpecId"));
        if (spec.getConversionFactor() == null || spec.getConversionFactor().compareTo(BigDecimal.ZERO) <= 0) {
            throw bomError(409, "SKU 包装规格换算系数无效",
                    "BOM_PACKAGING_SPEC_CONVERSION_INVALID", "请先修正 SKU 包装规格", "packagingSpecId");
        }
        dto.setStandardQuantity(naturalQuantity.divide(spec.getConversionFactor(), 8, RoundingMode.HALF_UP));
        item.setPackagingSpecId(spec.getId());
        item.setPackagingSpecNameSnapshot(spec.getName());
        item.setPackagingPackageUnitSnapshot(spec.getPackageUnit());
        item.setPackagingBaseUnitSnapshot(spec.getBaseUnit());
        item.setPackagingConversionFactorSnapshot(spec.getConversionFactor());
    }

    /** BOM 价格只读继承物料主数据/库存移动均价，禁止形成第二套人工价格真值。 */
    private void applyMaterialMasterPricing(BomRecipeItem item, RawMaterialType material) {
        BigDecimal price = material.getMovingAvgPrice() != null
                ? material.getMovingAvgPrice()
                : material.getUnitPrice();
        item.setUnitPrice(price);
        applyPriceUnitContract(item, material.getUnit());
        item.setTaxRate(material.getTaxRate() == null
                ? null
                : material.getTaxRate().getRate().multiply(BigDecimal.valueOf(100)));
        // 🔴 带完价必须【重算】缓存成本 —— 否则 item_cost 与同一行的 unit_price 必然对不上。
        //
        //   调用方的顺序是:
        //       applyDtoToItem(dto, item);            // 末尾 setItemCost(computeItemCost())
        //       applyMaterialMasterPricing(item, ...) // 【之后】才带真实单价
        //
        //   于是 itemCost 是拿 DTO 里那个(通常为空的)单价算的, 而 unitPrice 来自物料主数据
        //   —— 两个字段各自都"对", 合起来必然不一致。本仓形态 D: 同一个东西两份, 必定漂。
        //
        //   实测(2026-08-25 生产库): 8 行可算的 BOM 行里 5 行不一致(62.5%), 其中 3 行是
        //   item_cost=0 而 unit_price>0:
        //       成品盒  qty 1.0000  单价 0.0100  存的成本 0.0000  应为 0.0100
        //       封膜    qty 0.0500  单价 8.8500  存的成本 0.0000  应为 0.4425
        //       外箱    qty 0.1250  单价 0.4400  存的成本 0.0000  应为 0.0550
        //   另有原料行 存 23.1250 / 应为 22.5866。
        //
        //   ⛔ 不改调用顺序: 那会牵动三个调用点的语义(1515 骨架行没有 standardQuantity)。
        //      在带价这一步收尾重算, 是最小且必然正确的位置 —— 谁改了价谁负责刷新派生值。
        item.setActualQuantity(item.calculateActualQuantity());
        item.setItemCost(item.computeItemCost());
    }

    private void applyPriceUnitContract(BomRecipeItem item, String rawPriceUnit) {
        String requestedPriceUnit = rawPriceUnit != null && !rawPriceUnit.isBlank()
                ? rawPriceUnit : item.getUnit();
        String priceUnit = canonicalUnitOrThrow(item.getFactoryId(), requestedPriceUnit, "priceUnit");
        item.setPriceUnit(priceUnit);
        if (item.getUnit() == null || priceUnit == null || item.getUnit().equals(priceUnit)) {
            item.setQuantityToPriceFactor(BigDecimal.ONE);
            return;
        }
        MaterialUomConverter.ConversionResult conversion = materialUomConverter.toComparableQuantity(
                item.getMaterialTypeId(), BigDecimal.ONE, item.getUnit(), priceUnit);
        if (!conversion.isConverted() || conversion.getQuantity() == null) {
            throw new BusinessException(409,
                    "BOM 数量单位无法换算到计价单位: " + item.getUnit() + " → " + priceUnit);
        }
        item.setQuantityToPriceFactor(conversion.getQuantity());
    }

    /** Apply DTO fields to entity (used by add + update). */
    private void applyDtoToItem(BomRecipeItemDTO dto, BomRecipeItem item) {
        item.setStandardQuantity(dto.getStandardQuantity());
        // 🔴 行级出成率已废弃: 出成率的权威载体是配方头 bom_recipes.overall_yield_rate,
        //    ⛔ 不再让 BOM 单行人工反推。旧列保留 100% 中性值, 兼容存量成本公式和 NOT NULL 约束。
        // ⚠️ 2026-09-06: 因为这里恒写 100.00, prod 上 bom_recipe_items 144/144 行全是 100.00 ——
        //    ProductionPlanServiceImpl 里那个「行级出成率 != 100 ⇒ 主料」的判据因此恒为假,
        //    把缺料预警的出成率折算静默关了三周。该判据已删除 (主料身份改由 workflow
        //    INPUT 端口份额 PlanInputShareResolver 定义)。⛔ 不要再拿这一列当主料标记。
        item.setYieldRate(new BigDecimal("100.00"));
        item.setUnit(dto.getUnit());
        item.setUnitPrice(dto.getUnitPrice());
        // F6 诚实 null: taxRate 未传 → 保持 null (不默认 0%). 默认 0% 会把"未配置税率"静默当
        //   "未税/含税无差", 成本侧失真. null → 上层成本计算诚实标缺, 让用户补填.
        item.setTaxRate(dto.getTaxRate());
        item.setMaterialCategory(dto.getMaterialCategory() != null ? dto.getMaterialCategory() : "RAW");
        if (dto.getWorkflowMaterialNodeId() != null) {
            item.setWorkflowMaterialNodeId(dto.getWorkflowMaterialNodeId());
        }
        if (dto.getWorkflowInputPortId() != null) {
            item.setWorkflowInputPortId(dto.getWorkflowInputPortId());
        }
        if (dto.getWorkflowEdgeId() != null) {
            item.setWorkflowEdgeId(dto.getWorkflowEdgeId());
        }
        if (dto.getCostScope() != null) {
            item.setCostScope(dto.getCostScope());
        } else if (item.getCostScope() == null) {
            item.setCostScope("PACKAGING".equalsIgnoreCase(item.getMaterialCategory())
                    ? "OUTPUT_EXCLUSIVE" : "SHARED");
        }
        if (dto.getCostScopeKey() != null) {
            item.setCostScopeKey(dto.getCostScopeKey());
        }
        item.setSortOrder(dto.getSortOrder() != null ? dto.getSortOrder() : 0);
        item.setIsOptional(dto.getIsOptional() != null ? dto.getIsOptional() : false);
        item.setSubstituteGroup(dto.getSubstituteGroup());
        item.setRemark(dto.getRemark());
        // SP4-T3: 按份计量 + 半成品引用
        item.setPerPortion(dto.getPerPortion() != null ? dto.getPerPortion() : false);
        item.setSemiFinishedRefCode(dto.getSemiFinishedRefCode());
        // SP1: 嵌套 BOM 子产品引用 (组合装/先做后用)
        item.setSubProductTypeId(dto.getSubProductTypeId());
        // SP8: primaryCode null-guard update. primaryCodeRef is a legacy alias.
        if (dto.getPrimaryCode() != null) {
            item.setPrimaryCode(dto.getPrimaryCode());
            item.setPrimaryCodeRef(dto.getPrimaryCode());
        }
        if (dto.getPrimaryCodeRef() != null) {
            item.setPrimaryCodeRef(dto.getPrimaryCodeRef());
            if (dto.getPrimaryCode() == null) {
                item.setPrimaryCode(dto.getPrimaryCodeRef());
            }
        }
        // Cache actual_quantity (also computable @Transient, but cached for query speed).
        // Note: item_cost for nested-component rows is resolved via NestedBomCostService at recipe-level;
        // the cached itemCost here reflects only the local unitPrice (plain material rows).
        // recomputeMaterialCost will use NestedBomCostService.resolveItemCost for subProductTypeId rows.
        item.setActualQuantity(item.calculateActualQuantity());
        item.setItemCost(item.computeItemCost());
    }

    /**
     * Stable Workflow slot identities are server-owned business context. A client may
     * round-trip them during a full-replace import, but it cannot re-point an existing
     * item or invent a node/port/edge tuple outside the pinned target DAG slice.
     */
    private void validateStableItemBinding(
            String factoryId,
            BomRecipe recipe,
            BomRecipeItemDTO dto,
            BomRecipeItem existing) {
        if (existing != null && hasAnyWorkflowIdentity(existing)) {
            if (!hasCompleteWorkflowIdentity(existing)) {
                throw bomError(409,
                        "BOM 明细已有不完整的 Workflow 投入槽标识",
                        "BOM_WORKFLOW_INPUT_SLOT_IDENTITY_INCOMPLETE",
                        "请刷新或修复该 BOM 草稿后重试",
                        "bomItems");
            }
            assertStableFieldUnchanged(
                    "materialNodeId", existing.getWorkflowMaterialNodeId(), dto.getWorkflowMaterialNodeId());
            assertStableFieldUnchanged(
                    "inputPortId", existing.getWorkflowInputPortId(), dto.getWorkflowInputPortId());
            assertStableFieldUnchanged(
                    "edgeId", existing.getWorkflowEdgeId(), dto.getWorkflowEdgeId());
            assertStableFieldUnchanged("costScope", existing.getCostScope(), dto.getCostScope());
            assertStableFieldUnchanged(
                    "costScopeKey", existing.getCostScopeKey(), dto.getCostScopeKey());
            dto.setWorkflowMaterialNodeId(existing.getWorkflowMaterialNodeId());
            dto.setWorkflowInputPortId(existing.getWorkflowInputPortId());
            dto.setWorkflowEdgeId(existing.getWorkflowEdgeId());
            dto.setCostScope(existing.getCostScope());
            dto.setCostScopeKey(existing.getCostScopeKey());
        }

        int identityCount = stableFieldCount(dto);
        if (identityCount > 0 && identityCount < 3) {
            throw bomError(409,
                    "Workflow 投入槽标识不完整，不能保存 BOM 明细",
                    "BOM_WORKFLOW_INPUT_SLOT_IDENTITY_INCOMPLETE",
                    "请刷新 BOM 工作区后重试；不要手工修改工艺标识",
                    "bomItems");
        }

        if (identityCount == 3) {
            BomWorkflowRevisionService.InputSlot slot =
                    BomWorkflowRevisionService.resolveInputSlots(
                                    bomWorkflowRevisionService.resolvePinnedGraph(factoryId, recipe))
                            .stream()
                            .filter(candidate -> dto.getWorkflowMaterialNodeId().equals(candidate.materialNodeId()))
                            .filter(candidate -> dto.getWorkflowInputPortId().equals(candidate.inputPortId()))
                            .filter(candidate -> dto.getWorkflowEdgeId().equals(candidate.edgeId()))
                            .findFirst()
                            .orElseThrow(() -> bomError(409,
                                    "Workflow 投入槽已变化，不能保存到当前 BOM 工艺来源",
                                    "BOM_WORKFLOW_INPUT_SLOT_MISMATCH",
                                    ErrorMessages.text("bom.reviewAndApplyWorkflowHint"),
                                     "workflow"));
            if (!Objects.equals(slot.materialTypeId(), dto.getMaterialTypeId())) {
                throw bomError(409,
                        "Workflow 投入槽的主物料不能在 BOM 中改成其他物料",
                        "BOM_WORKFLOW_INPUT_SLOT_MATERIAL_MISMATCH",
                        "请把其他可替换物料配置为该主项的结构化替代料",
                        "substitutes");
            }
            InputCostProfile expectedProfile =
                    resolveExpectedInputProfile(factoryId, recipe, slot);
            if (dto.getCostScope() != null
                    && !expectedProfile.costScope().equals(dto.getCostScope())) {
                throw bomError(409,
                        "BOM 明细成本范围与固定工艺路径不一致",
                        "BOM_WORKFLOW_COST_SCOPE_MISMATCH",
                        "请刷新 BOM 工作区后重试",
                        "bomItems");
            }
            if (dto.getCostScopeKey() != null
                    && !expectedProfile.costScopeKey().equals(dto.getCostScopeKey())) {
                throw bomError(409,
                        "BOM 明细成本目标与固定工艺路径不一致",
                        "BOM_WORKFLOW_COST_SCOPE_TARGET_MISMATCH",
                        "请刷新 BOM 工作区后重试",
                        "bomItems");
            }
            dto.setCostScope(expectedProfile.costScope());
            dto.setCostScopeKey(expectedProfile.costScopeKey());
            return;
        }

        if ("RAW".equalsIgnoreCase(
                dto.getMaterialCategory() == null ? "RAW" : dto.getMaterialCategory())) {
            throw bomError(409,
                    "已固定 Workflow 的原料行必须绑定唯一投入槽",
                    "BOM_WORKFLOW_RAW_INPUT_SLOT_REQUIRED",
                    "请从系统生成的投入槽配置主料，不要新建无工艺身份的原料行",
                    "workflowInputPortId");
        }

        String expectedManualScope = "PACKAGING".equalsIgnoreCase(dto.getMaterialCategory())
                ? "OUTPUT_EXCLUSIVE" : "SHARED";
        if (dto.getCostScope() != null && !expectedManualScope.equals(dto.getCostScope())) {
            throw bomError(409,
                    "手工明细成本范围与物料用途不一致",
                    "BOM_MANUAL_ITEM_COST_SCOPE_MISMATCH",
                    "包材只能归属当前产出；共享投入必须由工艺投入槽生成",
                    "bomItems");
        }
        dto.setCostScope(expectedManualScope);
        String expectedManualScopeKey = "OUTPUT_EXCLUSIVE".equals(expectedManualScope)
                ? recipe.getTargetTerminalNodeId()
                : BomWorkflowRevisionService.canonicalCostScopeKey(
                        familyForStatus(recipe).stream()
                                .map(BomRecipe::getTargetTerminalNodeId)
                                .toList());
        if (dto.getCostScopeKey() != null
                && !expectedManualScopeKey.equals(dto.getCostScopeKey())) {
            throw bomError(409,
                    "手工明细成本目标与当前固定产出集合不一致",
                    "BOM_MANUAL_ITEM_COST_SCOPE_TARGET_MISMATCH",
                    "请刷新 BOM 工作区后重试；成本归属由系统自动确定",
                    "bomItems");
        }
        dto.setCostScopeKey(expectedManualScopeKey);
    }

    private void bindUnidentifiedRawItemToUniqueSlot(
            String factoryId,
            BomRecipe recipe,
            BomRecipeItemDTO dto,
            BomRecipeItem existing) {
        if (stableFieldCount(dto) != 0
                || (existing != null && hasAnyWorkflowIdentity(existing))
                || !"RAW".equalsIgnoreCase(
                        dto.getMaterialCategory() == null ? "RAW" : dto.getMaterialCategory())) {
            return;
        }
        List<BomRecipe> family = familyForStatus(recipe);
        BomRecipe main = family.stream()
                .filter(member -> member.getOutputRole() == BomRecipe.OutputRole.MAIN)
                .findFirst()
                .orElse(recipe);
        Map<String, List<BomWorkflowRevisionService.InputSlot>> slotsByRecipe =
                new LinkedHashMap<>();
        for (BomRecipe member : family) {
            slotsByRecipe.put(member.getId(), BomWorkflowRevisionService.resolveInputSlots(
                    bomWorkflowRevisionService.resolvePinnedGraph(factoryId, member)));
        }
        List<InputCostProfile> matches = resolveInputCostProfiles(
                        family, slotsByRecipe, main).stream()
                .filter(profile -> Objects.equals(profile.owner().getId(), recipe.getId()))
                .filter(profile -> Objects.equals(
                        profile.slot().materialTypeId(), dto.getMaterialTypeId()))
                .filter(profile -> BomWorkflowRevisionService.unitsCompatible(
                        profile.slot().unit(), dto.getUnit()))
                .toList();
        if (matches.size() > 1) {
            throw bomError(409,
                    "原料 " + dto.getMaterialTypeId() + " 对应多个 Workflow 投入槽",
                    "BOM_WORKFLOW_INPUT_SLOT_AMBIGUOUS",
                    "请明确选择具体工序投入槽后再保存",
                    "workflowInputPortId");
        }
        if (matches.isEmpty()) {
            throw bomError(409,
                    "当前原料不是该 BOM Family 中可唯一识别的 Workflow 投入",
                    "BOM_WORKFLOW_RAW_INPUT_SLOT_REQUIRED",
                    "如属工序辅料，请在辅料区配置；如属替代料，请添加到对应主项",
                    "workflowInputPortId");
        }
        InputCostProfile profile = matches.getFirst();
        dto.setWorkflowMaterialNodeId(profile.slot().materialNodeId());
        dto.setWorkflowInputPortId(profile.slot().inputPortId());
        dto.setWorkflowEdgeId(profile.slot().edgeId());
        dto.setCostScope(profile.costScope());
        dto.setCostScopeKey(profile.costScopeKey());
    }

    /**
     * 该 BOM 行是不是<b>产出</b>类。
     *
     * <p>Workflow 骨架行来自<b>投入端口</b>, 所以产出类的行不该去认领投入槽。
     * 其余分类 (RAW / AUXILIARY / PACKAGING / 未填) 都是投入, 一律参与骨架匹配 ——
     * 「这一行算哪类成本」与「它占哪个投入槽」是两件事。
     */
    private boolean isOutputCategory(String materialCategory) {
        return "BYPRODUCT".equalsIgnoreCase(materialCategory);
    }

    private int stableFieldCount(BomRecipeItemDTO dto) {
        return (hasText(dto.getWorkflowMaterialNodeId()) ? 1 : 0)
                + (hasText(dto.getWorkflowInputPortId()) ? 1 : 0)
                + (hasText(dto.getWorkflowEdgeId()) ? 1 : 0);
    }

    private boolean hasAnyWorkflowIdentity(BomRecipeItem item) {
        return hasText(item.getWorkflowMaterialNodeId())
                || hasText(item.getWorkflowInputPortId())
                || hasText(item.getWorkflowEdgeId());
    }

    private boolean hasCompleteWorkflowIdentity(BomRecipeItem item) {
        return hasText(item.getWorkflowMaterialNodeId())
                && hasText(item.getWorkflowInputPortId())
                && hasText(item.getWorkflowEdgeId());
    }

    private InputCostProfile resolveExpectedInputProfile(
            String factoryId,
            BomRecipe recipe,
            BomWorkflowRevisionService.InputSlot expectedSlot) {
        List<BomRecipe> family = familyForStatus(recipe);
        BomRecipe main = family.stream()
                .filter(member -> member.getOutputRole() == BomRecipe.OutputRole.MAIN)
                .findFirst()
                .orElse(recipe);
        Map<String, List<BomWorkflowRevisionService.InputSlot>> slotsByRecipe =
                new LinkedHashMap<>();
        for (BomRecipe member : family) {
            slotsByRecipe.put(member.getId(), BomWorkflowRevisionService.resolveInputSlots(
                    bomWorkflowRevisionService.resolvePinnedGraph(factoryId, member)));
        }
        return resolveInputCostProfiles(family, slotsByRecipe, main).stream()
                .filter(profile -> slotKey(profile.slot()).equals(slotKey(expectedSlot)))
                .findFirst()
                .orElseThrow(() -> bomError(409,
                        "当前 Workflow 投入槽不属于 BOM Family 的固定工艺路径",
                        "BOM_WORKFLOW_INPUT_SLOT_SCOPE_MISSING",
                        ErrorMessages.text("bom.reviewAndApplyWorkflowHint"),
                        "workflow"));
    }

    private void assertStableFieldUnchanged(String field, String existing, String requested) {
        if (requested != null && !Objects.equals(existing, requested)) {
            throw bomError(409,
                    "BOM 明细的固定工艺标识不能在普通编辑中修改: " + field,
                    "BOM_WORKFLOW_INPUT_SLOT_IMMUTABLE",
                    ErrorMessages.text("bom.reviewAndApplyWorkflowHint"),
                    "workflow");
        }
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private void normalizeItemUnit(String factoryId, BomRecipeItemDTO dto) {
        if (dto.getUnit() == null || dto.getUnit().isBlank()) {
            throw bomError(400,
                    "BOM 明细单位不能为空",
                    "BOM_ITEM_UNIT_REQUIRED",
                    "请从物料主数据或工厂单位目录选择计量单位",
                    "unit");
        }
        dto.setUnit(canonicalUnitOrThrow(factoryId, dto.getUnit(), "unit"));
    }

    private String canonicalUnitOrThrow(String factoryId, String rawUnit, String hintTarget) {
        if (rawUnit == null || rawUnit.isBlank()) {
            return rawUnit;
        }
        UnitNormalizationResult normalized = unitContractService.normalize(factoryId, rawUnit);
        if (!normalized.recognized() || normalized.code() == null) {
            throw bomError(400,
                    "BOM 明细单位无法识别: " + rawUnit,
                    "BOM_ITEM_UNIT_UNKNOWN",
                    "请从物料主数据或工厂单位目录选择有效计量单位",
                    hintTarget);
        }
        return normalized.code();
    }

    /**
     * Recompute material cost from items (sum of itemCost).
     *
     * <p>SP1: 嵌套 BOM 聚合 — 若某行有 {@code subProductTypeId} (组合装子产品或先做后用半成品),
     * 委托 {@link NestedBomCostService#resolveItemCost} 处理递归成本 + WIP 移动均价优先;
     * 普通原材料行仍走 {@code item.computeItemCost()} (actualQuantity × unitPrice)，
     * <b>不破坏单层 BOM 现有行为</b>。
     *
     * <p>诚实 null 传播: 任一行成本 null (未定价) → 整体 totalMaterialCost = null。
     */
    private void recomputeFamilyCosts(BomRecipe changed) {
        // 红线 3: 唯一入口守卫 —— 被重算的族必须已在本事务里按锁序锁住 (入口最前面加锁, 见 lockFamilyForCostWrite)。
        // 锁不能放在这里: 走到这里时行和头都已经读过 / 改过, 再加锁既拿不到新值, 也会和「头 → 行」的锁序反向。
        BomRecipeHeadLocks.requireHeld(changed);
        List<BomRecipe> targets = familyForStatus(changed);
        Set<String> creditingByproducts = creditingByproductIds(targets);
        Map<String, List<BomRecipe>> poolTargets = new LinkedHashMap<>();
        Map<String, BigDecimal> poolCosts = new LinkedHashMap<>();

        for (BomRecipe owner : targets) {
            for (BomRecipeItem item :
                    itemRepo.findByRecipeIdOrderBySortOrderAsc(owner.getId())) {
                // 副产行是**产出声明**不是投入 —— 不进成本池。
                // 不跳过会有两种错法: ① 副产 SKU 没有采购价 (Task 1 刻意隔开采购属性) →
                // itemCost 为 null → markFamilyCostIncomplete → 整个 family 标准成本被清空;
                // ② 万一它恰好有价, 反而**抬高**主产品成本 —— 方向是反的, 副产本该抵扣。
                // 抵扣发生在盘点 (按盘点实际重量 × 确认单价), 不在这里。
                if (BomRecipeItem.isByproductCategory(item.getMaterialCategory())) {
                    continue;
                }
                BigDecimal cost = nestedBomCostService.isNestedComponent(item)
                        ? nestedBomCostService.resolveItemCost(owner.getFactoryId(), item)
                        : item.computeItemCost();
                if (cost == null) {
                    markFamilyCostIncomplete(targets);
                    return;
                }
                List<BomRecipe> costTargets = resolveCostTargets(
                        item.getCostScope(),
                        item.getCostScopeKey(),
                        owner,
                        targets,
                        "PACKAGING".equalsIgnoreCase(item.getMaterialCategory()));
                addToCostPool(poolTargets, poolCosts, costTargets, cost);
            }
            BigDecimal outputKg = outputKilograms(owner);
            for (BomSeasoningItem item :
                    seasoningItemRepo.findByRecipeIdOrderBySeqAsc(owner.getId())) {
                CostValue cost = seasoningCost(List.of(item), outputKg);
                if (!cost.complete()) {
                    markFamilyCostIncomplete(targets);
                    return;
                }
                List<BomRecipe> costTargets = resolveCostTargets(
                        item.getCostScope(), item.getCostScopeKey(), owner, targets, false);
                addToCostPool(poolTargets, poolCosts, costTargets, cost.value());
            }
        }

        Map<String, BigDecimal> byproductDirectCosts = new HashMap<>();
        for (Map.Entry<String, BigDecimal> pool : poolCosts.entrySet()) {
            List<BomRecipe> members = poolTargets.get(pool.getKey());
            List<BomRecipe> costingOutputs = members.stream()
                    .filter(member -> !creditingByproducts.contains(member.getId()))
                    .toList();
            if (!costingOutputs.isEmpty()) continue;
            List<BomRecipe> byproducts = members.stream()
                    .filter(member -> creditingByproducts.contains(member.getId()))
                    .toList();
            if (byproducts.isEmpty()) continue;
            Map<String, BigDecimal> weights = new LinkedHashMap<>();
            for (BomRecipe byproduct : byproducts) {
                BigDecimal grossNrv = byproductGrossNrv(byproduct);
                if (grossNrv == null) {
                    markFamilyCostIncomplete(targets);
                    return;
                }
                weights.put(byproduct.getId(), grossNrv);
            }
            BigDecimal totalWeight = weights.values().stream()
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            if (totalWeight.signum() <= 0) {
                markFamilyCostIncomplete(targets);
                return;
            }
            for (BomRecipe byproduct : byproducts) {
                BigDecimal allocated = pool.getValue()
                        .multiply(weights.get(byproduct.getId()))
                        .divide(totalWeight, 8, RoundingMode.HALF_UP);
                byproductDirectCosts.merge(byproduct.getId(), allocated, BigDecimal::add);
            }
        }

        Map<String, BigDecimal> adjustedPoolCosts = new LinkedHashMap<>(poolCosts);
        for (BomRecipe byproduct : targets.stream()
                .filter(member -> creditingByproducts.contains(member.getId()))
                .toList()) {
            BigDecimal grossNrv = byproductGrossNrv(byproduct);
            if (grossNrv == null) {
                markFamilyCostIncomplete(targets);
                return;
            }
            BigDecimal netCredit = grossNrv.subtract(
                    byproductDirectCosts.getOrDefault(byproduct.getId(), BigDecimal.ZERO));
            List<String> eligiblePools = poolTargets.entrySet().stream()
                    .filter(entry -> entry.getValue().stream()
                            .anyMatch(member -> member.getId().equals(byproduct.getId())))
                    .filter(entry -> entry.getValue().stream()
                            .anyMatch(member -> !creditingByproducts.contains(member.getId())))
                    .map(Map.Entry::getKey)
                    .toList();
            if (netCredit.signum() != 0 && eligiblePools.isEmpty()) {
                throw bomError(409,
                        "副产品没有可抵扣的共享成本路径",
                        "BOM_BY_PRODUCT_CREDIT_PATH_MISSING",
                        "请检查副产品是否与主产出共享上游投入或工序",
                        "byproductNrvUnitPrice");
            }
            BigDecimal eligibleTotal = eligiblePools.stream()
                    .map(poolCosts::get)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            if (netCredit.signum() != 0 && eligibleTotal.signum() <= 0) {
                throw bomError(409,
                        "副产品对应的共享成本池为 0，无法应用净值抵扣",
                        "BOM_BY_PRODUCT_CREDIT_POOL_EMPTY",
                        "请检查共享投入的数量、价格和工序辅料",
                        "byproductNrvUnitPrice");
            }
            for (String poolKey : eligiblePools) {
                BigDecimal credit = netCredit.multiply(poolCosts.get(poolKey))
                        .divide(eligibleTotal, 8, RoundingMode.HALF_UP);
                BigDecimal adjusted = adjustedPoolCosts.get(poolKey).subtract(credit);
                if (adjusted.signum() < 0) {
                    throw bomError(409,
                            "副产品净值抵扣超过其关联共享成本，不能形成负成本",
                            "BOM_BY_PRODUCT_CREDIT_EXCEEDS_SHARED_COST",
                            "请核对副产品单位净值、产出数量或共享投入成本",
                            "byproductNrvUnitPrice");
                }
                adjustedPoolCosts.put(poolKey, adjusted);
            }
        }

        Map<String, BigDecimal> materialCosts = targets.stream().collect(
                java.util.stream.Collectors.toMap(
                        BomRecipe::getId,
                        ignored -> BigDecimal.ZERO,
                        BigDecimal::add,
                        LinkedHashMap::new));
        for (Map.Entry<String, BigDecimal> pool : adjustedPoolCosts.entrySet()) {
            List<BomRecipe> costingOutputs = poolTargets.get(pool.getKey()).stream()
                    .filter(member -> !creditingByproducts.contains(member.getId()))
                    .toList();
            if (costingOutputs.isEmpty()) continue;
            // ⛔ 不要让 costingRatio 的 null->100 兜成一个均分:
            //    多个联产品都没比例时它会给出 100/100/... = 平均分摊,
            //    而那是把「我不知道」翻译成一个具体数字(本仓成文教训)。
            //    单一产出独占成本池时 100% 是恒等式, 那一支继续走兜底。
            //
            // 🔴 这里【诚实留空】而不是抛错, 两个理由:
            //  1. 设计期本来就算不出各联产品的占比 —— 实际分摊在报工时按实测质量做
            //     (ProcessSheetServiceImpl#resolveCostAllocationPlan)。BOM 试算给不出数字
            //     不代表用户配错了什么。
            //  2. ⛔ 抛错就得说下一步, 而设计期【没有】填比例的入口 ——
            //     那会变成「在报错里让用户去填一个前端不存在的字段」。
            //     用既有的 markFamilyCostIncomplete: 成本置 null, 不塌成 ¥0。
            boolean unresolvedShare = costingOutputs.size() > 1
                    && costingOutputs.stream().anyMatch(member -> member.getCostAllocationRatio() == null);
            if (unresolvedShare) {
                markFamilyCostIncomplete(targets);
                return;
            }
            BigDecimal ratioTotal = costingOutputs.stream()
                    .map(this::costingRatio)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            if (ratioTotal.signum() <= 0) {
                throw bomError(409,
                        "成本池覆盖的主产出/联产品没有有效分摊比例",
                        "BOM_FAMILY_COST_POOL_RATIO_INVALID",
                        "请在 Workflow 中补齐该路径对应产出的成本分摊比例",
                        "costAllocationRatio");
            }
            for (BomRecipe output : costingOutputs) {
                BigDecimal allocated = pool.getValue()
                        .multiply(costingRatio(output))
                        .divide(ratioTotal, 8, RoundingMode.HALF_UP);
                materialCosts.merge(output.getId(), allocated, BigDecimal::add);
            }
        }
        for (BomRecipe byproduct : targets.stream()
                .filter(member -> creditingByproducts.contains(member.getId()))
                .toList()) {
            materialCosts.put(byproduct.getId(), byproductGrossNrv(byproduct));
        }

        for (BomRecipe target : targets) {
            BigDecimal materialCost = materialCosts.get(target.getId())
                    .setScale(4, RoundingMode.HALF_UP);
            target.setTotalMaterialCost(materialCost);
            BigDecimal allocation = creditingByproducts.contains(target.getId())
                    ? BigDecimal.ZERO
                    : costingRatio(target).divide(new BigDecimal("100"), 8, RoundingMode.HALF_UP);
            // 人工/均摊不在 BOM 归集：null 不参与分摊，也不塌成 0。
            BigDecimal allocatedLabor = target.getTotalLaborCost() == null
                    ? null : target.getTotalLaborCost().multiply(allocation);
            BigDecimal allocatedOverhead = target.getTotalOverheadCost() == null
                    ? null : target.getTotalOverheadCost().multiply(allocation);
            BigDecimal totalCost = materialCost;
            if (allocatedLabor != null) {
                totalCost = totalCost.add(allocatedLabor);
            }
            if (allocatedOverhead != null) {
                totalCost = totalCost.add(allocatedOverhead);
            }
            target.setTotalCost(totalCost.setScale(4, RoundingMode.HALF_UP));
            recipeRepo.save(target);
        }
    }

    private List<BomRecipe> familyForStatus(BomRecipe reference) {
        if (reference.getBomFamilyId() == null) return List.of(reference);
        return recipeRepo.findByFactoryIdAndBomFamilyIdOrderByProductTypeIdAscVersionDesc(
                        reference.getFactoryId(), reference.getBomFamilyId()).stream()
                .filter(recipe -> Objects.equals(
                        reference.getWorkflowRevisionId(), recipe.getWorkflowRevisionId()))
                .filter(recipe -> recipe.getStatus() == reference.getStatus())
                .toList();
    }

    private void addToCostPool(
            Map<String, List<BomRecipe>> poolTargets,
            Map<String, BigDecimal> poolCosts,
            List<BomRecipe> targets,
            BigDecimal cost) {
        String key = BomWorkflowRevisionService.canonicalCostScopeKey(
                targets.stream().map(BomRecipe::getTargetTerminalNodeId).toList());
        poolTargets.putIfAbsent(key, targets);
        poolCosts.merge(key, cost, BigDecimal::add);
    }

    private BusinessException invalidCostTarget() {
        return bomError(409, ErrorMessages.text("bom.costScopeTargetInvalid"),
                "BOM_COST_SCOPE_TARGET_INVALID", ErrorMessages.text("bom.reviewAndApplyWorkflowHint"),
                "workflow");
    }

    private List<BomRecipe> resolveCostTargets(
            String scope,
            String scopeKey,
            BomRecipe owner,
            List<BomRecipe> family,
            boolean packaging) {
        if (hasText(scopeKey)) {
            Set<String> terminalIds = new LinkedHashSet<>(
                    List.of(scopeKey.split(",")));
            List<BomRecipe> matched = family.stream()
                    .filter(member -> terminalIds.contains(member.getTargetTerminalNodeId()))
                    .sorted(Comparator.comparing(BomRecipe::getTargetTerminalNodeId))
                    .toList();
            if (matched.size() != terminalIds.size()) {
                throw invalidCostTarget();
            }
            return matched;
        }
        if (packaging || "OUTPUT_EXCLUSIVE".equals(scope)) return List.of(owner);
        if ("OUTPUT_GROUP".equals(scope)) {
            throw bomError(409,
                    "部分产出共享成本缺少精确目标集合",
                    "BOM_COST_SCOPE_KEY_REQUIRED",
                    "请重新执行工艺升级，让系统按稳定 DAG 路径补齐成本目标",
                    "workflow");
        }
        return family.stream()
                .sorted(Comparator.comparing(BomRecipe::getTargetTerminalNodeId))
                .toList();
    }

    private boolean costRowAppliesTo(
            String scope,
            String scopeKey,
            BomRecipe owner,
            BomRecipe target,
            List<BomRecipe> family,
            boolean packaging) {
        if (owner == null) return false;
        return resolveCostTargets(scope, scopeKey, owner, family, packaging).stream()
                .anyMatch(member -> member.getId().equals(target.getId()));
    }

    /**
     * family 里<b>真正按副产品计价</b>的成员 id —— 只认<b>用户真标的</b>副产品。
     *
     * <p>🔴 与 {@link #validateByProductCreditRules} 用<b>同一条判据</b>。#2080 给那道生效闸
     * 加了 ACTUAL_IO 豁免(自动编号出来的 {@code BY_PRODUCT} 是占位值, 不是用户标的副产品),
     * 却漏了这里 —— {@code targetProducedUnderActualIoSemantics} 此前在本类中只被调用过那一处。
     * 结果是生效闸放行了, 成本这边仍拿占位值当真: 缺 NRV → {@code byproductGrossNrv} 返 null
     * → {@code markFamilyCostIncomplete} 把 <b>family 全体</b>成本置 NULL, 且没有任何提示。
     * 而线上 61 行 {@code byproduct_nrv_unit_price} 全是 NULL(2026-07-31 实测), 也就是说
     * 每个一对多 workflow 的标准成本都会被静默清空。</p>
     *
     * <p>豁免后这些产出按 workflow 快照里<b>已经声明的</b>分摊比例计价(未授权时就是自动编号
     * 给的 {@code 100 / 0}) —— <b>不发明新的成本口径</b>, 用户在 workflow 里真填了比例会走
     * 授权路径覆盖它。</p>
     *
     * <p>⚠️ 一次算好缓存成 Set: {@code targetProducedUnderActualIoSemantics} 要读 workflow
     * revision 并解析快照, 而下面有 7 处判定, 逐处调用会把一次成本重算放大成 7 次快照解析。</p>
     */
    private Set<String> creditingByproductIds(List<BomRecipe> targets) {
        Set<String> ids = new LinkedHashSet<>();
        for (BomRecipe target : targets) {
            // 唯一权威出口 —— 这里不再自己判「是不是副产物」, 见
            // BomWorkflowRevisionService#resolveOutputCostPolicy 的成因说明。
            if (bomWorkflowRevisionService.creditsAsByProduct(target.getFactoryId(), target)) {
                ids.add(target.getId());
            }
        }
        return ids;
    }

    private BigDecimal byproductGrossNrv(BomRecipe recipe) {
        if (recipe.getByproductNrvUnitPrice() == null
                || recipe.getOutputQuantityPerUnit() == null) return null;
        return recipe.getByproductNrvUnitPrice().multiply(recipe.getOutputQuantityPerUnit());
    }

    /**
     * 两侧比例是不是同一个值 —— <b>null 与 null 算相等</b>。
     *
     * <p>REPORTED_MASS 口径下快照侧与 BOM 行两边都是 null(设计期不可判),
     * 原来那句 {@code member.getCostAllocationRatio() == null} 直接报错会把
     * 「两边一致地不可判」读成「不一致」。</p>
     */
    private static boolean sameRatio(BigDecimal left, BigDecimal right) {
        // 🔴 2026-08-19: 判据收敛到 BomWorkflowRevisionService.sameAllocationRatio ——
        //    同一条语义原来这里一份、requireCompleteActiveFamily 那边直接 compareTo(会 NPE),
        //    正是「同一个东西有两份」。⛔ 不要在这里重新实现。
        return BomWorkflowRevisionService.sameAllocationRatio(left, right);
    }

    private BigDecimal costingRatio(BomRecipe recipe) {
        if (recipe.getCostAllocationRatio() != null) return recipe.getCostAllocationRatio();
        return BigDecimal.valueOf(100);
    }

    private BigDecimal valueOrZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private void markFamilyCostIncomplete(List<BomRecipe> family) {
        for (BomRecipe member : family) {
            member.setTotalMaterialCost(null);
            member.setTotalCost(null);
            recipeRepo.save(member);
        }
    }

    private CostValue sumItemCosts(String factoryId, List<BomRecipeItem> items) {
        BigDecimal total = BigDecimal.ZERO;
        for (BomRecipeItem item : items) {
            BigDecimal cost = nestedBomCostService.isNestedComponent(item)
                    ? nestedBomCostService.resolveItemCost(factoryId, item)
                    : item.computeItemCost();
            if (cost == null) return CostValue.incomplete();
            total = total.add(cost);
        }
        return CostValue.complete(total);
    }

    private CostValue seasoningCost(List<BomSeasoningItem> items, BigDecimal outputKg) {
        if (items.isEmpty()) return CostValue.complete(BigDecimal.ZERO);
        if (outputKg == null || outputKg.signum() <= 0) return CostValue.incomplete();
        BigDecimal perKg = BigDecimal.ZERO;
        for (BomSeasoningItem item : items) {
            if (!Boolean.TRUE.equals(item.getCountInSeasoning())) continue;
            BigDecimal price = item.getPriceSource1() != null && item.getPriceSource1().signum() > 0
                    ? item.getPriceSource1()
                    : item.getPriceSource2() != null && item.getPriceSource2().signum() > 0
                            ? item.getPriceSource2() : null;
            if (item.getDosagePerKgG() == null || price == null) return CostValue.incomplete();
            perKg = perKg.add(item.getDosagePerKgG()
                    .divide(new BigDecimal("1000"), 8, RoundingMode.HALF_UP)
                    .multiply(price));
        }
        return CostValue.complete(perKg.multiply(outputKg));
    }

    private BigDecimal outputKilograms(BomRecipe recipe) {
        BigDecimal quantity = recipe.getNetContentQuantity() != null
                ? recipe.getNetContentQuantity() : recipe.getOutputQuantityPerUnit();
        String unit = recipe.getNetContentQuantity() != null
                ? recipe.getNetContentUnit() : recipe.getOutputUnit();
        if (quantity == null || unit == null) return null;
        return switch (unit.trim().toLowerCase()) {
            case "kg", "千克", "公斤" -> quantity;
            case "g", "克" -> quantity.divide(new BigDecimal("1000"), 8, RoundingMode.HALF_UP);
            default -> null;
        };
    }

    private record CostValue(BigDecimal value, boolean complete) {
        private static CostValue complete(BigDecimal value) {
            return new CostValue(value, true);
        }

        private static CostValue incomplete() {
            return new CostValue(null, false);
        }
    }

    private record InputCostProfile(
            BomWorkflowRevisionService.InputSlot slot,
            List<BomRecipe> targets,
            BomRecipe owner,
            String costScope,
            String costScopeKey) { }

    /**
     * T159-B R3: 防呆 — 校验 BOM 单位与原料主数据规范单位的计量维度.
     *
     * <p>传入已加载的 {@link RawMaterialType} (caller 已确认非 null) 和 dtoUnit.
     * 调用 {@link MaterialUomConverter#isWriteUnitCompatible} 判断是否跨维度.
     * 如不兼容则抛 {@link BusinessException} 并附上 4-位一体防呆消息.
     *
     * @param material 原料主数据 (非 null)
     * @param dtoUnit  BOM DTO 中的单位字段 (可 null/blank, 会被 isWriteUnitCompatible 放行)
     */
    private void checkBomUnitCompatible(RawMaterialType material, String dtoUnit) {
        if (dtoUnit == null || dtoUnit.isBlank()) {
            return;   // fail-OPEN: 空单位留后验证
        }
        if (!materialUomConverter.isWriteUnitCompatible(material.getId(), dtoUnit)) {
            String materialName = material.getName() != null ? material.getName() : material.getId();
            String canonicalUnit = material.getUnit() != null ? material.getUnit() : "?";
            throw new BusinessException(409,
                    String.format("「%s」BOM单位(%s)与原料主数据单位(%s)计量维度不符，" +
                                    "请改为同维度单位（如该原料按%s计量）",
                            materialName, dtoUnit, canonicalUnit, canonicalUnit))
                    .withHint(String.format("请将BOM单位改为与「%s」主数据单位(%s)同维度的单位",
                            materialName, canonicalUnit))
                    .withSeverity("BLOCKING");
        }
    }

    private void applyPrimaryCode(BomRecipeItemDTO dto, BomRecipeItem item, RawMaterialType material) {
        String materialPrimary = normalizePrimaryCode(material.getPrimaryCode());
        String requestedPrimary = normalizePrimaryCode(dto.getPrimaryCode());
        String requestedPrimaryRef = normalizePrimaryCode(dto.getPrimaryCodeRef());
        if (requestedPrimary != null && requestedPrimaryRef != null && !requestedPrimary.equals(requestedPrimaryRef)) {
            throw new BusinessException(400, String.format(
                    "BOM物料主编码不一致: 传入primaryCode=%s, primaryCodeRef=%s。请统一主编码后重试。",
                    requestedPrimary, requestedPrimaryRef))
                    .withHint("请只传primaryCode，或确保primaryCodeRef与primaryCode一致")
                    .withHintTarget("primaryCode")
                    .withSeverity("BLOCKING");
        }
        if (requestedPrimary == null) {
            requestedPrimary = requestedPrimaryRef;
        }

        if (materialPrimary != null && requestedPrimary != null && !materialPrimary.equals(requestedPrimary)) {
            String materialName = material.getName() != null ? material.getName() : material.getId();
            throw new BusinessException(400, String.format(
                    "BOM物料主编码不一致: 物料%s(materialTypeId=%s)主编码为%s, 传入primaryCode=%s。请在BOM选料器中按主编码分组重新选择物料。",
                    materialName, material.getId(), materialPrimary, requestedPrimary))
                    .withHint("请重新选择同一主编码分组下的物料，或清空primaryCode让系统从物料主数据回填")
                    .withHintTarget("primaryCode")
                    .withSeverity("BLOCKING");
        }

        String toStore = requestedPrimary != null ? requestedPrimary : materialPrimary;
        if (toStore != null) {
            item.setPrimaryCode(toStore);
            item.setPrimaryCodeRef(toStore);
        }
    }

    private String normalizePrimaryCode(String primaryCode) {
        if (primaryCode == null || primaryCode.isBlank()) {
            return null;
        }
        return primaryCode.trim();
    }

    /** Generate {@code BOM-YYYYMMDD-NNN} where NNN = today's recipe count + 1 (factory-scoped). */
    private String generateRecipeCode(String factoryId) {
        String today = LocalDate.now().format(CODE_DATE_FMT);
        String prefix = "BOM-" + today + "-";
        long countToday = recipeRepo.countByRecipeCodePrefix(factoryId, prefix + "%");
        return String.format("%s%03d", prefix, countToday + 1);
    }
}
