package com.cretas.aims.service.reports;

import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.entity.AIAnalysisResult;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.config.AIReportPromptConfigRepository;
import com.cretas.aims.service.AIEnterpriseService;
import com.cretas.aims.service.AIReportScheduler;
import com.cretas.aims.service.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OperatingReportBusyRetryContractTest {
    private final AIReportScheduler scheduler = new AIReportScheduler();
    private final PythonLLMClient model = mock(PythonLLMClient.class);
    private final OperatingReportCodec codec = new OperatingReportCodec(new ObjectMapper());
    private final List<AIAnalysisResult> rows = new ArrayList<>();
    private final LocalDate day = LocalDate.now();
    private final BusinessException busy = new BusinessException("busy").withCode("LOCAL_MODEL_BUSY");

    @BeforeEach void wire() throws Exception {
        var factories = mock(FactoryRepository.class);
        Factory factory = new Factory();
        factory.setId("SYNTH-A");
        factory.setType(FactoryType.FACTORY);
        factory.setIsActive(true);
        when(factories.findByIsActiveTrue()).thenReturn(List.of(factory));
        when(factories.findById("SYNTH-A")).thenReturn(Optional.of(factory));
        var repository = mock(AIAnalysisResultRepository.class);
        when(repository.saveAndFlush(any(AIAnalysisResult.class))).thenAnswer(call -> {
            AIAnalysisResult row = call.getArgument(0);
            if (row.getId() == null) {
                rows.add(row);
                row.setId((long) rows.size());
            } else {
                rows.set(row.getId().intValue() - 1, row);
            }
            return row;
        });
        when(repository.findByFactoryIdAndReportTypeAndPeriodStartGreaterThanEqualAndPeriodEndLessThanEqual(
                "SYNTH-A", "daily", day.atStartOfDay(), day.atTime(23,59,59))).thenReturn(rows);
        when(repository.findById(1L)).thenAnswer(call -> Optional.of(rows.get(0)));
        var collector = mock(OperatingReportCollector.class);
        when(collector.collect(any(), eq("daily"), eq(day), eq(day))).thenReturn(
                new OperatingReportAssembler.Input("daily", day, day, day+"T20:00:00", List.of(),
                        Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of(), Map.of(), List.of(), Map.of()));
        var generator = new OperatingReportGenerator(factories, mock(PermissionService.class), collector,
                new OperatingReportAssembler(), codec, new OperatingReportStore(repository, codec), model,
                mock(AIReportPromptConfigRepository.class));
        var service = new AIEnterpriseService();
        ReflectionTestUtils.setField(service, "operatingReports", generator);
        var locale = mock(FactoryLocaleResolver.class);
        when(locale.factoryLanguage("SYNTH-A")).thenReturn("zh-CN");
        ReflectionTestUtils.setField(scheduler, "localeResolver", locale);
        ReflectionTestUtils.setField(scheduler, "factoryRepository", factories);
        ReflectionTestUtils.setField(scheduler, "aiEnterpriseService", service);
    }

    private OperatingReportSnapshot snapshot() {
        assertEquals(1, rows.size());
        assertEquals(1L, rows.get(0).getId());
        return codec.decode(rows.get(0).getAnalysisText()).orElseThrow();
    }

    // Advance the actual Spring schedules without sleeping or contacting the model.
    private void restOfEvening() throws Exception {
        for (var method : AIReportScheduler.class.getDeclaredMethods()) {
            if (!method.getName().equals("retryBusyDailyReports")) continue;
            var scheduled = method.getAnnotation(Scheduled.class);
            if (scheduled == null || scheduled.cron().isEmpty()) continue;
            var cron = CronExpression.parse(scheduled.cron());
            var time = day.atTime(20, 0);
            while ((time = cron.next(time)) != null && time.toLocalDate().equals(day)) {
                assertTrue(List.of(10, 20, 30).contains(time.getMinute()) && time.getHour() == 20);
                method.invoke(scheduler);
            }
        }
    }

    @Test void busyThenSuccessReplacesOriginalAndStops() throws Exception {
        when(model.chatForAnalysis(any(), anyString(), anyString(), isNull()))
                .thenThrow(busy).thenReturn(OperatingReportTestResponse.completed());
        scheduler.generateDailyReportsForAllFactories();
        assertEquals(OperatingReportSnapshot.Failure.MODEL_BUSY, snapshot().failure());
        restOfEvening();
        assertEquals(OperatingReportSnapshot.Status.SUCCESS, snapshot().status());
        assertNull(snapshot().failure());
        verify(model, times(2)).chatForAnalysis(any(), anyString(), anyString(), isNull());
    }

    @Test void exhaustedBusyRemainsOneRealFailure() throws Exception {
        when(model.chatForAnalysis(any(), anyString(), anyString(), isNull())).thenThrow(busy);
        scheduler.generateDailyReportsForAllFactories();
        restOfEvening();
        verify(model, times(4)).chatForAnalysis(any(), anyString(), anyString(), isNull());
        assertEquals(OperatingReportSnapshot.Status.FAILED, snapshot().status());
        assertEquals(OperatingReportSnapshot.Failure.MODEL_BUSY, snapshot().failure());
        assertTrue(snapshot().insights().isEmpty());
    }

    @Test void otherFailureDoesNotRetry() throws Exception {
        when(model.chatForAnalysis(any(), anyString(), anyString(), isNull()))
                .thenThrow(new BusinessException("unavailable").withCode("LOCAL_MODEL_UNAVAILABLE"));
        scheduler.generateDailyReportsForAllFactories();
        restOfEvening();
        verify(model).chatForAnalysis(any(), anyString(), anyString(), isNull());
        assertEquals(OperatingReportSnapshot.Failure.MODEL_UNAVAILABLE, snapshot().failure());
    }

    @Test void manualBusyRecordIsNeverReplaced() throws Exception {
        when(model.chatForAnalysis(any(), anyString(), anyString(), isNull())).thenThrow(busy);
        scheduler.generateDailyReportsForAllFactories();
        rows.get(0).setIsAutoGenerated(false);
        restOfEvening();
        verify(model).chatForAnalysis(any(), anyString(), anyString(), isNull());
        assertEquals(OperatingReportSnapshot.Failure.MODEL_BUSY, snapshot().failure());
    }

    @Test void changedFailureReplacesBusyAndStops() throws Exception {
        when(model.chatForAnalysis(any(), anyString(), anyString(), isNull())).thenThrow(busy)
                .thenThrow(new BusinessException("unavailable").withCode("LOCAL_MODEL_UNAVAILABLE"));
        scheduler.generateDailyReportsForAllFactories();
        restOfEvening();
        verify(model, times(2)).chatForAnalysis(any(), anyString(), anyString(), isNull());
        assertEquals(OperatingReportSnapshot.Failure.MODEL_UNAVAILABLE, snapshot().failure());
    }
}
