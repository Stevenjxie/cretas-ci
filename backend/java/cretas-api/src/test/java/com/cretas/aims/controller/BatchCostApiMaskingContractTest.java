package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.cretas.aims.dto.MobileDTO;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.service.AIEnterpriseService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.ProcessingServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B793 契约: RN 批次 AI 成本分析入口由新模块 {@code batch_cost_analysis} 控制, 但菜单不是唯一防线。
 * 直接调用三条后端出口 (AI 批次成本分析 POST、批次成本 GET、增强版批次成本 GET) 时, 默认权限下的
 * 出纳 / 查看者要么被拒 (记状态码 + 文案), 要么所有成本 / 单价 / 金额字段 (含嵌套) 为空或缺席、
 * 绝不是 0, 且 AI 文字里没有金额。
 *
 * <p>真组件: {@link PermissionServiceImpl} (默认矩阵 + 工厂阈值覆盖)、{@link PriceFieldResponseAdvice}、
 * {@link PermissionInterceptor}、{@link ProcessingServiceImpl} 的两个成本方法 (种子批次 + 种子投料, 金额非 0)。
 * 只替身: 仓库 (种子数据)、AI 企业服务 (LLM 边界, 回一段带金额的分析文字)、token → 用户。
 */
class BatchCostApiMaskingContractTest {

    private static final String F006 = "F006";
    private static final String F007 = "F007";
    /** 采购价名单被工厂覆盖成「只有采购岗」的厂。 */
    private static final String F_REVOKED = "F008";
    private static final long BATCH_ID = 77L;

    /** 金额类键: 成本 / 单价 / 金额 (含 *Ratio 这类成本率, Rule 2b 同样要藏)。 */
    private static final Pattern MONEY_KEY = Pattern.compile("(?i).*(cost|price|amount|金额).*");
    /** AI 文字里的金额: 货币符号或「元」紧挨数字。 */
    private static final Pattern CURRENCY_AMOUNT = Pattern.compile("[¥￥$]\\s*\\d|\\d+(?:[.,]\\d+)?\\s*元");
    private static final String AI_TEXT = "批次 B-77 总成本 ¥1,680.44, 原料单价 12.34元/kg, 人工 345.67 元。";

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .registerModule(new PriceSensitiveJacksonConfig().priceSensitiveJacksonModule());

    private final Map<Long, User> users = new HashMap<>();
    private final UserRepository userRepository = mock(UserRepository.class);
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final AIEnterpriseService aiEnterpriseService = mock(AIEnterpriseService.class);
    private final MobileService mobileService = mock(MobileService.class);
    private PermissionServiceImpl permissionService;
    private MockMvc mvc;

    @BeforeEach
    void wire() throws Exception {
        PriceSensitiveContext.clear();
        user(101L, FactoryUserRole.cashier, F006);
        user(102L, FactoryUserRole.viewer, F006);
        user(103L, FactoryUserRole.finance_manager, F006);
        user(104L, FactoryUserRole.factory_super_admin, F006);
        user(105L, FactoryUserRole.finance_manager, F_REVOKED);
        user(106L, FactoryUserRole.finance_manager, F007);
        user(107L, FactoryUserRole.production_manager, F006);
        when(userRepository.findByIdAndFactoryId(anyLong(), anyString())).thenAnswer(inv -> Optional.ofNullable(
                users.get((Long) inv.getArgument(0))).filter(u -> u.getFactoryId().equals(inv.getArgument(1))));
        when(userRepository.findById(anyLong())).thenAnswer(inv -> Optional.ofNullable(users.get((Long) inv.getArgument(0))));
        // 真实工厂覆盖: F008 把采购价可见名单配成只有采购岗 (财务被撤)。其余厂未配置 ⇒ 默认名单。
        when(thresholds.getString(eq(F_REVOKED), eq(ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW), any()))
                .thenReturn("procurement_manager");

        permissionService = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissionService, "platformRepo",
                mock(com.cretas.aims.repository.permission.PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissionService, "factoryConfigRepo",
                mock(com.cretas.aims.repository.config.FactoryModuleConfigRepository.class));
        ReflectionTestUtils.setField(permissionService, "thresholdResolver", thresholds);
        ReflectionTestUtils.setField(permissionService, "userRepository", userRepository);

        PriceFieldResponseAdvice advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "permissionService", permissionService);
        ReflectionTestUtils.setField(advice, "userRepository", userRepository);

        ProcessingServiceImpl processing = seededProcessingService();
        ProcessingController processingController = new ProcessingController(processing, mobileService,
                aiEnterpriseService, null, null, null, null, null);
        AIController aiController = new AIController();
        ReflectionTestUtils.setField(aiController, "aiEnterpriseService", aiEnterpriseService);
        ReflectionTestUtils.setField(aiController, "mobileService", mobileService);
        MobileDTO.AICostAnalysisResponse aiResponse = new MobileDTO.AICostAnalysisResponse();
        aiResponse.setSuccess(true);
        aiResponse.setAnalysis(AI_TEXT);
        when(aiEnterpriseService.analyzeCost(anyString(), anyLong(), any(), any())).thenReturn(aiResponse);

        var scope = new SmartBICostProductAccessController(
                mock(com.cretas.aims.service.processsecret.ProcessSecretAccessService.class));
        mvc = MockMvcBuilders.standaloneSetup(processingController, aiController, scope)
                .setControllerAdvice(advice, new GlobalExceptionHandler())
                .addInterceptors(new PermissionInterceptor(permissionService, userRepository, mapper))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
    }

    @AfterEach
    void cleanup() {
        PriceSensitiveContext.clear();
    }

    // ───────────────────────── 出纳 / 查看者: 三条出口 ─────────────────────────

    @ParameterizedTest(name = "userId={0} GET plain")
    @ValueSource(longs = {101L, 102L, 107L})
    void plainCostGetHidesEveryAmountForNonFinance(long userId) throws Exception {
        JsonNode body = call(userId, F006, "/api/mobile/F006/processing/batches/77/cost-analysis");
        assertRefusedOrMasked(userId, "plain GET", body, "$.data.totalCost");
    }

    @ParameterizedTest(name = "userId={0} GET enhanced")
    @ValueSource(longs = {101L, 102L, 107L})
    void enhancedCostGetHidesEveryAmountForNonFinance(long userId) throws Exception {
        JsonNode body = call(userId, F006, "/api/mobile/F006/processing/batches/77/cost-analysis/enhanced");
        assertRefusedOrMasked(userId, "enhanced GET", body, "$.data.costSummary.totalCost");
        assertThat(moneyKeyCount(body)).as("enhanced GET must expose the seeded nested amount keys (masked)")
                .isGreaterThanOrEqualTo(10);
    }

    @ParameterizedTest(name = "userId={0} AI POST")
    @ValueSource(longs = {101L, 102L, 107L})
    void aiBatchCostPostIsRefusedOrCarriesNoAmountForNonFinance(long userId) throws Exception {
        MvcResult result = aiPost(userId);
        int status = result.getResponse().getStatus();
        String raw = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        System.out.println("[B793] AI POST userId=" + userId + " status=" + status + " body=" + raw);
        if (status == 403) {
            JsonNode body = mapper.readTree(raw);
            assertThat(body.path("success").asBoolean(true)).isFalse();
            assertThat(body.path("message").asText()).as("refusal message").isNotBlank();
            verifyNoInteractions(aiEnterpriseService);
            return;
        }
        assertThat(status).as("AI POST userId=%s must be refused (403) or masked 200", userId).isEqualTo(200);
        assertThat(CURRENCY_AMOUNT.matcher(raw).find())
                .as("AI text reached userId=%s with a currency amount: %s", userId, raw).isFalse();
    }

    // ───────────────────────── 正控 / 覆盖 / 跨厂 ─────────────────────────

    @Test
    void financeManagerSeesTheSeededAmountsOnBothGets() throws Exception {
        JsonNode plain = call(103L, F006, "/api/mobile/F006/processing/batches/77/cost-analysis");
        assertThat(plain.path("success").asBoolean()).isTrue();
        assertThat(plain.at("/data/totalCost").decimalValue()).isEqualByComparingTo("1680.44");
        assertThat(plain.at("/data/unitCost").decimalValue()).isEqualByComparingTo("16.80");
        assertThat(plain.at("/data/laborCost").decimalValue()).isEqualByComparingTo("345.67");

        JsonNode enhanced = call(103L, F006, "/api/mobile/F006/processing/batches/77/cost-analysis/enhanced");
        assertThat(enhanced.path("success").asBoolean()).as("enhanced GET: %s", enhanced).isTrue();
        assertThat(enhanced.at("/data/costSummary/totalCost").decimalValue()).isEqualByComparingTo("1680.44");
        assertThat(enhanced.at("/data/costBreakdown/totalCost").decimalValue()).isEqualByComparingTo("1680.44");
        assertThat(enhanced.at("/data/materialConsumptions/0/unitPrice").decimalValue()).isEqualByComparingTo("12.34");
        assertThat(enhanced.at("/data/materialConsumptions/0/cost").decimalValue()).isEqualByComparingTo("1234.56");
    }

    @ParameterizedTest
    @ValueSource(longs = {102L, 103L, 107L})
    void smartBiManufacturingScopeAlsoRequiresFinance(long userId) throws Exception {
        var response = mvc.perform(post("/api/mobile/F006/smart-bi/cost-product-access")
                .contentType(MediaType.APPLICATION_JSON).content("{\"productIds\":[]}")
                .requestAttr("userId", userId)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor(userId))).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(userId == 103L ? 200 : 403);
        assertThat(mapper.readTree(response.getContentAsByteArray()).path("success").asBoolean())
                .isEqualTo(userId == 103L);
    }

    @Test
    void financeManagerReceivesTheAiAnalysis() throws Exception {
        MvcResult result = aiPost(103L);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("1,680.44");
    }

    @Test
    void factorySuperAdminSeesTheAmounts() throws Exception {
        JsonNode enhanced = call(104L, F006, "/api/mobile/F006/processing/batches/77/cost-analysis/enhanced");
        assertThat(enhanced.path("success").asBoolean()).as("enhanced GET: %s", enhanced).isTrue();
        assertThat(enhanced.at("/data/costSummary/totalCost").decimalValue()).isEqualByComparingTo("1680.44");
        JsonNode plain = call(104L, F006, "/api/mobile/F006/processing/batches/77/cost-analysis");
        assertThat(plain.at("/data/totalCost").decimalValue()).isEqualByComparingTo("1680.44");
        assertThat(enhanced.at("/data/materialConsumptions/0/unitPrice").decimalValue()).isEqualByComparingTo("12.34");
    }

    @Test
    void financeWhosePurchasePriceIsRevokedByFactoryOverrideGetsTheRawMaterialUnitPriceMasked() throws Exception {
        assertThat(permissionService.hasPermission(users.get(105L), "procurement:purchase_price:view"))
                .as("override really revokes purchase price for finance in " + F_REVOKED).isFalse();
        assertThat(permissionService.hasPermission(users.get(103L), "procurement:purchase_price:view"))
                .as("control: default finance keeps purchase price").isTrue();
        JsonNode enhanced = call(105L, F_REVOKED, "/api/mobile/F008/processing/batches/77/cost-analysis/enhanced");
        assertThat(enhanced.path("success").asBoolean()).as("enhanced GET: %s", enhanced).isTrue();
        assertThat(enhanced.at("/data/materialConsumptions").size()).as("seeded consumption row present").isEqualTo(1);
        JsonNode unitPrice = enhanced.at("/data/materialConsumptions/0/unitPrice");
        assertThat(unitPrice.isMissingNode() || unitPrice.isNull())
                .as("purchase unit price for revoked finance: %s", unitPrice).isTrue();
    }

    @Test
    void financeOfAnotherFactoryCannotReadTheBatch() throws Exception {
        for (String path : List.of("/api/mobile/F007/processing/batches/77/cost-analysis",
                "/api/mobile/F007/processing/batches/77/cost-analysis/enhanced")) {
            MvcResult result = mvc.perform(get(path).requestAttr("userId", 106L)
                    .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor(106L))).andReturn();
            String raw = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            System.out.println("[B793] cross-factory " + path + " status=" + result.getResponse().getStatus() + " body=" + raw);
            assertThat(result.getResponse().getStatus()).isIn(403, 404);
            assertThat(raw).doesNotContain("1680.44").doesNotContain("12.34");
        }
    }

    @Test
    void batchCostModuleDefaultsMatchTheEntryGate() {
        assertThat(permissionService.hasPermission(users.get(107L), "procurement:price:view")).isTrue();
        assertThat(permissionService.hasPermission(users.get(107L), "finance:read_write")).isFalse();
        assertThat(permissionService.resolveModuleLevels(users.get(103L))).containsEntry("batch_cost_analysis", "r");
        assertThat(permissionService.resolveModuleLevels(users.get(104L))).containsEntry("batch_cost_analysis", "rw");
        assertThat(permissionService.resolveModuleLevels(users.get(101L))).doesNotContainKey("batch_cost_analysis");
        assertThat(permissionService.resolveModuleLevels(users.get(102L))).doesNotContainKey("batch_cost_analysis");
    }

    // ───────────────────────── helpers ─────────────────────────

    private void assertRefusedOrMasked(long userId, String call, JsonNode body, String instrumentKey) {
        System.out.println("[B793] " + call + " userId=" + userId + " body=" + body);
        if (!body.path("success").asBoolean(false)) {
            // 只有权限 / 不存在类拒绝算「被拒」; 500 之类的异常不是拒绝, 是仪器坏了。
            assertThat(body.path("code").asInt()).as("%s refusal code, body=%s", call, body).isIn(401, 403, 404);
            assertThat(body.path("message").asText()).as("refusal message").isNotBlank();
            return;
        }
        JsonNode data = body.path("data");
        List<String> moneyKeys = new ArrayList<>();
        List<String> leaks = new ArrayList<>();
        collectMoney(data, "$.data", moneyKeys, leaks);
        assertThat(moneyKeys).as("instrument: the seeded payload must carry amount keys for %s", call)
                .contains(instrumentKey);
        assertThat(leaks).as("%s userId=%s leaked amounts", call, userId).isEmpty();
    }

    private static int moneyKeyCount(JsonNode body) {
        List<String> keys = new ArrayList<>();
        collectMoney(body.path("data"), "$.data", keys, new ArrayList<>());
        return keys.size();
    }

    /** 走遍整棵树: 金额键的值必须为 null (或非数字的标签), 数字 (含 0) 一律算泄漏。 */
    private static void collectMoney(JsonNode node, String path, List<String> moneyKeys, List<String> leaks) {
        if (node.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                String child = path + "." + e.getKey();
                if (MONEY_KEY.matcher(e.getKey()).matches() && !e.getValue().isContainerNode()) {
                    moneyKeys.add(child);
                    if (e.getValue().isNumber()) leaks.add(child + "=" + e.getValue());
                    if (e.getValue().isTextual() && e.getValue().asText().matches("-?\\d+(\\.\\d+)?")) {
                        leaks.add(child + "=\"" + e.getValue().asText() + "\"");
                    }
                    continue;
                }
                collectMoney(e.getValue(), child, moneyKeys, leaks);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) collectMoney(node.get(i), path + "[" + i + "]", moneyKeys, leaks);
        }
    }

    private JsonNode call(long userId, String factoryId, String path) throws Exception {
        MvcResult result = mvc.perform(get(path).requestAttr("userId", userId)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor(userId))).andReturn();
        return mapper.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private MvcResult aiPost(long userId) throws Exception {
        UserDTO dto = new UserDTO();
        dto.setId(userId);
        when(mobileService.getUserFromToken("t-" + userId)).thenReturn(dto);
        return mvc.perform(post("/api/mobile/F006/ai/analysis/cost/batch")
                .header("Authorization", "Bearer t-" + userId)
                .contentType(MediaType.APPLICATION_JSON).content("{\"batchId\":\"77\"}")
                .requestAttr("userId", userId)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor(userId))).andReturn();
    }

    private AuthenticatedActor actor(long userId) {
        User u = users.get(userId);
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, userId, u.getFactoryId(), u.getRoleCode());
    }

    private void user(long id, FactoryUserRole role, String factoryId) {
        User u = new User();
        u.setId(id);
        u.setRoleCode(role.name());
        u.setFactoryId(factoryId);
        users.put(id, u);
    }

    /** 真 ProcessingServiceImpl: 每个构造依赖都是空替身, 只给批次与投料两个仓库种子数据 (金额非 0)。 */
    private ProcessingServiceImpl seededProcessingService() throws Exception {
        Constructor<?> ctor = Arrays.stream(ProcessingServiceImpl.class.getConstructors())
                .max(Comparator.comparingInt(Constructor::getParameterCount)).orElseThrow();
        Object[] args = Arrays.stream(ctor.getParameterTypes()).map(BatchCostApiMaskingContractTest::dummy).toArray();
        ProcessingServiceImpl service = (ProcessingServiceImpl) ctor.newInstance(args);

        ProductionBatchRepository batches = (ProductionBatchRepository)
                ReflectionTestUtils.getField(service, "productionBatchRepository");
        MaterialConsumptionRepository consumptions = (MaterialConsumptionRepository)
                ReflectionTestUtils.getField(service, "materialConsumptionRepository");
        for (String factory : List.of(F006, F_REVOKED)) {
            when(batches.findByIdAndFactoryId(BATCH_ID, factory)).thenAnswer(inv -> Optional.of(seededBatch(factory)));
        }
        when(consumptions.findByProductionBatchId(BATCH_ID)).thenAnswer(inv -> List.of(seededConsumption()));
        return service;
    }

    /** 空替身: Page / Slice 返回空页 (仓库分页查询), 其余按 Mockito 默认 (空集合 / Optional.empty)。 */
    private static final org.mockito.stubbing.Answer<Object> EMPTY_ANSWER = inv -> {
        Class<?> rt = inv.getMethod().getReturnType();
        if (org.springframework.data.domain.Slice.class.isAssignableFrom(rt)) {
            return new org.springframework.data.domain.PageImpl<>(List.of());
        }
        return org.mockito.Answers.RETURNS_DEFAULTS.answer(inv);
    };

    private static Object dummy(Class<?> type) {
        if (!type.isPrimitive()) return mock(type, EMPTY_ANSWER);
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0d;
        return null;
    }

    private static ProductionBatch seededBatch(String factoryId) {
        ProductionBatch b = new ProductionBatch();
        b.setId(BATCH_ID);
        b.setFactoryId(factoryId);
        b.setBatchNumber("B-77");
        b.setProductName("牛肉丸");
        b.setActualQuantity(new BigDecimal("100"));
        b.setGoodQuantity(new BigDecimal("98"));
        b.setMaterialCost(new BigDecimal("1234.56"));
        b.setLaborCost(new BigDecimal("345.67"));
        b.setEquipmentCost(new BigDecimal("89.10"));
        b.setOtherCost(new BigDecimal("11.11"));
        b.setTotalCost(new BigDecimal("1680.44"));
        b.setUnitCost(new BigDecimal("16.80"));
        return b;
    }

    private static MaterialConsumption seededConsumption() {
        MaterialConsumption c = new MaterialConsumption();
        c.setId(501);
        c.setFactoryId(F006);
        c.setProductionBatchId(BATCH_ID);
        c.setBatchId("MB-9");
        c.setQuantity(new BigDecimal("100.05"));
        c.setUnitPrice(new BigDecimal("12.34"));
        c.setTotalCost(new BigDecimal("1234.56"));
        return c;
    }
}
