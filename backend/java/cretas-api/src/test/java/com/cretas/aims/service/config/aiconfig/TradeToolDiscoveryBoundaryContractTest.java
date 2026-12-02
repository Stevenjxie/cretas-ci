package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.gateway.ExecutionPrincipal;
import com.cretas.aims.ai.tool.gateway.PrincipalType;
import com.cretas.aims.ai.tool.gateway.ToolExecutionCommand;
import com.cretas.aims.ai.tool.gateway.ToolExecutionMode;
import com.cretas.aims.ai.tool.gateway.ToolExecutionSource;
import com.cretas.aims.ai.tool.gateway.ToolRuntimeRegistry;
import com.cretas.aims.ai.tool.impl.config.FactoryTradeCaliberConfigTool;
import com.cretas.aims.ai.tool.impl.governance.SkillComposeTool;
import com.cretas.aims.entity.smartbi.SmartBiSkill;
import com.cretas.aims.repository.calibration.ToolCallRecordRepository;
import com.cretas.aims.repository.config.FactoryToolConfigRepository;
import com.cretas.aims.repository.smartbi.SmartBiSkillRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.ToolRouterService.SelectedTools.SelectedTool;
import com.cretas.aims.service.ToolRouterService.ToolCandidate;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.governance.ToolAutoComposerService;
import com.cretas.aims.service.governance.ToolHealthMonitor;
import com.cretas.aims.service.governance.ToolSimilarityService;
import com.cretas.aims.service.impl.ToolRouterServiceImpl;
import com.cretas.aims.service.skill.SkillRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigActivation.PROPERTY;
import static com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigService.NAME;
import static com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigService.VERSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TradeToolDiscoveryBoundaryContractTest {
    private static final String ORDINARY = "ordinary_inventory_query";
    private static final String TENANT = "TEST-TRADE";
    private final ObjectMapper mapper = new ObjectMapper();
    private final ToolRegistry registry = new ToolRegistry();
    private final ToolSimilarityService similarity = mock(ToolSimilarityService.class);
    private FactoryTradeCaliberConfigTool dedicated;
    private ToolExecutor ordinary;

    @BeforeEach
    void registerBothTools() {
        var environment = new MockEnvironment().withProperty(PROPERTY, "true");
        environment.setActiveProfiles("test");
        dedicated = new FactoryTradeCaliberConfigTool(null, environment);
        ordinary = mock(ToolExecutor.class);
        when(ordinary.isEnabled()).thenReturn(true);
        when(ordinary.getToolName()).thenReturn(ORDINARY);
        when(ordinary.getActionType()).thenReturn(ToolExecutor.ActionType.READ);
        when(ordinary.getRiskLevel()).thenReturn(ToolExecutor.RiskLevel.LOW);
        when(ordinary.getDomainTags()).thenReturn(Set.of("inventory"));
        ReflectionTestUtils.setField(registry, "toolExecutors", List.of(ordinary, dedicated));
        ReflectionTestUtils.setField(registry, "toolSimilarityService", similarity);
        registry.init();
    }

    @Test
    void realDynamicRouterKeepsOrdinarySelectionAndRejectsAnInjectedDedicatedName() throws Exception {
        var router = new ToolRouterServiceImpl();
        var model = mock(DashScopeClient.class);
        ReflectionTestUtils.setField(router, "toolRegistry", registry);
        ReflectionTestUtils.setField(router, "dashScopeClient", model);
        ReflectionTestUtils.setField(router, "objectMapper", mapper);
        String query = "查询库存";
        when(model.chat(anyString(), eq(query))).thenReturn("""
                {"selected_tools":[
                  {"tool_name":"%s","reason":"不能进入通用路由","order":1},
                  {"tool_name":"%s","reason":"正常选中","order":2}
                ],"execution_order":"sequential","description":"路由测试"}
                """.formatted(NAME, ORDINARY));

        try (var scope = LlmEgressGuard.analysing(TENANT)) {
            var result = router.selectTools(query, null, List.of(ToolCandidate.builder()
                    .toolName(ORDINARY).toolDescription("库存查询").similarity(0.9).build()));
            assertThat(result.getTools()).extracting(SelectedTool::getToolName).containsExactly(ORDINARY);
            assertThat(result.getTools().getFirst().getReason()).isEqualTo("正常选中");
        }
        verify(model).chat(anyString(), eq(query));
    }

    @Test
    void realSkillComposeRejectsDedicatedToolBeforePersistenceAndSavesAnOrdinarySkill() throws Exception {
        var repository = mock(SmartBiSkillRepository.class);
        var skills = mock(SkillRegistry.class);
        var composer = new ToolAutoComposerService(mock(ToolCallRecordRepository.class), repository, skills, mapper);
        var tool = new SkillComposeTool();
        ReflectionTestUtils.setField(tool, "autoComposerService", composer);
        ReflectionTestUtils.setField(tool, "toolRegistry", registry);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        var platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 77L, null, "platform_admin");
        Map<String, Object> context = Map.of("factoryId", "PLATFORM", "userId", 77L,
                "userRole", "platform_admin", "role", "platform_admin");

        try (var actor = AuthenticatedActor.trustedAsyncScope(platform)) {
            var rejected = skillCall(tool, "rejected-skill", List.of(ORDINARY, NAME));
            var preview = mapper.readTree(tool.preview(rejected, context)).required("data");
            assertThat(preview.required("valid_tools").get(0).asText()).isEqualTo(ORDINARY);
            assertThat(preview.required("invalid_tools").get(0).asText()).isEqualTo(NAME);
            var outcome = mapper.readTree(tool.execute(rejected, context)).required("data");
            assertThat(outcome.path("status").asText()).isEqualTo("FAILED");
            assertThat(outcome.required("invalid_tools").get(0).asText()).isEqualTo(NAME);
            verifyNoInteractions(repository);

            when(repository.save(any(SmartBiSkill.class))).thenAnswer(call -> call.getArgument(0));
            var created = mapper.readTree(tool.execute(skillCall(tool, "ordinary-skill", List.of(ORDINARY)), context))
                    .required("data");
            assertThat(created.path("status").asText()).isEqualTo("SUCCESS");
            var saved = ArgumentCaptor.forClass(SmartBiSkill.class);
            verify(repository).save(saved.capture());
            assertThat(saved.getValue().getEnabled()).isTrue();
            assertThat(mapper.readTree(saved.getValue().getTools()).get(0).asText()).isEqualTo(ORDINARY);
        }
    }

    @Test
    void governanceReportAndHealthAuditCountBothEnabledTools() {
        var calls = mock(ToolCallRecordRepository.class);
        var health = new ToolHealthMonitor(registry, calls);
        ReflectionTestUtils.setField(health, "toolSimilarityService", similarity);

        assertThat(registry.getAllToolNames()).containsExactly(ORDINARY);
        assertThat(registry.getAllExecutors()).containsExactly(ordinary);
        assertThat(registry.getExecutorsForGovernance()).containsExactlyInAnyOrder(ordinary, dedicated);
        var report = registry.getGovernanceReport();
        assertThat(report).containsEntry("totalTools", 2);
        assertThat(report.get("actionTypeDistribution")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("READ", 1).containsEntry("UPDATE", 1);
        assertThat(report.get("riskLevelDistribution")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("LOW", 1).containsEntry("MEDIUM", 1);
        var audit = health.runAudit(30);
        assertThat(audit).containsEntry("totalRegistered", 2).containsEntry("unusedToolCount", 2);
        assertThat(audit.get("unusedTools")).isEqualTo(List.of(NAME, ORDINARY).stream().sorted().toList());
        assertThat(audit.get("governanceReport")).isEqualTo(report);
    }

    @Test
    void onlyApprovedHttpPolicyCanResolveDedicatedExecutorByName() {
        var overrides = mock(FactoryToolConfigRepository.class);
        var runtime = new ToolRuntimeRegistry(registry, overrides);
        var actor = new ExecutionPrincipal(TENANT, "FACTORY", "7", PrincipalType.FACTORY_USER,
                Set.of("factory_super_admin"), Set.of(), Set.of());

        assertThat(registry.getExecutor(NAME)).isEmpty();
        assertThat(registry.hasExecutor(NAME)).isFalse();
        assertThat(registry.getExecutor(ORDINARY)).contains(ordinary);
        for (var source : ToolExecutionSource.values()) {
            var command = new ToolExecutionCommand("check", "check", "check", NAME, VERSION,
                    mapper.createObjectNode(), actor, source, ToolExecutionMode.PREVIEW,
                    Optional.empty(), Optional.empty(), Optional.empty(), Instant.now().plusSeconds(30));
            var resolved = runtime.resolve(command, actor);
            if (source == ToolExecutionSource.HTTP_CONTROLLER) {
                assertThat(resolved).hasValueSatisfying(value -> assertThat(value.executor()).isSameAs(dedicated));
            } else {
                assertThat(resolved).as(source.name()).isEmpty();
            }
        }
        verify(overrides).findByFactoryIdAndToolName(TENANT, NAME);
    }

    private ToolCall skillCall(SkillComposeTool tool, String name, List<String> tools) throws Exception {
        return ToolCall.of(name, tool.getToolName(),
                mapper.writeValueAsString(Map.of("name", name, "tools", tools)));
    }
}
