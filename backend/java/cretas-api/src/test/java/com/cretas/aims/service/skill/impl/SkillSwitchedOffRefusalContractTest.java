package com.cretas.aims.service.skill.impl;

import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.ai.tool.gateway.ToolRuntimeRegistry;
import com.cretas.aims.dto.skill.SkillContext;
import com.cretas.aims.dto.skill.SkillDefinition;
import com.cretas.aims.dto.skill.SkillResult;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B108 (PR-3 之后的小单): 工厂在「功能配置」里关掉 Skill 用到的工具时的拒绝。
 *
 * <p>守两件事, 都走真实入口 {@link SkillExecutorImpl#execute}:
 * <ul>
 *   <li>准入不放松: 被关的工具哪怕只是 DAG 节点的备用工具, 整项 Skill 仍被拒、主工具一次都不跑
 *       (#1769 终审第 1 条 —— 预检放行的 Skill 执行期不许因工具被关而失败)。</li>
 *   <li>回复说对原因: 原来一律回「你没有…所需的全部权限…请联系工厂管理员开通对应权限」,
 *       把「本厂关了这个功能」说成了「你的账号没权限」。现在只有被拒的工具全是开关关掉的才换说法;
 *       只要有一项是调用人权限问题, 仍回权限那句 (不借开关的说法掩盖权限拒绝)。</li>
 * </ul>
 */
class SkillSwitchedOffRefusalContractTest {
    private AuthenticatedActor.ActorScope caller;

    @org.junit.jupiter.api.AfterEach
    void closeCaller() {
        if (caller != null) caller.close();
    }

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        caller = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, FACTORY, "operator"));
    }

    private static final String FACTORY = "F006";
    private static final String SWITCH_WORDING = "功能配置";
    private static final String PERMISSION_WORDING = "无权直接查看";

    private final ObjectMapper mapper = new ObjectMapper();
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final ToolPermissionChain permissions = mock(ToolPermissionChain.class);
    private final SkillExecutorImpl executor = new SkillExecutorImpl(registry, mock(DashScopeClient.class), mapper);

    SkillSwitchedOffRefusalContractTest() {
        ReflectionTestUtils.setField(executor, "writeGuardService", new com.cretas.aims.ai.tool.WriteGuardService());
        ReflectionTestUtils.setField(executor, "toolPermissionChain", permissions);
        when(permissions.denyReason(any(), anyString(), anyString(), any(), any())).thenReturn(Optional.empty());
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
    }

    @AfterEach
    void shutdown() {
        executor.shutdown();
    }

    @Test
    void positiveControlDagSkillRunsItsPrimaryToolWhenEverythingIsSwitchedOn() {
        CountingTool primary = register(new CountingTool("b108_primary_read", mapper));
        register(new CountingTool("b108_fallback_read", mapper));

        SkillResult result = executor.execute(dagSkill(), context());

        assertThat(result.isSuccess()).as(result.getMessage()).isTrue();
        assertThat(result.isPermissionDenied()).isFalse();
        assertThat(primary.calls.get()).as("对照: 开着时主工具真的跑了, 下面的 0 次才有意义").isEqualTo(1);
    }

    @Test
    void switchedOffDagFallbackToolStillRefusesTheWholeSkillAndSaysTheFeatureIsOff() {
        CountingTool primary = register(new CountingTool("b108_primary_read", mapper));
        CountingTool fallback = register(new CountingTool("b108_fallback_read", mapper));
        when(registry.isToolEnabledForFactory(FACTORY, "b108_fallback_read")).thenReturn(false);

        SkillResult result = executor.execute(dagSkill(), context());

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.isPermissionDenied()).as("仍按拒绝出口处理, 准入语义不变").isTrue();
        assertThat(primary.calls.get()).as("整项拒绝: 主工具也不跑").isZero();
        assertThat(fallback.calls.get()).isZero();
        assertThat(result.getMessage())
                .contains("B108 看板").contains(SWITCH_WORDING).contains("关闭").contains("未执行任何操作")
                .contains("不是你的账号权限问题")
                .doesNotContain(PERMISSION_WORDING)
                .as("不外露内部工具名").doesNotContain("b108_fallback_read").doesNotContain("b108_primary_read");
    }

    @Test
    void switchedOffDeclaredToolSaysTheFeatureIsOffNotThatTheCallerLacksPermission() {
        CountingTool only = register(new CountingTool("b108_only_read", mapper));
        when(registry.isToolEnabledForFactory(FACTORY, "b108_only_read")).thenReturn(false);

        SkillResult result = executor.execute(toolSkill(List.of("b108_only_read")), context());

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.isPermissionDenied()).isTrue();
        assertThat(only.calls.get()).isZero();
        assertThat(result.getMessage()).contains(SWITCH_WORDING).contains("1 项").doesNotContain(PERMISSION_WORDING);
    }

    @Test
    void callerWithoutPermissionStillGetsThePermissionRefusal() {
        // 阴性对照: 工具开着、是调用人没权限 ⇒ 仍回权限那句, 不许被换成「功能被关了」。
        CountingTool gated = register(new CountingTool("b108_gated_read", mapper));
        when(permissions.denyReason(eq(gated), anyString(), anyString(), any(), any()))
                .thenReturn(Optional.of("no permission"));

        SkillResult result = executor.execute(toolSkill(List.of("b108_gated_read")), context());

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.isPermissionDenied()).isTrue();
        assertThat(gated.calls.get()).isZero();
        assertThat(result.getMessage()).contains(PERMISSION_WORDING).doesNotContain(SWITCH_WORDING);
    }

    @Test
    void switchedOffToolNextToAPermissionDenialKeepsThePermissionRefusal() {
        // 一项被关 + 一项无权: 权限拒绝不能被开关的说法盖掉 (否则无权的人会以为找管理员开个开关就能看)。
        CountingTool off = register(new CountingTool("b108_off_read", mapper));
        CountingTool gated = register(new CountingTool("b108_gated_read", mapper));
        when(registry.isToolEnabledForFactory(FACTORY, "b108_off_read")).thenReturn(false);
        when(permissions.denyReason(eq(gated), anyString(), anyString(), any(), any()))
                .thenReturn(Optional.of("no permission"));

        SkillResult result = executor.execute(toolSkill(List.of("b108_off_read", "b108_gated_read")), context());

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.isPermissionDenied()).isTrue();
        assertThat(off.calls.get()).isZero();
        assertThat(gated.calls.get()).isZero();
        assertThat(result.getMessage()).contains(PERMISSION_WORDING).contains("2 项").doesNotContain(SWITCH_WORDING);
        assertThat(result.getMessage()).contains("1 项数据你在系统里无权直接查看");
    }

    @Test
    void disabledToolStillChecksCallerPermission() {
        CountingTool tool = register(new CountingTool("b108_private_read", mapper));
        when(permissions.denyReason(eq(tool), anyString(), anyString(), any(), any()))
                .thenReturn(Optional.of("no permission"));
        assertPrivateRefusal(tool);
        verify(permissions).denyReason(eq(tool), eq(FACTORY), eq("operator"), any(), any());
    }

    @Test
    void disabledGovernedToolStillChecksGatewayPermission() {
        CountingTool tool = register(new CountingTool("b108_governed_read", mapper));
        ToolRuntimeRegistry runtime = mock(ToolRuntimeRegistry.class);
        when(runtime.isGoverned(tool.getToolName())).thenReturn(true);
        ToolPrincipalPolicy policy = mock(ToolPrincipalPolicy.class);
        when(policy.rehydrate(any())).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(executor, "toolRuntimeRegistry", runtime);
        ReflectionTestUtils.setField(executor, "toolPrincipalFactory", mock(AuthenticatedToolPrincipalFactory.class));
        ReflectionTestUtils.setField(executor, "toolPrincipalPolicy", policy);
        assertPrivateRefusal(tool);
        verify(policy).rehydrate(any());
    }

    private void assertPrivateRefusal(CountingTool tool) {
        when(registry.isToolEnabledForFactory(FACTORY, tool.getToolName())).thenReturn(false);
        SkillResult result = executor.execute(toolSkill(List.of(tool.getToolName())), context());
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.isPermissionDenied()).isTrue();
        assertThat(result.getMessage()).contains(PERMISSION_WORDING)
                .doesNotContain(SWITCH_WORDING, "不是你的账号权限问题", "关闭", tool.getToolName());
        assertThat(tool.calls.get()).isZero();
    }

    private static SkillDefinition dagSkill() {
        return SkillDefinition.builder().name("b108-board").displayName("B108 看板").enabled(true)
                .contextNeeded(List.of("factoryId", "userId"))
                .executionGraph(List.of(SkillDefinition.ExecutionNode.builder()
                        .id("n1").toolName("b108_primary_read").fallbackTool("b108_fallback_read").build()))
                .build();
    }

    private static SkillDefinition toolSkill(List<String> tools) {
        return SkillDefinition.builder().name("b108-tools").displayName("B108 查询").enabled(true).tools(tools)
                .contextNeeded(List.of("factoryId", "userId")).build();
    }

    private static SkillContext context() {
        return SkillContext.builder().factoryId(FACTORY).userId("42").userRole("operator")
                .userQuery("查询").extractedParams(Map.of()).build();
    }

    private <T extends ToolExecutor> T register(T tool) {
        when(registry.hasExecutor(tool.getToolName())).thenReturn(true);
        when(registry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        return tool;
    }

    private static final class CountingTool extends AbstractBusinessTool {
        private final String name;
        private final AtomicInteger calls = new AtomicInteger();

        private CountingTool(String name, ObjectMapper mapper) {
            this.name = name;
            this.objectMapper = mapper;
        }

        @Override
        public String getToolName() { return name; }

        @Override
        public String getDescription() { return "B108 test tool"; }

        @Override
        public Map<String, Object> getParametersSchema() {
            return Map.of("type", "object", "properties", Map.of(), "required", List.of());
        }

        @Override
        protected List<String> getRequiredParameters() { return List.of(); }

        @Override
        protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params,
                                                Map<String, Object> context) {
            return Map.of("ok", true);
        }

        @Override
        public String execute(ToolCall toolCall, Map<String, Object> context) {
            calls.incrementAndGet();
            return "{\"success\":true,\"data\":{\"ok\":true}}";
        }

        @Override
        public AccessMode getAccessMode() { return AccessMode.READ; }
    }
}
