package com.cretas.aims.service.report.impl;

import com.cretas.aims.service.ProcessingService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * B484-RETEST-JAVA: period=year 原来被丢弃, 控制器 days 默认 30 ⇒ 前端「全部历史」只拿到 30 天。
 * 断言走产品入口 getTrendsDashboard, 看真正传给 ProcessingService 的天数。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TrendDaysFromPeriodContractTest {

    @Mock ProcessingService processingService;
    @InjectMocks ProductionReportServiceImpl service;

    @Test
    void yearWithoutDaysLooksBack365Days() {
        service.getTrendsDashboard("F1", "year", "production", null);
        verify(processingService).getTrendAnalysis("F1", "production", 365);
    }

    @Test
    void otherPeriodsMapToTheirRange() {
        service.getTrendsDashboard("F1", "week", "production", null);
        verify(processingService).getTrendAnalysis("F1", "production", 7);
        service.getTrendsDashboard("F1", "quarter", "production", null);
        verify(processingService).getTrendAnalysis("F1", "production", 90);
        service.getTrendsDashboard("F1", "month", "production", null);
        service.getTrendsDashboard("F1", "weird", "production", null);
        verify(processingService, times(2)).getTrendAnalysis("F1", "production", 30);
    }

    @Test
    void explicitDaysWinOverPeriod() {
        service.getTrendsDashboard("F1", "month", "production", 365);
        verify(processingService).getTrendAnalysis("F1", "production", 365);
    }
}
