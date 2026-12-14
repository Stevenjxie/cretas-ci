package com.cretas.aims.integration;

import com.cretas.aims.controller.SchedulingController;
import com.cretas.aims.dto.scheduling.GenerateScheduleRequest;
import com.cretas.aims.dto.scheduling.StandardCapacityPreview;
import com.cretas.aims.entity.*;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.bom.BomRecipeItem;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.scheduling.daily.DailyCapacityScheduleGenerator;
import com.cretas.aims.service.*;
import com.cretas.aims.service.scheduling.core.SchedulingAIService;
import org.springframework.boot.test.mock.mockito.MockBean;
import com.cretas.aims.utils.FactoryAccessValidator;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes = LineScheduleConsistencyPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@Transactional
class StandardCapacityPreviewPostgresContractTest {
    @MockBean NotificationService notificationService;
    @MockBean PushNotificationService pushNotificationService;
    @MockBean FeatureEngineeringService featureEngineeringService;
    @MockBean LinUCBService linUCBService;
    @MockBean SchedulingAIService schedulingAIService;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        LineScheduleConsistencyPostgresContractTest.database(registry);
    }

    private static final LocalDate DAY = LocalDate.of(2026, 12, 21);
    @Autowired EntityManager em;
    @Autowired DailyCapacityScheduleGenerator generator;
    private MockMvc mvc;
    private String line;
    private Long actor;

    @BeforeEach
    void setup() {
        var controller = new SchedulingController(null, null, null);
        ReflectionTestUtils.setField(controller, "dailyGenerator", generator);
        ReflectionTestUtils.setField(controller, "factoryAccessValidator", mock(FactoryAccessValidator.class));
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
        line = factory("F");
    }

    private String factory(String id) {
        Factory f = new Factory();
        f.setId(id);
        f.setName(id);
        em.persist(f);
        User user = new User();
        user.setFactoryId(id);
        user.setUsername(id + "-planner");
        user.setPasswordHash("unused-test-fixture");
        user.setRoleCode("factory_super_admin");
        user.setIsActive(true);
        em.persist(user);
        em.flush();
        actor = user.getId();
        ProductionLine l = new ProductionLine();
        l.setFactoryId(id);
        l.setName(id);
        l.setStatus(ProductionLine.LineStatus.active);
        l.setHourlyCapacity(BigDecimal.TEN);
        em.persist(l);
        ProductType p = new ProductType();
        p.setId(id + "-sku");
        p.setFactoryId(id);
        p.setCode(p.getId());
        p.setName(id);
        p.setUnit("kg");
        p.setDailyCapacity(new BigDecimal("62"));
        p.setDailyCapacityUnit("kg");
        em.persist(p);
        plan(id, id + "-plan", 54);
        em.flush();
        return l.getId();
    }

    private ProductionPlan plan(String factory, String id, int quantity) {
        var p = new ProductionPlan();
        p.setId(id);
        p.setPlanNumber(id);
        p.setFactoryId(factory);
        p.setProductTypeId(factory + "-sku");
        p.setPlannedQuantity(BigDecimal.valueOf(quantity));
        p.setPlannedUnit("kg");
        p.setStatus(ProductionPlanStatus.PENDING);
        p.setSourceType(PlanSourceType.MANUAL);
        p.setCreatedBy(actor);
        p.setIsLocked(false);
        p.setSkipProcessReporting(false);
        em.persist(p);
        return p;
    }

    private ResultActions preview(String lineId, String planId) throws Exception {
        return mvc.perform(post("/api/mobile/F/scheduling/standard-capacity/preview")
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"firstDay":"%s","days":1,"productionLineId":"%s","planIds":["%s"]}
                    """.formatted(DAY, lineId, planId)));
    }

    @Test
    void scopesBothIdsIndependently() throws Exception {
        String other = factory("O");
        em.clear();
        preview(line, "F-plan").andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].suggested").value(54.0));
        preview(line, "O-plan").andExpect(status().isNotFound());
        preview(other, "F-plan").andExpect(status().isNotFound());
    }

    @Test
    void persistedEightOfSixtyTwoLeavesFiftyFourOnDayOne() throws Exception {
        plan("F", "first", 8);
        em.flush();
        var request = new GenerateScheduleRequest();
        request.setPlanDate(DAY);
        request.setPlanIds(List.of("first"));
        generator.generate("F", request, actor);
        em.flush();
        em.clear();
        preview(line, "F-plan").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.occupiedDays").value(0.129033))
                .andExpect(jsonPath("$.data.items[0].suggested").value(54.0));
    }

    @Test
    void unavailableEquipmentAndBlockedSuccessorHaveNoSuggestion() {
        FactoryEquipment e = new FactoryEquipment();
        e.setFactoryId("F");
        e.setCode("oven");
        e.setEquipmentCode("oven");
        e.setEquipmentName("oven");
        e.setStatus("scrapped");
        e.setCreatedBy(actor);
        em.persist(e);
        em.flush();
        ProductEquipmentRequirement r = new ProductEquipmentRequirement();
        r.setFactoryId("F");
        r.setProductTypeId("F-sku");
        r.setEquipmentId(e.getId());
        r.setSource(ProductionLineCapacityConfig.Source.FACTORY_CONFIG);
        r.setActorType(AuthenticatedActorType.FACTORY_USER);
        r.setActorId(actor);
        em.persist(r);
        ProductType finished = new ProductType();
        finished.setId("finished");
        finished.setFactoryId("F");
        finished.setCode("finished");
        finished.setName("finished");
        finished.setUnit("kg");
        finished.setDailyCapacity(BigDecimal.TEN);
        finished.setDailyCapacityUnit("kg");
        em.persist(finished);
        em.persist(BomRecipe.builder().id("recipe").factoryId("F").recipeCode("recipe")
                .productTypeId("finished").productName("finished").outputQuantityPerUnit(BigDecimal.ONE)
                .outputUnit("kg").build());
        em.persist(BomRecipeItem.builder().recipeId("recipe").factoryId("F").materialName("base")
                .semiFinishedRefCode("F-sku").materialCategory("SEMI_FINISHED")
                .standardQuantity(BigDecimal.ONE).unit("kg").build());
        var next = plan("F", "next", 1);
        next.setProductTypeId("finished");
        next.setSelectedBomRecipeId("recipe");
        next.setSelectedBomVersion(1);
        em.flush();
        em.clear();
        var result = generator.previewStandardCapacity("F",
                new StandardCapacityPreview.Request(DAY, 1, line, List.of("F-plan", "next")));
        assertThat(result.items()).extracting(StandardCapacityPreview.Item::status)
                .containsExactlyInAnyOrder("EQUIPMENT_UNAVAILABLE", "PREDECESSOR_NOT_SCHEDULED");
        assertThat(result.items()).extracting(StandardCapacityPreview.Item::suggested).containsOnlyNulls();
    }
}
