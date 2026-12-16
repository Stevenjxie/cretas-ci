package com.cretas.aims.controller;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.material.MaterialLowStockAlertTool;
import com.cretas.aims.aspect.DataScopeAspect;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.mapper.MaterialBatchMapper;
import com.cretas.aims.repository.MaterialBatchAdjustmentRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductionPlanBatchUsageRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.foodsafety.ProcessTimeLimitEventRepository;
import com.cretas.aims.repository.material.MaterialBatchCostCorrectionRepository;
import com.cretas.aims.repository.material.MaterialBatchDateCorrectionRepository;
import com.cretas.aims.repository.quality.QcReleaseRecordRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.FuturePlanMatchingService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.impl.MaterialBatchServiceImpl;
import com.cretas.aims.service.inventory.OpeningInventoryService;
import com.cretas.aims.service.source.SourceIndividualService;
import com.cretas.aims.service.warehouse.WarehouseLocationCatalog;
import com.cretas.aims.util.BackdateWindowValidator;
import com.cretas.aims.utils.ExcelUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitConfig(MaterialBatchLowStockProxyContractTest.Config.class)
@MockBean({com.cretas.aims.repository.UserRepository.class, com.cretas.aims.service.PermissionService.class,
        MaterialBatchAdjustmentRepository.class, MaterialConsumptionRepository.class,
        ProductionPlanBatchUsageRepository.class, MaterialBatchMapper.class, ExcelUtil.class,
        FuturePlanMatchingService.class, SupplierRepository.class, MaterialBatchDateCorrectionRepository.class,
        MaterialBatchCostCorrectionRepository.class, QcReleaseRecordRepository.class,
        ProcessTimeLimitEventRepository.class, WarehouseResolver.class, BomRecipeItemRepository.class,
        BackdateWindowValidator.class, InventoryLowStockEventPublisher.class, MobileService.class,
        PriceMaskResolver.class, OpeningInventoryService.class, SourceIndividualService.class,
        WarehouseLocationCatalog.class})
class MaterialBatchLowStockProxyContractTest {

    private static final String PATH = "/api/mobile/{factoryId}/material-batches";
    private static final AuthenticatedActor ACTOR =
            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 101L, "F006", "warehouse_worker");
    private static final List<Long> OWN_CREATOR = List.of(101L);

    // a01f0ec826 HTTP data for the SELF fixture below. Both CRITICAL rows keep their catalog order.
    private static final String BASELINE_LOW_STOCK = """
            [
              {"materialTypeId":"RM-C2","materialName":"Critical Two","materialCode":"CODE-RM-C2","category":"food","currentStock":2,"safetyStock":10,"unit":"kg","gap":8,"stockRatio":20,"warningLevel":"CRITICAL"},
              {"materialTypeId":"RM-C1","materialName":"Critical One","materialCode":"CODE-RM-C1","category":"food","currentStock":1,"safetyStock":10,"unit":"kg","gap":9,"stockRatio":10,"warningLevel":"CRITICAL"},
              {"materialTypeId":"RM-W","materialName":"Warning","materialCode":"CODE-RM-W","category":"food","currentStock":4,"safetyStock":10,"unit":"kg","gap":6,"stockRatio":40,"warningLevel":"WARNING"},
              {"materialTypeId":"RM-I","materialName":"Info","materialCode":"CODE-RM-I","category":"food","currentStock":8,"safetyStock":10,"unit":"kg","gap":2,"stockRatio":80,"warningLevel":"INFO"}
            ]
            """;

    @Configuration(proxyBeanMethods = false)
    @EnableAspectJAutoProxy
    @Import({com.cretas.aims.service.material.MaterialPreviewPrices.class,
            com.cretas.aims.security.PriceVisibility.class, DataScopeAspect.class, MaterialBatchServiceImpl.class, MaterialBatchController.class,
            MaterialLowStockAlertTool.class})
    static class Config {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules();
        }
    }

    @MockBean private RawMaterialTypeRepository catalog;
    @MockBean private MaterialBatchRepository batches;
    @MockBean private DataScopeResolver resolver;
    @Autowired private MaterialBatchController controller;
    @Autowired private MaterialBatchService service;
    @Autowired private MaterialLowStockAlertTool tool;
    @Autowired private ObjectMapper json;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        assertThat(AopUtils.isAopProxy(service)).isTrue();
        when(resolver.resolve(ACTOR.id())).thenReturn(DataScopeContext.builder()
                .userId(ACTOR.id()).factoryId("F006").scope(DataScope.SELF).build());
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void verifyScopeWasRestored() {
        RequestContextHolder.resetRequestAttributes();
        assertThat(DataScopeContext.current()).isNull();
    }

    @Test
    void bothHttpWarningEndpointsMatchBaselineThroughSelfScopeProxy() throws Exception {
        stubVisibleStock();
        JsonNode expected = json.readTree(BASELINE_LOW_STOCK);
        JsonNode actual = httpWarnings("/low-stock");
        assertThat(actual).isEqualTo(expected);
        assertThat(actual.get(0).fieldNames()).toIterable().containsExactly(
                "materialTypeId", "materialName", "materialCode", "category", "currentStock",
                "safetyStock", "unit", "gap", "stockRatio", "warningLevel");

        ArrayNode expectedAlerts = expected.deepCopy();
        expectedAlerts.forEach(row -> ((ObjectNode) row).put("alertType", "LOW_STOCK").put("severity", "LOW"));
        assertThat(httpWarnings("/inventory/alerts")).isEqualTo(expectedAlerts);
    }

    @Test
    void toolUsesTheSameScopeAndReportsOnlyVisibleMissingThresholds() throws Exception {
        stubVisibleStock();

        JsonNode result = executeTool("F006");
        assertThat(result.path("success").asBoolean()).isTrue();
        JsonNode data = result.path("data");
        assertThat(data.path("warnings"))
                .extracting(row -> row.path("materialTypeId").asText())
                .containsExactly("RM-C2", "RM-C1", "RM-W", "RM-I");
        assertThat(data.path("total").asInt()).isEqualTo(4);
        assertThat(data.path("missingThresholdCount").asInt()).isEqualTo(3);
        assertThat(data.path("missingThresholds")).isEqualTo(json.readTree("""
                [{"materialTypeId":"RM-NULL","materialName":"Null Threshold"},
                 {"materialTypeId":"RM-ZERO","materialName":"Zero Threshold"},
                 {"materialTypeId":"RM-NEG","materialName":"Negative Threshold"}]
                """));
    }

    @Test
    void crossFactoryHttpAndToolCallsAreDeniedBeforeRepositories() throws Exception {
        stubVisibleStock();
        mvc.perform(get(PATH + "/low-stock", "F007").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, ACTOR))
                .andExpect(status().isForbidden());
        assertThat(executeTool("F007").path("success").asBoolean()).isFalse();
        verifyNoInteractions(catalog, batches);
    }

    @Test
    void emptySelfStockDoesNotExposeCatalogWarningsOrMissingThresholds() throws Exception {
        stubVisibleStock();
        when(batches.findByFactoryIdAndCreatedByIn("F006", OWN_CREATOR, Pageable.unpaged()))
                .thenReturn(Page.empty());

        assertThat(httpWarnings("/low-stock")).isEqualTo(json.createArrayNode());
        JsonNode result = executeTool("F006");
        assertThat(result.path("success").asBoolean()).isTrue();
        JsonNode data = result.path("data");
        assertThat(data.path("warnings")).isEqualTo(json.createArrayNode());
        assertThat(data.path("missingThresholdCount").asInt(-1)).isZero();
        assertThat(data.path("message").asText()).doesNotContain("Hidden", "Threshold");
    }

    private JsonNode httpWarnings(String suffix) throws Exception {
        String response = mvc.perform(get(PATH + suffix, "F006")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, ACTOR))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(DataScopeContext.current()).isNull();
        return json.readTree(response).path("data");
    }

    private JsonNode executeTool(String factoryId) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, ACTOR);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            return json.readTree(tool.execute(
                    ToolCall.of("low-stock-proxy", tool.getToolName(), "{}"),
                    Map.of("factoryId", factoryId, "userId", ACTOR.id())));
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    private void stubVisibleStock() {
        when(catalog.findByFactoryIdAndIsActive("F006", true)).thenAnswer(call -> {
            assertThat(DataScopeContext.current()).isNotNull();
            assertThat(DataScopeContext.current().getColumn()).isEqualTo("created_by");
            return List.of(
                    material("RM-I", "Info", "10"), material("RM-NULL", "Null Threshold", null),
                    material("RM-C2", "Critical Two", "10"), material("RM-W", "Warning", "10"),
                    material("RM-ZERO", "Zero Threshold", "0"), material("RM-C1", "Critical One", "10"),
                    material("RM-NEG", "Negative Threshold", "-5"), material("RM-HIDDEN", "Hidden", "10"),
                    material("RM-HIDDEN-NULL", "Hidden Threshold", null));
        });
        when(batches.findByFactoryIdAndCreatedByIn("F006", OWN_CREATOR, Pageable.unpaged()))
                .thenReturn(new PageImpl<>(List.of(batch("RM-I", "8"), batch("RM-NULL", "10"),
                        batch("RM-C2", "2"), batch("RM-W", "4"), batch("RM-ZERO", "10"),
                        batch("RM-C1", "1"), batch("RM-NEG", "10"))));
    }

    private static RawMaterialType material(String id, String name, String threshold) {
        RawMaterialType type = new RawMaterialType();
        type.setId(id);
        type.setFactoryId("F006");
        type.setCode("CODE-" + id);
        type.setName(name);
        type.setCategory("food");
        type.setUnit("kg");
        type.setMinStock(threshold == null ? null : new BigDecimal(threshold));
        type.setIsActive(true);
        return type;
    }

    private static MaterialBatch batch(String typeId, String quantity) {
        MaterialBatch batch = new MaterialBatch();
        batch.setId("batch-" + typeId);
        batch.setFactoryId("F006");
        batch.setCreatedBy(ACTOR.id());
        batch.setMaterialTypeId(typeId);
        batch.setReceiptQuantity(new BigDecimal(quantity));
        batch.setStatus(MaterialBatchStatus.AVAILABLE);
        return batch;
    }
}
