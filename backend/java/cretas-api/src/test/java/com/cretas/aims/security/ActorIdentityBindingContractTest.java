package com.cretas.aims.security;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.bom.EcnApproveTool;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.controller.BomPriceAdjustmentController;
import com.cretas.aims.controller.BomVersionController;
import com.cretas.aims.controller.EcnController;
import com.cretas.aims.controller.ProcessingController;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.bom.BomPriceAdjustmentAudit;
import com.cretas.aims.entity.bom.BomPriceAdjustmentProposal;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.bom.BomRecipeItem;
import com.cretas.aims.entity.bom.BomVersion;
import com.cretas.aims.entity.bom.EngineeringChangeNotice;
import com.cretas.aims.entity.enums.TaxRate;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.QualityInspectionRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.bom.BomPriceAdjustmentAuditRepository;
import com.cretas.aims.repository.bom.BomPriceAdjustmentProposalRepository;
import com.cretas.aims.repository.bom.BomProcessInjectionConfigRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.bom.BomSeasoningItemRepository;
import com.cretas.aims.repository.bom.BomVersionRepository;
import com.cretas.aims.repository.bom.EngineeringChangeNoticeRepository;
import com.cretas.aims.service.AIEnterpriseService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.ProcessingService;
import com.cretas.aims.service.ProcessingStageRecordService;
import com.cretas.aims.service.QualityDispositionRuleService;
import com.cretas.aims.service.SpecialApprovalService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.bom.BomRecipeService;
import com.cretas.aims.service.bom.impl.BomPriceAdjustmentServiceImpl;
import com.cretas.aims.service.bom.impl.BomVersionServiceImpl;
import com.cretas.aims.service.bom.impl.ECNServiceImpl;
import com.cretas.aims.service.processsecret.ProcessSecretRecipeGuard;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SEC-C: 审批人 / 执行人一律以登录身份为准。真实 JWT → 真 {@link JwtAuthInterceptor} → 真控制器 → 真业务服务 (仓库是内存桩),
 * 冒名 (请求体写别人) 必须 400 且一个字都没落库; 本人 / 没带字段照常, 落库的审批人是令牌里的人。
 */
@DisplayName("SEC-C 审批身份以登录身份为准")
class ActorIdentityBindingContractTest {

    private static final String FACTORY = "F006";
    private static final long ME = 41L;
    private static final long OTHER = 99L;
    private static final String BOM = "/api/mobile/" + FACTORY + "/bom";
    private static final String MISMATCH = "审批人必须与当前登录用户一致";

    private JwtUtil jwt;
    private MockMvc mvc;

    private final EngineeringChangeNoticeRepository ecnRepo = mock(EngineeringChangeNoticeRepository.class);
    private final BomVersionRepository versionRepo = mock(BomVersionRepository.class);
    private final BomPriceAdjustmentProposalRepository proposals = mock(BomPriceAdjustmentProposalRepository.class);
    private final BomPriceAdjustmentAuditRepository audits = mock(BomPriceAdjustmentAuditRepository.class);
    private final BomRecipeItemRepository items = mock(BomRecipeItemRepository.class);
    private final QualityInspectionRepository inspections = mock(QualityInspectionRepository.class);
    private final QualityDispositionRuleService dispositions = mock(QualityDispositionRuleService.class);

    private ECNServiceImpl ecnService;
    private EngineeringChangeNotice ecn;
    private BomVersion version;
    private BomVersion cascaded;
    private BomPriceAdjustmentProposal proposal;
    private BomRecipeItem item;

    @BeforeEach
    void setUp() {
        jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secret", "nonproduction-contract-secret-for-actor-identity-20261124");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        UserRepository users = mock(UserRepository.class);
        User me = new User();
        me.setId(ME);
        me.setFactoryId(FACTORY);
        me.setIsActive(true);
        me.setRoleCode("factory_super_admin");
        when(users.findById(ME)).thenReturn(Optional.of(me));
        JwtAuthInterceptor auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "userRepository", users);
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));

        BomRecipeRepository recipes = mock(BomRecipeRepository.class);
        BomVersionServiceImpl versionService = new BomVersionServiceImpl(versionRepo, recipes,
                mock(BomSeasoningItemRepository.class), mock(BomProcessInjectionConfigRepository.class),
                new ObjectMapper(), mock(ProcessSecretRecipeGuard.class));
        ecnService = new ECNServiceImpl(ecnRepo, versionRepo, versionService);
        BomPriceAdjustmentServiceImpl priceService = priceService(recipes);

        ecn = EngineeringChangeNotice.builder().id("ecn-1").factoryId(FACTORY).ecnNumber("ECN-QA-1")
                .bomRecipeId("R-1").status(EngineeringChangeNotice.EcnStatus.SUBMITTED).build();
        version = version("v-1");
        cascaded = version("v-2");
        when(ecnRepo.findById("ecn-1")).thenReturn(Optional.of(ecn));
        when(ecnRepo.save(any())).thenAnswer(call -> call.getArgument(0));
        when(versionRepo.findById("v-1")).thenReturn(Optional.of(version));
        when(versionRepo.findById("v-2")).thenReturn(Optional.of(cascaded));
        when(versionRepo.save(any())).thenAnswer(call -> call.getArgument(0));
        when(versionRepo.findCurrentInStatus(any(), any(), any())).thenReturn(Optional.empty());
        when(versionRepo.findByEcnIdOrderByBomRecipeIdAscIdAsc("ecn-1")).thenReturn(List.of(cascaded));
        when(versionRepo.findByEcnId("ecn-1")).thenReturn(List.of(cascaded));

        QualityInspection inspection = new QualityInspection();
        inspection.setId("qi-1");
        inspection.setFactoryId(FACTORY);
        when(inspections.findById("qi-1")).thenReturn(Optional.of(inspection));
        when(dispositions.executeDisposition(anyString(), any(), any(), any(), any())).thenReturn(
                QualityDispositionRuleService.DispositionExecutionResult.builder().success(true).message("ok")
                        .executedAction(QualityDispositionRuleService.DispositionAction.REWORK).build());
        ProcessingController processing = new ProcessingController(mock(ProcessingService.class),
                mock(MobileService.class), mock(AIEnterpriseService.class), mock(ProcessingStageRecordService.class),
                dispositions, mock(SpecialApprovalService.class), inspections, mock(WipInventoryService.class));

        mvc = MockMvcBuilders.standaloneSetup(new EcnController(ecnService), new BomVersionController(versionService),
                        new BomPriceAdjustmentController(priceService), processing)
                .setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(auth)
                .build();
    }

    private static BomVersion version(String id) {
        return BomVersion.builder().id(id).factoryId(FACTORY).bomRecipeId("R-1").versionNumber(2)
                .status(BomVersion.VersionStatus.PENDING_APPROVAL).build();
    }

    private BomPriceAdjustmentServiceImpl priceService(BomRecipeRepository recipes) {
        RawMaterialTypeRepository materials = mock(RawMaterialTypeRepository.class);
        RawMaterialType material = new RawMaterialType();
        material.setId("RM-1");
        material.setFactoryId(FACTORY);
        material.setMovingAvgPrice(new BigDecimal("15.0000"));
        material.setTaxRate(TaxRate.TAX_9);
        when(materials.lockByFactoryIdAndIdIn(any(), any())).thenReturn(List.of(material));
        BomRecipe recipe = new BomRecipe();
        recipe.setId("R-1");
        recipe.setFactoryId(FACTORY);
        recipe.setStatus(BomRecipe.Status.ACTIVE);
        recipe.setIsCurrent(true);
        when(recipes.lockByIdAndFactoryId("R-1", FACTORY)).thenReturn(Optional.of(recipe));
        item = new BomRecipeItem();
        item.setId(101L);
        item.setFactoryId(FACTORY);
        item.setRecipeId("R-1");
        item.setMaterialTypeId("RM-1");
        item.setUnit("kg");
        item.setStandardQuantity(new BigDecimal("2.0000"));
        item.setYieldRate(new BigDecimal("100.00"));
        item.setUnitPrice(new BigDecimal("10.0000"));
        when(items.findRecipeIdById(FACTORY, 101L)).thenReturn(Optional.of("R-1"));
        when(items.findByIdForUpdate(FACTORY, 101L)).thenReturn(Optional.of(item));
        proposal = new BomPriceAdjustmentProposal();
        proposal.setId(77L);
        proposal.setFactoryId(FACTORY);
        proposal.setRecipeItemId(101L);
        proposal.setMaterialTypeId("RM-1");
        proposal.setCurrentUnitPrice(new BigDecimal("10.0000"));
        proposal.setProposedUnitPrice(new BigDecimal("15.0000"));
        proposal.setStatus(BomPriceAdjustmentProposal.Status.PENDING);
        when(proposals.findMaterialTypeIdByIdAndFactoryId(77L, FACTORY)).thenReturn(Optional.of("RM-1"));
        when(proposals.lockByIdAndFactoryId(77L, FACTORY)).thenReturn(Optional.of(proposal));
        when(proposals.save(any())).thenAnswer(call -> call.getArgument(0));
        when(audits.save(any())).thenAnswer(call -> call.getArgument(0));
        return new BomPriceAdjustmentServiceImpl(items, recipes, proposals, audits, materials,
                mock(BomRecipeService.class));
    }

    private ResultActions call(String path, String json) throws Exception {
        return mvc.perform(post(path)
                .header("Authorization", "Bearer " + jwt.generateToken(ME, FACTORY, "qa_me", "factory_super_admin"))
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions impersonate(String path, String json) throws Exception {
        return call(path, json)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value(ActorIdentityGuard.ACTOR_IDENTITY_MISMATCH))
                .andExpect(jsonPath("$.message").value(MISMATCH));
    }

    /** {@code null} = 没带字段; 41 = 本人。 */
    private static String body(String approverId, String rest) {
        return "{" + ("absent".equals(approverId) ? "" : "\"approverId\":" + approverId + ",") + rest + "}";
    }

    // ---------------------------------------------------------------- 调价

    @Test
    @DisplayName("调价批准: 冒名 400, 建议仍待审批, 配方行与审计都没写")
    void priceApproveRefusesImpersonation() throws Exception {
        impersonate(BOM + "/price-adjustments/77/approve", body("99", "\"comment\":\"x\""));

        assertThat(proposal.getStatus()).isEqualTo(BomPriceAdjustmentProposal.Status.PENDING);
        assertThat(proposal.getApprovedBy()).isNull();
        assertThat(item.getUnitPrice()).isEqualByComparingTo("10.0000");
        verifyNoInteractions(audits);
        verify(proposals, never()).save(any());
        verify(items, never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"41", "absent", "null"})
    @DisplayName("调价批准: 本人 / 没带 / null 照常, 建议与审计记的是登录人")
    void priceApproveRecordsAuthenticatedActor(String approverId) throws Exception {
        call(BOM + "/price-adjustments/77/approve", body(approverId, "\"comment\":\"x\"")).andExpect(status().isOk());

        assertThat(proposal.getStatus()).isEqualTo(BomPriceAdjustmentProposal.Status.APPROVED);
        assertThat(proposal.getApprovedBy()).isEqualTo(ME);
        ArgumentCaptor<BomPriceAdjustmentAudit> audit = ArgumentCaptor.forClass(BomPriceAdjustmentAudit.class);
        verify(audits).save(audit.capture());
        assertThat(audit.getValue().getApprovedBy()).isEqualTo(ME);
        assertThat(item.getUnitPrice()).isEqualByComparingTo("15.0000");
    }

    @Test
    @DisplayName("没有令牌: 认证拦截器 401, 不会落到「没带 approverId 就放行」")
    void anonymousIsRefused() throws Exception {
        mvc.perform(post(BOM + "/price-adjustments/77/approve").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        assertThat(proposal.getStatus()).isEqualTo(BomPriceAdjustmentProposal.Status.PENDING);
    }

    // ---------------------------------------------------------------- ECN

    @ParameterizedTest
    @ValueSource(strings = {"approve", "reject"})
    @DisplayName("ECN 通过 / 驳回: 冒名 400, 单据与级联版本都没动")
    void ecnRefusesImpersonation(String action) throws Exception {
        impersonate(BOM + "/ecns/ecn-1/" + action, body("99", "\"rejectionReason\":\"r\""));

        assertThat(ecn.getStatus()).isEqualTo(EngineeringChangeNotice.EcnStatus.SUBMITTED);
        assertThat(ecn.getApprovedBy()).isNull();
        assertThat(cascaded.getStatus()).isEqualTo(BomVersion.VersionStatus.PENDING_APPROVAL);
        verify(ecnRepo, never()).save(any());
        verify(versionRepo, never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"approve:41", "approve:absent", "reject:41", "reject:absent"})
    @DisplayName("ECN 通过 / 驳回: 本人与没带都照常, 单据和级联版本记的都是登录人")
    void ecnRecordsAuthenticatedActor(String scenario) throws Exception {
        String[] parts = scenario.split(":");
        call(BOM + "/ecns/ecn-1/" + parts[0], body(parts[1], "\"rejectionReason\":\"r\"")).andExpect(status().isOk());

        boolean approve = "approve".equals(parts[0]);
        assertThat(ecn.getStatus()).isEqualTo(approve
                ? EngineeringChangeNotice.EcnStatus.APPROVED : EngineeringChangeNotice.EcnStatus.REJECTED);
        assertThat(ecn.getApprovedBy()).isEqualTo(ME);
        assertThat(cascaded.getStatus()).isEqualTo(approve
                ? BomVersion.VersionStatus.APPROVED : BomVersion.VersionStatus.REJECTED);
        assertThat(cascaded.getApprovedBy()).isEqualTo(ME);
    }

    // ---------------------------------------------------------------- BOM 版本

    @ParameterizedTest
    @ValueSource(strings = {"approve", "reject"})
    @DisplayName("BOM 版本通过 / 驳回: 冒名 400, 版本没动")
    void bomVersionRefusesImpersonation(String action) throws Exception {
        impersonate(BOM + "/versions/v-1/" + action, body("99", "\"rejectionReason\":\"r\""));

        assertThat(version.getStatus()).isEqualTo(BomVersion.VersionStatus.PENDING_APPROVAL);
        assertThat(version.getApprovedBy()).isNull();
        verify(versionRepo, never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"approve:41", "approve:absent", "reject:41", "reject:absent"})
    @DisplayName("BOM 版本通过 / 驳回: 本人与没带都照常, 记的是登录人")
    void bomVersionRecordsAuthenticatedActor(String scenario) throws Exception {
        String[] parts = scenario.split(":");
        call(BOM + "/versions/v-1/" + parts[0], body(parts[1], "\"rejectionReason\":\"r\"")).andExpect(status().isOk());

        assertThat(version.getStatus()).isEqualTo("approve".equals(parts[0])
                ? BomVersion.VersionStatus.APPROVED : BomVersion.VersionStatus.REJECTED);
        assertThat(version.getApprovedBy()).isEqualTo(ME);
    }

    @Test
    @DisplayName("阴性对照: 去掉 approverId 必填后, 驳回原因仍然必填")
    void rejectionReasonIsStillRequired() throws Exception {
        call(BOM + "/ecns/ecn-1/reject", "{}").andExpect(status().isBadRequest());
        call(BOM + "/versions/v-1/reject", "{}").andExpect(status().isBadRequest());
        verify(ecnRepo, never()).save(any());
        verify(versionRepo, never()).save(any());
    }

    // ---------------------------------------------------------------- 质检处置执行人

    @Test
    @DisplayName("执行处置: 冒名执行人 400 (否则能以别人名义申请再自己批), 处置服务没被调用")
    void executeDispositionRefusesImpersonation() throws Exception {
        call("/api/mobile/F006/processing/quality/inspections/qi-1/execute-disposition",
                "{\"requestedAction\":\"REWORK\",\"executorId\":99}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value(ActorIdentityGuard.ACTOR_IDENTITY_MISMATCH))
                .andExpect(jsonPath("$.message").value("处置执行人必须与当前登录用户一致"));
        verifyNoInteractions(dispositions);
    }

    @ParameterizedTest
    @ValueSource(strings = {",\"executorId\":41", ""})
    @DisplayName("执行处置: 本人 / 没带照常, 交给处置服务的执行人是登录人")
    void executeDispositionUsesAuthenticatedActor(String executorField) throws Exception {
        call("/api/mobile/F006/processing/quality/inspections/qi-1/execute-disposition",
                "{\"requestedAction\":\"REWORK\"" + executorField + "}")
                .andExpect(status().isOk());
        verify(dispositions).executeDisposition(eq(FACTORY), any(),
                eq(QualityDispositionRuleService.DispositionAction.REWORK), eq(ME), any());
    }

    // ---------------------------------------------------------------- AI 工具 ecn_approve

    private JsonNode runTool(String args, Object userId) throws Exception {
        EcnApproveTool tool = new EcnApproveTool();
        ReflectionTestUtils.setField(tool, "ecnService", ecnService);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper().findAndRegisterModules());
        Map<String, Object> context = new HashMap<>();
        context.put("factoryId", FACTORY);
        context.put("userId", userId);
        return new ObjectMapper().readTree(tool.execute(ToolCall.of("t1", "ecn_approve", args), context));
    }

    @ParameterizedTest
    @ValueSource(strings = {"APPROVE", "REJECT"})
    @DisplayName("AI 工具 ecn_approve: 模型参数写别人 → 拒绝, 单据没动")
    void ecnToolRefusesModelSuppliedApprover(String action) throws Exception {
        JsonNode result = runTool("{\"ecnId\":\"ecn-1\",\"action\":\"" + action
                + "\",\"rejectionReason\":\"r\",\"approverId\":99}", ME);

        assertThat(result.path("success").asBoolean()).isFalse();
        assertThat(result.toString()).contains(MISMATCH);
        assertThat(ecn.getStatus()).isEqualTo(EngineeringChangeNotice.EcnStatus.SUBMITTED);
        verify(ecnRepo, never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"APPROVE", "REJECT"})
    @DisplayName("AI 工具 ecn_approve: 不用给审批人, 记的是执行上下文里的登录人")
    void ecnToolRecordsContextUser(String action) throws Exception {
        JsonNode result = runTool("{\"ecnId\":\"ecn-1\",\"action\":\"" + action
                + "\",\"rejectionReason\":\"r\"}", ME);

        assertThat(result.path("success").asBoolean()).isTrue();
        assertThat(ecn.getApprovedBy()).isEqualTo(ME);
        assertThat(cascaded.getApprovedBy()).isEqualTo(ME);
    }

    @Test
    @DisplayName("AI 工具 ecn_approve: 上下文没有登录人 → 拒绝, 不能拿模型参数顶替; schema 不再向模型要审批人")
    void ecnToolWithoutContextUserIsRefused() throws Exception {
        JsonNode result = runTool("{\"ecnId\":\"ecn-1\",\"action\":\"APPROVE\",\"approverId\":99}", null);

        assertThat(result.path("success").asBoolean()).isFalse();
        assertThat(result.toString()).contains("无法确认审批人身份");
        verify(ecnRepo, never()).save(any());
        assertThat(new EcnApproveTool().getParametersSchema().toString()).doesNotContain("approverId");
    }
}
