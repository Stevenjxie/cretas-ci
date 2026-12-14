package com.cretas.aims.controller.finance;

import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.impl.workdesk.BalanceSheetQueryTool;
import com.cretas.aims.ai.tool.impl.workdesk.CashflowStatementQueryTool;
import com.cretas.aims.ai.tool.impl.workdesk.IncomeStatementQueryTool;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.ModuleEnabledInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.cretas.aims.config.RequireRoleInterceptor;
import com.cretas.aims.controller.CanvasThresholdsController;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.finance.MonthCloseReconciliationDTO;
import com.cretas.aims.dto.finance.MonthCloseResultDTO;
import com.cretas.aims.dto.finance.SubjectAggregateRow;
import com.cretas.aims.dto.finance.report.BalanceSheetDTO;
import com.cretas.aims.dto.finance.report.CashFlowDTO;
import com.cretas.aims.dto.finance.report.IncomeStatementDTO;
import com.cretas.aims.dto.finance.report.ShipmentSkuMarginDTO;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.entity.finance.AccountingPeriod;
import com.cretas.aims.entity.finance.Voucher;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.permission.PlatformRolePermission;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.AccountRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.VoucherEntryRepository;
import com.cretas.aims.repository.VoucherRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.finance.VoucherExportRecordRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.DataScopeRouteInterceptor;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.UserModuleAccessService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.impl.ThresholdResolverServiceImpl;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.finance.BalanceSheetService;
import com.cretas.aims.service.finance.CashFlowService;
import com.cretas.aims.service.finance.IncomeStatementService;
import com.cretas.aims.service.finance.MonthCloseService;
import com.cretas.aims.service.finance.ShipmentSkuMarginService;
import com.cretas.aims.service.finance.StatementAmountAccess;
import com.cretas.aims.service.finance.VoucherReportScope;
import com.cretas.aims.service.finance.impl.VoucherExportServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class StatementAmountAccessContractTest {
    private static final String FACTORY = "LOCAL-B161";
    private static final String OTHER_FACTORY = "LOCAL-OTHER";
    private static final String CASHIER = "cashier";
    private static final String MANAGER = "finance_manager";
    private static final String DIRECTOR = "factory_super_admin";
    private static final String PLATFORM = "platform_admin";
    private static final String PLATFORM_VIEW = "platformFactoryView";
    private static final String BALANCE = "/finance/report/balance-sheet";
    private static final String CASH = "/finance/report/cash-flow";
    private static final String INCOME = "/finance/report/income-statement";
    private static final String SHIPMENT_MARGIN = "/finance/report/shipment-sku-margin";
    private static final String ACCESS = "/finance/report/statement-amount-access";
    private static final String THRESHOLDS = "/canvas-thresholds";
    private static final String SALES_ITEM = "/finance/test-only-order-item";
    private static final String THRESHOLD_KEY = ThresholdKeys.FINANCE_PERMISSION_STATEMENT_AMOUNT_VIEW;
    private static final String DENIED = "没有查看报表金额的权限";
    private static final String RECONCILIATION_SUMMARY =
            "对账结论=PASS; [✓]利润表数据: 本月营业收入 842.37, 净利润 706.85; [✓]子账对账: 应收 123.45; ";
    private static final BigDecimal AMOUNT = new BigDecimal("842.37");

    private final UserRepository users = mock(UserRepository.class);
    private final JwtUtil jwt = new JwtUtil();
    private final Map<String, User> actors = new HashMap<>();
    private final Map<String, String> tokens = new HashMap<>();
    private final PermissionServiceImpl permissions = new PermissionServiceImpl();
    private final BalanceSheetService balance = spy(new BalanceSheetService(null, null, null, null));
    private final CashFlowService cash = spy(new CashFlowService(null, null, null));
    private final IncomeStatementService income = mock(IncomeStatementService.class);
    private final VoucherRepository vouchers = mock(VoucherRepository.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .registerModule(new PriceSensitiveJacksonConfig().priceSensitiveJacksonModule());
    private final PriceFieldResponseAdvice priceAdvice = new PriceFieldResponseAdvice();
    private final DataScopeResolver scopeResolver = mock(DataScopeResolver.class);

    private record Report(String json, String excel, JsonNode original, List<String> hiddenFields,
                          AbstractBusinessTool tool, String sampleAmount) {}
    private List<Report> reports;
    private ShipmentSkuMarginDTO shipmentMargin;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        ReflectionTestUtils.setField(jwt, "secret", UUID.randomUUID().toString());
        ReflectionTestUtils.setField(jwt, "expiration", 60_000L);
        actor(CASHIER, 1L);
        actor(MANAGER, 2L);
        actor(DIRECTOR, 4L);
        tokens.put(PLATFORM, jwt.generatePlatformToken(3L, PLATFORM, PLATFORM));
        tokens.put(PLATFORM_VIEW, jwt.generatePlatformFactoryViewToken(3L, PLATFORM, PLATFORM, FACTORY));

        PlatformRolePermissionRepository configured = mock(PlatformRolePermissionRepository.class);
        PlatformRolePermission finance = new PlatformRolePermission();
        finance.setPermissionLevel("rw");
        for (String role : List.of(CASHIER, MANAGER, "dispatcher", "department_admin")) {
            when(configured.findByRoleCodeAndModuleCodeAndDeletedAtIsNull(role, "finance"))
                    .thenReturn(Optional.of(finance));
        }
        var thresholds = thresholdRepository();
        var resolver = new ThresholdResolverServiceImpl(thresholds);
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", mock(FactoryModuleConfigRepository.class));
        ReflectionTestUtils.setField(permissions, "platformRepo", configured);
        ReflectionTestUtils.setField(permissions, "thresholdResolver", resolver);
        var amountAccess = new StatementAmountAccess(permissions, users);

        var balanceDto = BalanceSheetDTO.builder().factoryId(FACTORY).year(2026).month(10)
                .periodStatus(AccountingPeriod.Status.CLOSED).generatedAt("2026-11-01T01:00:00")
                .pendingDraftVoucherCount(3L).balanceCheck(true)
                .assets(List.of(line("1002", "842.37"))).liabilities(List.of(line("2001", "120.05")))
                .equity(List.of(line("4001", "722.32"))).totalAssets(AMOUNT)
                .totalLiabilities(decimal("120.05")).totalEquity(decimal("722.32"))
                .totalLiabilitiesAndEquity(AMOUNT).build();
        var cashDto = CashFlowDTO.builder().factoryId(FACTORY).startYear(2026).startMonth(10)
                .endYear(2026).endMonth(10).generatedAt("2026-11-01T01:00:00").pendingDraftVoucherCount(3L)
                .operatingNetCashFlow(AMOUNT).investingNetCashFlow(decimal("-120.05"))
                .financingNetCashFlow(decimal("100.05")).netIncreaseInCash(decimal("822.37"))
                .beginningCash(decimal("20.00")).endingCash(AMOUNT)
                .operatingActivities(List.of(activity("5001", "900.00", "57.63", "842.37")))
                .investingActivities(List.of(activity("1501", "0", "120.05", "-120.05")))
                .financingActivities(List.of(activity("2001", "121.11", "21.06", "100.05"))).build();
        var incomeDto = IncomeStatementDTO.builder().factoryId(FACTORY).startYear(2026).startMonth(10)
                .endYear(2026).endMonth(10).generatedAt("2026-11-01T01:00:00").pendingDraftVoucherCount(3L)
                .costDataAvailable(true).grossMarginStatus(IncomeStatementDTO.GrossMarginStatus.CALCULABLE)
                .grossMarginStatusMessage("calculable").revenues(List.of(line("5001", "842.37")))
                .costs(List.of(line("5301", "101.25"))).expenses(List.of(line("6601", "19.15")))
                .totalRevenue(AMOUNT).totalCost(decimal("101.25")).grossProfit(decimal("741.12"))
                .totalExpense(decimal("19.15")).operatingProfit(decimal("721.97"))
                .incomeTax(decimal("15.12")).netProfit(decimal("706.85")).build();
        VoucherReportScope.applyMetadata(balanceDto, false);
        VoucherReportScope.applyMetadata(cashDto, false);
        VoucherReportScope.applyMetadata(incomeDto, false);
        doReturn(balanceDto).when(balance).generate(FACTORY, 2026, 10, null);
        doReturn(cashDto).when(cash).generate(FACTORY, 2026, 10, 2026, 10, null);
        when(income.generate(FACTORY, 2026, 10, 2026, 10, null)).thenReturn(incomeDto);
        when(income.generate(FACTORY, 2026, 10, 2026, 10)).thenReturn(incomeDto);

        var batch = ShipmentSkuMarginDTO.BatchSource.builder().batchNumber("B001").unit("盒")
                .quantity(decimal("3")).unitCost(decimal("2.51")).rawCost(decimal("7.53")).cost(decimal("7.53")).build();
        var source = ShipmentSkuMarginDTO.SourceLine.builder().shipmentLineId(17L).deliveryNumber("SHIP001")
                .deliveryDate("2026-10-16").quantity(decimal("3")).unit("盒").revenue(decimal("15.81"))
                .rawCost(decimal("7.53")).cost(decimal("7.53")).batches(List.of(batch)).build();
        var row = ShipmentSkuMarginDTO.Row.builder().productTypeId("SKU001").productName("示例商品").unit("盒")
                .quantity(decimal("3")).shipmentLineCount(1).batchCount(1).sources(List.of(source))
                .revenue(decimal("15.81")).rawCost(decimal("7.53")).cost(decimal("7.53"))
                .grossProfit(decimal("8.28")).marginRate(decimal("52.37")).build();
        shipmentMargin = ShipmentSkuMarginDTO.builder().periodStart(LocalDate.of(2026, 10, 1))
                .periodEnd(LocalDate.of(2026, 10, 31)).rows(List.of(row)).totalRevenue(decimal("15.81"))
                .totalCost(decimal("7.53")).grossProfit(decimal("8.28")).marginRate(decimal("52.37"))
                .roundingAdjustment(decimal("0.01")).reconciliationReturnedRevenue(decimal("3.20"))
                .reconciliationReturnedCost(decimal("1.51")).reconciliationNetRevenue(decimal("12.61"))
                .reconciliationNetCost(decimal("6.02")).reconciliationNetGrossProfit(decimal("6.59"))
                .reconciliationStatus("MISMATCH").reconciliationMessage("实际出货与同期间已过账利润表存在差异")
                .financialStatement(incomeDto).build();
        var shipmentMargins = mock(ShipmentSkuMarginService.class);
        byte[] shipmentFixture = mapper.writeValueAsBytes(shipmentMargin);
        when(shipmentMargins.generate(FACTORY, shipmentMargin.getPeriodStart(), shipmentMargin.getPeriodEnd()))
                .thenAnswer(call -> mapper.readValue(shipmentFixture, ShipmentSkuMarginDTO.class));

        VoucherEntryRepository entries = mock(VoucherEntryRepository.class);
        when(entries.aggregateBySubjectExcludingDraftAndClosing(eq(FACTORY), any(), any()))
                .thenReturn(List.of(SubjectAggregateRow.builder().subjectCode("5001").subjectName("Local revenue")
                        .totalDebit(BigDecimal.ZERO).totalCredit(AMOUNT).build()));
        var exports = new VoucherExportServiceImpl(vouchers, entries,
                mock(AccountRepository.class), null, null, mock(VoucherExportRecordRepository.class),
                null, null, null, null, null, null, null, null, null, null);

        JwtAuthInterceptor auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        ReflectionTestUtils.setField(auth, "userRepository", users);
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(priceAdvice, "permissionService", permissions);
        ReflectionTestUtils.setField(priceAdvice, "userRepository", users);
        ReflectionTestUtils.setField(priceAdvice, "objectMapper", mapper);
        for (User actor : actors.values()) {
            when(scopeResolver.resolve(actor.getId())).thenReturn(DataScopeContext.builder().userId(actor.getId())
                    .factoryId(FACTORY).roleCode(actor.getRoleCode()).scope(DataScope.ALL).build());
        }
        var scopeJdbc = mock(JdbcTemplate.class);
        when(scopeJdbc.queryForObject(anyString(), eq(Long.class), eq(FACTORY), eq(MANAGER))).thenReturn(1L);
        var rowScope = new BusinessRowScope(scopeResolver, scopeJdbc);
        var financeReports = new FinanceReportController(balance, income, cash, shipmentMargins);
        var voucherExports = new VoucherExportController(exports);
        var voucherReads = new VoucherController(null, vouchers, entries);
        for (Object controller : List.of(financeReports, voucherExports, voucherReads)) {
            ReflectionTestUtils.setField(controller, "businessRowScope", rowScope);
        }
        ReflectionTestUtils.setField(financeReports, "statementAmountAccess", amountAccess);
        ReflectionTestUtils.setField(voucherExports, "statementAmountAccess", amountAccess);
        var period = AccountingPeriod.builder().id("local-period").factoryId(FACTORY).year(2026).month(10)
                .status(AccountingPeriod.Status.CLOSED).totalRevenueSnapshot(AMOUNT).netProfitSnapshot(decimal("706.85"))
                .reconciliationSummary(RECONCILIATION_SUMMARY)
                .incomeStatementSnapshot(mapper.writeValueAsString(incomeDto)).build();
        var periods = mock(AccountingPeriodService.class);
        when(periods.listByFactory(FACTORY)).thenReturn(List.of(period));
        when(periods.findPeriod(FACTORY, 2026, 10)).thenReturn(Optional.of(period));
        when(periods.getStatus(FACTORY, 2026, 10)).thenReturn(AccountingPeriod.Status.CLOSED);
        var monthClose = mock(MonthCloseService.class);
        when(monthClose.previewClose(FACTORY, 2026, 10)).thenReturn(MonthCloseReconciliationDTO.builder()
                .reconciliationStatus("PASS").summary(RECONCILIATION_SUMMARY).checks(List.of(
                        MonthCloseReconciliationDTO.CheckItem.builder().name("利润表数据")
                                .detail("本月营业收入 842.37, 净利润 706.85").value(decimal("706.85")).build(),
                        MonthCloseReconciliationDTO.CheckItem.builder().name("子账对账")
                                .detail("应收 123.45").value(decimal("123.45")).build()))
                .build());
        when(monthClose.executeClose(eq(FACTORY), eq(2026), eq(10), anyLong())).thenReturn(MonthCloseResultDTO.builder()
                .period(period).incomeStatement(incomeDto).message("Period closed").build());
        var periodRest = new AccountingPeriodController(periods, null);
        ReflectionTestUtils.setField(periodRest, "statementAmountAccess", amountAccess);
        ReflectionTestUtils.setField(periodRest, "businessRowScope", rowScope);

        var factories = mock(FactoryConfigService.class);
        when(factories.isModuleEnabled(FACTORY, "finance")).thenReturn(true);
        var modules = mock(UserModuleAccessService.class);
        when(modules.canAccessModule(any(User.class), eq("finance"))).thenReturn(true);
        mvc = MockMvcBuilders.standaloneSetup(financeReports, voucherExports, voucherReads, periodRest,
                        new MonthCloseController(monthClose, periods, amountAccess),
                        new CanvasThresholdsController(thresholds, resolver), new OrderItemProbe())
                .addInterceptors(auth, new PermissionInterceptor(permissions, users, mapper),
                        new RequireRoleInterceptor(mapper), new ModuleEnabledInterceptor(factories, modules, users, mapper),
                        new DataScopeRouteInterceptor(scopeResolver, scopeJdbc))
                .addFilters(new PriceSensitiveContextFilter())
                .setControllerAdvice(new GlobalExceptionHandler(), priceAdvice)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();

        var balanceTool = new BalanceSheetQueryTool();
        ReflectionTestUtils.setField(balanceTool, "balanceSheetService", balance);
        var cashTool = new CashflowStatementQueryTool();
        ReflectionTestUtils.setField(cashTool, "cashFlowService", cash);
        var incomeTool = new IncomeStatementQueryTool();
        ReflectionTestUtils.setField(incomeTool, "incomeStatementService", income);
        for (var tool : List.of(balanceTool, cashTool, incomeTool)) {
            ReflectionTestUtils.setField(tool, "voucherReportScope", new VoucherReportScope(rowScope));
            ReflectionTestUtils.setField(tool, "statementAmountAccess", amountAccess);
            ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        }
        reports = List.of(
                new Report(BALANCE, BALANCE + "/export", original(balanceDto),
                        List.of("/totalAssets", "/totalLiabilities", "/totalEquity", "/totalLiabilitiesAndEquity", "/balanceCheck",
                                "/assets/0/amount", "/liabilities/0/amount", "/equity/0/amount"),
                        balanceTool, "totalAssets"),
                new Report(CASH, CASH + "/export", original(cashDto),
                        List.of("/operatingNetCashFlow", "/investingNetCashFlow", "/financingNetCashFlow",
                                "/netIncreaseInCash", "/beginningCash", "/endingCash",
                                "/operatingActivities/0/inflow", "/operatingActivities/0/outflow", "/operatingActivities/0/netAmount",
                                "/investingActivities/0/inflow", "/investingActivities/0/outflow", "/investingActivities/0/netAmount",
                                "/financingActivities/0/inflow", "/financingActivities/0/outflow", "/financingActivities/0/netAmount"),
                        cashTool, "operatingNetCashFlow"),
                new Report(INCOME, "/finance/income-statement/export", original(incomeDto),
                        List.of("/totalRevenue", "/totalCost", "/totalExpense", "/grossProfit", "/operatingProfit",
                                "/incomeTax", "/netProfit", "/grossMarginStatus", "/grossMarginStatusMessage",
                                "/revenues/0/amount", "/costs/0/amount", "/expenses/0/amount"),
                        incomeTool, "totalRevenue"));
    }

    @AfterEach
    void clearPriceContext() {
        PriceSensitiveContext.clear();
    }

    @Test
    void onlyTheLegacyFinanceReadAndPriceRolesAreDefaultGrantees() {
        var allowed = java.util.Arrays.stream(FactoryUserRole.values())
                .filter(role -> permissions.roleHasConfiguredPermission(FACTORY, role.name(),
                        PermissionService.STATEMENT_AMOUNT_VIEW_PERMISSION)).map(Enum::name).toList();
        assertThat(allowed).containsExactlyInAnyOrder(MANAGER, "dispatcher", "department_admin", DIRECTOR, PLATFORM);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sixHttpExitsAndThreeAiToolsKeepTheSamePolicyInEitherRequestOrder(boolean managerFirst) throws Exception {
        for (String role : managerFirst ? List.of(MANAGER, CASHIER) : List.of(CASHIER, MANAGER)) {
            assertAllExits(role, MANAGER.equals(role));
        }
    }

    @Test
    void activePlatformIdentityWorksWithoutLookingLikeAFactoryUserAndRespectsFactoryViewPolicy() throws Exception {
        when(users.findById(3L)).thenReturn(Optional.empty());
        assertHttp(PLATFORM, true);
        when(users.findById(3L)).thenReturn(Optional.of(actors.get(CASHIER)));
        assertHttp(PLATFORM, true);
        for (Report report : reports) {
            call(PLATFORM_VIEW, FACTORY, report.json()).andExpect(status().isForbidden());
            call(PLATFORM_VIEW, FACTORY, report.excel()).andExpect(status().isForbidden());
        }
        call(PLATFORM_VIEW, FACTORY, ACCESS).andExpect(status().isForbidden());
    }

    @Test
    void factoryDirectorAndPlatformKeepTheirOriginalAmounts() throws Exception {
        assertHttp(DIRECTOR, true);
        assertHttp(PLATFORM, true);
    }

    @Test
    void statementHttpEntryResolvesTypedFactoryUserInOwnFactory() throws Exception {
        long id = actors.get(MANAGER).getId();
        var statementLookup = new java.util.concurrent.atomic.AtomicBoolean();
        when(users.findByIdAndFactoryId(id, FACTORY)).thenAnswer(invocation -> {
            if (java.util.Arrays.stream(Thread.currentThread().getStackTrace())
                    .anyMatch(frame -> frame.getClassName().equals(StatementAmountAccess.class.getName())
                            && frame.getMethodName().equals("canView"))) {
                statementLookup.set(true);
            }
            return Optional.of(actors.get(MANAGER));
        });
        assertHttp(MANAGER, true);
        assertThat(statementLookup).isTrue();
    }

    @Test
    void monthCloseAndPeriodEndpointsKeepAuditFieldsAndGateTheFrozenIncomeStatement() throws Exception {
        for (String role : List.of(CASHIER, MANAGER)) {
            boolean allowed = role.equals(MANAGER);
            var preview = call(role, FACTORY, "/finance/month-close/preview")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.checks[1].detail").value("应收 123.45"))
                    .andExpect(jsonPath("$.data.checks[1].value").value(123.45));
            if (allowed) {
                preview.andExpect(jsonPath("$.data.checks[0].value").value(706.85))
                        .andExpect(jsonPath("$.data.summary").value(RECONCILIATION_SUMMARY));
            } else {
                preview.andExpect(jsonPath("$.data.checks[0].value").value(org.hamcrest.Matchers.nullValue()))
                        .andExpect(jsonPath("$.data.checks[0].detail").value(DENIED))
                        .andExpect(jsonPath("$.data.summary").value(redactedReconciliationSummary()));
            }
            assertSnapshot(call(role, FACTORY, "/finance/month-close/board"), "$.data[0]", allowed);
            assertSnapshot(call(role, FACTORY, "/finance/accounting-periods"), "$.data[0]", allowed);
            assertSnapshot(call(role, FACTORY, "/finance/accounting-periods/status"), "$.data.period", allowed);
            assertSnapshot(call(role, FACTORY, "/finance/accounting-periods/2026/10"), "$.data", allowed);
            var close = mvc.perform(post("/api/mobile/{factoryId}/finance/month-close/execute", FACTORY)
                    .header("Authorization", "Bearer " + tokens.get(role))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"year\":2026,\"month\":10}"));
            assertSnapshot(close, "$.data.period", allowed);
            if (allowed) {
                close.andExpect(jsonPath("$.data.incomeStatement.totalRevenue").value(842.37));
            } else {
                close.andExpect(jsonPath("$.data.incomeStatement.totalRevenue").value(org.hamcrest.Matchers.nullValue()));
            }
        }
    }

    @Test
    void aRestrictedManagerRetainsPeriodMetadataWithoutSeeingFactoryWideSnapshotAmounts() throws Exception {
        long managerId = actors.get(MANAGER).getId();
        var restricted = DataScopeContext.builder().userId(managerId).factoryId(FACTORY)
                .roleCode(MANAGER).scope(DataScope.SELF).build();
        when(scopeResolver.resolve(managerId)).thenReturn(restricted);
        when(scopeResolver.resolveCreatedByChain(restricted)).thenReturn(List.of(managerId));

        call(MANAGER, FACTORY, ACCESS).andExpect(status().isOk()).andExpect(jsonPath("$.data").value(true));
        assertSnapshot(call(MANAGER, FACTORY, "/finance/accounting-periods"), "$.data[0]", false);
        assertSnapshot(call(MANAGER, FACTORY, "/finance/accounting-periods/status"), "$.data.period", false);
        assertSnapshot(call(MANAGER, FACTORY, "/finance/accounting-periods/2026/10"), "$.data", false);
        call(MANAGER, FACTORY, "/finance/month-close/board").andExpect(status().isForbidden());
    }

    private static void assertSnapshot(ResultActions response, String path, boolean allowed) throws Exception {
        response.andExpect(status().isOk()).andExpect(jsonPath(path + ".status").value("CLOSED"));
        if (allowed) {
            response.andExpect(jsonPath(path + ".totalRevenueSnapshot").value(842.37))
                    .andExpect(jsonPath(path + ".netProfitSnapshot").value(706.85))
                    .andExpect(jsonPath(path + ".incomeStatementSnapshot").value(org.hamcrest.Matchers.containsString("842.37")))
                    .andExpect(jsonPath(path + ".reconciliationSummary").value(RECONCILIATION_SUMMARY));
        } else {
            for (String key : List.of("totalRevenueSnapshot", "netProfitSnapshot", "incomeStatementSnapshot")) {
                response.andExpect(jsonPath(path + "." + key).value(org.hamcrest.Matchers.nullValue()));
            }
            response.andExpect(jsonPath(path + ".reconciliationSummary").value(redactedReconciliationSummary()));
        }
    }

    private static String redactedReconciliationSummary() {
        return "对账结论=PASS; [✓]利润表数据: " + DENIED + "; [✓]子账对账: 应收 123.45; ";
    }

    @Test
    void shipmentMarginOnlyAddsTheStatementGateAndKeepsLegacyPriceMasking() throws Exception {
        var configured = (PlatformRolePermissionRepository) ReflectionTestUtils.getField(permissions, "platformRepo");
        var sales = new PlatformRolePermission();
        sales.setPermissionLevel("r");
        when(configured.findByRoleCodeAndModuleCodeAndDeletedAtIsNull(MANAGER, "sales")).thenReturn(Optional.of(sales));
        JsonNode original = original(shipmentMargin);
        assertThat(original.at("/financialStatement/netProfit").decimalValue()).isEqualByComparingTo("706.85");
        assertThat(shipmentMarginResponse(MANAGER)).isEqualTo(original);

        // 主线的采购价遮罩仍覆盖金额与来源，保留期间、数量、计数和对账文案。
        var cashierExpected = (ObjectNode) original.deepCopy();
        for (String field : List.of("totalRevenue", "totalCost", "grossProfit", "marginRate", "roundingAdjustment",
                "reconciliationReturnedRevenue", "reconciliationReturnedCost", "reconciliationNetRevenue",
                "reconciliationNetCost", "reconciliationNetGrossProfit", "financialStatement")) {
            cashierExpected.putNull(field);
        }
        var cashierRow = (ObjectNode) cashierExpected.at("/rows/0");
        for (String field : List.of("sources", "revenue", "rawCost", "cost", "grossProfit", "marginRate")) {
            cashierRow.putNull(field);
        }
        assertThat(shipmentMarginResponse(CASHIER)).isEqualTo(cashierExpected);

        String payload = mapper.writeValueAsString(Map.of("thresholdKey", THRESHOLD_KEY, "category", "FINANCE",
                "valueType", "STRING", "thresholdValue", "", "defaultValue", "finance_manager,dispatcher,department_admin"));
        mvc.perform(post("/api/mobile/{factoryId}" + THRESHOLDS, FACTORY)
                        .header("Authorization", "Bearer " + tokens.get(DIRECTOR))
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.thresholdValue").value(""));

        var denied = shipmentMarginResponse(MANAGER);
        assertThat(denied.get("financialStatement").isNull()).isTrue();
        var withoutStatement = (ObjectNode) original.deepCopy();
        withoutStatement.putNull("financialStatement");
        assertThat(denied).isEqualTo(withoutStatement);
        assertThat(shipmentMarginResponse(CASHIER)).isEqualTo(cashierExpected);
        assertThat(shipmentMarginResponse(DIRECTOR)).isEqualTo(original);
        assertOrderPriceAccess();
    }

    @Test
    void shipmentRevenueNeedsSalesEvenIfCostsAreVisible() throws Exception {
        var result = shipmentMarginResponse(MANAGER);
        assertThat(result.path("totalCost").decimalValue()).isEqualByComparingTo("7.53");
        for (String path : List.of("/totalRevenue", "/rows/0/revenue", "/rows/0/sources/0/revenue",
                "/reconciliationReturnedRevenue", "/reconciliationNetRevenue")) {
            assertThat(result.at(path).isNull()).as(path).isTrue();
        }
    }

    private JsonNode shipmentMarginResponse(String actor) throws Exception {
        byte[] body = call(actor, FACTORY, SHIPMENT_MARGIN).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        return mapper.readTree(body).get("data");
    }

    @Test
    void createAndUpdateFactoryThresholdThroughHttpAndPreserveLegacyOrderPrices() throws Exception {
        assertThat(ThresholdKeys.isGating(THRESHOLD_KEY)).isTrue();
        String payload = mapper.writeValueAsString(Map.of("thresholdKey", THRESHOLD_KEY, "category", "FINANCE",
                "valueType", "STRING", "thresholdValue", CASHIER, "defaultValue", "finance_manager,dispatcher,department_admin"));
        byte[] created = mvc.perform(post("/api/mobile/{factoryId}" + THRESHOLDS, FACTORY)
                        .header("Authorization", "Bearer " + tokens.get(DIRECTOR))
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.thresholdValue").value(CASHIER))
                .andReturn().getResponse().getContentAsByteArray();
        String id = mapper.readTree(created).at("/data/id").asText();
        assertAllExits(CASHIER, true);
        assertAllExits(MANAGER, false);
        assertOrderPriceAccess();

        mvc.perform(put("/api/mobile/{factoryId}" + THRESHOLDS + "/{id}", FACTORY, id)
                        .header("Authorization", "Bearer " + tokens.get(DIRECTOR))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"thresholdValue\":\"\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.thresholdValue").value(""));
        assertAllExits(CASHIER, false);
        assertAllExits(MANAGER, false);
        assertHttp(DIRECTOR, true);
        assertHttp(PLATFORM, true);
        assertOrderPriceAccess();
    }

    @Test
    void factoryTokenCannotReadOrExportAnotherFactoryAndVoucherLookupsStillReturn404() throws Exception {
        for (Report report : reports) {
            call(CASHIER, OTHER_FACTORY, report.json()).andExpect(status().isForbidden());
            call(CASHIER, OTHER_FACTORY, report.excel()).andExpect(status().isForbidden());
        }
        call(CASHIER, OTHER_FACTORY, ACCESS).andExpect(status().isForbidden());
        verifyNoInteractions(balance, cash, income);

        var foreignVoucher = new Voucher();
        foreignVoucher.setId("other-voucher");
        foreignVoucher.setFactoryId(OTHER_FACTORY);
        when(vouchers.findByIdAndFactoryIdAndDeletedAtIsNull("other-voucher", OTHER_FACTORY))
                .thenReturn(Optional.of(foreignVoucher));
        call(PLATFORM, OTHER_FACTORY, "/finance/vouchers/other-voucher")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value("other-voucher"));
        call(CASHIER, FACTORY, "/finance/vouchers/other-voucher").andExpect(status().isNotFound());
        verify(vouchers).findByIdAndFactoryIdAndDeletedAtIsNull("other-voucher", FACTORY);
    }

    private void assertAllExits(String role, boolean allowed) throws Exception {
        assertHttp(role, allowed);
        for (Report report : reports) {
            assertAi(role, report, allowed);
        }
    }

    private void assertHttp(String role, boolean allowed) throws Exception {
        for (Report report : reports) {
            JsonNode expected = report.original();
            var bytes = call(role, FACTORY, report.json()).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsByteArray();
            var actual = mapper.readTree(bytes).get("data");
            if (allowed) {
                assertThat(actual).as("%s %s complete original JSON", role, report.json()).isEqualTo(expected);
                assertWorkbook(role, report.excel());
            } else {
                for (String field : report.hiddenFields()) {
                    assertThat(expected.at(field).isNull() || expected.at(field).isMissingNode()).as(field).isFalse();
                    assertThat(actual.at(field).isNull()).as("%s %s %s", role, report.json(), field).isTrue();
                }
                assertThat(actual.path("factoryId").asText()).isEqualTo(FACTORY);
                assertThat(actual.path("pendingDraftVoucherCount").asLong()).isEqualTo(3L);
                call(role, FACTORY, report.excel()).andExpect(status().isForbidden())
                        .andExpect(header().doesNotExist("Content-Disposition"))
                        .andExpect(jsonPath("$.message").value(DENIED));
            }
        }
        call(role, FACTORY, ACCESS).andExpect(status().isOk()).andExpect(jsonPath("$.data").value(allowed));
    }

    private void assertWorkbook(String role, String path) throws Exception {
        byte[] bytes = call(role, FACTORY, path).andExpect(status().isOk())
                .andExpect(header().exists("Content-Disposition")).andReturn().getResponse().getContentAsByteArray();
        boolean found = false;
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            for (var sheet : workbook) {
                for (var row : sheet) {
                    for (var cell : row) {
                        found |= cell.getCellType() == CellType.NUMERIC && cell.getNumericCellValue() == AMOUNT.doubleValue()
                                || cell.getCellType() == CellType.STRING && cell.getStringCellValue().equals(AMOUNT.toPlainString());
                    }
                }
            }
        }
        assertThat(found).as("%s %s workbook amount", role, path).isTrue();
    }

    private void assertAi(String role, Report report, boolean allowed) throws Exception {
        Long userId = actors.get(role).getId();
        PriceSensitiveContext.startRecordingVisible();
        String json;
        Set<String> visibleKeys;
        try {
            json = report.tool().execute(ToolCall.of("b161", report.tool().getToolName(),
                    "{\"year\":2026,\"month\":10,\"startYear\":2026,\"startMonth\":10,\"endYear\":2026,\"endMonth\":10}"),
                    Map.of("factoryId", FACTORY, "userId", userId, "userRole", role));
        } finally {
            visibleKeys = PriceSensitiveContext.stopRecordingVisible();
        }
        JsonNode result = mapper.readTree(json);
        assertThat(result.path("success").asBoolean()).as(json).isTrue();
        String summary = result.at("/data/message").asText();
        var raw = mapper.convertValue(result.at("/data/data"), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        PriceSensitiveContext.approveKeys(raw, visibleKeys);
        JsonNode fallback = mapper.valueToTree(priceAdvice.maskedViewFor(raw, userId));
        var formatter = new ResultFormatterServiceImpl();
        ReflectionTestUtils.setField(formatter, "priceView", priceAdvice);
        ReflectionTestUtils.setField(formatter, "statementAmountAccess", new StatementAmountAccess(permissions, users));
        Map<String, Object> toolResult = Map.of("message", summary, "data", raw);
        var formatted = formatter.formatAndSet(IntentExecuteResponse.builder().status("SUCCESS").intentCategory("ANALYSIS")
                .intentCode(report.tool().getToolName().toUpperCase(java.util.Locale.ROOT))
                .message(summary).resultData(toolResult).build(), userId).getFormattedText();
        if (allowed) {
            assertThat(summary).contains(AMOUNT.toPlainString());
            assertThat(formatted).contains(AMOUNT.toPlainString());
            assertThat(fallback.path(report.sampleAmount()).decimalValue()).isEqualByComparingTo(AMOUNT);
            if (INCOME.equals(report.json())) {
                assertThat(fallback.path("grossMarginPercent").isNumber()).isTrue();
                assertThat(fallback.path("netMarginPercent").isNumber()).isTrue();
            }
        } else {
            assertThat(summary).isEqualTo(DENIED);
            assertThat(formatted).contains("2026-10", "按当前账号权限不显示金额").doesNotContain("¥", "%");
            assertThat(raw).containsEntry("amountsHidden", true).containsKeys("scopeApplied", "scopeLabel", "scopeNote", "actionHint");
            if (INCOME.equals(report.json())) assertThat(raw).containsEntry("marginHidden", true);
            assertThat(raw.keySet()).allMatch(Set.of("factoryId", "year", "month", "startYear", "startMonth",
                    "endYear", "endMonth", "scopeApplied", "scopeLabel", "scopeNote", "actionHint",
                    "amountsHidden", "marginHidden")::contains);
            assertThat(fallback).isEqualTo(result.at("/data/data"));
        }
    }

    private void assertOrderPriceAccess() throws Exception {
        call(CASHIER, FACTORY, SALES_ITEM).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unitPrice").value(org.hamcrest.Matchers.nullValue()));
        call(MANAGER, FACTORY, SALES_ITEM).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unitPrice").value(842.37));
    }

    private FactoryThresholdRepository thresholdRepository() {
        var byId = new HashMap<UUID, FactoryThreshold>();
        var repo = mock(FactoryThresholdRepository.class);
        when(repo.findByFactoryIdAndThresholdKey(anyString(), eq(THRESHOLD_KEY))).thenAnswer(call ->
                byId.values().stream().filter(row -> row.getFactoryId().equals(call.getArgument(0))).findFirst());
        when(repo.findById(any(UUID.class))).thenAnswer(call ->
                Optional.ofNullable(byId.get(call.getArgument(0))).map(StatementAmountAccessContractTest::copyThreshold));
        org.mockito.stubbing.Answer<FactoryThreshold> save = call -> {
            FactoryThreshold row = call.getArgument(0);
            if (row.getId() == null) row.setId(UUID.randomUUID());
            byId.put(row.getId(), copyThreshold(row));
            return row;
        };
        when(repo.save(any(FactoryThreshold.class))).thenAnswer(save);
        when(repo.saveAndFlush(any(FactoryThreshold.class))).thenAnswer(save);
        return repo;
    }

    private static FactoryThreshold copyThreshold(FactoryThreshold source) {
        var copy = new FactoryThreshold();
        org.springframework.beans.BeanUtils.copyProperties(source, copy);
        return copy;
    }

    private void actor(String role, long id) {
        User user = new User();
        user.setId(id);
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        user.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(user));
        org.mockito.Mockito.lenient().when(users.findByIdAndFactoryId(id, FACTORY)).thenReturn(Optional.of(user));
        actors.put(role, user);
        tokens.put(role, jwt.generateToken(id, FACTORY, role, role, user.getPasswordHash()));
    }

    private static BalanceSheetDTO.LineItem line(String code, String amount) {
        return BalanceSheetDTO.LineItem.builder().accountCode(code).accountName("Local amount").amount(decimal(amount)).build();
    }

    private static CashFlowDTO.Activity activity(String code, String inflow, String outflow, String net) {
        return CashFlowDTO.Activity.builder().counterpartCode(code).counterpartName("Local activity")
                .inflow(decimal(inflow)).outflow(decimal(outflow)).netAmount(decimal(net)).build();
    }

    private static BigDecimal decimal(String value) {
        return new BigDecimal(value);
    }

    private JsonNode original(Object value) throws Exception {
        return mapper.readTree(mapper.writeValueAsBytes(value));
    }

    private ResultActions call(String actor, String factory, String path) throws Exception {
        return mvc.perform(get("/api/mobile/{factoryId}" + path, factory)
                .header("Authorization", "Bearer " + tokens.get(actor))
                .param("year", "2026").param("month", "10")
                .param("startYear", "2026").param("startMonth", "10").param("endYear", "2026").param("endMonth", "10")
                .param("startDate", "2026-10-01").param("endDate", "2026-10-31")
                .param("periodStart", "2026-10-01").param("periodEnd", "2026-10-31"));
    }

    /** A real price-annotated order item through the same production JSON advice. */
    @RestController
    static class OrderItemProbe {
        @GetMapping("/api/mobile/{factoryId}" + SALES_ITEM)
        ApiResponse<SalesOrderItem> orderItem() {
            var item = new SalesOrderItem();
            item.setUnitPrice(AMOUNT);
            item.setQuantity(BigDecimal.ONE);
            return ApiResponse.success(item);
        }
    }
}
