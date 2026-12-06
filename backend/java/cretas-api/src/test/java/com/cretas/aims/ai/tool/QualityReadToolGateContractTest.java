package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.tool.impl.dataop.ApprovalRecordQueryTool;
import com.cretas.aims.ai.tool.impl.quality.*;
import com.cretas.aims.ai.tool.impl.workdesk.QualityCheckSummaryTool;
import com.cretas.aims.ai.tool.impl.workdesk.ReleaseDecisionTool;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.QualityReadAccess;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.cretas.aims.service.execution.TrustedExecutionContext;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * SEC-QUALITY-READS-REST-1206: the eight AI tools that read quality-inspection-derived data use the same
 * quality read pair as the App's quality reads (QualityReadAccess), judged by the real ToolRbacEnforcer /
 * ToolRbacGuard / PermissionServiceImpl chain ("AI 能做的 = App 里本来就能做的").
 */
class QualityReadToolGateContractTest {

    private static final List<ToolExecutor> TOOLS = List.of(new ApprovalRecordQueryTool(), new QualityCheckExecuteTool(),
            new QualityCheckQueryTool(), new QualityDispositionEvaluateTool(), new QualityRecordQueryTool(),
            new QualityStatsQueryTool(), new QualityCheckSummaryTool(), new ReleaseDecisionTool());
    /** Read-only tools: the full chain (front-line write grants included) must admit quality_inspector. */
    private static final Set<String> READ_TOOLS = Set.of("quality_record_query", "quality_stats_query",
            "quality_check_query", "quality_check_summary");
    /** Quality write tools: quality:read_write only (QualityReadAccess.WRITE_PERMISSIONS). */
    private static final Set<String> WRITE_TOOLS = Set.of("quality_check_execute", "release_decision");

    private final UserRepository users = mock(UserRepository.class);
    private ToolRbacEnforcer enforcer;
    private ToolPermissionChain chain;

    @BeforeEach
    void setup() {
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        chain = new ToolPermissionChain(enforcer, new FrontlineAiWriteGrantService(
                mock(com.cretas.aims.repository.config.AiFrontlineIntentGrantRepository.class),
                new WriteGuardService(), mock(com.cretas.aims.service.intent.IntentConfigManagementService.class),
                mock(ToolRegistry.class)));
    }

    private Map<String, Object> principal(long id, String role) {
        User u = new User();
        u.setId(id);
        u.setFactoryId("F006");
        u.setRoleCode(role);
        u.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(u));
        when(users.findByIdAndFactoryId(id, "F006")).thenReturn(Optional.of(u));
        Map<String, Object> context = new HashMap<>();
        TrustedExecutionContext.enforcePrincipal(context, "F006", id, role);
        return context;
    }

    @Test
    void everyToolDeclaresExactlyTheSharedPair() {
        assertThat(QualityReadAccess.PERMISSIONS).containsExactlyInAnyOrder("quality:read", "quality:read_write");
        assertThat(QualityReadAccess.WRITE_PERMISSIONS).containsExactly("quality:read_write");
        Set<String> names = new TreeSet<>();
        for (ToolExecutor tool : TOOLS) {
            names.add(tool.getToolName());
            Set<String> expected = WRITE_TOOLS.contains(tool.getToolName())
                    ? QualityReadAccess.WRITE_PERMISSIONS : QualityReadAccess.PERMISSIONS;
            assertThat(tool.getRequiredPermissions()).as(tool.getToolName()).isEqualTo(expected);
            assertThat(enforcer.resolveRequiredPermissions(tool)).as(tool.getToolName()).isEqualTo(expected);
            assertThat(tool.getAlsoRequiredPermissions()).as(tool.getToolName()).isEmpty();
        }
        assertThat(names).containsExactlyInAnyOrder("approval_record_query", "quality_check_execute",
                "quality_check_query", "quality_disposition_evaluate", "quality_record_query", "quality_stats_query",
                "quality_check_summary", "release_decision");
    }

    @Test
    void realRbacChainRefusesRolesWithoutQualityReadAndAdmitsQualityRoles() {
        int checked = 0;
        for (ToolExecutor tool : TOOLS) {
            for (String refused : List.of("operator", "warehouse_worker", "sales_manager")) {
                ToolRbacEnforcer.Decision decision = enforcer.check(tool, principal(301L + checked, refused));
                assertThat(decision.isAllowed()).as("%s / %s", tool.getToolName(), refused).isFalse();
                // zh-CN guard.toolPermissionDeniedNamed: 您当前的角色（{role}）没有权限使用「{action}」。
                assertThat(decision.getMessage()).as("%s / %s", tool.getToolName(), refused)
                        .contains("您当前的角色").contains("没有权限使用");
                assertThat(chain.denyReason(tool, "F006", refused, null, principal(401L + checked, refused)))
                        .as("chain %s / %s", tool.getToolName(), refused).isPresent();
            }
            for (String allowed : List.of("quality_inspector", "quality_manager")) {
                assertThat(enforcer.check(tool, principal(501L + checked, allowed)).isAllowed())
                        .as("%s / %s", tool.getToolName(), allowed).isTrue();
            }
            // Read-only quality roles (quality = read in the default matrix): refused by the two write tools,
            // admitted by every read tool (negative / positive control of the write tightening).
            for (String readOnly : List.of("production_manager", "viewer")) {
                ToolRbacEnforcer.Decision decision = enforcer.check(tool, principal(701L + checked, readOnly));
                assertThat(decision.isAllowed()).as("%s / %s", tool.getToolName(), readOnly)
                        .isEqualTo(!WRITE_TOOLS.contains(tool.getToolName()));
                if (!decision.isAllowed()) {
                    assertThat(decision.getMessage()).contains("您当前的角色").contains("没有权限使用");
                }
            }
            if (READ_TOOLS.contains(tool.getToolName())) {
                assertThat(chain.denyReason(tool, "F006", "quality_inspector", null, principal(601L + checked, "quality_inspector")))
                        .as("chain %s / quality_inspector", tool.getToolName()).isEmpty();
            }
            checked++;
        }
        assertThat(checked).isEqualTo(8);
    }
}
