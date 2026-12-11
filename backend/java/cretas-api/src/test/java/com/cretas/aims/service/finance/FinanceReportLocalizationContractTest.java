package com.cretas.aims.service.finance;

import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.dto.smartbi.MetricResult;
import com.cretas.aims.entity.smartbi.SmartBiFinanceData;
import com.cretas.aims.entity.smartbi.enums.RecordType;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryItemRepository;
import com.cretas.aims.repository.smartbi.SmartBiFinanceDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.service.smartbi.impl.FinanceAnalysisServiceImpl;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.when;

/**
 * The finance page's fixed backend wording (shipped gross-profit reasons / revenue and cost basis /
 * profit metric descriptions) follows the request language; zh stays the original text.
 * Real entry points: ShipmentSkuMarginService.summarize and FinanceAnalysisServiceImpl.getProfitMetrics,
 * real OutputMessages catalogs, language bound the way RequestLocaleInterceptor binds it.
 */
class FinanceReportLocalizationContractTest {
    static final String F = "TEST-FACTORY";
    static final LocalDate START = LocalDate.of(2026, 10, 1), END = LocalDate.of(2026, 10, 31);

    EmbeddedDatabase db;
    JdbcTemplate jdbc;
    FactorySettingsRepository factorySettings;
    ShipmentSkuMarginService service;

    @BeforeEach
    void setup() {
        db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(db);
        jdbc.execute("CREATE TABLE sales_delivery_records(id varchar PRIMARY KEY,factory_id varchar,delivery_date date,record_role varchar,status varchar,deleted_at timestamp)");
        jdbc.execute("CREATE TABLE sales_delivery_items(id bigint PRIMARY KEY,delivery_record_id varchar,product_type_id varchar,product_name varchar,unit varchar,delivered_quantity decimal(20,4),unit_price decimal(20,4),deleted_at timestamp)");
        jdbc.execute("CREATE TABLE product_types(id varchar,factory_id varchar,name varchar,deleted_at timestamp)");
        var repo = mock(SalesDeliveryItemRepository.class);
        EntityManager em = mock(EntityManager.class);
        Query lock = mock(Query.class, RETURNS_SELF);
        when(em.createNativeQuery(anyString())).thenReturn(lock);
        factorySettings = mock(FactorySettingsRepository.class);
        service = new ShipmentSkuMarginService(repo, jdbc, mock(IncomeStatementService.class), em,
                mock(SalesReturnCostService.class), factorySettings, mock(ShipmentNetRevenueService.class),
                mock(com.cretas.aims.service.production.PendingProductionCost.class));
    }

    @AfterEach
    void close() {
        db.shutdown();
    }

    private ShippedGrossProfitDTO summarizeIn(String acceptLanguage) {
        try (var ignored = RequestLocaleContext.bind(acceptLanguage)) {
            return service.summarize(F, START, END);
        }
    }

    @Test
    void noShipmentReasonAndBasesFollowTheRequestLanguage() {
        var zh = summarizeIn("zh-CN");
        var it = summarizeIn("it-IT");
        var en = summarizeIn("en-US");

        assertThat(zh.getStatus()).isEqualTo("NO_SHIPMENT");
        // zh is byte-identical to the previous hard-coded strings
        assertThat(zh.getUnavailableReason()).isEqualTo(
                "缺少发货确认数据：所选期间没有已确认发货（已发货 / 已签收）的发运单，毛利无法计算；未发货的订单金额不计入收入");
        assertThat(zh.getRevenueBasis()).isEqualTo(
                "发货收入（折扣前，未扣退货）：期间内已确认发货的实发数量 × 发货不含税单价，不含未发货的订单金额。");
        assertThat(zh.getCostBasis()).isEqualTo(ShippedGrossProfitDTO.COST_BASIS);

        assertThat(it.getUnavailableReason()).startsWith("Mancano i dati di conferma della spedizione");
        assertThat(it.getRevenueBasis()).startsWith("Ricavi spediti (prima degli sconti");
        assertThat(it.getCostBasis()).startsWith("Costo del venduto:");
        assertThat(en.getUnavailableReason()).startsWith("Shipment confirmation data is missing");
        assertThat(en.getRevenueBasis()).startsWith("Shipped revenue (before discounts");
        assertThat(en.getCostBasis()).startsWith("Cost of sales:");
        for (var dto : List.of(it, en)) {
            assertThat(dto.getUnavailableReason() + dto.getRevenueBasis() + dto.getCostBasis()).doesNotContainPattern("[\\u3400-\\u9fff]");
        }
    }

    @Test
    void netBasisUsesTheNetWordingInEveryLanguage() {
        when(factorySettings.findProductionSettingsByFactoryId(F)).thenReturn("{\"shippedRevenueBasis\":\"NET\"}");

        assertThat(summarizeIn("zh-CN").getCostBasis()).isEqualTo(ShippedGrossProfitDTO.NET_COST_BASIS);
        assertThat(summarizeIn("zh-CN").getRevenueBasis()).startsWith("发货收入（扣折扣与退货后净额）");
        var it = summarizeIn("it-IT");
        assertThat(it.getRevenueBasis()).startsWith("Ricavi spediti (netti di sconti e resi)");
        assertThat(it.getCostBasis()).contains("meno il costo dei lotti rientrati");
        var en = summarizeIn("en-US");
        assertThat(en.getRevenueBasis()).startsWith("Shipped revenue (net of discounts and returns)");
        assertThat(en.getCostBasis()).contains("less the cost of batches returned");
    }

    @Test
    void missingPriceReasonKeepsTheLineCountInEveryLanguage() {
        jdbc.update("INSERT INTO sales_delivery_records VALUES('s',?,?,'SHIPMENT','SHIPPED',NULL)", F, java.sql.Date.valueOf(START));
        jdbc.update("INSERT INTO sales_delivery_items VALUES(1,'s','A','A','盒',1,NULL,NULL)");
        jdbc.update("INSERT INTO sales_delivery_items VALUES(2,'s','B','B','盒',1,NULL,NULL)");

        assertThat(summarizeIn("zh-CN").getUnavailableReason()).isEqualTo("有 2 行已发货明细缺少售价，发货收入无法计算；请在发运单补齐售价");
        assertThat(summarizeIn("it-IT").getUnavailableReason()).startsWith("2 righe spedite non hanno il prezzo di vendita");
        assertThat(summarizeIn("en-US").getUnavailableReason()).startsWith("2 shipped line(s) have no selling price");
    }

    @Test
    void profitMetricDescriptionsFollowTheRequestLanguage() {
        var finance = mock(SmartBiFinanceDataRepository.class);
        var sales = mock(SmartBiSalesDataRepository.class);
        var revenue = SmartBiFinanceData.builder().recordType(RecordType.REVENUE).recordDate(START)
                .category("营业收入").actualAmount(new BigDecimal("200")).uploadId(1L).build();
        var cost = SmartBiFinanceData.builder().recordType(RecordType.COST).recordDate(START)
                .totalCost(new BigDecimal("120")).uploadId(2L).build();
        when(finance.findByFactoryIdAndRecordTypeAndRecordDateBetween(F, RecordType.REVENUE, START, END)).thenReturn(List.of(revenue));
        when(finance.findByFactoryIdAndRecordTypeAndRecordDateBetween(F, RecordType.COST, START, END)).thenReturn(List.of(cost));
        var analysis = new FinanceAnalysisServiceImpl(finance, sales, null, null, null);

        assertThat(describe(analysis, "zh-CN", "NET_PROFIT")).isEqualTo("毛利减去各项费用后的利润");
        assertThat(describe(analysis, "zh-CN", "GROSS_PROFIT")).isEqualTo("销售收入减去销售成本");
        assertThat(describe(analysis, "zh-CN", "GROSS_MARGIN")).isEqualTo("毛利额占销售收入的比例");
        assertThat(describe(analysis, "zh-CN", "NET_MARGIN")).isEqualTo("净利润占销售收入的比例");
        assertThat(describe(analysis, "zh-CN", "ROI")).isEqualTo("毛利额与成本的比率");
        assertThat(describe(analysis, "it-IT", "NET_PROFIT")).isEqualTo("Utile dopo la detrazione delle spese dal margine lordo");
        assertThat(describe(analysis, "en-US", "NET_PROFIT")).isEqualTo("Profit after expenses are deducted from gross profit");
        for (String code : List.of("GROSS_PROFIT", "GROSS_MARGIN", "NET_PROFIT", "NET_MARGIN", "ROI")) {
            assertThat(describe(analysis, "it-IT", code)).doesNotContainPattern("[\\u3400-\\u9fff]");
            assertThat(describe(analysis, "en-US", code)).doesNotContainPattern("[\\u3400-\\u9fff]");
        }
    }

    private static String describe(FinanceAnalysisServiceImpl analysis, String language, String code) {
        try (var ignored = RequestLocaleContext.bind(language)) {
            List<MetricResult> metrics = analysis.getProfitMetrics(F, START, END);
            return metrics.stream().filter(m -> code.equals(m.getMetricCode())).findFirst().orElseThrow().getDescription();
        }
    }

    @Test
    void everyLanguageCatalogHasTheSameKeys() {
        var zh = OutputMessages.keys(FinanceReportText.BUNDLE, "zh-CN");
        assertThat(zh).isNotEmpty();
        assertThat(OutputMessages.keys(FinanceReportText.BUNDLE, "it-IT")).containsExactlyInAnyOrderElementsOf(zh);
        assertThat(OutputMessages.keys(FinanceReportText.BUNDLE, "en-US")).containsExactlyInAnyOrderElementsOf(zh);
    }
}
