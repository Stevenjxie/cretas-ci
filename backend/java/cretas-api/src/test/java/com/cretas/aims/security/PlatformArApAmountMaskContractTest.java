package com.cretas.aims.security;

import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.cretas.aims.controller.SmartBIDashboardController;
import com.cretas.aims.controller.finance.ArApController;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.KPICard;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.CounterpartyType;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.inventory.OpeningInventoryService;
import com.cretas.aims.service.smartbi.DepartmentAnalysisService;
import com.cretas.aims.service.smartbi.FinanceAnalysisService;
import com.cretas.aims.service.smartbi.InventoryHealthAnalysisService;
import com.cretas.aims.service.smartbi.ProcurementAnalysisService;
import com.cretas.aims.service.smartbi.RecommendationService;
import com.cretas.aims.service.smartbi.RegionAnalysisService;
import com.cretas.aims.service.smartbi.SalesAnalysisService;
import com.cretas.aims.service.smartbi.SmartBIService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B646: 平台账号跨厂看应收/应付「总览、账龄」金额要遮盖 (Steve 12-09: 除驾驶舱外一律遮盖)。
 * 真实控制器 + 真实 {@link PriceFieldResponseAdvice} + 真实 {@link ArApAmountAccess} 判定, 经 MockMvc 走到序列化后的 JSON。
 */
class PlatformArApAmountMaskContractTest {
    private static final String FACTORY = "F006";
    private static final List<String> OVERVIEW_AMOUNTS = List.of(
            "totalReceivable", "totalPayable", "netPosition", "overdueReceivable", "overduePayable", "customerPrepayments");
    private static final List<String> AGING_AMOUNTS = List.of(
            "current", "days1_30", "days31_60", "days61_90", "days91_120", "days120plus", "total");
    private static final AuthenticatedActor PLATFORM = new AuthenticatedActor(
            AuthenticatedActorType.PLATFORM_ADMIN, 9L, null, "platform_admin");
    private static final AuthenticatedActor FINANCE = new AuthenticatedActor(
            AuthenticatedActorType.FACTORY_USER, 9L, FACTORY, "finance_manager");

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .registerModule(new PriceSensitiveJacksonConfig().priceSensitiveJacksonModule());
    private final ArApService service = mock(ArApService.class);

    @AfterEach
    void cleanup() { PriceSensitiveContext.clear(); }

    @Test
    void platformActorCrossFactoryOverviewCarriesNoAmounts() throws Exception {
        assertThat(PLATFORM.hasFactoryBypass()).as("fixture must be the platform role that enters factories").isTrue();
        JsonNode data = read(arApMvc(), get("/api/mobile/F006/finance/overview"), PLATFORM);
        // 一定会发生的读数: 非金额字段照常返回, 说明请求真的走到了服务并完成序列化
        assertThat(data.path("receivableCount").asLong()).isEqualTo(2);
        assertThat(data.at("/transactionsByType/0/count").asLong()).isEqualTo(1);
        for (String key : OVERVIEW_AMOUNTS) {
            assertThat(data.path(key).isNull() || data.path(key).isMissingNode())
                    .as("platform cross-factory overview amount %s must be masked, got %s", key, data.path(key)).isTrue();
        }
        JsonNode typeAmount = data.at("/transactionsByType/0/amount");
        assertThat(typeAmount.isNull() || typeAmount.isMissingNode()).as("by-type amount, got %s", typeAmount).isTrue();
        assertThat(data.toString()).doesNotContain("123.45").doesNotContain("9.5");
        // 页面靠这句提示区分「按权限不显示」和 0; 没有它平台账号会看到「¥0.00 净应付」
        assertThat(data.path("arApAmountNotice").asText()).isEqualTo(ArApAmountAccess.deniedMessage()).isNotBlank();
    }

    @Test
    void platformActorCrossFactoryAgingCarriesNoAmounts() throws Exception {
        JsonNode rows = read(arApMvc(), get("/api/mobile/F006/finance/aging").param("counterpartyType", "CUSTOMER"), PLATFORM);
        assertThat(rows).hasSize(1);
        assertThat(rows.at("/0/counterpartyId").asText()).isEqualTo("audit-customer");
        for (String key : AGING_AMOUNTS) {
            JsonNode value = rows.get(0).path(key);
            assertThat(value.isNull() || value.isMissingNode())
                    .as("platform cross-factory aging bucket %s must be masked, got %s", key, value).isTrue();
        }
        assertThat(rows.toString()).doesNotContain("201");
        assertThat(rows.at("/0/arApAmountNotice").asText()).isEqualTo(ArApAmountAccess.deniedMessage()).isNotBlank();
    }

    /** 阴性对照: 工厂内财务角色照旧看得到总览和账龄金额。 */
    @Test
    void factoryFinanceRoleStillSeesOverviewAndAgingAmounts() throws Exception {
        MockMvc mvc = arApMvc();
        JsonNode overview = read(mvc, get("/api/mobile/F006/finance/overview"), FINANCE);
        for (String key : OVERVIEW_AMOUNTS) {
            assertThat(overview.path(key).decimalValue()).as(key).isEqualByComparingTo("123.45");
        }
        assertThat(overview.at("/transactionsByType/0/amount").decimalValue()).isEqualByComparingTo("9.5");
        assertThat(overview.has("arApAmountNotice")).as("a factory reader who sees the amounts gets no denial notice").isFalse();
        JsonNode aging = read(mvc, get("/api/mobile/F006/finance/aging").param("counterpartyType", "CUSTOMER"), FINANCE);
        assertThat(aging.at("/0/days120plus").decimalValue()).isEqualByComparingTo("201");
        assertThat(aging.at("/0/total").decimalValue()).isEqualByComparingTo("201");
        assertThat(aging.at("/0/current").decimalValue()).isEqualByComparingTo("0");
        assertThat(aging.get(0).has("arApAmountNotice")).isFalse();
    }

    /** 阴性对照: 驾驶舱是特例 (11-24, #2072), 平台账号经同一个 advice 仍看得到金额。 */
    @Test
    void platformActorStillSeesDashboardAmounts() throws Exception {
        SmartBIService smartBi = mock(SmartBIService.class);
        when(smartBi.getExecutiveDashboard(FACTORY, "month")).thenReturn(DashboardResponse.builder()
                .kpiCards(List.of(KPICard.builder().key("total_revenue").title("总营收").value("7833.47")
                        .rawValue(new BigDecimal("7833.47")).unit("元").build()))
                .build());
        var controller = new SmartBIDashboardController(mock(SalesAnalysisService.class),
                mock(DepartmentAnalysisService.class), mock(RegionAnalysisService.class), mock(FinanceAnalysisService.class),
                mock(InventoryHealthAnalysisService.class), mock(ProcurementAnalysisService.class),
                mock(RecommendationService.class), smartBi, null, null);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(advice())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        JsonNode data = read(mvc, get("/api/mobile/F006/smart-bi/dashboard/executive").param("period", "month"), PLATFORM);
        assertThat(data.at("/kpiCards/0/rawValue").decimalValue()).isEqualByComparingTo("7833.47");
        assertThat(data.at("/kpiCards/0/value").asText()).isEqualTo("7833.47");
        assertThat(data.path("amountsHidden").asBoolean(false)).isFalse();
    }

    // ------------------------------------------------------------------ fixture

    private JsonNode read(MockMvc mvc, MockHttpServletRequestBuilder request, AuthenticatedActor actor) throws Exception {
        PriceSensitiveContext.clear();
        String body = mvc.perform(request.requestAttr("userId", actor.id())
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode root = mapper.readTree(body);
        assertThat(root.path("success").asBoolean()).as(body).isTrue();
        return root.path("data");
    }

    /** The factory finance user holds finance read-write and not the purchase price list. */
    private PermissionService permissions;
    private UserRepository users;

    private PriceFieldResponseAdvice advice() {
        if (permissions == null) {
            permissions = mock(PermissionService.class);
            users = mock(UserRepository.class);
            User finance = new User();
            finance.setId(9L);
            finance.setFactoryId(FACTORY);
            finance.setRoleCode("finance_manager");
            finance.setIsActive(true);
            when(users.findByIdAndFactoryId(9L, FACTORY)).thenReturn(Optional.of(finance));
            when(permissions.hasPermission(finance, PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)).thenReturn(false);
            when(permissions.hasPermission(finance, PriceFieldResponseAdvice.FINANCE_READ_PERMISSION)).thenReturn(true);
            when(permissions.hasFreshFinanceRead(finance)).thenReturn(true);
        }
        PriceFieldResponseAdvice advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users);
        return advice;
    }

    private MockMvc arApMvc() {
        PriceFieldResponseAdvice advice = advice();
        Map<String, Object> overview = new LinkedHashMap<>();
        for (String key : OVERVIEW_AMOUNTS) overview.put(key, new BigDecimal("123.45"));
        for (String key : List.of("overdueARCount", "overdueAPCount", "payableCount", "receivableCount",
                "monthlyTransactionCount", "customerCount", "supplierCount")) overview.put(key, 2L);
        overview.put("transactionsByType", List.of(Map.of("type", "客户回款", "count", 1L, "amount", new BigDecimal("9.5"))));
        when(service.getFinanceRecordOverview(eq(FACTORY), any())).thenReturn(overview);
        Map<String, Object> aging = new LinkedHashMap<>();
        aging.put("counterpartyId", "audit-customer");
        aging.put("counterpartyName", "测试客户");
        for (String key : AGING_AMOUNTS) aging.put(key, BigDecimal.ZERO);
        aging.put("days120plus", new BigDecimal("201"));
        aging.put("total", new BigDecimal("201"));
        when(service.getAgingAnalysis(FACTORY, CounterpartyType.CUSTOMER)).thenReturn(List.of(aging));

        ArApController controller = new ArApController(service, mapper, mock(MobileService.class),
                mock(FactoryConfigService.class), mock(OpeningInventoryService.class));
        // 真实判定: 平台账号 (能进工厂的岗位) 在这里拿到整厂范围, 所以遮盖只能来自响应层
        PriceVisibility prices = new PriceVisibility(permissions);
        DataScopeResolver scopes = mock(DataScopeResolver.class);
        var ledgerScope = mock(DataScopeContext.class);
        when(ledgerScope.getScope()).thenReturn(com.cretas.aims.entity.enums.DataScope.ALL);
        when(scopes.resolveForLedger(any())).thenReturn(ledgerScope);
        ReflectionTestUtils.setField(controller, "amountAccess", new ArApAmountAccess(prices, users, scopes));
        return MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(advice)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
    }
}
