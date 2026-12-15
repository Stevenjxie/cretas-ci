package com.cretas.aims.controller;

import com.cretas.aims.ai.capability.FactoryBusinessTypeResolver;
import com.cretas.aims.ai.capability.FactoryCapabilityPackSelector;
import com.cretas.aims.ai.catalog.WriteIntentPermissionSources;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.finance.PaymentWritePermission;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.crew.DigitalCrewDelegationLock;
import com.cretas.aims.entity.crew.DigitalCrewWorkItem;
import com.cretas.aims.entity.crew.DigitalCrewWorkItem.Status;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.crew.DigitalCrewDelegationLockRepository;
import com.cretas.aims.repository.crew.DigitalCrewMemberSettingRepository;
import com.cretas.aims.repository.crew.DigitalCrewRoleMappingRepository;
import com.cretas.aims.repository.crew.DigitalCrewSettingLogRepository;
import com.cretas.aims.repository.crew.DigitalCrewWorkItemRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.IntentExecutorService;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.crew.DigitalCrewExecutionGate;
import com.cretas.aims.service.crew.DigitalCrewService;
import com.cretas.aims.service.execution.IntentPermissionGate;
import com.cretas.aims.service.execution.IntentTurnSharedSteps;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B668: 「写工具没有安全预览就拒收」对<b>所有</b>数字员工一致 (B158 只对文员生效, 仓管 / 计划员 / 质检员名下的同类写操作
 * 照样交办、然后永远确认不了), 拒收去处按工具所属模块 / 成员给, 修复前已交办的旧事项在读的时候收口为不办。
 *
 * <p>跑在真实入口 {@code POST /digital-crew/members/{member}/ask} 与 {@code GET /digital-crew/inbox}:
 * 真 {@link DigitalCrewController} + 真 {@link DigitalCrewService} + 真 {@link DigitalCrewExecutionGate} (真工具类,
 * 判 supportsPreview / PreviewParameterBinder) + 真 {@link PermissionServiceImpl}。意图权限码取自迁移层。
 * 每个用例先断言仪器: 被测意图的真工具确实没有安全预览 (否则用例量的不是这件事)。
 */
class DigitalCrewPreviewUnsupportedRefusalMvcContractTest {

    private static final String F = "F1";
    private static final long USER = 41L;
    private static final String ROLE = "warehouse_manager";

    /** 原话 → 意图码 (识别桩: 决策模型的结果, 不是句子规则)。 */
    private static final Map<String, String> UTTERANCES = new LinkedHashMap<>();

    static {
        UTTERANCES.put("把 20 箱牛腱从一号库调到二号库", "TRANSFER_CREATE");
        UTTERANCES.put("三号线明天的计划改成 800 公斤", "PLAN_UPDATE");
        UTTERANCES.put("这批不合格的退给供应商", "QUALITY_RETURN_CREATE");
        UTTERANCES.put("登记客户张三付款 5000", "FINANCE_PAYMENT_RECORD");
        UTTERANCES.put("今天到的 500kg 牛肉前腱子入原料仓", "RECEIVE_CONFIRM_CREATE");
    }

    private final UserRepository users = mock(UserRepository.class);
    private final FactoryConfigService config = mock(FactoryConfigService.class);
    private final PermissionServiceImpl permissions = new PermissionServiceImpl();
    private final User user = new User();
    private final DigitalCrewWorkItemRepository items = mock(DigitalCrewWorkItemRepository.class);
    private final DigitalCrewDelegationLockRepository locks = mock(DigitalCrewDelegationLockRepository.class);
    private final IntentExecutorService intents = mock(IntentExecutorService.class);
    private final AIIntentService intentConfigs = mock(AIIntentService.class);
    private final List<DigitalCrewWorkItem> saved = new ArrayList<>();
    private DigitalCrewExecutionGate executionGate;
    private Map<String, String> migrated;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", mock(FactoryModuleConfigRepository.class));
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        ToolRbacGuard rbac = new ToolRbacGuard();
        ReflectionTestUtils.setField(rbac, "userRepository", users);
        ReflectionTestUtils.setField(rbac, "permissionService", permissions);
        IntentPermissionGate gate = new IntentPermissionGate();
        ReflectionTestUtils.setField(gate, "rbacGuard", rbac);
        WriteGuardService writeGuard = mock(WriteGuardService.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
        Map<String, ToolExecutor> tools = WriteIntentPermissionSources.tools();
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getExecutor(anyString())).thenAnswer(inv -> Optional.ofNullable(tools.get(inv.<String>getArgument(0))));
        IntentAccessModeFilter accessMode = new IntentAccessModeFilter(
                mock(IntentConfigManagementService.class), writeGuard, registry);

        migrated = WriteIntentPermissionSources.migratedPermissions();
        intent("TRANSFER_CREATE", "创建调拨单", "transfer_create");
        intent("PLAN_UPDATE", "更新生产计划", "plan_update");
        intent("QUALITY_RETURN_CREATE", "创建质量退货", "quality_return_create");
        intent("FINANCE_PAYMENT_RECORD", "登记收付款", "finance_payment_record");
        intent("RECEIVE_CONFIRM_CREATE", "收货确认入库", "receive_confirm_create");

        when(intents.execute(eq(F), any(IntentExecuteRequest.class), anyLong(), anyString())).thenAnswer(inv -> {
            IntentExecuteRequest req = inv.getArgument(1);
            String code = UTTERANCES.get(req.getUserInput());
            AIIntentConfig cfg = intentConfigs.getIntentByCode(F, code).orElseThrow();
            Long userId = inv.getArgument(2);
            String role = inv.getArgument(3);
            IntentPermissionGate.PermissionCheck check = gate.check(cfg, userId, role);
            if (check.isDenied()) {
                String msg = IntentTurnSharedSteps.intentPermissionDeniedMessage(cfg, accessMode, writeGuard);
                return IntentExecuteResponse.builder().intentRecognized(true).intentCode(code)
                        .intentName(cfg.getIntentName()).status("NO_PERMISSION").message(msg).formattedText(msg).build();
            }
            IntentExecuteResponse blocked = IntentTurnSharedSteps.readModeWriteBlocked(req, cfg, accessMode, writeGuard);
            assertThat(blocked).as("咨询 tab 下 %s 必须被当写拦住", code).isNotNull();
            return blocked;
        });

        when(locks.existsById(anyString())).thenReturn(true);
        when(locks.lockForUpdate(anyString(), eq(F))).thenReturn(Optional.of(new DigitalCrewDelegationLock()));
        when(items.saveAndFlush(any(DigitalCrewWorkItem.class))).thenAnswer(inv -> {
            DigitalCrewWorkItem w = inv.getArgument(0);
            if (w.getId() == null) {
                w.setId(100L + saved.size());
                saved.add(w);
            }
            return w;
        });
        when(items.findByIdAndFactoryId(anyLong(), eq(F))).thenAnswer(inv -> saved.stream()
                .filter(w -> w.getId().equals(inv.getArgument(0))).findFirst());
        when(items.findDistinctPermissionIntentKeys(F, Status.DELEGATED)).thenAnswer(inv -> saved.stream()
                .filter(w -> w.getStatus() == Status.DELEGATED).map(DigitalCrewPreviewUnsupportedRefusalMvcContractTest::key)
                .distinct().toList());
        when(items.findInboxPage(eq(F), eq(Status.DELEGATED), anyCollection(), any())).thenAnswer(inv -> {
            Collection<String> keys = inv.getArgument(2);
            return new PageImpl<>(saved.stream().filter(w -> w.getStatus() == Status.DELEGATED)
                    .filter(w -> keys.contains(key(w))).toList());
        });

        com.cretas.aims.ai.tool.ToolRbacEnforcer enforcer = new com.cretas.aims.ai.tool.ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", rbac);
        ToolPermissionChain chain = new ToolPermissionChain(
                enforcer, new com.cretas.aims.service.intent.FrontlineAiWriteGrantService(
                        mock(com.cretas.aims.repository.config.AiFrontlineIntentGrantRepository.class), writeGuard,
                        mock(com.cretas.aims.service.intent.IntentConfigManagementService.class),
                        mock(ToolRegistry.class)));
        executionGate = new DigitalCrewExecutionGate(intentConfigs, registry, chain);
        ReflectionTestUtils.setField(executionGate, "factoryConfig", config);
        when(config.isModuleEnabled(F, "finance_ar")).thenReturn(true);

        DigitalCrewService service = new DigitalCrewService(items, mock(DigitalCrewMemberSettingRepository.class),
                mock(DigitalCrewRoleMappingRepository.class), mock(DigitalCrewSettingLogRepository.class), locks, users,
                permissions, intents, intentConfigs, mock(PreviewTokenService.class),
                mock(FactoryCapabilityPackSelector.class), mock(FactoryBusinessTypeResolver.class), executionGate,
                mock(PlatformTransactionManager.class));
        mvc = MockMvcBuilders.standaloneSetup(new DigitalCrewController(service))
                .addInterceptors(new PermissionInterceptor(permissions, users, new ObjectMapper()))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        user.setId(USER);
        user.setFactoryId(F);
        user.setUsername("u" + USER);
        user.setRoleCode(ROLE);
        when(users.findById(USER)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(USER, F)).thenReturn(Optional.of(user));
    }

    private static String key(DigitalCrewWorkItem w) {
        return w.getRequiredPermission() + "|" + w.getIntentCode();
    }

    private void intent(String code, String name, String tool) {
        assertThat(migrated.get(code)).as("迁移层登记了 %s 的写权限码", code).isNotBlank();
        AIIntentConfig cfg = AIIntentConfig.builder().intentCode(code).intentName(name).toolName(tool)
                .intentCategory("DATA_OPERATION").sensitivityLevel("MEDIUM").isActive(true)
                .requiredPermission(migrated.get(code)).build();
        when(intentConfigs.getIntentByCode(F, code)).thenReturn(Optional.of(cfg));
    }

    private boolean previewSupported(String code) {
        return executionGate.supportsWritePreview(intentConfigs.getIntentByCode(F, code).orElseThrow());
    }

    private ResultActions ask(String member, String text) throws Exception {
        return mvc.perform(post("/api/mobile/" + F + "/digital-crew/members/" + member + "/ask")
                .contentType(MediaType.APPLICATION_JSON)
                .content(new ObjectMapper().writeValueAsString(Map.of("text", text)))
                .requestAttr("userId", USER)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                        new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, user.getRoleCode())));
    }

    private ResultActions inbox() throws Exception {
        return mvc.perform(get("/api/mobile/" + F + "/digital-crew/inbox")
                .requestAttr("userId", USER)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                        new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, ROLE)));
    }

    private void noBusinessWrite() {
        verify(intents, never()).preview(any(), any(), anyLong(), anyString());
        verify(intents, never()).confirm(any(), any(), anyLong(), anyString());
        verify(intents, never()).execute(eq(F), argThat(r -> !"READ".equals(r.getMode())), anyLong(), anyString());
    }

    /** ① 非文员成员 (仓管 / 计划员 / 质检员) 名下没有安全预览的写操作: 拒收、不交办, 去处是该成员对应的工作台。 */
    @ParameterizedTest(name = "{0} / {1} -> {3}")
    @CsvSource({
            "keeper,    把 20 箱牛腱从一号库调到二号库, TRANSFER_CREATE,       仓管员工作台, 数字仓管",
            "planner,   三号线明天的计划改成 800 公斤,  PLAN_UPDATE,           生产经理工作台, 数字计划员",
            "inspector, 这批不合格的退给供应商,         QUALITY_RETURN_CREATE, 质检主管工作台, 数字质检员",
    })
    void nonClerkMembersRefuseWritesWithoutSafePreview(String member, String text, String code, String destination,
                                                       String memberName) throws Exception {
        assertThat(previewSupported(code)).as("仪器: %s 的真工具没有安全预览", code).isFalse();
        ask(member, text)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("REFUSED"))
                .andExpect(jsonPath("$.data.status").value("PREVIEW_UNSUPPORTED"))
                .andExpect(jsonPath("$.data.intentCode").value(code))
                .andExpect(jsonPath("$.data.text", containsString(memberName)))
                .andExpect(jsonPath("$.data.text", containsString("「" + destination + "」")))
                .andExpect(jsonPath("$.data.text", not(containsString("销售老板工作台"))))
                .andExpect(jsonPath("$.data.item").doesNotExist());
        assertThat(saved).as("拒收 = 没有交办任何事项").isEmpty();
        noBusinessWrite();
    }

    /** 财务单码收款不归销售文员办理。财务岗位可交办，仍无业务写入。 */
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"sales_manager", "finance_manager"})
    void clerkRedirectsPaymentToAccountantForPreview(String role) throws Exception {
        user.setRoleCode(role);
        assertThat(permissions.hasAnyPermission(user, PaymentWritePermission.REGISTER.toArray(String[]::new))).isTrue();
        assertThat(previewSupported("FINANCE_PAYMENT_RECORD")).isTrue();
        ask("clerk", "登记客户张三付款 5000")
                .andExpect(jsonPath("$.data.kind").value("OUT_OF_SCOPE"))
                .andExpect(jsonPath("$.data.ownerKey").value("accountant"))
                .andExpect(jsonPath("$.data.text", containsString("数字成本会计")));
        assertThat(saved).isEmpty();
        noBusinessWrite();
        ask("accountant", "登记客户张三付款 5000")
                .andExpect(jsonPath("$.data.kind").value("DELEGATED"))
                .andExpect(jsonPath("$.data.status").value("READ_MODE_WRITE_BLOCKED"))
                .andExpect(jsonPath("$.data.item.module").value("finance"))
                .andExpect(jsonPath("$.data.item.status").value("DELEGATED"))
                .andExpect(jsonPath("$.data.item.canConfirm").value(true));
        assertThat(saved).hasSize(1);
        noBusinessWrite();
    }

    @Test
    void warehouseManagerCanDelegateButCannotPreviewPayment() throws Exception {
        assertThat(permissions.hasAnyPermission(user, PaymentWritePermission.REGISTER.toArray(String[]::new))).isFalse();
        ask("clerk", "登记客户张三付款 5000")
                .andExpect(jsonPath("$.data.kind").value("OUT_OF_SCOPE"))
                .andExpect(jsonPath("$.data.ownerKey").value("accountant"));
        assertThat(saved).isEmpty();
        ask("accountant", "登记客户张三付款 5000")
                .andExpect(jsonPath("$.data.kind").value("DELEGATED"))
                .andExpect(jsonPath("$.data.status").value("NO_PERMISSION"))
                .andExpect(jsonPath("$.data.item.canConfirm").value(false));
        assertThat(saved).hasSize(1);
        mvc.perform(post("/api/mobile/" + F + "/digital-crew/items/{id}/preview", saved.get(0).getId())
                .requestAttr("userId", USER)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                        new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, ROLE)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message", containsString("登记收付款")));
        noBusinessWrite();
    }

    @Test
    void clerkRefusesPaymentWhenReceivablesDisabled() throws Exception {
        user.setRoleCode("sales_manager");
        when(config.isModuleEnabled(F, "finance_ar")).thenReturn(false);
        ask("clerk", "登记客户张三付款 5000")
                .andExpect(jsonPath("$.data.kind").value("REFUSED"))
                .andExpect(jsonPath("$.data.status").value("NO_PERMISSION"))
                .andExpect(jsonPath("$.data.text", containsString("模块 finance_ar 未启用")))
                .andExpect(jsonPath("$.data.item").doesNotExist());
        assertThat(saved).isEmpty();
        noBusinessWrite();
    }

    /** 阳性对照: 有安全预览的写操作 (收货确认入库) 照常交办, 拒收没有把能办的也拦掉。 */
    @Test
    void writeWithSafePreviewIsStillDelegated() throws Exception {
        assertThat(previewSupported("RECEIVE_CONFIRM_CREATE")).as("仪器: 收货确认入库有安全预览").isTrue();
        ask("keeper", "今天到的 500kg 牛肉前腱子入原料仓")
                .andExpect(jsonPath("$.data.kind").value("DELEGATED"))
                .andExpect(jsonPath("$.data.item.status").value("DELEGATED"));
        assertThat(saved).hasSize(1);
        noBusinessWrite();
    }

    private DigitalCrewWorkItem legacyDelegated(String member, String code, String module, String input) {
        DigitalCrewWorkItem w = new DigitalCrewWorkItem();
        w.setId(500L + saved.size());
        w.setFactoryId(F);
        w.setMemberKey(member);
        w.setIntentCode(code);
        w.setIntentName(intentConfigs.getIntentByCode(F, code).orElseThrow().getIntentName());
        w.setTitle(code);
        w.setUserInput(input);
        w.setRequiredPermission(migrated.get(code));
        w.setModule(module);
        w.setStatus(Status.DELEGATED);
        w.setQuotaCost(0);
        w.setCreatedByUserId(USER);
        w.setCreatedByName("u" + USER);
        saved.add(w);
        return w;
    }

    /**
     * ③ 修复前已交办、工具没有安全预览的旧事项: 读「等我确认」时收口为不办 (不扣额度、写原因、去处), 不进收件箱;
     * 有安全预览的照旧留在已交办 (阴性对照)。再读一次不再改动 (幂等)。全程没有业务写。
     */
    @Test
    void legacyDelegatedItemsWithoutSafePreviewAreRetiredOnRead() throws Exception {
        DigitalCrewWorkItem stuck = legacyDelegated("keeper", "TRANSFER_CREATE", "inventory", "调拨 20 箱");
        DigitalCrewWorkItem stuckPlan = legacyDelegated("planner", "PLAN_UPDATE", "production", "改计划");
        DigitalCrewWorkItem fine = legacyDelegated("keeper", "RECEIVE_CONFIRM_CREATE", "warehouse", "入原料仓");

        inbox().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mine[*].id", not(org.hamcrest.Matchers.hasItem(stuck.getId().intValue()))));

        assertThat(stuck.getStatus()).isEqualTo(Status.NOT_DONE);
        assertThat(stuck.getResultStatus()).isEqualTo("RETIRED_PREVIEW_UNSUPPORTED");
        assertThat(stuck.getQuotaCost()).isZero();
        assertThat(stuck.getResolvedAt()).isNotNull();
        assertThat(stuck.getResultNote()).contains("数字仓管").contains("「仓管员工作台」").contains("没有执行任何写操作");
        assertThat(stuckPlan.getStatus()).isEqualTo(Status.NOT_DONE);
        assertThat(stuckPlan.getResultNote()).contains("「生产经理工作台」");
        assertThat(fine.getStatus()).as("有安全预览的不收口").isEqualTo(Status.DELEGATED);
        assertThat(fine.getResultStatus()).isNull();

        clearInvocations(items);
        inbox().andExpect(status().isOk());
        verify(items, never()).saveAndFlush(any(DigitalCrewWorkItem.class));
        assertThat(fine.getStatus()).isEqualTo(Status.DELEGATED);
        noBusinessWrite();
    }

    /** B668 N2: 意图绑的工具没注册 (配置缺失) = 「不确定」, 旧事项不收口 (收口不可撤)。 */
    @Test
    void legacyItemWhoseToolIsNotRegisteredIsNotRetired() throws Exception {
        intent("TRANSFER_CREATE", "调拨", "tool_not_registered_b668");
        assertThat(executionGate.knownWriteWithoutPreview(intentConfigs.getIntentByCode(F, "TRANSFER_CREATE").orElseThrow()))
                .as("仪器: 未注册工具不算确定无预览").isFalse();
        DigitalCrewWorkItem unknown = legacyDelegated("keeper", "TRANSFER_CREATE", "inventory", "调拨 20 箱");

        inbox().andExpect(status().isOk());

        assertThat(unknown.getStatus()).isEqualTo(Status.DELEGATED);
        assertThat(unknown.getResultStatus()).isNull();
        verify(items, never()).saveAndFlush(any(DigitalCrewWorkItem.class));
    }
}
