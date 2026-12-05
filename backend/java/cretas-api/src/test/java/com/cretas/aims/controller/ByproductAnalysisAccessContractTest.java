package com.cretas.aims.controller;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService.Mode;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService.Policy;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService.Update;
import com.cretas.aims.service.yield.costview.ProductCostViewService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ByproductAnalysisAccessContractTest {
    private final JwtUtil jwt = new JwtUtil();
    private final ByproductAnalysisPolicyService policies = mock(ByproductAnalysisPolicyService.class);
    private final PermissionService grants = mock(PermissionService.class);
    private final User user = new User();
    private MockMvc mvc;

    @BeforeEach
    void realRequestGuards() {
        ReflectionTestUtils.setField(jwt, "secret", "nonproduction-contract-secret-for-byproduct-analysis-20261127");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        var jwtGuard = new JwtAuthInterceptor();
        var users = mock(UserRepository.class);
        ReflectionTestUtils.setField(jwtGuard, "jwtUtil", jwt);
        ReflectionTestUtils.setField(jwtGuard, "userRepository", users);
        ReflectionTestUtils.setField(jwtGuard, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(jwtGuard, "tokenBlacklistService", mock(TokenBlacklistService.class));
        user.setId(56L);
        user.setFactoryId("F1");
        user.setIsActive(true);
        user.setRoleCode("production_manager");
        when(users.findById(56L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(56L, "F1")).thenReturn(Optional.of(user));
        mvc = MockMvcBuilders.standaloneSetup(new ByproductAnalysisController(policies,
                        mock(ProductCostViewService.class), mock(PriceMaskResolver.class)))
                .addInterceptors(jwtGuard, new PermissionInterceptor(grants, users, new ObjectMapper())).build();
    }

    @Test
    void differentFactoryIsRejectedBeforePermissionLookupAndPolicyWrite() throws Exception {
        save("F2").andExpect(status().isForbidden());
        verifyNoInteractions(grants, policies);
    }

    @Test
    void noWritePermissionIsRejectedAndAuthorizedActorCanSave() throws Exception {
        String[] required = {"production:read_write", "finance:read_write"};
        save("F1").andExpect(status().isForbidden());
        verify(grants).hasAnyPermission(eq(user), eq(required));
        verifyNoInteractions(policies);

        when(grants.hasAnyPermission(eq(user), eq(required))).thenReturn(true);
        when(policies.save("F1", new Update(0L, "WEIGHT", null))).thenReturn(new Policy(1, null, Mode.WEIGHT, null));
        save("F1").andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(1));
        verify(policies).save("F1", new Update(0L, "WEIGHT", null));
    }

    private ResultActions save(String factory) throws Exception {
        return mvc.perform(put("/api/mobile/{factoryId}/production/byproduct-analysis/policies", factory)
                .header("Authorization", "Bearer " + jwt.generateToken(56L, "F1", "test", user.getRoleCode()))
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"expectedVersion":0,"mode":"WEIGHT"}
                        """));
    }
}
