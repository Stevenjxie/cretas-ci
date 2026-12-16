package com.cretas.aims.repository;

import com.cretas.aims.entity.ProductEquipmentRequirement;
import com.cretas.aims.entity.ProductionLineCapacityConfig;
import com.cretas.aims.entity.ProductionLineCapacityConfig.CapacityUnit;
import com.cretas.aims.entity.ProductionLineCapacityConfig.Source;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.security.AuthenticatedActorType;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

class LineCapacityConfigWriteRepositoryQueryValidationTest extends LineCapacityWriteFixture {

    private long activeRows() {
        return ((Number) entityManager.getEntityManager().createNativeQuery(
                "select count(*) from production_line_capacity_configs where factory_id = 'F-S4W' and deleted_at is null")
                .getSingleResult()).longValue();
    }

    private long allRows() {
        return ((Number) entityManager.getEntityManager().createNativeQuery(
                "select count(*) from production_line_capacity_configs where factory_id = 'F-S4W'")
                .getSingleResult()).longValue();
    }

    @Test
    void replacingACapacityKeepsHistoryAndExposesOnlyCurrentRates() {
        ProductionLineCapacityConfig first = service.setCapacity(F, "L1", "PT-1", new BigDecimal("100"), "kg",
                Source.FACTORY_CONFIG, USER7);
        ProductionLineCapacityConfig second = service.setCapacity(F, "L1", "PT-1", new BigDecimal("80"), "PIECE",
                Source.FACTORY_CONFIG, USER8);
        service.setCapacity(F, "L1", null, new BigDecimal("500"), "KG", Source.CONVERSATIONAL_BUILD, PLATFORM7);
        entityManager.clear();

        System.out.println("CAPACITY_WRITE active=" + activeRows() + " all=" + allRows() + " pg=" + onPostgres());
        assertThat(activeRows()).isEqualTo(3);
        assertThat(service.listCapacity(F)).hasSize(2);   // PT-1 专用行 + 通用行
        assertThat(allRows()).isEqualTo(3);      // 被替换的那条留作审计
        ProductionLineCapacityConfig current = capacity.findByFactoryIdAndProductionLineIdAndProductTypeId(F, "L1", "PT-1")
                .orElseThrow();
        assertThat(current.getId()).isEqualTo(second.getId()).isNotEqualTo(first.getId());
        assertThat(current.getCapacityUnit()).isEqualTo(CapacityUnit.PIECE);
        assertThat(current.getConfiguredBy()).isEqualTo(8L);
        ProductionLineCapacityConfig generic = capacity.findByFactoryIdAndProductionLineIdAndProductTypeId(F, "L1", null)
                .orElseThrow();
        assertThat(generic.getSource()).isEqualTo(Source.CONVERSATIONAL_BUILD);
        assertThat(generic.getActorType()).isEqualTo(AuthenticatedActorType.PLATFORM_ADMIN);
        assertThat(generic.getActorId()).isEqualTo(7L);
        assertThat(generic.getConfiguredBy()).isNull();
        assertThat(current.getActorType()).isEqualTo(AuthenticatedActorType.FACTORY_USER);
    }

    @Test
    void theActiveIndexIsRealOnPostgres() {
        org.junit.jupiter.api.Assumptions.assumeTrue(onPostgres(), "partial unique index exists only on PostgreSQL");
        var first = service.setCapacity(F, "L1", "PT-1", new BigDecimal("100"), "KG", Source.FACTORY_CONFIG, USER7);
        ProductionLineCapacityConfig dup = new ProductionLineCapacityConfig();
        dup.setFactoryId(F);
        dup.setProductionLineId("L1");
        dup.setProductTypeId("PT-1");
        dup.setCapacityPerHour(BigDecimal.ONE);
        dup.setCapacityUnit(CapacityUnit.KG);
        dup.setSource(Source.FACTORY_CONFIG);
        dup.setActor(USER7);
        dup.setEffectiveFrom(first.getEffectiveFrom());
        assertThatThrownBy(() -> capacity.saveAndFlush(dup)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void foreignOrBadInputWritesNothing() {
        assertThatThrownBy(() -> service.setCapacity(F, "L-OTHER", null, BigDecimal.TEN, "KG", Source.FACTORY_CONFIG, USER7))
                .isInstanceOf(BusinessException.class).hasMessageContaining("产线不存在");
        assertThatThrownBy(() -> service.setCapacity(F, "L1", "PT-OTHER", BigDecimal.TEN, "KG", Source.FACTORY_CONFIG, USER7))
                .isInstanceOf(BusinessException.class).hasMessageContaining("产品不存在");
        assertThatThrownBy(() -> service.setCapacity(F, "L1", null, BigDecimal.TEN, "TON", Source.FACTORY_CONFIG, USER7))
                .isInstanceOf(BusinessException.class).hasMessageContaining("产能单位");
        assertThatThrownBy(() -> service.setCapacity(F, "L1", null, BigDecimal.ZERO, "KG", Source.FACTORY_CONFIG, USER7))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.setCapacity(F, "L1", null, BigDecimal.TEN, "KG", Source.FACTORY_CONFIG, null))
                .isInstanceOf(BusinessException.class).hasMessageContaining("操作人");
        assertThatThrownBy(() -> service.replaceEquipment(F, "PT-1", List.of(1L, 500L), Source.FACTORY_CONFIG, USER7))
                .isInstanceOf(BusinessException.class).hasMessageContaining("500");
        assertThatThrownBy(() -> service.retireCapacity("F-OTHER", 1L)).isInstanceOf(BusinessException.class);
        entityManager.clear();
        assertThat(allRows()).isZero();
        assertThat(requirements.findByFactoryId(F)).isEmpty();
    }

    @Test
    void aBagUnitIsRefusedUnlessTheFactoryTurnedOnFactoryUnitCapacity() {
        when(disciplinePolicy.packageUnitCapacityMode(F))
                .thenReturn(com.cretas.aims.service.discipline.FactoryDisciplinePolicy.PackageUnitCapacityMode.NONE);
        assertThatThrownBy(() -> service.setCapacity(F, "L1", "PT-1", BigDecimal.TEN, "袋", Source.FACTORY_CONFIG, USER7))
                .isInstanceOf(BusinessException.class).hasMessageContaining("产能单位只能是");
        entityManager.clear();
        assertThat(allRows()).isZero();

        when(disciplinePolicy.packageUnitCapacityMode(F))
                .thenReturn(com.cretas.aims.service.discipline.FactoryDisciplinePolicy.PackageUnitCapacityMode.FACTORY_UNIT);
        ProductionLineCapacityConfig bag = service.setCapacity(F, "L1", "PT-1", new BigDecimal("120"), " 袋 ",
                Source.FACTORY_CONFIG, USER7);
        entityManager.clear();
        ProductionLineCapacityConfig stored = capacity.findById(bag.getId()).orElseThrow();
        assertThat(stored.getCapacityUnit()).isEqualTo(CapacityUnit.PACKAGE);
        assertThat(stored.getPackageUnit()).isEqualTo("袋");
        // 「PACKAGE」本身不是单位名, 开了也拒
        assertThatThrownBy(() -> service.setCapacity(F, "L1", "PT-1", BigDecimal.TEN, "PACKAGE", Source.FACTORY_CONFIG, USER7))
                .isInstanceOf(BusinessException.class).hasMessageContaining("具体的包装单位");
        // 通用单位不受开关影响, 也不带包装单位名
        ProductionLineCapacityConfig kg = service.setCapacity(F, "L1", "PT-1", BigDecimal.TEN, "KG", Source.FACTORY_CONFIG, USER7);
        assertThat(kg.getPackageUnit()).isNull();
    }

    @Test
    void equipmentReplaceKeepsUnchangedRowsAndRetiresRemovedOnes() {
        List<ProductEquipmentRequirement> first = service.replaceEquipment(F, "PT-1", List.of(1L, 2L), Source.FACTORY_CONFIG, USER7);
        Long keptId = first.stream().filter(r -> r.getEquipmentId() == 1L).findFirst().orElseThrow().getId();
        service.replaceEquipment(F, "PT-1", List.of(1L, 3L), Source.FACTORY_CONFIG, USER7);
        entityManager.clear();

        assertThat(requirements.findByFactoryIdAndProductTypeId(F, "PT-1"))
                .extracting(ProductEquipmentRequirement::getEquipmentId).containsExactlyInAnyOrder(1L, 3L);
        assertThat(requirements.findByFactoryIdAndProductTypeId(F, "PT-1"))
                .filteredOn(r -> r.getEquipmentId() == 1L).singleElement()
                .extracting(ProductEquipmentRequirement::getId).isEqualTo(keptId);
        assertThat(((Number) entityManager.getEntityManager().createNativeQuery(
                "select count(*) from product_equipment_requirements where equipment_id = 2 and deleted_at is not null")
                .getSingleResult()).longValue()).isEqualTo(1);

        service.replaceEquipment(F, "PT-1", List.of(), Source.FACTORY_CONFIG, USER7);
        entityManager.clear();
        assertThat(requirements.findByFactoryIdAndProductTypeId(F, "PT-1")).isEmpty();
    }
}
