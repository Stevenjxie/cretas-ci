package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.intent.IntentPreviewToken;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cretas.aims.ai.tool.impl.material.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.stream.Stream;

import com.cretas.aims.ai.tool.gateway.ConfirmationProof;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.entity.intent.IntentPreviewToken.TokenStatus;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.intent.IntentPreviewTokenRepository;
import com.cretas.aims.service.*;
import com.cretas.aims.service.impl.PreviewTokenServiceImpl;
import com.cretas.aims.entity.*;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.repository.*;
import com.cretas.aims.mapper.MaterialBatchMapper;
import com.cretas.aims.service.impl.MaterialBatchServiceImpl;
import com.cretas.aims.service.impl.BatchConsumptionServiceImpl;
import com.cretas.aims.service.material.AbacaQuantityLogService;
import java.math.BigDecimal;
import java.util.List;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.argThat;

class MaterialPreviewDispatchContractTest {
    private final WriteGuardService guard = new WriteGuardService();
    private final com.cretas.aims.repository.config.FactoryValidationRuleRepository rules =
            mock(com.cretas.aims.repository.config.FactoryValidationRuleRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final com.cretas.aims.security.PriceVisibility prices = mock(com.cretas.aims.security.PriceVisibility.class);
    private final User user = new User();
    private static final String FACTORY = "F006";
    private static final long USER = 42L;

    private final ObjectMapper mapper = new ObjectMapper();
    private final DashScopeClient model = mock(DashScopeClient.class);
    private ToolDispatchService dispatch;
    private PreviewTokenService previewTokenService;

    @BeforeEach
    void setUp() {
        registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        dispatch = new ToolDispatchService(
                registry,
                mapper,
                model,
                mock(ToolCallRedundancyService.class),
                mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class),
                mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class),
                mock(ParameterExtractionLearningService.class));
        previewTokenService = tokenService();
        ReflectionTestUtils.setField(dispatch, "previewTokenService", previewTokenService);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", guard);
        when(users.findByIdAndFactoryId(USER, FACTORY)).thenReturn(Optional.of(user));
        user.setId(USER);
        user.setFactoryId(FACTORY);
        when(users.findById(USER)).thenReturn(Optional.of(user));
        var permissions = mock(PermissionService.class);
        when(permissions.hasAnyPermission(any(), any(String[].class))).thenReturn(true);
        var rbac = new ToolRbacGuard();
        ReflectionTestUtils.setField(rbac, "userRepository", users);
        ReflectionTestUtils.setField(rbac, "permissionService", permissions);
        var enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", rbac);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", enforcer);
        var chain = new ToolPermissionChain(enforcer, mock(FrontlineAiWriteGrantService.class));
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", new WriteConversationAdmission(chain, registry, null));

    }

    static Stream<ToolExecutor> tools() {
        return Stream.of(new AbacaWeightLogTool(), new BatchConsumptionAdjustTool(), new MaterialAdjustQuantityTool(),
                new MaterialBatchConsumeTool(), new MaterialBatchReleaseTool(), new MaterialBatchReserveTool(),
                new MaterialUpdateTool());
    }

    IntentExecuteResponse call(ToolExecutor tool, boolean preview, Map<String, Object> params) {
        String role = "factory_super_admin";
        String code = tool.getToolName().toUpperCase(Locale.ROOT);
        user.setRoleCode(role);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, FACTORY, role);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var request = IntentExecuteRequest.builder().intentCode(code).previewOnly(preview)
                    .userInput("操作").context(new HashMap<>(params)).build();
            return dispatch.executeWithTool(tool, FACTORY, request, AIIntentConfig.builder()
                    .intentCode(code).intentName(tool.getDescription()).intentCategory("DATA_OPERATION")
                    .toolName(tool.getToolName()).build(), USER, role, null);
        }
    }

    private final MaterialBatchRepository stocks = mock(MaterialBatchRepository.class);
    private final MaterialBatchAdjustmentRepository adjustments = mock(MaterialBatchAdjustmentRepository.class);
    private final ProductionPlanBatchUsageRepository usages = mock(ProductionPlanBatchUsageRepository.class);
    private final MaterialConsumptionRepository consumptions = mock(MaterialConsumptionRepository.class);
    private final ProductionBatchRepository production = mock(ProductionBatchRepository.class);
    private final RawMaterialTypeRepository types = mock(RawMaterialTypeRepository.class);
    private final AbacaQuantityLogRepository logs = mock(AbacaQuantityLogRepository.class);
    private final MaterialBatch stock = new MaterialBatch();
    private final ProductionPlanBatchUsage usage = new ProductionPlanBatchUsage();
    private final ProductionBatch batch = new ProductionBatch();
    private final RawMaterialType material = new RawMaterialType();
    private final Map<String, IntentPreviewToken> tokens = new HashMap<>();
    private IntentExecutionOrchestrator orchestrator;
    private ToolRegistry registry;
    private static final String ROLE = "factory_super_admin";

    // In-memory persistence only. Token binding, digest, expiry and replay checks run in the real service.
    private PreviewTokenService tokenService() {
        var repo = mock(IntentPreviewTokenRepository.class, invocation -> {
            IntentPreviewToken row = tokens.get(invocation.getArguments().length == 0 ? null : invocation.getArgument(0));
            return switch (invocation.getMethod().getName()) {
                case "save" -> {
                    IntentPreviewToken value = invocation.getArgument(0);
                    value.setId((long) tokens.size() + 1);
                    tokens.put(value.getToken(), value);
                    yield value;
                }
                case "findByToken", "findByTokenAndClaimIdAndStatus" -> Optional.ofNullable(row);
                case "cancelPendingToken", "expirePendingToken", "claimForExecution" -> {
                    if (row == null || row.getStatus() != TokenStatus.PENDING) yield 0;
                    switch (invocation.getMethod().getName()) {
                        case "cancelPendingToken" -> row.setStatus(TokenStatus.CANCELLED);
                        case "expirePendingToken" -> row.setStatus(TokenStatus.EXPIRED);
                        default -> {
                            row.setStatus(TokenStatus.EXECUTING);
                            row.setClaimId(invocation.getArgument(11));
                        }
                    }
                    yield 1;
                }
                default -> {
                    if (invocation.getMethod().getName().startsWith("resolve") && row != null) {
                        row.setStatus(invocation.getArgument(4));
                        yield 1;
                    }
                    yield org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
                }
            };
        });
        return new PreviewTokenServiceImpl(repo, mapper);
    }

    private void wire(ToolExecutor tool) {
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        var plans = mock(ProductionPlanRepository.class);
        var plan = new ProductionPlan();
        plan.setId("P");
        plan.setFactoryId(FACTORY);
        when(plans.findById("P")).thenReturn(Optional.of(plan));
        when(plans.existsById("P")).thenReturn(true);
        stock.setFactoryId(FACTORY);
        stock.setId("B");
        stock.setMaterialTypeId("M");
        stock.setBatchNumber("LOT-798");
        stock.setQuantityUnit("kg");
        stock.setReceiptQuantity(BigDecimal.TEN);
        stock.setReservedQuantity(BigDecimal.valueOf(3));
        stock.setUsedQuantity(BigDecimal.ONE);
        stock.setStatus(MaterialBatchStatus.AVAILABLE);
        stock.setCreatedBy(USER);
        stock.setUnitPrice(BigDecimal.ONE);
        material.setId("M");
        material.setName("牛肉");
        material.setUnit("kg");
        material.setFactoryId(FACTORY);
        material.setIsAbacaPackaging(true);
        when(types.findByIdAndFactoryId("M", FACTORY)).thenReturn(Optional.of(material));
        when(types.findById("M")).thenReturn(Optional.of(material));
        when(types.findByFactoryIdAndIsActive(FACTORY, true)).thenReturn(List.of(material));
        when(stocks.findById("B")).thenReturn(Optional.of(stock));
        when(stocks.findByIdAndFactoryId("B", FACTORY)).thenReturn(Optional.of(stock));
        when(stocks.findByIdAndFactoryIdForUpdate("B", FACTORY)).thenReturn(Optional.of(stock));
        when(stocks.findByFactoryIdAndBatchNumber(FACTORY, "LOT-798")).thenReturn(Optional.of(stock));
        when(stocks.save(any())).thenAnswer(i -> i.getArgument(0));
        when(logs.save(any())).thenAnswer(i -> i.getArgument(0));
        usage.setId("U");
        usage.setReservedQuantity(BigDecimal.valueOf(3));
        usage.setUsedQuantity(BigDecimal.ZERO);
        when(usages.findByProductionPlanIdAndMaterialBatchId("P", "B")).thenReturn(Optional.of(usage));
        var batchMapper = new MaterialBatchMapper();
        var locations = mock(com.cretas.aims.service.warehouse.WarehouseLocationCatalog.class);
        when(locations.requireConfiguredLocation(FACTORY, "A1")).thenReturn("Zone A1");
        ReflectionTestUtils.setField(batchMapper, "locationCatalog", locations);
        var service = new MaterialBatchServiceImpl(stocks, adjustments, types, batchMapper,
                consumptions, usages, null, null);
        if (tool instanceof MaterialUpdateTool) {
            ReflectionTestUtils.setField(service, "locationCatalog", locations);
            ReflectionTestUtils.setField(service, "validationRuleEvaluator",
                    new com.cretas.aims.engine.ValidationRuleEvaluator(rules, mock(com.cretas.aims.engine.SpelConditionEvaluator.class)));
        }
        var previewPrices = new com.cretas.aims.service.material.MaterialPreviewPrices(users, prices);
        ReflectionTestUtils.setField(service, "previewPrices", previewPrices);
        ReflectionTestUtils.setField(service, "productionPlanRepository", plans);
        ReflectionTestUtils.setField(service, "inventoryLowStockEventPublisher",
                mock(com.cretas.aims.service.alerts.InventoryLowStockEventPublisher.class));
        if (tool instanceof AbacaWeightLogTool) {
            ReflectionTestUtils.setField(tool, "materialBatchRepo", stocks);
            ReflectionTestUtils.setField(tool, "abacaService", new AbacaQuantityLogService(logs, types, stocks));
        } else if (tool instanceof BatchConsumptionAdjustTool) {
            batch.setId(7L);
            batch.setBatchNumber("PROD-7");
            batch.setFactoryId(FACTORY);
            batch.setProductionPlanId("P");
            when(production.findById(7L)).thenReturn(Optional.of(batch));
            when(production.findByIdAndFactoryId(7L, FACTORY)).thenReturn(Optional.of(batch));
            var warehouse = mock(com.cretas.aims.service.factory.WarehouseResolver.class);
            when(warehouse.resolveWorkshopId(FACTORY)).thenReturn("W");
            when(stocks.findAvailableBatchesFEFOByWarehouse(FACTORY, "M", "W")).thenReturn(List.of(stock));
            ReflectionTestUtils.setField(tool, "productionBatchRepository", production);
            ReflectionTestUtils.setField(tool, "rawMaterialTypeRepository", types);
            var consumptionService = new BatchConsumptionServiceImpl(
                    null, service, stocks, consumptions, production, types, warehouse);
            ReflectionTestUtils.setField(consumptionService, "previewPrices", previewPrices);
            ReflectionTestUtils.setField(tool, "batchConsumptionService", consumptionService);
        } else {
            ReflectionTestUtils.setField(tool, "materialBatchService", service);
        }
        bindConfirmation(tool);
    }

    void wireDatabase(ToolExecutor tool, MaterialBatchRepository database, MaterialConsumptionRepository ledger,
                      ProductionPlanBatchUsageRepository planRows, PreviewTokenService realTokens) {
        previewTokenService = realTokens;
        ReflectionTestUtils.setField(dispatch, "previewTokenService", realTokens);
        wire(tool);
        var service = ReflectionTestUtils.getField(tool, "materialBatchService");
        ReflectionTestUtils.setField(service, "materialBatchRepository", database);
        ReflectionTestUtils.setField(service, "materialConsumptionRepository", ledger);
        ReflectionTestUtils.setField(service, "productionPlanBatchUsageRepository", planRows);
    }

    private void bindConfirmation(ToolExecutor tool) {
        String code = tool.getToolName().toUpperCase(Locale.ROOT);
        when(registry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        var intents = mock(AIIntentService.class);
        when(intents.getIntentByCode(FACTORY, code)).thenReturn(Optional.of(AIIntentConfig.builder()
                .intentCode(code).intentName(code).intentCategory("DATA_OPERATION").toolName(tool.getToolName())
                .isActive(true).build()));
        when(intents.hasPermission(code, ROLE)).thenReturn(true);
        orchestrator = new IntentExecutionOrchestrator(
                intents, mock(IntentSemanticsParser.class), mock(SemanticCacheService.class),
                mock(RuleEngineService.class), mock(ConversationService.class),
                mock(ConversationMemoryService.class), mapper, null,
                mock(DashScopeConfig.class), mock(IntentKnowledgeBase.class),
                mock(AIAnalysisResultRepository.class), registry, mock(AnalysisRouterService.class),
                mock(ComplexityRouter.class), mock(AgentOrchestrator.class),
                mock(AgenticRAGRouterService.class), mock(ResultValidatorService.class),
                dispatch, mock(DynamicToolSelectionService.class), mock(QueryPreprocessorService.class));
        var domain = mock(com.cretas.aims.service.intent.IntentConfigManagementService.class);
        when(domain.resolveBusinessDomain(FACTORY)).thenReturn("FACTORY");
        ReflectionTestUtils.setField(orchestrator, "configService", domain);
        ReflectionTestUtils.setField(orchestrator, "previewTokenService", previewTokenService);
        ReflectionTestUtils.setField(orchestrator, "writeGuardService", new WriteGuardService());
    }

    private void unchanged() {
        unchanged("10");
    }

    private void unchanged(String expectedReceipt) {
        for (Object repo : List.of(stocks, adjustments, usages, consumptions, logs, production, types, rules)) {
            assertThat(org.mockito.Mockito.mockingDetails(repo).getInvocations())
                    .noneMatch(i -> i.getMethod().getName().matches("(save|delete|update|insert|remove|flush).*"));
        }
        assertThat(stock.getReservedQuantity()).isEqualByComparingTo("3");
        assertThat(stock.getUsedQuantity()).isEqualByComparingTo("1");
        assertThat(stock.getReceiptQuantity()).isEqualByComparingTo(expectedReceipt);
        assertThat(stock.getNotes()).isNull();
        assertThat(stock.getStatus()).isEqualTo(MaterialBatchStatus.AVAILABLE);
        assertThat(usage.getReservedQuantity()).isEqualByComparingTo("3");
        assertThat(usage.getUsedQuantity()).isEqualByComparingTo("0");
    }

    private ConfirmationProof preview(ToolExecutor tool, Map<String, Object> params) {
        var response = call(tool, true, params);
        unchanged();
        assertThat(response.getStatus()).as("%s %s", tool.getToolName(), response.getMessage()).isEqualTo("PREVIEW");
        assertThat(response.getMessage()).contains("牛肉", "kg", "LOT-798", "currentValues", "newValues")
                .doesNotContain("totalValue");
        if (!(tool instanceof BatchConsumptionAdjustTool || tool instanceof MaterialBatchConsumeTool)) {
            assertThat(response.getMessage()).doesNotContain("unitPrice", "totalCost");
        }
        var action = response.getConfirmableAction();
        assertThat(action).isNotNull();
        assertThat(action.getCurrentValues()).containsEntry("materialName", "牛肉");
        var after = action.getNewValues();
        assertThat(after).containsEntry("materialName", "牛肉");
        switch (tool.getToolName()) {
            case "abaca_weight_log" -> {
                assertThat(after).containsEntry("boxIndex", 1);
                number(after, "actualWeight", "2");
            }
            case "batch_consumption_adjust" -> {
                number(after, "actualQuantity", "2");
                assertThat(after.get("adjustments").toString()).contains("LOT-798", "availableBefore=6", "availableAfter=4");
            }
            case "material_update" -> {
                assertThat(after).containsEntry("notes", "QA");
                verify(rules, org.mockito.Mockito.atLeastOnce())
                        .findByFactoryIdAndModuleCodeAndOperationAndEnabledTrueOrderBySortOrder(FACTORY, "material_batch", "UPDATE");
            }
            case "material_adjust_quantity" -> {
                number(after, "availableQuantity", "2");
                number(after, "receiptQuantity", "6");
                assertThat(after).containsKey("adjustment");
            }
            case "material_batch_reserve" -> {
                number(after, "reservedQuantity", "5");
                number(after, "availableQuantity", "4");
                assertThat(after).containsEntry("productionPlanId", "P").containsKey("newPlanUsage");
            }
            case "material_batch_release" -> {
                number(after, "reservedQuantity", "1");
                number(after, "availableQuantity", "8");
                assertThat(after).containsKey("planUsage");
            }
            case "material_batch_consume" -> {
                number(after, "reservedQuantity", "1");
                number(after, "usedQuantity", "3");
                number(after, "availableQuantity", "6");
                assertThat(after).containsKeys("planUsage", "consumption");
            }
        }
        return new ConfirmationProof(action.getConfirmToken(), action.getCommandDigest(), action.getExpiresAt());
    }

    private void number(Map<String, Object> values, String key, String expected) {
        assertThat(new BigDecimal(values.get(key).toString())).as(key).isEqualByComparingTo(expected);
    }

    IntentExecuteResponse confirm(ConfirmationProof proof) {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, FACTORY, ROLE);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            return orchestrator.confirm(FACTORY, proof, USER, ROLE);
        }
    }

    @ParameterizedTest
    @MethodSource("tools")
    void changedPriorValuesRefuseConfirmation(ToolExecutor tool) {
        wire(tool);
        var proof = preview(tool, parameters(tool));
        switch (tool.getToolName()) {
            case "abaca_weight_log" -> when(logs.countByFactoryIdAndMaterialBatchId(FACTORY, "B")).thenReturn(1L);
            case "batch_consumption_adjust" -> batch.setBatchNumber("PROD-8");
            case "material_update" -> stock.setStorageLocation("B2");
            default -> stock.setReceiptQuantity(BigDecimal.valueOf(11));
        }
        assertThat(confirm(proof).getStatus()).isEqualTo("PREVIEW_STALE");
        unchanged(switch (tool.getToolName()) {
            case "abaca_weight_log", "batch_consumption_adjust", "material_update" -> "10";
            default -> "11";
        });
    }

    @org.junit.jupiter.api.Test
    void updateShowsTheSameNormalizedLocationAndNotesAsSaved() {
        var tool = new MaterialUpdateTool();
        wire(tool);
        stock.setStorageLocation("A0");
        var response = call(tool, true, Map.of("batchId", "B", "storageLocation", "A1", "notes", "QA"));
        unchanged();
        assertThat(stock.getStorageLocation()).isEqualTo("A0");
        var action = response.getConfirmableAction();
        assertThat(action.getCurrentValues()).containsEntry("storageLocation", "A0");
        var after = action.getNewValues();
        assertThat(after).containsEntry("storageLocation", "Zone A1").containsEntry("notes", "QA");
        var proof = new ConfirmationProof(action.getConfirmToken(), action.getCommandDigest(), action.getExpiresAt());
        assertThat(confirm(proof).getStatus()).isEqualTo("SUCCESS");
        verify(stocks).save(stock);
        assertThat(after).containsEntry("storageLocation", stock.getStorageLocation()).containsEntry("notes", stock.getNotes());
    }

    private Map<String, Object> parameters(ToolExecutor tool) {
        return switch (tool.getToolName()) {
            case "abaca_weight_log" -> Map.of("batchNumber", "LOT-798", "actualWeight", 2);
            case "batch_consumption_adjust" -> Map.of("batchId", 7, "materialName", "牛肉", "actualQuantity", 2);
            case "material_update" -> Map.of("batchId", "B", "notes", "QA");
            case "material_adjust_quantity" -> Map.of("batchId", "B", "quantity", 2, "reason", "QA");
            default -> Map.of("batchId", "B", "quantity", 2, "productionPlanId", "P");
        };
    }

    @ParameterizedTest
    @MethodSource("tools")
    void previewCancelExpireAndConfirmOnce(ToolExecutor tool) {
        wire(tool);
        var params = parameters(tool);
        assertThat(call(tool, false, params).getStatus()).isEqualTo("WRITE_CONFIRM_REQUIRED");
        var cancelled = preview(tool, params);
        assertThat(previewTokenService.cancelToken(cancelled.proofToken(), FACTORY, USER, "取消")).isTrue();
        assertThat(confirm(cancelled).getMessage()).contains("取消");
        unchanged();
        var expired = preview(tool, params);
        tokens.get(expired.proofToken()).setExpiresAt(LocalDateTime.now().minusMinutes(1));
        assertThat(confirm(expired).getMessage()).contains("过期");
        unchanged();
        var valid = preview(tool, params);
        var result = confirm(valid);
        assertThat(result.getStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
        assertThat(confirm(valid).getStatus()).isNotEqualTo("SUCCESS");
        switch (tool.getToolName()) {
            case "abaca_weight_log" -> verify(logs).save(argThat(row -> row.getActualWeight().intValueExact() == 2));
            case "batch_consumption_adjust" -> {
                verify(production).save(batch);
                verify(consumptions).save(argThat(row -> row.getQuantity().intValueExact() == 2));
                assertThat(stock.getUsedQuantity()).isEqualByComparingTo("3");
            }
            case "material_update" -> assertThat(stock.getNotes()).isEqualTo("QA");
            case "material_adjust_quantity" -> {
                verify(adjustments).save(any());
                assertThat(stock.getCurrentQuantity()).isEqualByComparingTo("2");
            }
            case "material_batch_reserve" -> {
                verify(usages).save(argThat(row -> row.getReservedQuantity().intValueExact() == 2));
                assertThat(stock.getReservedQuantity()).isEqualByComparingTo("5");
            }
            case "material_batch_release" -> {
                verify(usages).save(usage);
                assertThat(stock.getReservedQuantity()).isEqualByComparingTo("1");
            }
            case "material_batch_consume" -> {
                verify(usages).save(usage);
                verify(consumptions).save(argThat(row -> row.getQuantity().intValueExact() == 2));
                assertThat(stock.getUsedQuantity()).isEqualByComparingTo("3");
                assertThat(stock.getReservedQuantity()).isEqualByComparingTo("1");
            }
        }
        if (!(tool instanceof AbacaWeightLogTool)) verify(stocks).save(stock);
    }

    @ParameterizedTest
    @MethodSource("tools")
    void rejectsInvalidForeignAndMissingWithoutToken(ToolExecutor tool) {
        wire(tool);
        var params = new HashMap<String, Object>();
        params.put("batchId", tool instanceof BatchConsumptionAdjustTool ? 7 : "B");
        params.put("batchNumber", "LOT-798");
        params.put("quantity", 2);
        params.put("actualWeight", 2);
        params.put("actualQuantity", 2);
        params.put("materialName", "牛肉");
        params.put("notes", "QA");
        params.put("reason", "QA");
        params.put("productionPlanId", "P");
        var other = new MaterialBatch();
        other.setFactoryId("OTHER");
        when(stocks.findById("X")).thenReturn(Optional.of(other));
        var foreignBatch = new ProductionBatch();
        foreignBatch.setFactoryId("OTHER");
        when(production.findById(8L)).thenReturn(Optional.of(foreignBatch));
        var absent = new HashMap<>(params);
        absent.put("batchId", tool instanceof BatchConsumptionAdjustTool ? 8 : "X");
        absent.put("batchNumber", "FOREIGN");
        var foreign = call(tool, true, absent);
        when(stocks.findById("X")).thenReturn(Optional.empty());
        when(production.findById(8L)).thenReturn(Optional.empty());
        var missing = call(tool, true, absent);
        assertThat(foreign.getMessage()).isEqualTo(missing.getMessage()).contains(tool instanceof AbacaWeightLogTool ? "不存在" : "not found");
        switch (tool.getToolName()) {
            case "abaca_weight_log" -> material.setIsAbacaPackaging(false);
            case "batch_consumption_adjust" -> params.put("actualQuantity", 7);
            case "material_update" -> stock.setStatus(MaterialBatchStatus.DEPLETED);
            case "material_adjust_quantity" -> params.put("quantity", -1);
            default -> params.put("quantity", 7);
        }
        var invalid = call(tool, true, params);
        assertThat(invalid.getMessage()).contains(switch (tool.getToolName()) {
            case "abaca_weight_log" -> "未标记为抄码品";
            case "batch_consumption_adjust" -> "车间可用库存不足";
            case "material_update" -> "只能修改可用状态的批次";
            case "material_adjust_quantity" -> "调整数量不能为负数";
            case "material_batch_release" -> "预留数量不足以释放";
            case "material_batch_consume" -> "预留数量不足以消耗";
            default -> "批次剩余数量不足以预留";
        });
        assertThat(tokens).isEmpty();
        if (tool instanceof MaterialUpdateTool) {
            assertThat(stock.getStatus()).isEqualTo(MaterialBatchStatus.DEPLETED);
            stock.setStatus(MaterialBatchStatus.AVAILABLE);
        }
        unchanged();
    }

    @org.junit.jupiter.api.Test
    void confirmationRefusesDifferentFefoRowsEvenIfTotalIsUnchanged() {
        var tool = new BatchConsumptionAdjustTool();
        wire(tool);
        var second = new MaterialBatch();
        second.setId("B2");
        second.setFactoryId(FACTORY);
        second.setBatchNumber("LOT-799");
        second.setQuantityUnit("kg");
        second.setMaterialTypeId("M");
        second.setReceiptQuantity(BigDecimal.TEN);
        second.setStatus(MaterialBatchStatus.AVAILABLE);
        when(stocks.findAvailableBatchesFEFOByWarehouse(FACTORY, "M", "W")).thenReturn(List.of(stock, second));
        var response = call(tool, true, Map.of("batchId", 7, "materialName", "牛肉", "actualQuantity", 8));
        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("PREVIEW");
        var action = response.getConfirmableAction();
        var rows = mapper.valueToTree(action.getNewValues()).path("adjustments");
        assertThat(rows.size()).isEqualTo(2);
        assertThat(rows.get(0).path("batchNumber").asText()).isEqualTo("LOT-798");
        assertThat(rows.get(0).path("consumptionDelta").decimalValue()).isEqualByComparingTo("6");
        assertThat(rows.get(1).path("batchNumber").asText()).isEqualTo("LOT-799");
        assertThat(rows.get(1).path("consumptionDelta").decimalValue()).isEqualByComparingTo("2");
        when(stocks.findAvailableBatchesFEFOByWarehouse(FACTORY, "M", "W")).thenReturn(List.of(second));
        var proof = new ConfirmationProof(action.getConfirmToken(), action.getCommandDigest(), action.getExpiresAt());
        assertThat(confirm(proof).getStatus()).isEqualTo("PREVIEW_STALE");
        assertThat(second.getCurrentQuantity()).isEqualByComparingTo("10");
        unchanged();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"foreign,43", "missing,44"})
    void masksPricesWhenActorIsAbsentFromFactory(String scenario, long actor) {
        when(users.findByIdAndFactoryId(actor, FACTORY)).thenReturn(Optional.empty());
        if ("foreign".equals(scenario)) {
            var foreign = new User();
            foreign.setId(actor);
            foreign.setFactoryId("OTHER");
            when(users.findById(actor)).thenReturn(Optional.of(foreign));
        } else {
            when(users.findById(actor)).thenReturn(Optional.empty());
        }
        when(prices.canViewPurchasePrices(any(User.class))).thenReturn(true);

        var view = new com.cretas.aims.service.material.MaterialPreviewPrices(users, prices)
                .forActor(FACTORY, actor);
        assertThat(view.display(new BigDecimal("17.435"))).isEqualTo("PRICE_MASKED");
        assertThat(view.permitted()).isFalse();
        verify(users).findByIdAndFactoryId(actor, FACTORY);
        org.mockito.Mockito.verifyNoInteractions(prices);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"consume,true", "consume,false", "increase,true",
            "increase,false", "reverse,true", "reverse,false"})
    void costRowsMatchConfirmationOrStayMasked(String mode, boolean permitted) throws Exception {
        boolean adjust = !mode.equals("consume");
        boolean reversal = mode.equals("reverse");
        ToolExecutor tool = adjust ? new BatchConsumptionAdjustTool() : new MaterialBatchConsumeTool();
        wire(tool);
        when(prices.canViewPurchasePrices(user)).thenReturn(permitted);
        stock.setUnitPrice(new BigDecimal("17.435"));
        var old = new MaterialConsumption();
        old.setQuantity(BigDecimal.valueOf(4));
        old.setBatchId("B");
        old.setUnitPrice(new BigDecimal("13.21"));
        old.setTotalCost(new BigDecimal("52.84"));
        var ledger = new java.util.ArrayList<>(List.of(old));
        when(consumptions.findByProductionBatchIdAndFactoryId(7L, FACTORY)).thenReturn(ledger);
        if (reversal) when(consumptions.findByProductionBatchIdAndMaterialTypeId(7L, "M")).thenReturn(List.of(old));
        when(consumptions.save(any())).thenAnswer(i -> {
            MaterialConsumption saved = i.getArgument(0);
            ledger.add(saved);
            return saved;
        });
        Map<String, Object> params = adjust
                ? Map.of("batchId", 7, "materialName", "牛肉", "actualQuantity", reversal ? 2 : 3)
                : Map.of("batchId", "B", "quantity", 3, "productionPlanId", "P");
        var response = call(tool, true, params);
        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("PREVIEW");
        unchanged();
        var action = response.getConfirmableAction();
        var after = mapper.valueToTree(action.getNewValues());
        var row = adjust ? after.path("adjustments").path(0) : after.path("consumption");
        if (!permitted) {
            assertThat(row.path("unitPrice").asText()).isEqualTo("PRICE_MASKED");
            assertThat(row.path("totalCost").asText()).isEqualTo("PRICE_MASKED");
            if (adjust) {
                assertThat(after.path("materialCost").asText()).isEqualTo("PRICE_MASKED");
                assertThat(after.path("costDelta").asText()).isEqualTo("PRICE_MASKED");
            }
            assertThat(mapper.copy().findAndRegisterModules().writeValueAsString(response))
                    .doesNotContain("17.435", "13.21", "52.84", "52.305", "52.31", "26.42", "105.15");
        }
        var result = confirm(new ConfirmationProof(action.getConfirmToken(), action.getCommandDigest(), action.getExpiresAt()));
        assertThat(result.getStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
        assertThat(ledger).hasSize(2);
        var saved = ledger.get(1);
        assertThat(saved.getUnitPrice()).isEqualByComparingTo(reversal ? "13.21" : "17.435");
        assertThat(saved.getTotalCost()).isEqualByComparingTo(reversal ? "-26.42" : adjust ? "52.31" : "52.305");
        if (permitted) {
            assertThat(row.path("unitPrice").decimalValue()).isEqualByComparingTo(saved.getUnitPrice());
            assertThat(row.path("totalCost").decimalValue()).isEqualByComparingTo(saved.getTotalCost());
            if (adjust) {
                verify(production).save(batch);
                assertThat(after.path("costDelta").decimalValue()).isEqualByComparingTo(saved.getTotalCost());
                assertThat(after.path("materialCost").decimalValue()).isEqualByComparingTo(batch.getMaterialCost());
                assertThat(batch.getMaterialCost()).isEqualByComparingTo(reversal ? "26.42" : "105.15");
            }
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"reserve,6,DEPLETED", "reserve,2,AVAILABLE",
            "consume,3,DEPLETED", "consume,2,AVAILABLE", "adjust,6,USED_UP", "adjust,2,AVAILABLE"})
    void statusMatchesSavedStock(String mode, int quantity, String expected) {
        ToolExecutor tool = switch (mode) {
            case "reserve" -> new MaterialBatchReserveTool();
            case "consume" -> new MaterialBatchConsumeTool();
            default -> new BatchConsumptionAdjustTool();
        };
        wire(tool);
        if (mode.equals("consume")) stock.setReceiptQuantity(BigDecimal.valueOf(4));
        var response = call(tool, true, mode.equals("adjust")
                ? Map.of("batchId", 7, "materialName", "牛肉", "actualQuantity", quantity)
                : Map.of("batchId", "B", "quantity", quantity, "productionPlanId", "P"));
        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("PREVIEW");
        var action = response.getConfirmableAction();
        var after = mapper.valueToTree(action.getNewValues());
        var status = mode.equals("adjust") ? after.path("adjustments").path(0).path("statusAfter") : after.path("status");
        var result = confirm(new ConfirmationProof(action.getConfirmToken(), action.getCommandDigest(), action.getExpiresAt()));
        assertThat(result.getStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
        verify(stocks).save(stock);
        assertThat(stock.getStatus().name()).isEqualTo(expected);
        assertThat(status.asText()).isEqualTo(stock.getStatus().name());
    }

    @org.junit.jupiter.api.Test
    void nullAdjustmentMetadataDoesNotBreakPreview() {
        var tool = new MaterialAdjustQuantityTool();
        wire(tool);
        var service = (MaterialBatchService) ReflectionTestUtils.getField(tool, "materialBatchService");
        var result = service.previewChange(FACTORY, "B", MaterialBatchService.PreviewOperation.ADJUST,
                BigDecimal.ONE, null, null, null, null);
        var row = mapper.valueToTree(result).path("newValues").path("adjustment");
        assertThat(row.path("reason").isNull()).isTrue();
        assertThat(row.path("adjustedBy").isNull()).isTrue();
        unchanged();
    }
}
