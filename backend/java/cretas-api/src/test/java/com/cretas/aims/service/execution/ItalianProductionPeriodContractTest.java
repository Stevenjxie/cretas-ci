package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.TimeRangeFilter;
import com.cretas.aims.config.ColloquialMappings;
import com.cretas.aims.config.TimeNormalizationRules;
import com.cretas.aims.service.impl.QueryPreprocessorServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

class ItalianProductionPeriodContractTest {
    private static final String QUESTION = "Quanti lotti sono stati prodotti in ottobre e quanti kg in totale?";
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 15, 12, 0);
    private final QueryPreprocessorServiceImpl preprocessor = new QueryPreprocessorServiceImpl(
            new TimeNormalizationRules(), new ColloquialMappings(), null, null, new ObjectMapper(), null, null);

    @Test
    void bothTurnsSupplyOctoberToDispatchWithoutChangingTheItalianQuestion() {
        for (String input : new String[]{QUESTION, "10月一共生产了多少批，总产量多少公斤"}) {
            var query = preprocessor.preprocessRulesOnly(input, NOW);
            assertTrue(query.hasTimeRange(), input);
            assertTrue(TimeRangeFilter.mentionsTime(input), input);
            assertEquals(LocalDate.of(2026, 10, 1), query.getPrimaryTimeRange().getStart().toLocalDate());
            assertEquals(LocalDate.of(2026, 10, 31), query.getPrimaryTimeRange().getEnd().toLocalDate());
            if (QUESTION.equals(input)) assertEquals(input.replace("?", ""), query.getFinalQuery());
        }
    }

    @Test
    void factoryClockDeterminesMostRecentMonthAndLeapYear() {
        var query = preprocessor.preprocessRulesOnly("Produzione in FEBBRAIO?", LocalDateTime.of(2025, 1, 1, 0, 0));
        assertTrue(TimeRangeFilter.mentionsTime(query.getOriginalInput()));
        assertEquals(LocalDate.of(2024, 2, 29), query.getPrimaryTimeRange().getEnd().toLocalDate());
    }

    @Test
    void relativeDayComparisonPreventsSingleOctoberFallback() {
        LocalDate today = LocalDate.of(2026, 12, 19);
        for (String input : new String[]{"Produzione in ottobre rispetto a oggi",
                "Rispetto a IERI, produzione in ottobre?",
                "Produzione in ottobre rispetto a domani",
                "Produzione in ottobre rispetto all'altro ieri",
                "Produzione in ottobre rispetto all'altroieri",
                "Produzione in ottobre rispetto ad avantieri",
                "Produzione in ottobre rispetto a dopodomani"}) {
            assertNull(TimeRangeFilter.explicitCalendarRange(input, today), input);
            assertFalse(preprocessor.preprocessRulesOnly(input, today.atStartOfDay()).hasTimeRange(), input);
            assertFalse(TimeRangeFilter.mentionsTime(input), input);
        }
    }

    @Test
    void relativeMonthComparisonPreventsSingleOctoberFallback() {
        for (String input : new String[]{"Produzione in ottobre rispetto al mese scorso",
                "Rispetto allo scorso MESE, produzione in ottobre?",
                "Produzione in ottobre rispetto a questo mese",
                "Produzione in ottobre rispetto ai mesi precedenti",
                "Produzione in ottobre rispetto a due mesi fa",
                "Rispetto a un MESE FA, produzione in ottobre?"}) {
            assertFalse(preprocessor.preprocessRulesOnly(input, NOW).hasTimeRange(), input);
            assertFalse(TimeRangeFilter.mentionsTime(input), input);
        }
        String single = "Produzione in ottobre";
        var query = preprocessor.preprocessRulesOnly(single, NOW);
        assertTrue(TimeRangeFilter.mentionsTime(single));
        assertEquals(LocalDate.of(2026, 10, 1), query.getPrimaryTimeRange().getStart().toLocalDate());
        assertEquals(LocalDate.of(2026, 10, 31), query.getPrimaryTimeRange().getEnd().toLocalDate());
    }

    @Test
    void pluralYearsPreventMostRecentOctoberFallback() {
        for (String input : new String[]{"Due anni fa quanti lotti sono stati prodotti in ottobre?",
                "Produzione in ottobre, due ANNI fa?"}) {
            assertFalse(preprocessor.preprocessRulesOnly(input, NOW).hasTimeRange(), input);
            assertFalse(TimeRangeFilter.mentionsTime(input), input);
        }
    }

    @Test
    void yearBeforeMonthPreventsMostRecentOctoberFallback() {
        for (String input : new String[]{"L'anno scorso quanti lotti sono stati prodotti in ottobre?",
                "Lo scorso anno, quanti lotti sono stati prodotti in ottobre?",
                "L’ANNO PROSSIMO, produzione in ottobre?"}) {
            assertFalse(preprocessor.preprocessRulesOnly(input, NOW).hasTimeRange(), input);
            assertFalse(TimeRangeFilter.mentionsTime(input), input);
        }
    }

    @Test
    void doesNotInferASingleMonthFromNamesSubstringsOrComparisons() {
        for (String input : new String[]{"Cliente Ottobre", "in ottobrefest", "in ottobre e novembre", "in ottobre scorso",
                QUESTION.replace("in ottobre", "in ottobre dello scorso anno")}) {
            assertFalse(TimeRangeFilter.mentionsTime(input), input);
            assertFalse(preprocessor.preprocessRulesOnly(input, NOW).hasTimeRange(), input);
        }
    }
}
