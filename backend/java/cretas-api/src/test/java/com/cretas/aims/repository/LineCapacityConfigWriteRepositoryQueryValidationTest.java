package com.cretas.aims.repository;

import com.cretas.aims.entity.FactoryEquipment;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductEquipmentRequirement;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionLine;
import com.cretas.aims.entity.ProductionLineCapacityConfig;
import com.cretas.aims.entity.ProductionLineCapacityConfig.CapacityUnit;
import com.cretas.aims.entity.ProductionLineCapacityConfig.Source;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.security.ActorRef;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.scheduling.LineCapacityConfigService;
import com.cretas.aims.service.scheduling.SchedulingResourceWriteLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.when;

/**
 * Real Hibernate write path with the original constraints and the versioned index migration.
 * H2 默认; 设 CRETAS_WORKFLOW_PG_URL 在 PostgreSQL 上跑。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackageClasses = {Factory.class, ProductionLineCapacityConfig.class, ProductEquipmentRequirement.class})
@EnableJpaRepositories(basePackageClasses = ProductionLineCapacityConfigRepository.class, includeFilters = @ComponentScan.Filter(
        type = FilterType.ASSIGNABLE_TYPE,
        classes = {FactoryRepository.class, ProductionLineCapacityConfigRepository.class, ProductEquipmentRequirementRepository.class}))
@Import({LineCapacityConfigService.class, SchedulingResourceWriteLock.class})
abstract class LineCapacityWriteFixture {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        if (onPostgres()) {
            String url = System.getenv("CRETAS_WORKFLOW_PG_URL");
            String bound = url.contains("stringtype=") ? url : url + (url.contains("?") ? "&" : "?") + "stringtype=unspecified";
            registry.add("spring.datasource.url", () -> bound);
            registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
            registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
            registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
            registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
            registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
            registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        }
    }

    static boolean onPostgres() {
        String url = System.getenv("CRETAS_WORKFLOW_PG_URL");
        return url != null && !url.isBlank();
    }

    static final String F = "F-S4W";
    static final ActorRef USER7 = new ActorRef(AuthenticatedActorType.FACTORY_USER, 7L);
    static final ActorRef USER8 = new ActorRef(AuthenticatedActorType.FACTORY_USER, 8L);
    /** 平台管理员走对话建厂: 同样的数字 id, 另一个命名空间 —— 不得进 configured_by。 */
    static final ActorRef PLATFORM7 = new ActorRef(AuthenticatedActorType.PLATFORM_ADMIN, 7L);

    @Autowired TestEntityManager entityManager;
    @Autowired FactoryRepository factories;
    @Autowired LineCapacityConfigService service;
    @Autowired ProductionLineCapacityConfigRepository capacity;
    @Autowired ProductEquipmentRequirementRepository requirements;
    @MockBean ProductionLineRepository lines;
    @MockBean ProductTypeRepository products;
    @MockBean EquipmentRepository equipment;
    /** 包装单位产能开关 (production.capacity.package_unit_mode); 不打桩 = 没开 (返回 null ≠ FACTORY_UNIT)。 */
    @MockBean com.cretas.aims.service.discipline.FactoryDisciplinePolicy disciplinePolicy;

    @BeforeEach
    void setUp() throws Exception {
        if (factories.findById(F).isEmpty()) {
            Factory factory = new Factory();
            factory.setId(F);
            factory.setName("S4 resource lock fixture");
            factory.setIsActive(true);
            factories.saveAndFlush(factory);
        }
        if (onPostgres()) {
            // the migration's partial unique indexes (ddl-auto=create does not know them)
            String sql = new ClassPathResource("db/flyway/V20261103_92__line_capacity_and_equipment_requirements.sql")
                    .getContentAsString(StandardCharsets.UTF_8);
            // comments first: they contain ';' too
            List<String> uniques = Arrays.stream(sql.replaceAll("(?m)--.*$", "").split(";"))
                    .map(String::trim)
                    .filter(s -> s.startsWith("CREATE UNIQUE INDEX")).toList();
            assertThat(uniques).hasSize(2);
            var em = entityManager.getEntityManager();
            for (String u : uniques) {
                em.createNativeQuery(u.replace("CREATE UNIQUE INDEX", "CREATE UNIQUE INDEX IF NOT EXISTS")).executeUpdate();
            }
            String migration = new ClassPathResource("db/flyway/V20261215_6762__line_capacity_versions.sql")
                    .getContentAsString(StandardCharsets.UTF_8);
            for (String statement : migration.split(";")) {
                if (!statement.isBlank()) em.createNativeQuery(statement).executeUpdate();
            }
        }
        ProductionLine line = new ProductionLine();
        line.setId("L1");
        line.setFactoryId(F);
        line.setStatus(ProductionLine.LineStatus.active);
        when(lines.findByFactoryIdAndDeletedAtIsNull(F)).thenReturn(List.of(line));
        line.setName("包装线");
        // 其余 (他厂产线 / 产品) 走 Mockito 默认: Optional.empty()
        when(lines.findByIdAndFactoryIdAndDeletedAtIsNull("L1", F)).thenReturn(Optional.of(line));
        ProductType pt = new ProductType();
        pt.setId("PT-1");
        pt.setFactoryId(F);
        when(products.findByIdAndFactoryId("PT-1", F)).thenReturn(Optional.of(pt));
        when(equipment.findByIdIn(anyCollection())).thenAnswer(inv -> {
            java.util.Collection<Long> ids = inv.getArgument(0);
            return ids.stream().filter(id -> id < 100).map(id -> {
                FactoryEquipment e = new FactoryEquipment();
                e.setId(id);
                e.setFactoryId(F);
                return e;
            }).toList();
        });
    }

}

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
