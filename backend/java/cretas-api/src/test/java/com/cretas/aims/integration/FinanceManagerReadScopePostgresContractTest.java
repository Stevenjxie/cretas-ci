package com.cretas.aims.integration;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.*;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.ai.tool.gateway.readperm.ReadPermModeResolver;
import com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionGate;
import com.cretas.aims.ai.tool.impl.factorycatalog.ProductSalesRankingTool;
import com.cretas.aims.ai.tool.impl.material.*;
import com.cretas.aims.ai.tool.impl.production.ProductionBatchCountTool;
import com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderListTool;
import com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderPeriodSummaryTool;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.controller.MaterialBatchController;
import com.cretas.aims.controller.inventory.PurchaseController;
import com.cretas.aims.controller.inventory.PurchaseRequisitionController;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.canvas.ThresholdCategory;
import com.cretas.aims.entity.canvas.ThresholdValueType;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.PurchaseOrderItem;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.*;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository.SalesRankingRow;
import com.cretas.aims.security.*;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.canvas.impl.ThresholdResolverServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.intent.catalog.ProductSalesRankingService;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.inventory.PurchaseRequisitionService;
import com.cretas.aims.service.inventory.impl.PurchaseOrderPdfServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.itextpdf.text.pdf.PdfReader;
import com.itextpdf.text.pdf.parser.PdfTextExtractor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes = FinanceManagerReadScopePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
                "spring.sql.init.mode=never", "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.show-sql=false", "spring.datasource.hikari.maximum-pool-size=3",
                "management.endpoint.health.validate-group-membership=false"})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class FinanceManagerReadScopePostgresContractTest {
    private static final String SCHEMA = "fm_reads_" + UUID.randomUUID().toString().replace("-", "");
    private static final String FACTORY = "F-B411";
    private static final String ROLE = "finance_manager";
    private static final String PURCHASE_PRICE = "procurement:purchase_price:view";
    private static final String BASE = "/api/mobile/" + FACTORY;
    private static final String ORDERS = BASE + "/purchase/orders";
    private static final String BATCHES = BASE + "/material-batches";
    private static final String MIGRATION = "V20261213_01__finance_manager_default_reads.sql";
    private static final List<String> MODULES = List.of("procurement", "sales", "inventory", "production");

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackages = "com.cretas.aims.repository", includeFilters = @Filter(
            type = FilterType.REGEX, pattern = ".*\\.(FactoryThresholdRepository|FactoryRepository|UserRepository|FactoryModuleConfigRepository|PlatformRolePermissionRepository)"))
    @Import({ThresholdResolverServiceImpl.class, PermissionServiceImpl.class, PriceVisibility.class, PriceFieldResponseAdvice.class,
            ToolRbacGuard.class, ToolRbacEnforcer.class, PermissionInterceptor.class})
    static class Runtime {
        @Bean HibernatePropertiesCustomizer narrowSchema() {
            return FactoryShortageConfigPostgresContractTest.Runtime.createOnly(Set.of("factories", "users", "factory_thresholds", "factory_module_configs"));
        }
    }

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) throws Exception {
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> pgUrl()
                + "?currentSchema=" + SCHEMA + "&stringtype=unspecified");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", FinanceManagerReadScopePostgresContractTest::pgPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @AfterAll
    static void dropSchema() throws Exception { schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE"); }

    private static void schemaSql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(pgUrl(), System.getenv("CRETAS_WORKFLOW_PG_USER"), pgPassword());
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String pgUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String pgPassword() { return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""); }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired FactoryRepository factories;
    @Autowired FactoryModuleConfigRepository configs;
    @Autowired FactoryThresholdRepository thresholds;
    @Autowired ThresholdResolverService resolver;
    @Autowired PermissionServiceImpl permissions;
    @Autowired PermissionInterceptor interceptor;
    @Autowired PriceFieldResponseAdvice advice;
    @Autowired ToolRbacEnforcer enforcer;

    private String sql(String name) throws Exception {
        return new ClassPathResource("db/flyway/" + name).getContentAsString(StandardCharsets.UTF_8);
    }

    private Map<String, String> matrix() {
        Map<String, String> result = new TreeMap<>();
        jdbc.query("select role_code, module_code, permission_level from platform_role_permissions",
                rs -> { result.put(rs.getString(1) + ":" + rs.getString(2), rs.getString(3)); });
        return result;
    }

    @Test
    void inheritedReadsOnlyAndExplicitOverridesWin() throws Exception {
        for (String name : List.of("V20260422_01__platform_role_permissions.sql",
                "V20261011_01__sp12_rbac_new_roles_seed.sql", "V20261030_14__finance_manager_narrow.sql",
                "V20261030_15__finance_restore_analytics.sql", "V20261101_37__permission_admin_system_rw_and_l1_audit.sql")) {
            jdbc.execute(sql(name));
        }
        var factory = new Factory();
        factory.setId(FACTORY);
        factory.setName(FACTORY);
        factories.saveAndFlush(factory);
        var config = configs.save(FactoryModuleConfig.builder().factoryId(FACTORY).moduleCode("finance")
                .roleModuleOverride(Map.of(ROLE, Map.of("rd", "-"))).build());
        var expected = matrix();
        var controls = new EnumMap<FactoryUserRole, Map<String, String>>(FactoryUserRole.class);
        for (var role : List.of(FactoryUserRole.cashier, FactoryUserRole.warehouse_manager, FactoryUserRole.viewer)) {
            controls.put(role, permissions.resolveRoleModuleLevels(FACTORY, role));
            assertThat(controls.get(role)).containsEntry("procurement", "r");
        }
        var finance = new TreeMap<>(permissions.resolveRoleModuleLevels(FACTORY, FactoryUserRole.finance_manager));
        for (String module : MODULES) {
            assertThat(expected.put(ROLE + ":" + module, "r")).isEqualTo("-");
            assertThat(permissions.roleHasPermission(FACTORY, ROLE, module + ":read")).as(module).isFalse();
            finance.put(module, "r");
        }
        var migration = sql(MIGRATION);
        jdbc.execute(migration);
        permissions.invalidateCache();
        var after = matrix();
        for (String module : MODULES) {
            assertThat(after.get(ROLE + ":" + module)).as(module).isEqualTo("r");
        }
        assertThat(after).containsExactlyInAnyOrderEntriesOf(expected);
        controls.forEach((role, before) ->
                assertThat(permissions.resolveRoleModuleLevels(FACTORY, role)).as(role.name()).isEqualTo(before));
        assertThat(permissions.resolveRoleModuleLevels(FACTORY, FactoryUserRole.finance_manager)).isEqualTo(finance);
        assertThat(jdbc.update(migration)).isZero();
        assertThat(configs.findById(config.getId()).orElseThrow().getRoleModuleOverride())
                .isEqualTo(config.getRoleModuleOverride());

        User user = new User();
        user.setUsername(ROLE);
        user.setPasswordHash("test-only");
        user.setFactoryId(FACTORY);
        user.setRoleCode(ROLE);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, users.save(user).getId(), FACTORY, ROLE);
        for (String module : MODULES) {
            assertThat(permissions.hasPermission(user, module + ":read")).as(module).isTrue();
            assertThat(permissions.hasPermission(user, module + ":read_write")).as(module).isFalse();
        }
        assertThat(permissions.hasPermission(user, "warehouse:read")).isFalse();
        var table = (Map<?, ?>) ReflectionTestUtils.getField(PermissionServiceImpl.class, "CONFIGURABLE_PERMISSIONS");
        String defaults = (String) ReflectionTestUtils.getField(table.get(PURCHASE_PRICE), "defaultRoles");
        var roles = List.of(defaults.split(","));
        assertThat(roles).as("default purchase price roles").contains(ROLE);
        assertThat(permissions.hasPermission(user, PURCHASE_PRICE)).isEqualTo(roles.contains(ROLE));
        checkTools(actor, true);
        var mvc = mvc();
        User buyer = new User();
        buyer.setUsername("buyer");
        buyer.setPasswordHash("test-only");
        buyer.setFactoryId(FACTORY);
        buyer.setRoleCode("procurement_manager");
        var priced = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,
                users.save(buyer).getId(), FACTORY, buyer.getRoleCode());
        User viewer = new User();
        viewer.setUsername("viewer");
        viewer.setPasswordHash("test-only");
        viewer.setFactoryId(FACTORY);
        viewer.setRoleCode("viewer");
        var reader = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,
                users.save(viewer).getId(), FACTORY, viewer.getRoleCode());
        checkRequisitions(mvc, priced, 200);
        checkRequisitions(mvc, actor, 403);
        checkRequisitions(mvc, reader, 403);
        var visible = mvc.perform(as(priced, get(ORDERS + "/PO-411/pdf"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(pdfText(visible)).contains("873.21");
        mvc.perform(as(priced, get(ORDERS))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].totalAmount").value(873.21))
                .andExpect(jsonPath("$.data.content[0].items[0].unitPrice").value(873.21));
        var financePdf = mvc.perform(as(actor, get(ORDERS + "/PO-411/pdf"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(pdfText(financePdf)).contains("873.21");
        mvc.perform(as(actor, get(ORDERS))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].orderNumber").value("PO-411"))
                .andExpect(jsonPath("$.data.content[0].totalAmount").value(873.21))
                .andExpect(jsonPath("$.data.content[0].items[0].unitPrice").value(873.21));
        checkRestrictedPrices(user, actor, mvc);
        assertThat(permissions.hasPermission(user, PURCHASE_PRICE)).isEqualTo(roles.contains(ROLE));
        mvc.perform(as(actor, get(BATCHES))).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        mvc.perform(as(actor, post(ORDERS))).andExpect(status().isForbidden());
        mvc.perform(as(actor, put(ORDERS + "/PO-411"))).andExpect(status().isForbidden());
        mvc.perform(as(actor, delete(BATCHES + "/B-1"))).andExpect(status().isForbidden());

        config.setRoleModuleOverride(Map.of(ROLE, Map.of("procurement", "-", "inventory", "-", "sales", "-", "production", "-")));
        config = configs.save(config);
        permissions.invalidateCache();
        checkTools(actor, false);
        mvc.perform(as(actor, get(ORDERS))).andExpect(status().isForbidden());
        mvc.perform(as(actor, get(BATCHES))).andExpect(status().isForbidden());
        config.setRoleModuleOverride(Map.of(ROLE, Map.of("procurement", "-", "sales", "rw")));
        configs.save(config);
        jdbc.execute(migration);
        permissions.invalidateCache();
        assertThat(permissions.hasPermission(user, "sales:read_write")).isTrue();
        assertThat(permissions.hasPermission(user, "inventory:read")).isTrue();
        mvc.perform(as(actor, get(ORDERS))).andExpect(status().isForbidden());

        jdbc.execute("""
                UPDATE platform_role_permissions SET permission_level='-', updated_by=42
                  WHERE role_code='finance_manager' AND module_code='inventory';
                UPDATE platform_role_permissions SET permission_level='-', deleted_at=now()
                  WHERE role_code='finance_manager' AND module_code='sales';
                UPDATE platform_role_permissions SET permission_level='rw'
                  WHERE role_code='finance_manager' AND module_code='production';
                UPDATE platform_role_permissions SET permission_level='-'
                  WHERE role_code='finance_manager' AND module_code='procurement';
                INSERT INTO platform_role_permission_audit(role_code,module_code,new_level,changed_by)
                  VALUES ('finance_manager','procurement','-',42)
                """);
        var custom = matrix();
        assertThat(jdbc.update(migration)).isZero();
        assertThat(matrix()).isEqualTo(custom);
    }

    private void checkRestrictedPrices(User user, AuthenticatedActor actor, MockMvc mvc) throws Exception {
        String key = ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW;
        var override = thresholds.saveAndFlush(FactoryThreshold.builder()
                .factoryId(FACTORY).thresholdKey(key).category(ThresholdCategory.PROCUREMENT)
                .valueType(ThresholdValueType.STRING).thresholdValue("procurement_manager")
                .defaultValue("procurement_manager").build());
        try {
            resolver.invalidate(FACTORY, key);
            permissions.invalidateCache();
            assertThat(permissions.hasPermission(user, PURCHASE_PRICE)).as("factory restriction").isFalse();
            // Read the PDF first: the JSON advice may mask the shared fixture in place.
            var bytes = mvc.perform(as(actor, get(ORDERS + "/PO-411/pdf"))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsByteArray();
            assertThat(pdfText(bytes)).contains("—").doesNotContain("873.21");
            mvc.perform(as(actor, get(ORDERS))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.content[0].orderNumber").value("PO-411"))
                    .andExpect(jsonPath("$.data.content[0].totalAmount").doesNotExist())
                    .andExpect(jsonPath("$.data.content[0].items[0].unitPrice").doesNotExist());
        } finally {
            thresholds.delete(override);
            thresholds.flush();
            resolver.invalidate(FACTORY, key);
            permissions.invalidateCache();
        }
    }

    private void checkTools(AuthenticatedActor actor, boolean allowed) throws Exception {
        var modes = mock(ReadPermModeResolver.class);
        when(modes.mode(FACTORY)).thenReturn(ReadPermModeResolver.Mode.ENFORCE);
        var gate = new ToolReadPermissionGate(modes, new WriteGuardService(), users, permissions,
                new PriceVisibility(permissions), null, new ObjectMapper());
        Map<String, Object> context = Map.of("factoryId", FACTORY, "userId", actor.id(),
                "userRole", ROLE, ToolRbacGuard.SUBJECT_KEY, actor);
        var rankings = mock(ProductSalesRankingService.class);
        var batches = mock(ProductionBatchRepository.class);
        var ranking = new ProductSalesRankingTool(rankings);
        var count = new ProductionBatchCountTool(batches, mock(FactoryModuleAccess.class), java.time.Clock.systemUTC());
        for (ToolExecutor tool : List.of(new PurchaseOrderListTool(), new PurchaseOrderPeriodSummaryTool(null, null),
                ranking, new MaterialBatchQueryTool(), new MaterialStockSummaryTool(), new MaterialLowStockAlertTool(), count)) {
            assertThat(gate.beforeRead(ToolInvocationEntry.Site.TOOL_DISPATCH_B, tool, context).isEmpty())
                    .as(tool.getToolName()).isEqualTo(allowed);
            // production_batch_count is declared in the read registry only.
            if (tool != count) {
                assertThat(enforcer.resolveRequiredPermissions(tool)).as(tool.getToolName()).isNotEmpty();
                assertThat(enforcer.isAllowed(tool, context)).as(tool.getToolName()).isEqualTo(allowed);
            }
        }
        if (!allowed) return;
        var row = mock(SalesRankingRow.class);
        when(row.getProductTypeId()).thenReturn("SKU-411");
        when(row.getProductName()).thenReturn("测试产品");
        when(row.getQuantitiesByUnit()).thenReturn(Map.of("kg", BigDecimal.TEN));
        when(rankings.rankQuantity(FACTORY, LocalDate.parse("2026-12-01"), LocalDate.parse("2026-12-13")))
                .thenReturn(List.of(row));
        when(batches.countVisibleCreatedBatches(eq(FACTORY), any(), any())).thenReturn(41L);
        var mapper = new ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(ranking, "objectMapper", mapper);
        ReflectionTestUtils.setField(count, "objectMapper", mapper);
        var salesCall = ToolCall.of("sales", ranking.getToolName(), """
                {"startDate":"2026-12-01","endDate":"2026-12-13","metric":"quantity"}
                """);
        assertThat(mapper.readTree(ranking.execute(salesCall, context))
                .at("/data/rankingsByUnit/kg/0/productTypeId").asText()).isEqualTo("SKU-411");
        assertThat(mapper.readTree(count.execute(ToolCall.of("count", count.getToolName(), "{}"), context))
                .findValue("batchCount").asLong()).isEqualTo(41L);
    }

    private MockHttpServletRequestBuilder as(AuthenticatedActor actor, MockHttpServletRequestBuilder request) {
        return request.requestAttr("userId", actor.id()).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                .header("Authorization", "Bearer fixture-" + actor.id());
    }

    private String pdfText(byte[] bytes) throws Exception {
        var reader = new PdfReader(bytes);
        try { return PdfTextExtractor.getTextFromPage(reader, 1); }
        finally { reader.close(); }
    }

    private void checkRequisitions(MockMvc mvc, AuthenticatedActor actor, int expectedWriteStatus) throws Exception {
        String path = BASE + "/purchase-requisitions";
        String draft = path + "/PR-411";
        for (String url : List.of(path, draft, draft + "/approval-history")) {
            mvc.perform(as(actor, get(url))).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        }
        String body = """
                {"requestedItems":[{"materialTypeId":"M1","materialName":"原料","quantity":1,"unit":"kg"}]}
                """;
        var statuses = new LinkedHashMap<String, Integer>();
        for (var request : List.of(post(path).contentType("application/json").content(body),
                post(draft + "/submit"), post(draft + "/reopen"),
                put(draft).contentType("application/json").content(body), delete(draft))) {
            var result = mvc.perform(as(actor, request)).andReturn();
            statuses.put(result.getRequest().getMethod() + " " + result.getRequest().getRequestURI(),
                    result.getResponse().getStatus());
        }
        assertThat(statuses.values()).as("requisition writes for user %s", actor.id()).hasSize(5)
                .containsOnly(expectedWriteStatus);
    }

    private MockMvc mvc() {
        var mobile = mock(MobileService.class);
        when(mobile.getUserFromToken(startsWith("fixture-"))).thenAnswer(call -> {
            var token = new UserDTO();
            token.setId(Long.valueOf(call.getArgument(0, String.class).substring("fixture-".length())));
            return token;
        });
        var purchases = mock(PurchaseService.class);
        var item = new PurchaseOrderItem();
        item.setMaterialName("原料");
        item.setUnit("kg");
        item.setQuantity(BigDecimal.ONE);
        item.setUnitPrice(new BigDecimal("873.21"));
        var order = new PurchaseOrder();
        order.setId("PO-411");
        order.setOrderNumber(order.getId());
        order.setFactoryId(FACTORY);
        order.setSupplierId("S-1");
        order.setOrderDate(LocalDate.of(2026, 12, 13));
        order.setItems(List.of(item));
        order.setTotalAmount(item.getUnitPrice());
        when(purchases.getPurchaseOrderById(FACTORY, order.getId())).thenReturn(order);
        when(purchases.getPurchaseOrders(FACTORY, 1, 20)).thenReturn(PageResponse.of(List.of(order), 1, 20, 1L));
        var pdf = new PurchaseOrderPdfServiceImpl(purchases, mock(SupplierRepository.class), factories);
        var batches = mock(MaterialBatchService.class);
        when(batches.getMaterialBatchList(eq(FACTORY), any())).thenReturn(PageResponse.of(List.of(), 1, 20, 0L));
        var json = new ObjectMapper().findAndRegisterModules().registerModule(new SimpleModule()
                .setSerializerModifier(new PriceSensitiveSerializerModifier()));
        return MockMvcBuilders.standaloneSetup(new PurchaseController(purchases, pdf, mobile, permissions, users, null, null),
                        new PurchaseRequisitionController(mock(PurchaseRequisitionService.class), mobile),
                        new MaterialBatchController(batches, mobile, new PriceMaskResolver(mobile, users, permissions), null))
                .addFilters(new PriceSensitiveContextFilter()).addInterceptors(interceptor)
                .setControllerAdvice(advice, new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json),
                        new org.springframework.http.converter.ByteArrayHttpMessageConverter()).build();
    }
}
