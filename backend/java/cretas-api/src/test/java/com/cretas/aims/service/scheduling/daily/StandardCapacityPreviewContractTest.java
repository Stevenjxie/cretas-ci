package com.cretas.aims.service.scheduling.daily;

import com.cretas.aims.controller.SchedulingController;
import com.cretas.aims.dto.scheduling.StandardCapacityPreview;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionLine;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionLineRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.utils.FactoryAccessValidator;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StandardCapacityPreviewContractTest {
    private static final LocalDate START = LocalDate.of(2026, 12, 14);

    private StandardCapacityPreview preview(String daily, String unit, String history, int days, boolean otherLine) {
        var plans = mock(ProductionPlanRepository.class);
        var lines = mock(ProductionLineRepository.class);
        var products = mock(ProductTypeRepository.class);
        var receipts = mock(FinishedGoodsBatchRepository.class);
        var reader = mock(ScheduleConstraintReader.class);
        var access = mock(FactoryAccessValidator.class);
        var experience = mock(ExperienceCapacityService.class);
        var plan = new ProductionPlan();
        plan.setId("P");
        plan.setProductTypeId("SKU");
        plan.setPlannedUnit("kg");
        plan.setPlannedQuantity(new BigDecimal("700"));
        var line = new ProductionLine();
        line.setId("L");
        line.setStatus(ProductionLine.LineStatus.active);
        var product = new ProductType();
        product.setId("SKU");
        product.setName("A");
        product.setDailyCapacity(daily == null ? null : new BigDecimal(daily));
        product.setDailyCapacityUnit(unit);
        when(plans.findByIdAndFactoryId("P", "F")).thenReturn(Optional.of(plan));
        when(lines.findByIdAndFactoryIdAndDeletedAtIsNull("L", "F")).thenReturn(Optional.of(line));
        when(products.findByIdAndFactoryId("SKU", "F")).thenReturn(Optional.of(product));
        when(experience.experience(eq("F"), eq("SKU"), eq("kg"), any())).thenReturn(history == null
                ? ExperienceCapacity.unavailable("none")
                : new ExperienceCapacity(new BigDecimal(history), 3, "", List.of(), ExperienceCapacity.Basis.FINISHED_OUTPUT));
        var fixed = new DailyCapacityEngine.FixedOccupancy(START, !otherLine, new BigDecimal("0.25"),
                "SKU", Set.of(), "fixed");
        var pc = new ScheduleConstraintReader.PlanConstraint(Set.of(), null, Set.of(), List.of());
        when(reader.read(eq("F"), eq(START), eq("L"), anyList(), eq(Set.of()), isNull()))
                .thenReturn(new ScheduleConstraintReader.Constraints(Map.of("P", pc), List.of(fixed), List.of(),
                        Map.of(), Map.of(), Map.of(), List.of(), Set.of()));
        var generator = new DailyCapacityScheduleGenerator(plans, null, lines, products, null, receipts,
                null, experience, new ProductDailyCapacityService(products), null, reader);
        var controller = new SchedulingController(null, null, null);
        ReflectionTestUtils.setField(controller, "dailyGenerator", generator);
        ReflectionTestUtils.setField(controller, "factoryAccessValidator", access);
        var result = controller.previewStandardCapacity("F",
                new StandardCapacityPreview.Request(START, days, "L", List.of("P", "P"))).getData();
        verify(access).validateAccess("F");
        verify(plans).findByIdAndFactoryId("P", "F");
        verify(products).findByIdAndFactoryId("SKU", "F");
        verifyNoMoreInteractions(plans, products);
        assertThat(result.items()).hasSize(1);
        return result;
    }

    @Test void convertsTonsAndShowsOverloadWithoutClipping() {
        var result = preview("0.8", "t", "900", 1, false);
        assertThat(result.loadRate()).isEqualByComparingTo("1.125");
        assertThat(result.occupiedDays()).isEqualByComparingTo("0.25");
        var item = result.items().get(0);
        assertThat(item.theoretical()).isEqualByComparingTo("800");
        assertThat(item.suggested()).isEqualByComparingTo("600");
        assertThat(item.historyPerDay()).isEqualByComparingTo("900");
    }

    @Test void periodSharesLineDays() {
        var result = preview("800", "kg", null, 2, false);
        assertThat(result.loadRate()).isEqualByComparingTo("0.5625");
        assertThat(result.items().get(0).theoretical()).isEqualByComparingTo("1600");
        assertThat(result.items().get(0).suggested()).isEqualByComparingTo("700");
    }

    @Test void sameSkuOnAnotherLineStillConsumesItsDailyCeiling() {
        var result = preview("800", "kg", null, 1, true);
        assertThat(result.occupiedDays()).isZero();
        assertThat(result.items().get(0).suggested()).isEqualByComparingTo("600");
    }

    @Test void historyNeverBecomesAStandardOrSuggestion() {
        var result = preview(null, null, "123", 7, false);
        assertThat(result.loadRate()).isNull();
        var item = result.items().get(0);
        assertThat(item.historyPerDay()).isEqualByComparingTo("123");
        assertThat(item.status()).isEqualTo("MISSING_STANDARD");
        assertThat(item.theoretical()).isNull();
        assertThat(item.suggested()).isNull();
    }

    @Test void noHistoryIsNotZero() {
        var item = preview(null, null, null, 1, false).items().get(0);
        assertThat(item.historyPerDay()).isNull();
        assertThat(item.standardPerDay()).isNull();
        assertThat(item.suggested()).isNull();
    }

    @Test void productsShareOneLineAndCannotReuseTheSameFreeTime() {
        var fixed = new DailyCapacityEngine.FixedOccupancy(START, true, new BigDecimal("0.25"),
                "C", Set.of(), "fixed");
        var first = new DailyCapacityEngine.Job("P1", "A", "A", new BigDecimal("400"), new BigDecimal("800"),
                null, null, null, null, null, null);
        var second = new DailyCapacityEngine.Job("P2", "B", "B", new BigDecimal("50"), new BigDecimal("100"),
                null, null, null, null, null, null);
        var results = DailyCapacityEngine.schedule(new DailyCapacityEngine.Input(START,
                List.of(first, second), List.of(fixed), List.of()), true);
        assertThat(results.get(0).days().get(0).quantity()).isEqualByComparingTo("400");
        assertThat(results.get(1).days().get(0).quantity()).isEqualByComparingTo("25");
        assertThat(results.get(1).days().get(1).date()).isEqualTo(START.plusDays(1));
    }

    @Test void packagingCannotBeConvertedToMass() {
        var result = preview("30", "box", "123", 1, false);
        assertThat(result.loadRate()).isNull();
        var item = result.items().get(0);
        assertThat(item.status()).isEqualTo("UNIT_MISMATCH");
        assertThat(item.theoretical()).isNull();
        assertThat(item.suggested()).isNull();
    }
}
