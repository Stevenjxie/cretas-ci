package com.cretas.aims.service.execution;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.*;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.ai.tool.gateway.readperm.ReadPermModeResolver;
import com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionGate;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.finance.StatementAmountAccess;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ToolCacheReadPermissionContractTest {
    private static final String FACTORY = ProcessSecretToolCacheReplayContractTest.F;
    private static final String NAME = "system_ai_value_summary";
    private final ProcessSecretToolCacheReplayContractTest fixture = new ProcessSecretToolCacheReplayContractTest();
    private final AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext();
    private final ToolInvocationEntry.ReadPermissionHook previous = ToolInvocationEntry.readPermissionHook();
    private final ToolRbacGuard modules = mock(ToolRbacGuard.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final PriceVisibility visibility = mock(PriceVisibility.class);
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private int executions;

    private final ToolExecutor tool = new ToolExecutor() {
        public AccessMode getAccessMode() { return AccessMode.READ; }
        public String getToolName() { return NAME; }
        public String getDescription() { return "summary"; }
        public Set<String> getRequiredPermissions() { return Set.of("report:read"); }
        public Map<String, Object> getParametersSchema() {
            return Map.of("type", "object", "properties", Map.of(), "required", List.of());
        }
        public String execute(ToolCall call, Map<String, Object> context) {
            executions++;
            return "{\"success\":true,\"data\":{\"cost\":854,\"totalCount\":" + executions + "}}";
        }
    };

    @BeforeEach
    void start() {
        fixture.setUp();
        var modes = mock(ReadPermModeResolver.class);
        when(modes.mode(FACTORY)).thenReturn(ReadPermModeResolver.Mode.ENFORCE);
        var users = mock(UserRepository.class);
        when(users.findById(anyLong())).thenAnswer(i -> {
            User user = new User();
            user.setId(i.getArgument(0));
            user.setFactoryId(FACTORY);
            user.setIsActive(true);
            return Optional.of(user);
        });
        when(modules.hasAnyPermission(anyMap(), eq("report:read"))).thenReturn(true);
        when(permissions.hasAnyPermission(any(User.class), eq("report:read"))).thenReturn(true);
        when(visibility.canView(any(User.class), eq(PriceSensitive.PURCHASE_OR_FINANCE))).thenReturn(true);
        when(registry.isToolEnabledForFactory(FACTORY, NAME)).thenReturn(true);
        var prices = mock(PriceFieldResponseAdvice.class);
        when(prices.toolPriceDecision(any())).thenAnswer(i ->
                new PriceFieldResponseAdvice.ToolPriceDecision(AuthenticatedActor.fromCurrentExecution().orElseThrow(), Set.of()));
        spring.getBeanFactory().registerSingleton("modules", modules);
        spring.registerBean(ToolRbacEnforcer.class);
        spring.registerBean(ToolReadPermissionGate.class, () -> new ToolReadPermissionGate(modes,
                new WriteGuardService(), users, permissions, visibility, mock(StatementAmountAccess.class), fixture.json));
        spring.getBeanFactory().registerSingleton("dispatch", fixture.dispatch);
        spring.refresh();
        ReflectionTestUtils.setField(fixture.dispatch, "toolRbacEnforcer", spring.getBean(ToolRbacEnforcer.class));
        ReflectionTestUtils.setField(fixture.dispatch, "toolRegistry", registry);
        ReflectionTestUtils.setField(fixture.dispatch, "toolPriceAdvice", prices);
        assertThat(ToolInvocationEntry.readPermissionHook()).isSameAs(spring.getBean(ToolReadPermissionGate.class));
        assertThat(ask("same").getResultData().toString()).contains("854");
        assertThat(executions).isOne();
    }

    @AfterEach
    void stop() {
        spring.close();
        if (previous != null && ToolInvocationEntry.readPermissionHook() == null) {
            ToolInvocationEntry.installReadPermissionHook(previous);
        }
    }

    private IntentExecuteResponse ask(String session) {
        return ask(session, 5L, "quality_manager");
    }

    private IntentExecuteResponse ask(String session, long id, String role) {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, FACTORY, role);
        var intent = AIIntentConfig.builder().intentCode("SYSTEM_AI_VALUE_SUMMARY").intentName("汇总")
                .intentCategory("QUERY").toolName(NAME).build();
        try (var scope = AuthenticatedActor.trustedAsyncScope(actor)) {
            return spring.getBean(ToolDispatchService.class).executeWithTool(tool, FACTORY,
                    IntentExecuteRequest.builder().sessionId(session).userInput("查看汇总")
                            .context(new HashMap<>()).build(), intent, id, role, null);
        }
    }

    private void refused(String status) {
        for (String session : List.of("fresh", "same")) {
            var response = ask(session);
            assertThat(response.getStatus()).as(session).isEqualTo(status);
            assertThat(response.getResultData()).isNull();
        }
        assertThat(executions).isOne();
    }

    @Test void roleLosesModule() {
        when(modules.hasAnyPermission(anyMap(), eq("report:read"))).thenReturn(false);
        refused("PERMISSION_DENIED");
    }

    @Test void readRevoked() {
        when(permissions.hasAnyPermission(any(User.class), eq("report:read"))).thenReturn(false);
        refused("PERMISSION_DENIED");
    }

    @Test void disabledForFactory() {
        when(registry.isToolEnabledForFactory(FACTORY, NAME)).thenReturn(false);
        refused("TOOL_DISABLED");
    }

    @Test void costHiddenOnHit() {
        when(visibility.canView(any(User.class), eq(PriceSensitive.PURCHASE_OR_FINANCE))).thenReturn(false);
        var repeat = ask("same");
        assertThat(repeat.getMetadata()).containsEntry("cached", true);
        assertThat(repeat.getResultData().toString()).contains("totalCount").doesNotContain("cost", "854");
        assertThat(executions).isOne();
        assertThat(ask("fresh").getResultData().toString()).contains("totalCount").doesNotContain("cost", "854");
    }

    @Test void unchangedHits() {
        var repeat = ask("same");
        assertThat(repeat.getMetadata()).containsEntry("cached", true);
        assertThat(repeat.getResultData().toString()).contains("854");
        assertThat(executions).isOne();
    }

    @Test void differentActorMisses() {
        var other = ask("same", 7L, "warehouse_manager");
        assertThat(other.getResultData().toString()).contains("totalCount=2");
        assertThat(executions).isEqualTo(2);
    }
}
