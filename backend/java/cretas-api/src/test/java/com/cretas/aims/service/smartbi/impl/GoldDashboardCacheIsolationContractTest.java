package com.cretas.aims.service.smartbi.impl;

import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.KPICard;
import com.cretas.aims.entity.smartbi.SmartBiAnalysisCache;
import com.cretas.aims.repository.smartbi.SmartBiAnalysisCacheRepository;
import com.cretas.aims.repository.smartbi.SmartBiBillingConfigRepository;
import com.cretas.aims.repository.smartbi.SmartBiQueryHistoryRepository;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiUsageRecordRepository;
import com.cretas.aims.service.smartbi.DepartmentAnalysisService;
import com.cretas.aims.service.smartbi.FinanceAnalysisService;
import com.cretas.aims.service.smartbi.RecommendationService;
import com.cretas.aims.service.smartbi.RegionAnalysisService;
import com.cretas.aims.service.smartbi.SalesAnalysisService;
import com.cretas.aims.service.smartbi.SmartBIIntentService;
import com.cretas.aims.service.smartbi.SmartBIPromptService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GoldDashboardCacheIsolationContractTest {
    @Test
    void sameFactoryAndPeriodKeepsGoldAndOrdinaryDashboardCachesSeparate() {
        String factory = "F_CACHE_CONTRACT";
        String period = "month";
        var sales = mock(SalesAnalysisService.class);
        var salesData = mock(SmartBiSalesDataRepository.class);
        var cache = mock(SmartBiAnalysisCacheRepository.class);
        Map<String, SmartBiAnalysisCache> stored = new HashMap<>();

        when(sales.servesGoldPrimary(factory)).thenReturn(true, false, true, false);
        when(sales.getSalesOverview(eq(factory), any(), any()))
                .thenReturn(dashboard("gold"), dashboard("ordinary"));
        when(salesData.countByFactoryIdAndDateRange(eq(factory), any(), any())).thenReturn(1L);
        when(cache.findByFactoryIdAndCacheKey(eq(factory), anyString()))
                .thenAnswer(call -> Optional.ofNullable(stored.get(call.getArgument(1, String.class).replace(":gold-primary", ""))));
        when(cache.findIncludingDeletedByFactoryIdAndCacheKey(eq(factory), anyString()))
                .thenAnswer(call -> Optional.ofNullable(stored.get(call.getArgument(1, String.class).replace(":gold-primary", ""))));
        when(cache.save(any(SmartBiAnalysisCache.class))).thenAnswer(call -> {
            var row = call.getArgument(0, SmartBiAnalysisCache.class);
            stored.put(row.getCacheKey().replace(":gold-primary", ""), row);
            return row;
        });

        var service = new SmartBIServiceImpl(sales, mock(DepartmentAnalysisService.class),
                mock(RegionAnalysisService.class), mock(FinanceAnalysisService.class),
                mock(SmartBIIntentService.class), mock(SmartBIPromptService.class),
                mock(RecommendationService.class), cache, mock(SmartBiUsageRecordRepository.class),
                mock(SmartBiBillingConfigRepository.class), mock(SmartBiQueryHistoryRepository.class),
                salesData, new ObjectMapper().findAndRegisterModules());
        try {
            for (String source : List.of("gold", "ordinary", "gold", "ordinary")) {
                assertEquals(source, service.getExecutiveDashboard(factory, period).getKpiCards().get(0).getKey());
            }
            verify(sales, times(2)).getSalesOverview(eq(factory), any(), any());
            assertEquals(2, stored.size());
        } finally {
            service.shutdownExecutor();
        }
    }

    private static DashboardResponse dashboard(String source) {
        return DashboardResponse.builder().kpiCards(List.of(KPICard.builder().key(source).build())).build();
    }
}
