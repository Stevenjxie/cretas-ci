package com.cretas.aims.ai.tool.impl.config;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ExecutionPrincipal;
import com.cretas.aims.ai.tool.gateway.PrincipalType;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.controller.CanvasFactoryConfigController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.config.aiconfig.WipOverflowConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B285-N1 question B: "turn the overflow policy on from now on" writes factory_settings only after the
 * confirmation step, records an audit row, and only for a factory-config role. Real JPA context (H2,
 * Hibernate DDL from the entity) with the real {@link FactorySettingsRepository} JPQL, the real
 * {@link OperationLogRepository}, through the real {@link FactoryConfigAgentTool} preview/execute entry and
 * the config page API ({@link CanvasFactoryConfigController}) for turning it off again.
 */
@DataJpaTest(showSql = false, properties = {"spring.flyway.enabled=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class FactoryWipOverflowConfigJpaContractTest {
    private static final String AUDIT = "select count(*) from operation_logs where factory_id = ? and action = '"
            + WipOverflowConfig.ACTION + "'";

    @Autowired private FactorySettingsRepository settings;
    @Autowired private FactoryRepository factories;
    @Autowired private OperationLogRepository logs;
    @Autowired private JdbcTemplate jdbc;

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final AuthenticatedToolPrincipalFactory principals = mock(AuthenticatedToolPrincipalFactory.class);
    private final ToolPrincipalPolicy policy = mock(ToolPrincipalPolicy.class);
    private FactoryConfigAgentTool tool;
    private String factory;

    @BeforeEach
    void seed() {
        factory = "F-WIPOV-" + UUID.randomUUID().toString().substring(0, 8);
        saveFactory(factory);
        settings.saveAndFlush(FactorySettings.builder().factoryId(factory).build());
        when(principals.create(any(), anyString(), anyLong(), anyString())).thenAnswer(call -> new ExecutionPrincipal(
                call.getArgument(1), "FACTORY", String.valueOf((Long) call.getArgument(2)), PrincipalType.FACTORY_USER,
                Set.of((String) call.getArgument(3)), Set.of(), Set.of()));
        when(policy.rehydrate(any())).thenAnswer(call -> Optional.of(
                new ToolPrincipalPolicy.RehydratedPrincipal(call.getArgument(0), Map.of())));
        tool = new FactoryConfigAgentTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "wipOverflowConfig",
                new WipOverflowConfig(settings, logs, principals, policy, mapper));
    }

    @Test
    void previewWritesNothingAndOnlyTheConfirmedCallWritesOnceWithAnAuditRow() throws Exception {
        var admin = actor(factory, 91L, "factory_super_admin");
        var before = row();
        assertThat(settings.findWipOverflowOffsetsOtherOrdersByFactoryId(factory)).isFalse();
        assertThat(audits()).isZero();

        JsonNode preview = as(admin, () -> call(true, admin, false, null));
        assertThat(preview.path("success").asBoolean()).as(preview.toString()).isTrue();
        JsonNode data = preview.path("data");
        assertThat(data.path("canDo").asBoolean()).isTrue();
        assertThat(data.path("currentValues").path("enabled").asBoolean()).isFalse();
        assertThat(data.path("newValues").path(WipOverflowConfig.SETTING).asBoolean()).isTrue();
        assertUnchanged(before, false, 0);

        // Execute without a claimed confirmation: refused, nothing written.
        JsonNode unconfirmed = as(admin, () -> call(false, admin, true, null));
        assertThat(unconfirmed.path("success").asBoolean()).as(unconfirmed.toString()).isFalse();
        assertUnchanged(before, false, 0);

        // The confirmation flow hands back the preview's current values after claiming the token.
        String claimed = mapper.writeValueAsString(data.path("currentValues"));
        JsonNode confirmed = as(admin, () -> call(false, admin, true, claimed));
        assertThat(confirmed.path("success").asBoolean()).as(confirmed.toString()).isTrue();
        assertThat(settings.findWipOverflowOffsetsOtherOrdersByFactoryId(factory)).isTrue();
        assertThat(row().getVersion()).isEqualTo(before.getVersion() + 1);
        assertThat(settingsRows()).isEqualTo(1);
        assertThat(audits()).isEqualTo(1);
        var audit = jdbc.queryForMap("select user_id, module, entity_type from operation_logs where factory_id = ?",
                factory);
        assertThat(((Number) audit.get("user_id")).longValue()).isEqualTo(91L);
        assertThat(audit.get("module")).isEqualTo("FACTORY_CONFIG");
        assertThat(audit.get("entity_type")).isEqualTo("WIP_OVERFLOW_POLICY");

        // Replaying the same confirmation against the changed row is stale: no second write or audit.
        JsonNode replay = as(admin, () -> call(false, admin, true, claimed));
        assertThat(replay.path("success").asBoolean()).isFalse();
        assertThat(audits()).isEqualTo(1);
        System.out.printf("[B285_N1_JPA] factory=%s version=%d->%d audits=%d%n", factory, before.getVersion(),
                row().getVersion(), audits());
    }

    @Test
    void aUserWithoutConfigPermissionCannotPreviewOrWrite() throws Exception {
        var admin = actor(factory, 91L, "factory_super_admin");
        var before = row();
        String claimed = mapper.writeValueAsString(as(admin, () -> call(true, admin, false, null))
                .path("data").path("currentValues"));
        for (var denied : new AuthenticatedActor[]{
                actor(factory, 92L, "production_manager"),
                actor(factory, 93L, "warehouse_manager"),
                actor("F-OTHER-" + factory, 94L, "factory_super_admin")}) {
            JsonNode preview = as(denied, () -> call(true, denied, false, null));
            assertThat(preview.path("success").asBoolean()).as(preview.toString()).isFalse();
            JsonNode write = as(denied, () -> call(false, denied, true, claimed));
            assertThat(write.path("success").asBoolean()).as(write.toString()).isFalse();
        }
        assertUnchanged(before, false, 0);
    }

    @Test
    void configPageTurnsItOffAgainAndAbsentRowReadsAsOff() throws Exception {
        var admin = actor(factory, 91L, "factory_super_admin");
        JsonNode data = as(admin, () -> call(true, admin, false, null)).path("data");
        String claimed = mapper.writeValueAsString(data.path("currentValues"));
        assertThat(as(admin, () -> call(false, admin, true, claimed)).path("success").asBoolean()).isTrue();

        var page = new CanvasFactoryConfigController(null, null, null, null, null, settings);
        ReflectionTestUtils.setField(page, "wipOverflowConfig", ReflectionTestUtils.getField(tool, "wipOverflowConfig"));
        assertThat(page.getSettings(factory).getData().get(WipOverflowConfig.SETTING)).isEqualTo(true);
        Map<String, Object> body = new HashMap<>();
        body.put("version", row().getVersion());
        body.put(WipOverflowConfig.SETTING, false);
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, admin);
        var previous = RequestContextHolder.getRequestAttributes();
        try {
            RequestContextHolder.setRequestAttributes(
                    new ServletRequestAttributes(request));
            assertThat(page.updateSettings(factory, body).getData().get(WipOverflowConfig.SETTING)).isEqualTo(false);
        } finally {
            RequestContextHolder.setRequestAttributes(previous);
        }
        assertThat(audits()).isEqualTo(2);
        assertThat(settings.findWipOverflowOffsetsOtherOrdersByFactoryId(factory)).isFalse();

        String empty = "F-WIPOV-EMPTY-" + UUID.randomUUID().toString().substring(0, 6);
        assertThat(settings.findWipOverflowOffsetsOtherOrdersByFactoryId(empty)).isNull();
        assertThat(new WipOverflowConfig(settings, logs, principals, policy, mapper).isEnabled(empty)).isFalse();
        assertThat(page.getSettings(empty).getData().get(WipOverflowConfig.SETTING)).isEqualTo(false);
    }

    // ------------------------------------------------------------------

    private JsonNode call(boolean preview, AuthenticatedActor actor, boolean withRequest, String claimed) throws Exception {
        Map<String, Object> args = Map.of("action", FactoryConfigAgentTool.WIP_OVERFLOW_ACTION, "wipOverflowEnabled", true);
        var toolCall = ToolCall.of("wip-overflow-config", tool.getToolName(), mapper.writeValueAsString(args));
        Map<String, Object> context = new HashMap<>(Map.of("factoryId", factory, "userId", actor.id(),
                "userRole", actor.role()));
        if (withRequest) {
            context.put("request", IntentExecuteRequest.builder().claimedPreviewCurrentValues(claimed).build());
        }
        return mapper.readTree(preview ? tool.preview(toolCall, context) : tool.execute(toolCall, context));
    }

    private interface Action<T> { T run() throws Exception; }

    private static <T> T as(AuthenticatedActor actor, Action<T> action) throws Exception {
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            return action.run();
        }
    }

    private static AuthenticatedActor actor(String factoryId, long id, String role) {
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, factoryId, role);
    }

    private void assertUnchanged(FactorySettings before, boolean value, int audits) {
        assertThat(settingsRows()).isEqualTo(1);
        var now = row();
        assertThat(now.getVersion()).isEqualTo(before.getVersion());
        assertThat(now.getWipOverflowOffsetsOtherOrders()).isEqualTo(value);
        assertThat(settings.findWipOverflowOffsetsOtherOrdersByFactoryId(factory)).isEqualTo(value);
        assertThat(audits()).isEqualTo(audits);
    }

    private FactorySettings row() {
        return settings.findByFactoryId(factory).orElseThrow();
    }

    private int settingsRows() {
        return jdbc.queryForObject("select count(*) from factory_settings where factory_id = ?", Integer.class, factory);
    }

    private int audits() {
        return jdbc.queryForObject(AUDIT, Integer.class, factory);
    }

    private void saveFactory(String id) {
        var f = new Factory();
        f.setId(id);
        // factories.name is unique and this class does not roll back between tests.
        f.setName("在产挪用夹具厂-" + id);
        factories.saveAndFlush(f);
    }
}
