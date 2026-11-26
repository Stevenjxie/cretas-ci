package com.cretas.aims.ai.tool.impl.report;

import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.service.integration.ExternalIntegrationService;
import com.cretas.aims.service.integration.ExternalSystem;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** B477: 外部(黑湖)来源工厂在本系统无生产记录时, REPORT_PRODUCTION 不得回「总产量: 0 kg」。 */
class ReportProductionExternalSourceContractTest {

    private final ReportService reportService = mock(ReportService.class);
    private final ExternalIntegrationService external = mock(ExternalIntegrationService.class);
    private final ReportProductionTool tool = new ReportProductionTool();

    ReportProductionExternalSourceContractTest() {
        ReflectionTestUtils.setField(tool, "reportService", reportService);
        ReflectionTestUtils.setField(tool, "externalIntegrationService", external);
        ReflectionTestUtils.setField(tool, "clock", Clock.fixed(Instant.parse("2026-11-24T16:00:00Z"), ZoneOffset.UTC));
    }

    private Map<String, Object> zeroReport() {
        Map<String, Object> m = new HashMap<>();
        m.put("totalOutput", BigDecimal.ZERO);
        m.put("dailyOutput", List.of());
        return m;
    }

    private Map<String, Object> run(String factoryId) {
        return ReflectionTestUtils.invokeMethod(tool, "doExecute", factoryId,
                new HashMap<String, Object>(Map.of("period", "week")), Map.of());
    }

    private String reply(Map<String, Object> toolResult) {
        return new ResultFormatterServiceImpl().format(IntentExecuteResponse.builder()
                .intentCode("REPORT_PRODUCTION").intentCategory("REPORT").status("SUCCESS")
                .resultData(toolResult).build());
    }

    @Test
    void externalSourceFactoryWithNoLocalOutputIsToldTheTruthNotZero() {
        when(reportService.getProductionReport(eq("LIUSHANMEN"), any(), any())).thenReturn(zeroReport());
        when(external.hasActiveIntegration("LIUSHANMEN", ExternalSystem.BLACKLAKE)).thenReturn(true);

        String text = reply(run("LIUSHANMEN"));

        assertThat(text).doesNotContain("0 kg").doesNotContain("总产量");
        assertThat(text).contains("外部系统").contains("SmartBI");
    }

    @Test
    void internalFactoryWithZeroOutputStillReportsItsOwnZero() {
        // 阴性对照: 没有外部授权的厂, 0 仍是本系统的真实读数
        when(reportService.getProductionReport(eq("F006"), any(), any())).thenReturn(zeroReport());
        when(external.hasActiveIntegration("F006", ExternalSystem.BLACKLAKE)).thenReturn(false);

        assertThat(reply(run("F006"))).contains("总产量: 0 kg");
    }

    @Test
    void externalSourceFactoryNeverAnswersFromLocalTables() {
        // B476 改口径: 有 ACTIVE 黑湖授权 = 生产数据在黑湖, 本系统表的数字 (哪怕非 0) 不是这家的产量;
        // 黑湖读不到 (此处没有 client) 时如实报错, 不拿本系统数字顶上。成功路径见 BlacklakeSourceRoutingContractTest。
        Map<String, Object> m = zeroReport();
        m.put("totalOutput", new BigDecimal("120.5"));
        when(reportService.getProductionReport(eq("LIUSHANMEN"), any(), any())).thenReturn(m);
        when(external.hasActiveIntegration("LIUSHANMEN", ExternalSystem.BLACKLAKE)).thenReturn(true);

        assertThat(reply(run("LIUSHANMEN"))).doesNotContain("120.5").contains("没能读到黑湖数据");
        org.mockito.Mockito.verifyNoInteractions(reportService);
    }
}
