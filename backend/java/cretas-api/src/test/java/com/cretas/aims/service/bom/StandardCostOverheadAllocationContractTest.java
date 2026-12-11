package com.cretas.aims.service.bom;

import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.bom.OverheadCostConfig;
import com.cretas.aims.entity.rd.QuotationTask;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.bom.OverheadCostConfigRepository;
import com.cretas.aims.repository.rd.QuotationTaskRepository;
import com.cretas.aims.service.bom.StandardCostService.OverheadMonthBasis;
import com.cretas.aims.service.bom.StandardCostService.OverheadStatus;
import com.cretas.aims.service.bom.StandardCostService.StandardUnitCost;
import com.cretas.aims.service.bom.impl.StandardCostServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * B520 (Steve 2026-12-11): 标准制费 = 该月工厂启用的 FIXED 制费配置合计 ÷ 该月工厂完工成品数量 (同单位)。
 * 该月无完工 → null + NO_COMPLETIONS (绝不为 0); 非 FIXED 配置不套公式。
 * 制费单列: totalUnitCost 仍是料 + 人工 (超支对比口径), 含制费合计在 totalUnitCostWithOverhead。
 * 没给期间 → Asia/Shanghai 上一个已结束月, 并在返回值里说明。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StandardCostOverheadAllocationContractTest {

    private static final String FACTORY = "F-B520";
    private static final String OTHER_FACTORY = "F-OTHER";
    private static final String PT = "PT-B520";
    private static final YearMonth NOV = YearMonth.of(2026, 11);
    private static final LocalDateTime NOV_FROM = LocalDateTime.of(2026, 11, 1, 0, 0);
    private static final LocalDateTime NOV_UNTIL = LocalDateTime.of(2026, 12, 1, 0, 0);

    @Mock private BomRecipeService bomRecipeService;
    @Mock private QuotationTaskRepository quotationTaskRepository;
    @Mock private OverheadCostConfigRepository overheadCostConfigRepository;
    @Mock private ProductionBatchRepository productionBatchRepository;
    @Mock private ProductTypeRepository productTypeRepository;

    private StandardCostServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new StandardCostServiceImpl(bomRecipeService, quotationTaskRepository,
                overheadCostConfigRepository, productionBatchRepository, productTypeRepository);
        // 料 8.00 元/盒; 单位成品 200g; 研发预估人工 10 元/kg → 人工 2.00; 料 + 人工 = 10.0000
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
        productType.setUnit("盒");
        when(productTypeRepository.findByIdAndFactoryId(PT, FACTORY)).thenReturn(Optional.of(productType));
    }

    private static OverheadCostConfig config(String factory, String method, String priceUnit, String amount) {
        OverheadCostConfig c = new OverheadCostConfig();
        c.setFactoryId(factory);
        c.setName("制费-" + amount);
        c.setAllocationMethod(method);
        c.setPriceUnit(priceUnit);
        c.setUnitPrice(new BigDecimal(amount));
        c.setAllocationRate(BigDecimal.ONE);
        c.setIsActive(true);
        return c;
    }

    private void configs(OverheadCostConfig... list) {
        when(overheadCostConfigRepository.findByFactoryIdAndIsActiveTrueAndDeletedAtIsNullOrderBySortOrderAsc(FACTORY))
                .thenReturn(List.of(list));
    }

    private void completions(Object[]... rows) {
        List<Object[]> list = new ArrayList<>(List.of(rows));
        when(productionBatchRepository.sumCompletedFinishedGoodsOutputByUnit(FACTORY, NOV_FROM, NOV_UNTIL))
                .thenReturn(list);
    }

    private static Object[] row(String unit, String quantity) {
        return new Object[]{unit, new BigDecimal(quantity)};
    }

    @Test
    void twoFixedConfigsOverThousandCompletedUnitsGiveFivePerUnitAsItsOwnLine() {
        configs(config(FACTORY, "FIXED", "元/月", "3000"), config(FACTORY, "FIXED", "元/月", "2000"));
        completions(row("盒", "1000"));

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadStatus()).isEqualTo(OverheadStatus.ALLOCATED);
        assertThat(std.getOverheadUnitCost()).isEqualByComparingTo("5.00");
        // 对比用的标准仍是料 8 + 人工 2, 不含制费; 含制费合计 = 10 + 5, 恰好多出制费
        assertThat(std.getTotalUnitCost()).isEqualByComparingTo("10.00");
        assertThat(std.getTotalUnitCostWithOverhead()).isEqualByComparingTo("15.00");
        assertThat(std.getTotalUnitCostWithOverhead().subtract(std.getTotalUnitCost()))
                .isEqualByComparingTo(std.getOverheadUnitCost());
        assertThat(std.isLaborIncluded()).isTrue();
        assertThat(std.getOverheadMonth()).isEqualTo("2026-11");
        assertThat(std.getOverheadMonthBasis()).isEqualTo(OverheadMonthBasis.REQUESTED);
        assertThat(std.getOverheadHint()).contains("制费").contains("2026-11").contains("不参与超支对比")
                .doesNotContain("上月");
        // 口径说明本身与 B520 之前一字不差 (制费说明在 overheadHint, 不混进来)
        assertThat(std.getCaliberHint()).isEqualTo("标准成本含人工 (料 + 研发预估人工)，与含人工的实际成本同口径可比");
    }

    @Test
    void noCompletionsLeavesOverheadNullWithExplicitStatusAndTotalWithoutOverhead() {
        configs(config(FACTORY, "FIXED", "元/月", "3000"), config(FACTORY, "FIXED", "元/月", "2000"));
        completions();

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadStatus()).isEqualTo(OverheadStatus.NO_COMPLETIONS);
        assertThat(std.getOverheadUnitCost()).as("无完工 → null, 绝不为 0").isNull();
        assertThat(std.getTotalUnitCost()).as("总成本只含料 + 人工, 不补 0 也不置空").isEqualByComparingTo("10.00");
        assertThat(std.getTotalUnitCostWithOverhead()).as("没有制费就没有含制费合计, 不拿 10 冒充").isNull();
        assertThat(std.getOverheadHint()).contains("2026-11无完工，制费无法分摊");
    }

    @Test
    void zeroQuantityRowIsStillNoCompletions() {
        configs(config(FACTORY, "FIXED", "元/月", "5000"));
        completions(row("盒", "0"));

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadStatus()).isEqualTo(OverheadStatus.NO_COMPLETIONS);
        assertThat(std.getOverheadUnitCost()).isNull();
    }

    @Test
    void completionsInAnotherUnitAreExcludedFromTheDenominator() {
        configs(config(FACTORY, "FIXED", "元/月", "5000"));
        completions(row("盒", "500"), row("kg", "9500"));

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        // 5000 ÷ 500 盒 = 10; 若把 kg 也加进来会得到 0.5
        assertThat(std.getOverheadUnitCost()).isEqualByComparingTo("10.00");

        completions(row("kg", "9500"));
        StandardUnitCost onlyOtherUnit = service.resolveStandardUnitCost(FACTORY, PT, NOV);
        assertThat(onlyOtherUnit.getOverheadStatus()).isEqualTo(OverheadStatus.NO_COMPLETIONS);
        assertThat(onlyOtherUnit.getOverheadUnitCost()).isNull();
    }

    @Test
    void denominatorIsReadForTheRequestedMonthAndFactoryOnly() {
        configs(config(FACTORY, "FIXED", "元/月", "5000"));
        completions(row("盒", "1000"));
        // 十二月有完工, 但问的是十一月 → 不应被读到
        when(productionBatchRepository.sumCompletedFinishedGoodsOutputByUnit(
                FACTORY, LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2027, 1, 1, 0, 0)))
                .thenReturn(new ArrayList<>(List.<Object[]>of(row("盒", "10"))));

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadUnitCost()).isEqualByComparingTo("5.00");
        verify(productionBatchRepository).sumCompletedFinishedGoodsOutputByUnit(FACTORY, NOV_FROM, NOV_UNTIL);
        verify(productionBatchRepository, never()).sumCompletedFinishedGoodsOutputByUnit(
                eq(OTHER_FACTORY), any(), any());
        verify(overheadCostConfigRepository, never())
                .findByFactoryIdAndIsActiveTrueAndDeletedAtIsNullOrderBySortOrderAsc(OTHER_FACTORY);
        verify(overheadCostConfigRepository, never()).findAll();
        verify(productTypeRepository).findByIdAndFactoryId(PT, FACTORY);
    }

    @Test
    void twoArgumentEntryUsesTheLastClosedShanghaiMonthAndSaysSo() {
        // UTC 2026-11-30 16:30 = 上海 2026-12-01 00:30 → 当前月是十二月, 上一个已结束月是十一月
        // (按 UTC 算会得到十月, 按当前月算会得到十二月)
        ReflectionTestUtils.setField(service, "clock",
                Clock.fixed(Instant.parse("2026-11-30T16:30:00Z"), ZoneOffset.UTC));
        configs(config(FACTORY, "FIXED", "元/月", "5000"));
        completions(row("盒", "1000"));
        when(productionBatchRepository.sumCompletedFinishedGoodsOutputByUnit(
                FACTORY, LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2027, 1, 1, 0, 0)))
                .thenReturn(new ArrayList<>(List.<Object[]>of(row("盒", "100"))));
        when(productionBatchRepository.sumCompletedFinishedGoodsOutputByUnit(
                FACTORY, LocalDateTime.of(2026, 10, 1, 0, 0), LocalDateTime.of(2026, 11, 1, 0, 0)))
                .thenReturn(new ArrayList<>(List.<Object[]>of(row("盒", "10"))));

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT);

        assertThat(std.getOverheadMonth()).isEqualTo("2026-11");
        assertThat(std.getOverheadMonthBasis()).isEqualTo(OverheadMonthBasis.LAST_CLOSED_MONTH);
        assertThat(std.getOverheadUnitCost()).isEqualByComparingTo("5.00");
        assertThat(std.getOverheadHint()).contains("上月（2026-11").contains("上一个已结束月");
        verify(productionBatchRepository, never()).sumCompletedFinishedGoodsOutputByUnit(
                FACTORY, LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2027, 1, 1, 0, 0));
    }

    @Test
    void lastClosedMonthCrossesTheYearBoundaryAndReportsNoCompletionsForThatMonth() {
        // 上海 2027-01-15 → 上一个已结束月 = 2026-12; 该月没有完工
        ReflectionTestUtils.setField(service, "clock",
                Clock.fixed(Instant.parse("2027-01-15T02:00:00Z"), ZoneOffset.UTC));
        configs(config(FACTORY, "FIXED", "元/月", "5000"));
        completions(row("盒", "1000"));

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT);

        assertThat(std.getOverheadMonth()).isEqualTo("2026-12");
        assertThat(std.getOverheadMonthBasis()).isEqualTo(OverheadMonthBasis.LAST_CLOSED_MONTH);
        assertThat(std.getOverheadStatus()).isEqualTo(OverheadStatus.NO_COMPLETIONS);
        assertThat(std.getOverheadUnitCost()).isNull();
        assertThat(std.getOverheadHint()).contains("上月（2026-12").contains("无完工，制费无法分摊");
        verify(productionBatchRepository).sumCompletedFinishedGoodsOutputByUnit(
                FACTORY, LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2027, 1, 1, 0, 0));
    }

    @Test
    void anExplicitPeriodKeepsItsOwnMonthEvenWhenTheClockSaysOtherwise() {
        ReflectionTestUtils.setField(service, "clock",
                Clock.fixed(Instant.parse("2027-03-10T02:00:00Z"), ZoneOffset.UTC));
        configs(config(FACTORY, "FIXED", "元/月", "5000"));
        completions(row("盒", "1000"));

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadMonth()).isEqualTo("2026-11");
        assertThat(std.getOverheadMonthBasis()).isEqualTo(OverheadMonthBasis.REQUESTED);
        assertThat(std.getOverheadUnitCost()).isEqualByComparingTo("5.00");
    }

    @Test
    void inactiveDeletedAndForeignConfigsNeverEnterTheNumerator() {
        OverheadCostConfig inactive = config(FACTORY, "FIXED", "元/月", "700");
        inactive.setIsActive(false);
        OverheadCostConfig deleted = config(FACTORY, "FIXED", "元/月", "800");
        deleted.setDeletedAt(LocalDateTime.of(2026, 11, 2, 0, 0));
        OverheadCostConfig foreign = config(OTHER_FACTORY, "FIXED", "元/月", "900");
        // 即使仓储错误地把这些行返回, 服务也不计入 (仓储本身的过滤由 PostgreSQL 契约测试守)
        configs(config(FACTORY, "FIXED", "元/月", "3000"), inactive, deleted, foreign,
                config(FACTORY, "FIXED", "元/月", "2000"));
        completions(row("盒", "1000"));

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadUnitCost()).isEqualByComparingTo("5.00");
    }

    @Test
    void nonFixedOrNonMonthlyConfigsAreLeftUnappliedAndSaidSo() {
        configs(config(FACTORY, "FIXED", "元/月", "5000"),
                config(FACTORY, "PER_UNIT", "元/kg", "1.5"),
                config(FACTORY, "PER_BATCH", "元/批次", "200"),
                config(FACTORY, "FIXED", "元/年", "120000"));
        completions(row("盒", "1000"));

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadUnitCost()).isEqualByComparingTo("5.00");
        assertThat(std.getOverheadHint()).contains("3 项非固定月度制费配置未计入");
    }

    @Test
    void onlyNonFixedConfigsMeansNotConfiguredAndTotalUnchanged() {
        configs(config(FACTORY, "PER_UNIT", "元/kg", "1.5"));
        completions(row("盒", "1000"));

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadStatus()).isEqualTo(OverheadStatus.NOT_CONFIGURED);
        assertThat(std.getOverheadUnitCost()).isNull();
        assertThat(std.getTotalUnitCost()).isEqualByComparingTo("10.00");
    }

    @Test
    void noConfigAtAllKeepsThePreviousResultAndHint() {
        configs();

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadStatus()).isEqualTo(OverheadStatus.NOT_CONFIGURED);
        assertThat(std.getOverheadUnitCost()).isNull();
        assertThat(std.getTotalUnitCost()).isEqualByComparingTo("10.00");
        assertThat(std.getCaliberHint())
                .isEqualTo("标准成本含人工 (料 + 研发预估人工)，与含人工的实际成本同口径可比");
        assertThat(std.getOverheadHint()).isNull();
        assertThat(std.getTotalUnitCostWithOverhead()).isNull();
        verify(productionBatchRepository, never()).sumCompletedFinishedGoodsOutputByUnit(anyString(), any(), any());
    }

    @Test
    void productWithoutUnitCannotBeAllocated() {
        configs(config(FACTORY, "FIXED", "元/月", "5000"));
        completions(row("盒", "1000"));
        when(productTypeRepository.findByIdAndFactoryId(PT, FACTORY)).thenReturn(Optional.empty());

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadStatus()).isEqualTo(OverheadStatus.PRODUCT_UNIT_MISSING);
        assertThat(std.getOverheadUnitCost()).isNull();
        assertThat(std.getTotalUnitCost()).isEqualByComparingTo("10.00");
    }

    @Test
    void byProductGetsNoOverheadShare() {
        BomRecipe byProduct = new BomRecipe();
        byProduct.setFactoryId(FACTORY);
        byProduct.setProductTypeId(PT);
        byProduct.setTotalMaterialCost(new BigDecimal("3.00"));
        byProduct.setOutputRole(BomRecipe.OutputRole.BY_PRODUCT);
        when(bomRecipeService.getCurrentRecipe(FACTORY, PT)).thenReturn(Optional.of(byProduct));
        configs(config(FACTORY, "FIXED", "元/月", "5000"));
        completions(row("盒", "1000"));

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadStatus()).isEqualTo(OverheadStatus.NOT_APPLICABLE);
        assertThat(std.getOverheadUnitCost()).isNull();
        assertThat(std.getTotalUnitCost()).isEqualByComparingTo("3.00");
        verifyNoInteractions(overheadCostConfigRepository, productionBatchRepository);
    }

    @Test
    void incompleteStandardStillReportsOverheadButTotalStaysNull() {
        when(quotationTaskRepository.findFirstByFactoryIdAndProductTypeIdOrderByCreatedAtDesc(FACTORY, PT))
                .thenReturn(Optional.empty());
        configs(config(FACTORY, "FIXED", "元/月", "5000"));
        completions(row("盒", "1000"));

        StandardUnitCost std = service.resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadStatus()).isEqualTo(OverheadStatus.ALLOCATED);
        assertThat(std.getOverheadUnitCost()).isEqualByComparingTo("5.00");
        assertThat(std.getTotalUnitCost()).as("缺人工 → 总成本仍为 null, 不因有制费而拼出一个数").isNull();
        assertThat(std.getTotalUnitCostWithOverhead()).as("口径不全 → 含制费合计也为 null").isNull();
        assertThat(std.isLaborIncluded()).isFalse();
    }
}
