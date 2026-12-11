package com.cretas.aims.service.bom;

import com.cretas.aims.dto.yield.ThreePriceSkuDTO;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.bom.OverheadCostConfig;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.entity.rd.QuotationTask;
import com.cretas.aims.event.ProductionCostUpdatedEvent;
import com.cretas.aims.event.listener.OrderCostAlarmListener;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.bom.OverheadCostConfigRepository;
import com.cretas.aims.repository.bom.ProductCostVarianceConfigRepository;
import com.cretas.aims.repository.rd.QuotationTaskRepository;
import com.cretas.aims.service.NotificationService;
import com.cretas.aims.service.bom.StandardCostService.StandardUnitCost;
import com.cretas.aims.service.bom.impl.CostVarianceServiceImpl;
import com.cretas.aims.service.bom.impl.StandardCostServiceImpl;
import com.cretas.aims.service.yield.ThreePriceComparisonService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B520 评审 H1: 超支对比的标准口径必须与实际成本同口径 (料 + 人工, 不含制费)。
 *
 * <p>实际成本 (批次单位成本 / WIP 滚算) 里没有按配置分摊的制费; 标准侧若把制费加进去,
 * 标准就系统性偏高, 超支推送 / 三价对比的超支标记 / 订单成本拆分的偏差都会变弱甚至消失。
 * 这里用真实的 {@link StandardCostServiceImpl} + {@link CostVarianceServiceImpl} 接到真实的
 * 报警监听器和三价对比服务上: 料 + 人工口径已超支 20% 的产品, 工厂配了制费后仍然必须报出来。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StandardOverheadOverBudgetBasisContractTest {

    private static final String FACTORY = "F-B520-H1";
    private static final String PT = "PT-B520-H1";

    @Mock private BomRecipeService bomRecipeService;
    @Mock private QuotationTaskRepository quotationTaskRepository;
    @Mock private OverheadCostConfigRepository overheadCostConfigRepository;
    @Mock private ProductionBatchRepository productionBatchRepository;
    @Mock private ProductTypeRepository productTypeRepository;
    @Mock private ProductCostVarianceConfigRepository varianceConfigRepository;
    @Mock private NotificationService notificationService;

    private StandardCostService standardCostService;
    private CostVarianceService costVarianceService;

    @BeforeEach
    void setUp() {
        standardCostService = new StandardCostServiceImpl(bomRecipeService, quotationTaskRepository,
                overheadCostConfigRepository, productionBatchRepository, productTypeRepository);
        // 无阈值配置 → 系统默认 10%
        costVarianceService = new CostVarianceServiceImpl(varianceConfigRepository);

        // 料 8.00 + 人工 (10 元/kg × 0.2 kg) 2.00 = 标准 10.00 元/盒
        BomRecipe recipe = new BomRecipe();
        recipe.setFactoryId(FACTORY);
        recipe.setProductTypeId(PT);
        recipe.setTotalMaterialCost(new BigDecimal("8.00"));
        recipe.setOutputQuantityPerUnit(new BigDecimal("200"));
        recipe.setOutputUnit("g");
        when(bomRecipeService.getCurrentRecipe(FACTORY, PT)).thenReturn(Optional.of(recipe));
        QuotationTask task = new QuotationTask();
        task.setLaborPerKg(new BigDecimal("10.00"));
        when(quotationTaskRepository.findFirstByFactoryIdAndProductTypeIdOrderByCreatedAtDesc(FACTORY, PT))
                .thenReturn(Optional.of(task));

        ProductType productType = new ProductType();
        productType.setId(PT);
        productType.setFactoryId(FACTORY);
        productType.setName("卤牛肉");
        productType.setCode(PT);
        productType.setUnit("盒");
        productType.setIsActive(true);
        productType.setUnitPrice(new BigDecimal("30.00"));
        when(productTypeRepository.findByIdAndFactoryId(PT, FACTORY)).thenReturn(Optional.of(productType));
        when(productTypeRepository.findById(PT)).thenReturn(Optional.of(productType));
        when(productTypeRepository.findByFactoryIdAndIsActiveTrue(FACTORY)).thenReturn(List.of(productType));

        // 工厂配了 5000 元/月固定制费, 分摊月完工 1000 盒 → 制费 5.00 元/盒
        OverheadCostConfig config = new OverheadCostConfig();
        config.setFactoryId(FACTORY);
        config.setName("折旧");
        config.setAllocationMethod("FIXED");
        config.setPriceUnit("元/月");
        config.setUnitPrice(new BigDecimal("5000"));
        config.setAllocationRate(BigDecimal.ONE);
        config.setIsActive(true);
        when(overheadCostConfigRepository.findByFactoryIdAndIsActiveTrueAndDeletedAtIsNullOrderBySortOrderAsc(FACTORY))
                .thenReturn(List.of(config));
        List<Object[]> completions = new ArrayList<>();
        completions.add(new Object[]{"盒", new BigDecimal("1000")});
        when(productionBatchRepository.sumCompletedFinishedGoodsOutputByUnit(eq(FACTORY), any(), any()))
                .thenReturn(completions);

        when(notificationService.sendToRole(anyString(), any(), anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(List.of());
    }

    @Test
    void overheadIsConfiguredAndAllocatedInThisFixture() {
        StandardUnitCost std = standardCostService.resolveStandardUnitCost(FACTORY, PT);

        // 阳性对照: 制费确实算出来了 (否则下面几条「仍然报警」什么也没证明)
        assertThat(std.getOverheadUnitCost()).isEqualByComparingTo("5.00");
    }

    @Test
    void comparisonStandardStaysMaterialPlusLabourWhenOverheadIsConfigured() {
        StandardUnitCost std = standardCostService.resolveStandardUnitCost(FACTORY, PT);

        // 订单成本拆分 (SalesServiceImpl) 与报警监听器读的就是这个值
        assertThat(std.getTotalUnitCost()).isEqualByComparingTo("10.00");
        assertThat(std.isLaborIncluded()).isTrue();
    }

    @Test
    void alarmStillFiresForAProductOverBudgetOnMaterialAndLabour() {
        OrderCostAlarmListener listener = new OrderCostAlarmListener(
                standardCostService, costVarianceService, notificationService, productTypeRepository);

        // 实际 12.00 vs 料 + 人工标准 10.00 → 超支 20% > 阈值 10%
        listener.onProductionCostUpdated(new ProductionCostUpdatedEvent(
                this, FACTORY, 7L, PT, new BigDecimal("12.00"), new BigDecimal("1200.00")));

        verify(notificationService, times(1)).sendToRole(eq(FACTORY), eq(FactoryUserRole.sales_manager),
                anyString(), anyString(), any(), anyString(), any());
        verify(notificationService, times(1)).sendToRole(eq(FACTORY), eq(FactoryUserRole.factory_super_admin),
                anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void alarmStaysQuietWhenActualIsWithinThresholdOfMaterialAndLabour() {
        OrderCostAlarmListener listener = new OrderCostAlarmListener(
                standardCostService, costVarianceService, notificationService, productTypeRepository);

        // 阴性对照: 实际 10.50 → 超支 5% < 10%
        listener.onProductionCostUpdated(new ProductionCostUpdatedEvent(
                this, FACTORY, 8L, PT, new BigDecimal("10.50"), new BigDecimal("1050.00")));

        verify(notificationService, never()).sendToRole(anyString(), any(), anyString(), anyString(), any(),
                anyString(), any());
    }

    @Test
    void threePriceFlagAndFilterStillMarkTheProductOverBudget() {
        ProductionBatch batch = new ProductionBatch();
        batch.setBatchNumber("B520-H1-1");
        batch.setUnitCost(new BigDecimal("12.0000"));
        when(productionBatchRepository.findRecentPricedBatches(eq(FACTORY), eq(PT), any()))
                .thenReturn(List.of(batch));
        ThreePriceComparisonService threePrice = new ThreePriceComparisonService(
                productTypeRepository, productionBatchRepository, standardCostService, costVarianceService);

        List<ThreePriceSkuDTO> all = threePrice.compareBySku(FACTORY, false, false, null);
        assertThat(all).hasSize(1);
        assertThat(all.get(0).getOverBudget()).isTrue();
        assertThat(all.get(0).getVariancePct()).isEqualByComparingTo("20.00");
        assertThat(all.get(0).getStandardCost()).isEqualByComparingTo("10.00");

        // 「只看超支」过滤也必须留下它
        assertThat(threePrice.compareBySku(FACTORY, false, true, null)).hasSize(1);
    }
}
