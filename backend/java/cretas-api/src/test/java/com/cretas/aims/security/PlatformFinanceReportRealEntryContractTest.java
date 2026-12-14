package com.cretas.aims.security;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.ReportController;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.report.ArApReportProjection;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class PlatformFinanceReportRealEntryContractTest {
    @ParameterizedTest
    @CsvSource({
            "finance_manager,true,,true",
            "cashier,false,,true",
            "viewer,false,,false",
            "viewer,false,true,true",
            "cashier,false,false,false"
    })
    void reportChecksAmountsSeparatelyFromModuleRead(String role, boolean financeColumns,
                                                     Boolean override, boolean visible) throws Exception {
        String factory = "F006";
        var users = mock(UserRepository.class);
        var permissions = spy(new PermissionServiceImpl());
        var user = new User();
        user.setId(42L); user.setFactoryId(factory); user.setRoleCode(role); user.setIsActive(true);
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, factory)).thenReturn(Optional.of(user));
        doReturn(true).when(permissions).hasAnyPermission(eq(user), any(String[].class));
        doReturn(true).when(permissions).hasFreshFinanceRead(user);
        // Exercise the real configurable AR/AP defaults even for a read-only cashier.
        doReturn(financeColumns).when(permissions).hasPermission(user, PriceFieldResponseAdvice.FINANCE_READ_PERMISSION);
        if (override != null) {
            doReturn(override).when(permissions).hasPermission(user, PermissionService.AR_AP_AMOUNT_VIEW_PERMISSION);
        }
        var scopes = mock(DataScopeResolver.class);
        var scope = mock(DataScopeContext.class);
        when(scope.getScope()).thenReturn(DataScope.ALL);
        when(scopes.resolveForLedger(user)).thenReturn(scope);
        var access = new ArApAmountAccess(new PriceVisibility(permissions), users, scopes);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, user.getId(), factory, role);
        var snapshot = ToolReadAccess.resolve(null, access, factory, actor, true);
        assertThat(snapshot.ledger().visible()).isEqualTo(visible);
        var changed = new ArApAmountAccess.Decision(factory, actor,
                visible ? ArApAmountAccess.Scope.DENIED : ArApAmountAccess.Scope.FACTORY, java.util.List.of());
        assertThat(snapshot.fingerprint()).isNotEqualTo(new ToolReadAccess(factory, actor, null, changed).fingerprint());
        var ledger = mock(ArApService.class);
        when(ledger.getFinanceRecordOverview(eq(factory), any())).thenReturn(Map.of(
                "totalReceivable", new BigDecimal("123.45"), "totalPayable", new BigDecimal("67.89"),
                "customerPrepayments", new BigDecimal("9.87"), "ledgerEntryCount", 1, "hasLedgerEntries", true));
        var projection = new ArApReportProjection(access, ledger);
        var reports = mock(ReportService.class);
        when(reports.getFinanceReport(eq(factory), any(), any())).thenAnswer(call -> {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("reportMarker", "served"); projection.appendTo(report, factory); return report;
        });
        when(reports.getCustomReport(factory, Map.of("reportType", "finance"))).thenAnswer(call -> {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("planCount", 3);
            projection.appendTo(report, factory);
            return Map.of("data", report);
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
        var priceMask = new PriceMaskResolver(mock(MobileService.class), users, permissions);
        var mvc = MockMvcBuilders.standaloneSetup(new ReportController(reports, priceMask, null, null, null))
                .addInterceptors(auth, new PermissionInterceptor(permissions, users, json)).build();
        for (boolean platform : new boolean[]{false, true}) {
            clearInvocations(ledger);
            String token = platform ? jwt.generatePlatformToken(42L, "platform", "platform_admin")
                    : jwt.generateToken(42L, factory, "finance", role);
            var response = mvc.perform(get("/api/mobile/F006/reports/finance")
                    .header("Authorization", "Bearer " + token)).andReturn().getResponse();
            assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
            var data = json.readTree(response.getContentAsByteArray()).path("data");
            assertThat(data.path("reportMarker").asText()).isEqualTo("served");
            var customResponse = mvc.perform(post("/api/mobile/F006/reports/custom")
                    .header("Authorization", "Bearer " + token)
                    .contentType("application/json").content("{\"reportType\":\"finance\"}"))
                    .andReturn().getResponse();
            assertThat(customResponse.getStatus()).as(customResponse.getContentAsString()).isEqualTo(200);
            var custom = json.readTree(customResponse.getContentAsByteArray()).required("data").required("data");
            assertThat(custom.required("planCount").intValue()).isEqualTo(3);
            assertThat(custom.path(ArApReportProjection.NOTICE)).isEqualTo(data.path(ArApReportProjection.NOTICE));
            for (String key : java.util.List.of("accountsReceivable", "accountsPayable", "customerPrepayments")) {
                if (platform || !visible) assertThat(custom.has(key)).as(key).isFalse();
                else assertThat(custom.required(key)).as(key).isEqualTo(data.required(key));
            }
            if (platform || !visible) {
                for (String key : java.util.List.of("accountsReceivable", "accountsPayable", "customerPrepayments")) {
                    assertThat(data.path(key).isNull()).as("%s %s", key, data).isTrue();
                }
                assertThat(data.has("arApLedgerEntryCount")).isFalse();
                assertThat(data.has("hasArApLedgerEntries")).isFalse();
                assertThat(data.path(ArApReportProjection.NOTICE).asText()).isEqualTo(ArApAmountAccess.deniedMessage());
                verifyNoInteractions(ledger);
            } else {
                assertThat(data.path("accountsReceivable").decimalValue()).isEqualByComparingTo("123.45");
                assertThat(data.path("accountsPayable").decimalValue()).isEqualByComparingTo("67.89");
                assertThat(data.path("customerPrepayments").decimalValue()).isEqualByComparingTo("9.87");
                assertThat(data.has(ArApReportProjection.NOTICE)).isFalse();
            }
        }
    }
}
