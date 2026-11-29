package com.cretas.aims.service.smartbi.impl;

import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.RankingItem;
import com.cretas.aims.dto.smartbi.UnifiedDashboardResponse;
import com.cretas.aims.entity.smartbi.SmartBiSalesData;
import com.cretas.aims.entity.smartbi.enums.UploadStatus;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgExcelUpload;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgFieldDefinition;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiDynamicDataRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgExcelUploadRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgFieldDefinitionRepository;
import com.cretas.aims.service.smartbi.DashboardPriceProjection;
import com.cretas.aims.service.smartbi.DynamicUploadRegionSales;
import com.cretas.aims.service.smartbi.MetricCalculatorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * LSM-REGION-DYN-1128: 驾驶舱区域排名 = 旧表 smart_bi_sales_data + 网页上传动态数据, 按 (factory_id, upload_id) 去重。
 * 真实 SQL (日期/金额解析、租户过滤) 见 DynamicUploadRegionSalesPostgresContractTest。
 */
class RegionRankingDynamicMergeContractTest {

    private static final String FACTORY = "LSMDEMO";
    private static final LocalDate START = LocalDate.of(2026, 6, 1);
    private static final LocalDate END = LocalDate.of(2026, 11, 27);
    private static final long SALES_UPLOAD = 5351L;
    private static final long WORKHOUR_UPLOAD = 5349L;
    private static final long LEGACY_ONLY_UPLOAD = 5304L;

    private SmartBiSalesDataRepository legacy;
    private SmartBiPgExcelUploadRepository uploads;
    private SmartBiPgFieldDefinitionRepository fields;
    private SmartBiDynamicDataRepository dynamic;
    private RegionAnalysisServiceImpl service;

    @BeforeEach
    void setUp() {
        legacy = mock(SmartBiSalesDataRepository.class);
        uploads = mock(SmartBiPgExcelUploadRepository.class);
        fields = mock(SmartBiPgFieldDefinitionRepository.class);
        dynamic = mock(SmartBiDynamicDataRepository.class);
        service = new RegionAnalysisServiceImpl(legacy, mock(MetricCalculatorService.class),
                new DynamicUploadRegionSales(uploads, fields, dynamic));

        when(uploads.findByFactoryIdAndUploadStatus(FACTORY, UploadStatus.COMPLETED)).thenReturn(List.of(
                upload(SALES_UPLOAD, FACTORY), upload(WORKHOUR_UPLOAD, FACTORY)));
        // 与 prod 上传 5351 相同的字段定义 (区域 semantic_type=region, 销售额 standard_name=sales_amount)
        when(fields.findByUploadIdOrderByDisplayOrder(SALES_UPLOAD)).thenReturn(List.of(
                field("日期", "time_period", "time", false, true, 0),
                field("区域", "区域", "region", false, false, 1),
                field("客户", "customer_name", null, false, false, 2),
                field("数量", "数量", null, true, false, 4),
                field("销售额", "sales_amount", null, true, false, 5)));
        // 工时表: 有日期和数值, 没有区域列 -> 不参与区域排名
        when(fields.findByUploadIdOrderByDisplayOrder(WORKHOUR_UPLOAD)).thenReturn(List.of(
                field("日期", "日期", "time", false, true, 0),
                field("工时", "工时", null, true, false, 1)));
        when(dynamic.sumAmountByRegionInDateRange(FACTORY, SALES_UPLOAD, "区域", "销售额", "日期",
                "2026-06-01", "2026-11-27")).thenReturn(rows(
                new Object[]{"北京", new BigDecimal("1200.50")},
                new Object[]{"上海", new BigDecimal("800.00")},
                new Object[]{"未分类", new BigDecimal("50.00")}));
    }

    @Test
    void dynamicOnlyFactoryRanksRegionsSummingToDynamicTotal() {
        when(legacy.findByFactoryIdAndOrderDateBetween(FACTORY, START, END)).thenReturn(List.of());

        List<RankingItem> ranking = service.getRegionRanking(FACTORY, START, END);

        assertThat(ranking).extracting(RankingItem::getName).containsExactly("北京", "上海", "未分类");
        assertThat(total(ranking)).isEqualByComparingTo("2050.50");
        verify(dynamic, never()).sumAmountByRegionInDateRange(
                anyString(), eq(WORKHOUR_UPLOAD), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void legacyAndDynamicMergeWithoutDoubleCounting() {
        // 旧表: 一个只在旧表的上传 (5304) + 一份 5351 的旧表副本; 5351 只能计一次 (以旧表为准)
        when(legacy.findByFactoryIdAndOrderDateBetween(FACTORY, START, END)).thenReturn(List.of(
                sale(LEGACY_ONLY_UPLOAD, "华东", "300.00"),
                sale(LEGACY_ONLY_UPLOAD, null, "20.00"),
                sale(SALES_UPLOAD, "北京", "1200.50"),
                sale(SALES_UPLOAD, "上海", "800.00"),
                sale(SALES_UPLOAD, "", "50.00")));

        List<RankingItem> ranking = service.getRegionRanking(FACTORY, START, END);

        assertThat(total(ranking)).isEqualByComparingTo("2370.50");
        assertThat(value(ranking, "北京")).isEqualByComparingTo("1200.50");
        assertThat(value(ranking, "未分类")).isEqualByComparingTo("70.00");
        verify(dynamic, never()).sumAmountByRegionInDateRange(
                anyString(), eq(SALES_UPLOAD), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void legacyRowsOfOtherUploadsAreAddedToDynamicRegions() {
        when(legacy.findByFactoryIdAndOrderDateBetween(FACTORY, START, END)).thenReturn(List.of(
                sale(LEGACY_ONLY_UPLOAD, "北京", "100.00"),
                sale(null, "华东", "300.00")));

        List<RankingItem> ranking = service.getRegionRanking(FACTORY, START, END);

        assertThat(value(ranking, "北京")).isEqualByComparingTo("1300.50");
        assertThat(value(ranking, "华东")).isEqualByComparingTo("300.00");
        assertThat(total(ranking)).isEqualByComparingTo("2450.50");
        assertThat(ranking).extracting(RankingItem::getRank).containsExactly(1, 2, 3, 4);
    }

    @Test
    void uploadsOfAnotherFactoryReturnedByLookupAreNotRead() {
        when(legacy.findByFactoryIdAndOrderDateBetween(FACTORY, START, END)).thenReturn(List.of());
        when(uploads.findByFactoryIdAndUploadStatus(FACTORY, UploadStatus.COMPLETED)).thenReturn(List.of(
                upload(SALES_UPLOAD, FACTORY), upload(9999L, "OTHER_FACTORY")));

        List<RankingItem> ranking = service.getRegionRanking(FACTORY, START, END);

        assertThat(total(ranking)).isEqualByComparingTo("2050.50");
        verify(fields, never()).findByUploadIdOrderByDisplayOrder(9999L);
        verify(dynamic, never()).sumAmountByRegionInDateRange(
                anyString(), eq(9999L), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void amountsHiddenStillEmptiesMergedRegionRanking() {
        when(legacy.findByFactoryIdAndOrderDateBetween(FACTORY, START, END)).thenReturn(List.of());
        List<RankingItem> ranking = service.getRegionRanking(FACTORY, START, END);
        assertThat(ranking).isNotEmpty();

        DashboardResponse executive = DashboardResponse.builder()
                .kpiCards(List.of()).rankings(Map.of("region", ranking)).build();
        assertThat(DashboardPriceProjection.restrict(executive).getRankings()).isEmpty();

        UnifiedDashboardResponse unified = UnifiedDashboardResponse.builder().regionRanking(ranking).build();
        assertThat(DashboardPriceProjection.restrict(unified).getRegionRanking()).isEmpty();
    }

    @Test
    void dynamicStoreDisabledKeepsLegacyRanking() {
        RegionAnalysisServiceImpl legacyOnly = new RegionAnalysisServiceImpl(legacy, mock(MetricCalculatorService.class),
                new DynamicUploadRegionSales(null, null, null));
        when(legacy.findByFactoryIdAndOrderDateBetween(FACTORY, START, END)).thenReturn(List.of(
                sale(LEGACY_ONLY_UPLOAD, "华东", "300.00")));

        assertThat(total(legacyOnly.getRegionRanking(FACTORY, START, END))).isEqualByComparingTo("300.00");
        verify(dynamic, never()).sumAmountByRegionInDateRange(
                anyString(), anyLong(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    private static BigDecimal total(List<RankingItem> ranking) {
        return ranking.stream().map(RankingItem::getValue).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal value(List<RankingItem> ranking, String name) {
        return ranking.stream().filter(r -> name.equals(r.getName())).findFirst()
                .map(RankingItem::getValue).orElseThrow(() -> new AssertionError("missing region " + name));
    }

    private static List<Object[]> rows(Object[]... rows) {
        return new ArrayList<>(List.of(rows));
    }

    private static SmartBiPgExcelUpload upload(long id, String factoryId) {
        SmartBiPgExcelUpload upload = new SmartBiPgExcelUpload();
        upload.setId(id);
        upload.setFactoryId(factoryId);
        upload.setUploadStatus(UploadStatus.COMPLETED);
        return upload;
    }

    private static SmartBiPgFieldDefinition field(String original, String standard, String semantic,
                                                  boolean measure, boolean time, int order) {
        return SmartBiPgFieldDefinition.builder().originalName(original).standardName(standard)
                .semanticType(semantic).isMeasure(measure).isTime(time).displayOrder(order).build();
    }

    private static SmartBiSalesData sale(Long uploadId, String region, String amount) {
        SmartBiSalesData sale = new SmartBiSalesData();
        sale.setFactoryId(FACTORY);
        sale.setUploadId(uploadId);
        sale.setOrderDate(LocalDate.of(2026, 8, 8));
        sale.setRegion(region);
        sale.setAmount(new BigDecimal(amount));
        return sale;
    }
}
