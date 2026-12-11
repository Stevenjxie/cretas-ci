package com.cretas.aims.repository;

import com.cretas.aims.blueprint.activation.AssemblyActivationActorResolver;
import com.cretas.aims.controller.RawMaterialTypeController;
import com.cretas.aims.dto.material.RawMaterialTypeDTO;
import com.cretas.aims.dto.materialtype.MaterialTypeExportDTO;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.material.MaterialCodeSegmentRepository;
import com.cretas.aims.security.ActorRef;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.SupplierService;
import com.cretas.aims.service.impl.RawMaterialTypeServiceImpl;
import com.cretas.aims.service.workflow.WorkflowUnitReviewService;
import com.cretas.aims.utils.ExcelUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create",
        "spring.flyway.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:b671_unit;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=MONTH,YEAR,VALUE"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
class RawMaterialTypeUnitContractTest {
    private static final String FACTORY = "B671-UNIT";
    private static final String URL = "/api/mobile/" + FACTORY + "/raw-material-types";
    private static final String HINT = "请选择计量单位";

    @Autowired private RawMaterialTypeRepository repository;
    @Autowired private EntityManager entityManager;

    private final ExcelUtil excel = new ExcelUtil();
    private final ObjectMapper json = new ObjectMapper();
    private RawMaterialTypeServiceImpl service;
    private MockMvc mvc;
    private String createFields;

    @BeforeEach
    void setUp() {
        var factory = new Factory();
        factory.setId(FACTORY);
        factory.setName("计量单位测试工厂");
        entityManager.persist(factory);
        var user = new User();
        user.setFactoryId(FACTORY);
        user.setUsername("unit-contract");
        user.setPasswordHash("fixture");
        entityManager.persist(user);
        createFields = """
                {"code":"B671-RAW","name":"计量单位测试面粉","category":"原料","storageType":"dry","createdBy":%d
                """.formatted(user.getId()).stripTrailing();
        service = new RawMaterialTypeServiceImpl(repository, mock(MaterialBatchRepository.class),
                mock(ConversionRepository.class), mock(MaterialPackagingHierarchyRepository.class),
                mock(MaterialCodeSegmentRepository.class), excel, mock(WorkflowUnitReviewService.class));
        ReflectionTestUtils.setField(service, "assemblyActorResolver", mock(AssemblyActivationActorResolver.class));
        var controller = new RawMaterialTypeController(service, mock(MobileService.class), mock(SupplierService.class), null);
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"unit\":null", ",\"unit\":\"\"", ",\"unit\":\"  \"", ",\"unit\":\"\u3000\"", ",\"unit\":\"\u00a0\""})
    void createRejectsMissingUnitAndLeavesTheDatabaseUnchanged(String unitField) throws Exception {
        long before = repository.count();
        mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content(createFields + unitField + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("原料档案的计量单位不能为空"))
                .andExpect(jsonPath("$.actionHint").value(HINT))
                .andExpect(jsonPath("$.hintTarget").value("unit"));
        assertThat(repository.count()).isEqualTo(before);
    }

    @Test
    void explicitCreateAndUpdatePersistTheUnitAndOmissionPreservesIt() throws Exception {
        long before = repository.count();
        String response = mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                        .content(createFields + ",\"unit\":\" g \"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.unit").value("g"))
                .andReturn().getResponse().getContentAsString();
        String id = json.readTree(response).path("data").path("id").asText();
        assertThat(repository.count()).isEqualTo(before + 1);
        assertThat(persistedUnit(id)).isEqualTo("g");

        mvc.perform(put(URL + "/" + id).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"改名测试\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.unit").value("g"));
        for (String unit : List.of("null", "\"\"", "\"  \"")) {
            mvc.perform(put(URL + "/" + id).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"改名测试\",\"unit\":" + unit + "}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.actionHint").value(HINT));
            assertThat(persistedUnit(id)).isEqualTo("g");
        }
        mvc.perform(put(URL + "/" + id).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"改名测试\",\"unit\":\"box\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.unit").value("box"));
        assertThat(persistedUnit(id)).isEqualTo("box");
    }

    @Test
    void spreadsheetImportReportsMissingUnitAndCreatesNoRows() {
        var missing = new MaterialTypeExportDTO();
        missing.setName("缺单位面粉");
        var explicit = new MaterialTypeExportDTO();
        explicit.setName("有单位面粉");
        explicit.setUnit("g");
        byte[] workbook = excel.exportToExcel(List.of(missing, explicit), MaterialTypeExportDTO.class, "物料");
        long before = repository.count();
        var result = service.importMaterialTypesFromExcel(FACTORY, new ByteArrayInputStream(workbook));
        assertThat(result.getFailureDetails()).extracting(detail -> detail.getReason())
                .satisfiesExactly(reason -> assertThat(reason).contains(HINT),
                        reason -> assertThat(reason).contains("缺少L3").doesNotContain(HINT));
        assertThat(result.getSuccessCount()).isZero();
        assertThat(repository.count()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void aiActorEntryRejectsMissingUnitAndPersistsExplicitUnit(String missingUnit) throws Exception {
        var actor = new ActorRef(AuthenticatedActorType.PLATFORM_ADMIN, 62L);
        var dto = json.readValue(createFields + "}", RawMaterialTypeDTO.class);
        if (!missingUnit.isEmpty()) dto.setUnit(missingUnit);
        long before = repository.count();
        assertThatThrownBy(() -> service.createMaterialTypeAsActor(FACTORY, dto, actor))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(400);
                    assertThat(error.getActionHint()).isEqualTo(HINT);
                });
        assertThat(repository.count()).isEqualTo(before);
        dto.setUnit("g");
        var saved = service.createMaterialTypeAsActor(FACTORY, dto, actor);
        assertThat(repository.count()).isEqualTo(before + 1);
        assertThat(persistedUnit(saved.getId())).isEqualTo("g");
    }

    private String persistedUnit(String id) {
        entityManager.flush();
        entityManager.clear();
        return repository.findById(id).orElseThrow().getUnit();
    }
}
