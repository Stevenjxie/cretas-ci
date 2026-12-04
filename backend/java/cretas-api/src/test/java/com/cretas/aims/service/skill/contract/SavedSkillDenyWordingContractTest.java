package com.cretas.aims.service.skill.contract;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.dto.skill.SkillDefinition;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.skill.SkillExecutor;
import com.cretas.aims.service.skill.SkillRegistry;
import com.cretas.aims.service.skill.SkillRouterService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SSE-DENY-WORDING-1203-r2: 已注册 Skill 被拒 (403) 时给人看的话按 Skill 的<b>有效</b>访问模式说 ——
 * {@code max(显式声明, 编排的全部 Tool)}, 与写闸 {@link com.cretas.aims.ai.tool.ToolAccessModes#resolveSkill} 同一判定。
 *
 * <p>回归点: 1203 首版只看显式声明 ({@code !"READ".equals(accessMode)}), 没声明的只读 Skill
 * (登记 inventory:read、编排只读 Tool) 被说成「你没有执行此操作的权限」。三种都钉: 没声明+只读 Tool ⇒ 查看;
 * 没声明+写 Tool ⇒ 执行; 声明 READ 但编排写 Tool ⇒ 仍是执行 (声明只能抬高不能压低)。都不露权限码、拒绝都在执行前。
 */
class SavedSkillDenyWordingContractTest {

    private static final String CODE_PATTERN = "[a-z_]+:(read|write|read_write)\\b";

    private final SkillRegistry skillRegistry = mock(SkillRegistry.class);
    private final ToolRbacGuard rbacGuard = mock(ToolRbacGuard.class);
    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);
    private final SkillExecutor skillExecutor = mock(SkillExecutor.class);
    private final SavedSkillService service = new SavedSkillService(mock(SkillRunStore.class),
            mock(SkillParameterContractValidator.class), skillExecutor, new ObjectMapper(),
            mock(SkillRouterService.class), skillRegistry, rbacGuard, toolRegistry);

    private void tool(String name, ToolExecutor.AccessMode mode) {
        ToolExecutor t = mock(ToolExecutor.class);
        when(t.getToolName()).thenReturn(name);
        when(t.getAccessMode()).thenReturn(mode);
        when(toolRegistry.getExecutor(name)).thenReturn(Optional.of(t));
    }

    private BusinessException deniedRun(String declaredMode, String toolName, String required) {
        SkillDefinition skill = SkillDefinition.builder().name("guarded").displayName("受限原料")
                .tools(List.of(toolName)).enabled(true).accessMode(declaredMode).requiredPermission(required).build();
        when(skillRegistry.getSkill("guarded")).thenReturn(Optional.of(skill));
        when(rbacGuard.hasAnyPermission(anyMap(), any(String[].class))).thenReturn(false);
        BusinessException e = catchThrowableOfType(() -> service.runRegistered("F1", 7L, "sales_manager", "guarded",
                Map.of(), null, "s-1"), BusinessException.class);
        assertThat(e).as("没有权限必须被拒").isNotNull();
        assertThat(e.getCode()).isEqualTo(403);
        assertThat(e.getMessage()).doesNotContainPattern(CODE_PATTERN);
        assertThat(skill.getRequiredPermission()).as("登记的权限码没改").isEqualTo(required);
        verify(skillExecutor, never()).execute(any(), any());
        return e;
    }

    @Test
    void undeclaredSkillOverAReadOnlyToolIsDeniedWithTheQueryWording() {
        tool("material_expired_query", ToolExecutor.AccessMode.READ);
        assertThat(deniedRun(null, "material_expired_query", "inventory:read, warehouse:read").getMessage())
                .isEqualTo("你没有查看此数据的权限（受限原料）。如需开通请联系管理员。");
    }

    @Test
    void undeclaredSkillOverAWriteToolIsDeniedWithTheWriteWording() {
        tool("material_batch_consume", ToolExecutor.AccessMode.WRITE);
        assertThat(deniedRun(null, "material_batch_consume", "inventory:read_write").getMessage())
                .isEqualTo("你没有执行此操作的权限（受限原料）。如需开通请联系管理员。");
    }

    @Test
    void declaredReadCannotLowerASkillThatOrchestratesAWriteTool() {
        tool("material_batch_consume", ToolExecutor.AccessMode.WRITE);
        assertThat(deniedRun("READ", "material_batch_consume", "inventory:read").getMessage())
                .isEqualTo("你没有执行此操作的权限（受限原料）。如需开通请联系管理员。");
    }

    /** 编排的 Tool 在注册表里找不到 (getExecutor 为空) ⇒ 无从证明只读, 按写说 —— 与写闸同一 fail-closed 判定。 */
    @Test
    void undeclaredSkillOverAnUnresolvableToolIsDeniedWithTheWriteWording() {
        when(toolRegistry.getExecutor("tool_not_registered")).thenReturn(Optional.empty());
        String msg = deniedRun(null, "tool_not_registered", "inventory:read").getMessage();
        assertThat(msg).contains("你没有执行此操作的权限")
                .isEqualTo("你没有执行此操作的权限（受限原料）。如需开通请联系管理员。");
        verify(toolRegistry).getExecutor("tool_not_registered");
    }
}
