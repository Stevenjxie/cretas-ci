package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.*;
import com.cretas.aims.service.*;
import com.cretas.aims.service.impl.PermissionServiceImpl;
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
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ProcessingInspectionReadContractTest {
    // Only batch-number presence is returned; no inspection record is exposed.
    private static final Set<String> EXCLUDED_NON_RECORD_GETS = Set.of("/quality/inspections/batch-no-check");
    private final UserRepository users = mock(UserRepository.class);
    private final ProcessingService service = mock(ProcessingService.class);
    private final JwtUtil jwt = new JwtUtil();
    private MockMvc mvc;
    @BeforeEach void setup() {
        var permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        ReflectionTestUtils.setField(jwt, "secret", "nonproduction-inspection-contract-secret-20261206");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "userRepository", users);
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        when(service.getInspectionById(anyString(), anyString())).thenReturn(Map.of("id", "QI-1"));
        var controller = new ProcessingController(service, mock(MobileService.class), mock(AIEnterpriseService.class),
            mock(ProcessingStageRecordService.class), mock(QualityDispositionRuleService.class), mock(SpecialApprovalService.class),
            mock(QualityInspectionRepository.class), mock(WipInventoryService.class));
        mvc = MockMvcBuilders.standaloneSetup(controller)
            .addInterceptors(auth, new PermissionInterceptor(permissions, users, new ObjectMapper())).build();
    }
    private String token(long id, String role) {
        var user = new User(); user.setId(id); user.setFactoryId("F006"); user.setRoleCode(role); user.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(id, "F006")).thenReturn(Optional.of(user));
        return "Bearer " + jwt.generateToken(id, "F006", "contract", role);
    }
    @Test void httpInterceptorsEnforceQualityAndTenant() throws Exception {
        String operator = token(101, "operator"), inspector = token(102, "quality_inspector");
        for (String suffix : List.of("", "/QI-1")) {
            mvc.perform(get("/api/mobile/F006/processing/quality/inspections" + suffix).header("Authorization", operator))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("权限")));
            mvc.perform(get("/api/mobile/F006/processing/quality/inspections" + suffix).header("Authorization", inspector))
                .andExpect(status().isOk());
            mvc.perform(get("/api/mobile/F002/processing/quality/inspections" + suffix).header("Authorization", inspector))
                .andExpect(status().isForbidden());
        }
    }
    @Test void everyInspectionGetIsGatedOrExplicitlyExcluded() {
        int count = 0;
        for (var method : ProcessingController.class.getDeclaredMethods()) {
            var mapping = method.getAnnotation(GetMapping.class);
            var request = method.getAnnotation(RequestMapping.class);
            var paths = new HashSet<String>();
            if (mapping != null) { paths.addAll(List.of(mapping.value())); paths.addAll(List.of(mapping.path())); }
            if (request != null && (request.method().length == 0 || List.of(request.method()).contains(RequestMethod.GET))) {
                paths.addAll(List.of(request.value())); paths.addAll(List.of(request.path()));
            }
            for (String path : paths) {
                if (!path.startsWith("/quality/inspections") || EXCLUDED_NON_RECORD_GETS.contains(path)) continue;
                count++;
                var gate = method.getAnnotation(RequirePermission.class);
                assertThat(gate).as(method.getName()).isNotNull();
                assertThat(Set.of(gate.value())).as(method.getName()).isEqualTo(Set.of("quality:read", "quality:read_write"));
                assertThat(gate.requireAll()).isFalse(); assertThat(gate.alsoAny()).isEmpty();
            }
        }
        assertThat(count).isGreaterThanOrEqualTo(4);
    }
}
