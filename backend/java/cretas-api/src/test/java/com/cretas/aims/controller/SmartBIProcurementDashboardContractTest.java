package com.cretas.aims.controller;

import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.KPICard;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.smartbi.FinanceAnalysisService;
import com.cretas.aims.service.smartbi.MetricCalculatorService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.smartbi.SmartBIService;
import com.cretas.aims.service.smartbi.impl.ProcurementAnalysisServiceImpl;
import com.cretas.aims.util.DateRangeUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SmartBIProcurementDashboardContractTest {
    private static final String FACTORY = "F006";
    private static final String ROOT = "/api/mobile/" + FACTORY + "/smart-bi/dashboard";
    private final LocalDate day = DateRangeUtils.getDateRangeByPeriod("month")[0];
    private final MaterialBatchRepository batches = mock(MaterialBatchRepository.class);
    private static final String ROLE = "procurement_manager";
    private final User user = mock(User.class);
    private final PriceVisibility prices = mock(PriceVisibility.class);
    private final ProcurementAnalysisServiceImpl procurement = new ProcurementAnalysisServiceImpl(
            batches, mock(SupplierRepository.class), mock(MetricCalculatorService.class));
    private MockMvc mvc;
    private final DashboardResponse sales = amountDashboard("salesAmount", 400);

    @BeforeEach
    void setUp() {
        var finance = mock(FinanceAnalysisService.class);
        when(finance.getFinanceOverview(eq(FACTORY), any(), any()))
                .thenReturn(amountDashboard("financeAmount", 250));
        var smartBI = mock(SmartBIService.class);
        when(smartBI.getExecutiveDashboard(FACTORY, "month")).thenReturn(sales);
        when(smartBI.getExecutiveDashboardForRange(FACTORY, day, day.plusDays(1))).thenReturn(sales);
        var controller = new SmartBIDashboardController(
                null, null, null, finance, null, procurement, null, smartBI, null, null);
        var users = mock(UserRepository.class);
        when(users.findByIdAndFactoryId(1L, FACTORY)).thenReturn(Optional.of(user));
        when(user.getRoleCode()).thenReturn(ROLE);
        when(user.getIsActive()).thenReturn(true);
        ReflectionTestUtils.setField(controller, "insightPrices", new InsightPriceAccess(users, prices));
        var advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "userRepository", users);
        ReflectionTestUtils.setField(advice, "permissionService", mock(PermissionService.class));
        ReflectionTestUtils.setField(advice, "priceVisibility", prices);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, FACTORY, ROLE);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(advice)
                .addFilters(new PriceSensitiveContextFilter())
                .defaultRequest(get(ROOT).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .build();
        when(batches.findByFactoryIdAndStatus(FACTORY, MaterialBatchStatus.AVAILABLE))
                .thenReturn(List.of(batch(day, BigDecimal.TEN, new BigDecimal("3"))));
    }

    @Test
    void mixedBatchesKeepCoverageAndExcludeMissingValuesFromMonetaryAggregates() throws Exception {
        givenMixedBatches();
        grant(true, true);

        mvc.perform(get(ROOT).param("period", "month"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.procurement.kpiCards[?(@.key == 'PROCUREMENT_AMOUNT')].rawValue", contains(30.0)))
                .andExpect(jsonPath("$.data.procurement.kpiCards[?(@.key == 'AVG_BATCH_AMOUNT')].rawValue", contains(30.0)))
                .andExpect(jsonPath("$.data.procurement.kpiCards[?(@.key == 'BATCH_COUNT')].rawValue", contains(3)))
                .andExpect(jsonPath("$.data.procurement.pricedBatchCount").value(1))
                .andExpect(jsonPath("$.data.procurement.unpricedBatchCount").value(2));

        var overview = procurement.getProcurementOverview(FACTORY, day, day.plusDays(1));
        assertThat(overview.getCharts().get("采购趋势").getData()).hasSize(1);
        assertThat(overview.getRankings().get("supplier").getFirst().getTarget()).isEqualByComparingTo("3");
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true"})
    void unifiedEndpointProjectsPurchaseIndependentlyOfSalesAndFinance(boolean purchase, boolean otherAmounts)
            throws Exception {
        grant(purchase, otherAmounts);

        var response = mvc.perform(get(ROOT).param("period", "month"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.procurement.kpiCards[?(@.key == 'BATCH_COUNT')].rawValue", contains(1)))
                .andExpect(jsonPath("$.data.procurement.pricedBatchCount").value(1))
                .andExpect(jsonPath("$.data.procurement.unpricedBatchCount").value(0));
        for (String section : List.of("sales", "finance")) {
            String amount = "$.data." + section + ".kpiCards[?(@.key == '" + section + "Amount')].rawValue";
            if (otherAmounts) {
                response.andExpect(jsonPath(amount, contains(section.equals("sales") ? 400 : 250)));
            } else {
                response.andExpect(jsonPath(amount).doesNotExist());
            }
        }

        String purchaseAmount = "$.data.procurement.kpiCards[?(@.key == 'PROCUREMENT_AMOUNT')].rawValue";
        String chartAmount = "$.data.procurement.charts['采购趋势'].data[0].amount";
        if (purchase) {
            response.andExpect(jsonPath(purchaseAmount, contains(30.0)))
                    .andExpect(jsonPath(chartAmount).value(30));
        } else {
            response.andExpect(jsonPath(purchaseAmount).doesNotExist())
                    .andExpect(jsonPath(chartAmount).doesNotExist())
                    .andExpect(jsonPath("$.data.procurement.amountsHidden").value(true));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bothExecutiveRoutesExposeTheSamePurchaseSummary(boolean purchase) throws Exception {
        givenMixedBatches();
        grant(purchase, !purchase);

        for (var request : List.of(get(ROOT + "/executive").param("period", "month"),
                get(ROOT + "/executive/custom").param("startDate", day.toString())
                        .param("endDate", day.plusDays(1).toString()))) {
            var response = mvc.perform(request).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.procurement.batchCount").value(3))
                    .andExpect(jsonPath("$.data.procurement.pricedBatchCount").value(1))
                    .andExpect(jsonPath("$.data.procurement.unpricedBatchCount").value(2))
                    .andExpect(jsonPath("$.data.procurement.amountsHidden").value(!purchase));
            if (purchase) {
                response.andExpect(jsonPath("$.data.procurement.totalAmount").value(30))
                        .andExpect(jsonPath("$.data.procurement.averageBatchAmount").value(30));
            } else {
                response.andExpect(jsonPath("$.data.procurement.totalAmount").value(nullValue()))
                        .andExpect(jsonPath("$.data.procurement.averageBatchAmount").value(nullValue()));
            }
        }
    }

    @Test
    void allUnpricedBatchesHaveCountsAndUnknownAmounts() throws Exception {
        when(batches.findByFactoryIdAndStatus(FACTORY, MaterialBatchStatus.AVAILABLE))
                .thenReturn(List.of(batch(day, null, BigDecimal.ONE)));
        grant(true, false);
        mvc.perform(get(ROOT + "/executive").param("period", "month"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.procurement.batchCount").value(1))
                .andExpect(jsonPath("$.data.procurement.pricedBatchCount").value(0))
                .andExpect(jsonPath("$.data.procurement.unpricedBatchCount").value(1))
                .andExpect(jsonPath("$.data.procurement.totalAmount").value(nullValue()))
                .andExpect(jsonPath("$.data.procurement.averageBatchAmount").value(nullValue()));
    }

    private void givenMixedBatches() {
        when(batches.findByFactoryIdAndStatus(FACTORY, MaterialBatchStatus.AVAILABLE))
                .thenReturn(List.of(batch(day, BigDecimal.TEN, new BigDecimal("3")),
                        batch(day.plusDays(1), null, BigDecimal.ONE), batch(day.plusDays(1), BigDecimal.TEN, null)));
    }

    private void grant(boolean purchase, boolean salesOrFinance) {
        when(prices.canView(user, PriceSensitive.PURCHASE)).thenReturn(purchase);
        when(prices.canView(user, PriceSensitive.SALES_OR_FINANCE)).thenReturn(salesOrFinance);
    }

    private static MaterialBatch batch(LocalDate date, BigDecimal price, BigDecimal quantity) {
        var batch = new MaterialBatch();
        batch.setReceiptDate(date);
        batch.setSupplierId("S001");
        batch.setMaterialTypeId("M001");
        batch.setUnitPrice(price);
        batch.setReceiptQuantity(quantity);
        batch.setStatus(MaterialBatchStatus.AVAILABLE);
        return batch;
    }

    private static DashboardResponse amountDashboard(String key, int amount) {
        return DashboardResponse.builder().kpiCards(List.of(KPICard.builder()
                .key(key).title("金额").unit("元").rawValue(BigDecimal.valueOf(amount)).build())).build();
    }
}
