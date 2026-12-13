package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.service.shortage.ShortageDecisionPolicy;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.ApprovalChainConfig.DecisionType;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.entity.shortage.ShortageCase;
import com.cretas.aims.entity.shortage.ShortageCaseAction;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.ApprovalWorkflowRepository;
import com.cretas.aims.repository.shortage.ShortageCaseActionRepository;
import com.cretas.aims.repository.shortage.ShortageCaseEventRepository;
import com.cretas.aims.repository.shortage.ShortageCaseRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.ApprovalChainService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.impl.ApprovalWorkflowServiceImpl;
import com.cretas.aims.service.shortage.ShortageCaseActionService;
import com.cretas.aims.service.workflow.DecisionTypeMetadataRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ShortageApproverContractTest {
    private static final String OA = "/api/mobile/F1/approval-workflows/W";
    private static final String SINGLE = """
            {"approverUserIds":["9"],"approverRoles":[],"requiredApprovers":1,"approvalMode":"or"}""";
    private final ApprovalWorkflowRepository workflows = mock(ApprovalWorkflowRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final ShortageCaseActionRepository actions = mock(ShortageCaseActionRepository.class);
    private final ShortageCaseEventRepository events = mock(ShortageCaseEventRepository.class);
    private final ShortageCaseRepository cases = mock(ShortageCaseRepository.class);
    private final ApprovalWorkflow flow = ApprovalWorkflow.builder().factoryId("F1").id("W")
            .decisionType(DecisionType.SHORTAGE_DECISION).startNodeId("s").publishStatus("published")
            .enabled(true).edgesJson("""
                    [{"id":"1","source":"s","target":"a"},{"id":"2","source":"a","target":"e"}]""").build();
    private MockMvc mvc;

    private void configure(String config) {
        flow.setNodesJson("""
                [{"id":"s","type":"start"},{"id":"a","type":"approval","config":%s},{"id":"e","type":"end"}]"""
                .formatted(config));
    }

    private PermissionInterceptor interceptor;
    private ApprovalWorkflowServiceImpl oa;

    @BeforeEach
    void setup() {
        configure(SINGLE);
        var mapper = new ObjectMapper();
        interceptor = new PermissionInterceptor(permissions, users, mapper);
        var registry = new DecisionTypeMetadataRegistry();
        registry.init();
        oa = new ApprovalWorkflowServiceImpl(workflows, mapper);
        ReflectionTestUtils.setField(oa, "decisionTypeMetadataRegistry", registry);
        var policy = new ShortageDecisionPolicy(workflows, users, mapper);
        ReflectionTestUtils.setField(oa, "shortageDecisionPolicy", policy);
        ReflectionTestUtils.setField(interceptor, "shortageDecisionPolicy", policy);
        var service = new ShortageCaseActionService(cases, null, events, actions, null, null, null, null, users);
        mvc = MockMvcBuilders.standaloneSetup(
                new ShortageCaseActionController(service, actions, cases, OutcomeCheckStubs.unknown()),
                new ApprovalWorkflowController(oa, mock(ApprovalChainService.class), registry))
                .addInterceptors(interceptor).setControllerAdvice(new GlobalExceptionHandler()).build();
        for (long id : List.of(9L, 10L)) {
            User user = new User();
            user.setId(id);
            user.setFactoryId("F1");
            when(users.findByIdAndFactoryId(id, "F1")).thenReturn(Optional.of(user));
            when(permissions.hasAnyPermission(user, "procurement:read_write", "production:read_write"))
                    .thenReturn(id == 10);
            when(permissions.hasAnyPermission(user, "system:read_write")).thenReturn(true);
        }
        User foreign = new User();
        foreign.setId(88L);
        foreign.setFactoryId("F2");
        when(users.findByIdAndFactoryId(88L, "F2")).thenReturn(Optional.of(foreign));
        when(users.findById(88L)).thenReturn(Optional.of(foreign));
        var c = new ShortageCase();
        c.setId("C");
        c.setFactoryId("F1");
        c.setSourceId("SO");
        c.setStage(ShortageCase.Stage.DETECTED);
        when(cases.findByIdAndFactoryId("C", "F1")).thenReturn(Optional.of(c));
        when(cases.findOpenForUpdate("F1", ShortageCase.SourceType.SALES_ORDER, "SO")).thenReturn(Optional.of(c));
        when(workflows.findById("W")).thenReturn(Optional.of(flow));
        when(workflows.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    private AuthenticatedActor factory(long id, String factory) {
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, factory, "factory_super_admin");
    }

    private ResultActions decide(AuthenticatedActor actor) throws Exception {
        return mvc.perform(post("/api/mobile/F1/shortage-cases/C/decision")
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).requestAttr("userId", actor.id())
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"decision":"CANCEL","reason":"原因"}"""));
    }

    private void active() {
        when(workflows.findActiveByDecisionType("F1", DecisionType.SHORTAGE_DECISION)).thenReturn(List.of(flow));
    }

    @Test void applicationScanWiresPolicyIntoBothGuards() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ApprovalWorkflowRepository.class, () -> workflows);
            context.registerBean(UserRepository.class, () -> users);
            context.registerBean(PermissionService.class, () -> permissions);
            context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
            // Keep Spring's default component filters. Never explicitly register the policy.
            var scanner = new ClassPathBeanDefinitionScanner(context);
            var components = Set.of(PermissionInterceptor.class.getName(), ApprovalWorkflowServiceImpl.class.getName(),
                    ShortageDecisionPolicy.class.getName(), DecisionTypeMetadataRegistry.class.getName());
            scanner.addExcludeFilter((reader, factory) -> !components.contains(reader.getClassMetadata().getClassName()));
            scanner.scan(com.cretas.aims.CretasBackendApplication.class.getPackageName());
            context.refresh();
            var policy = context.getBean(ShortageDecisionPolicy.class);
            for (var guard : List.of(context.getBean(PermissionInterceptor.class),
                    context.getBean(ApprovalWorkflowServiceImpl.class))) {
                org.junit.jupiter.api.Assertions.assertSame(policy, ReflectionTestUtils.getField(guard, "shortageDecisionPolicy"));
            }
        }
    }

    @Test void missingPolicyCannotUseLegacyPermission() throws Exception {
        ReflectionTestUtils.setField(interceptor, "shortageDecisionPolicy", null);
        decide(factory(10, "F1")).andExpect(status().isForbidden());
        verifyNoInteractions(actions, cases, events);
    }

    @Test void missingPolicyCannotPublish() throws Exception {
        ReflectionTestUtils.setField(oa, "shortageDecisionPolicy", null);
        rejectPublish();
    }

    @Test void anonymousDecisionRequiresAuthentication() throws Exception {
        mvc.perform(post("/api/mobile/F1/shortage-cases/C/decision")).andExpect(status().isUnauthorized());
        verifyNoInteractions(actions, cases, events);
    }

    @Test void disabledSignerBlocksEveryone() throws Exception {
        active();
        users.findByIdAndFactoryId(9L, "F1").orElseThrow().setIsActive(false);
        decide(factory(9, "F1")).andExpect(status().isForbidden());
        decide(factory(10, "F1")).andExpect(status().isForbidden());
        verifyNoInteractions(actions, cases, events);
    }

    @Test void noFlowKeepsPermission() throws Exception {
        decide(factory(9, "F1")).andExpect(status().isForbidden());
        decide(factory(10, "F1")).andExpect(status().isOk());
        verify(actions).saveAndFlush(any());
    }

    @Test void noFlowKeepsPlatformBypass() throws Exception {
        decide(new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 9L, null, "super_admin"))
                .andExpect(status().isOk());
        verify(actions).saveAndFlush(any());
    }

    @Test void namedWithoutLegacyPermissionExecutesOnce() throws Exception {
        active();
        decide(factory(9, "F1")).andExpect(status().isOk()).andExpect(jsonPath("$.data").value("CANCELLED"));
        verify(events).save(any());
        verify(actions).saveAndFlush(argThat(a -> a.getStatus() == ShortageCaseAction.Status.DONE
                && a.getActorId() == 9L && a.getDecision() == ShortageCaseAction.Decision.CANCEL));
    }

    @Test void oldPermissionCannotOverrideName() throws Exception {
        active();
        decide(factory(10, "F1")).andExpect(status().isForbidden());
        verifyNoInteractions(actions, cases, events);
    }

    @Test void foreignAndPlatformIdentitiesDeniedEvenWithSameId() throws Exception {
        active();
        decide(factory(9, "F2")).andExpect(status().isForbidden());
        decide(new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 9L, null, "super_admin"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(actions, cases, events);
    }

    @Test void malformedCannotAllow() throws Exception {
        active();
        flow.setNodesJson("[");
        decide(factory(10, "F1")).andExpect(status().isForbidden());
        verifyNoInteractions(actions, cases, events);
    }

    @Test void activeWorkflowMustStillNameAnActiveFactoryMember() throws Exception {
        active();
        when(users.findByIdAndFactoryId(9L, "F1")).thenReturn(Optional.empty());
        decide(factory(9, "F1")).andExpect(status().isForbidden());
        verifyNoInteractions(actions, cases, events);
    }

    @Test void ambiguousOrDisconnectedWorkflowCannotAllow() throws Exception {
        when(workflows.findActiveByDecisionType("F1", DecisionType.SHORTAGE_DECISION))
                .thenReturn(List.of(flow, flow));
        decide(factory(9, "F1")).andExpect(status().isForbidden());
        active();
        flow.setEdgesJson("[]");
        decide(factory(9, "F1")).andExpect(status().isForbidden());
        verifyNoInteractions(actions, cases, events);
    }

    @Test void unreadableCannotAllow() throws Exception {
        when(workflows.findActiveByDecisionType("F1", DecisionType.SHORTAGE_DECISION))
                .thenThrow(new IllegalStateException());
        decide(factory(10, "F1")).andExpect(status().isForbidden());
        verifyNoInteractions(actions, cases, events);
    }

    private ResultActions publish() throws Exception {
        flow.setPublishStatus("draft");
        return mvc.perform(patch(OA + "/publish").requestAttr("userId", 10L)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, factory(10, "F1")));
    }

    @Test void singlePublishes() throws Exception {
        publish().andExpect(status().isOk()).andExpect(jsonPath("$.data.publishStatus").value("published"));
    }

    // web-admin approval-workflow-editor/lib/stepGraph.ts stepsToGraph, one named approval.
    private void editorGraph(String emptyAction) {
        flow.setStartNodeId("start");
        flow.setNodesJson("""
                [{"id":"start","type":"start","label":"发起","position":{"x":240,"y":40},"config":{}},
                 {"id":"a","type":"approval","label":"审批","position":{"x":240,"y":120},
                  "config":{"approverRoles":[],"approverUserIds":["9"],"requiredApprovers":1,"approvalMode":"or","emptyAction":"%s"}},
                 {"id":"approved","type":"end","label":"通过","position":{"x":400,"y":260},"config":{"outcome":"APPROVED"}},
                 {"id":"rejected","type":"end","label":"拒绝","position":{"x":80,"y":260},"config":{"outcome":"REJECTED"}}]"""
                .formatted(emptyAction));
        flow.setEdgesJson("""
                [{"id":"e_start_a","source":"start","target":"a","priority":0},
                 {"id":"e_a_approve","source":"a","target":"approved","label":"通过","condition":"#decision == 'APPROVE'","priority":0},
                 {"id":"e_a_reject","source":"a","target":"rejected","label":"驳回","condition":"#decision == 'REJECT'","priority":1}]""");
    }

    @Test void editorApproveRejectGraphPublishes() throws Exception {
        editorGraph("block");
        publish().andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(strings = {"pass", "skip", "auto-approve"})
    void editorCannotBypassSigner(String action) throws Exception {
        editorGraph(action);
        rejectPublish();
    }

    @Test void explicitNullRolesAreAbsent() throws Exception {
        configure("""
                {"approverRoles":null,"approverUserIds":["9"],"approverUserLabels":["审批人"],"approverRoleLabels":[],"mode":"ANY"}""");
        publish().andExpect(status().isOk());
    }

    @Test void multiNodeRejected() throws Exception {
        flow.setNodesJson(flow.getNodesJson().replace("\"id\":\"e\"",
                "\"id\":\"b\",\"type\":\"approval\",\"config\":" + SINGLE + "},{\"id\":\"e\""));
        flow.setEdgesJson("""
                [{"source":"s","target":"a"},{"source":"a","target":"b"},{"source":"b","target":"e"}]""");
        rejectPublish();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"approverUserIds\":[9,10]}", "{\"approverUserIds\":[9],\"requiredApprovers\":2}",
            "{\"approverUserIds\":[9],\"approvalMode\":\"and\"}", "{\"approverUserIds\":[9],\"mode\":\"ALL\"}",
            "{\"approverRoles\":[\"manager\"]}", "{\"approverUserIds\":[9],\"approverRoles\":[\"factory_super_admin\"]}",
            "{\"approverUserIds\":[9],\"delegateUserId\":10}", "{\"approverUserIds\":[88]}"})
    void invalidSignersRejected(String config) throws Exception {
        configure(config);
        rejectPublish();
    }

    private void rejectPublish() throws Exception {
        publish().andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("SHORTAGE_SINGLE_APPROVER_REQUIRED"));
        verify(workflows, never()).save(any());
    }

    @Test void invalidInPlaceEditCannotBypassPublishGuard() throws Exception {
        mvc.perform(put(OA).requestAttr("userId", 10L)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, factory(10, "F1"))
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"force":true,"nodes":[{"id":"s","type":"start"},{"id":"a","type":"approval",
                        "config":{"approverRoles":["manager"]}},{"id":"e","type":"end"}]}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("SHORTAGE_SINGLE_APPROVER_REQUIRED"));
        verify(workflows, never()).save(any());
    }

    @Test void cannotEnableInvalidPublishedFlow() throws Exception {
        flow.setEnabled(false);
        configure("{}");
        mvc.perform(patch(OA + "/toggle?enabled=true").requestAttr("userId", 10L)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, factory(10, "F1")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("SHORTAGE_SINGLE_APPROVER_REQUIRED"));
        verify(workflows, never()).save(any());
    }
}
