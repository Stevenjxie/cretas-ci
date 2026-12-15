package com.cretas.aims.controller;

import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.impl.ThresholdResolverServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.cretas.aims.entity.smartbi.postgres.SmartBiDynamicData;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgExcelUpload;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgExcelUploadRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.smartbi.DynamicAnalysisService;
import com.cretas.aims.service.smartbi.ExcelDynamicParserService;
import com.cretas.aims.service.smartbi.SmartBIUploadFlowService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * B150 选 A (BI-PRICE-R3-1209): 上传原始行 GET /smart-bi/uploads/{id}/data 的金额列按 insight-price-view
 * (与 Python can_view_insight_prices 同一判定, InsightPriceAccess) 显隐, 并带 maskedColumns / priceRestricted 标记。
 * 真实控制器 + 真实 PriceFieldResponseAdvice + 真实 Jackson 走 MockMvc; advice 的 finance:read_write 故意与 insight 判定相反,
 * 证明结果只跟 insight 判定走 (修前: 有 finance 写权的无价用户看得到金额, 有价但无 finance 写权的用户金额被 advice 置空)。
 */
class SmartBIUploadDataPriceMaskContractTest {
    private static final AuthenticatedActor ACTOR = new AuthenticatedActor(
            AuthenticatedActorType.FACTORY_USER, 9L, "F006", "sales_manager");

    private final DynamicAnalysisService analysis = mock(DynamicAnalysisService.class);
    private final SmartBiPgExcelUploadRepository uploads = mock(SmartBiPgExcelUploadRepository.class);
    private Map<String, Object> storedRow;
    /** 终审 F1: 销售额 / 毛利 / 总价 / 应收 都不在旧金额词表里, 允许名单下必须一样被遮。 */
    private static final List<String> HEADERS = List.of("产品", "日期", "数量", "销售额", "毛利", "总价", "应收", "成本金额");
    private static final List<String> AMOUNTS = List.of("销售额", "毛利", "总价", "应收", "成本金额");

    @AfterEach
    void cleanup() { PriceSensitiveContext.clear(); }

    private MockMvc mvc(boolean insightAllows, boolean adviceFinanceWrite) {
        PriceSensitiveContext.clear();
        PermissionService permissions = mock(PermissionService.class);
        UserRepository users = mock(UserRepository.class);
        User actor = new User();
        actor.setId(9L);
        actor.setFactoryId("F006");
        when(users.findByIdAndFactoryId(9L, "F006")).thenReturn(Optional.of(actor));
        when(permissions.hasPermission(actor, PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)).thenReturn(adviceFinanceWrite);
        when(permissions.hasPermission(actor, PriceFieldResponseAdvice.FINANCE_READ_PERMISSION)).thenReturn(adviceFinanceWrite);
        PriceFieldResponseAdvice advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users);

        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
                .registerModule(new PriceSensitiveJacksonConfig().priceSensitiveJacksonModule());
        SmartBIUploadController controller = new SmartBIUploadController(mock(ExcelDynamicParserService.class),
                mock(SmartBIUploadFlowService.class), mock(PythonSmartBIClient.class), mock(PythonSmartBIConfig.class),
                mapper, analysis, uploads);
        insight = mock(InsightPriceAccess.class);
        when(insight.current("F006")).thenReturn(true); // Both F006 readers pass the module read gate.
        when(insight.currentUpload("F006")).thenReturn(insightAllows);
        ReflectionTestUtils.setField(controller, "insightPrices", insight);

        when(uploads.findById(9L)).thenReturn(Optional.of(
                SmartBiPgExcelUpload.builder().id(9L).factoryId("F006").build()));
        when(analysis.getFieldDefinitions(9L)).thenReturn(HEADERS.stream().map(SmartBIUploadDataPriceMaskContractTest::field).toList());
        storedRow = new LinkedHashMap<>();
        storedRow.put("产品", "鸡腿");
        storedRow.put("日期", "2026-01");
        storedRow.put("数量", 120);
        storedRow.put("销售额", 3200.57);
        storedRow.put("毛利", 8123.45);
        storedRow.put("总价", "6,431.27");
        storedRow.put("应收", 5129.83);
        storedRow.put("成本金额", "7,654.32");
        when(analysis.getDataPage("F006", 9L, 0, 50)).thenReturn(new PageImpl<>(List.of(
                SmartBiDynamicData.builder().rowData(storedRow).build())));
        return MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(advice)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
    }

    private static DynamicAnalysisService.FieldDefinitionDTO field(String name) {
        DynamicAnalysisService.FieldDefinitionDTO dto = new DynamicAnalysisService.FieldDefinitionDTO();
        dto.setOriginalName(name);
        return dto;
    }

    private InsightPriceAccess insight;

    @Test
    void upload5306KeepsEightDimensionsAndMeasuresAndMasksFiveColumns() throws Exception {
        for (String tier : List.of("viewer", "1551", "failure", "mixed")) {
            boolean visible = tier.equals("1551");
            MockMvc client = mvc(visible, false);
            if (tier.equals("failure")) when(insight.currentUpload("F006")).thenThrow(new IllegalStateException());
            var headers = List.of("订单日期", "产品名称", "产品编码", "客户名称", "省份", "区域", "销售数量",
                    "销售单价", "销售金额", "销售成本", "销售毛利", "金额单位", "币种");
            var values = List.of("2026-12-14", "鸡腿", "P00123", "华东食品", "浙江", "华东", 3,
                    10, 30, 18, 12, "万元", "CNY");
            storedRow.clear();
            for (int i = 0; i < headers.size(); i++) storedRow.put(headers.get(i), values.get(i));
            var next = new LinkedHashMap<>(storedRow);
            next.put("币种", "人民币");
            if (tier.equals("mixed")) next.put("客户名称", "¥1,234");
            when(analysis.getFieldDefinitions(9L)).thenReturn(headers.stream().map(name -> {
                var dto = field(name);
                dto.setStandardName(name.equals("币种") ? "currency_code" : name);
                dto.setSemanticType(name.equals("销售数量") ? "measure" : "dimension");
                return dto;
            }).toList());
            when(analysis.getDataPage("F006", 9L, 0, 50)).thenReturn(new PageImpl<>(List.of(
                    SmartBiDynamicData.builder().rowData(storedRow).build(),
                    SmartBiDynamicData.builder().rowData(next).build())));
            var hidden = new java.util.ArrayList<>(headers.subList(7, 12));
            if (tier.equals("mixed")) hidden.add(0, "客户名称");
            if (visible) hidden.clear();
            var result = fetch(client).andExpect(jsonPath("$.data.maskedColumns").value(hidden));
            for (int index = 0; index < 2; index++) {
                var expected = new LinkedHashMap<>(index == 0 ? storedRow : next);
                hidden.forEach(key -> expected.put(key, null));
                if (index == 0) expected.put("客户名称", "华东食品");
                result.andExpect(jsonPath("$.data.data[" + index + "]").value(expected));
            }
        }
    }

    @Test
    void metadataDenialsStayColumnWideButInvalidValuesAreLocal() throws Exception {
        MockMvc client = mvc(false, false);
        var customer = field("客户名称");
        customer.setStandardName("cost");
        var region = field("区域");
        region.setSemanticType("measure");
        var status = field("状态");
        status.setFieldType("STRING");
        var fields = List.of(customer, region, status, field("产品编码"), field("币种"), field("备注"), field("网点"));
        when(analysis.getFieldDefinitions(9L)).thenReturn(fields);
        var first = Map.<String, Object>of("客户名称", "甲", "区域", "华东", "状态", "完成", "产品编码", "SKU-01",
                "币种", "USD", "备注", "自由文本", "网点", "北站");
        for (String amount : List.of("USD-120", "UYW-120", "DEM-120", "1,234", "QA_COST_120", "￥５６", "120.50")) {
            var second = new LinkedHashMap<>(first);
            second.put("产品编码", amount);
            second.put("币种", "说明");
            second.put("备注", "三点五万");
            when(analysis.getDataPage("F006", 9L, 0, 50)).thenReturn(new PageImpl<>(List.of(
                    SmartBiDynamicData.builder().rowData(first).build(),
                    SmartBiDynamicData.builder().rowData(second).build())));
            var hidden = List.of("客户名称", "区域", "产品编码", "币种", "备注");
            var result = fetch(client).andExpect(jsonPath("$.data.maskedColumns", contains(hidden.toArray())));
            for (int index = 0; index < 2; index++) {
                var expected = new LinkedHashMap<>(first);
                hidden.forEach(key -> expected.put(key, null));
                if (index == 0) {
                    expected.put("产品编码", "SKU-01");
                    expected.put("币种", "USD");
                    expected.put("备注", "自由文本");
                }
                result.andExpect(jsonPath("$.data.data[" + index + "]").value(expected));
            }
        }
    }

    @Test
    void viewerKeepsOperatingColumnsButNeverMonetaryAliases() throws Exception {
        MockMvc client = mvc(false, false);
        var headers = List.of("ID", "单号", "output_quantity", "规格", "spec", "", "订单号", "金额ID",
                "成本编号", "price_id", "销售收入", "客户编号", "批次号", "币种");
        var values = List.of(123, "QA-D01", 12.5, "500g", "10kg", "华东", 789, 321,
                654, 888, 98765, 222, "B-01", "XCG");
        storedRow.clear();
        for (int i = 0; i < headers.size(); i++) storedRow.put(headers.get(i), values.get(i));
        when(analysis.getFieldDefinitions(9L)).thenReturn(headers.stream().map(name -> {
            var dto = field(name);
            if (name.equals("客户编号")) dto.setStandardName("revenue");
            return dto;
        }).toList());
        var hidden = headers.subList(7, 12);
        var expected = new LinkedHashMap<>(storedRow);
        hidden.forEach(key -> expected.put(key, null));
        fetch(client).andExpect(jsonPath("$.data.maskedColumns", contains(hidden.toArray())))
                .andExpect(jsonPath("$.data.data[0]").value(expected));
    }

    @Test
    void viewerRejectsAmountLikeDimensionsAcrossRows() throws Exception {
        MockMvc client = mvc(false, false);
        var headers = List.of("日期", "客户", "区域", "", "规格", "门店", "批次号");
        when(analysis.getFieldDefinitions(9L)).thenReturn(headers.stream()
                .map(SmartBIUploadDataPriceMaskContractTest::field).toList());
        var first = Map.<String, Object>of("日期", "2026/12/14", "客户", "甲", "区域", "华北",
                "", "文本", "规格", "500g", "门店", "一号店", "批次号", "B-01");
        var second = Map.<String, Object>of("日期", "1200/30", "客户", "三万", "区域", "一千二百",
                "", 98765, "规格", "￥123", "门店", "一号店", "批次号", "USD-01");
        when(analysis.getDataPage("F006", 9L, 0, 50)).thenReturn(new PageImpl<>(List.of(
                SmartBiDynamicData.builder().rowData(first).build(),
                SmartBiDynamicData.builder().rowData(second).build())));
        var hidden = List.of("日期", "客户", "区域", "", "规格", "批次号");
        var expected = new LinkedHashMap<>(first);
        hidden.forEach(key -> expected.put(key, null));
        var visible = new LinkedHashMap<>(first);
        visible.put("", null);
        fetch(client).andExpect(jsonPath("$.data.maskedColumns", contains(hidden.toArray())))
                .andExpect(jsonPath("$.data.data[0]").value(visible))
                .andExpect(jsonPath("$.data.data[1]").value(expected));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "1200/12,2025-12",
            "8000-5,2026年",
            "3000年,2025/12/31",
            "2025/02/29,2024/02/29",
            "2026年4月31日,2026年4月30日",
            "2025-02-29 12:30,2024-02-29 12:30",
            "三万块,一号店",
            "约三万,三楼",
            "三万元整,一号店",
            "共一千二百,三楼",
            "成本三万,一号店",
            "单价五十,三楼",
            "利润两万,二期",
            "成本五,十号店",
            "单价三,十一楼",
            "利润二,第十二层",
            "三万多,十区",
            "三万余,十号线",
            "三点五万,十一路",
            "五十块,十栋",
            "九十九块,十室",
            "三万块钱,十班",
            "大约三万,十组",
            "五块,十车间",
            "伍拾余,十线",
            "三点五,十二店",
            "十字路口,十二期",
            "2月30日,12月3日",
            "13月,2月29日",
            "4月31日,12月",
            "合计三万左右,三楼",
            "廿五,廿五号",
            "卅八,卅八楼",
            "卌,卌期",
            "廿一世纪,一号店",
            "三万号,五十期",
            "一千二百组,十三楼",
            "二亿区,二期",
            "五千店,一百店",
            "壹仟线,十线",
            "一百二十层,三成",
            "三万号,二十三楼",
            "一千二百组,二十一号",
            "预算三万,一百店",
            "一百二层,二百号",
            "九百九号,二十一号",
            "四百二楼,二十三楼",
            "五佰一店,五佰店",
            "发票五,发票组",
            "应收八,应收部门",
            "工资五,工资组",
            "销售额三,销售部",
            "总额六,合计",
            "实付七,已支付",
            "应付九,财务组",
            "费用二,费用组",
            "成本三成,三成",
    })
    void viewerChecksDimensionCells(String amount, String visible) throws Exception {
        MockMvc client = mvc(false, false);
        storedRow.clear();
        storedRow.put("客户", amount);
        storedRow.put("区域", visible);
        when(analysis.getFieldDefinitions(9L)).thenReturn(List.of(field("客户"), field("区域")));
        fetch(client).andExpect(jsonPath("$.data.maskedColumns", contains("客户")))
                .andExpect(jsonPath("$.data.data[0].客户").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.data[0].区域").value(visible));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "pagato cinquecento euro,consegna lunedì",
            "dieci euro,note for driver",
            "five hundred dollars,nota: urgente",
            "mille euro,one-way street",
            "twenty USD,twenty boxes",
            "prezzo duemila,duemila pezzi",
            "COST ONE MILLION,one million units",
            "VENTI EUR,venti ordini",
            "twelve pounds,one eurozone office",
            "ventidue euro,venti ordini",
            "trentacinque euro,trentacinque pezzi",
            "quarantotto EUR,euro area",
            "novantanove dollari,USD account",
            "ventuno euro,the euro zone",
            "trentotto euro,twenty-two boxes",
            "cinquantatré euro,cinquantatré ordini",
            "sessantasei EUR,euro ventilato",
            "settantuno EUR,settantuno pezzi",
            "ottantotto euro,ottantotto scatole",
            "twenty-two dollars,twenty-two boxes",
            "forty five euros,forty five boxes",
            "euro venti,euro area",
            "USD twenty,USD account",
            "EUR cinquecento,the euro zone",
            "€ venti,venti ordini",
            "euro 20,trentacinque pezzi",
            "EUR ventotto,EUR ventilazione",
            "USD twenty-two,USD toolbox",
            "euro novantatré,euro ventina",
            // Restricted uploads mask even ambiguous currency and number-word pairs.
            "EUR sei cadauno,consegna lunedì",
            "euro due l'uno,consegna lunedì",
            "EUR tre IVA inclusa,consegna lunedì",
            "euro sei più IVA,consegna lunedì",
            "euro tre circa,consegna lunedì",
            "EUR due kg,consegna lunedì",
            "euro uno e cinquanta,consegna lunedì",
            "EUR due per pezzo,consegna lunedì",
            "euro sei al kg,consegna lunedì",
            "€ tre/kg,consegna lunedì",
            "USD two each,consegna lunedì",
            "EUR sei a pezzo,consegna lunedì",
            "USD due next week,consegna lunedì",
            "EUR una tantum,consegna lunedì",
            "quanti euro sei disposto,consegna lunedì",
            "l'euro un tempo,consegna lunedì",
            "EUR uno dei,consegna lunedì",
            "euro due,consegna lunedì",
            "EUR sei,consegna lunedì",
    })
    void viewerMasksSpelledAmountsInNota(String amount, String visible) throws Exception {
        MockMvc client = mvc(false, false);
        when(analysis.getFieldDefinitions(9L)).thenReturn(List.of(field("nota"), field("remark")));
        storedRow.clear();
        storedRow.put("nota", amount);
        storedRow.put("remark", visible);
        fetch(client).andExpect(jsonPath("$.data.maskedColumns", contains("nota")))
                .andExpect(jsonPath("$.data.data[0].nota").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.data[0].remark").value(visible));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "€due", "€sei al kg", "$twenty", "£tre", "¥cinquecento",
            "due€", "venti €", "€ due", "EUR€due", "₹tre", "sei₩", "₿cinquecento"
    })
    void currencySymbolWordsRespectVisibility(String note) throws Exception {
        // The upload cell also rejects any Sc. Exercise the prose check independently.
        org.junit.jupiter.api.Assertions.assertEquals(Boolean.TRUE,
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                        SmartBIUploadController.class, "spelledAmount", note));
        viewerMasksSpelledAmountsInNota(note, "Roma");
        MockMvc client = mvc(true, false);
        when(analysis.getFieldDefinitions(9L)).thenReturn(List.of(field("nota")));
        storedRow.clear();
        storedRow.put("nota", note);
        fetch(client).andExpect(jsonPath("$.data.maskedColumns", empty()))
                .andExpect(jsonPath("$.data.data[0].nota").value(note));
    }

    @Test
    void authorizedViewerKeepsAmbiguousCurrencyNote() throws Exception {
        MockMvc client = mvc(true, false);
        when(analysis.getFieldDefinitions(9L)).thenReturn(List.of(field("nota")));
        storedRow.clear();
        storedRow.put("nota", "USD due next week");
        fetch(client).andExpect(jsonPath("$.data.maskedColumns", empty()))
                .andExpect(jsonPath("$.data.data[0].nota").value("USD due next week"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"备注", "Note", "Notes", "Remark", "Remarks", "Nota"})
    void viewerChecksNotesAsDimensions(String name) throws Exception {
        MockMvc client = mvc(false, false);
        when(analysis.getFieldDefinitions(9L)).thenReturn(List.of(field(name), field("其他列")));
        storedRow.clear();
        storedRow.put("其他列", "2025-12");
        for (String value : List.of("2025-12", "正常")) {
            storedRow.put(name, value);
            fetch(client).andExpect(jsonPath("$.data.maskedColumns", contains("其他列")))
                    .andExpect(jsonPath("$.data.data[0].其他列").value(org.hamcrest.Matchers.nullValue()))
                    .andExpect(jsonPath("$.data.data[0]." + name).value(value));
        }
        storedRow.put(name, "三点五万");
        fetch(client).andExpect(jsonPath("$.data.data[0]." + name).value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void viewerKeepsPhysicalSpecsOnly() throws Exception {
        MockMvc client = mvc(false, false);
        when(analysis.getFieldDefinitions(9L)).thenReturn(List.of(field("spec"), field("规格")));
        for (String spec : List.of("1,000g", "2斤", "2两", "2市斤", "2公斤", "2克", "2千克", "2小时", "3分钟", "4批", "5卷", "6托盘", "7秒", "8度", "9kWh")) {
            storedRow.clear();
            storedRow.put("spec", spec);
            storedRow.put("规格", "1,000元");
            fetch(client).andExpect(jsonPath("$.data.maskedColumns", contains("规格")))
                    .andExpect(jsonPath("$.data.data[0].spec").value(spec))
                    .andExpect(jsonPath("$.data.data[0].规格").value(org.hamcrest.Matchers.nullValue()));
        }
    }

    @Test
    void amountHintVetoesRegisteredCode() throws Exception {
        MockMvc client = mvc(false, true);
        storedRow.clear();
        storedRow.put("ID", 123);
        storedRow.put("费用编号", 98765);
        when(analysis.getFieldDefinitions(9L)).thenReturn(List.of(field("ID"), field("费用编号")));
        try (var registry = mockStatic(SmartBIUploadController.class, CALLS_REAL_METHODS)) {
            registry.when(() -> SmartBIUploadController.registeredDimension("费用编号")).thenReturn(true);
            fetch(client).andExpect(jsonPath("$.data.maskedColumns", contains("费用编号")))
                    .andExpect(jsonPath("$.data.data[0].ID").value(123))
                    .andExpect(jsonPath("$.data.data[0].费用编号").value(org.hamcrest.Matchers.nullValue()));
            registry.verify(() -> SmartBIUploadController.registeredDimension("费用编号"), atLeastOnce());
        }
    }

    private ResultActions fetch(MockMvc mvc) throws Exception {
        return mvc.perform(get("/api/mobile/F006/smart-bi/uploads/9/data")
                        .requestAttr("userId", 9L).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, ACTOR))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
    }

    @Test
    void withoutInsightPricePermissionAmountColumnsAreNullAndFlaggedEvenIfAdviceWouldShowThem() throws Exception {
        ResultActions result = fetch(mvc(false, true))
                .andExpect(jsonPath("$.data.priceRestricted").value(true))
                .andExpect(jsonPath("$.data.maskedColumns", contains(AMOUNTS.toArray())))
                // 阳性: 数量与维度照常
                .andExpect(jsonPath("$.data.data[0].产品").value("鸡腿"))
                .andExpect(jsonPath("$.data.data[0].日期").value("2026-01"))
                .andExpect(jsonPath("$.data.data[0].数量").value(120))
                .andExpect(jsonPath("$.data.headers", contains(HEADERS.toArray())));
        for (String amount : AMOUNTS) {
            result.andExpect(jsonPath("$.data.data[0]." + amount).value(org.hamcrest.Matchers.nullValue()));
        }
        // R1: only $.data — the envelope timestamp carries nanos that can contain any digit run.
        String body = new ObjectMapper().readTree(result.andReturn().getResponse()
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).get("data").toString();
        for (String leaked : List.of("3200.57", "8123.45", "6,431.27", "5129.83", "7,654.32")) {
            assertThat(body).as("amount %s leaked", leaked).doesNotContain(leaked);
        }
        // 只在副本上置空, 不改实体
        assertThat(storedRow).containsEntry("销售额", 3200.57).containsEntry("成本金额", "7,654.32");
    }

    @Test
    void withInsightPricePermissionAmountsStayVisibleEvenIfAdviceFinanceGateWouldStripThem() throws Exception {
        fetch(mvc(true, false))
                .andExpect(jsonPath("$.data.priceRestricted").value(false))
                .andExpect(jsonPath("$.data.maskedColumns", empty()))
                .andExpect(jsonPath("$.data.data[0].销售额").value(3200.57))
                .andExpect(jsonPath("$.data.data[0].毛利").value(8123.45))
                .andExpect(jsonPath("$.data.data[0].总价").value("6,431.27"))
                .andExpect(jsonPath("$.data.data[0].应收").value(5129.83))
                .andExpect(jsonPath("$.data.data[0].成本金额").value("7,654.32"))
                .andExpect(jsonPath("$.data.data[0].数量").value(120));
    }

    @Test
    void legacyAndNewRowsUseUploadPermissionEvenWithModuleRead() throws Exception {
        for (boolean visible : List.of(false, true)) {
            for (boolean legacy : List.of(false, true)) {
                MockMvc client = mvc(visible, visible);
                storedRow.clear();
                if (legacy) storedRow.putAll(Map.of("材料", 800, "人工", 250, "设备", 150, "其他", 50));
                storedRow.putAll(Map.of("材料成本", 800, "人工成本", 250, "设备成本", 150, "其他成本", 50,
                        "总成本", 1250, "销售单价", 81.48, "销售金额", 81.48, "销售数量", 1));
                when(analysis.getFieldDefinitions(9L)).thenReturn(legacy ? List.of() :
                        storedRow.keySet().stream().map(SmartBIUploadDataPriceMaskContractTest::field).toList());
                ResultActions result = fetch(client)
                        .andExpect(jsonPath("$.data.priceRestricted").value(!visible))
                        .andExpect(jsonPath("$.data.data[0].销售数量").value(1));
                for (String key : storedRow.keySet()) {
                    if (key.equals("销售数量")) continue;
                    if (visible) result.andExpect(jsonPath("$.data.data[0]." + key).value(storedRow.get(key)));
                    else result.andExpect(jsonPath("$.data.data[0]." + key).value(org.hamcrest.Matchers.nullValue()))
                            .andExpect(jsonPath("$.data.maskedColumns", org.hamcrest.Matchers.hasItem(key)));
                }
            }
        }
    }

    @Test
    void uploadSpecUsesDefaultPriceRoles() throws Exception {
        checkUpload("department_admin", null, null, true);
        checkUpload("sales_manager", null, null, true);
        checkUpload("finance_manager", null, null, true);
        checkUpload("viewer", null, null, false);
    }

    @Test
    void uploadSpecHonorsFactoryRevocationAndPersonalGrant() throws Exception {
        checkUpload("department_admin", "finance_manager", null, false);
        checkUpload("viewer", "finance_manager", "19", false);
        checkUpload("viewer", "finance_manager", "9", true);
    }

    private void checkUpload(String role, String roles, String grants, boolean expected) throws Exception {
        var users = mock(UserRepository.class);
        var permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        var repo = mock(FactoryThresholdRepository.class);
        String key = ThresholdKeys.PROCUREMENT_PERMISSION_PRICE_VIEW;
        when(repo.findByFactoryIdAndThresholdKey(eq("F006"), anyString())).thenAnswer(call -> {
            String requested = call.getArgument(1);
            String value = key.equals(requested) ? roles :
                    requested.equals(ThresholdKeys.personalGrantKey(key)) ? grants : null;
            if (value == null) return Optional.empty();
            var row = new FactoryThreshold();
            row.setFactoryId("F006");
            row.setThresholdKey(requested);
            row.setThresholdValue(value);
            row.setEnabled(true);
            return Optional.of(row);
        });
        ReflectionTestUtils.setField(permissions, "thresholdResolver", new ThresholdResolverServiceImpl(repo));
        ReflectionTestUtils.setField(permissions, "userRepository", users);
        var actor = new User();
        actor.setId(9L);
        actor.setFactoryId("F006");
        actor.setRoleCode(role);
        actor.setIsActive(true);
        when(users.findByIdAndFactoryId(9L, "F006")).thenReturn(Optional.of(actor));
        var access = new InsightPriceAccess(users, new com.cretas.aims.security.PriceVisibility(permissions));
        var controller = new InternalPermissionCheckController(permissions, users);
        ReflectionTestUtils.setField(controller, "insightPrices", access);
        if ("department_admin".equals(role) && roles == null) {
            assertThat(access.checkPriceAndFinanceColumns("F006", 9L, role)).isFalse();
        }
        var client = MockMvcBuilders.standaloneSetup(controller).build();
        client.perform(get("/api/internal/permissions/insight-price-view")
                        .param("factoryId", "F006").param("userId", "9")
                        .param("role", role).param("spec", "UPLOAD"))
                .andExpect(status().isOk()).andExpect(header().string("X-Insight-Price-Spec", "UPLOAD"))
                .andExpect(jsonPath("$.data.allowed").value(expected));
        try (var ignored = AuthenticatedActor.trustedAsyncScope(new AuthenticatedActor(
                AuthenticatedActorType.FACTORY_USER, 9L, "F006", role))) {
            assertThat(access.currentUpload("F006")).as(role).isEqualTo(expected);
            assertThat(access.currentUpload("OTHER")).isFalse();
        }
        assertThat(access.check("F006", 9L, "dispatcher", InsightPriceAccess.UPLOAD_PERMISSION)).isFalse();
        actor.setIsActive(false);
        assertThat(access.check("F006", 9L, role, InsightPriceAccess.UPLOAD_PERMISSION)).isFalse();
    }

    @Test
    void uploadSpecIndependentOfModuleAndFinanceGrants() throws Exception {
        var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class);
        var user = new User();
        user.setId(9L);
        user.setFactoryId("F006");
        user.setRoleCode("viewer");
        user.setIsActive(true);
        when(users.findByIdAndFactoryId(9L, "F006")).thenReturn(Optional.of(user));
        var access = new InsightPriceAccess(users, new com.cretas.aims.security.PriceVisibility(permissions));
        var controller = new InternalPermissionCheckController(permissions, users);
        ReflectionTestUtils.setField(controller, "insightPrices", access);
        var client = MockMvcBuilders.standaloneSetup(controller).build();
        for (boolean module : List.of(true, false)) {
            when(permissions.hasConfiguredPermission(eq(user), eq("sales:read"), anySet())).thenReturn(module);
            assertThat(access.check("F006", 9L, "viewer")).isEqualTo(module);
            for (boolean finance : List.of(false, true)) {
                when(permissions.hasPermission(user, PriceFieldResponseAdvice.FINANCE_READ_PERMISSION)).thenReturn(finance);
                assertThat(access.checkPriceAndFinanceColumns("F006", 9L, "viewer")).isEqualTo(module && finance);
                client.perform(get("/api/internal/permissions/insight-price-view")
                                .param("factoryId", "F006").param("userId", "9")
                                .param("role", "viewer").param("spec", "UPLOAD"))
                        .andExpect(status().isOk()).andExpect(header().string("X-Insight-Price-Spec", "UPLOAD"))
                        .andExpect(jsonPath("$.data.allowed").value(false));
                assertThat(access.checkPriceAndFinanceColumns("F006", 9L, "finance_manager")).isFalse();
            }
        }
    }

    @Test
    void monetaryFieldDefinitionOverridesAQuantityAlias() throws Exception {
        MockMvc client = mvc(false, false);
        var quantity = field("数量");
        quantity.setFormatPattern("0.00元");
        when(analysis.getFieldDefinitions(9L)).thenReturn(List.of(quantity));
        fetch(client).andExpect(jsonPath("$.data.maskedColumns", org.hamcrest.Matchers.hasItem("数量")))
                .andExpect(jsonPath("$.data.data[0].数量").value(org.hamcrest.Matchers.nullValue()));
        assertThat(storedRow).containsEntry("数量", 120);
    }

    @Test
    void insightCheckFailureFailsClosed() throws Exception {
        mvc(true, true); // stubs uploads/analysis
        InsightPriceAccess broken = mock(InsightPriceAccess.class);
        when(broken.currentUpload("F006")).thenThrow(new IllegalStateException("boom"));
        SmartBIUploadController controller = new SmartBIUploadController(mock(ExcelDynamicParserService.class),
                mock(SmartBIUploadFlowService.class), mock(PythonSmartBIClient.class), mock(PythonSmartBIConfig.class),
                new ObjectMapper(), analysis, uploads);
        ReflectionTestUtils.setField(controller, "insightPrices", broken);
        var response = controller.getUploadData("F006", 9L, 0, 50).getBody();
        assertThat(response).isNotNull();
        assertThat(response.getData().isPriceRestricted()).isTrue();
        assertThat(response.getData().getData().get(0)).containsEntry("销售额", null).containsEntry("数量", 120);
    }
}
