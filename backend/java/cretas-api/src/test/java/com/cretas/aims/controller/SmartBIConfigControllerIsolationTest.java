package com.cretas.aims.controller;

import com.cretas.aims.dto.smartbi.ConfigOperationResult;
import com.cretas.aims.dto.smartbi.CreateIncentiveRuleRequest;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.smartbi.SmartBiChartTemplate;
import com.cretas.aims.entity.smartbi.SmartBiDictionary;
import com.cretas.aims.entity.smartbi.SmartBiIncentiveRule;
import com.cretas.aims.entity.smartbi.SmartBiMetricFormula;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.smartbi.SmartBiAlertThresholdRepository;
import com.cretas.aims.repository.smartbi.SmartBiChartTemplateRepository;
import com.cretas.aims.repository.smartbi.SmartBiDictionaryRepository;
import com.cretas.aims.repository.smartbi.SmartBiIncentiveRuleRepository;
import com.cretas.aims.repository.smartbi.SmartBiMetricFormulaRepository;
import com.cretas.aims.service.smartbi.DataSourceRegistryService;
import com.cretas.aims.service.smartbi.SmartBIConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import com.cretas.aims.dto.common.ApiResponse;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 🔒 多租户隔离守卫单测 (2026-06-17) — 镜像 PR #982 (ScheduledTaskController) 跨厂拒绝用例。
 *
 * <p>背景: {@link SmartBIConfigController} 路径被 {@code JwtAuthInterceptor} 的
 * path-factoryId gate 排除 (path 第一段 = smartbi-config 不是 factoryId)。修复前:
 * <ul>
 *   <li>list 端点不按 caller 工厂过滤 → 读泄露别家工厂配置 + id 泄露;</li>
 *   <li>by-id 写端点 {@code findById(id)} 不校验 {@code existing.factoryId == caller工厂}
 *       → 跨租户篡改 AI 意图路由 / 告警阈值 / 激励规则(提成/薪酬) / 字段映射 / 指标公式 / 图表模板。</li>
 * </ul>
 *
 * <p>策略: 平台角色 (platform_admin/super_admin) 跨工厂 + 可改 global, by design;
 * 工厂级角色只能读/改本厂 或 global(null) 的配置, 改 global → 平台专属 403, 改别家 → 403。
 */
@DisplayName("🔒 SmartBIConfig 多租户隔离守卫")
class SmartBIConfigControllerIsolationTest {

    private SmartBIConfigService configService;
    private DataSourceRegistryService dataSourceService;
    private SmartBiAlertThresholdRepository alertThresholdRepository;
    private SmartBiIncentiveRuleRepository incentiveRuleRepository;
    private SmartBiDictionaryRepository dictionaryRepository;
    private SmartBiMetricFormulaRepository metricFormulaRepository;
    private SmartBiChartTemplateRepository chartTemplateRepository;

    private SmartBIConfigController controller;

    @BeforeEach
    void setUp() {
        configService = mock(SmartBIConfigService.class);
        dataSourceService = mock(DataSourceRegistryService.class);
        alertThresholdRepository = mock(SmartBiAlertThresholdRepository.class);
        incentiveRuleRepository = mock(SmartBiIncentiveRuleRepository.class);
        dictionaryRepository = mock(SmartBiDictionaryRepository.class);
        metricFormulaRepository = mock(SmartBiMetricFormulaRepository.class);
        chartTemplateRepository = mock(SmartBiChartTemplateRepository.class);

        controller = new SmartBIConfigController(
                configService, dataSourceService,
                alertThresholdRepository, incentiveRuleRepository,
                dictionaryRepository, metricFormulaRepository, chartTemplateRepository);
    }

    /** 工厂级角色 (F001) 的请求。 */
    private static MockHttpServletRequest factoryReq(String factoryId) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setAttribute("role", "factory_super_admin");
        r.setAttribute("factoryId", factoryId);
        return r;
    }

    /** 平台角色请求 — 跨工厂 by design。 */
    private static MockHttpServletRequest platformReq() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setAttribute("role", "platform_admin"); r.setAttribute(com.cretas.aims.security.AuthenticatedActor.REQUEST_ATTRIBUTE, new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.PLATFORM_ADMIN, 1L, "PLATFORM", "platform_admin"));
        r.setAttribute("factoryId", "F001");
        return r;
    }

    // ==================== by-id 写: 跨厂 / global 拒绝 ====================

    @Test
    @DisplayName("旧 SmartBI 意图 PUT 明确退役为 410")
    void updateIntent_retired() {
        ResponseEntity<ApiResponse<ConfigOperationResult>> response =
                controller.updateIntent(factoryReq("F001"), "intent-1", Map.of());

        assertEquals(410, response.getStatusCode().value());
        assertEquals(410, response.getBody().getCode());
    }

    @Test
    @DisplayName("旧 SmartBI 意图 POST/DELETE/reload 全部明确退役为 410")
    void remainingIntentWrites_retired() {
        assertEquals(410, controller.createIntent(factoryReq("F001"), Map.of())
                .getStatusCode().value());
        assertEquals(410, controller.deleteIntent(factoryReq("F001"), "intent-1")
                .getStatusCode().value());
        assertEquals(410, controller.reloadIntents().getStatusCode().value());
    }

    @Test
    @DisplayName("工厂级管理员删别家工厂的激励规则(提成) → 403")
    void deleteIncentiveRule_crossFactory_rejected() {
        SmartBiIncentiveRule other = new SmartBiIncentiveRule();
        other.setId(42L);
        other.setFactoryId("F999");
        when(incentiveRuleRepository.findById(42L)).thenReturn(Optional.of(other));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> controller.deleteIncentiveRule(factoryReq("F001"), 42L),
                "跨工厂删激励规则必须 403");

        assertEquals(403, ex.getCode());
        verify(configService, never()).deleteIncentiveRule(any());
    }

    // ==================== create: 跨厂拒绝 ====================

    @Test
    @DisplayName("工厂级管理员为别家工厂创建激励规则 → 403")
    void createIncentiveRule_crossFactory_rejected() {
        CreateIncentiveRuleRequest req = new CreateIncentiveRuleRequest();
        req.setRuleCode("SALES_TARGET");
        req.setFactoryId("F999"); // 指向别家

        BusinessException ex = assertThrows(BusinessException.class,
                () -> controller.createIncentiveRule(factoryReq("F001"), req),
                "跨工厂创建激励规则必须 403");

        assertEquals(403, ex.getCode());
        verify(configService, never()).createIncentiveRule(any());
    }

    // ==================== list: 过滤别家 + 保留 global ====================

    @Test
    @DisplayName("工厂级管理员 list 意图 → 只返回本厂 + global(null), 排除别家")
    void listIntents_factoryRole_filtersForeignFactory() {
        AIIntentConfig mine = intent("a", "F001");
        AIIntentConfig global = intent("b", null);
        AIIntentConfig foreign = intent("c", "F999");
        when(configService.listIntents(any())).thenReturn(List.of(mine, global, foreign));

        ResponseEntity<ApiResponse<List<AIIntentConfig>>> resp =
                controller.listIntents(factoryReq("F001"), null);

        List<AIIntentConfig> data = resp.getBody().getData();
        assertEquals(2, data.size(), "只保留本厂 + global");
        assertEquals(List.of("a", "b"), data.stream().map(AIIntentConfig::getId).toList(),
                "别家工厂配置必须被过滤掉");
    }

    @Test
    @DisplayName("平台角色 list 意图 → 返回全部 (跨工厂 by design)")
    void listIntents_platformRole_returnsAll() {
        AIIntentConfig mine = intent("a", "F001");
        AIIntentConfig foreign = intent("c", "F999");
        when(configService.listIntents(any())).thenReturn(List.of(mine, foreign));

        ResponseEntity<ApiResponse<List<AIIntentConfig>>> resp =
                controller.listIntents(platformReq(), null);

        assertEquals(2, resp.getBody().getData().size(), "平台角色看全部");
    }

    @Test
    void listIntents_factoryTokenNamingPlatformRole_seesOwnFactoryOnly() {
        AIIntentConfig mine = intent("a", "F001");
        AIIntentConfig foreign = intent("c", "F999");
        when(configService.listIntents(any())).thenReturn(List.of(mine, foreign));
        MockHttpServletRequest request = factoryReq("F001");
        request.setAttribute("role", "platform_admin");
        request.setAttribute(com.cretas.aims.security.AuthenticatedActor.REQUEST_ATTRIBUTE,
                new com.cretas.aims.security.AuthenticatedActor(
                        com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 7L, "F001", "platform_admin"));

        ResponseEntity<ApiResponse<List<AIIntentConfig>>> resp = controller.listIntents(request, null);

        assertEquals(1, resp.getBody().getData().size(), "角色字符串不给跨工厂权限");
    }

    private static AIIntentConfig intent(String id, String factoryId) {
        AIIntentConfig c = new AIIntentConfig();
        c.setId(id);
        c.setFactoryId(factoryId);
        return c;
    }

    // ==================== 新建不借编号改写 / 按指标取模板只给本厂和全局 ====================

    @Test
    @DisplayName("新建字段映射 / 指标公式 / 图表模板时忽略请求体里的编号")
    void creates_dropIdFromBody() {
        ConfigOperationResult ok = ConfigOperationResult.success("T", "CREATE", "ok", 1);
        when(configService.createFieldMapping(any())).thenReturn(ok);
        when(configService.createMetricFormula(any())).thenReturn(ok);
        when(configService.createChartTemplate(any())).thenReturn(ok);
        SmartBiDictionary mapping = new SmartBiDictionary();
        mapping.setId(42L);
        SmartBiMetricFormula formula = new SmartBiMetricFormula();
        formula.setId(42L);
        SmartBiChartTemplate template = new SmartBiChartTemplate();
        template.setId(42L);

        controller.createFieldMapping(factoryReq("F001"), mapping);
        controller.createMetricFormula(factoryReq("F001"), formula);
        controller.createChartTemplate(factoryReq("F001"), template);

        verify(configService).createFieldMapping(
                argThat(m -> m.getId() == null && "F001".equals(m.getFactoryId())));
        verify(configService).createMetricFormula(
                argThat(f -> f.getId() == null && "F001".equals(f.getFactoryId())));
        verify(configService).createChartTemplate(
                argThat(t -> t.getId() == null && "F001".equals(t.getFactoryId())));
    }

    @Test
    @DisplayName("按指标取图表模板: 工厂角色只见本厂和全局, 平台全见")
    void chartTemplatesForMetric_filtered() {
        SmartBiChartTemplate own = new SmartBiChartTemplate();
        own.setFactoryId("F001");
        SmartBiChartTemplate foreign = new SmartBiChartTemplate();
        foreign.setFactoryId("F999");
        SmartBiChartTemplate global = new SmartBiChartTemplate();
        when(configService.getChartTemplatesForMetric("MET")).thenReturn(List.of(own, foreign, global));

        assertEquals(List.of(own, global), controller.getChartTemplatesForMetric(factoryReq("F001"), "MET")
                .getBody().getData());
        assertEquals(3, controller.getChartTemplatesForMetric(platformReq(), "MET").getBody().getData().size());
    }
}
