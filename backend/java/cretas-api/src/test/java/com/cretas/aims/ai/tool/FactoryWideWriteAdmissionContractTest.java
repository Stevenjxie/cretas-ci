package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.finance.VoucherBatchGenerateTool;
import com.cretas.aims.ai.tool.impl.workdesk.PeriodConfirmCloseTool;
import com.cretas.aims.ai.tool.impl.workdesk.PeriodReopenTool;
import com.cretas.aims.ai.tool.impl.workdesk.PeriodRequestCloseTool;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.execution.ToolDispatchService;
import com.cretas.aims.service.execution.TrustedExecutionContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B279: 声明为「全厂写」的工具须全工厂数据范围, 执行与预览同一个判定。
 * 真库上的范围读数与对话入口见 {@code FinanceStatementChatRowScopePostgresContractTest}。
 */
@DisplayName("全厂写工具: 没有全工厂数据范围的账号不能执行也不能预览")
class FactoryWideWriteAdmissionContractTest {

    private static final String FACTORY = "F006";
    private static final long ID = 31L;
    private static final String ROLE = "finance_manager";
    private static final AuthenticatedActor CLERK =
            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, ID, FACTORY, ROLE);
    private static final Map<String, Object> CTX = TrustedExecutionContext.principal(FACTORY, ID, ROLE);

    private final List<ToolExecutor> factoryWide =
            List.of(new PeriodRequestCloseTool(), new PeriodConfirmCloseTool(), new PeriodReopenTool(),
                    new VoucherBatchGenerateTool());
    private BusinessRowScope scope;
    private PermissionService permissions;
    private ToolRbacEnforcer enforcer;

    @BeforeEach
    void setUp() {
        User user = new User();
        user.setId(ID);
        user.setFactoryId(FACTORY);
        user.setRoleCode(ROLE);
        UserRepository users = mock(UserRepository.class);
        when(users.findById(ID)).thenReturn(Optional.of(user));
        permissions = mock(PermissionService.class);
        when(permissions.hasAnyPermission(any(User.class), any(String[].class))).thenReturn(true);
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        scope = mock(BusinessRowScope.class);
        enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        ReflectionTestUtils.setField(enforcer, "businessRowScope", scope);
    }

    @Test
    @DisplayName("范围受限: 有财务权限也拒执行与预览, 文案说清缺的是数据范围")
    void restrictedScopeIsRefused() {
        when(scope.creatorIdsForSubject(FACTORY, CLERK)).thenReturn(List.of(ID));
        for (ToolExecutor tool : factoryWide) {
            assertRefused(tool);
            assertThat(enforcer.check(tool, CTX).getMessage()).contains("全工厂数据范围").contains("未执行");
            assertThat(enforcer.denyMessage(tool, CTX)).contains("全工厂数据范围");
        }
        // 范围里一个人都没有也是受限, 不是全厂 (Mockito 对 List 的默认返回也是空表)
        when(scope.creatorIdsForSubject(FACTORY, CLERK)).thenReturn(List.of());
        factoryWide.forEach(this::assertRefused);
    }

    @Test
    void dispatchRefusesPreviewBeforeToolInvocationForRestrictedScope() throws Exception {
        when(scope.creatorIdsForSubject(FACTORY, CLERK)).thenReturn(List.of(ID));
        ToolExecutor tool = mock(ToolExecutor.class);
        when(tool.getToolName()).thenReturn("period_request_close");
        when(tool.isFactoryWideWrite()).thenReturn(true);
        ToolDispatchService dispatch = new ToolDispatchService(
                null, null, null, null, null, null, null, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", enforcer);
        AIIntentConfig intent = new AIIntentConfig();
        intent.setIntentCode("PERIOD_REQUEST_CLOSE");

        var response = dispatch.executeToolPreview(tool, FACTORY, new IntentExecuteRequest(), intent, ID, ROLE);
        assertThat(response.getStatus()).isEqualTo("PERMISSION_DENIED");
        assertThat(response.getMessage()).contains("全工厂数据范围");
        verify(tool, never()).preview(any(), any());
    }

    @Test
    @DisplayName("阴性对照: 全工厂范围照旧放行; 没有财务权限仍由权限门拒执行")
    void wholeFactoryScopeIsUnchanged() {
        when(scope.creatorIdsForSubject(FACTORY, CLERK)).thenReturn(null);
        for (ToolExecutor tool : factoryWide) {
            assertThat(check(tool)).as(tool.getToolName()).isTrue();
            assertThat(preview(tool)).as(tool.getToolName()).isTrue();
        }
        when(permissions.hasAnyPermission(any(User.class), any(String[].class))).thenReturn(false);
        for (ToolExecutor tool : factoryWide) {
            assertThat(check(tool)).as(tool.getToolName()).isFalse();
            assertThat(enforcer.check(tool, CTX).getMessage()).doesNotContain("全工厂数据范围");
        }
    }

    @Test
    @DisplayName("范围读不出来 / 判定组件缺失 / 没有主体: 一律拒")
    void unprovableScopeIsRefused() {
        doThrow(new BusinessException(503, "无法读取")).when(scope).creatorIdsForSubject(FACTORY, CLERK);
        factoryWide.forEach(this::assertRefused);

        ReflectionTestUtils.setField(enforcer, "businessRowScope", null);
        factoryWide.forEach(this::assertRefused);

        // 范围组件对谁都答全厂时, 没有主体也要拒
        BusinessRowScope everyone = mock(BusinessRowScope.class);
        when(everyone.creatorIdsForSubject(any(), any())).thenReturn(null);
        ReflectionTestUtils.setField(enforcer, "businessRowScope", everyone);
        for (ToolExecutor tool : factoryWide) {
            assertThat(preview(tool)).as("对照").isTrue();
            assertThat(enforcer.checkFactoryWideWrite(tool, null).isAllowed()).isFalse();
            assertThat(enforcer.checkFactoryWideWrite(tool, Map.of("factoryId", FACTORY)).isAllowed()).isFalse();
            assertThat(enforcer.checkFactoryWideWrite(tool, Map.of("factoryId", FACTORY, "userId", ID)).isAllowed())
                    .isFalse();
        }
    }

    @Test
    @DisplayName("默认不是全厂写: 同一权限的其它工具不查范围, 受限账号照旧可用")
    void otherToolsAreNotAffected() {
        ToolExecutor ordinary = new ToolExecutor() {
            @Override public String getToolName() { return "ordinary_finance_write_probe"; }
            @Override public String getDescription() { return "probe"; }
            @Override public Map<String, Object> getParametersSchema() { return Map.of(); }
            @Override public Set<String> getRequiredPermissions() { return Set.of("finance:read_write"); }
            @Override public String execute(ToolCall call, Map<String, Object> ctx) { return "{}"; }
        };
        when(scope.creatorIdsForSubject(FACTORY, CLERK)).thenReturn(List.of(ID));
        assertThat(check(ordinary)).isTrue();
        assertThat(preview(ordinary)).isTrue();
        verify(scope, never()).creatorIdsForSubject(any(), any());
    }

    @Test
    @DisplayName("平台超管不具有 AI 工具的工厂权限，全厂写执行和预览均拒绝")
    void platformAdminIsJudgedAsPlatform() {
        AuthenticatedActor platform =
                new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, ID, null, "super_admin");
        when(scope.creatorIdsForSubject(FACTORY, CLERK)).thenReturn(List.of(ID));
        Map<String, Object> ctx = TrustedExecutionContext.principal(FACTORY, ID, "super_admin");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(platform)) {
            for (ToolExecutor tool : factoryWide) {
                assertThat(enforcer.check(tool, ctx).isAllowed()).as(tool.getToolName()).isFalse();
                assertThat(enforcer.checkFactoryWideWrite(tool, ctx).isAllowed()).as(tool.getToolName()).isFalse();
            }
        }
        factoryWide.forEach(this::assertRefused);
    }

    /** 源码清单: 新增声明要在这里登记, 误删声明当场红。 */
    @Test
    @DisplayName("全厂写清单包含期间状态变更和批量生成凭证")
    void declaredFactoryWideWriteTools() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(ToolExecutor.class));
        Set<String> declared = new TreeSet<>();
        int scanned = 0;
        for (var candidate : scanner.findCandidateComponents("com.cretas.aims.ai.tool.impl")) {
            Class<?> type = Class.forName(candidate.getBeanClassName());
            scanned++;
            if (type.getMethod("isFactoryWideWrite").getDeclaringClass() != ToolExecutor.class) {
                declared.add(type.getSimpleName());
            }
        }
        assertThat(scanned).as("阳性对照: 真的扫到了工具").isGreaterThan(100);
        assertThat(declared).containsExactly("PeriodConfirmCloseTool", "PeriodReopenTool", "PeriodRequestCloseTool",
                "VoucherBatchGenerateTool");
        assertThat(factoryWide).allMatch(ToolExecutor::isFactoryWideWrite);
    }

    private void assertRefused(ToolExecutor tool) {
        assertThat(check(tool)).as(tool.getToolName() + " 执行").isFalse();
        assertThat(preview(tool)).as(tool.getToolName() + " 预览").isFalse();
    }

    private boolean check(ToolExecutor tool) {
        return enforcer.check(tool, CTX).isAllowed();
    }

    private boolean preview(ToolExecutor tool) {
        return enforcer.checkFactoryWideWrite(tool, CTX).isAllowed();
    }
}
