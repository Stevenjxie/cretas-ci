package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.*;
import com.cretas.aims.security.QualityReadAccess;
import com.cretas.aims.service.*;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.quality.QualityDispositionDecisionGuard;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.lang.reflect.Method;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * SEC-QUALITY-READS-REST-1206: reads that return quality-inspection-derived data (disposition history / pending,
 * quality statistics / trends, special-approval reads) require quality:read or quality:read_write, through the
 * real JwtAuthInterceptor + PermissionInterceptor chain. Extends B522 (ProcessingInspectionReadContractTest).
 */
class QualityDerivedReadGateContractTest {

    private static final Set<String> QUALITY_READ_PAIR = Set.of("quality:read", "quality:read_write");

    /** ProcessingController GETs under /quality/ that deliberately do not carry the read pair, with the reason. */
    private static final Map<String, String> PROCESSING_EXCLUDED = Map.of(
            // Only batch-number presence (found / missing) is returned; no inspection record is exposed.
            "/quality/inspections/batch-no-check", "presence only",
            // Submission-form helpers: stricter gate (quality:read_write only), pinned below, not weakened.
            "/quality/inspection-objects", "stricter: read_write only",
            "/quality/inspection-object", "stricter: read_write only",
            "/quality/inspection-material-batches", "stricter: read_write only");
    private static final Set<String> PROCESSING_STRICTER_WRITE_ONLY = Set.of(
            "/quality/inspection-object", "/quality/inspection-objects", "/quality/inspection-material-batches");

    /** QualityDispositionController GETs that deliberately stay open, with the reason. */
    private static final Map<String, String> DISPOSITION_EXCLUDED = Map.of(
            // Static enum metadata (action codes / descriptions), identical for every factory; no inspection data.
            "/actions", "static action catalogue",
            // Hard-coded example rules, identical for every factory; reads no repository.
            "/rules", "static example rules");

    private static final List<String> PROCESSING_NEWLY_GATED = List.of(
            "/processing/quality/statistics?startDate=2026-12-01&endDate=2026-12-06",
            "/processing/quality/trends?days=7",
            "/processing/quality/approvals/pending",
            "/processing/quality/approvals/SA-1",
            "/processing/quality/approvals/my-requests",
            "/processing/quality/approvals/my-decisions");
    private static final List<String> DISPOSITION_NEWLY_GATED = List.of(
            "/quality-disposition/history/11",
            "/quality-disposition/pending");

    private final UserRepository users = mock(UserRepository.class);
    private final JwtUtil jwt = new JwtUtil();
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        var permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        ReflectionTestUtils.setField(jwt, "secret", "nonproduction-quality-derived-read-secret-20261206");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "userRepository", users);
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));

        var processing = new ProcessingController(mock(ProcessingService.class), mock(MobileService.class),
                mock(AIEnterpriseService.class), mock(ProcessingStageRecordService.class),
                mock(QualityDispositionRuleService.class), mock(SpecialApprovalService.class),
                mock(QualityInspectionRepository.class), mock(WipInventoryService.class));
        var disposition = new QualityDispositionController(mock(QualityDispositionDecisionGuard.class),
                mock(QualityDispositionRuleService.class), mock(QualityInspectionRepository.class),
                mock(DecisionAuditLogRepository.class), mock(ProductionBatchRepository.class),
                mock(StateMachineService.class), mock(NotificationService.class), mock(PushNotificationService.class));
        mvc = MockMvcBuilders.standaloneSetup(processing, disposition)
                .addInterceptors(auth, new PermissionInterceptor(permissions, users, new ObjectMapper())).build();
    }

    private String token(long id, String role) {
        var user = new User();
        user.setId(id);
        user.setFactoryId("F006");
        user.setRoleCode(role);
        user.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(id, "F006")).thenReturn(Optional.of(user));
        return "Bearer " + jwt.generateToken(id, "F006", "contract", role);
    }

    @Test
    void newlyGatedReadsRefuseOperatorAdmitInspectorAndRefuseOtherFactory() throws Exception {
        String operator = token(201, "operator");
        String inspector = token(202, "quality_inspector");
        List<String> all = new ArrayList<>(PROCESSING_NEWLY_GATED);
        all.addAll(DISPOSITION_NEWLY_GATED);
        int checked = 0;
        for (String suffix : all) {
            mvc.perform(get("/api/mobile/F006" + suffix).header("Authorization", operator))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.success").value(false))
                    // zh-CN guard.permissionSingle: 您的角色 [{role}] 在 [{modules}] 模块无 [{actions}] 权限
                    .andExpect(jsonPath("$.message").value(startsWith("您的角色 [")))
                    .andExpect(jsonPath("$.message").value(containsString("模块无")))
                    .andExpect(jsonPath("$.message").value(containsString("权限")));
            mvc.perform(get("/api/mobile/F006" + suffix).header("Authorization", inspector))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));
            mvc.perform(get("/api/mobile/F002" + suffix).header("Authorization", inspector))
                    .andExpect(status().isForbidden());
            checked++;
        }
        assertThat(checked).isEqualTo(8);
    }

    @Test
    void sharedConstantsAreTheQualityReadPair() {
        assertThat(Set.of(QualityReadAccess.READ, QualityReadAccess.READ_WRITE)).isEqualTo(QUALITY_READ_PAIR);
    }

    @Test
    void everyProcessingQualityGetCarriesTheSharedPairOrIsNamed() {
        Set<String> seen = new TreeSet<>();
        Set<String> excludedSeen = new TreeSet<>();
        for (Method method : ProcessingController.class.getDeclaredMethods()) {
            for (String path : getPaths(method)) {
                if (!path.startsWith("/quality/")) continue;
                RequirePermission gate = method.getAnnotation(RequirePermission.class);
                if (PROCESSING_EXCLUDED.containsKey(path)) {
                    excludedSeen.add(path);
                    if (PROCESSING_STRICTER_WRITE_ONLY.contains(path)) {
                        assertThat(gate).as(method.getName()).isNotNull();
                        assertThat(Set.of(gate.value())).as(method.getName()).isEqualTo(Set.of("quality:read_write"));
                    }
                    continue;
                }
                assertPair(method, gate);
                seen.add(path);
            }
        }
        assertThat(excludedSeen).isEqualTo(PROCESSING_EXCLUDED.keySet());
        assertThat(seen).contains("/quality/inspections", "/quality/inspections/{inspectionId}",
                "/quality/statistics", "/quality/trends", "/quality/approvals/pending",
                "/quality/approvals/{approvalId}", "/quality/approvals/my-requests", "/quality/approvals/my-decisions");
    }

    @Test
    void everyDispositionGetCarriesTheSharedPairOrIsNamed() {
        Set<String> seen = new TreeSet<>();
        Set<String> excludedSeen = new TreeSet<>();
        for (Method method : QualityDispositionController.class.getDeclaredMethods()) {
            for (String path : getPaths(method)) {
                if (DISPOSITION_EXCLUDED.containsKey(path)) {
                    excludedSeen.add(path);
                    continue;
                }
                assertPair(method, method.getAnnotation(RequirePermission.class));
                seen.add(path);
            }
        }
        assertThat(excludedSeen).isEqualTo(DISPOSITION_EXCLUDED.keySet());
        assertThat(seen).containsExactlyInAnyOrder("/history/{batchId}", "/pending", "/held-goods-batches");
    }

    private static void assertPair(Method method, RequirePermission gate) {
        assertThat(gate).as(method.getName()).isNotNull();
        assertThat(Set.of(gate.value())).as(method.getName()).isEqualTo(QUALITY_READ_PAIR);
        assertThat(gate.value()).as(method.getName()).hasSize(2);
        assertThat(gate.requireAll()).as(method.getName()).isFalse();
        assertThat(gate.alsoAny()).as(method.getName()).isEmpty();
    }

    private static Set<String> getPaths(Method method) {
        var paths = new HashSet<String>();
        var mapping = method.getAnnotation(GetMapping.class);
        var request = method.getAnnotation(RequestMapping.class);
        if (mapping != null) {
            paths.addAll(List.of(mapping.value()));
            paths.addAll(List.of(mapping.path()));
        }
        if (request != null && (request.method().length == 0 || List.of(request.method()).contains(RequestMethod.GET))) {
            paths.addAll(List.of(request.value()));
            paths.addAll(List.of(request.path()));
        }
        return paths;
    }
}
