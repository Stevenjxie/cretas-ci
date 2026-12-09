package com.cretas.aims.controller;

import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.entity.User;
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
        InsightPriceAccess insight = mock(InsightPriceAccess.class);
        when(insight.current("F006")).thenReturn(insightAllows);
        ReflectionTestUtils.setField(controller, "insightPrices", insight);

        when(uploads.findById(9L)).thenReturn(Optional.of(
                SmartBiPgExcelUpload.builder().id(9L).factoryId("F006").build()));
        when(analysis.getFieldDefinitions(9L)).thenReturn(List.of(field("产品"), field("数量"), field("销售额"), field("成本金额")));
        storedRow = new LinkedHashMap<>();
        storedRow.put("产品", "鸡腿");
        storedRow.put("数量", 120);
        storedRow.put("销售额", 3200.5);
        storedRow.put("成本金额", "1,234.50");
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

    private ResultActions fetch(MockMvc mvc) throws Exception {
        return mvc.perform(get("/api/mobile/F006/smart-bi/uploads/9/data")
                        .requestAttr("userId", 9L).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, ACTOR))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
    }

    @Test
    void withoutInsightPricePermissionAmountColumnsAreNullAndFlaggedEvenIfAdviceWouldShowThem() throws Exception {
        fetch(mvc(false, true))
                .andExpect(jsonPath("$.data.priceRestricted").value(true))
                .andExpect(jsonPath("$.data.maskedColumns", contains("销售额", "成本金额")))
                .andExpect(jsonPath("$.data.data[0].销售额").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.data[0].成本金额").value(org.hamcrest.Matchers.nullValue()))
                // 阳性: 非金额列照常
                .andExpect(jsonPath("$.data.data[0].产品").value("鸡腿"))
                .andExpect(jsonPath("$.data.data[0].数量").value(120))
                .andExpect(jsonPath("$.data.headers", contains("产品", "数量", "销售额", "成本金额")));
        // 只在副本上置空, 不改实体
        assertThat(storedRow).containsEntry("销售额", 3200.5).containsEntry("成本金额", "1,234.50");
    }

    @Test
    void withInsightPricePermissionAmountsStayVisibleEvenIfAdviceFinanceGateWouldStripThem() throws Exception {
        fetch(mvc(true, false))
                .andExpect(jsonPath("$.data.priceRestricted").value(false))
                .andExpect(jsonPath("$.data.maskedColumns", empty()))
                .andExpect(jsonPath("$.data.data[0].销售额").value(3200.5))
                .andExpect(jsonPath("$.data.data[0].成本金额").value("1,234.50"))
                .andExpect(jsonPath("$.data.data[0].数量").value(120));
    }

    @Test
    void insightCheckFailureFailsClosed() throws Exception {
        mvc(true, true); // stubs uploads/analysis
        InsightPriceAccess broken = mock(InsightPriceAccess.class);
        when(broken.current("F006")).thenThrow(new IllegalStateException("boom"));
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
