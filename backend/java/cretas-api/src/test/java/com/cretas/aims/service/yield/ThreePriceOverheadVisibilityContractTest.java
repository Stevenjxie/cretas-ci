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
 * 序列化后的任何字段都不含制费金额, 口径说明里的制费部分是固定的中性文案 (不随真实状态变);
 * 有权限 → 原样透出金额 / 状态 / 月份 / 说明。standardCost 始终是料 + 人工 (不含制费)。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ThreePriceOverheadVisibilityContractTest {

    private static final String F = "F-B520";
    /** 特意选一个不会和其它字段撞的数, 用来在整段 JSON 里搜。 */
    private static final String OVERHEAD = "7.3719";
    /** 料 + 人工 (对比口径)。 */
    private static final String STANDARD = "10.0000";
    private static final String WITH_OVERHEAD = "17.3719";
    private static final String HIDDEN_HINT = "标准成本含人工；制费信息按权限不显示";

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

    private void standard(OverheadStatus status, String overhead, String overheadHint) {
        when(standardCostService.resolveStandardUnitCost(F, "PT-1")).thenReturn(
                StandardCostService.StandardUnitCost.builder()
                        .materialUnitCost(new BigDecimal("8.0000"))
                        .laborUnitCost(new BigDecimal("2.0000"))
                        .overheadUnitCost(overhead == null ? null : new BigDecimal(overhead))
                        .overheadStatus(status)
                        .overheadMonth("2026-11")
                        .overheadMonthBasis(StandardCostService.OverheadMonthBasis.LAST_CLOSED_MONTH)
                        .overheadHint(overheadHint)
                        .totalUnitCost(new BigDecimal(STANDARD))
                        .totalUnitCostWithOverhead(overhead == null ? null : new BigDecimal(WITH_OVERHEAD))
                        .laborIncluded(true)
                        .caliberHint("标准成本含人工")
                        .build());
    }

    private static final String ALLOCATED_HINT = "制费单列，不参与超支对比：按上月（2026-11）固定制费合计 ÷ 该月完工成品数量 (盒) 分摊";
    private static final String NO_COMPLETIONS_HINT = "上月（2026-11）无完工，制费无法分摊；另有 2 项非固定月度制费配置未计入";

    @Test
    void roleWithoutPricePermissionGetsNullOverheadAndHiddenStatus() throws Exception {
        standard(OverheadStatus.ALLOCATED, OVERHEAD, ALLOCATED_HINT);

        ThreePriceSkuDTO row = service.compareBySku(F, true, false, null).get(0);

        assertThat(row.getOverheadUnitCost()).isNull();
        assertThat(row.getStandardCostWithOverhead()).isNull();
        assertThat(row.getOverheadStatus()).isEqualTo("HIDDEN_BY_PERMISSION");
        assertThat(row.getStandardCost()).isNull();
        assertThat(row.getCaliberHint()).isEqualTo(HIDDEN_HINT);
        String json = new ObjectMapper().registerModule(new JavaTimeModule()).writeValueAsString(row);
        assertThat(json).doesNotContain(OVERHEAD).doesNotContain("7.37").doesNotContain("17.37")
                .doesNotContain("ALLOCATED").doesNotContain("分摊").doesNotContain("不参与超支对比");
    }

    @Test
    void hiddenStatusDoesNotLeakWhetherTheMonthHadCompletions() throws Exception {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

        standard(OverheadStatus.NO_COMPLETIONS, null, NO_COMPLETIONS_HINT);
        ThreePriceSkuDTO noCompletions = service.compareBySku(F, true, false, null).get(0);
        standard(OverheadStatus.ALLOCATED, OVERHEAD, ALLOCATED_HINT);
        ThreePriceSkuDTO allocated = service.compareBySku(F, true, false, null).get(0);
        standard(OverheadStatus.NOT_CONFIGURED, null, null);
        ThreePriceSkuDTO notConfigured = service.compareBySku(F, true, false, null).get(0);

        assertThat(noCompletions.getOverheadUnitCost()).isNull();
        assertThat(noCompletions.getOverheadStatus()).isEqualTo("HIDDEN_BY_PERMISSION");
        // 口径说明: 制费部分是固定中性文案, 真实状态 (无完工 / 未计入条数 / 已分摊) 一个字都不带
        assertThat(noCompletions.getCaliberHint()).isEqualTo(HIDDEN_HINT)
                .doesNotContain("无完工").doesNotContain("无法分摊").doesNotContain("未计入");
        // 三种真实状态下, 无权限者拿到的整行完全相同 → 分辨不出是哪一种
        String json = mapper.writeValueAsString(noCompletions);
        assertThat(mapper.writeValueAsString(allocated)).isEqualTo(json);
        assertThat(mapper.writeValueAsString(notConfigured)).isEqualTo(json);
        assertThat(json).doesNotContain("NO_COMPLETIONS").doesNotContain("无完工");
    }

    @Test
    void roleWithPricePermissionSeesOverheadAsItsOwnLineBesideTheStandardCost() {
        standard(OverheadStatus.ALLOCATED, OVERHEAD, ALLOCATED_HINT);

        ThreePriceSkuDTO row = service.compareBySku(F, false, false, null).get(0);

        assertThat(row.getOverheadUnitCost()).isEqualByComparingTo(OVERHEAD);
        assertThat(row.getOverheadStatus()).isEqualTo("ALLOCATED");
        assertThat(row.getOverheadMonth()).isEqualTo("2026-11");
        assertThat(row.getOverheadMonthBasis()).isEqualTo("LAST_CLOSED_MONTH");
        // 对比用的标准不含制费; 含制费合计单独一个字段
        assertThat(row.getStandardCost()).isEqualByComparingTo(STANDARD);
        assertThat(row.getStandardCostWithOverhead()).isEqualByComparingTo(WITH_OVERHEAD);
        assertThat(row.getCaliberHint()).isEqualTo("标准成本含人工；" + ALLOCATED_HINT);
    }

    @Test
    void noCompletionsIsShownAsNullWithItsStatusNeverZero() {
        standard(OverheadStatus.NO_COMPLETIONS, null, NO_COMPLETIONS_HINT);

        ThreePriceSkuDTO row = service.compareBySku(F, false, false, null).get(0);

        assertThat(row.getOverheadUnitCost()).isNull();
        assertThat(row.getStandardCostWithOverhead()).isNull();
        assertThat(row.getOverheadStatus()).isEqualTo("NO_COMPLETIONS");
        assertThat(row.getStandardCost()).isEqualByComparingTo("10.0000");
        assertThat(row.getCaliberHint()).contains("上月（2026-11）无完工，制费无法分摊");
    }
}
