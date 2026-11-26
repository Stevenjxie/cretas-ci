package com.cretas.aims.integration;

import com.cretas.aims.dto.ProductProcessWorkflowDTO;
import com.cretas.aims.dto.ProductProcessWorkflowDTO.Edge;
import com.cretas.aims.dto.ProductProcessWorkflowDTO.Node;
import com.cretas.aims.dto.ProductProcessWorkflowDTO.Position;
import com.cretas.aims.dto.bom.CreateBomRecipeRequest.BomRecipeItemDTO;
import com.cretas.aims.dto.bom.BomSubstituteInput;
import com.cretas.aims.dto.workflow.WorkflowBomSyncPreflightResponse;
import com.cretas.aims.dto.workflow.WorkflowUnitValidationResult;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.bom.BomRecipeItem;
import com.cretas.aims.entity.bom.BomSeasoningItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.bom.BomSeasoningItemRepository;
import com.cretas.aims.service.ProductProcessWorkflowService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.bom.BomRecipeService;
import com.cretas.aims.service.bom.BomItemSubstituteService;
import com.cretas.aims.service.bom.BomSeasoningWorkspaceService;
import com.cretas.aims.service.bom.BomWorkflowRevisionService;
import com.cretas.aims.service.bom.NestedBomCostService;
import com.cretas.aims.service.bom.WorkflowBomSynchronizationService;
import com.cretas.aims.service.bom.impl.BomItemSubstituteServiceImpl;
import com.cretas.aims.service.bom.impl.BomRecipeServiceImpl;
import com.cretas.aims.service.bom.impl.BomSeasoningWorkspaceServiceImpl;
import com.cretas.aims.service.bom.impl.BomVersionServiceImpl;
import com.cretas.aims.service.bom.impl.BomYieldEstimateServiceImpl;
import com.cretas.aims.service.datacenter.OperationLogService;
import com.cretas.aims.service.impl.ProductProcessWorkflowServiceImpl;
import com.cretas.aims.service.material.MaterialReferenceWriteGuard;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.service.processsecret.ProcessSecretRecipeGuard;
import com.cretas.aims.service.unit.CanonicalUnit;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.UnitDimension;
import com.cretas.aims.service.unit.UnitNormalizationResult;
import com.cretas.aims.service.uom.MaterialUomConverter;
import com.cretas.aims.service.validation.ProductConfigurationReadinessService;
import com.cretas.aims.service.validation.ProductProcessWorkflowCatalogValidator;
import com.cretas.aims.service.validation.ProductProcessWorkflowCompletenessChecker;
import com.cretas.aims.service.validation.ProductProcessWorkflowUnitValidator;
import com.cretas.aims.service.validation.ProductProcessWorkflowValidator;
import com.cretas.aims.service.workflow.ProductProcessWorkflowActivationService;
import com.cretas.aims.service.workflow.ProductWorkflowResolutionService;
import com.cretas.aims.service.workflow.WorkflowRevisionSnapshotService;
import com.cretas.aims.service.yield.YieldReportService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = BomTerminalRebindPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class BomTerminalRebindPostgresContractTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({BomRecipeServiceImpl.class, BomSeasoningWorkspaceServiceImpl.class,
            BomItemSubstituteServiceImpl.class, BomYieldEstimateServiceImpl.class, BomVersionServiceImpl.class,
            ProcessSecretRecipeGuard.class, BomWorkflowRevisionService.class, ProductProcessWorkflowServiceImpl.class,
            WorkflowRevisionSnapshotService.class, ProductProcessWorkflowValidator.class,
            MaterialReferenceWriteGuard.class, WorkflowBomSynchronizationService.class})
    static class Runtime { }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @MockBean ProcessSecretAccessService accessService;
    @MockBean NestedBomCostService nestedBomCostService;
    @MockBean MaterialUomConverter materialUomConverter;
    @MockBean UnitContractService unitContractService;
    @MockBean ProductConfigurationReadinessService readinessService;
    @MockBean YieldReportService yieldReportService;
    @MockBean ProductWorkflowResolutionService workflowResolutionService;
    @MockBean ProductProcessWorkflowCompletenessChecker completeness;
    @MockBean OperationLogService operationLog;
    @MockBean ProductionPlanService planService;
    @MockBean ProductProcessWorkflowCatalogValidator catalogValidator;
    @MockBean ProductProcessWorkflowUnitValidator unitValidator;
    @MockBean ProductProcessWorkflowActivationService activation;

    @Autowired ProductProcessWorkflowService workflows;
    @Autowired BomRecipeService recipes;
    @Autowired BomItemSubstituteService substitutes;
    @Autowired BomSeasoningWorkspaceService workspace;
    @Autowired FactoryRepository factories;
    @Autowired ProductTypeRepository products;
    @Autowired RawMaterialTypeRepository materials;
    @Autowired UserRepository users;
    @Autowired BomRecipeRepository recipeRepository;
    @Autowired BomRecipeItemRepository itemRepository;
    @Autowired BomSeasoningItemRepository seasonings;
    @Autowired PlatformTransactionManager transactions;

    private String factory;
    private String product;
    private String material;
    private String packaging;
    private Long operator;

    @BeforeEach
    void fixtures() {
        factory = "BR-" + UUID.randomUUID().toString().substring(0, 8);
        product = "FG-" + factory;
        material = "RAW-" + factory;
        packaging = "PACK-" + factory;

        Factory tenant = new Factory();
        tenant.setId(factory);
        tenant.setName(factory);
        factories.saveAndFlush(tenant);
        User user = new User();
        user.setFactoryId(factory);
        user.setUsername(factory);
        user.setPasswordHash("unused-test-fixture");
        operator = users.saveAndFlush(user).getId();
        saveProduct(product);
        saveMaterial(material, "RAW_MATERIAL", "kg");
        saveMaterial(packaging, "PACKAGING", "个");

        when(unitValidator.validate(anyString(), any()))
                .thenReturn(new WorkflowUnitValidationResult(List.of(), List.of()));
        when(unitContractService.normalize(anyString(), anyString())).thenAnswer(invocation -> {
            String unit = invocation.getArgument(1);
            UnitDimension dimension = "kg".equals(unit) ? UnitDimension.MASS : UnitDimension.PACKAGE;
            return new UnitNormalizationResult(unit, unit,
                    new CanonicalUnit(unit, dimension, unit, BigDecimal.ONE, unit, 6));
        });
        when(unitContractService.areEquivalent(anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1).equals(invocation.getArgument(2)));
        when(materialUomConverter.isWriteUnitCompatible(anyString(), anyString())).thenReturn(true);
    }

    @Test
    void publishesRekeyedOutputAndKeepsHistoricalCostTargets() {
        BomRecipe original = publishFirstBom(true);

        ProductProcessWorkflowDTO edited = saveGraph(
                Map.of("material:finished:-8", product), "process:new", "WP-" + factory);
        assertThat(workflows.getEditorDefinition(factory, product).orElseThrow().getNodes())
                .extracting(Node::getId).contains("material:finished:-8").doesNotContain("m:fg");
        ProductProcessWorkflowDTO published = publish(edited, "rekey");

        BomRecipe current = currentBom();
        assertThat(current.getId()).isNotEqualTo(original.getId());
        assertThat(current.getWorkflowRevisionId()).isEqualTo(published.getRevisionId());
        assertThat(current.getTargetTerminalNodeId()).isEqualTo("material:finished:-8");
        assertThat(packagingRow(current).getCostScopeKey()).isEqualTo("material:finished:-8");
        assertThat(seasoningRow(current).getCostScopeKey()).isEqualTo("material:finished:-8");
        assertThat(seasoningRow(current).getWorkflowProcessNodeId()).isEqualTo("process:new");
        BomRecipe historical = recipeRepository.findById(original.getId()).orElseThrow();
        assertThat(historical.getWorkflowRevisionId()).isEqualTo(original.getWorkflowRevisionId());
        assertThat(historical.getTargetTerminalNodeId()).isEqualTo("m:fg");
        assertThat(packagingRow(historical).getCostScopeKey()).isEqualTo("m:fg");
        assertThat(seasoningRow(historical).getCostScopeKey()).isEqualTo("m:fg");
        assertThat(seasoningRow(historical).getWorkflowProcessNodeId()).isEqualTo("p:1");
    }

    @Test
    void republishDoesNotSilentlyCloneAnActiveBomWithoutRevisionEvidence() {
        BomRecipe original = publishFirstBom();
        original.setWorkflowRevisionId(null);
        original.setWorkflowRevisionHash(null);
        original.setWorkflowNodesSnapshotJson(null);
        original.setWorkflowEdgesSnapshotJson(null);
        recipeRepository.saveAndFlush(original);

        ProductProcessWorkflowDTO draft = saveGraph(Map.of("m:fg", product), "p:1", "WP-" + factory);
        BusinessException rejected = assertThrows(BusinessException.class, () -> publish(draft, "legacy-unpinned"));
        assertThat(rejected.getCode()).isEqualTo(409);
        assertThat(rejected.getErrorCode()).isEqualTo("BOM_WORKFLOW_LEGACY_MIGRATION_REQUIRED");
        assertOriginalRemainsCurrent(original);
    }

    @Test
    void republishesSeasoningWithAnExistingProcessBindingButNoCostScopeKey() {
        BomRecipe original = publishFirstBom(true);
        BomSeasoningItem legacy = seasoningRow(original);
        legacy.setCostScopeKey(null);
        seasonings.saveAndFlush(legacy);
        assertThat(seasoningRow(original).getCostScopeKey()).isNull();

        ProductProcessWorkflowDTO edited = saveGraph(Map.of("new:fg", product), "process:new", "WP-" + factory);
        publish(edited, "rekey-legacy-seasoning");

        assertThat(seasoningRow(currentBom()).getWorkflowProcessNodeId()).isEqualTo("process:new");
        assertThat(seasoningRow(original).getWorkflowProcessNodeId()).isEqualTo("p:1");
        assertThat(seasoningRow(original).getCostScopeKey()).isNull();
    }

    @Test
    void refusesToAttachSeasoningToAnUnrelatedProcessWithTheSameOutput() {
        BomRecipe original = publishFirstBom(true);
        ProductProcessWorkflowDTO draft = saveGraph(Map.of("new:fg", product), "process:new", "OTHER-" + factory);

        assertInvalidSeasoningCanBeEdited(draft);
        BusinessException error = assertThrows(BusinessException.class, () -> publish(draft, "replaced-process"));
        assertThat(error.getCode()).isEqualTo(409);
        assertThat(error.getActionHint()).contains("工序", "调料");
        assertOriginalRemainsCurrent(original);
        assertThat(seasoningRow(original).getWorkflowProcessNodeId()).isEqualTo("p:1");
    }

    @Test
    void replacedCatalogUnderTheSameNodeRemainsAnEditableAnomaly() {
        publishFirstBom(true);
        ProductProcessWorkflowDTO draft = saveGraph(Map.of("m:fg", product), "p:1", "OTHER-" + factory);
        assertInvalidSeasoningCanBeEdited(draft);
    }

    @Test
    void preflightFindsInvalidSeasoningInThePreviousDraftBeforeFirstPublication() {
        var first = saveGraph(Map.of("m:fg", product));
        var existingRecipe = recipes.ensureDraft(factory, product, first.getRevisionId());
        priceInputs(existingRecipe);
        addSeasoning(existingRecipe);

        var target = saveGraph(Map.of("m:fg", product), "replacement", "OTHER-" + factory);
        assertThat(workflows.bomSyncPreflight(factory, product).isCanCompleteAutomatically()).isFalse();
        assertInvalidSeasoningCanBeEdited(target);
        var draft = recipes.ensureDraftForSeasoningRepair(
                factory, product, target.getRevisionId(), target.getRevisionHash());
        var orphan = seasoningRow(draft);
        BusinessException error = assertThrows(BusinessException.class, () -> publish(target, "unresolved-first-publish"));
        assertThat(error.getErrorCode()).isEqualTo("WORKFLOW_BOM_SYNC_USER_INPUT_REQUIRED");
        workspace.deleteBinding(factory, draft.getId(), orphan.getId(), draft.getSeasoningRevision(),
                target.getRevisionId(), target.getRevisionHash());
        assertThat(workflows.bomSyncPreflight(factory, product).isCanCompleteAutomatically()).isTrue();
        publish(target, "first-publish-after-repair");
        assertThat(seasonings.findByRecipeIdOrderBySeqAsc(currentBom().getId())).isEmpty();
    }

    @Test
    void invalidSeasoningRepairCannotDeleteARestoredBindingInAnotherWorkflowRevision() {
        var original = saveGraph(Map.of("m:fg", product));
        var initial = recipes.ensureDraft(factory, product, original.getRevisionId());
        priceInputs(initial);
        addSeasoning(initial);
        String alternate = "SUB-" + factory;
        saveMaterial(alternate, "AUXILIARY", "kg");
        addSubstitute(initial, seasoningRow(initial), alternate);
        var edited = saveGraph(Map.of("m:fg", product), "replacement", "OTHER-" + factory);
        var orphanDraft = recipes.ensureDraft(factory, product, edited.getRevisionId());
        var orphan = seasoningRow(orphanDraft);
        var restored = saveGraph(Map.of("m:fg", product));
        var repairedDraft = recipes.ensureDraft(factory, product, restored.getRevisionId());
        assertThat(repairedDraft.getId()).isEqualTo(orphanDraft.getId());
        assertThat(repairedDraft.getSeasoningRevision()).isEqualTo(orphanDraft.getSeasoningRevision());
        assertThat(seasoningRow(repairedDraft).getId()).isEqualTo(orphan.getId());

        var staleEnsure = assertThrows(BusinessException.class, () -> recipes.ensureDraftForSeasoningRepair(
                factory, product, edited.getRevisionId(), edited.getRevisionHash()));
        assertThat(staleEnsure.getErrorCode()).isEqualTo("BOM_SEASONING_REPAIR_STALE");
        assertThat(recipeRepository.findById(repairedDraft.getId()).orElseThrow().getWorkflowRevisionId())
                .isEqualTo(restored.getRevisionId());
        for (var staleView : List.of(edited, restored)) {
            var error = assertThrows(BusinessException.class, () -> workspace.deleteBinding(
                    factory, orphanDraft.getId(), orphan.getId(), orphanDraft.getSeasoningRevision(),
                    staleView.getRevisionId(), staleView.getRevisionHash()));
            assertThat(error.getErrorCode()).isEqualTo("BOM_SEASONING_REPAIR_STALE");
            assertThat(error.getActionHint()).contains("发布检查");
        }
        assertThat(seasoningRow(repairedDraft).getId()).isEqualTo(orphan.getId());
        assertThat(substitutes.listForSeasoningItem(factory, repairedDraft.getId(), orphan.getId())).hasSize(1);
    }

    @Test
    void staleSeasoningRepairCannotPrepareDraftWhenUnpinnedRevisionIdHasANewHash() {
        var original = saveGraph(Map.of("m:fg", product));
        var edited = saveGraph(Map.of("m:fg", product), "replacement", "OTHER-" + factory);
        assertThat(edited.getRevisionId()).isEqualTo(original.getRevisionId());
        assertThat(edited.getRevisionHash()).isNotEqualTo(original.getRevisionHash());
        var error = assertThrows(BusinessException.class, () -> recipes.ensureDraftForSeasoningRepair(
                factory, product, original.getRevisionId(), original.getRevisionHash()));
        assertThat(error.getErrorCode()).isEqualTo("BOM_SEASONING_REPAIR_STALE");
        assertThat(recipeRepository.findByFactoryIdAndProductTypeIdOrderByVersionDesc(factory, product)).isEmpty();
    }

    @Test
    void seasoningRepairFailsPromptlyWhenTheEarlierCoProductLockIsBusy() throws Exception {
        String coProduct = "A-" + factory;
        saveProduct(coProduct);
        assertThat(coProduct).isLessThan(product);
        var target = saveGraph(Map.of("m:fg", product, "m:fg2", coProduct));
        var earlierSkuLocked = new CountDownLatch(1);
        var releaseEarlierSku = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var sortedWriter = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                products.findByIdAndFactoryIdForUpdate(coProduct, factory).orElseThrow();
                earlierSkuLocked.countDown();
                try {
                    if (!releaseEarlierSku.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release the co-product row");
                    }
                    products.findByIdAndFactoryIdForUpdate(product, factory).orElseThrow();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }));
            try {
                assertThat(earlierSkuLocked.await(5, TimeUnit.SECONDS)).isTrue();
                var repair = workers.submit(() -> assertThrows(BusinessException.class,
                        () -> recipes.ensureDraftForSeasoningRepair(
                                factory, coProduct, target.getRevisionId(), target.getRevisionHash())));
                assertThat(repair.get(5, TimeUnit.SECONDS).getErrorCode()).isEqualTo("BOM_SEASONING_REPAIR_STALE");
                assertThat(recipeRepository.findByFactoryIdAndProductTypeIdOrderByVersionDesc(factory, coProduct)).isEmpty();
            } finally {
                releaseEarlierSku.countDown();
            }
            sortedWriter.get(5, TimeUnit.SECONDS);
        }
        assertThat(recipes.ensureDraftForSeasoningRepair(
                factory, coProduct, target.getRevisionId(), target.getRevisionHash()).getWorkflowRevisionId())
                .isEqualTo(target.getRevisionId());
    }

    @Test
    void invalidSeasoningRepairRequiresTheRecipeThatOwnsTheSharedBinding() {
        publishFirstBom(true);
        String coProduct = product + "-CO";
        saveProduct(coProduct);
        var terminals = Map.of("m:fg", product, "m:fg2", coProduct);
        var expanded = saveGraph(terminals);
        recipes.ensureDraft(factory, product, expanded.getRevisionId());
        publish(expanded, "shared-binding-owner");

        var target = saveGraph(terminals, "replacement", "OTHER-" + factory);
        var owner = recipes.ensureDraft(factory, product, target.getRevisionId());
        var sibling = recipes.ensureDraft(factory, coProduct, target.getRevisionId());
        var shared = seasoningRow(owner);
        assertThat(workspace.getWorkspace(factory, sibling.getId()).getAnomalies())
                .anySatisfy(row -> assertThat(row.getBindingId()).isEqualTo(shared.getId()));
        var error = assertThrows(BusinessException.class, () -> workspace.deleteBinding(factory, sibling.getId(),
                shared.getId(), owner.getSeasoningRevision(), target.getRevisionId(), target.getRevisionHash()));
        assertThat(error.getErrorCode()).isEqualTo("BOM_SEASONING_REPAIR_STALE");
        assertThat(seasoningRow(owner).getId()).isEqualTo(shared.getId());
    }

    @Test
    void doesNotGuessBetweenTwoRekeyedOccurrencesOfTheSameCatalogProcess() {
        String catalogId = "WP-" + factory;
        var first = saveSerialGraph("p:0", "p:1", catalogId);
        BomRecipe editable = recipes.ensureDraft(factory, product, first.getRevisionId());
        priceInputs(editable);
        addSeasoning(editable);
        publish(first, "repeated-process");
        BomRecipe original = currentBom();

        var target = saveSerialGraph("new:first", "new:last", catalogId);
        assertInvalidSeasoningCanBeEdited(target);
        var error = assertThrows(BusinessException.class, () -> publish(target, "ambiguous-process"));
        assertThat(error.getCode()).isEqualTo(409);
        assertThat(currentBom().getId()).isEqualTo(original.getId());
        assertThat(seasoningRow(original).getWorkflowProcessNodeId()).isEqualTo("p:1");
    }

    @Test
    void publishesAfterRestoringOriginalProcessAndRemovingInvalidSeasoningInDraft() {
        BomRecipe original = publishFirstBom(true);
        var invalidTarget = saveGraph(Map.of("m:fg", product), "replacement", "OTHER-" + factory);
        assertInvalidSeasoningCanBeEdited(invalidTarget);

        var restored = saveGraph(Map.of("m:fg", product));
        BomRecipe repair = recipes.ensureDraft(factory, product, restored.getRevisionId());
        workspace.deleteBinding(factory, repair.getId(), seasoningRow(repair).getId(), repair.getSeasoningRevision());

        var target = saveGraph(Map.of("m:fg", product), "replacement", "OTHER-" + factory);
        var corrected = recipes.ensureDraft(factory, product, target.getRevisionId());
        assertThat(workflows.bomSyncPreflight(factory, product).getAdoptableDraftRecipeId()).isEqualTo(corrected.getId());
        publish(target, "corrected-process");
        assertThat(seasonings.findByRecipeIdOrderBySeqAsc(currentBom().getId())).isEmpty();
        assertThat(seasoningRow(original).getWorkflowProcessNodeId()).isEqualTo("p:1");
    }

    @Test
    void rejectsForeignRevisionEvenWhenProcessAndTerminalIdsAreIdentical() {
        BomRecipe original = publishFirstBom(true);
        Factory foreign = new Factory();
        foreign.setId(factory + "-OTHER");
        foreign.setName(foreign.getId());
        factories.saveAndFlush(foreign);
        String foreignSku = product + "-OTHER";
        String foreignMaterial = material + "-OTHER";
        saveProduct(foreign.getId(), foreignSku);
        saveMaterial(foreign.getId(), foreignMaterial, "RAW_MATERIAL", "kg");
        var foreignGraph = graph(foreign.getId(), foreignSku, Map.of("m:fg", foreignSku),
                "p:1", "FOREIGN-CATALOG", foreignMaterial, "kg");
        var foreignDraft = workflows.saveDraft(foreign.getId(), foreignSku, foreignGraph);

        BusinessException error = assertThrows(BusinessException.class,
                () -> recipes.ensureDraft(factory, product, foreignDraft.getRevisionId()));
        assertThat(error.getErrorCode()).isEqualTo("BOM_WORKFLOW_REVISION_NOT_FOUND");
        assertOriginalRemainsCurrent(original);
        assertThat(seasoningRow(original).getWorkProcessId()).isEqualTo("WP-" + factory);
        assertThat(workflows.getEditorDefinition(foreign.getId(), foreignSku).orElseThrow().getRevisionHash())
                .isEqualTo(foreignDraft.getRevisionHash());
    }

    private void assertInvalidSeasoningCanBeEdited(ProductProcessWorkflowDTO target) {
        BomRecipe editable = recipes.ensureDraft(factory, product, target.getRevisionId());
        assertThat(editable.getWorkflowRevisionId()).isEqualTo(target.getRevisionId());
        assertThat(workspace.getWorkspace(factory, editable.getId()).getAnomalies())
                .anySatisfy(anomaly -> assertThat(anomaly.getCode()).isEqualTo("INVALID_PROCESS"));
        WorkflowBomSyncPreflightResponse preflight = workflows.bomSyncPreflight(factory, product);
        assertThat(preflight.isCanCompleteAutomatically()).isFalse();
        assertThat(preflight.getMissingItems()).anySatisfy(issue -> {
            assertThat(issue.getCode()).isEqualTo("BOM_SEASONING_PROCESS_INVALID");
            assertThat(issue.getMaterialName()).isEqualTo("调味料");
            assertThat(issue.getProcessNodeId()).isEqualTo("p:1");
            assertThat(issue.getMessage()).contains("调味料").containsAnyOf("包装", "p:1")
                    .doesNotContain("{seasoning}", "{process}");
            assertThat(issue.getAction()).contains("工序", "调料");
        });
    }

    @Test
    void missingCoProductRecipeMatchesPublishInEveryLanguageAndCanBePreparedFromTheDraft() {
        BomRecipe original = publishFirstBom(false);
        String coProduct = java.util.UUID.randomUUID().toString();
        saveProduct(coProduct);
        ProductType sku = products.findByIdAndFactoryId(coProduct, factory).orElseThrow();
        sku.setName("QA Co-product");
        sku.setCode("QA-CO");
        products.saveAndFlush(sku);
        var target = saveGraph(Map.of("m:fg", product, "m:fg2", coProduct));

        for (String language : List.of("zh-CN", "en-US", "it-IT")) {
            try (var ignored = com.cretas.aims.i18n.RequestLocaleContext.bind(language)) {
                var preflight = workflows.bomSyncPreflight(factory, product);
                assertThat(preflight.getClassification())
                        .isEqualTo(com.cretas.aims.dto.workflow.WorkflowBomSyncPreflightResponse.Classification.USER_INPUT_REQUIRED);
                assertThat(preflight.getConflicts()).isNotEmpty();
                var issue = preflight.getConflicts().getFirst();
                BusinessException rejection = assertThrows(BusinessException.class,
                        () -> publish(target, "missing-co-product"));
                assertThat(rejection.getCode()).isEqualTo(409);
                assertThat(rejection.getErrorCode()).isEqualTo("WORKFLOW_BOM_SYNC_USER_INPUT_REQUIRED");
                assertThat(rejection.getMessage()).isEqualTo(issue.getMessage())
                        .contains(sku.getName()).doesNotContain(coProduct);
                assertThat(rejection.getActionHint()).isNotBlank().isEqualTo(issue.getAction());
                if (!"zh-CN".equals(language)) {
                    assertThat(rejection.getMessage() + rejection.getActionHint()).doesNotMatch("(?s).*\\p{IsHan}.*");
                }
            }
        }
        assertOriginalRemainsCurrent(original);
        // Same exact-revision draft preparation used by the canvas packaging editor.
        recipes.ensureDraft(factory, coProduct, target.getRevisionId());
        assertThat(workflows.bomSyncPreflight(factory, product).isCanCompleteAutomatically()).isTrue();
        publish(target, "prepared-co-product");
    }

    @Test
    void extendsSharedSeasoningWhenAddingCoProduct() {
        BomRecipe original = publishFirstBom(true);
        String coProduct = product + "-CO";
        saveProduct(coProduct);
        var target = saveGraph(Map.of("m:fg", product, "m:fg2", coProduct));
        BomRecipe editable = recipes.ensureDraft(factory, product, target.getRevisionId());
        assertThat(seasoningRow(editable).getCostScopeKey()).isEqualTo("m:fg,m:fg2");
        publish(target, "add-co-product");
        assertThat(seasoningRow(currentBom()).getCostScopeKey()).isEqualTo("m:fg,m:fg2");
        assertThat(seasoningRow(original).getCostScopeKey()).isEqualTo("m:fg");
    }

    @Test
    void movesSeasoningAndItsSubstitutesToTheNewProcessingBranch() {
        var first = saveGraph(Map.of("m:fg", product));
        BomRecipe initial = recipes.ensureDraft(factory, product, first.getRevisionId());
        priceInputs(initial);
        addSeasoning(initial);
        String alternativeSku = "SUB-" + factory;
        saveMaterial(alternativeSku, "AUXILIARY", "kg");
        BomSubstituteInput substitute = new BomSubstituteInput();
        substitute.setMaterialTypeId(alternativeSku);
        substitutes.replaceForSeasoningItem(factory, initial.getId(), seasoningRow(initial).getId(), List.of(substitute));
        publish(first, "seasoning-substitutes");
        BomRecipe original = currentBom();
        var sourceSeasoning = seasoningRow(original);
        String coProduct = product + "-CO";
        saveProduct(coProduct);

        var graph = serialGraph(Map.of("m:fg2", coProduct), "p:1", "p:new", "WP-" + factory);
        Node head = graph.getNodes().stream().filter(n -> n.getId().equals("p:1")).findFirst().orElseThrow();
        head.getData().put("workProcessId", "PREP-" + factory);
        var mainPort = Map.of("id", "main", "direction", "OUTPUT", "materialNodeId", "m:fg",
                "materialKind", "FINISHED_GOOD", "unit", "kg", "ordinal", 1, "skuId", product,
                "outputRole", "MAIN", "costAllocationRatio", 50);
        var coPort = Map.of("id", "out:0", "direction", "OUTPUT", "materialNodeId", "m:fg2",
                "materialKind", "FINISHED_GOOD", "unit", "kg", "ordinal", 0, "skuId", coProduct,
                "outputRole", "CO_PRODUCT", "costAllocationRatio", 50);
        List<?> headPorts = (List<?>) head.getData().get("ports");
        head.getData().put("ports", List.of(headPorts.getFirst(), headPorts.getLast(), mainPort));
        Node branch = graph.getNodes().stream().filter(n -> n.getId().equals("p:new")).findFirst().orElseThrow();
        List<?> branchPorts = (List<?>) branch.getData().get("ports");
        branch.getData().put("ports", List.of(branchPorts.getFirst(), coPort));
        graph.getNodes().add(node("m:fg", "FINISHED_GOOD", Map.of("skuId", product, "baseUnit", "kg", "bound", true)));
        graph.getEdges().add(new Edge("edge-main", "p:1", "main", "m:fg", "input"));
        var target = workflows.saveDraft(factory, product, graph);
        var draft = recipes.ensureDraft(factory, product, target.getRevisionId());
        publish(target, "move-seasoning-owner");

        BomRecipe coRecipe = recipeRepository.findByFactoryIdAndProductTypeIdAndIsCurrentTrue(factory, coProduct)
                .orElseThrow();
        var moved = seasoningRow(coRecipe);
        assertThat(seasonings.findByRecipeIdOrderBySeqAsc(draft.getId())).isEmpty();
        assertThat(moved.getWorkflowProcessNodeId()).isEqualTo("p:new");
        assertThat(moved.getCostScope()).isEqualTo("OUTPUT_EXCLUSIVE");
        assertThat(moved.getCostScopeKey()).isEqualTo("m:fg2");
        assertThat(substitutes.listForSeasoningItem(factory, coRecipe.getId(), moved.getId()))
                .singleElement().satisfies(row -> {
                    assertThat(row.getSubstituteMaterialTypeId()).isEqualTo(alternativeSku);
                    assertThat(row.getWorkflowProcessNodeId()).isEqualTo("p:new");
                });
        assertThat(substitutes.listForSeasoningItem(factory, original.getId(), sourceSeasoning.getId())).hasSize(1);
        assertThat(seasoningRow(original).getCostScopeKey()).isEqualTo("m:fg");
        var again = workflows.getEditorDefinition(factory, product).orElseThrow();
        again.getNodes().stream().filter(n -> n.getId().equals("p:new")).findFirst().orElseThrow()
                .getData().put("notes", "third publication");
        var third = workflows.saveDraft(factory, product, again);
        publish(third, "after-relocating-seasoning");
        var finalCo = recipeRepository.findByFactoryIdAndProductTypeIdAndIsCurrentTrue(factory, coProduct)
                .orElseThrow();
        assertThat(substitutes.listForSeasoningItem(factory, finalCo.getId(), seasoningRow(finalCo).getId())).hasSize(1);
    }

    @Test
    void substituteCycleCreatedByOwnerChangeCanBeRepairedInDraftBeforePublishing() {
        String coProduct = product + "-CO";
        saveProduct(coProduct);
        String x = "SEAS-X-" + factory;
        String y = "SEAS-Y-" + factory;
        saveMaterial(x, "AUXILIARY", "kg");
        saveMaterial(y, "AUXILIARY", "kg");
        String catalogA = "WP-A-" + factory;
        String catalogB = "WP-B-" + factory;
        var graph = serialGraph(Map.of("m:fg2", coProduct), "p:a", "p:b", catalogB);
        Node head = graph.getNodes().stream().filter(n -> n.getId().equals("p:a")).findFirst().orElseThrow();
        head.getData().put("workProcessId", catalogA);
        var mainPort = Map.of("id", "main", "direction", "OUTPUT", "materialNodeId", "m:fg",
                "materialKind", "FINISHED_GOOD", "unit", "kg", "ordinal", 1, "skuId", product,
                "outputRole", "MAIN", "costAllocationRatio", 50);
        var coPort = Map.of("id", "out:0", "direction", "OUTPUT", "materialNodeId", "m:fg2",
                "materialKind", "FINISHED_GOOD", "unit", "kg", "ordinal", 0, "skuId", coProduct,
                "outputRole", "CO_PRODUCT", "costAllocationRatio", 50);
        List<?> headPorts = (List<?>) head.getData().get("ports");
        head.getData().put("ports", List.of(headPorts.getFirst(), headPorts.getLast(), mainPort));
        Node tail = graph.getNodes().stream().filter(n -> n.getId().equals("p:b")).findFirst().orElseThrow();
        List<?> tailPorts = (List<?>) tail.getData().get("ports");
        tail.getData().put("ports", List.of(tailPorts.getFirst(), coPort));
        graph.getNodes().add(node("m:fg", "FINISHED_GOOD", Map.of("skuId", product, "baseUnit", "kg", "bound", true)));
        graph.getEdges().add(new Edge("edge-main", "p:a", "main", "m:fg", "input"));
        var first = workflows.saveDraft(factory, product, graph);
        var main = recipes.ensureDraft(factory, product, first.getRevisionId());
        var co = recipes.ensureDraft(factory, coProduct, first.getRevisionId());
        priceInputs(main);
        var xBinding = saveSeasoning(main, x, "p:a", catalogA, "SHARED", "m:fg,m:fg2");
        var yBinding = saveSeasoning(co, y, "p:b", catalogB, "OUTPUT_EXCLUSIVE", "m:fg2");
        addSubstitute(main, xBinding, y);
        addSubstitute(co, yBinding, x);
        publish(first, "before-substitute-owner-change");

        var edited = workflows.getEditorDefinition(factory, product).orElseThrow();
        Node editedA = edited.getNodes().stream().filter(n -> n.getId().equals("p:a")).findFirst().orElseThrow();
        var preOutput = port("to-a", "OUTPUT", "m:before-a", "SEMI_FINISHED", product);
        edited.getNodes().add(node("m:before-a", "SEMI_FINISHED",
                Map.of("skuId", product, "baseUnit", "kg", "bound", true)));
        var preData = new LinkedHashMap<>(editedA.getData());
        preData.put("workProcessId", "PREP-" + factory);
        preData.put("ports", List.of(headPorts.getFirst(), preOutput, mainPort));
        edited.getNodes().add(node("p:prep", "PROCESS", preData));
        editedA.getData().put("ports", List.of(
                port("in", "INPUT", "m:before-a", "SEMI_FINISHED", product), headPorts.getLast()));
        edited.getEdges().removeIf(edge -> List.of("edge-in", "edge-main").contains(edge.getId()));
        edited.getEdges().add(new Edge("edge-in", "m:raw", "output", "p:prep", "in"));
        edited.getEdges().add(new Edge("edge-main", "p:prep", "main", "m:fg", "input"));
        edited.getEdges().add(new Edge("edge-prep", "p:prep", "to-a", "m:before-a", "input"));
        edited.getEdges().add(new Edge("edge-to-a", "m:before-a", "output", "p:a", "in"));
        var target = workflows.saveDraft(factory, product, edited);
        assertThat(workflows.bomSyncPreflight(factory, product).getMissingItems())
                .filteredOn(issue -> "BOM_SUBSTITUTE_CYCLE".equals(issue.getCode()))
                .singleElement().satisfies(issue -> {
                    assertThat(issue.getRepairProductTypeId()).isEqualTo(coProduct);
                    assertThat(issue.getProcessNodeId()).isEqualTo("p:a");
                    assertThat(issue.getMaterialTypeId()).isEqualTo(x);
                    assertThat(issue.getRepairActionLabel()).isNull();
                });
        var error = assertThrows(BusinessException.class, () -> publish(target, "with-substitute-cycle"));
        assertThat(error.getCode()).isEqualTo(409);
        var coDraft = recipes.ensureDraftForSeasoningRepair(
                factory, coProduct, target.getRevisionId(), target.getRevisionHash());
        var moved = seasonings.findByRecipeIdOrderBySeqAsc(coDraft.getId()).stream()
                .filter(row -> x.equals(row.getMaterialTypeId())).findFirst().orElseThrow();
        substitutes.replaceForSeasoningItem(factory, coDraft.getId(), moved.getId(), List.of());
        assertThat(workflows.bomSyncPreflight(factory, product).isCanCompleteAutomatically()).isTrue();
        publish(target, "after-substitute-cycle-repair");
    }

    @Test
    void extendsUnslottedSharedAuxiliaryWhenAddingCoProduct() {
        BomRecipe original = publishFirstBom();
        String auxiliary = addUnslottedSharedAuxiliary(original);
        String coProduct = product + "-CO";
        saveProduct(coProduct);
        var target = saveGraph(Map.of("m:fg", product, "m:fg2", coProduct));
        BomRecipe editable = recipes.ensureDraft(factory, product, target.getRevisionId());
        assertThat(rowForMaterial(editable, auxiliary).getCostScopeKey()).isEqualTo("m:fg,m:fg2");
        publish(target, "add-co-product-auxiliary");
        assertThat(rowForMaterial(currentBom(), auxiliary).getCostScopeKey()).isEqualTo("m:fg,m:fg2");
        assertThat(rowForMaterial(original, auxiliary).getCostScopeKey()).isEqualTo("m:fg");

        var olderSharedRule = rowForMaterial(currentBom(), auxiliary);
        olderSharedRule.setCostScopeKey("m:fg2,m:fg");
        itemRepository.saveAndFlush(olderSharedRule);
        String thirdProduct = product + "-THIRD";
        saveProduct(thirdProduct);
        var third = saveGraph(Map.of("m:fg", product, "m:fg2", coProduct, "m:fg3", thirdProduct));
        var thirdDraft = recipes.ensureDraft(factory, product, third.getRevisionId());
        assertThat(rowForMaterial(thirdDraft, auxiliary).getCostScopeKey()).isEqualTo("m:fg,m:fg2,m:fg3");
        publish(third, "add-third-output-auxiliary");
        assertThat(rowForMaterial(currentBom(), auxiliary).getCostScopeKey()).isEqualTo("m:fg,m:fg2,m:fg3");
    }

    @Test
    void expandsHistoricalSharedSubsetWhenRepublishingCoProducts() {
        String coProduct = product + "-CO";
        String auxiliary = publishCoProductsWithHistoricalSharedKey(coProduct, "m:fg");
        BomRecipe original = currentBom();
        var target = saveGraph(Map.of("new:fg", product, "new:fg2", coProduct));

        var preflight = workflows.bomSyncPreflight(factory, product);
        assertThat(preflight.getTargetWorkflowRevisionId()).isEqualTo(target.getRevisionId());
        assertThat(preflight.isCanCompleteAutomatically()).isTrue();
        BomRecipe draft = recipes.ensureDraft(factory, product, target.getRevisionId());
        assertThat(rowForMaterial(draft, auxiliary).getCostScopeKey()).isEqualTo("new:fg,new:fg2");

        publish(target, "republish-historical-shared-subset");
        BomRecipe active = currentBom();
        assertThat(active.getId()).isNotEqualTo(original.getId());
        assertThat(active.getWorkflowRevisionId()).isEqualTo(target.getRevisionId());
        BomRecipeItem publishedRow = rowForMaterial(active, auxiliary);
        assertThat(publishedRow.getCostScope()).isEqualTo("SHARED");
        assertThat(publishedRow.getCostScopeKey()).isEqualTo("new:fg,new:fg2");
        assertThat(rowForMaterial(original, auxiliary).getCostScopeKey()).isEqualTo("m:fg");
    }

    @Test
    void expandsHistoricalSharedSubsetWhenActivatingAdoptedDraft() {
        BomRecipe original = publishFirstBom();
        String auxiliary = addUnslottedSharedAuxiliary(original);
        String coProduct = product + "-CO";
        saveProduct(coProduct);
        var target = saveGraph(Map.of("m:fg", product, "m:fg2", coProduct));
        BomRecipe draft = recipes.ensureDraft(factory, product, target.getRevisionId());
        BomRecipeItem draftRow = rowForMaterial(draft, auxiliary);
        draftRow.setCostScopeKey("m:fg");
        itemRepository.saveAndFlush(draftRow);

        var preflight = workflows.bomSyncPreflight(factory, product);
        assertThat(preflight.getAdoptableDraftRecipeId()).isEqualTo(draft.getId());
        assertThat(rowForMaterial(draft, auxiliary).getCostScopeKey()).isEqualTo("m:fg");
        publish(target, "activate-historical-shared-subset");

        BomRecipe active = currentBom();
        assertThat(active.getId()).isEqualTo(draft.getId());
        assertThat(active.getStatus()).isEqualTo(BomRecipe.Status.ACTIVE);
        assertThat(rowForMaterial(active, auxiliary).getCostScopeKey()).isEqualTo("m:fg,m:fg2");
        assertThat(rowForMaterial(original, auxiliary).getCostScopeKey()).isEqualTo("m:fg");
    }

    @Test
    void rejectsHistoricalSharedKeyContainingAnUnknownTerminal() {
        String coProduct = product + "-CO";
        String staleKey = "m:fg,m:missing";
        String auxiliary = publishCoProductsWithHistoricalSharedKey(coProduct, staleKey);
        BomRecipe original = currentBom();
        var target = saveGraph(Map.of("new:fg", product, "new:fg2", coProduct));

        var preflight = workflows.bomSyncPreflight(factory, product);
        assertThat(preflight.isCanCompleteAutomatically()).isFalse();
        assertThat(preflight.getConflicts()).first().satisfies(issue -> {
            assertThat(issue.getCode()).isEqualTo("BOM_COST_SCOPE_TARGET_INVALID");
            assertThat(issue.getAction()).isNotBlank();
        });
        var draftError = assertThrows(BusinessException.class,
                () -> recipes.ensureDraft(factory, product, target.getRevisionId()));
        assertThat(draftError.getCode()).isEqualTo(409);
        assertThat(draftError.getErrorCode()).isEqualTo("BOM_COST_SCOPE_TARGET_INVALID");
        assertThat(draftError.getActionHint()).isNotBlank();

        var publishError = assertThrows(BusinessException.class,
                () -> publish(target, "reject-unknown-terminal"));
        assertThat(publishError.getCode()).isEqualTo(409);
        assertThat(publishError.getErrorCode()).isEqualTo("WORKFLOW_BOM_SYNC_CONFLICT");
        assertThat(publishError.getMessage()).isEqualTo(preflight.getConflicts().getFirst().getMessage());
        assertThat(publishError.getActionHint()).isEqualTo(preflight.getConflicts().getFirst().getAction());
        assertThat(currentBom().getId()).isEqualTo(original.getId());
        assertThat(rowForMaterial(original, auxiliary).getCostScopeKey()).isEqualTo(staleKey);
    }

    @Test
    void rejectsDuplicateCoProductTerminalsInPreflightAndDraft() {
        publishFirstBom();
        String coProduct = product + "-CO";
        saveProduct(coProduct);
        var target = saveGraph(Map.of("m:fg", product, "m:fg2", coProduct, "m:fg3", coProduct));

        var preflightError = assertThrows(BusinessException.class, () -> workflows.bomSyncPreflight(factory, product));
        var draftError = assertThrows(BusinessException.class,
                () -> recipes.ensureDraft(factory, product, target.getRevisionId()));
        for (var error : List.of(preflightError, draftError)) {
            assertThat(error.getCode()).isEqualTo(409);
            assertThat(error.getErrorCode()).isEqualTo("BOM_WORKFLOW_TARGET_OUTPUT_DUPLICATE");
            assertThat(error.getActionHint()).isNotBlank();
        }
    }

    private String publishCoProductsWithHistoricalSharedKey(String coProduct, String key) {
        BomRecipe original = publishFirstBom();
        String auxiliary = addUnslottedSharedAuxiliary(original);
        saveProduct(coProduct);
        var initialCoProducts = saveGraph(Map.of("m:fg", product, "m:fg2", coProduct));
        recipes.ensureDraft(factory, product, initialCoProducts.getRevisionId());
        publish(initialCoProducts, "initial-co-products");
        BomRecipeItem activeRow = rowForMaterial(currentBom(), auxiliary);
        assertThat(activeRow.getCostScopeKey()).isEqualTo("m:fg,m:fg2");
        activeRow.setCostScopeKey(key);
        itemRepository.saveAndFlush(activeRow);
        return auxiliary;
    }

    private String addUnslottedSharedAuxiliary(BomRecipe recipe) {
        String auxiliary = "AUX-" + factory;
        saveMaterial(auxiliary, "AUXILIARY", "kg");
        BomRecipeItem row = new BomRecipeItem();
        row.setRecipeId(recipe.getId());
        row.setFactoryId(factory);
        row.setMaterialTypeId(auxiliary);
        row.setMaterialName(auxiliary);
        row.setMaterialCategory("AUXILIARY");
        row.setUnit("kg");
        row.setStandardQuantity(BigDecimal.ONE);
        row.setNaturalQuantity(BigDecimal.ONE);
        row.setUnitPrice(BigDecimal.ONE);
        row.setYieldRate(new BigDecimal("100.00"));
        row.setCostScope("SHARED");
        row.setCostScopeKey("m:fg");
        itemRepository.saveAndFlush(row);
        return auxiliary;
    }

    @Test
    void keepsSharedSlottedPackagingAcrossCoProductPublications() {
        String coProduct = product + "-CO";
        saveProduct(coProduct);
        var terminals = Map.of("a", product, "b", coProduct);
        var first = saveGraph(terminals, "p:1", "WP-" + factory, packaging, "个");
        BomRecipe editable = recipes.ensureDraft(factory, product, first.getRevisionId());
        priceInputs(editable);
        publish(first, "slotted-packaging");
        BomRecipe original = currentBom();
        assertThat(packagingRow(original).getCostScopeKey()).isEqualTo("a,b");
        var target = saveGraph(terminals, "p:1", "WP-" + factory, packaging, "个");
        assertThat(workflows.bomSyncPreflight(factory, product).isCanCompleteAutomatically()).isTrue();
        BomRecipe nextDraft = recipes.ensureDraft(factory, product, target.getRevisionId());
        assertThat(packagingRow(nextDraft).getCostScopeKey()).isEqualTo("a,b");
        publish(target, "republish-packaging");
        assertThat(packagingRow(currentBom()).getCostScope()).isEqualTo("SHARED");
        assertThat(packagingRow(currentBom()).getCostScopeKey()).isEqualTo("a,b");
        var rekey = saveGraph(Map.of("new:a", product, "new:b", coProduct), "p:1", "WP-" + factory, packaging, "个");
        publish(rekey, "rekey-co-product");
        assertThat(packagingRow(currentBom()).getCostScopeKey()).isEqualTo("new:a,new:b");
        assertThat(packagingRow(original).getCostScopeKey()).isEqualTo("a,b");
    }

    @Test
    void recognizesUnchangedProcessNodeWithoutStoredCatalogId() {
        BomRecipe original = publishFirstBom(true);
        BomSeasoningItem row = seasoningRow(original);
        row.setWorkProcessId(null);
        seasonings.saveAndFlush(row);
        var draft = saveGraph(Map.of("new:fg", product));
        publish(draft, "legacy-seasoning");
        assertThat(seasoningRow(currentBom()).getWorkflowProcessNodeId()).isEqualTo("p:1");
        assertThat(seasoningRow(currentBom()).getCostScopeKey()).isEqualTo("new:fg");
    }

    @Test
    void rejectsTwoTerminalsForTheSameSku() {
        BomRecipe original = publishFirstBom();
        ProductProcessWorkflowDTO draft = saveGraph(Map.of("new:fg:1", product, "new:fg:2", product));

        BusinessException error = assertThrows(BusinessException.class, () -> publish(draft, "duplicate"));
        assertThat(error.getCode()).isEqualTo(409);
        assertThat(error.getErrorCode()).isIn("BOM_WORKFLOW_TARGET_OUTPUT_DUPLICATE", "BOM_WORKFLOW_TARGET_TERMINAL_INVALID",
                "BOM_WORKFLOW_TARGET_TERMINAL_AMBIGUOUS", "PRODUCT_PROCESS_WORKFLOW_TARGET_AMBIGUOUS");
        assertOriginalRemainsCurrent(original);
    }

    @Test
    void rejectsWorkflowWithoutTheOriginalOutputSku() {
        BomRecipe original = publishFirstBom();
        String other = product + "-OTHER";
        saveProduct(other);
        ProductProcessWorkflowDTO draft = saveGraph(Map.of("new:fg", other));

        WorkflowBomSyncPreflightResponse preflight = workflows.bomSyncPreflight(factory, product);
        assertThat(preflight.getClassification()).isEqualTo(WorkflowBomSyncPreflightResponse.Classification.CONFLICT);
        assertThat(preflight.getConflicts()).singleElement().satisfies(issue -> {
            assertThat(issue.getCode()).isEqualTo("BOM_FAMILY_OUTPUT_REMOVED");
            assertThat(issue.getAction()).contains("恢复原产出 SKU", "另建工艺");
        });
        BusinessException error = assertThrows(BusinessException.class, () -> publish(draft, "missing"));
        assertThat(error.getCode()).isEqualTo(409);
        assertThat(error.getErrorCode()).isEqualTo("WORKFLOW_BOM_SYNC_CONFLICT");
        assertOriginalRemainsCurrent(original);
        try (var ignored = RequestLocaleContext.bind("en-US")) {
            assertThat(workflows.bomSyncPreflight(factory, product).getConflicts().getFirst().getAction())
                    .contains("Restore the original output SKU", "separate workflow");
        }
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            assertThat(workflows.bomSyncPreflight(factory, product).getConflicts().getFirst().getAction())
                    .contains("Ripristina lo SKU", "processo separato");
        }
        var restored = saveGraph(Map.of("new:fg", product));
        assertThat(publish(restored, "restored-output").getRevisionId()).isEqualTo(restored.getRevisionId());
        assertThat(currentBom().getTargetTerminalNodeId()).isEqualTo("new:fg");

        var separateGraph = graph(factory, other, Map.of("new:fg", other), "p:1", "WP-" + factory, material, "kg");
        var separateDraft = workflows.saveDraft(factory, other, separateGraph);
        var published = workflows.publishAndActivate(factory, other, separateDraft.getLockVersion(),
                factory + "-separate-workflow", separateDraft.getRevisionId(), separateDraft.getRevisionHash(),
                separateDraft.getVersion(), operator).getWorkflow();
        assertThat(recipeRepository.findByFactoryIdAndProductTypeIdAndIsCurrentTrue(factory, other).orElseThrow()
                .getWorkflowRevisionId()).isEqualTo(published.getRevisionId());
        assertThat(currentBom().getWorkflowRevisionId()).isEqualTo(restored.getRevisionId());
    }

    private BomRecipe publishFirstBom() {
        return publishFirstBom(false);
    }

    private BomRecipe publishFirstBom(boolean withSeasoning) {
        ProductProcessWorkflowDTO first = saveGraph(Map.of("m:fg", product));
        BomRecipe initial = recipes.ensureDraft(factory, product, first.getRevisionId());
        priceInputs(initial);
        BomRecipeItemDTO request = new BomRecipeItemDTO();
        request.setMaterialTypeId(packaging);
        request.setMaterialCategory("PACKAGING");
        request.setUnit("个");
        request.setStandardQuantity(BigDecimal.ONE);
        request.setNaturalQuantity(BigDecimal.ONE);
        request.setPackagingRole("PRIMARY_CONTAINER");
        request.setSortOrder(1);
        assertThat(recipes.addItem(factory, initial.getId(), request).getCostScopeKey()).isEqualTo("m:fg");
        if (withSeasoning) addSeasoning(initial);
        ProductProcessWorkflowDTO published = publish(first, "initial");
        BomRecipe active = currentBom();
        assertThat(active.getWorkflowRevisionId()).isEqualTo(published.getRevisionId());
        return active;
    }

    private void addSeasoning(BomRecipe initial) {
        String seasoningSku = "SEAS-" + factory;
        saveMaterial(seasoningSku, "AUXILIARY", "kg");
        saveSeasoning(initial, seasoningSku, "p:1", "WP-" + factory, "SHARED", "m:fg");
    }

    private BomSeasoningItem saveSeasoning(
            BomRecipe recipe, String sku, String nodeId, String catalogId, String scope, String scopeKey) {
        BomSeasoningItem seasoning = new BomSeasoningItem();
        seasoning.setFactoryId(factory);
        seasoning.setRecipeId(recipe.getId());
        seasoning.setMaterialTypeId(sku);
        seasoning.setSection(BomSeasoningItem.SECTION_COOKING);
        seasoning.setName("调味料");
        seasoning.setDosagePerKgG(BigDecimal.ONE);
        seasoning.setPriceSource1(BigDecimal.ONE);
        seasoning.setWorkProcessId(catalogId);
        seasoning.setWorkflowProcessNodeId(nodeId);
        seasoning.setCostScope(scope);
        seasoning.setCostScopeKey(scopeKey);
        return seasonings.saveAndFlush(seasoning);
    }

    private void addSubstitute(BomRecipe recipe, BomSeasoningItem binding, String substituteSku) {
        BomSubstituteInput input = new BomSubstituteInput();
        input.setMaterialTypeId(substituteSku);
        substitutes.replaceForSeasoningItem(factory, recipe.getId(), binding.getId(), List.of(input));
    }

    private ProductProcessWorkflowDTO saveSerialGraph(String firstProcess, String lastProcess, String catalogId) {
        return workflows.saveDraft(factory, product,
                serialGraph(Map.of("m:fg", product), firstProcess, lastProcess, catalogId));
    }

    private ProductProcessWorkflowDTO serialGraph(Map<String, String> terminals,
            String firstProcess, String lastProcess, String catalogId) {
        var graph = graph(terminals, lastProcess, catalogId, material, "kg");
        Node last = graph.getNodes().stream().filter(n -> lastProcess.equals(n.getId())).findFirst().orElseThrow();
        var rawPort = port("in", "INPUT", "m:raw", "RAW_MATERIAL", material);
        var intermediate = port("mid", "OUTPUT", "m:semi", "SEMI_FINISHED", product);
        var intermediateInput = port("in", "INPUT", "m:semi", "SEMI_FINISHED", product);
        List<?> lastPorts = (List<?>) last.getData().get("ports");
        last.getData().put("ports", List.of(intermediateInput, lastPorts.getLast()));
        graph.getNodes().add(node("m:semi", "SEMI_FINISHED", Map.of("skuId", product, "baseUnit", "kg", "bound", true)));
        graph.getNodes().add(node(firstProcess, "PROCESS", Map.of("workProcessId", catalogId, "processName", "预处理",
                "ports", List.of(rawPort, intermediate), "inputUnit", "kg", "outputUnit", "kg",
                "reportingRequired", true, "reportingSelectionMode", "DESIGNED_IO",
                "conversionRule", Map.of("mode", "ACTUAL_WEIGHT"))));
        graph.getEdges().set(0, new Edge("edge-in", "m:raw", "output", firstProcess, "in"));
        graph.getEdges().add(new Edge("edge-mid", firstProcess, "mid", "m:semi", "input"));
        graph.getEdges().add(new Edge("edge-next", "m:semi", "output", lastProcess, "in"));
        return graph;
    }

    private Map<String, Object> port(String id, String direction, String nodeId, String kind, String skuId) {
        return Map.of("id", id, "direction", direction, "materialNodeId", nodeId, "materialKind", kind,
                "unit", "kg", "ordinal", 0, "skuId", skuId);
    }

    private ProductProcessWorkflowDTO saveGraph(Map<String, String> terminals) {
        return saveGraph(terminals, "p:1", "WP-" + factory);
    }

    private ProductProcessWorkflowDTO saveGraph(Map<String, String> terminals, String processNodeId, String workProcessId) {
        return saveGraph(terminals, processNodeId, workProcessId, material, "kg");
    }

    private ProductProcessWorkflowDTO saveGraph(
            Map<String, String> terminals, String processNodeId, String workProcessId, String inputSku, String inputUnit) {
        return workflows.saveDraft(factory, product, graph(terminals, processNodeId, workProcessId, inputSku, inputUnit));
    }

    private ProductProcessWorkflowDTO graph(
            Map<String, String> terminals, String processNodeId, String workProcessId, String inputSku, String inputUnit) {
        return graph(factory, product, terminals, processNodeId, workProcessId, inputSku, inputUnit);
    }

    private ProductProcessWorkflowDTO graph(String factoryId, String ownerSku,
            Map<String, String> terminals, String processNodeId, String workProcessId, String inputSku, String inputUnit) {
        ProductProcessWorkflowDTO graph = workflows.getEditorDefinition(factoryId, ownerSku)
                .orElseGet(ProductProcessWorkflowDTO::new);
        graph.setFactoryId(factoryId);
        graph.setProductTypeId(ownerSku);
        graph.setSchemaVersion(1);
        List<Node> nodes = new ArrayList<>();
        List<Edge> edges = new ArrayList<>();
        List<Map<String, Object>> ports = new ArrayList<>();
        nodes.add(node("m:raw", "RAW_MATERIAL", Map.of("skuId", inputSku, "baseUnit", inputUnit, "bound", true)));
        ports.add(Map.of("id", "in", "direction", "INPUT", "materialNodeId", "m:raw",
                "materialKind", "RAW_MATERIAL", "unit", inputUnit, "ordinal", 0, "skuId", inputSku));
        edges.add(new Edge("edge-in", "m:raw", "output", processNodeId, "in"));
        int ordinal = 0;
        for (Map.Entry<String, String> terminal : terminals.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
            String outputPort = "out:" + ordinal;
            nodes.add(node(terminal.getKey(), "FINISHED_GOOD",
                    Map.of("skuId", terminal.getValue(), "baseUnit", "kg", "bound", true)));
            ports.add(Map.of("id", outputPort, "direction", "OUTPUT", "materialNodeId", terminal.getKey(),
                    "materialKind", "FINISHED_GOOD", "unit", "kg", "ordinal", ordinal,
                    "skuId", terminal.getValue(), "outputRole", ordinal == 0 ? "MAIN" : "CO_PRODUCT",
                    "costAllocationRatio", ordinal == 0 ? 100 - (terminals.size() - 1) * (100 / terminals.size())
                            : 100 / terminals.size()));
            edges.add(new Edge("edge-" + outputPort, processNodeId, outputPort, terminal.getKey(), "input"));
            ordinal++;
        }
        nodes.add(node(processNodeId, "PROCESS", Map.of("workProcessId", workProcessId, "processName", "包装",
                "ports", ports, "inputUnit", "kg", "outputUnit", "kg", "reportingRequired", true,
                "reportingSelectionMode", "DESIGNED_IO", "conversionRule", Map.of("mode", "ACTUAL_WEIGHT"),
                "notes", "fixture-" + UUID.randomUUID())));
        graph.setNodes(nodes);
        graph.setEdges(edges);
        return graph;
    }

    private Node node(String id, String kind, Map<String, Object> data) {
        return new Node(id, kind, new Position(0D, 0D), new LinkedHashMap<>(data));
    }

    private ProductProcessWorkflowDTO publish(ProductProcessWorkflowDTO draft, String operation) {
        return workflows.publishAndActivate(factory, product, draft.getLockVersion(), factory + "-" + operation,
                draft.getRevisionId(), draft.getRevisionHash(), draft.getVersion(), operator).getWorkflow();
    }

    private BomRecipe currentBom() {
        return recipeRepository.findByFactoryIdAndProductTypeIdAndIsCurrentTrue(factory, product).orElseThrow();
    }

    private BomRecipeItem packagingRow(BomRecipe recipe) {
        return itemRepository.findByRecipeIdOrderBySortOrderAsc(recipe.getId()).stream()
                .filter(row -> "PACKAGING".equals(row.getMaterialCategory())).findFirst().orElseThrow();
    }

    private BomRecipeItem rowForMaterial(BomRecipe recipe, String sku) {
        return itemRepository.findByRecipeIdOrderBySortOrderAsc(recipe.getId()).stream()
                .filter(row -> sku.equals(row.getMaterialTypeId())).findFirst().orElseThrow();
    }

    private void priceInputs(BomRecipe recipe) {
        for (BomRecipeItem row : itemRepository.findByRecipeIdOrderBySortOrderAsc(recipe.getId())) {
            row.setStandardQuantity(BigDecimal.ONE);
            row.setNaturalQuantity(BigDecimal.ONE);
            row.setUnitPrice(BigDecimal.ONE);
            row.setQuantityToPriceFactor(BigDecimal.ONE);
            row.setYieldRate(new BigDecimal("100.00"));
            itemRepository.saveAndFlush(row);
        }
    }

    private BomSeasoningItem seasoningRow(BomRecipe recipe) {
        return seasonings.findByRecipeIdOrderBySeqAsc(recipe.getId()).getFirst();
    }

    private void assertOriginalRemainsCurrent(BomRecipe original) {
        BomRecipe current = currentBom();
        assertThat(current.getId()).isEqualTo(original.getId());
        assertThat(current.getWorkflowRevisionId()).isEqualTo(original.getWorkflowRevisionId());
        assertThat(packagingRow(current).getCostScopeKey()).isEqualTo("m:fg");
    }

    private void saveProduct(String id) {
        saveProduct(factory, id);
    }

    private void saveProduct(String factoryId, String id) {
        ProductType sku = new ProductType();
        sku.setId(id);
        sku.setFactoryId(factoryId);
        sku.setCode(id);
        sku.setName(id);
        sku.setUnit("kg");
        sku.setGramsPerUnit(new BigDecimal("1000"));
        sku.setIsActive(true);
        products.saveAndFlush(sku);
    }

    private void saveMaterial(String id, String category, String unit) {
        saveMaterial(factory, id, category, unit);
    }

    private void saveMaterial(String factoryId, String id, String category, String unit) {
        RawMaterialType row = new RawMaterialType();
        row.setId(id);
        row.setFactoryId(factoryId);
        row.setCode(id);
        row.setName(id);
        row.setCategory(category);
        row.setUnit(unit);
        row.setIsActive(true);
        row.setCreatedBy(operator);
        row.setUnitPrice(BigDecimal.ONE);
        materials.saveAndFlush(row);
    }
}
