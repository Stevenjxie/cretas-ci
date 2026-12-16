package com.cretas.aims.repository;

import com.cretas.aims.entity.FactoryEquipment;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductEquipmentRequirement;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionLine;
import com.cretas.aims.entity.ProductionLineCapacityConfig;
import com.cretas.aims.security.ActorRef;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.scheduling.LineCapacityConfigService;
import com.cretas.aims.service.scheduling.SchedulingResourceWriteLock;
import org.junit.jupiter.api.BeforeEach;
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

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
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
            String migration = new ClassPathResource("db/flyway/V20261215_6792__line_capacity_versions.sql")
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
