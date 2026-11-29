package com.cretas.aims.service.smartbi;

import com.cretas.aims.dto.smartbi.RankingItem;
import com.cretas.aims.entity.smartbi.SmartBiSalesData;
import com.cretas.aims.entity.smartbi.enums.UploadStatus;
import com.cretas.aims.entity.smartbi.postgres.AggStrategy;
import com.cretas.aims.entity.smartbi.postgres.SmartBiDynamicData;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgExcelUpload;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgFieldDefinition;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiDynamicDataRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgExcelUploadRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgFieldDefinitionRepository;
import com.cretas.aims.service.smartbi.impl.RegionAnalysisServiceImpl;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * LSM-REGION-DYN-1128: 真实 PostgreSQL + Hibernate 跑 SmartBiDynamicDataRepository.sumAmountByRegionInDateRange,
 * 再经 RegionAnalysisServiceImpl 合并旧表。守: 日期区间、金额口径、未分类、只读本厂 (跨厂阴性对照)、去重。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class DynamicUploadRegionSalesPostgresContractTest {

    private static final String FACTORY = "F_LSM_REGION";
    private static final String OTHER = "F_OTHER_REGION";
    private static final LocalDate START = LocalDate.of(2026, 6, 1);
    private static final LocalDate END = LocalDate.of(2026, 6, 30);

    private String baseUrl;
    private String schema;
    private EntityManagerFactory factory;
    private EntityManager em;
    private SmartBiDynamicDataRepository dynamic;
    private DynamicUploadRegionSales reader;
    private long salesUpload;
    private long workhourUpload;
    private long otherUpload;

    @BeforeAll
    void startRealJpa() throws Exception {
        baseUrl = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        schema = "lsm_region_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        try (var connection = DriverManager.getConnection(baseUrl, user(), password());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        var dataSource = new DriverManagerDataSource(baseUrl + "?currentSchema=" + schema, user(), password());
        dataSource.setDriverClassName("org.postgresql.Driver");
        var bean = new LocalContainerEntityManagerFactoryBean();
        bean.setDataSource(dataSource);
        bean.setManagedTypes(PersistenceManagedTypes.of(
                SmartBiDynamicData.class.getName(),
                SmartBiPgExcelUpload.class.getName(),
                SmartBiPgFieldDefinition.class.getName()));
        bean.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        Map<String, Object> properties = new HashMap<>();
        properties.put("hibernate.hbm2ddl.auto", "create-drop");
        properties.put("hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect");
        bean.setJpaPropertyMap(properties);
        bean.afterPropertiesSet();
        factory = bean.getObject();
        assertThat(factory).isNotNull();
    }

    @BeforeEach
    void seed() {
        em = factory.createEntityManager();
        var repositories = new JpaRepositoryFactory(em);
        dynamic = repositories.getRepository(SmartBiDynamicDataRepository.class);
        reader = new DynamicUploadRegionSales(
                repositories.getRepository(SmartBiPgExcelUploadRepository.class),
                repositories.getRepository(SmartBiPgFieldDefinitionRepository.class),
                dynamic);
        em.getTransaction().begin();

        salesUpload = upload(FACTORY, "销售明细", UploadStatus.COMPLETED);
        salesFields(salesUpload);
        row(FACTORY, salesUpload, "2026-06-01T00:00:00", "北京", "100.50");
        row(FACTORY, salesUpload, "2026/6/15", "上海", "200");
        row(FACTORY, salesUpload, "2026-06-20", "  ", "50");
        row(FACTORY, salesUpload, "2026-06-21", null, "25");
        row(FACTORY, salesUpload, "2026-06-22", "上海", "abc");          // 非数值金额不计
        row(FACTORY, salesUpload, "2026-07-05", "北京", "1000");         // 区间外
        row(FACTORY, salesUpload, "2026-05-31", "北京", "1000");         // 区间外
        row(FACTORY, salesUpload, "无日期", "北京", "999");              // 日期认不出不计
        // 跨厂毒数据: 别厂的行挂在本厂上传 id 下, 不能被计入
        row(OTHER, salesUpload, "2026-06-10", "北京", "5555");

        workhourUpload = upload(FACTORY, "工时汇总", UploadStatus.COMPLETED);
        persistField(workhourUpload, "日期", "日期", "time", false, true, 0);
        persistField(workhourUpload, "工时", "工时", null, true, false, 1);
        Map<String, Object> workhour = new LinkedHashMap<>();
        workhour.put("日期", "2026-06-05");
        workhour.put("工时", "8");
        persistRow(FACTORY, workhourUpload, workhour);

        long pending = upload(FACTORY, "未完成", UploadStatus.PROCESSING);
        salesFields(pending);
        row(FACTORY, pending, "2026-06-05", "北京", "4444");

        otherUpload = upload(OTHER, "销售明细", UploadStatus.COMPLETED);
        salesFields(otherUpload);
        row(OTHER, otherUpload, "2026-06-05", "北京", "7777");

        em.flush();
        em.clear();
    }

    @AfterEach
    void rollback() {
        if (em != null) {
            if (em.getTransaction().isActive()) em.getTransaction().rollback();
            em.close();
        }
    }

    @AfterAll
    void stop() throws Exception {
        if (factory != null) factory.close();
        if (baseUrl != null && schema != null) {
            try (var connection = DriverManager.getConnection(baseUrl, user(), password());
                 var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    @Test
    void repositoryQuerySumsOnlyThisFactoryRowsInRange() {
        Map<String, BigDecimal> byRegion = toMap(dynamic.sumAmountByRegionInDateRange(
                FACTORY, salesUpload, "区域", "销售额", "日期", "2026-06-01", "2026-06-30"));

        assertThat(byRegion).containsOnlyKeys("北京", "上海", "未分类");
        assertThat(byRegion.get("北京")).isEqualByComparingTo("100.50");
        assertThat(byRegion.get("上海")).isEqualByComparingTo("200");
        assertThat(byRegion.get("未分类")).isEqualByComparingTo("75");
    }

    @Test
    void repositoryQueryRefusesUploadOfAnotherFactory() {
        assertThat(dynamic.sumAmountByRegionInDateRange(
                OTHER, salesUpload, "区域", "销售额", "日期", "2026-06-01", "2026-06-30")).isEmpty();
        assertThat(dynamic.sumAmountByRegionInDateRange(
                FACTORY, otherUpload, "区域", "销售额", "日期", "2026-06-01", "2026-06-30")).isEmpty();
    }

    @Test
    void dynamicOnlyFactoryRankingSumsToDynamicTotalAndExcludesOtherFactory() {
        SmartBiSalesDataRepository legacy = mock(SmartBiSalesDataRepository.class);
        when(legacy.findByFactoryIdAndOrderDateBetween(FACTORY, START, END)).thenReturn(List.of());

        List<RankingItem> ranking = service(legacy).getRegionRanking(FACTORY, START, END);

        assertThat(ranking).extracting(RankingItem::getName).containsExactly("上海", "北京", "未分类");
        assertThat(total(ranking)).isEqualByComparingTo("375.50");
    }

    @Test
    void otherFactoryOnlySeesItsOwnUpload() {
        SmartBiSalesDataRepository legacy = mock(SmartBiSalesDataRepository.class);
        when(legacy.findByFactoryIdAndOrderDateBetween(OTHER, START, END)).thenReturn(List.of());

        List<RankingItem> ranking = service(legacy).getRegionRanking(OTHER, START, END);

        assertThat(ranking).extracting(RankingItem::getName).containsExactly("北京");
        assertThat(total(ranking)).isEqualByComparingTo("7777");
    }

    @Test
    void legacyCopyOfSameUploadIsCountedOnce() {
        SmartBiSalesDataRepository legacy = mock(SmartBiSalesDataRepository.class);
        when(legacy.findByFactoryIdAndOrderDateBetween(FACTORY, START, END)).thenReturn(List.of(
                sale(9_000_001L, "华东", "300"),
                sale(salesUpload, "北京", "100.50"),
                sale(salesUpload, "上海", "200"),
                sale(salesUpload, null, "75")));

        List<RankingItem> ranking = service(legacy).getRegionRanking(FACTORY, START, END);

        assertThat(total(ranking)).isEqualByComparingTo("675.50");
        assertThat(ranking.stream().collect(Collectors.toMap(RankingItem::getName, RankingItem::getValue)))
                .containsOnlyKeys("华东", "北京", "上海", "未分类");
        assertThat(reader.sumByRegion(FACTORY, START, END, Set.of(salesUpload))).isEmpty();
    }

    private RegionAnalysisServiceImpl service(SmartBiSalesDataRepository legacy) {
        return new RegionAnalysisServiceImpl(legacy, mock(MetricCalculatorService.class), reader);
    }

    private long upload(String factoryId, String sheet, UploadStatus status) {
        SmartBiPgExcelUpload upload = new SmartBiPgExcelUpload();
        upload.setFactoryId(factoryId);
        upload.setFileName(sheet + ".xlsx");
        upload.setSheetName(sheet);
        upload.setUploadStatus(status);
        em.persist(upload);
        em.flush();
        return upload.getId();
    }

    private void salesFields(long uploadId) {
        persistField(uploadId, "日期", "time_period", "time", false, true, 0);
        persistField(uploadId, "区域", "区域", "region", false, false, 1);
        persistField(uploadId, "数量", "数量", null, true, false, 2);
        persistField(uploadId, "销售额", "sales_amount", null, true, false, 3);
    }

    private void persistField(long uploadId, String original, String standard, String semantic,
                              boolean measure, boolean time, int order) {
        em.persist(SmartBiPgFieldDefinition.builder().uploadId(uploadId).originalName(original)
                .standardName(standard).semanticType(semantic).isMeasure(measure).isTime(time)
                .isDimension(!measure && !time).displayOrder(order).aggStrategy(AggStrategy.SUM).build());
    }

    private void row(String factoryId, long uploadId, String date, String region, String amount) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("日期", date);
        if (region != null) data.put("区域", region);
        data.put("数量", "1");
        data.put("销售额", amount);
        persistRow(factoryId, uploadId, data);
    }

    private void persistRow(String factoryId, long uploadId, Map<String, Object> data) {
        SmartBiDynamicData row = new SmartBiDynamicData();
        row.setFactoryId(factoryId);
        row.setUploadId(uploadId);
        row.setRowData(data);
        em.persist(row);
    }

    private static SmartBiSalesData sale(Long uploadId, String region, String amount) {
        SmartBiSalesData sale = new SmartBiSalesData();
        sale.setFactoryId(FACTORY);
        sale.setUploadId(uploadId);
        sale.setOrderDate(LocalDate.of(2026, 6, 8));
        sale.setRegion(region);
        sale.setAmount(new BigDecimal(amount));
        return sale;
    }

    private static Map<String, BigDecimal> toMap(List<Object[]> rows) {
        Map<String, BigDecimal> map = new LinkedHashMap<>();
        for (Object[] row : rows) map.put(String.valueOf(row[0]), new BigDecimal(String.valueOf(row[1])));
        return map;
    }

    private static BigDecimal total(List<RankingItem> ranking) {
        return ranking.stream().map(RankingItem::getValue).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static String user() {
        return System.getenv("CRETAS_WORKFLOW_PG_USER");
    }

    private static String password() {
        String value = System.getenv("CRETAS_WORKFLOW_PG_PASSWORD");
        return value == null ? "" : value;
    }
}
