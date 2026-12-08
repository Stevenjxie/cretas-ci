package com.cretas.aims.repository;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderListTool;
import com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderPeriodSummaryTool;
import com.cretas.aims.dto.listsummary.ListSummaryRequest;
import com.cretas.aims.entity.inventory.PurchaseOrderItem;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.service.listsummary.impl.ListSummaryServiceImpl;
import com.cretas.aims.utils.SecurityUtils;
import org.springframework.test.util.ReflectionTestUtils;
import java.math.BigDecimal;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Supplier;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PostgreSQL proof for the list-page server-side search
 * ({@link SalesOrderRepository#searchListPage} / {@link PurchaseOrderRepository#searchListPage}).
 *
 * <p>Before: the web-admin sales / purchase order lists filtered keyword (and, for purchase, date) in the browser
 * on the current page only, so a record that lives on page 2 could never be found. Here the target record is the
 * oldest of 7 rows with page size 3, i.e. it is NOT on page 1 of the unfiltered list, yet the keyword search finds
 * it on page 1; another factory's row with the same keyword never shows up; totals follow the filter.
 */
@DataJpaTest(showSql = false, properties = {
        "spring.jpa.hibernate.ddl-auto=create", "spring.flyway.enabled=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class OrderListServerSearchPostgresRepositoryQueryValidationTest {

    private static final String FACTORY = "IT-OLS-PG";
    private static final String OTHER = "IT-OLS-PG-OTHER";
    private static final String SCHEMA = "ols_" + UUID.randomUUID().toString().replace("-", "");
    private static final PageRequest PAGE1 = PageRequest.of(0, 3);

    @Autowired private SalesOrderRepository sales;
    @Autowired private PurchaseOrderRepository purchases;
    @Autowired private EntityManager em;
    @Autowired private JdbcTemplate jdbc;

    @BeforeAll
    static void createIsolatedSchema() throws Exception {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(requiredEnv("CRETAS_WORKFLOW_PG_URL"));
        try (var connection = DriverManager.getConnection(url, requiredEnv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + SCHEMA + "\"");
        }
    }

    @AfterAll
    static void dropIsolatedSchema() throws Exception {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(requiredEnv("CRETAS_WORKFLOW_PG_URL"));
        try (var connection = DriverManager.getConnection(url, requiredEnv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS \"" + SCHEMA + "\" CASCADE");
        }
    }

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(requiredEnv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> requiredEnv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO \"" + SCHEMA + "\"");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @BeforeEach
    void seed() {
        PriceSensitiveContext.clear();
        // Drop the FKs Hibernate generated in this disposable schema: only the rows under test are seeded.
        jdbc.execute("""
                DO $$ DECLARE r record; BEGIN
                  FOR r IN SELECT c.conname, c.conrelid::regclass AS t FROM pg_constraint c
                           JOIN pg_namespace n ON n.oid = c.connamespace
                           WHERE c.contype = 'f' AND n.nspname = current_schema() LOOP
                    EXECUTE 'ALTER TABLE ' || r.t || ' DROP CONSTRAINT ' || quote_ident(r.conname);
                  END LOOP;
                END $$""");
        jdbc.update("DELETE FROM sales_orders");
        jdbc.update("DELETE FROM purchase_orders");
        jdbc.update("DELETE FROM customers");
        jdbc.update("DELETE FROM suppliers");

        customer("C-ALPHA", FACTORY, "阿尔法食品");
        customer("C-BETA", FACTORY, "贝塔超市");
        supplier("S-ALPHA", FACTORY, "阿尔法供应");
        supplier("S-BETA", FACTORY, "贝塔供应");

        // 6 recent rows + 1 target that is the OLDEST => never on page 1 (size 3) of the unfiltered list.
        for (int i = 1; i <= 6; i++) {
            sale("SO-PG-0" + i, FACTORY, "C-BETA", SalesOrderStatus.DRAFT, LocalDate.of(2026, 3, i), 7L);
            purchase("PO-PG-0" + i, FACTORY, "S-BETA", PurchaseOrderStatus.DRAFT, LocalDate.of(2026, 3, i), 7L);
        }
        sale("SO-PG-TARGET", FACTORY, "C-ALPHA", SalesOrderStatus.CONFIRMED, LocalDate.of(2026, 1, 5), 8L);
        purchase("PO-PG-TARGET", FACTORY, "S-ALPHA", PurchaseOrderStatus.APPROVED, LocalDate.of(2026, 1, 5), 8L);
        sale("SO-PG-PCT%X", FACTORY, "C-BETA", SalesOrderStatus.DRAFT, LocalDate.of(2026, 3, 20), 7L);
        // Another factory, same keyword.
        customer("C-OTHER", OTHER, "阿尔法食品");
        supplier("S-OTHER", OTHER, "阿尔法供应");
        sale("SO-PG-TARGET-OTHER", OTHER, "C-OTHER", SalesOrderStatus.CONFIRMED, LocalDate.of(2026, 1, 5), 8L);
        purchase("PO-PG-TARGET-OTHER", OTHER, "S-OTHER", PurchaseOrderStatus.APPROVED, LocalDate.of(2026, 1, 5), 8L);

        em.flush();
        // Make the targets the oldest rows by creation time (lists sort createdAt DESC).
        jdbc.update("UPDATE sales_orders SET created_at = TIMESTAMP '2020-01-01 00:00:00' WHERE id = 'SO-PG-TARGET'");
        jdbc.update("UPDATE purchase_orders SET created_at = TIMESTAMP '2020-01-01 00:00:00' WHERE id = 'PO-PG-TARGET'");
        em.clear();
    }

    @AfterEach
    void clearPriceContext() {
        PriceSensitiveContext.clear();
    }

    // ---------------- sales ----------------

    @Test
    void salesTargetIsNotOnPageOneButKeywordFindsItThere() {
        Page<SalesOrder> plain = sales.searchListPage(FACTORY, null, null, null, null, null, PAGE1);
        assertThat(plain.getTotalElements()).isEqualTo(8);
        assertThat(plain.getContent()).extracting(SalesOrder::getId).doesNotContain("SO-PG-TARGET");

        Page<SalesOrder> byNumber = sales.searchListPage(FACTORY, null, null, "target", null, null, PAGE1);
        assertThat(byNumber.getContent()).extracting(SalesOrder::getId).containsExactly("SO-PG-TARGET");
        assertThat(byNumber.getTotalElements()).isEqualTo(1);
    }

    @Test
    void salesKeywordMatchesCustomerNameAndNeverOtherFactory() {
        Page<SalesOrder> page = sales.searchListPage(FACTORY, null, null, "阿尔法", null, null, PAGE1);
        assertThat(page.getContent()).extracting(SalesOrder::getId).containsExactly("SO-PG-TARGET");
        assertThat(page.getContent()).extracting(SalesOrder::getFactoryId).containsOnly(FACTORY);
        assertThat(sales.searchListPage(OTHER, null, null, "阿尔法", null, null, PAGE1).getContent())
                .extracting(SalesOrder::getId).containsExactly("SO-PG-TARGET-OTHER");
    }

    @Test
    void salesLikeWildcardsAreLiteral() {
        // service layer escapes % _ \ ; the repository contract is "escapedKeyword" with ESCAPE '\'
        Page<SalesOrder> percent = sales.searchListPage(FACTORY, null, null, "PCT\\%", null, null, PAGE1);
        assertThat(percent.getContent()).extracting(SalesOrder::getId).containsExactly("SO-PG-PCT%X");
        assertThat(sales.searchListPage(FACTORY, null, null, "SO-PG-0\\_", null, null, PAGE1).getTotalElements())
                .isZero();
    }

    @Test
    void salesDateStatusAndScopeCombineBeforePaging() {
        assertThat(sales.searchListPage(FACTORY, null, null, null,
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 31), PAGE1).getContent())
                .extracting(SalesOrder::getId).containsExactly("SO-PG-TARGET");
        assertThat(sales.searchListPage(FACTORY, null, SalesOrderStatus.CONFIRMED, null, null, null, PAGE1)
                .getTotalElements()).isEqualTo(1);
        assertThat(sales.searchListPage(FACTORY, List.of(8L), null, null, null, null, PAGE1).getContent())
                .extracting(SalesOrder::getId).containsExactly("SO-PG-TARGET");
        assertThat(sales.searchListPage(FACTORY, List.of(), null, null, null, null, PAGE1).getTotalElements())
                .isZero();
    }

    // ---------------- purchase ----------------

    @Test
    void purchaseTargetIsNotOnPageOneButKeywordFindsItThere() {
        Page<PurchaseOrder> plain = purchases.searchListPage(FACTORY, null, null, null, null, null, PAGE1);
        assertThat(plain.getTotalElements()).isEqualTo(7);
        assertThat(plain.getContent()).extracting(PurchaseOrder::getId).doesNotContain("PO-PG-TARGET");

        Page<PurchaseOrder> byNumber = purchases.searchListPage(FACTORY, null, null, "target", null, null, PAGE1);
        assertThat(byNumber.getContent()).extracting(PurchaseOrder::getId).containsExactly("PO-PG-TARGET");
        assertThat(byNumber.getTotalElements()).isEqualTo(1);
    }

    @Test
    void purchaseKeywordMatchesSupplierNameAndNeverOtherFactory() {
        Page<PurchaseOrder> page = purchases.searchListPage(FACTORY, null, null, "阿尔法", null, null, PAGE1);
        assertThat(page.getContent()).extracting(PurchaseOrder::getId).containsExactly("PO-PG-TARGET");
        assertThat(page.getContent()).extracting(PurchaseOrder::getFactoryId).containsOnly(FACTORY);
        assertThat(purchases.searchListPage(OTHER, null, null, "阿尔法", null, null, PAGE1).getContent())
                .extracting(PurchaseOrder::getId).containsExactly("PO-PG-TARGET-OTHER");
    }

    @Test
    void purchaseDateStatusAndOwnersCombineBeforePaging() {
        Page<PurchaseOrder> byDate = purchases.searchListPage(FACTORY, null, null, null,
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 31), PAGE1);
        assertThat(byDate.getContent()).extracting(PurchaseOrder::getId).containsExactly("PO-PG-TARGET");
        assertThat(byDate.getTotalElements()).isEqualTo(1);

        // open-ended bounds
        assertThat(purchases.searchListPage(FACTORY, null, null, null, LocalDate.of(2026, 3, 1), null, PAGE1)
                .getTotalElements()).isEqualTo(6);
        assertThat(purchases.searchListPage(FACTORY, null, null, null, null, LocalDate.of(2026, 1, 31), PAGE1)
                .getTotalElements()).isEqualTo(1);

        assertThat(purchases.searchListPage(FACTORY, null, PurchaseOrderStatus.APPROVED, null, null, null, PAGE1)
                .getTotalElements()).isEqualTo(1);
        assertThat(purchases.searchListPage(FACTORY, List.of(8L), null, null, null, null, PAGE1).getContent())
                .extracting(PurchaseOrder::getId).containsExactly("PO-PG-TARGET");
        assertThat(purchases.searchListPage(FACTORY, List.of(), null, null, null, null, PAGE1).getTotalElements())
                .isZero();
    }


    @Test
    void purchaseChatWindowMatchesTheLedgerAcrossPagesAndScopes() throws Exception {
        jdbc.update("DELETE FROM purchase_orders");
        LocalDate from = LocalDate.of(2026, 11, 1);
        LocalDate to = LocalDate.of(2026, 11, 30);
        for (int i = 1; i <= 15; i++) {
            PurchaseOrderStatus status = switch (i) {
                case 1 -> PurchaseOrderStatus.DRAFT;
                case 14 -> PurchaseOrderStatus.PENDING_FINANCE_REVIEW;
                case 15 -> PurchaseOrderStatus.CANCELLED;
                default -> PurchaseOrderStatus.COMPLETED;
            };
            LocalDate day = i == 1 ? from : i >= 14 ? to : from.plusDays(i);
            purchase("B413-%02d".formatted(i), FACTORY, "S-ALPHA", status, day, i <= 8 ? 7L : 8L);
        }
        for (int i = 0; i < 88; i++) {
            LocalDate day = i % 2 == 0 ? from.minusDays(1) : to.plusDays(1);
            purchase("B413-OUT-" + i, FACTORY, "S-ALPHA", PurchaseOrderStatus.COMPLETED, day, 7L);
        }
        purchase("B413-DELETED", FACTORY, "S-ALPHA", PurchaseOrderStatus.COMPLETED, from, 7L);
        purchase("B413-OTHER", OTHER, "S-OTHER", PurchaseOrderStatus.COMPLETED, to, 7L);
        em.flush();
        jdbc.update("UPDATE purchase_orders SET created_at = TIMESTAMP '2020-01-01', total_amount = 10.10");
        jdbc.update("UPDATE purchase_orders SET deleted_at = NOW() WHERE id = 'B413-DELETED'");
        em.clear();

        var scopeResolver = mock(DataScopeResolver.class);
        var service = new com.cretas.aims.service.inventory.impl.PurchaseServiceImpl(
                purchases, null, null, null, null, null, null, null, null, null);
        var ledger = new com.cretas.aims.service.listsummary.impl.ListSummaryServiceImpl(null, scopeResolver);
        ReflectionTestUtils.setField(ledger, "em", em);
        assertThat(service.getPurchaseOrders(FACTORY, 1, 5).getTotalElements()).isEqualTo(103);
        var first = service.searchPurchaseOrdersForChat(FACTORY, null, from, to, null, false, 1, 5);
        var last = service.searchPurchaseOrdersForChat(FACTORY, null, from, to, null, false, 3, 5);
        assertThat(first.getTotalElements()).isEqualTo(15);
        assertThat(first.getContent()).extracting(PurchaseOrder::getId)
                .containsExactly("B413-15", "B413-14", "B413-13", "B413-12", "B413-11");
        assertThat(last.getContent()).extracting(PurchaseOrder::getId)
                .containsExactly("B413-05", "B413-04", "B413-03", "B413-02", "B413-01");
        assertThat(first.getContent().getFirst().getSupplierName()).isEqualTo("阿尔法供应");
        assertThat(service.searchPurchaseOrdersForChat(FACTORY, PurchaseOrderStatus.CANCELLED, from, to, null, false, 1, 5)
                .getTotalElements()).isEqualTo(1);

        var totals = ledger.summarizePurchaseOrders(FACTORY, from, to, null, false, true);
        assertThat(totals.count()).isEqualTo(15);
        assertThat(totals.totalAmount()).isEqualByComparingTo("151.50");
        var footer = ledger.computeSummary(FACTORY, "purchaseOrder", new com.cretas.aims.dto.listsummary.ListSummaryRequest(
                java.util.Map.of(), null, from, to));
        assertThat((BigDecimal) footer.getStats().get(1).getValue()).isEqualByComparingTo(totals.totalAmount());

        var scope = DataScopeContext.builder().factoryId(FACTORY).userId(8L).roleCode("viewer").scope(DataScope.SELF).build();
        when(scopeResolver.resolve(8L)).thenReturn(scope);
        when(scopeResolver.resolveCreatedByChain(scope)).thenReturn(List.of(8L));
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 8L, FACTORY, "procurement_manager");
        // The same worker identity binding used by SSE, with no Servlet request.
        try (var identity = AuthenticatedActor.trustedAsyncScope(actor);
             var userId = SecurityUtils.trustedUserIdScope(actor.id())) {
            var rowPolicy = new BusinessRowScope(scopeResolver, jdbc);
            var access = rowPolicy.recordAccessForExecution(FACTORY, actor.id(), actor.role());
            assertThat(access.role()).isEqualTo("viewer");
            var owners = access.creatorIds();
            assertThat(owners).containsExactly(8L);
            boolean exclude = !PermissionServiceImpl.canViewFinanceReview(access.role());
            var own = service.searchPurchaseOrdersForChat(FACTORY, null, from, to, owners, exclude, 1, 10);
            assertThat(own.getTotalElements()).isEqualTo(6);
            assertThat(own.getContent()).allSatisfy(order -> {
                assertThat(order.getCreatedBy()).isEqualTo(8L);
                assertThat(order.getStatus()).isNotEqualTo(PurchaseOrderStatus.PENDING_FINANCE_REVIEW);
            });
            assertThat(service.searchPurchaseOrdersForChat(FACTORY, null, null, null, owners, false, 1, 10)
                    .getTotalElements()).isEqualTo(7);
            var scopedTotals = ledger.summarizePurchaseOrders(FACTORY, from, to, owners, true, true);
            assertThat(scopedTotals.count()).isEqualTo(6);
            assertThat(scopedTotals.totalAmount()).isEqualByComparingTo("60.60");
            var hidden = ledger.summarizePurchaseOrders(FACTORY, from, to, owners, true, false);
            assertThat(hidden.count()).isEqualTo(6);
            assertThat(hidden.totalAmount()).isNull();

            var mapper = new ObjectMapper().findAndRegisterModules()
                    .registerModule(new com.cretas.aims.config.PriceSensitiveJacksonConfig().priceSensitiveJacksonModule())
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
            var list = new PurchaseOrderListTool();
            ReflectionTestUtils.setField(list, "rowScope", rowPolicy);
            ReflectionTestUtils.setField(list, "purchaseService", service);
            ReflectionTestUtils.setField(list, "objectMapper", mapper);
            var summary = new PurchaseOrderPeriodSummaryTool(ledger, rowPolicy);
            ReflectionTestUtils.setField(summary, "objectMapper", mapper);
            var context = Map.<String, Object>of("factoryId", FACTORY, "userId", actor.id(), "userRole", actor.role());
            var withoutDates = mapper.readTree(list.execute(ToolCall.of("b413-list", list.getToolName(), "{}"), context));
            assertThat(withoutDates.at("/data/totalElements").asInt()).isEqualTo(7);
            assertThat(withoutDates.toString()).contains("B413-14").doesNotContain("B413-01", "B413-OTHER");
            assertThat(withoutDates.at("/data/content/0/totalAmount").isMissingNode()).isTrue();
            var forbidden = mapper.readTree(list.execute(ToolCall.of("b413-pending", list.getToolName(),
                    "{\"status\":\"PENDING_FINANCE_REVIEW\"}"), context));
            assertThat(forbidden.path("success").asBoolean()).isFalse();
            assertThat(forbidden.toString()).contains("无权查看待财审采购单");
            var summaryResult = mapper.readTree(summary.execute(ToolCall.of("b413-sum", summary.getToolName(),
                    "{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\"}"), context));
            assertThat(summaryResult.at("/data/totalElements").asInt()).isEqualTo(7);
            assertThat(summaryResult.at("/data/appliedTimeRange/from").asText()).isEqualTo("2026-11-01");
            assertThat(summaryResult.at("/data/orderAmount").isMissingNode()).isTrue();
        }
    }

    @Test
    void purchasePeriodSummaryMatchesLedgerForTheSameViewerIncludingPendingFinance() throws Exception {
        jdbc.update("DELETE FROM purchase_orders");
        LocalDate from = LocalDate.of(2026, 11, 1);
        LocalDate to = LocalDate.of(2026, 11, 30);
        var item = new PurchaseOrderItem();
        item.setQuantity(new BigDecimal("3"));
        item.setQuantityToPriceFactor(new BigDecimal("2.5"));
        item.setUnitPrice(new BigDecimal("7.40"));
        BigDecimal pendingAmount = item.getLineAmount();
        assertThat(pendingAmount).isEqualByComparingTo("55.50");

        purchase("RED-PENDING", FACTORY, "S-ALPHA", PurchaseOrderStatus.PENDING_FINANCE_REVIEW, to, 7L);
        purchase("RED-DRAFT", FACTORY, "S-ALPHA", PurchaseOrderStatus.DRAFT, from, 7L);
        purchase("RED-CANCELLED", FACTORY, "S-ALPHA", PurchaseOrderStatus.CANCELLED, from.plusDays(1), 7L);
        em.flush();
        jdbc.update("UPDATE purchase_orders SET total_amount=? WHERE id='RED-PENDING'", pendingAmount);
        jdbc.update("UPDATE purchase_orders SET total_amount=12.25 WHERE id='RED-DRAFT'");
        jdbc.update("UPDATE purchase_orders SET total_amount=1.05 WHERE id='RED-CANCELLED'");
        em.clear();

        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, FACTORY, "viewer");
        assertThat(PermissionServiceImpl.canViewFinanceReview(actor.role())).isFalse();
        var scope = DataScopeContext.builder().factoryId(FACTORY).userId(actor.id())
                .roleCode(actor.role()).scope(DataScope.SELF).build();
        var resolver = mock(DataScopeResolver.class);
        when(resolver.resolve(actor.id())).thenReturn(scope);
        when(resolver.resolveCreatedByChain(scope)).thenReturn(List.of(actor.id()));
        var ledger = new ListSummaryServiceImpl(null, resolver);
        ReflectionTestUtils.setField(ledger, "em", em);
        var summary = new PurchaseOrderPeriodSummaryTool(ledger, new BusinessRowScope(resolver, jdbc));
        var mapper = new ObjectMapper().findAndRegisterModules();
        var priceView = mock(PriceFieldResponseAdvice.class);
        var showPrices = new AtomicBoolean(true);
        when(priceView.showsSpec(actor.id(), PriceSensitive.PURCHASE_PRICE)).thenAnswer(call -> showPrices.get());
        when(priceView.toolPriceVisibility(actor.id(), summary.getToolName()))
                .thenReturn(spec -> showPrices.get());
        ReflectionTestUtils.setField(summary, "objectMapper", mapper);
        ReflectionTestUtils.setField(summary, "priceView", priceView);
        var context = Map.<String, Object>of("factoryId", FACTORY, "userId", actor.id(), "userRole", actor.role());
        String dates = mapper.writeValueAsString(Map.of("startDate", from.toString(), "endDate", to.toString()));

        DataScopeContext.push(scope);
        try (var identity = AuthenticatedActor.trustedAsyncScope(actor)) {
            var footer = ledger.computeSummary(FACTORY, "purchaseOrder", new ListSummaryRequest(Map.of(), null, from, to));
            long ledgerCount = ((Number) footer.getStats().get(0).getValue()).longValue();
            var ledgerAmount = (BigDecimal) footer.getStats().get(1).getValue();
            assertThat(ledgerCount).isEqualTo(3);
            assertThat(ledgerAmount).isEqualByComparingTo("68.80");
            var excludingPending = ledger.summarizePurchaseOrders(FACTORY, from, to, List.of(actor.id()), true, true);
            assertThat(excludingPending.count()).isEqualTo(2);
            assertThat(excludingPending.totalAmount()).isEqualByComparingTo("13.30");

            var visible = mapper.readTree(summary.execute(ToolCall.of("priced", summary.getToolName(), dates), context));
            assertThat(visible.path("success").asBoolean()).as(visible.toString()).isTrue();
            assertThat(visible.at("/data/totalElements").asLong()).isEqualTo(ledgerCount);
            assertThat(visible.at("/data/orderAmount/totalAmount").decimalValue()).isEqualByComparingTo(ledgerAmount);

            showPrices.set(false);
            var masked = mapper.readTree(summary.execute(ToolCall.of("count-only", summary.getToolName(), dates), context));
            assertThat(masked.path("success").asBoolean()).as(masked.toString()).isTrue();
            assertThat(masked.at("/data/totalElements").asLong()).isEqualTo(ledgerCount);
            assertThat(masked.at("/data/orderAmount").isMissingNode()).isTrue();
        } finally {
            DataScopeContext.pop();
        }
    }

    @Test
    void unboundedPurchaseChatKeepsBothLegacyPagesDespiteDifferentOrderDates() {
        jdbc.update("DELETE FROM purchase_orders");
        purchase("A-NEW-RECORD", FACTORY, "S-ALPHA", PurchaseOrderStatus.COMPLETED, LocalDate.of(2026, 10, 1), 7L);
        purchase("B-RECENT-ORDER", FACTORY, "S-ALPHA", PurchaseOrderStatus.COMPLETED, LocalDate.of(2026, 11, 1), 7L);
        em.flush();
        jdbc.update("UPDATE purchase_orders SET created_at = TIMESTAMP '2026-11-20' WHERE id = 'A-NEW-RECORD'");
        jdbc.update("UPDATE purchase_orders SET created_at = TIMESTAMP '2026-11-02' WHERE id = 'B-RECENT-ORDER'");
        em.clear();
        var service = new com.cretas.aims.service.inventory.impl.PurchaseServiceImpl(
                purchases, null, null, null, null, null, null, null, null, null);
        for (int page = 1; page <= 2; page++) {
            String expected = page == 1 ? "A-NEW-RECORD" : "B-RECENT-ORDER";
            var legacy = service.getPurchaseOrders(FACTORY, page, 1);
            var chat = service.searchPurchaseOrdersForChat(FACTORY, null, null, null, List.of(7L), false, page, 1);
            assertThat(legacy.getContent()).extracting(PurchaseOrder::getId).containsExactly(expected);
            assertThat(chat.getContent()).extracting(PurchaseOrder::getId).containsExactly(expected);
            assertThat(chat.getTotalElements()).isEqualTo(legacy.getTotalElements()).isEqualTo(2);
        }
        assertThat(service.searchPurchaseOrdersForChat(FACTORY, null, LocalDate.of(2026, 10, 1),
                LocalDate.of(2026, 11, 30), List.of(7L), false, 1, 1).getContent())
                .extracting(PurchaseOrder::getId).containsExactly("B-RECENT-ORDER");
    }

    // ---------------- seed helpers ----------------

    private void customer(String id, String factoryId, String name) {
        Customer c = new Customer();
        c.setId(id);
        c.setFactoryId(factoryId);
        c.setCode(id);
        c.setCustomerCode(id);
        c.setName(name);
        c.setCreatedBy(1L);
        em.persist(c);
    }

    private void supplier(String id, String factoryId, String name) {
        Supplier s = new Supplier();
        s.setId(id);
        s.setFactoryId(factoryId);
        s.setCode(id);
        s.setSupplierCode(id);
        s.setName(name);
        s.setCreatedBy(1L);
        em.persist(s);
    }

    private void sale(String number, String factoryId, String customerId, SalesOrderStatus status,
                      LocalDate orderDate, long createdBy) {
        SalesOrder o = new SalesOrder();
        o.setId(number);
        o.setFactoryId(factoryId);
        o.setOrderNumber(number);
        o.setCustomerId(customerId);
        o.setOrderDate(orderDate);
        o.setStatus(status);
        o.setCreatedBy(createdBy);
        em.persist(o);
    }

    private void purchase(String number, String factoryId, String supplierId, PurchaseOrderStatus status,
                          LocalDate orderDate, long createdBy) {
        PurchaseOrder o = new PurchaseOrder();
        o.setId(number);
        o.setFactoryId(factoryId);
        o.setOrderNumber(number);
        o.setSupplierId(supplierId);
        o.setOrderDate(orderDate);
        o.setStatus(status);
        o.setCreatedBy(createdBy);
        em.persist(o);
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " must be set when PostgreSQL verification is enabled");
        }
        return value;
    }
}
