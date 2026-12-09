package com.cretas.aims.security;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.SmartBIDashboardController;
import com.cretas.aims.controller.finance.ArApController;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.entity.enums.ArApTransactionType;
import com.cretas.aims.entity.enums.CounterpartyType;
import com.cretas.aims.entity.finance.ArApTransaction;
import com.cretas.aims.entity.smartbi.SmartBiFinanceData;
import com.cretas.aims.entity.smartbi.enums.RecordType;
import com.cretas.aims.repository.*;
import com.cretas.aims.repository.finance.ArApTransactionRepository;
import com.cretas.aims.repository.smartbi.*;
import com.cretas.aims.service.*;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.finance.impl.ArApServiceImpl;
import com.cretas.aims.service.smartbi.*;
import com.cretas.aims.service.smartbi.chart.AdaptiveChartGenerator;
import com.cretas.aims.service.smartbi.impl.FinanceAnalysisServiceImpl;
import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class PlatformFinanceDashboardAgingRealEntryContractTest {
    @Test
    void platformAgingIsMaskedWithSameRows() throws Exception { exercise(true); }

    @Test
    void platformDashboardShowsAgingAndOverdueAmounts() throws Exception { exercise(false); }

    private void exercise(boolean aging) throws Exception {
        var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class);
        var user = new User(); user.setId(42L); user.setFactoryId("F006"); user.setRoleCode("finance_manager"); user.setIsActive(true);
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, "F006")).thenReturn(Optional.of(user));
        when(permissions.hasAnyPermission(eq(user), any(String[].class))).thenReturn(true);
        when(permissions.hasFreshFinanceRead(user)).thenReturn(true);
        var scopes = mock(DataScopeResolver.class); var scope = mock(DataScopeContext.class);
        when(scope.getScope()).thenReturn(DataScope.ALL); when(scopes.resolveForLedger(user)).thenReturn(scope);
        var prices = new PriceVisibility(permissions);
        var access = new ArApAmountAccess(prices, users, scopes);
        var transactions = mock(ArApTransactionRepository.class);
        var invoice = new ArApTransaction(); invoice.setId("a"); invoice.setFactoryId("F006");
        invoice.setTransactionType(ArApTransactionType.AR_INVOICE); invoice.setCounterpartyType(CounterpartyType.CUSTOMER);
        invoice.setCounterpartyId("c"); invoice.setCounterpartyName("customer"); invoice.setAmount(new BigDecimal("123.45"));
        invoice.setOutstandingAmount(new BigDecimal("123.45"));
        when(transactions.findOverdueReceivables(eq("F006"), any())).thenReturn(List.of(invoice));
        var ledger = new ArApServiceImpl(transactions, mock(CustomerRepository.class), mock(SupplierRepository.class));
        ReflectionTestUtils.setField(ledger, "amountAccess", access);
        var json = new ObjectMapper().findAndRegisterModules();
        var ar = new ArApController(ledger, json, mock(MobileService.class), mock(FactoryConfigService.class), mock(com.cretas.aims.service.inventory.OpeningInventoryService.class));
        ReflectionTestUtils.setField(ar, "amountAccess", access);

        var financeRows = mock(SmartBiFinanceDataRepository.class);
        var row = new SmartBiFinanceData(); row.setRecordType(RecordType.AR); row.setCustomerName("customer");
        row.setReceivableAmount(new BigDecimal("123.45")); row.setAgingDays(45); row.setRecordDate(LocalDate.now());
        when(financeRows.findByFactoryIdAndRecordTypeAndRecordDateBetween(eq("F006"), any(), any(), any()))
                .thenAnswer(c -> c.getArgument(1) == RecordType.AR ? List.of(row) : List.of());
        var finance = new FinanceAnalysisServiceImpl(financeRows, mock(SmartBiSalesDataRepository.class), mock(MetricCalculatorService.class), mock(GoldFinanceClient.class), mock(GoldDashboardBuilder.class));
        ReflectionTestUtils.setField(finance, "arApAmounts", access);
        var dashboard = new SmartBIDashboardController(mock(SalesAnalysisService.class), mock(DepartmentAnalysisService.class), mock(RegionAnalysisService.class), finance,
                mock(InventoryHealthAnalysisService.class), mock(ProcurementAnalysisService.class), mock(RecommendationService.class), null,
                mock(AdaptiveChartGenerator.class), mock(DynamicAnalysisService.class));
        ReflectionTestUtils.setField(dashboard, "arApAmounts", access);
        var jwt = new JwtUtil(); ReflectionTestUtils.setField(jwt, "secret", "test-only-signing-key-for-finance-dashboard-contract"); ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        var auth = new JwtAuthInterceptor(); ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class)); ReflectionTestUtils.setField(auth, "userRepository", users);
        var advice = new PriceFieldResponseAdvice(); ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users); ReflectionTestUtils.setField(advice, "priceVisibility", prices);
        var mvc = MockMvcBuilders.standaloneSetup(ar, dashboard).setControllerAdvice(advice)
                .addInterceptors(auth, new PermissionInterceptor(permissions, users, json)).build();
        String platform = jwt.generatePlatformToken(42L, "platform", "platform_admin");
        String factory = jwt.generateToken(42L, "F006", "finance", "finance_manager");
        if (aging) {
        var factoryAging = mvc.perform(get("/api/mobile/F006/finance/aging?counterpartyType=CUSTOMER").header("Authorization", "Bearer " + factory)).andReturn().getResponse();
        var platformAging = mvc.perform(get("/api/mobile/F006/finance/aging?counterpartyType=CUSTOMER").header("Authorization", "Bearer " + platform)).andReturn().getResponse();
        assertThat(factoryAging.getStatus()).isEqualTo(200); assertThat(platformAging.getStatus()).isEqualTo(200);
        var visible = json.readTree(factoryAging.getContentAsString()).path("data");
        var masked = json.readTree(platformAging.getContentAsString()).path("data");
        assertThat(visible.size()).isEqualTo(1); assertThat(masked.size()).isEqualTo(visible.size());
        assertThat(visible.get(0).path("total").decimalValue()).isEqualByComparingTo("123.45");
        assertThat(masked.get(0).path("total").isNull()).isTrue(); assertThat(masked.get(0).path("arApAmountNotice").asText()).isNotBlank();
        return;
        }
        var response = mvc.perform(get("/api/mobile/F006/smart-bi/dashboard").header("Authorization", "Bearer " + platform)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        var result = json.readTree(response.getContentAsString()).path("data").path("finance");
        assertThat(result.path("charts").path("应收账款账龄分布").path("data").toString()).contains("123.45");
        assertThat(result.path("rankings").path("overdue_customers").get(0).path("value").decimalValue()).isEqualByComparingTo("123.45");
    }
}
