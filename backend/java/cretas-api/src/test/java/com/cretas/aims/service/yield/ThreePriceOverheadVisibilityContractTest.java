package com.cretas.aims.service.yield;

import com.cretas.aims.dto.yield.ThreePriceSkuDTO;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.service.bom.CostVarianceService;
import com.cretas.aims.service.bom.StandardCostService;
import com.cretas.aims.service.bom.StandardCostService.OverheadStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * B520: 三价对比出口的制费可见性。无价格权限 → 制费金额为 null、状态只回 HIDDEN_BY_PERMISSION,
 * 序列化后的任何字段都不含制费金额; 有权限 → 原样透出金额 / 状态 / 月份。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ThreePriceOverheadVisibilityContractTest {

    private static final String F = "F-B520";
    /** 特意选一个不会和其它字段撞的数, 用来在整段 JSON 里搜。 */
    private static final String OVERHEAD = "7.3719";
    private static final String STANDARD = "17.3719";

    @Mock private ProductTypeRepository productTypeRepository;
    @Mock private ProductionBatchRepository productionBatchRepository;
    @Mock private StandardCostService standardCostService;
    @Mock private CostVarianceService costVarianceService;
    @InjectMocks private ThreePriceComparisonService service;

    @BeforeEach
    void setUp() {
        ProductType pt = new ProductType();
        pt.setId("PT-1");
        pt.setName("卤牛肉");
        pt.setCode("PT-1");
        pt.setUnit("盒");
        pt.setIsActive(true);
        pt.setUnitPrice(new BigDecimal("50.00"));
        when(productTypeRepository.findByFactoryIdAndIsActiveTrue(F)).thenReturn(List.of(pt));
        ProductionBatch batch = new ProductionBatch();
        batch.setBatchNumber("B-1");
        batch.setUnitCost(new BigDecimal("18.0000"));
        when(productionBatchRepository.findRecentPricedBatches(eq(F), eq("PT-1"), any())).thenReturn(List.of(batch));
        when(costVarianceService.computeVariancePct(any(), any())).thenReturn(new BigDecimal("3.62"));
        when(costVarianceService.resolveThreshold(F, "PT-1")).thenReturn(new BigDecimal("10"));
    }

    private void standard(OverheadStatus status, String overhead, String total) {
        when(standardCostService.resolveStandardUnitCost(F, "PT-1")).thenReturn(
                StandardCostService.StandardUnitCost.builder()
                        .materialUnitCost(new BigDecimal("8.0000"))
                        .laborUnitCost(new BigDecimal("2.0000"))
                        .overheadUnitCost(overhead == null ? null : new BigDecimal(overhead))
                        .overheadStatus(status)
                        .overheadMonth("2026-11")
                        .totalUnitCost(new BigDecimal(total))
                        .laborIncluded(true)
                        .caliberHint("标准成本含人工和制费")
                        .build());
    }

    @Test
    void roleWithoutPricePermissionGetsNullOverheadAndHiddenStatus() throws Exception {
        standard(OverheadStatus.ALLOCATED, OVERHEAD, STANDARD);

        ThreePriceSkuDTO row = service.compareBySku(F, true, false, null).get(0);

        assertThat(row.getOverheadUnitCost()).isNull();
        assertThat(row.getOverheadStatus()).isEqualTo("HIDDEN_BY_PERMISSION");
        assertThat(row.getStandardCost()).isNull();
        String json = new ObjectMapper().registerModule(new JavaTimeModule()).writeValueAsString(row);
        assertThat(json).doesNotContain(OVERHEAD).doesNotContain("7.37").doesNotContain("ALLOCATED");
    }

    @Test
    void hiddenStatusDoesNotLeakWhetherTheMonthHadCompletions() {
        standard(OverheadStatus.NO_COMPLETIONS, null, "10.0000");

        ThreePriceSkuDTO row = service.compareBySku(F, true, false, null).get(0);

        assertThat(row.getOverheadUnitCost()).isNull();
        assertThat(row.getOverheadStatus()).isEqualTo("HIDDEN_BY_PERMISSION");
    }

    @Test
    void roleWithPricePermissionSeesAllocatedOverheadInsideTheStandardCost() {
        standard(OverheadStatus.ALLOCATED, OVERHEAD, STANDARD);

        ThreePriceSkuDTO row = service.compareBySku(F, false, false, null).get(0);

        assertThat(row.getOverheadUnitCost()).isEqualByComparingTo(OVERHEAD);
        assertThat(row.getOverheadStatus()).isEqualTo("ALLOCATED");
        assertThat(row.getOverheadMonth()).isEqualTo("2026-11");
        assertThat(row.getStandardCost()).isEqualByComparingTo(STANDARD);
    }

    @Test
    void noCompletionsIsShownAsNullWithItsStatusNeverZero() {
        standard(OverheadStatus.NO_COMPLETIONS, null, "10.0000");

        ThreePriceSkuDTO row = service.compareBySku(F, false, false, null).get(0);

        assertThat(row.getOverheadUnitCost()).isNull();
        assertThat(row.getOverheadStatus()).isEqualTo("NO_COMPLETIONS");
        assertThat(row.getStandardCost()).isEqualByComparingTo("10.0000");
    }
}
