package com.cretas.aims.security;

import com.cretas.aims.ai.synthetic.SyntheticDataService;
import com.cretas.aims.audit.PlatformDataAccessLogInterceptor;
import com.cretas.aims.audit.PlatformDataAccessLogWriter;
import com.cretas.aims.config.DemoReadOnlyInterceptor;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.ModuleEnabledInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.RequireRoleInterceptor;
import com.cretas.aims.config.WebMvcConfig;
import com.cretas.aims.controller.BatchRelationController;
import com.cretas.aims.controller.ConversionController;
import com.cretas.aims.controller.ScaleProtocolController;
import com.cretas.aims.controller.ShipmentController;
import com.cretas.aims.controller.SmartBIConfigController;
import com.cretas.aims.controller.SyntheticDataController;
import com.cretas.aims.controller.WorkSessionController;
import com.cretas.aims.controller.inventory.ReturnOrderController;
import com.cretas.aims.controller.sales.SalesDeliveryBatchAllocationController;
import com.cretas.aims.entity.BatchRelation;
import com.cretas.aims.entity.ConversionChangeHistory;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.EmployeeWorkSession;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.MaterialProductConversion;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.ChangeType;
import com.cretas.aims.entity.enums.CustomerStockFulfillmentMode;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.ReturnOrderStatus;
import com.cretas.aims.entity.enums.ReturnType;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.enums.SalesProcessingMode;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.ReturnOrder;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.scale.ScaleProtocolConfig;
import com.cretas.aims.entity.smartbi.SmartBiChartTemplate;
import com.cretas.aims.entity.smartbi.SmartBiDatasource;
import com.cretas.aims.entity.smartbi.enums.DatasourceType;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.LocaleMvcTestConfiguration;
import com.cretas.aims.repository.BatchRelationRepository;
import com.cretas.aims.repository.EmployeeWorkSessionRepository;
import com.cretas.aims.service.MixedTrainingDataService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ShipmentRecordService;
import com.cretas.aims.service.EmployeeWorkSessionService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.UserModuleAccessService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.impl.BatchRelationServiceImpl;
import com.cretas.aims.service.impl.ConversionServiceImpl;
import com.cretas.aims.service.inventory.FgReservationLedgerService;
import com.cretas.aims.service.inventory.impl.ReturnOrderServiceImpl;
import com.cretas.aims.service.mobile.WebLoginSessionService;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.service.processsecret.ProcessSecretRecipeGuard;
import com.cretas.aims.service.sales.impl.SalesDeliveryBatchAllocationServiceImpl;
import com.cretas.aims.service.smartbi.ChartTemplateService;
import com.cretas.aims.service.smartbi.DataSourceRegistryService;
import com.cretas.aims.service.smartbi.impl.SmartBIConfigServiceImpl;
import com.cretas.aims.utils.CookieAuthHelper;
import com.cretas.aims.utils.JwtUtil;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * 两个工厂的真实请求: 甲厂的令牌带着乙厂的编号, 走真的 {@link WebMvcConfig} 拦截链、真 Controller、真 Service、
 * 真 JPA (H2)。权限一律放行 —— 量的是「有权限的人能不能碰到别的厂」, 不是权限本身。
 *
 * <p>每条都带本厂阳性对照, 所以「404」不会是路由没接上。别厂的行按库里的值读回, 证明没被改。
 */
@SpringBootTest(classes = TwoFactoryResourceIsolationTest.Runtime.class, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.url=jdbc:h2:mem:twofactory;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;"
                + "DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=MONTH,YEAR,VALUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "cretas.jwt.secret=two-factory-test-secret-0123456789-0123456789-0123456789"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("甲厂的令牌碰不到乙厂的数据 (真实请求)")
class TwoFactoryResourceIsolationTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class,
            ManagementWebSecurityAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({WebMvcConfig.class, LocaleMvcTestConfiguration.class, JwtAuthInterceptor.class,
            DemoReadOnlyInterceptor.class, PermissionInterceptor.class, RequireRoleInterceptor.class,
            ModuleEnabledInterceptor.class, DataScopeRouteInterceptor.class, ProcessSecretGuardInterceptor.class,
            PlatformDataAccessLogInterceptor.class, GlobalExceptionHandler.class, JwtUtil.class,
            CookieAuthHelper.class,
            ShipmentController.class, ShipmentRecordService.class,
            BatchRelationController.class, BatchRelationServiceImpl.class,
            ConversionController.class, ConversionServiceImpl.class, ProcessSecretRecipeGuard.class,
            WorkSessionController.class, EmployeeWorkSessionService.class,
            SalesDeliveryBatchAllocationController.class, SalesDeliveryBatchAllocationServiceImpl.class,
            WarehouseResolver.class,
            ReturnOrderController.class, ReturnOrderServiceImpl.class,
            ScaleProtocolController.class, SyntheticDataController.class,
            SmartBIConfigController.class, SmartBIConfigServiceImpl.class, DataSourceRegistryService.class})
    static class Runtime {
    }

    @MockBean TokenBlacklistService tokenBlacklistService;
    @MockBean WebLoginSessionService webLoginSessionService;
    @MockBean PermissionService permissionService;
    @MockBean FactoryConfigService factoryConfigService;
    @MockBean UserModuleAccessService userModuleAccessService;
    @MockBean DataScopeResolver dataScopeResolver;
    @MockBean ProcessSecretAccessService processSecretAccessService;
    @MockBean PlatformDataAccessLogWriter platformDataAccessLogWriter;
    @MockBean FgReservationLedgerService reservationLedgerService;
    @MockBean ArApService arApService;
    @MockBean AccountingPeriodService accountingPeriodService;
    @MockBean MobileService mobileService;
    @MockBean SyntheticDataService syntheticDataService;
    @MockBean MixedTrainingDataService mixedTrainingDataService;
    @MockBean ChartTemplateService chartTemplateService;
    @MockBean CacheManager cacheManager;

    @Autowired MockMvc mvc;
    @Autowired JwtUtil jwtUtil;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager txManager;
    @Autowired BatchRelationRepository batchRelations;
    @Autowired EmployeeWorkSessionRepository workSessions;

    private TransactionTemplate tx;
    private Side a;
    private Side b;
    private String platformToken;

    private record Reply(int status, String body) {
    }

    /** 一个工厂的人和数据。 */
    private static final class Side {
        final String factory;
        final String tag;
        Long user;
        String token;
        String customer;
        String product;
        String material;
        String shipment;
        String tracking;
        String relation;
        String materialBatch;
        long productionBatch;
        String conversion;
        Long session;
        Long deliveryItem;
        String finishedGoods;
        String salesOrder;
        String returnOrder;
        String protocol;
        Long template;
        Long dataSource;

        Side(String tag) {
            this.tag = tag;
            this.factory = "TF" + tag + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        }

        String path(String rest) {
            return "/api/mobile/" + factory + rest;
        }
    }

    @BeforeEach
    void seed() {
        tx = new TransactionTemplate(txManager);
        // 夹具只建被测实体, 不把每条外键的上游都建出来
        jdbc.execute("SET REFERENTIAL_INTEGRITY FALSE");
        a = new Side("A");
        b = new Side("B");
        b.productionBatch = 900_002L;
        a.productionBatch = 900_001L;
        when(permissionService.hasAnyPermission(any(), any(String[].class))).thenReturn(true);
        when(permissionService.hasAllPermissions(any(), any(String[].class))).thenReturn(true);
        when(factoryConfigService.isModuleEnabled(anyString(), anyString())).thenReturn(true);
        when(userModuleAccessService.canAccessModule(any(), anyString())).thenReturn(true);
        when(mobileService.getUserFromToken(anyString())).thenAnswer(call -> {
            com.cretas.aims.dto.user.UserDTO dto = new com.cretas.aims.dto.user.UserDTO();
            dto.setId(a.user);
            return dto;
        });
        seed(a);
        seed(b);
        platformToken = jwtUtil.generatePlatformToken(1L, "platform_probe", "super_admin");
    }

    private void seed(Side s) {
        Factory factory = new Factory();
        factory.setId(s.factory);
        factory.setName(s.factory);
        factory.setIsActive(true);
        save(factory);
        User user = new User();
        user.setFactoryId(s.factory);
        user.setUsername("u-" + s.factory);
        user.setPasswordHash("$2a$10$dummyHashForTesting");
        user.setFullName("甲乙厂用户");
        user.setIsActive(true);
        s.user = save(user).getId();
        s.token = jwtUtil.generateToken(s.user, s.factory, user.getUsername(), "factory_super_admin");
        lenient().when(dataScopeResolver.resolve(s.user)).thenReturn(
                DataScopeContext.builder().factoryId(s.factory).scope(DataScope.ALL).build());

        Customer customer = new Customer();
        customer.setFactoryId(s.factory);
        customer.setCode("C-" + s.factory);
        customer.setCustomerCode("C-" + s.factory);
        customer.setName("客户-" + s.factory);
        customer.setIsActive(true);
        customer.setCreatedBy(s.user);
        s.customer = save(customer).getId();

        ProductType product = new ProductType();
        product.setFactoryId(s.factory);
        product.setCode("P-" + s.factory);
        product.setName("产品-" + s.factory);
        product.setUnit("box");
        product.setIsActive(true);
        product.setCreatedBy(s.user);
        s.product = save(product).getId();

        RawMaterialType material = new RawMaterialType();
        material.setId("RM-" + s.factory);
        material.setFactoryId(s.factory);
        material.setCode("RM-" + s.factory);
        material.setName("原料-" + s.factory);
        material.setUnit("kg");
        material.setIsActive(true);
        material.setCreatedBy(s.user);
        s.material = save(material).getId();

        ShipmentRecord shipment = new ShipmentRecord();
        shipment.setId("SH-" + s.factory);
        shipment.setFactoryId(s.factory);
        shipment.setShipmentNumber("SHN-" + s.factory);
        shipment.setCustomerId(s.customer);
        shipment.setProductName("产品-" + s.factory);
        shipment.setQuantity(BigDecimal.TEN);
        shipment.setUnit("kg");
        shipment.setShipmentDate(LocalDate.now());
        s.tracking = "TRK-" + s.factory;
        shipment.setTrackingNumber(s.tracking);
        shipment.setStatus("pending");
        shipment.setRecordedBy(s.user);
        s.shipment = save(shipment).getId();

        BatchRelation relation = new BatchRelation();
        relation.setId("BR-" + s.factory);
        relation.setFactoryId(s.factory);
        relation.setProductionBatchId(s.productionBatch);
        s.materialBatch = "MB-" + s.factory;
        relation.setMaterialBatchId(s.materialBatch);
        relation.setRelationType("INPUT");
        relation.setUnit("kg");
        relation.setRemarks("原备注");
        relation.setVerified(false);
        relation.setUsedAt(LocalDateTime.now());
        s.relation = save(relation).getId();

        MaterialProductConversion conversion = new MaterialProductConversion();
        conversion.setId("CV-" + s.factory);
        conversion.setFactoryId(s.factory);
        conversion.setMaterialTypeId(s.material);
        conversion.setProductTypeId(s.product);
        conversion.setConversionRate(new BigDecimal("0.8"));
        conversion.setIsActive(true);
        s.conversion = save(conversion).getId();
        ConversionChangeHistory history = new ConversionChangeHistory();
        history.setId("CH-" + s.factory);
        history.setConversionId(s.conversion);
        history.setFactoryId(s.factory);
        history.setMaterialTypeId(s.material);
        history.setProductTypeId(s.product);
        history.setChangeType(ChangeType.CREATE);
        history.setChangedAt(LocalDateTime.now());
        save(history);

        EmployeeWorkSession session = new EmployeeWorkSession();
        session.setFactoryId(s.factory);
        session.setUserId(s.user);
        session.setWorkTypeId(1);
        session.setStartTime(LocalDateTime.now().minusHours(1));
        session.setBreakMinutes(0);
        session.setStatus("active");
        session.setNotes("原备注");
        s.session = save(session).getId();

        FactoryWarehouse warehouse = new FactoryWarehouse();
        warehouse.setFactoryId(s.factory);
        warehouse.setCode("WH-FG");
        warehouse.setName("成品仓");
        warehouse.setType(FactoryWarehouse.WarehouseType.FINISHED);
        warehouse.setIsActive(true);
        String warehouseId = save(warehouse).getId();

        FinishedGoodsBatch goods = new FinishedGoodsBatch();
        goods.setFactoryId(s.factory);
        goods.setBatchNumber("FG-" + s.factory);
        goods.setProductTypeId(s.product);
        goods.setProducedQuantity(new BigDecimal("50"));
        goods.setShippedQuantity(BigDecimal.ZERO);
        goods.setReservedQuantity(BigDecimal.ZERO);
        goods.setUnit("box");
        goods.setWarehouseId(warehouseId);
        goods.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        goods.setProductionDate(LocalDate.now().minusDays(1));
        goods.setExpireDate(LocalDate.now().plusDays(90));
        goods.setOwnership(InventoryOwnership.COMPANY_OWNED);
        s.finishedGoods = save(goods).getId();

        // 没有 salesOrderId 的旧发货单
        SalesDeliveryRecord delivery = new SalesDeliveryRecord();
        delivery.setFactoryId(s.factory);
        delivery.setDeliveryNumber("D-" + s.factory);
        delivery.setRecordRole("LEGACY");
        delivery.setCustomerId(s.customer);
        delivery.setDeliveryDate(LocalDate.now());
        delivery.setDeliveryAddress("地址");
        delivery.setStatus(SalesDeliveryStatus.DRAFT);
        delivery.setShippedBy(s.user);
        delivery.setTotalAmount(BigDecimal.ZERO);
        SalesDeliveryItem item = new SalesDeliveryItem();
        item.setDeliveryRecordId(save(delivery).getId());
        item.setProductTypeId(s.product);
        item.setProductName("产品");
        item.setDeliveredQuantity(new BigDecimal("5"));
        item.setUnit("box");
        s.deliveryItem = save(item).getId();

        SalesOrder order = new SalesOrder();
        order.setFactoryId(s.factory);
        order.setOrderNumber("SO-" + s.factory);
        order.setCustomerId(s.customer);
        order.setOrderDate(LocalDate.now());
        order.setStatus(SalesOrderStatus.FINANCE_APPROVED);
        order.setProcessingMode(SalesProcessingMode.STANDARD_SALE);
        order.setMaterialSupplyMode(MaterialSupplyMode.FACTORY_SUPPLIED);
        order.setCustomerStockFulfillmentMode(CustomerStockFulfillmentMode.ORDER_DRIVEN);
        order.setDefaultTaxRate(new BigDecimal("13"));
        order.setCreatedBy(s.user);
        s.salesOrder = save(order).getId();

        ScaleProtocolConfig protocol = new ScaleProtocolConfig();
        protocol.setId("SP-" + s.factory);
        protocol.setProtocolCode("SPC-" + s.factory);
        protocol.setProtocolName("协议-" + s.factory);
        protocol.setFrameFormat("{}");
        protocol.setConnectionType(ScaleProtocolConfig.ConnectionType.values()[0]);
        protocol.setFactoryId(s.factory);
        protocol.setIsActive(true);
        protocol.setIsVerified(true);
        protocol.setIsBuiltin(false);
        s.protocol = save(protocol).getId();

        SmartBiChartTemplate template = new SmartBiChartTemplate();
        template.setTemplateCode("TPL");
        template.setTemplateName("模板-" + s.factory);
        template.setChartType("LINE");
        template.setFactoryId(s.factory);
        template.setIsActive(true);
        s.template = save(template).getId();

        SmartBiDatasource source = SmartBiDatasource.builder().factoryId(s.factory).name("数据源-" + s.factory)
                .sourceType(DatasourceType.values()[0])
                .schemaVersion(1).isActive(true).build();
        s.dataSource = save(source).getId();

        s.returnOrder = returnOrder(s, s.salesOrder, s.customer);
    }

    private String returnOrder(Side s, String sourceOrderId, String counterpartyId) {
        ReturnOrder order = new ReturnOrder();
        order.setFactoryId(s.factory);
        order.setReturnNumber("R-" + UUID.randomUUID().toString().substring(0, 12));
        order.setReturnType(ReturnType.SALES_RETURN);
        order.setStatus(ReturnOrderStatus.DRAFT);
        order.setCounterpartyId(counterpartyId);
        order.setSourceOrderId(sourceOrderId);
        order.setReturnDate(LocalDate.now());
        order.setTotalAmount(BigDecimal.ZERO);
        order.setCreatedBy(s.user);
        return save(order).getId();
    }

    private <T> T save(T entity) {
        return tx.execute(status -> {
            em.persist(entity);
            em.flush();
            return entity;
        });
    }

    private Reply send(HttpMethod method, String path, String token, String json) throws Exception {
        MockHttpServletRequestBuilder builder = request(method, path);
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (json != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(json);
        }
        MockHttpServletResponse response = mvc.perform(builder).andReturn().getResponse();
        return new Reply(response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8));
    }

    /**
     * A 403 plus text only the guarding controller check writes. A bare status would also accept a framework refusal
     * with an empty body (Boot's default CSRF chain, SEC-TEST-CSRF403-1202) and would not show who refused.
     */
    private static void refused(Reply reply, String marker) {
        assertThat(reply.status()).as(reply.body()).isEqualTo(403);
        assertThat(reply.body()).as("the guarding application check must be the one that refused").contains(marker);
    }

    private Reply get(String path, String token) throws Exception {
        return send(HttpMethod.GET, path, token, null);
    }

    private String column(String table, String column, Object id) {
        return jdbc.queryForObject("select " + column + " from " + table + " where id = ?", String.class, id);
    }

    /** 本厂编号读得到; 换成别厂编号 404, 响应里没有别厂的任何标识; 不存在的编号和别厂编号同一个答复。 */
    private void readIsolated(String prefix, String own, String foreign, String suffix) throws Exception {
        assertThat(get(a.path(prefix + own + suffix), a.token).status()).as("本厂 %s", prefix).isEqualTo(200);
        assertThat(get(b.path(prefix + foreign + suffix), b.token).status()).as("乙厂自己 %s", prefix).isEqualTo(200);
        Reply cross = get(a.path(prefix + foreign + suffix), a.token);
        assertThat(cross.status()).as("甲厂带乙厂编号 %s", prefix).isEqualTo(404);
        assertThat(cross.body().replace(foreign, "")).doesNotContain(b.factory);
        // 平台账号按工厂看, 行为不变
        assertThat(get(b.path(prefix + foreign + suffix), platformToken).status()).as("平台 %s", prefix).isEqualTo(200);
    }

    @Test
    @DisplayName("货运单: 按编号、按物流号")
    void shipments() throws Exception {
        readIsolated("/shipments/", a.shipment, b.shipment, "");
        readIsolated("/shipments/tracking/", a.tracking, b.tracking, "");
    }

    @Test
    @DisplayName("批次关联: 读详情 / 按批次 / 正反追溯")
    void batchRelationReads() throws Exception {
        readIsolated("/batch-relations/", a.relation, b.relation, "");
        for (String kind : new String[]{"/batch-relations/production/", "/batch-relations/trace/backward/"}) {
            assertThat(get(a.path(kind + a.productionBatch), a.token).body()).contains(a.relation);
            assertThat(get(a.path(kind + b.productionBatch), a.token).body()).as(kind).doesNotContain(b.relation);
        }
        for (String kind : new String[]{"/batch-relations/material/", "/batch-relations/trace/forward/"}) {
            assertThat(get(a.path(kind + a.materialBatch), a.token).body()).contains(a.relation);
            assertThat(get(a.path(kind + b.materialBatch), a.token).body()).as(kind).doesNotContain(b.relation);
        }
    }

    @Test
    @DisplayName("批次关联: 改 / 验证 / 删别厂的 404 且行没变; 新建不能借编号改写别厂的行")
    void batchRelationWrites() throws Exception {
        String edit = "{\"remarks\":\"改过\"}";
        assertThat(send(HttpMethod.PUT, a.path("/batch-relations/" + b.relation), a.token, edit).status()).isEqualTo(404);
        assertThat(send(HttpMethod.POST, a.path("/batch-relations/" + b.relation + "/verify"), a.token, null).status())
                .isEqualTo(404);
        assertThat(send(HttpMethod.DELETE, a.path("/batch-relations/" + b.relation), a.token, null).status())
                .isEqualTo(404);
        // B262 N4: 请求体 id 一律忽略 —— 别厂已有编号与不存在编号同一个响应, 都落新编号
        Reply hijack = send(HttpMethod.POST, a.path("/batch-relations"), a.token, "{\"id\":\"" + b.relation
                + "\",\"productionBatchId\":77,\"materialBatchId\":\"MB-HIJACK\",\"quantityUsed\":1,\"unit\":\"kg\"}");
        Reply unknownId = send(HttpMethod.POST, a.path("/batch-relations"), a.token, "{\"id\":\"NO-SUCH-ID-" + a.factory
                + "\",\"productionBatchId\":77,\"materialBatchId\":\"MB-UNKNOWN\",\"quantityUsed\":1,\"unit\":\"kg\"}");
        assertThat(hijack.status()).as(hijack.body()).isEqualTo(200);
        assertThat(unknownId.status()).as(unknownId.body()).isEqualTo(hijack.status());
        assertThat(jdbc.queryForList("select id from batch_relations where factory_id = ? and material_batch_id in (?, ?)",
                String.class, a.factory, "MB-HIJACK", "MB-UNKNOWN"))
                .hasSize(2).doesNotContain(b.relation, "NO-SUCH-ID-" + a.factory);

        BatchRelation untouched = batchRelations.findById(b.relation).orElseThrow();
        assertThat(untouched.getFactoryId()).isEqualTo(b.factory);
        assertThat(untouched.getRemarks()).isEqualTo("原备注");
        assertThat(untouched.getVerified()).isFalse();
        assertThat(untouched.getDeletedAt()).isNull();

        assertThat(send(HttpMethod.POST, a.path("/batch-relations/" + a.relation + "/verify"), a.token, null).status())
                .isEqualTo(200);
        assertThat(send(HttpMethod.PUT, a.path("/batch-relations/" + a.relation), a.token, edit).status()).isEqualTo(200);
        assertThat(batchRelations.findById(a.relation).orElseThrow().getRemarks()).isEqualTo("改过");
        assertThat(send(HttpMethod.POST, a.path("/batch-relations"), a.token,
                "{\"productionBatchId\":77,\"materialBatchId\":\"MB-NEW\",\"quantityUsed\":1,\"unit\":\"kg\"}").status())
                .isEqualTo(200);
        assertThat(send(HttpMethod.DELETE, a.path("/batch-relations/" + a.relation), a.token, null).status())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("转换率: 读 / 变更历史 / 次数; 改删别厂 404; 不能引用别厂的原料和产品")
    void conversions() throws Exception {
        readIsolated("/conversions/", a.conversion, b.conversion, "");
        readIsolated("/conversions/", a.conversion, b.conversion, "/history");
        readIsolated("/conversions/", a.conversion, b.conversion, "/history/count");

        String dto = "{\"materialTypeId\":\"%s\",\"productTypeId\":\"%s\",\"conversionRate\":0.5}";
        assertThat(send(HttpMethod.PUT, a.path("/conversions/" + b.conversion), a.token,
                String.format(dto, b.material, b.product)).status()).isEqualTo(404);
        assertThat(send(HttpMethod.DELETE, a.path("/conversions/" + b.conversion), a.token, null).status()).isEqualTo(404);
        assertThat(send(HttpMethod.PUT, a.path("/conversions/batch/activate?isActive=false"), a.token,
                "[\"" + b.conversion + "\",\"" + a.conversion + "\"]").status()).isEqualTo(200);
        assertThat(new BigDecimal(column("material_product_conversions", "conversion_rate", b.conversion)))
                .isEqualByComparingTo("0.8");
        assertThat(column("material_product_conversions", "is_active", b.conversion)).isEqualToIgnoringCase("true");
        assertThat(column("material_product_conversions", "is_active", a.conversion))
                .as("批量停用对本厂那条生效").isEqualToIgnoringCase("false");

        Reply borrowed = send(HttpMethod.POST, a.path("/conversions"), a.token, String.format(dto, b.material, a.product));
        assertThat(borrowed.status()).isEqualTo(404);
        assertThat(borrowed.body()).doesNotContain("原料-" + b.factory);
        assertThat(send(HttpMethod.PUT, a.path("/conversions/" + a.conversion), a.token,
                String.format(dto, a.material, b.product)).status()).isEqualTo(404);
        Reply own = send(HttpMethod.PUT, a.path("/conversions/" + a.conversion), a.token,
                String.format(dto, a.material, a.product));
        assertThat(own.status()).as(own.body()).isEqualTo(200);
        assertThat(own.body()).contains("原料-" + a.factory);

        // B262 N5: 历史上引用了别厂原料 / 产品编号的本厂脏行, 详情和列表都不显示别厂名字
        MaterialProductConversion dirty = new MaterialProductConversion();
        dirty.setId("CV-DIRTY-" + a.factory);
        dirty.setFactoryId(a.factory);
        dirty.setMaterialTypeId(b.material);
        dirty.setProductTypeId(b.product);
        dirty.setConversionRate(new BigDecimal("0.3"));
        dirty.setIsActive(true);
        save(dirty);
        Reply dirtyDetail = get(a.path("/conversions/" + dirty.getId()), a.token);
        assertThat(dirtyDetail.status()).as(dirtyDetail.body()).isEqualTo(200);
        assertThat(dirtyDetail.body()).doesNotContain("原料-" + b.factory).doesNotContain("产品-" + b.factory);
        Reply dirtyList = get(a.path("/conversions?page=1&size=50"), a.token);
        assertThat(dirtyList.status()).as(dirtyList.body()).isEqualTo(200);
        assertThat(dirtyList.body()).contains(dirty.getId())
                .doesNotContain("原料-" + b.factory).doesNotContain("产品-" + b.factory)
                .contains("原料-" + a.factory);
    }

    @Test
    @DisplayName("工作会话: 读 / 按人 / 统计 / 结束取消修改; 开始会话不能借编号改写别厂的行")
    void workSessionsIsolated() throws Exception {
        readIsolated("/work-sessions/", a.session.toString(), b.session.toString(), "");
        assertThat(get(a.path("/work-sessions/user/" + a.user), a.token).body()).contains(a.factory);
        assertThat(get(a.path("/work-sessions/user/" + b.user), a.token).body()).doesNotContain(b.factory);
        String range = "/stats?startTime=2020-01-01T00:00:00&endTime=2099-01-01T00:00:00";
        assertThat(get(a.path("/work-sessions/user/" + a.user + range), a.token).body()).contains("\"sessionCount\":1");
        assertThat(get(a.path("/work-sessions/user/" + b.user + range), a.token).body()).contains("\"sessionCount\":0");

        assertThat(send(HttpMethod.PUT, a.path("/work-sessions/" + b.session), a.token, "{\"notes\":\"改过\"}").status())
                .isEqualTo(404);
        assertThat(send(HttpMethod.PUT, a.path("/work-sessions/" + b.session + "/end"), a.token, "{}").status())
                .isEqualTo(404);
        assertThat(send(HttpMethod.PUT, a.path("/work-sessions/" + b.session + "/cancel"), a.token, null).status())
                .isEqualTo(404);
        Reply started = send(HttpMethod.POST, a.path("/work-sessions/start"), a.token,
                "{\"id\":" + b.session + ",\"userId\":424242,\"workTypeId\":1,\"notes\":\"改过\"}");
        assertThat(started.status()).as(started.body()).isEqualTo(200);

        EmployeeWorkSession untouched = workSessions.findById(b.session).orElseThrow();
        assertThat(untouched.getFactoryId()).isEqualTo(b.factory);
        assertThat(untouched.getNotes()).isEqualTo("原备注");
        assertThat(untouched.getStatus()).isEqualTo("active");

        assertThat(send(HttpMethod.PUT, a.path("/work-sessions/" + a.session), a.token, "{\"notes\":\"改过\"}").status())
                .isEqualTo(200);
        assertThat(send(HttpMethod.PUT, a.path("/work-sessions/" + a.session + "/end"), a.token, "{}").status())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("发货批次分配: 没有销售订单的旧发货行也按发货单判工厂")
    void deliveryAllocation() throws Exception {
        String body = "{\"allocations\":[{\"finishedGoodsBatchId\":\"" + a.finishedGoods + "\",\"allocatedQty\":2}]}";
        String route = allocationRoute();
        Reply cross = send(HttpMethod.POST, a.path(String.format(route, b.deliveryItem)), a.token, body);
        assertThat(cross.status()).as(cross.body()).isEqualTo(404);
        assertThat(allocationCount(b.deliveryItem)).isZero();
        assertThat(send(HttpMethod.DELETE, a.path(String.format(route, b.deliveryItem)), a.token, null).status())
                .isEqualTo(404);

        Reply own = send(HttpMethod.POST, a.path(String.format(route, a.deliveryItem)), a.token, body);
        assertThat(own.status()).as(own.body()).isEqualTo(200);
        assertThat(allocationCount(a.deliveryItem)).isEqualTo(1);

        // 推荐: 别厂发货行不参与 (它的产品和规格不进入判断)
        Reply recommend = get(a.path(String.format(route, b.deliveryItem)
                + "/recommend-fifo?productTypeId=" + a.product + "&requiredQty=1&unit=box"), a.token);
        assertThat(recommend.status()).as("别厂的行和不存在的行同一个答复: %s", recommend.body()).isEqualTo(200);
        assertThat(send(HttpMethod.DELETE, a.path(String.format(route, a.deliveryItem)), a.token, null).status())
                .isEqualTo(200);
        assertThat(allocationCount(a.deliveryItem)).isZero();
    }

    private static String allocationRoute() {
        String mapping = SalesDeliveryBatchAllocationController.class
                .getAnnotation(org.springframework.web.bind.annotation.RequestMapping.class).value()[0];
        return mapping.replace("/api/mobile/{factoryId}", "").replace("{deliveryItemId}", "%s");
    }

    private int allocationCount(Long item) {
        Integer count = jdbc.queryForObject("select count(*) from sales_delivery_item_batch_allocations"
                + " where delivery_item_id = ?", Integer.class, String.valueOf(item));
        return count == null ? -1 : count;
    }

    @Test
    @DisplayName("退货单: 源单号和客户名只取本厂的; 销项税不取别厂订单的税率")
    void returnOrders() throws Exception {
        Reply foreign = get(a.path("/return-orders/" + b.returnOrder), a.token);
        assertThat(foreign.status()).as(foreign.body()).isEqualTo(404);

        String pointing = returnOrder(a, b.salesOrder, b.customer);
        Reply detail = get(a.path("/return-orders/" + pointing), a.token);
        assertThat(detail.status()).isEqualTo(200);
        assertThat(detail.body()).doesNotContain("SO-" + b.factory).doesNotContain("客户-" + b.factory);
        Reply list = get(a.path("/return-orders?returnType=SALES_RETURN"), a.token);
        assertThat(list.status()).as(list.body()).isEqualTo(200);
        assertThat(list.body()).doesNotContain("SO-" + b.factory).doesNotContain("客户-" + b.factory)
                .contains("SO-" + a.factory).contains("客户-" + a.factory);
        Reply own = get(a.path("/return-orders/" + a.returnOrder), a.token);
        assertThat(own.body()).contains("SO-" + a.factory).contains("客户-" + a.factory);

        String create = "{\"returnType\":\"SALES_RETURN\",\"counterpartyId\":\"%s\",\"sourceOrderId\":\"%s\","
                + "\"returnDate\":\"" + LocalDate.now() + "\",\"withGoods\":false,\"reason\":\"退款\","
                + "\"items\":[{\"productTypeId\":\"%s\",\"itemName\":\"产品\",\"quantity\":1,\"unit\":\"box\",\"unitPrice\":100}]}";
        // B262 N3: 别厂源单号与不存在的源单号同一个 404, 不落单
        Integer before = jdbc.queryForObject("select count(*) from return_orders where factory_id = ?", Integer.class, a.factory);
        Reply cross = send(HttpMethod.POST, a.path("/return-orders"), a.token,
                String.format(create, a.customer, b.salesOrder, a.product));
        Reply missing = send(HttpMethod.POST, a.path("/return-orders"), a.token,
                String.format(create, a.customer, "SO-NO-SUCH-" + a.factory, a.product));
        assertThat(cross.status()).as(cross.body()).isEqualTo(404);
        assertThat(missing.status()).as(missing.body()).isEqualTo(404);
        assertThat(cross.body()).doesNotContain("SO-" + b.factory);
        assertThat(jdbc.queryForObject("select count(*) from return_orders where factory_id = ?", Integer.class, a.factory))
                .as("拒绝时不落单").isEqualTo(before);
        Reply mine = send(HttpMethod.POST, a.path("/return-orders"), a.token,
                String.format(create, a.customer, a.salesOrder, a.product));
        assertThat(mine.status()).as(mine.body()).isEqualTo(200);
        assertThat(taxOf(a, a.salesOrder)).as("本厂订单照旧 100 × 13%").isEqualByComparingTo("13");
    }

    private BigDecimal taxOf(Side s, String sourceOrderId) {
        return jdbc.queryForObject("select max(tax_amount) from return_orders where factory_id = ? and source_order_id = ?",
                BigDecimal.class, s.factory, sourceOrderId);
    }

    @Test
    void twoBackdatedSalesReturnsReceiveDistinctNumbers() throws Exception {
        LocalDate businessDate = LocalDate.now().minusDays(7);
        String create = """
                {"returnType":"SALES_RETURN","counterpartyId":"%s","sourceOrderId":"%s",
                 "returnDate":"%s","withGoods":false,"reason":"退款",
                 "items":[{"productTypeId":"%s","itemName":"产品","quantity":1,"unit":"box","unitPrice":100}]}
                """.formatted(a.customer, a.salesOrder, businessDate, a.product);

        Reply first = send(HttpMethod.POST, a.path("/return-orders"), a.token, create);
        Reply second = send(HttpMethod.POST, a.path("/return-orders"), a.token, create);
        assertThat(first.status()).as(first.body()).isEqualTo(200);
        assertThat(second.status()).as(second.body()).isEqualTo(200);
        List<String> numbers = jdbc.queryForList("select return_number from return_orders"
                + " where factory_id = ? and source_order_id = ? and return_date = ?",
                String.class, a.factory, a.salesOrder, businessDate);
        String prefix = "RT-SAL-" + businessDate.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE) + "-";
        assertThat(numbers).containsExactlyInAnyOrder(prefix + "0001", prefix + "0002");
    }

    @Test
    @DisplayName("秤协议: 匿名 401; 工厂账号只看全局和本厂, 改删别厂 404; 平台不限")
    void scaleProtocols() throws Exception {
        String root = "/api/mobile/scale-protocols";
        for (String path : new String[]{"", "?factoryId=" + b.factory, "/" + b.protocol, "/brands", "/brand-models"}) {
            assertThat(get(root + path, null).status()).as("匿名 %s", path).isEqualTo(401);
        }
        for (String path : new String[]{"", "?activeOnly=true", "?verifiedOnly=true", "?factoryId=" + a.factory}) {
            Reply mine = get(root + path, a.token);
            assertThat(mine.status()).isEqualTo(200);
            assertThat(mine.body()).as(path).contains(a.protocol).doesNotContain(b.protocol);
        }
        assertThat(get(root + "?factoryId=" + b.factory, a.token).status()).isEqualTo(403);
        assertThat(get(root + "/" + b.protocol, a.token).status()).isEqualTo(404);
        assertThat(get(root + "/" + a.protocol, a.token).status()).isEqualTo(200);
        assertThat(send(HttpMethod.PUT, root + "/" + b.protocol, a.token, "{\"protocolName\":\"改过\"}").status())
                .isEqualTo(404);
        assertThat(send(HttpMethod.DELETE, root + "/" + b.protocol, a.token, null).status()).isEqualTo(404);
        assertThat(column("scale_protocol_configs", "protocol_name", b.protocol)).isEqualTo("协议-" + b.factory);
        String create = "{\"protocolCode\":\"%s\",\"protocolName\":\"新\",\"connectionType\":\""
                + ScaleProtocolConfig.ConnectionType.values()[0] + "\",\"frameFormat\":\"{}\"%s}";
        refused(send(HttpMethod.POST, root, a.token, String.format(create, "X-" + a.factory,
                ",\"factoryId\":\"" + b.factory + "\"")), "无权为其他工厂创建秤协议");
        Reply created = send(HttpMethod.POST, root, a.token, String.format(create, "Y-" + a.factory, ""));
        assertThat(created.status()).as(created.body()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select factory_id from scale_protocol_configs where protocol_code = ?",
                String.class, "Y-" + a.factory)).isEqualTo(a.factory);
        assertThat(send(HttpMethod.PUT, root + "/" + a.protocol, a.token, "{\"protocolName\":\"改过\"}").status())
                .isEqualTo(200);

        // 全局协议: 工厂看得到, 只有平台能改能删
        ScaleProtocolConfig global = new ScaleProtocolConfig();
        global.setId("SP-GLOBAL-" + a.factory);
        global.setProtocolCode("SPG-" + a.factory);
        global.setProtocolName("全局协议");
        global.setFrameFormat("{}");
        global.setConnectionType(ScaleProtocolConfig.ConnectionType.values()[0]);
        global.setIsActive(true);
        global.setIsVerified(true);
        global.setIsBuiltin(false);
        save(global);
        assertThat(get(root + "/" + global.getId(), a.token).status()).isEqualTo(200);
        refused(send(HttpMethod.PUT, root + "/" + global.getId(), a.token, "{\"protocolName\":\"改过\"}"),
                "全局共享的秤协议仅平台管理员可修改");
        refused(send(HttpMethod.DELETE, root + "/" + global.getId(), a.token, null), "全局共享的秤协议仅平台管理员可修改");
        assertThat(column("scale_protocol_configs", "protocol_name", global.getId())).isEqualTo("全局协议");
        assertThat(send(HttpMethod.PUT, root + "/" + global.getId(), platformToken, "{\"protocolName\":\"平台改\"}")
                .status()).isEqualTo(200);

        assertThat(get(root, platformToken).body()).contains(a.protocol).contains(b.protocol);
        assertThat(get(root + "?factoryId=" + b.factory, platformToken).body()).contains(b.protocol);
        assertThat(send(HttpMethod.PUT, root + "/" + b.protocol, platformToken, "{\"protocolName\":\"平台改\"}").status())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("B261-RETNUM-SCALE-1202 N2: 秤品牌型号库只有平台能新建/修改, 工厂账号 403 且不落库")
    void scaleBrandModelLibraryIsPlatformWriteOnly() throws Exception {
        String root = "/api/mobile/scale-protocols/brand-models";
        String brand = "BR" + a.factory;
        String create = "{\"brandCode\":\"%s\",\"brandName\":\"品牌\",\"modelCode\":\"%s\",\"modelName\":\"型号\"}";

        refused(send(HttpMethod.POST, root, a.token, String.format(create, brand, "M-FACTORY")),
                "秤品牌型号库仅平台管理员可修改");
        assertThat(jdbc.queryForObject("select count(*) from scale_brand_models where brand_code = ?",
                Integer.class, brand)).as("工厂账号新建被拒时不落库").isZero();

        Reply created = send(HttpMethod.POST, root, platformToken, String.format(create, brand, "M-PLATFORM"));
        assertThat(created.status()).as(created.body()).isEqualTo(200);
        String modelId = jdbc.queryForObject("select id from scale_brand_models where brand_code = ? and model_code = ?",
                String.class, brand, "M-PLATFORM");

        refused(send(HttpMethod.PUT, root + "/" + modelId, a.token, "{\"modelName\":\"工厂改\"}"),
                "秤品牌型号库仅平台管理员可修改");
        assertThat(column("scale_brand_models", "model_name", modelId)).as("工厂账号修改被拒时不改库").isEqualTo("型号");

        Reply platformEdit = send(HttpMethod.PUT, root + "/" + modelId, platformToken, "{\"modelName\":\"平台改\"}");
        assertThat(platformEdit.status()).as(platformEdit.body()).isEqualTo(200);
        assertThat(column("scale_brand_models", "model_name", modelId)).isEqualTo("平台改");
        assertThat(get(root + "/" + modelId, a.token).status()).as("工厂账号照旧可读型号库").isEqualTo(200);
    }

    @Autowired com.cretas.aims.repository.ScaleProtocolConfigRepository scaleProtocolRepository;
    @Autowired com.cretas.aims.repository.ScaleBrandModelRepository scaleBrandModelRepository;
    @Autowired com.cretas.aims.repository.ScaleProtocolTestCaseRepository scaleTestCaseRepository;

    @Test
    @DisplayName("B261-RETNUM-SCALE-1202 N2: 解析/自动识别 (AI 工具入口) 只用本厂与全局协议, 别厂私有协议当作不存在")
    void scaleAdapterParsesOnlyOwnOrGlobalProtocols() {
        String frame = com.cretas.aims.service.scale.sim.ScaleSimSupport.seedFrameFormat("proto-keli-d2008-ascii");
        String hex = "2B303031323430206B6720530D0A"; // 柯力 D2008 稳定帧 +001240 kg
        String foreign = scaleProtocol("KB-" + b.factory, b.factory, frame);
        String global = scaleProtocol("KG-" + a.factory, null, frame);
        com.cretas.aims.service.impl.ScaleProtocolAdapterServiceImpl adapter =
                new com.cretas.aims.service.impl.ScaleProtocolAdapterServiceImpl(scaleProtocolRepository,
                        scaleBrandModelRepository, scaleTestCaseRepository, new com.fasterxml.jackson.databind.ObjectMapper());

        // 阳性前提: 这条帧确实能被乙厂协议解析, 否则下面的「甲厂用不了」没有意义
        com.cretas.aims.dto.scale.ScaleDataParseResult own = adapter.dryRunParse(b.factory, foreign, hex);
        assertThat(own.getSuccess()).as("乙厂用自己的协议能解析: %s %s", own.getErrorCode(), own.getErrorMessage())
                .isTrue();
        assertThat(own.getWeight()).isEqualByComparingTo(new java.math.BigDecimal("124.0"));
        assertThat(adapter.autoDetectProtocolHex(hex)).extracting(com.cretas.aims.dto.scale.ProtocolMatchResult::getProtocolId)
                .as("不分厂的识别能匹配到乙厂协议").contains(foreign);

        com.cretas.aims.dto.scale.ScaleDataParseResult crossParse = adapter.dryRunParse(a.factory, foreign, hex);
        com.cretas.aims.dto.scale.ScaleDataParseResult missingParse = adapter.dryRunParse(a.factory, "SP-NO-SUCH", hex);
        assertThat(crossParse.getSuccess()).as("甲厂不能用乙厂协议解析").isFalse();
        assertThat(crossParse.getErrorCode()).isEqualTo("PROTOCOL_NOT_FOUND").isEqualTo(missingParse.getErrorCode());
        assertThat(adapter.dryRunParse(a.factory, global, hex).getSuccess()).as("全局协议照旧可用").isTrue();

        List<String> detected = adapter.autoDetectProtocolHex(a.factory, hex).stream()
                .map(com.cretas.aims.dto.scale.ProtocolMatchResult::getProtocolId).toList();
        assertThat(detected).as("甲厂识别不返回乙厂协议").doesNotContain(foreign).contains(global);
        assertThat(adapter.autoDetectProtocolHex(b.factory, hex).stream()
                .map(com.cretas.aims.dto.scale.ProtocolMatchResult::getProtocolId).toList())
                .as("乙厂识别含本厂协议").contains(foreign, global);
    }

    private String scaleProtocol(String code, String factoryId, String frameFormat) {
        ScaleProtocolConfig protocol = new ScaleProtocolConfig();
        protocol.setId("SP-" + code);
        protocol.setProtocolCode(code);
        protocol.setProtocolName("柯力-" + code);
        protocol.setFrameFormat(frameFormat);
        protocol.setConnectionType(ScaleProtocolConfig.ConnectionType.values()[0]);
        protocol.setFactoryId(factoryId);
        protocol.setIsActive(true);
        protocol.setIsVerified(true);
        protocol.setIsBuiltin(factoryId == null);
        String id = save(protocol).getId();
        // H2 的 jsonb 列把普通字符串参数存成 JSON 字符串字面量 (读回带引号, 解析器拿不到 frameType);
        // 生产 PostgreSQL 存的是 JSON 对象, 这里按对象重写一次, 与生产同形。
        jdbc.update("UPDATE scale_protocol_configs SET frame_format = ? FORMAT JSON WHERE id = ?", frameFormat, id);
        return id;
    }

    @Test
    @DisplayName("AI 添加秤型号: 工厂账号被拒且库不变, 平台账号可写 (与控制器写入口同一判定)")
    void scaleAddModelToolWritesOnlyForPlatform() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        com.cretas.aims.ai.tool.impl.scale.ScaleAddModelTool tool = new com.cretas.aims.ai.tool.impl.scale.ScaleAddModelTool();
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "scaleBrandModelRepository", scaleBrandModelRepository);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        String suffix = java.util.UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        String brand = "TB" + suffix;
        String args = mapper.writeValueAsString(Map.of("brandCode", brand, "modelCode", "M1"));
        Map<String, Object> ctx = Map.of("factoryId", a.factory, "userId", 1L);
        long before = scaleBrandModelRepository.count();

        // 与生产同步对话同一来源: 身份挂在当前 HTTP 请求上 (JwtAuthInterceptor 写 REQUEST_ATTRIBUTE)
        com.fasterxml.jackson.databind.JsonNode refused = mapper.readTree(asRequestActor(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, a.factory, "factory_super_admin"),
                () -> tool.execute(com.cretas.aims.ai.dto.ToolCall.of("t1", tool.getToolName(), args), ctx)));
        assertThat(refused.path("success").asBoolean(true)).as("工厂账号添加型号必须被拒: %s", refused).isFalse();
        assertThat(refused.path("errorCode").asInt()).isEqualTo(403);
        assertThat(refused.toString()).contains("仅平台管理员");
        assertThat(scaleBrandModelRepository.count()).as("被拒时品牌型号库不变").isEqualTo(before);
        assertThat(scaleBrandModelRepository.findByBrandCodeAndModelCode(brand, "M1")).isEmpty();

        // 阳性对照: 同一入口、平台身份能写入, 说明上面的「没写」是被身份判定拦下的
        com.fasterxml.jackson.databind.JsonNode added = mapper.readTree(asRequestActor(
                new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 1L, null, "super_admin"),
                () -> tool.execute(com.cretas.aims.ai.dto.ToolCall.of("t2", tool.getToolName(), args), ctx)));
        assertThat(added.path("success").asBoolean(false)).as("平台账号添加型号应成功: %s", added).isTrue();
        assertThat(scaleBrandModelRepository.count()).isEqualTo(before + 1);
        assertThat(scaleBrandModelRepository.findByBrandCodeAndModelCode(brand, "M1")).isPresent();
    }

    private static String asRequestActor(AuthenticatedActor actor,
                                         java.util.concurrent.Callable<String> call) throws Exception {
        org.springframework.web.context.request.RequestAttributes previous =
                org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        org.springframework.mock.web.MockHttpServletRequest request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            return call.call();
        } finally {
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(previous);
        }
    }

    @Test
    @DisplayName("合成样本: 读只限本厂, 写只限平台; 平台读写任意厂照旧")
    void syntheticData() throws Exception {
        String root = "/api/admin/synthetic";
        String[] reads = {"/stats/", "/ratio-check/", "/intent-stats/", "/mixed-training/"};
        String[] writes = {"/generate/%s/ANY_INTENT", "/generate-all/%s", "/recalculate-grape/%s",
                "/fix-for-training/%s", "/generate-low-frequency/%s"};
        for (String read : reads) {
            assertThat(get(root + read + b.factory, null).status()).as(read).isEqualTo(401);
            assertThat(get(root + read + b.factory, a.token).status()).as(read).isEqualTo(403);
        }
        for (String write : writes) {
            for (String target : new String[]{b.factory, a.factory}) {
                refused(send(HttpMethod.POST, root + String.format(write, target), a.token, null),
                        "合成样本的生成和改写仅平台管理员可操作");
            }
        }
        Mockito.verifyNoInteractions(syntheticDataService, mixedTrainingDataService);

        for (String read : reads) {
            assertThat(get(root + read + a.factory, a.token).status()).as("本厂 %s", read).isEqualTo(200);
            assertThat(get(root + read + b.factory, platformToken).status()).as("平台 %s", read).isEqualTo(200);
        }
        for (String write : writes) {
            assertThat(send(HttpMethod.POST, root + String.format(write, b.factory), platformToken, null).status())
                    .as("平台 %s", write).isEqualTo(200);
        }
        Mockito.verify(syntheticDataService).getStats(a.factory);

        // 没有系统读权限的本厂人读不到
        when(permissionService.hasAnyPermission(any(), any(String[].class))).thenReturn(false);
        assertThat(get(root + "/stats/" + a.factory, a.token).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("SmartBI 配置: 模板 / 带分析出图 / 数据源的 factoryId 只认本厂; 新建不借编号改写别厂")
    void smartBiConfig() throws Exception {
        String root = "/api/mobile/smartbi-config";
        assertThat(get(root + "/chart-templates/TPL?factoryId=" + b.factory, null).status()).isEqualTo(401);
        assertThat(get(root + "/chart-templates/TPL?factoryId=" + b.factory, a.token).status()).isEqualTo(403);
        assertThat(get(root + "/chart-templates/TPL?factoryId=" + a.factory, a.token).body()).contains("模板-" + a.factory);
        assertThat(get(root + "/chart-templates/TPL", a.token).body()).contains("模板-" + a.factory);
        assertThat(get(root + "/chart-templates/TPL?factoryId=" + b.factory, platformToken).body())
                .contains("模板-" + b.factory);

        String build = root + "/chart-templates/TPL/build-with-analysis";
        assertThat(send(HttpMethod.POST, build + "?factoryId=" + b.factory, a.token, "{}").status()).isEqualTo(403);
        Mockito.verify(chartTemplateService, Mockito.never()).buildChartWithAnalysis(anyString(), any(), any());
        assertThat(send(HttpMethod.POST, build, a.token, "{}").status()).isEqualTo(200);
        Mockito.verify(chartTemplateService).buildChartWithAnalysis(eq("TPL"), any(), eq(a.factory));
        assertThat(send(HttpMethod.POST, build + "?factoryId=" + b.factory, platformToken, "{}").status()).isEqualTo(200);
        Mockito.verify(chartTemplateService).buildChartWithAnalysis(eq("TPL"), any(), eq(b.factory));

        for (String path : new String[]{"/data-sources", "/data-sources/" + b.dataSource}) {
            assertThat(get(root + path + "?factoryId=" + b.factory, a.token).status()).as(path).isEqualTo(403);
            assertThat(get(root + path, a.token).body()).as(path).doesNotContain("数据源-" + b.factory);
        }
        assertThat(get(root + "/data-sources?factoryId=" + a.factory, a.token).body()).contains("数据源-" + a.factory);
        assertThat(get(root + "/data-sources?factoryId=" + b.factory, platformToken).body()).contains("数据源-" + b.factory);
        assertThat(send(HttpMethod.DELETE, root + "/data-sources/" + b.dataSource + "?factoryId=" + b.factory,
                a.token, null).status()).isEqualTo(403);
        assertThat(send(HttpMethod.PUT, root + "/data-sources/" + b.dataSource, a.token, "{\"name\":\"改过\"}").body())
                .contains("未找到数据源");
        assertThat(column("smart_bi_datasource", "name", b.dataSource)).isEqualTo("数据源-" + b.factory);

        send(HttpMethod.POST, root + "/chart-templates", a.token, "{\"id\":" + b.template
                + ",\"templateCode\":\"NEW-" + a.factory + "\",\"templateName\":\"改过\",\"chartType\":\"BAR\"}");
        assertThat(column("smart_bi_chart_templates", "template_name", b.template)).isEqualTo("模板-" + b.factory);
        assertThat(column("smart_bi_chart_templates", "factory_id", b.template)).isEqualTo(b.factory);
        assertThat(jdbc.queryForObject("select factory_id from smart_bi_chart_templates where template_code = ?",
                String.class, "NEW-" + a.factory)).as("阳性: 新模板真的建成, 归本厂").isEqualTo(a.factory);
    }

    @Test
    @DisplayName("直接用别厂路径照旧 403 (工厂路由闸还在)")
    void foreignFactoryPathIsStillRefused() throws Exception {
        assertThat(get(b.path("/shipments/" + b.shipment), a.token).status()).isEqualTo(403);
        assertThat(get(b.path("/shipments/" + b.shipment), null).status()).isEqualTo(401);
    }
}
