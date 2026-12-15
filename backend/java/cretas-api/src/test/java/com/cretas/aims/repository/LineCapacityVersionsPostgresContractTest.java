package com.cretas.aims.repository;

import com.cretas.aims.entity.ProductionLineCapacityConfig;
import com.cretas.aims.entity.ProductionLineCapacityConfig.Source;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.scheduling.LineCapacityEquipmentCheck;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class LineCapacityVersionsPostgresContractTest extends LineCapacityWriteFixture {
    private final LocalDateTime start = LocalDateTime.now().plusDays(2).toLocalDate().atTime(8, 15);

    private ProductionLineCapacityConfig write(String rate, LocalDateTime at) {
        return service.setCapacity(F, "L1", "PT-1", new BigDecimal(rate), "PIECE", Source.FACTORY_CONFIG, USER7, at);
    }

    private LineCapacityEquipmentCheck checks() {
        return new LineCapacityEquipmentCheck(capacity, requirements, lines, equipment);
    }

    @Test
    void selectsOneRateAtSlotStartEvenWhenItDropsAndAnotherFactoryHasANewerRate() {
        var old = write("100", null);
        var later = write("90", start.plusDays(1));
        var next = write("20", start);
        var foreign = new ProductionLineCapacityConfig();
        foreign.setFactoryId("OTHER");
        foreign.setProductionLineId("L1");
        foreign.setProductTypeId("PT-1");
        foreign.setCapacityUnit(next.getCapacityUnit());
        foreign.setSource(Source.FACTORY_CONFIG);
        foreign.setActor(USER7);
        foreign.setEffectiveFrom(start.minusMinutes(2));
        foreign.setCapacityPerHour(BigDecimal.ONE);
        capacity.saveAndFlush(foreign);
        entityManager.clear();

        assertThat(service.listCapacity(F)).extracting(ProductionLineCapacityConfig::getId)
                .containsExactly(old.getId(), next.getId(), later.getId());
        for (var at : java.util.List.of(start.minusMinutes(1), start, start.plusMinutes(1))) {
            var expected = at.isBefore(start) ? old : next;
            assertThat(capacity.findEffectiveForProduct(F, "PT-1", at))
                    .extracting(ProductionLineCapacityConfig::getId).containsExactly(expected.getId());
            assertThat(checks().checkProductSpecificPieceCapacity(F, "PT-1", BigDecimal.ONE, "pcs",
                    "L1", at, at.plusHours(1)).getAvailableAmount()).isEqualByComparingTo(expected.getCapacityPerHour());
        }
    }

    @Test
    void futureOnlyShowsBothTimesWithoutSupplyingCapacity() {
        var first = write("20", start);
        assertThat(service.listCapacity(F)).containsExactly(first);
        assertThat(capacity.findByFactoryIdAndProductionLineIdAndProductTypeId(F, "L1", "PT-1")).isEmpty();
        var result = checks().checkProductSpecificPieceCapacity(F, "PT-1", BigDecimal.ONE, "pcs",
                "L1", start.minusHours(1), start);
        assertThat(result.isVerified()).isFalse();
        assertThat(result.getMessage()).contains(start.toLocalDate() + " 08:15", "07:15");
    }

    @Test
    void duplicateIsABusinessConflict() {
        write("20", start);
        assertThat(assertThrows(BusinessException.class, () -> write("30", start)).getCode()).isEqualTo(409);
    }

    @Test
    void rejectsPast() {
        assertThat(assertThrows(BusinessException.class, () -> write("20", start.minusDays(3))).getCode()).isEqualTo(400);
    }

    @Test
    void retiredUpcomingVersionCannotHideCurrentAfterItsScheduledStart() {
        var current = write("100", null);
        var upcoming = write("20", start);
        assertThat(capacity.findEffectiveForProduct(F, "PT-1", start)).containsExactly(upcoming);
        service.retireCapacity(F, upcoming.getId());
        entityManager.clear();

        var after = start.plusMinutes(1);
        assertThat(capacity.findEffectiveForProduct(F, "PT-1", after))
                .extracting(ProductionLineCapacityConfig::getId).containsExactly(current.getId());
        assertThat(capacity.findCurrentAndUpcoming(F, after))
                .extracting(ProductionLineCapacityConfig::getId).containsExactly(current.getId());
    }

    @Test
    void newerVersionSubqueryExplicitlyExcludesRetiredRows() {
        // Hibernate can mask a missing predicate by applying the entity's @Where.
        assertThat(ProductionLineCapacityConfigRepository.NO_NEWER_AT)
                .contains("and n.deletedAt is null");
    }

    @Test
    void immediateReplacementKeepsUpcomingVersionAndSwitchesAtItsStart() {
        write("100", null);
        var upcoming = write("20", start);
        var replacement = write("70", null);
        entityManager.clear();

        assertThat(service.listCapacity(F)).extracting(ProductionLineCapacityConfig::getId)
                .containsExactly(replacement.getId(), upcoming.getId());
        assertThat(capacity.findEffectiveForProduct(F, "PT-1", LocalDateTime.now()))
                .singleElement().satisfies(row -> assertThat(row.getCapacityPerHour()).isEqualByComparingTo("70"));
        assertThat(capacity.findEffectiveForProduct(F, "PT-1", start))
                .singleElement().satisfies(row -> assertThat(row.getCapacityPerHour()).isEqualByComparingTo("20"));
    }

    @Test
    void retiringCurrentDoesNotReviveHistoryOrCancelFuture() {
        write("100", null);
        var current = write("30", null);
        var next = write("20", start);
        service.retireCapacity(F, current.getId());
        assertThat(capacity.findEffectiveForProduct(F, "PT-1", start.minusHours(1))).isEmpty();
        assertThat(service.listCapacity(F)).containsExactly(next);
        service.retireCapacity(F, next.getId());
        assertThat(service.listCapacity(F)).isEmpty();
    }
}
