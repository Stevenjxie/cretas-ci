package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.*;
import com.cretas.aims.ai.tool.impl.report.ReportFinishedGoodsStockTool;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.*;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.*;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@DataJpaTest(showSql = false, properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "spring.sql.init.mode=never", "spring.datasource.hikari.data-source-properties.stringtype=unspecified"})
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@ContextConfiguration(classes = FinishedGoodsStockPostgresContractTest.Config.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext
class FinishedGoodsStockPostgresContractTest {
    @Configuration(proxyBeanMethods = false)
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    static class Config {}

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Autowired DataSource db;
    @Autowired JdbcTemplate jdbc;
    @Autowired FinishedGoodsBatchRepository batches;
    @Autowired UserRepository users;
    @Autowired FactoryModuleConfigRepository modules;
    @Autowired PlatformRolePermissionRepository platform;
    @Autowired RoleDefinitionRepository roles;
    @Autowired CustomerRepository customers;
    @Autowired AIIntentConfigRepository intents;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private static final String CODE = "REPORT_FINISHED_GOODS_STOCK";
    private AIIntentConfig config;
    private SalesServiceImpl sales;

    @BeforeAll
    void fixtures(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        String file = "V20261216_6862__finished_goods_stock_intent.sql";
        var seed = new ClassPathResource("db/flyway/" + file);
        Files.copy(seed.getInputStream(), dir.resolve(file));
        var flyway = Flyway.configure().dataSource(db).locations("filesystem:" + dir)
                .table("b862_history").baselineOnMigrate(true).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        config = intents.findByIntentCodeAndIsActiveTrueAndDeletedAtIsNull(CODE).orElseThrow();
        assertThat(config.getFactoryId()).isNull();
        assertThat(config.getToolName()).isEqualTo("report_finished_goods_stock");
        try (var conn = db.getConnection()) { ScriptUtils.executeSqlScript(conn, seed); }
        assertThat(intents.findByIntentCode(CODE).orElseThrow().getId()).isEqualTo(config.getId());
        sales = new SalesServiceImpl(null, null, null, batches, customers, null, null, null);
        for (String factory : List.of("F006", "F007")) {
            jdbc.update("insert into factories(id,name,type,level,is_active,manually_verified,ai_weekly_quota,created_at,updated_at) values (?,?,'FACTORY',0,true,false,1,now(),now())", factory, factory);
            for (String product : List.of("A","B")) {
                jdbc.update("insert into product_types(id,factory_id,code,name,unit,is_active,inspection_required,created_at,updated_at) values (?,?,?,?,'kg',true,true,now(),now())",
                        factory + product, factory, factory + product, product);
            }
        }
        jdbc.update("insert into customers(id,factory_id,code,customer_code,name,is_active,created_by,version,created_at,updated_at) values ('owner','F006','cust','cust','Owner862',true,862,0,now(),now())");
        lot("F006A","normal","AVAILABLE",10,2,"COMPANY_OWNED");
        lot("F006A","overdrawn","AVAILABLE",2,5,"CUSTOMER_OWNED");
        lot("F006A","zero-lot","AVAILABLE",0,0,"COMPANY_OWNED");
        lot("F006A","void-lot","REVERSED",50,0,"COMPANY_OWNED");
        lot("F006B","pending-only","PENDING_INSPECTION",100,0,"COMPANY_OWNED");
        lot("F007A","other-factory","AVAILABLE",777,0,"COMPANY_OWNED");
    }

    private void lot(String product, String number, String status, int quantity, int reserved, String ownership) {
        jdbc.update("""
                insert into finished_goods_batches(id,factory_id,product_type_id,product_name,batch_number,status,
                    produced_quantity,reserved_quantity,shipped_quantity,sample_consumed_quantity,ownership,owner_customer_id,
                    unit,unit_price,unit_cost,warehouse_id,version,created_at,updated_at)
                values (?,?,?,?,?,?,?,?,0,0,?,?,'kg',8765.43,4321.98,'WH',0,now(),now())
                """, number, product.substring(0,4), product, product, number, status, quantity, reserved, ownership,
                ownership.equals("CUSTOMER_OWNED") ? "owner" : null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false,true})
    void stockThroughMobileEntry(boolean stream) throws Exception {
        for (String scenario : List.of("warehouse_manager", "viewer", "production_manager", "finance_manager", "quality_manager", "factory_super_admin", "restricted")) {
            boolean restricted = scenario.equals("restricted");
            String role = restricted ? "viewer" : scenario;
            modules.deleteAll();
            if (restricted) modules.saveAndFlush(FactoryModuleConfig.builder().factoryId("F006").moduleCode("inventory")
                    .roleModuleOverride(Map.of("viewer", Map.of("inventory","none","sales","none","quality","none"))).build());
            setRole(role);
            String wire = call(stream, role);
            assertThat(wire).doesNotContain("other-factory");
            if (role.equals("quality_manager")) assertThat(wire).doesNotContain("Owner862","ownerCustomerId");
            if (restricted) {
                assertThat(wire).contains("NO_PERMISSION").doesNotContain("pending-only","overdrawn");
                continue;
            }
            boolean finance = Set.of("finance_manager", "factory_super_admin").contains(role);
            if (role.equals("production_manager")) assertThat(wire).doesNotContain("4321.98").contains("当前权限下不显示成本金额");
            else if (!finance) assertThat(wire).doesNotContain("8765.43","4321.98");
            else assertThat(wire).contains("8765.43","4321.98","Owner862");
            String frame = stream ? wire.lines().filter(l -> l.startsWith("data:") && l.contains("\"lots\""))
                    .findFirst().orElseThrow(() -> new AssertionError(wire)).substring(5) : wire;
            JsonNode root = json.readTree(frame);
            var lots = root.findValue("lots");
            assertThat(lots.size()).isEqualTo(3);
            assertThat(wire).doesNotContain("zero-lot", "void-lot", "lotsTruncated", "lotsCount");
            var screen = sales.getFinishedGoodsBatches("F006",1,200).getContent();
            for (FinishedGoodsBatch batch : screen) {
                if (Set.of("zero-lot", "void-lot").contains(batch.getBatchNumber())) continue;
                JsonNode row = find(lots,"batchNumber",batch.getBatchNumber());
                assertThat(row.get("availableQuantity").decimalValue()).isEqualByComparingTo(batch.getAvailableQuantity());
                if (!finance) {
                    if (!role.equals("production_manager")) assertThat(row.path("unitPrice").isNull()).isTrue();
                    assertThat(row.path("unitCost").isNull()).isTrue();
                }
            }
            assertThat(find(lots,"batchNumber","overdrawn").get("negative").asBoolean()).isTrue();
            var products = root.findValue("products");
            assertThat(products.toString()).doesNotContain("unitCost","unitPrice");
            var a = find(products,"productTypeId","F006A");
            assertThat(a.path("availableQuantity").asInt()).isEqualTo(5);
            assertThat(a.get("availableBatchCount").asInt()).isEqualTo(3);
            assertThat(a.at("/byOwnership/CUSTOMER_OWNED/availableQuantity").asInt()).isEqualTo(-3);
            assertThat(a.at("/byOwnership/COMPANY_OWNED/availableQuantity").asInt()).isEqualTo(8);
            var b = find(products,"productTypeId","F006B");
            assertThat(b.get("availableQuantity").asInt()).isZero();
            assertThat(b.get("availableBatchCount").asInt()).isZero();
            assertThat(b.get("heldQuantity").asInt()).isEqualTo(100);
            assertThat(b.get("heldBatchCount").asInt()).isOne();
            assertThat(root.findPath("formattedText").asText()).contains("可用 0 kg","待检或冻结 100 kg","质量管理");
        }
    }

    private void setRole(String role) {
        jdbc.update("delete from users where id=862");
        jdbc.update("insert into users(id,factory_id,username,password_hash,is_active,role_code,created_at,updated_at) values (862,'F006','stock-test',?,true,?,now(),now())", UUID.randomUUID().toString(), role);
    }

    @Test
    @Transactional
    void latestLotsOnlyButSummariesIncludeEveryPage() throws Exception {
        modules.deleteAll();
        setRole("viewer");
        for (int i = 1; i <= 201; i++) {
            lot("F006A", "bulk-" + i, "AVAILABLE", 2, 0, "COMPANY_OWNED");
            jdbc.update("update finished_goods_batches set created_at = now() + ? * interval '1 second' where id = ?",
                    i, "bulk-" + i);
            if (i == 47) {
                var exact = json.readTree(call(false, "viewer"));
                assertThat(exact.findValue("lots").size()).isEqualTo(50);
                assertThat(exact.findValue("lotsTruncated")).isNull();
                assertThat(exact.findValue("lotsCount")).isNull();
            }
        }
        lot("F006B", "empty-held", "FROZEN", 4, 4, "COMPANY_OWNED");
        jdbc.update("update finished_goods_batches set created_at = now() + interval '1 day' where id = 'empty-held'");
        var root = json.readTree(call(false, "viewer"));
        var lots = root.findValue("lots");
        assertThat(lots.size()).isEqualTo(50);
        for (int i = 0; i < 50; i++) {
            assertThat(lots.get(i).get("batchNumber").asText()).isEqualTo("bulk-" + (201 - i));
        }
        assertThat(root.findValue("lotsTruncated").asBoolean()).isTrue();
        assertThat(root.findValue("lotsCount").asInt()).isEqualTo(204);
        assertThat(root.findPath("formattedText").asText()).contains("仅列出最近", "50", "204");
        var products = root.findValue("products");
        var a = find(products, "productTypeId", "F006A");
        assertThat(a.get("availableQuantity").asInt()).isEqualTo(407);
        assertThat(a.get("availableBatchCount").asInt()).isEqualTo(204);
        assertThat(a.at("/byOwnership/CUSTOMER_OWNED/availableQuantity").asInt()).isEqualTo(-3);
        var b = find(products, "productTypeId", "F006B");
        assertThat(b.get("heldQuantity").asInt()).isEqualTo(100);
        assertThat(b.get("heldBatchCount").asInt()).isEqualTo(2);
    }

    private JsonNode find(JsonNode rows, String key, String id) {
        for (var row : rows) if (id.equals(row.path(key).asText())) return row;
        throw new AssertionError(id);
    }

    private String call(boolean stream, String role) throws Exception {
        return call(stream, role, false);
    }

    @Test
    @Transactional
    void revokedPurchasePriceHidesFinanceCostButKeepsSellingPriceAndQuantity() throws Exception {
        modules.deleteAll();
        setRole("finance_manager");
        String wire = call(false, "finance_manager", true);
        assertThat(wire).doesNotContain("4321.98").contains("当前权限下不显示成本金额", "8765.43");
        var lots = json.readTree(wire).findValue("lots");
        assertThat(lots.size()).isEqualTo(3);
        for (var lot : lots) {
            assertThat(lot.path("unitCost").isNull()).isTrue();
            assertThat(lot.path("availableQuantity").isNumber()).isTrue();
        }
    }

    private String call(boolean stream, String role, boolean revokePurchase) throws Exception {
        var permissions = new PermissionServiceImpl();
        setField(permissions,"factoryConfigRepo",modules);
        setField(permissions,"platformRepo",platform);
        if (revokePurchase) {
            var thresholds = org.mockito.Mockito.mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
            org.mockito.Mockito.when(thresholds.getString(org.mockito.Mockito.eq("F006"),
                    org.mockito.Mockito.eq(com.cretas.aims.service.canvas.ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW),
                    org.mockito.Mockito.any())).thenReturn("procurement_manager");
            setField(permissions, "thresholdResolver", thresholds);
            var user = users.findById(862L).orElseThrow();
            assertThat(permissions.hasPermission(user, "finance:read_write")).isTrue();
            assertThat(permissions.hasPermission(user, "procurement:purchase_price:view")).isFalse();
        }
        var guard = new ToolRbacGuard();
        var advice = new PriceFieldResponseAdvice();
        for (Object target : List.of(guard,advice)) {
            setField(target,"userRepository",users);
            setField(target,"permissionService",permissions);
        }
        var rbac = new ToolRbacEnforcer();
        setField(rbac,"rbacGuard",guard);
        var gate = new IntentPermissionGate();
        setField(gate,"rbacGuard",guard);
        var tool = new ReportFinishedGoodsStockTool();
        setField(tool,"objectMapper",json);
        setField(tool,"priceView",advice);
        setField(tool,"guard",guard);
        setField(tool,"sales",sales);
        setField(tool,"customers",customers);
        setField(tool,"scope",new BusinessRowScope(new DataScopeResolver(users,roles),jdbc));
        setField(tool,"prices",new PriceMaskResolver(null,users,permissions));
        var registry = new ToolRegistry();
        setField(registry,"toolExecutors",List.of(tool));
        registry.init();
        assertThat(registry.getExecutor(config.getToolName())).contains(tool);
        var formatter = new ResultFormatterServiceImpl();
        setField(formatter,"priceView",advice);
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE);
        try {
            h.actorOverride = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,862L,"F006",role);
            h.role = role;
            // Check the projection before AbstractTool and SSE independently mask fields.
            if (Set.of("warehouse_manager", "production_manager", "finance_manager").contains(role)) {
                var actor = h.actor();
                try (var identity = AuthenticatedActor.trustedAsyncScope(actor);
                     var price = advice.toolPriceDecision(actor).bind()) {
                    Map<String,Object> context = Map.of("factoryId","F006","userId",actor.id(),"userRole",role);
                    Map<String,Object> raw = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                            tool,"doExecute","F006",Map.of(),context);
                    var rawLots = json.valueToTree(raw).get("lots");
                    assertThat(rawLots.size()).isEqualTo(3);
                    for (var lot : rawLots) {
                        assertThat(lot.path("unitPrice").isNull()).as("unitPrice before serialization")
                                .isEqualTo(!Set.of("production_manager", "finance_manager").contains(role));
                        assertThat(lot.path("unitCost").isNull()).as("unitCost before serialization")
                                .isEqualTo(revokePurchase || !role.equals("finance_manager"));
                    }
                }
            }
            h.useRealDispatch();
            setField(h.toolDispatch,"toolRbacEnforcer",rbac);
            setField(h.toolDispatch,"toolPriceAdvice",advice);
            String question = "成品当前库存";
            h.recognizerAnswers(IntentMatchResult.builder().userInput(question).bestMatch(config)
                    .matchMethod(IntentMatchResult.MatchMethod.LLM).confidence(0.99)
                    .questionType(QuestionType.OPERATIONAL_COMMAND).build());
            var facade = h.facade();
            for (Object entry : List.of(h.orchestrator,h.sse)) {
                setField(entry,"intentPermissionGate",gate);
                setField(entry,"priceView",advice);
                setField(entry,"resultFormatterService",formatter);
                setField(entry,"toolRegistry",registry);
            }
            setField(h.sse,"toolRbacEnforcer",rbac);
            setField(h.toolDispatch,"toolRegistry",registry);
            var jwt = new JwtUtil();
            setField(jwt,"secret",UUID.randomUUID().toString() + UUID.randomUUID());
            setField(jwt,"expiration",60000L);
            var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                    h.recognizer,facade,null,null,null,jwt,h.configService)).build();
            var request = post("/api/mobile/F006/ai-intents/execute" + (stream ? "/stream" : ""))
                    .header("Authorization","Bearer " + jwt.generateToken(862L,"F006","stock-test",role))
                    .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,h.actor())
                    .contentType("application/json").content(json.writeValueAsBytes(Map.of("userInput",question)));
            var response = mvc.perform(request).andExpect(status().isOk()).andReturn();
            if (stream) {
                response.getAsyncResult(15000);
                response = mvc.perform(asyncDispatch(response)).andReturn();
            }
            assertThat(h.recognitionCalls()).isOne();
            return response.getResponse().getContentAsString(StandardCharsets.UTF_8);
        } finally {
            if (h.sse != null) h.sse.destroy();
        }
    }
}
