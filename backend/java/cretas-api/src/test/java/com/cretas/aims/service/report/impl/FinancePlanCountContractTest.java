package com.cretas.aims.service.report.impl;

import com.cretas.aims.controller.ReportController;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.i18n.RequestLocaleInterceptor;
import com.cretas.aims.repository.*;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.AIAnalysisService;
import com.cretas.aims.service.ProcessingService;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.impl.ReportServiceImpl;
import com.cretas.aims.service.report.ArApReportProjection;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.cretas.aims.service.processsecret.ProcessSecretLlmFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * LSM-COSTBI 第 12 项: 时间段成本分析屏「批次数量 / 平均单批成本」以前前端写死 0。
 * 财务报表现在给 planCount (结束时间在区间内的计划数, 与成本同口径) 和 avgCostPerPlan;
 * 有工艺保密时成本只算能看的计划, 计划数也只数能看的 (否则平均值分子分母不是同一组)。
 */
class FinancePlanCountContractTest {

    private final ProductionPlanRepository plans = mock(ProductionPlanRepository.class);
    private final LocalDateTime yesterday = LocalDate.now().minusDays(1).atTime(10, 0);
    private final List<ProductionPlan> planRows = List.of(
            costed(plan(SECRET_PLAN, SECRET, yesterday), SECRET_COST),
            costed(plan(NORMAL_PLAN, NORMAL, yesterday), NORMAL_COST),
            costed(plan("PL-N2", NORMAL2, yesterday), NORMAL2_COST));
    private final BigDecimal factoryWideTotal = SECRET_COST.add(NORMAL_COST).add(NORMAL2_COST);

    private static ProductionPlan costed(ProductionPlan plan, BigDecimal material) {
        plan.setActualMaterialCost(material);
        return plan;
    }

    private ProductionReportServiceImpl service(Set<String> protectedIds, long endedPlans) {
        return service(protectedIds, endedPlans, endedPlans, endedPlans, factoryWideTotal);
    }

    /**
     * @param createdPlans 按创建时间数的计划 (旧的「有没有生产」判据) —— 故意可以和完工数不同, 抓口径错位
     * @param costRecorded 完工计划里录了成本的个数
     */
    private ProductionReportServiceImpl service(Set<String> protectedIds, long endedPlans, long createdPlans,
                                                long costRecorded, BigDecimal materialSum) {
        when(plans.findByFactoryId(FACTORY)).thenReturn(planRows);
        when(plans.calculateMaterialCostBetweenDates(eq(FACTORY), any(), any())).thenReturn(materialSum);
        when(plans.countByFactoryIdAndCreatedAtBetween(eq(FACTORY), any(), any())).thenReturn(createdPlans);
        when(plans.countEndedBetweenDates(eq(FACTORY), any(), any())).thenReturn(endedPlans);
        when(plans.countCostRecordedEndedBetweenDates(eq(FACTORY), any(), any())).thenReturn(costRecorded);
        ShipmentRecordRepository shipments = mock(ShipmentRecordRepository.class);
        when(shipments.calculateTotalRevenue(eq(FACTORY), any(), any())).thenReturn(new BigDecimal("20000.00"));
        ProductionReportServiceImpl service = new ProductionReportServiceImpl(plans, mock(MaterialBatchRepository.class),
                mock(UserRepository.class), mock(EquipmentRepository.class), mock(SupplierRepository.class),
                mock(CustomerRepository.class), new AIAnalysisService(), mock(ProcessingService.class),
                mock(ProductionBatchRepository.class), mock(QualityInspectionRepository.class), shipments,
                mock(TimeClockRecordRepository.class), mock(ReworkRecordRepository.class), mock(SalesOrderRepository.class),
                mock(ProductionLineRepository.class), mock(FactorySettingsRepository.class));
        ReflectionTestUtils.setField(service, "llmCostScope", scope(protectedIds, planRows));
        ReflectionTestUtils.setField(service, "arApReportProjection", mock(com.cretas.aims.service.report.ArApReportProjection.class));
        return service;
    }

    private <T> T callAs(com.cretas.aims.security.AuthenticatedActor actor, java.util.function.Supplier<T> call) {
        try (var ignored = as(actor)) {
            return call.get();
        }
    }

    @Test
    void ownerSeesAllEndedPlans_andAverageIsTotalOverThatCount() throws Exception {
        ProductionReportServiceImpl service = service(Set.of(SECRET), 3);
        LocalDate from = LocalDate.now().minusDays(7);
        Map<String, Object> owner = callAs(owner(), () -> service.getFinanceReport(FACTORY, from, LocalDate.now()));

        assertThat(owner.get("planCount")).isEqualTo(3L);
        assertThat((BigDecimal) owner.get("avgCostPerPlan"))
                .isEqualByComparingTo(factoryWideTotal.divide(BigDecimal.valueOf(3), 2, java.math.RoundingMode.HALF_UP));
        verify(plans).countEndedBetweenDates(eq(FACTORY), eq(from.atStartOfDay()), eq(LocalDate.now().atTime(23, 59, 59)));
    }

    @Test
    void unauthorizedCaller_countsOnlyVisiblePlans_soAverageMatchesTheVisibleTotal() throws Exception {
        ProductionReportServiceImpl service = service(Set.of(SECRET), 3);
        LocalDate from = LocalDate.now().minusDays(7);
        Map<String, Object> colleague = callAs(sameFactoryUser(),
                () -> service.getFinanceReport(FACTORY, from, LocalDate.now()));

        BigDecimal visible = NORMAL_COST.add(NORMAL2_COST);
        assertThat((BigDecimal) colleague.get("totalCost")).isEqualByComparingTo(visible);
        assertThat(colleague.get("planCount")).isEqualTo(2L);   // 3 − 1 个保密计划
        assertThat((BigDecimal) colleague.get("avgCostPerPlan"))
                .isEqualByComparingTo(visible.divide(BigDecimal.valueOf(2), 2, java.math.RoundingMode.HALF_UP));
        assertThat(colleague.toString()).doesNotContain(SECRET_COST.toPlainString());
    }

    // #1911 终审 P1(a): 10 天前创建、窗口内完工、成本没录 —— 按创建时间数是 0, 旧判据会把成本写成 ¥0、平均 ¥0
    @Test
    void endedButCreatedBeforeWindow_withNoCost_isUnknown_notZero() throws Exception {
        ProductionReportServiceImpl service = service(Set.of(), 3, 0, 0, null);
        LocalDate from = LocalDate.now().minusDays(7);
        Map<String, Object> r = callAs(owner(), () -> service.getFinanceReport(FACTORY, from, LocalDate.now()));
        assertThat(r.get("planCount")).isEqualTo(3L);
        assertThat(r).containsKey("totalCost");
        assertThat(r.get("totalCost")).isNull();
        assertThat(r.get("materialCost")).isNull();
        assertThat(r.get("avgCostPerPlan")).isNull();
        assertThat(r.get("totalProfit")).isNull();
    }

    // #1911 终审 P1(b): 10 个完工只 2 个录了成本 (各 1000) —— 除以 10 得 ¥200 是把没录的当 0; 平均值不给, 说明原因
    @Test
    void someEndedPlansWithoutCost_averageIsNull_withReason() throws Exception {
        ProductionReportServiceImpl service = service(Set.of(), 10, 10, 2, new BigDecimal("2000"));
        LocalDate from = LocalDate.now().minusDays(7);
        Map<String, Object> r = callAs(owner(), () -> service.getFinanceReport(FACTORY, from, LocalDate.now()));
        assertThat(r.get("planCount")).isEqualTo(10L);
        assertThat((BigDecimal) r.get("totalCost")).isEqualByComparingTo("2000");
        assertThat(r.get("avgCostPerPlan")).isNull();
        assertThat((String) r.get("avgCostPerPlanNote")).isEqualTo("完工计划 10 个, 只有 2 个录了成本, 平均每计划成本算不出");
        // 阴性对照: 全录齐时给平均值, 不带说明
        ProductionReportServiceImpl all = service(Set.of(), 2, 2, 2, new BigDecimal("2000"));
        Map<String, Object> ok = callAs(owner(), () -> all.getFinanceReport(FACTORY, from, LocalDate.now()));
        assertThat((BigDecimal) ok.get("avgCostPerPlan")).isEqualByComparingTo("1000.00");
        assertThat(ok).doesNotContainKey("avgCostPerPlanNote");
    }

    @Test
    void financeEndpointLocalizesCountAndLedgerNotes() throws Exception {
        var service = service(Set.of(), 10, 10, 2, new BigDecimal("2000"));
        var access = mock(ArApAmountAccess.class);
        var decision = new ArApAmountAccess.Decision(FACTORY, owner(), ArApAmountAccess.Scope.FACTORY, List.of(), true);
        when(access.current(FACTORY)).thenReturn(decision);
        var ledger = mock(ArApService.class);
        when(ledger.getFinanceRecordOverview(FACTORY, decision))
                .thenReturn(Map.of("hasLedgerEntries", false, "ledgerEntryCount", 0));
        ReflectionTestUtils.setField(service, "arApReportProjection", new ArApReportProjection(access, ledger));
        var reports = new ReportServiceImpl(null, null, service, null, null);
        var controller = new ReportController(reports, null, null, plans, null);
        var resolver = new FactoryLocaleResolver(mock(UserRepository.class), mock(FactorySettingsRepository.class));
        var mvc = MockMvcBuilders.standaloneSetup(controller).addInterceptors(new RequestLocaleInterceptor(resolver)).build();
        var expected = Map.of(
                "zh-CN", List.of("完工计划 10 个, 只有 2 个录了成本, 平均每计划成本算不出",
                        "本厂尚未生成挂账单据（应收按已发货/已确认未收款挂账，应付按已入库/已确认未付款挂账）"),
                "it-IT", List.of("I costi sono stati registrati per soli 2 piani completati su 10, quindi non è possibile calcolare il costo medio per piano",
                        "Lo stabilimento non ha ancora registrazioni contabili (i crediti riguardano vendite spedite o confermate e non incassate, i debiti acquisti ricevuti o confermati e non pagati)"));
        try (var ignored = as(owner())) {
            for (var fixture : expected.entrySet()) {
                mvc.perform(get("/api/mobile/{factoryId}/reports/finance", FACTORY)
                                .header("Accept-Language", fixture.getKey()))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.planCount").value(10))
                        .andExpect(jsonPath("$.data.avgCostPerPlanNote").value(fixture.getValue().get(0)))
                        .andExpect(jsonPath("$.data.arApNote").value(fixture.getValue().get(1)));
            }
        }
    }

    @Test
    void noEndedPlans_averageIsNull_notZero() throws Exception {
        ProductionReportServiceImpl service = service(Set.of(), 0);
        LocalDate from = LocalDate.now().minusDays(7);
        Map<String, Object> r = callAs(owner(), () -> service.getFinanceReport(FACTORY, from, LocalDate.now()));
        assertThat(r.get("planCount")).isEqualTo(0L);
        assertThat(r).containsKey("avgCostPerPlan");
        assertThat(r.get("avgCostPerPlan")).isNull();
    }
}
