package com.cretas.aims.security;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.ReportController;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.report.ArApReportProjection;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class PlatformFinanceReportRealEntryContractTest {
    @Test
    void platformTokenIsMaskedAndFactoryFinanceTokenSeesSameReport() throws Exception {
        String factory = "F006";
        var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class);
        var user = new User();
        user.setId(42L); user.setFactoryId(factory); user.setRoleCode("finance_manager"); user.setIsActive(true);
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, factory)).thenReturn(Optional.of(user));
        when(permissions.hasAnyPermission(eq(user), any(String[].class))).thenReturn(true);
        when(permissions.hasFreshFinanceRead(user)).thenReturn(true);
        var scopes = mock(DataScopeResolver.class);
        var scope = mock(DataScopeContext.class);
        when(scope.getScope()).thenReturn(DataScope.ALL);
        when(scopes.resolveForLedger(user)).thenReturn(scope);
        var access = new ArApAmountAccess(new PriceVisibility(permissions), users, scopes);
        var ledger = mock(ArApService.class);
        when(ledger.getFinanceRecordOverview(eq(factory), any())).thenReturn(Map.of(
                "totalReceivable", new BigDecimal("123.45"), "totalPayable", new BigDecimal("67.89"),
                "customerPrepayments", BigDecimal.ZERO, "ledgerEntryCount", 1, "hasLedgerEntries", true));
        var projection = new ArApReportProjection(access, ledger);
        var reports = mock(ReportService.class);
        when(reports.getFinanceReport(eq(factory), any(), any())).thenAnswer(call -> {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("reportMarker", "served"); projection.appendTo(report, factory); return report;
        });
        var jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secret", "test-only-signing-key-for-finance-report-contract");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(auth, "userRepository", users);
        var json = new ObjectMapper();
        var mvc = MockMvcBuilders.standaloneSetup(new ReportController(reports, null, null, null, null))
                .addInterceptors(auth, new PermissionInterceptor(permissions, users, json)).build();
        for (boolean platform : new boolean[]{true, false}) {
            String token = platform ? jwt.generatePlatformToken(42L, "platform", "platform_admin")
                    : jwt.generateToken(42L, factory, "finance", "finance_manager");
            var response = mvc.perform(get("/api/mobile/F006/reports/finance")
                    .header("Authorization", "Bearer " + token)).andReturn().getResponse();
            assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
            var data = json.readTree(response.getContentAsString()).path("data");
            assertThat(data.path("reportMarker").asText()).isEqualTo("served");
            if (platform) {
                assertThat(data.has("accountsReceivable")).isFalse();
                assertThat(data.has("accountsPayable")).isFalse();
                assertThat(data.path(ArApReportProjection.NOTICE).asText()).isNotBlank();
            } else {
                assertThat(data.path("accountsReceivable").decimalValue()).isEqualByComparingTo("123.45");
                assertThat(data.path("accountsPayable").decimalValue()).isEqualByComparingTo("67.89");
            }
        }
    }
}
