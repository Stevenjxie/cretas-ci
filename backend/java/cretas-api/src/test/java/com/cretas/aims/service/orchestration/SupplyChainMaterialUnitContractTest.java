package com.cretas.aims.service.orchestration;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.material.BomExpansionTool;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialPackagingHierarchy;
import com.cretas.aims.entity.bom.BomRecipeItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialPackagingHierarchyRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.material.MaterialPackagingSpecRepository;
import com.cretas.aims.service.UnitConversionService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.processsecret.ProcessSecretRecipeGuard;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import com.cretas.aims.service.uom.MaterialUomConverter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SupplyChainMaterialUnitContractTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final MaterialBatchRepository batches = mock(MaterialBatchRepository.class);
    private final BomRecipeItemRepository recipes = mock(BomRecipeItemRepository.class);
    private final WarehouseResolver warehouses = mock(WarehouseResolver.class);
    private final MaterialPackagingHierarchyRepository hierarchy = mock(MaterialPackagingHierarchyRepository.class);
    private final BomExpansionService bom = new BomExpansionService(
            batches, mock(ProductionPlanRepository.class), warehouses, recipes);
    private final BomExpansionTool tool = new BomExpansionTool();

    @BeforeEach
    void wireEntryPoint() {
        var converter = new MaterialUomConverter(hierarchy, mock(MaterialPackagingSpecRepository.class),
                mock(RawMaterialTypeRepository.class),
                new UnitConversionService(new UnitContractServiceImpl(null, null, null, null)));
        ReflectionTestUtils.setField(bom, "materialUomConverter", converter);
        ReflectionTestUtils.setField(tool, "bomExpansionService", bom);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        var guard = mock(ProcessSecretRecipeGuard.class);
        when(guard.permitsProduct(eq("F006"), eq("product-private"), any(), anyString())).thenReturn(true);
        ReflectionTestUtils.setField(tool, "processSecretGuard", guard);

        when(warehouses.productionPickingWarehouseIds("F006")).thenReturn(List.of("picking"));
        when(warehouses.resolveWorkshopId("F006")).thenReturn("picking");
        when(warehouses.resolveLogisticsId("F006")).thenReturn("logistics");
        when(recipes.findCurrentByProduct("F006", "product-private")).thenReturn(List.of(
                recipe("material-private", "鸡肉", "箱"),
                recipe("material-known", "盐", "kg")));
        when(batches.findAvailableBatchesFEFOByWarehouse("F006", "material-private", "picking"))
                .thenReturn(List.of(stock(1L, "8", "kg")));
        when(batches.findAvailableBatchesFEFOByWarehouse("F006", "material-known", "picking"))
                .thenReturn(List.of(stock(2L, "1", "kg")));
    }

    @ParameterizedTest
    @CsvSource({"zh-CN, 未配置", "en-US, not configured", "it-IT, non è configurata"})
    void toolReportsUnknownStockWithoutCountingItAsKg(String language, String text) throws Exception {
        try (var ignored = RequestLocaleContext.bind(language)) {
            var response = mapper.readTree(tool.execute(call(), Map.of("factoryId", "F006", "userId", 9L)));
            assertThat(response.path("success").asBoolean()).isTrue();
            assertThat(response.path("data").path("message").asText()).contains(text).doesNotContain("material-private");
            var data = response.path("data").path("data");
            var issue = data.path("unconfiguredMaterials").get(0);
            assertThat(issue.path("materialName").asText()).isEqualTo("鸡肉");
            assertThat(issue.path("reason").asText()).contains(text, "箱", "kg");
            assertThat(issue.size()).isEqualTo(2);
            assertThat(data.path("stockCheck").path("allSatisfied").asBoolean()).isFalse();
            assertThat(data.path("stockCheck").path("allocations").asInt()).isZero();
            assertThat(data.path("shortfalls").size()).isEqualTo(1);
            assertThat(data.path("shortfalls").get(0).path("materialName").asText()).isEqualTo("盐");
            assertThat(data.path("shortfalls").get(0).path("shortfall").decimalValue())
                    .isEqualByComparingTo("1");
        }
    }

    @Test
    void configuredCartonWeightKeepsTheShortageInStockUnits() throws Exception {
        var conversion = new MaterialPackagingHierarchy();
        conversion.setLevel1Unit("kg");
        conversion.setLevel2Unit("箱");
        conversion.setLevel1PerLevel2(new BigDecimal("5"));
        when(hierarchy.findByMaterialTypeId("material-private")).thenReturn(Optional.of(conversion));

        var data = mapper.readTree(tool.execute(call(), Map.of("factoryId", "F006", "userId", 9L)))
                .path("data").path("data");
        assertThat(data.has("unconfiguredMaterials")).isFalse();
        var chicken = data.path("shortfalls").get(0);
        assertThat(chicken.path("materialName").asText()).isEqualTo("鸡肉");
        assertThat(chicken.path("unit").asText()).isEqualTo("kg");
        assertThat(chicken.path("required").decimalValue()).isEqualByComparingTo("10");
        assertThat(chicken.path("available").decimalValue()).isEqualByComparingTo("8");
        assertThat(chicken.path("shortfall").decimalValue()).isEqualByComparingTo("2");
    }

    @Test
    void mixedStockUnitsAreConvertedBeforeAddingAndAllocationsStayInTheirNativeUnits() {
        when(recipes.findCurrentByProduct("F006", "product-private"))
                .thenReturn(List.of(recipe("material-private", "鸡肉", "kg")));
        when(batches.findAvailableBatchesFEFOByWarehouse("F006", "material-private", "picking"))
                .thenReturn(List.of(stock(1L, "750", "g"), stock(2L, "2", "kg")));

        var requirements = bom.expandBOM("F006", "product-private", new BigDecimal("2"));
        var result = bom.checkMaterialAvailability("F006", requirements);
        assertThat(result.isAllSatisfied()).isTrue();
        assertThat(result.getAllocations()).satisfiesExactly(
                allocation -> assertThat(allocation.getAllocatedQuantity()).isEqualByComparingTo("750"),
                allocation -> assertThat(allocation.getAllocatedQuantity()).isEqualByComparingTo("1.25"));
    }

    @Test
    void allocationForConsumptionRejectsUnconfiguredRowsBeforeAnyWrite() {
        var requirements = bom.expandBOM("F006", "product-private", new BigDecimal("2"));
        assertThatThrownBy(() -> bom.checkMaterialAvailability("F006", requirements))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getMessage()).contains("未配置").doesNotContain("material-private");
                    assertThat(failure.getActionHint()).isNotBlank();
                });
    }

    private ToolCall call() {
        return ToolCall.builder().id("unit-contract").function(ToolCall.FunctionCall.builder()
                .name(tool.getToolName()).arguments("{\"productTypeId\":\"product-private\",\"quantity\":2}")
                .build()).build();
    }

    private static BomRecipeItem recipe(String id, String name, String unit) {
        var recipe = new BomRecipeItem();
        recipe.setMaterialTypeId(id);
        recipe.setMaterialName(name);
        recipe.setActualQuantity(BigDecimal.ONE);
        recipe.setUnit(unit);
        return recipe;
    }

    private static MaterialBatch stock(long id, String amount, String unit) {
        var batch = new MaterialBatch();
        batch.setId("batch-" + id);
        batch.setReceiptQuantity(new BigDecimal(amount));
        batch.setQuantityUnit(unit);
        return batch;
    }
}
