package com.cretas.aims.security;

import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.ReportController;
import com.cretas.aims.controller.SmartBIDashboardController;
import com.cretas.aims.controller.finance.ArApController;
import com.cretas.aims.dto.smartbi.ChartConfig;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.RankingItem;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.ArApTransactionType;
import com.cretas.aims.entity.enums.CounterpartyType;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.entity.finance.ArApTransaction;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.finance.ArApTransactionRepository;
import com.cretas.aims.repository.smartbi.SmartBiFinanceDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.finance.impl.ArApServiceImpl;
import com.cretas.aims.service.inventory.OpeningInventoryService;
import com.cretas.aims.service.report.ArApReportProjection;
import com.cretas.aims.service.smartbi.DepartmentAnalysisService;
import com.cretas.aims.service.smartbi.GoldDashboardBuilder;
import com.cretas.aims.service.smartbi.InventoryHealthAnalysisService;
import com.cretas.aims.service.smartbi.MetricCalculatorService;
import com.cretas.aims.service.smartbi.ProcurementAnalysisService;
import com.cretas.aims.service.smartbi.RecommendationService;
import com.cretas.aims.service.smartbi.RegionAnalysisService;
import com.cretas.aims.service.smartbi.SalesAnalysisService;
import com.cretas.aims.service.smartbi.SmartBIService;
import com.cretas.aims.service.smartbi.impl.FinanceAnalysisServiceImpl;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * B647 review r1: a platform token goes through the real JWT interceptor, the permission interceptor,
 * the real controllers and the real {@link ArApAmountAccess} / ledger service.
 * No response advice is installed here, so every withheld amount below is withheld by the ledger
 * decision itself (the advice layer has its own guard in PlatformArApAmountMaskContractTest).
 */
@SuppressWarnings("deprecation")
class PlatformFinanceDashboardAgingRealEntryContractTest {
    private static final String FACTORY = "F006";
    private static final String AMOUNT = "123.45";
    private static final List<String> AGING_AMOUNTS = List.of(
            "current", "days1_30", "days31_60", "days61_90", "days91_120", "days120plus", "total");
    private static final List<String> OVERVIEW_AMOUNTS = List.of(
            "totalReceivable", "totalPayable", "netPosition", "overdueReceivable", "overduePayable", "customerPrepayments");

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private MockMvc mvc;
    private String platform;
    private String finance;

    @BeforeEach
    void setUp() {
        var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class);
        var user = new User();
        user.setId(42L); user.setFactoryId(FACTORY); user.setRoleCode("finance_manager"); user.setIsActive(true);
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, FACTORY)).thenReturn(Optional.of(user));
        when(permissions.hasAnyPermission(eq(user), any(String[].class))).thenReturn(true);
        when(permissions.hasFreshFinanceRead(user)).thenReturn(true);
        when(permissions.hasPermission(user, PriceFieldResponseAdvice.FINANCE_READ_PERMISSION)).thenReturn(true);
        var scopes = mock(DataScopeResolver.class);
        var scope = mock(DataScopeContext.class);
        when(scope.getScope()).thenReturn(DataScope.ALL);
        when(scopes.resolveForLedger(user)).thenReturn(scope);
        var access = new ArApAmountAccess(new PriceVisibility(permissions), users, scopes);

        // The real ledger service over a stubbed repository: one open receivable of 123.45.
        var transactions = mock(ArApTransactionRepository.class);
        var invoice = new ArApTransaction();
        invoice.setId("ar-1"); invoice.setFactoryId(FACTORY);
        invoice.setTransactionType(ArApTransactionType.AR_INVOICE);
        invoice.setCounterpartyType(CounterpartyType.CUSTOMER);
        invoice.setCounterpartyId("customer-1"); invoice.setCounterpartyName("customer one");
        invoice.setAmount(new BigDecimal(AMOUNT)); invoice.setOutstandingAmount(new BigDecimal(AMOUNT));
        invoice.setDueDate(LocalDate.now().minusDays(15));
        when(transactions.findOverdueReceivables(eq(FACTORY), any())).thenReturn(List.of(invoice));
        when(transactions.sumReceivables(FACTORY)).thenReturn(new BigDecimal(AMOUNT));
        when(transactions.sumPayables(FACTORY)).thenReturn(new BigDecimal(AMOUNT));
        List<Object[]> byType = new java.util.ArrayList<>();
        byType.add(new Object[]{ArApTransactionType.AR_INVOICE, 1L, new BigDecimal(AMOUNT)});
        when(transactions.statisticsByType(FACTORY)).thenReturn(byType);
        var ledger = new ArApServiceImpl(transactions, mock(CustomerRepository.class), mock(SupplierRepository.class));
        ReflectionTestUtils.setField(ledger, "amountAccess", access);
        var arAp = new ArApController(ledger, json, mock(MobileService.class),
                mock(FactoryConfigService.class), mock(OpeningInventoryService.class));
        ReflectionTestUtils.setField(arAp, "amountAccess", access);

        // The real finance overview gate; only the SmartBI data readers behind it are stubbed.
        var financeAnalysis = spy(new FinanceAnalysisServiceImpl(mock(SmartBiFinanceDataRepository.class),
                mock(SmartBiSalesDataRepository.class), mock(MetricCalculatorService.class),
                mock(GoldFinanceClient.class), mock(GoldDashboardBuilder.class)));
        ReflectionTestUtils.setField(financeAnalysis, "arApAmounts", access);
        doReturn(List.of()).when(financeAnalysis).getProfitMetrics(anyString(), any(), any());
        doReturn(List.of()).when(financeAnalysis).getReceivableMetrics(anyString(), any());
        doReturn(ChartConfig.builder().title("profit_trend").build())
                .when(financeAnalysis).getProfitTrendChart(anyString(), any(), any(), any());
        doReturn(ChartConfig.builder().title("cost_structure").build())
                .when(financeAnalysis).getCostStructureChart(anyString(), any(), any());
        Map<String, Object> bucket = new LinkedHashMap<>();
        bucket.put("agingBucket", "31-60"); bucket.put("amount", new BigDecimal(AMOUNT));
        doReturn(ChartConfig.builder().title("receivable_aging").data(List.of(bucket)).build())
                .when(financeAnalysis).getReceivableAgingChart(anyString(), any());
        doReturn(List.of(RankingItem.builder().rank(1).name("customer one").value(new BigDecimal(AMOUNT)).build()))
                .when(financeAnalysis).getOverdueCustomerRanking(anyString(), any());
        var smartBi = mock(SmartBIService.class);
        when(smartBi.getExecutiveDashboard(eq(FACTORY), anyString())).thenReturn(DashboardResponse.builder().build());
        var dashboard = new SmartBIDashboardController(mock(SalesAnalysisService.class),
                mock(DepartmentAnalysisService.class), mock(RegionAnalysisService.class), financeAnalysis,
                mock(InventoryHealthAnalysisService.class), mock(ProcurementAnalysisService.class),
                mock(RecommendationService.class), smartBi, null, null);
        ReflectionTestUtils.setField(dashboard, "arApAmounts", access);

        // Report exit, same access object and same ledger: the dashboard exception must not reach it.
        var projection = new ArApReportProjection(access, ledger);
        var reports = mock(ReportService.class);
        when(reports.getFinanceReport(eq(FACTORY), any(), any())).thenAnswer(call -> {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("reportMarker", "served");
            projection.appendTo(report, FACTORY);
            return report;
        });

        var jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secret", "test-only-signing-key-for-finance-dashboard-contract");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(auth, "userRepository", users);
        mvc = MockMvcBuilders.standaloneSetup(arAp, dashboard, new ReportController(reports, null, null, null, null))
                .addInterceptors(auth, new PermissionInterceptor(permissions, users, json)).build();
        platform = jwt.generatePlatformToken(42L, "platform", "platform_admin");
        finance = jwt.generateToken(42L, FACTORY, "finance", "finance_manager");
    }

    @Test
    void platformAgingReturnsFactoryFinanceRowsWithAmountsWithheld() throws Exception {
        JsonNode visible = data("finance/aging?counterpartyType=CUSTOMER", finance);
        assertThat(visible).hasSize(1);
        assertThat(visible.at("/0/total").decimalValue()).isEqualByComparingTo(AMOUNT);
        assertThat(visible.at("/0/days1_30").decimalValue()).isEqualByComparingTo(AMOUNT);
        assertThat(visible.get(0).has("arApAmountNotice")).isFalse();

        var response = mvc.perform(get("/api/mobile/F006/finance/aging?counterpartyType=CUSTOMER")
                .header("Authorization", "Bearer " + platform)).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        JsonNode masked = json.readTree(body).path("data");
        assertThat(masked.size()).as("platform gets the rows factory finance gets: %s", body).isEqualTo(visible.size());
        assertThat(masked.at("/0/counterpartyId").asText()).isEqualTo(visible.at("/0/counterpartyId").asText())
                .isEqualTo("customer-1");
        for (String key : AGING_AMOUNTS) {
            JsonNode value = masked.get(0).path(key);
            assertThat(value.isNull() || value.isMissingNode()).as("platform aging %s must be withheld: %s", key, body).isTrue();
        }
        assertThat(body).doesNotContain(AMOUNT);
        assertThat(masked.at("/0/arApAmountNotice").asText()).isEqualTo(ArApAmountAccess.deniedMessage()).isNotBlank();
    }

    @Test
    void platformOverviewKeepsCountsAndWithholdsAmountsWithoutTheResponseAdvice() throws Exception {
        JsonNode visible = data("finance/overview", finance);
        assertThat(visible.path("totalReceivable").decimalValue()).isEqualByComparingTo(AMOUNT);
        assertThat(visible.at("/transactionsByType/0/amount").decimalValue()).isEqualByComparingTo(AMOUNT);
        assertThat(visible.path("overdueARCount").asLong()).isEqualTo(1);

        var response = mvc.perform(get("/api/mobile/F006/finance/overview")
                .header("Authorization", "Bearer " + platform)).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        JsonNode masked = json.readTree(body).path("data");
        assertThat(masked.path("overdueARCount").asLong()).as("counts stay: %s", body).isEqualTo(1);
        assertThat(masked.path("ledgerEntryCount").asLong()).isEqualTo(1);
        assertThat(masked.path("transactionsByType").size()).isEqualTo(visible.path("transactionsByType").size()).isEqualTo(1);
        assertThat(masked.at("/transactionsByType/0/count").asLong()).isEqualTo(1);
        for (String key : OVERVIEW_AMOUNTS) {
            JsonNode value = masked.path(key);
            assertThat(value.isNull() || value.isMissingNode()).as("platform overview %s must be withheld: %s", key, body).isTrue();
        }
        assertThat(body).doesNotContain(AMOUNT);
        assertThat(masked.path("arApAmountNotice").asText()).isEqualTo(ArApAmountAccess.deniedMessage()).isNotBlank();
    }

    @Test
    void platformDashboardKeepsReceivableAgingAndOverdueRankingWhileReportStaysMasked() throws Exception {
        // (A factory reader's dashboard additionally passes the sales/finance price projection, a different
        // gate with its own tests, so the factory control for this ledger gate is the report exit below.)
        JsonNode section = data("smart-bi/dashboard", platform).path("finance");
        // Must-happen reading: the finance section was really built and served.
        assertThat(section.at("/charts/profit_trend/title").asText()).as("finance section: %s", section).isEqualTo("profit_trend");
        assertThat(section.at("/charts/receivable_aging/data/0/amount").decimalValue())
                .as("platform dashboard receivable aging chart: %s", section).isEqualByComparingTo(AMOUNT);
        assertThat(section.at("/rankings/overdue_customers/0/value").decimalValue())
                .as("platform dashboard overdue customer ranking: %s", section).isEqualByComparingTo(AMOUNT);
        JsonNode notice = section.path("arApAmountNotice");
        assertThat(notice.isNull() || notice.isMissingNode()).as("platform dashboard carries no denial notice").isTrue();
        // Same platform token, same access object, right after the dashboard call: reports stay masked.
        JsonNode report = data("reports/finance", platform);
        assertThat(report.path("reportMarker").asText()).isEqualTo("served");
        assertThat(report.path("accountsReceivable").isNull()).isTrue();
        assertThat(report.path("accountsPayable").isNull()).isTrue();
        assertThat(report.toString()).doesNotContain(AMOUNT);
        assertThat(report.path(ArApReportProjection.NOTICE).asText()).isNotBlank();
        // Positive control for that exit: factory finance reads the amount through the same route.
        assertThat(data("reports/finance", finance).path("accountsReceivable").decimalValue()).isEqualByComparingTo(AMOUNT);
    }

    private JsonNode data(String path, String token) throws Exception {
        var response = mvc.perform(get("/api/mobile/F006/" + path).header("Authorization", "Bearer " + token))
                .andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        return json.readTree(body).path("data");
    }
}
