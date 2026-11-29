package com.cretas.aims.service.execution;

import com.cretas.aims.ai.capability.FactoryBusinessTypeResolver;
import com.cretas.aims.ai.capability.FactoryCapabilityPackSelector;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.production.ProductionDemandQueryTool;
import com.cretas.aims.ai.tool.impl.report.ReportCostQueryTool;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.controller.DigitalCrewController;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.skill.SkillDefinition;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionLine;
import com.cretas.aims.entity.ProductionLineCapacityConfig;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.crew.DigitalCrewDelegationLock;
import com.cretas.aims.entity.crew.DigitalCrewWorkItem;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionLineCapacityConfigRepository;
import com.cretas.aims.repository.ProductionLineRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.crew.DigitalCrewDelegationLockRepository;
import com.cretas.aims.repository.crew.DigitalCrewMemberSettingRepository;
import com.cretas.aims.repository.crew.DigitalCrewRoleMappingRepository;
import com.cretas.aims.repository.crew.DigitalCrewSettingLogRepository;
import com.cretas.aims.repository.crew.DigitalCrewWorkItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.repository.smartbi.SmartBiSkillRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.ToolRouterService;
import com.cretas.aims.service.crew.DigitalCrewService;
import com.cretas.aims.service.impl.IntentExecutorServiceImpl;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.service.intent.flywheel.FlywheelDecisionAnalysis;
import com.cretas.aims.service.intent.flywheel.IntentFlywheelRecorder;
import com.cretas.aims.service.intent.flywheel.IntentFlywheelTurnContext;
import com.cretas.aims.service.skill.impl.SkillExecutorImpl;
import com.cretas.aims.service.skill.impl.SkillRegistryImpl;
import com.cretas.aims.service.skill.impl.SkillRouterServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 2026-11-17 F006 数字班组实测 (BP 截图) 的识别问题, 跑在产品真实入口
 * {@code POST /api/mobile/{factoryId}/digital-crew/members/{member}/ask} ({@link DigitalCrewController#ask})
 * → 真实 {@link DigitalCrewService} → 门面 {@link IntentExecutorServiceImpl} → 流式管线。
 *
 * <p>真的: 控制器、数字班组服务、门面、流式管线、编排器步骤、真实短语表 / 闲聊护栏 / 飞轮痕迹与来源分析。
 * 桩: 决策层识别结果 (外部模型)、工具分发 (只记下收到的意图)、权限、仓库。
 */
@DisplayName("数字班组 ask 入口: 2026-11-17 F006 识别问题回归")
class DigitalCrewRecognitionFixesEntryContractTest {

    private static final String FACTORY = "F006";
    private static final long USER = 1707L;
    private static final String ROLE = "viewer";
    private static final String MODEL_INTENT = "REPORT_DASHBOARD_OVERVIEW";

    // ------------------------------------------------------------------ 问题一: 复合 / 带条件的句子不走短语快捷

    @ParameterizedTest(name = "{0}「{1}」")
    @CsvSource(delimiter = '|', value = {
            "keeper|现在牛前腱还有多少库存？",
            "clerk|这个月销售额多少，哪个客户买得最多？"})
    @DisplayName("带条件 / 多个子问 → 不被句中短语截走, 交给决策层")
    void conditionedOrCompoundSentenceIsLeftToTheDecisionLayer(String member, String input) throws Exception {
        StreamTurnCollectorEntryParityContractTest.Harness h = harness();
        String phraseCode = h.knowledgeBase.matchPhrase(input.toLowerCase().trim(), "FACTORY").orElse(null);
        assertThat(phraseCode).as("前提: 真实短语表会命中这句 (改前就是被它截走的)").isNotNull();
        h.intent(phraseCode, phraseCode, phraseCode.toLowerCase(), ToolExecutor.AccessMode.READ);
        h.recognizerAnswers(answer(input, h.readIntent));

        Run run = ask(h, member, input);

        assertThat(h.recognitionCalls()).as("交给了决策层").isEqualTo(1);
        assertThat(h.executedIntents).as("执行的是决策层定的意图, 不是短语 %s", phraseCode)
                .containsExactly(MODEL_INTENT);
        assertThat(run.view.intentCode()).isEqualTo(MODEL_INTENT);
    }

    @Test
    @DisplayName("急单复合句 (#1884 有意放行): 只能由 SCHEDULING_RUSH_ORDER_ANALYSIS 接, 不落到其它短语, 也不经决策层")
    void rushOrderCompoundSentenceIsTakenOnlyByTheRushIntent() throws Exception {
        StreamTurnCollectorEntryParityContractTest.Harness h = harness();
        String input = "周五要交 2 吨酱牛肉急单，原料够不够，产线排不排得开？";
        String phraseCode = h.knowledgeBase.matchPhrase(input.toLowerCase().trim(), "FACTORY").orElse(null);
        assertThat(phraseCode).as("前提: 真实短语表会命中这句").isEqualTo("SCHEDULING_RUSH_ORDER_ANALYSIS");
        var rush = h.intent(phraseCode, phraseCode, phraseCode.toLowerCase(), ToolExecutor.AccessMode.READ);
        h.recognizerAnswers(answer(input, rush));

        Run run = ask(h, "planner", input);

        assertThat(h.executedIntents).as("只被急单意图接, 不是别的短语").containsExactly("SCHEDULING_RUSH_ORDER_ANALYSIS");
        assertThat(run.view.intentCode()).isEqualTo("SCHEDULING_RUSH_ORDER_ANALYSIS");
    }

    @Test
    @DisplayName("库存查询经识别，飞轮记录意图码")
    void plainPhraseUsesRecognitionAndFlywheelRecordsItsIntent() throws Exception {
        StreamTurnCollectorEntryParityContractTest.Harness h = harness();
        String input = "库存查询";

        var inventory = h.intent("REPORT_INVENTORY", "库存报表", "report_inventory", ToolExecutor.AccessMode.READ);
        h.recognizerAnswers(answer(input, inventory));
        Run run = ask(h, "keeper", input);

        assertThat(h.recognitionCalls()).isEqualTo(1);
        assertThat(h.executedIntents).containsExactly("REPORT_INVENTORY");
        assertThat(run.turns).as("飞轮这一轮被记了").hasSize(1);
        FlywheelDecisionAnalysis.Decision d = FlywheelDecisionAnalysis.analyse(run.turns.get(0), null);
        assertThat(d.source()).isEqualTo("RULE");
        assertThat(d.intentCode()).as("改前为空").isEqualTo("REPORT_INVENTORY");
    }

    @Test
    @DisplayName("句首时间词不算条件 (P1-A): 「上个月毛利率多少？」照走短语, 工具按原话解析时间; 「本月」标题错在格式化 (ReportPeriodLabelContractTest)")
    void leadingTimeWordKeepsThePhraseShortcut() throws Exception {
        StreamTurnCollectorEntryParityContractTest.Harness h = harness();
        String input = "上个月毛利率多少？";
        String phraseCode = h.knowledgeBase.matchPhrase(input.toLowerCase().trim(), "FACTORY").orElseThrow();
        var report = h.intent(phraseCode, phraseCode, phraseCode.toLowerCase(), ToolExecutor.AccessMode.READ);
        h.recognizerAnswers(answer(input, report));
        List<String> inputsSeenByTool = new ArrayList<>();
        org.mockito.Mockito.doAnswer(inv -> {
            com.cretas.aims.dto.ai.IntentExecuteRequest r = inv.getArgument(2);
            inputsSeenByTool.add(r.getUserInput());
            AIIntentConfig seen = inv.getArgument(3);
            h.executedIntents.add(seen.getIntentCode());
            return com.cretas.aims.dto.ai.IntentExecuteResponse.builder().intentRecognized(true)
                    .intentCode(seen.getIntentCode()).status("SUCCESS").formattedText("ok").build();
        }).when(h.toolDispatch).executeWithTool(any(), anyString(), any(), any(), any(), any(), any());

        ask(h, "accountant", input);

        assertThat(h.recognitionCalls()).isEqualTo(1);
        assertThat(h.executedIntents).containsExactly(phraseCode);
        assertThat(inputsSeenByTool).as("工具拿到的是带「上个月」的原话").containsExactly(input);
    }

    @ParameterizedTest(name = "「{0}」")
    @CsvSource({"本月营收", "上月净利率", "本周发货"})
    @DisplayName("#1813 终审 M1: 时间词开头的短语一字不差说出来, 照走短语快捷 (改前剩下「营收」被拒)")
    void timePrefixedPhraseSpokenVerbatimStillShortcuts(String input) throws Exception {
        StreamTurnCollectorEntryParityContractTest.Harness h = harness();
        java.util.Map.Entry<String, String> hit = h.knowledgeBase.matchPhraseHit(input, "FACTORY").orElse(null);
        assertThat(hit).as("前提: 真实短语表命中这句").isNotNull();
        assertThat(hit.getKey()).as("前提: 命中的就是这条时间词开头的短语本身").isEqualTo(input);
        var report = h.intent(hit.getValue(), hit.getValue(), hit.getValue().toLowerCase(), ToolExecutor.AccessMode.READ);
        h.recognizerAnswers(answer(input, report));

        ask(h, "accountant", input);

        assertThat(h.recognitionCalls()).isEqualTo(1);
        assertThat(h.executedIntents).containsExactly(hit.getValue());
    }

    // ------------------------------------------------------------------ 问题六: 出成率是业务问法, 不进闲聊 / 本地兜底

    @Test
    @DisplayName("「酱牛肉这个月的出成率怎么样？」早期判成通用问法时也交给识别, 不进闲聊模型")
    void yieldRateQuestionGoesToRecognitionNotChat() throws Exception {
        StreamTurnCollectorEntryParityContractTest.Harness h = harness();
        String input = "酱牛肉这个月的出成率怎么样？";
        org.mockito.Mockito.doReturn(QuestionType.GENERAL_QUESTION).when(h.knowledgeBase).detectQuestionType(input);
        h.chatReplies("出成率一般在 60% 左右。");
        AIIntentConfig yield = h.intent("REPORT_BATCH_YIELD_RANK", "批次出成率排行", "report_batch_yield_rank",
                ToolExecutor.AccessMode.READ);
        h.recognizerAnswers(answer(input, yield));

        ask(h, "accountant", input);

        assertThat(h.llmChatCalls()).as("没交给闲聊模型").isZero();
        assertThat(h.recognitionCalls()).isEqualTo(1);
        assertThat(h.executedIntents).containsExactly("REPORT_BATCH_YIELD_RANK");
    }

    // ------------------------------------------------------------------ 11-19: 「X 成本怎么构成」不进闲聊

    @ParameterizedTest(name = "「{0}」")
    @CsvSource(delimiter = '|', value = {"酱卤牛肉成本怎么构成|1", "酱卤牛肉的成本构成|1", "酱卤牛肉成本是怎么算的|1",
            "演示·酱卤牛肉250g 的成本是怎么构成的？|1"})
    @DisplayName("成本构成问法 → 执行成本查询, 不进闲聊兜底 (改前答「需要先查一下真实数据…」)")
    void costCompositionQuestionGoesToRecognitionNotChat(String input, int expectedRecognitionCalls) throws Exception {
        StreamTurnCollectorEntryParityContractTest.Harness h = harness();
        // 线上实测早期问题类型就是通用问法 (这才会走到「业务问法不进闲聊」的判定)
        org.mockito.Mockito.doReturn(QuestionType.GENERAL_QUESTION).when(h.knowledgeBase).detectQuestionType(input);
        h.chatReplies("需要先查一下真实数据，请您说明想查哪一项。");
        AIIntentConfig cost = h.intent("COST_QUERY", "成本查询", "report_cost_query", ToolExecutor.AccessMode.READ);
        registerCostCatalog(h);
        h.recognizerAnswers(answer(input, cost));

        Run run = ask(h, "accountant", input);

        assertThat(h.llmChatCalls()).as("没交给闲聊模型").isZero();
        // 每句走哪条路是确定的: 句中带「成本怎么构成/怎么算」短语的由早期短语路由定成本查询 (0 次识别), 其余经决策层 (1 次)
        assertThat(h.recognitionCalls()).as("识别次数按路径精确断言").isEqualTo(expectedRecognitionCalls);
        assertThat(h.executedIntents).containsExactly("COST_QUERY");
        assertThat(run.view.intentCode()).isEqualTo("COST_QUERY");
    }

    @Test
    @DisplayName("阴性对照: 「怎么降低成本」是咨询, 仍走闲聊 (只放行成本构成/怎么算, 没有把咨询全放进识别)")
    void howToReduceCostIsStillConsultation() throws Exception {
        StreamTurnCollectorEntryParityContractTest.Harness h = harness();
        String input = "酱卤牛肉成本怎么降低";
        org.mockito.Mockito.doReturn(QuestionType.GENERAL_QUESTION).when(h.knowledgeBase).detectQuestionType(input);
        h.chatReplies("可以从原料采购和出成率入手。");
        h.recognizerAnswers(PythonDecisionResponses.read("advice", input));

        ask(h, "accountant", input);

        assertThat(h.llmChatCalls()).as("咨询句照旧进闲聊").isEqualTo(1);
        assertThat(h.recognitionCalls()).isEqualTo(1);
    }

    @Test
    @DisplayName("成本构成短语和带产品名的完整问句均直达成本查询")
    void barePhraseAndNamedCompositionShortcut() throws Exception {
        StreamTurnCollectorEntryParityContractTest.Harness bare = harness();
        var bareCost = bare.intent("COST_QUERY", "成本查询", "report_cost_query", ToolExecutor.AccessMode.READ);
        bare.recognizerAnswers(answer("成本怎么构成", bareCost));
        ask(bare, "accountant", "成本怎么构成");
        assertThat(bare.recognitionCalls()).isEqualTo(1);
        assertThat(bare.executedIntents).containsExactly("COST_QUERY");

        StreamTurnCollectorEntryParityContractTest.Harness named = harness();
        String input = "酱卤牛肉成本怎么构成";
        assertThat(named.knowledgeBase.matchPhrase(input.toLowerCase(), "FACTORY")).as("前提: 句中短语会命中").contains("COST_QUERY");
        var namedCost = named.intent("COST_QUERY", "成本查询", "report_cost_query", ToolExecutor.AccessMode.READ);
        registerCostCatalog(named);
        named.recognizerAnswers(answer(input, namedCost));
        ask(named, "accountant", input);
        assertThat(named.recognitionCalls()).isEqualTo(1);
        assertThat(named.executedIntents).containsExactly("COST_QUERY");
    }

    @ParameterizedTest
    @CsvSource({"什么产品的成本怎么算", "请帮我算人工成本怎么算", "乙厂牛肉成本怎么算", "酱卤牛肉11月的成本怎么算"})
    void unconfirmedOrQualifiedCostQuestionsKeepTheDecisionPath(String input) throws Exception {
        var h = harness();
        h.intent("COST_QUERY", "成本查询", "report_cost_query", ToolExecutor.AccessMode.READ);
        registerCostCatalog(h);
        h.recognizerAnswers(answer(input, h.readIntent));

        var response = h.sendThroughFacade(com.cretas.aims.dto.ai.IntentExecuteRequest.builder()
                .userInput(input).mode("READ").build());

        assertThat(h.recognitionCalls()).isEqualTo(1);
        assertThat(h.executedIntents).containsExactly(MODEL_INTENT);
        assertThat(response.getIntentCode()).isEqualTo(MODEL_INTENT);
    }

    private static void registerCostCatalog(StreamTurnCollectorEntryParityContractTest.Harness h) {
        var catalog = mock(ProductTypeRepository.class);
        var beef = new ProductType();
        beef.setId("PT-BEEF");
        beef.setName("演示·酱卤牛肉250g");
        when(catalog.findByFactoryIdAndIsActiveTrue(FACTORY)).thenReturn(List.of(beef));
        var cost = new ReportCostQueryTool();
        ReflectionTestUtils.setField(cost, "productTypeRepository", catalog);
        when(h.toolRegistry.getExecutor(cost.getToolName())).thenReturn(Optional.of(cost));
    }

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource(delimiter = '|', value = {
            "DEMO-20261105-SO-001 这单到哪了？|ORDER_STATUS|order_query",
            "需要，查一下 7 天内到期的批次|MATERIAL_EXPIRING_ALERT|material_expiring_alert",
            "这周有哪些原料快过期了|MATERIAL_EXPIRING_ALERT|material_expiring_alert",
            "这周有哪些原料快过期了？该怎么处理？|MATERIAL_DISPOSAL_RECOMMENDATION|material_disposal_recommendation"})
    void completeBusinessQuestionsUseTheReadToolThroughExecute(String input, String intent, String tool) throws Exception {
        StreamTurnCollectorEntryParityContractTest.Harness h = harness();
        var readIntent = h.intent(intent, intent, tool, ToolExecutor.AccessMode.READ);
        h.recognizerAnswers(answer(input, readIntent));

        var response = h.sendThroughFacade(com.cretas.aims.dto.ai.IntentExecuteRequest.builder()
                .userInput(input).mode("READ").build());

        assertThat(h.recognitionCalls()).isEqualTo(1);
        assertThat(h.executedIntents).containsExactly(intent);
        assertThat(response.getIntentCode()).isEqualTo(intent);
    }

    @Test
    void productionDemandQuestionUsesItsBoundSkillInsteadOfTheShiftKeyword() throws Exception {
        assertProductionDemandReply("", "bp05.capture", 0, List.of());
    }

    @Test
    void productionDemandTableSurvivesBraceHeavyProductNames() throws Exception {
        assertProductionDemandReply("{常温}{原味}{礼盒}{独立装}", "bp05.braces.capture", 0, List.of());
    }

    @Test
    void productionDemandPrioritizesOverdueOrdersUsingTheFactoryDate() throws Exception {
        assertProductionDemandReply("", "bp05.overdue.capture", 3, List.of());
    }

    @Test
    void productionDemandRetainsOverdueOrdersWhenSomeProductsAreCovered() throws Exception {
        assertProductionDemandReply("", "bp05.covered.capture", 3,
                List.of(inProgressDemandBatch("PT-DUCK", "30.05")));
    }

    @Test
    void productionDemandRetainsOverdueOrdersWhenAllProductsAreCovered() throws Exception {
        assertProductionDemandReply("", "bp05.allCovered.capture", 3, List.of(
                inProgressDemandBatch("PT-DUCK", "30.05"),
                inProgressDemandBatch("PT-CHICKEN", "60"),
                inProgressDemandBatch("PT-BEEF", "100")));
    }

    @ParameterizedTest
    @CsvSource({"26", "5"})
    void productionDemandShowsAtMostFiveOverdueOrdersAndSummarizesTheRest(int orderCount)
            throws Exception {
        assertProductionDemandReply("", "bp05.detail." + orderCount + ".capture", orderCount, List.of());
    }

    private void assertProductionDemandReply(String productSuffix, String captureProperty, int overdueOrderCount,
                                             List<ProductionBatch> batches)
            throws Exception {
        String input = "现在该排什么、排多少？这几个产品排产各要多少人、几个班？";
        String otherInput = "查几个班";
        String code = "PRODUCTION_DEMAND_ANALYSIS";
        StreamTurnCollectorEntryParityContractTest.Harness h = harness();
        AIIntentConfig demand = h.intent(code, "订单缺产分析与排产建议", null, ToolExecutor.AccessMode.READ);
        demand.setIntentCategory("WORKDESK");
        h.recognizerAnswers(answer(input, demand));
        var mapper = new ObjectMapper().findAndRegisterModules();
        var summaryClient = mock(DashScopeClient.class);
        h.useRealSessionServices();
        // Replay the observed model failure shape, including the output that exceeded the 800-character cap.
        String modelOpening = "当前系统共识别出产品需求，inProgressQuantity 和 staffingMissing 为内部字段。\n"
                + "酱卤牛肉。藤椒掌中宝。\n";
        String modelFiller = "订单明细。".repeat(160);
        when(summaryClient.chatFast(anyString(), anyString())).thenReturn(modelOpening
                + modelFiller.substring(0, 794 - modelOpening.length()) + "**资源需求仍在生成。");
        h.workdeskSummarizer = org.mockito.Mockito.spy(new WorkdeskOutputSummarizer(summaryClient, mapper));
        ReflectionTestUtils.setField(h.workdeskSummarizer, "enabled", true);
        ReflectionTestUtils.setField(h.workdeskSummarizer, "maxChars", 800);
        var skills = new SkillRegistryImpl(mock(SmartBiSkillRepository.class), mapper);
        ReflectionTestUtils.setField(skills, "loadDefaults", true);
        ReflectionTestUtils.setField(skills, "skillsDirectory", "classpath:skills/");
        skills.loadSkills();
        assertThat(skills.getSkillForFactory(FACTORY, "production-demand-analysis").getTools())
                .containsExactly("production_demand_query");

        var orders = registerProductionDemandTool(h, mapper, productSuffix, overdueOrderCount, batches);
        // A factory-configured competing keyword Skill exercises the real priority branch.
        var shiftTool = mock(ToolExecutor.class);
        when(shiftTool.getToolName()).thenReturn("shift_fixture_query");
        when(shiftTool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(shiftTool.getParametersSchema()).thenReturn(java.util.Map.of("required", List.of()));
        when(shiftTool.execute(any(), any())).thenReturn("{\"success\":true,\"data\":{\"message\":\"排班日历\"}}");
        when(h.toolRegistry.getExecutor("shift_fixture_query")).thenReturn(Optional.of(shiftTool));
        when(h.toolRegistry.hasExecutor("shift_fixture_query")).thenReturn(true);
        skills.register(SkillDefinition.builder().name("shift-fixture").displayName("排班日历").enabled(true)
                .triggers(List.of(otherInput, input)).tools(List.of("shift_fixture_query")).build());

        var toolRouter = mock(ToolRouterService.class);
        var executor = new SkillExecutorImpl(h.toolRegistry, mock(DashScopeClient.class), mapper);
        when(h.toolRegistry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        ReflectionTestUtils.setField(executor, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(executor, "toolPermissionChain", mock(ToolPermissionChain.class));
        ReflectionTestUtils.setField(executor, "skillRegistry", skills);
        ReflectionTestUtils.setField(executor, "intentConfigManagementService", h.configService);
        try {
            var router = new SkillRouterServiceImpl(skills, executor, h.recognizer, toolRouter);
            ReflectionTestUtils.setField(router, "skillsEnabled", true);
            ReflectionTestUtils.setField(router, "minSkillConfidence", 0.3);
            var routing = new DynamicToolSelectionService(toolRouter, h.toolRegistry, mapper);
            ReflectionTestUtils.setField(routing, "skillRouterService", router);
            ReflectionTestUtils.setField(routing, "skillPreemptMinScore", 0.3);
            ReflectionTestUtils.setField(routing, "configService", h.configService);
            ReflectionTestUtils.setField(routing, "clarificationCandidateService", mock(ClarificationCandidateService.class));
            h.build();
            ReflectionTestUtils.setField(h.sse, "dynamicToolSelectionService", routing);
            var priceView = new com.cretas.aims.security.PriceFieldResponseAdvice();
            ReflectionTestUtils.setField(priceView, "objectMapper", mapper);
            ReflectionTestUtils.setField(priceView, "userRepository", mock(UserRepository.class));
            var formatter = new ResultFormatterServiceImpl();
            ReflectionTestUtils.setField(formatter, "priceView", priceView);
            ReflectionTestUtils.setField(h.sse, "priceView", priceView);
            ReflectionTestUtils.setField(h.sse, "resultFormatterService", formatter);

            var jwt = mock(com.cretas.aims.utils.JwtUtil.class);
            when(jwt.getUserIdFromToken("local-fixture")).thenReturn(USER);
            when(jwt.getRoleFromToken("local-fixture")).thenReturn(ROLE);
            var controller = new AIIntentConfigController(h.recognizer, h.facade(), null, null, null, jwt, h.configService);
            var mvc = MockMvcBuilders.standaloneSetup(controller).build();
            String payload = mvc.perform(post("/api/mobile/{factoryId}/ai-intents/execute", FACTORY)
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, h.actor())
                            .header("Authorization", "Bearer local-fixture")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsString(Map.of("userInput", input, "mode", "READ",
                                    "sessionId", "a26b499c-6b5d-40af-b8f0-d8c3bc02c44a"))))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            // Retain the actual HTTP envelope for the headed local UI check when requested.
            String capture = System.getProperty(captureProperty);
            if (capture != null) {
                Files.writeString(Path.of(capture), payload);
            }
            var response = mapper.readTree(payload).path("data");
            var toolEnvelope = response.path("resultData").path("production_demand_query");
            assertThat(toolEnvelope.path("success").asBoolean()).isTrue();
            var products = toolEnvelope.path("data").path("data").path("products");
            int expectedProducts = 3 - batches.size();
            assertThat(products.isArray()).isTrue();
            assertThat(products.size()).isEqualTo(expectedProducts);
            if (!productSuffix.isEmpty()) {
                String toolText = toolEnvelope.path("data").path("message").asText();
                assertThat(toolText.chars().filter(c -> c == '{' || c == '}').count())
                        .as("排产工具正文的花括号占比超过摘要器的 5%% 阈值")
                        .isGreaterThan(toolText.length() / 20L);
            }
            String text = response.path("formattedText").asText();
            if (overdueOrderCount > 3) {
                assertOverdueOrderDetails(text, overdueOrderCount);
            } else if (overdueOrderCount == 3) {
                String schedulingSummary = expectedProducts == 0 ? "待交量已有在产批次覆盖，无需新排产。"
                        : "建议安排 " + expectedProducts + " 个产品生产。";
                assertThat(text).as("工厂已到 11 月 21 日，UTC 及默认工厂时区仍是 11 月 20 日")
                        .startsWith("有 3 笔待交订单已逾期。" + schedulingSummary)
                        .containsSubsequence("客户与订单",
                                "上海连锁餐饮 SO-OLD（2026-11-17，已逾期 4 天）待交 卤鸭 10 盒",
                                "杭州团餐中心 SO-MIDDLE（2026-11-19，已逾期 2 天）待交 卤鸭 19.05 盒",
                                "苏州精品商超 SO-RECENT（2026-11-20，已逾期 1 天）待交 卤鸭 1 盒、藤椒掌中宝 60 kg")
                        .doesNotContain("已逾期 0 天");
                if (expectedProducts == 0) {
                    assertThat(text).doesNotContain("| 产品 |")
                            .contains("先查看在产批次何时能完成，再联系逾期订单的客户确认能否改期或先补发一部分。");
                } else {
                    assertThat(text).containsSubsequence(
                            "| 藤椒掌中宝 | 60 kg | 1 个班、每班 3 人 | 2026-11-20，已逾期 1 天 |",
                            "| 酱卤牛肉 | 100 kg | 2 个班、每班 3 人 | 2026-11-21 |",
                            "客户与订单", "南京食品经销商 SO-TODAY 待交 100 kg（2026-11-21）",
                            "先联系逾期订单的客户，确认能否改期或先补发一部分，再按交期安排其余订单。");
                }
                if (expectedProducts == 3) {
                    assertThat(text).containsSubsequence(
                            "| 卤鸭 | 30.05 盒 | 班次待估、人数待定（缺该产品按「盒」计的产线小时产能） | 2026-11-17，已逾期 4 天 |",
                            "| 藤椒掌中宝 |");
                } else {
                    assertThat(text).doesNotContain("| 卤鸭 |");
                }
            } else {
                assertThat(text)
                    .as("execute 保留三行排产表")
                    .isEqualTo("""
                            建议安排 3 个产品生产。

                            | 产品 | 排多少 | 几人几班 | 最早交期 |
                            | --- | --- | --- | --- |
                            | 酱卤牛肉 | 100 kg | 2 个班、每班 3 人 | 2026-11-23 |
                            | 藤椒掌中宝 | 60 kg | 1 个班、每班 3 人 | 2026-11-23 |
                            | 卤鸭 | 30.05 盒 | 班次待估、人数待定（缺该产品按「盒」计的产线小时产能） | 2026-11-23 |

                            客户与订单

                            酱卤牛肉：SO-STAFFING 待交 100 kg（2026-11-23）。产线：熟食线。

                            藤椒掌中宝：SO-STAFFING 待交 60 kg（2026-11-23）。产线：熟食线。

                            卤鸭：SO-STAFFING 待交 30.05 盒（2026-11-23）。产线：未配置产线。小数来自订单待交量和在产量的原始记录。

                            （排产量已扣除发货量和在产量。人数按产线配置，班次按每班 8 小时估算。）

                            先核对最早交期，再确认产线和班次。人数或班次待定的，补齐表中缺项后再排。"""
                            .replace("酱卤牛肉", "酱卤牛肉" + productSuffix)
                            .replace("藤椒掌中宝", "藤椒掌中宝" + productSuffix)
                            .replace("卤鸭", "卤鸭" + productSuffix))
                    .doesNotContain("已逾期");
            }
            assertThat(text).doesNotContain("*", "...", "个人次班次", "inProgressQuantity", "staffingMissing", "当前系统");
            assertThat(response.path("message").asText()).isEqualTo(text);
            verify(h.workdeskSummarizer).apply(any(), org.mockito.ArgumentMatchers.eq(FACTORY));
            org.mockito.Mockito.verifyNoInteractions(summaryClient);
            assertThat(response.path("intentCode").asText()).isEqualTo(code);
            assertThat(h.recognitionCalls()).isEqualTo(1);
            verify(orders).findByFactoryIdAndStatusInOrderByCreatedAtDesc(
                    org.mockito.ArgumentMatchers.eq(FACTORY), any(), any());

            h.recognizerAnswers(answer(otherInput, demand));
            org.mockito.Mockito.doReturn(QuestionType.OPERATIONAL_COMMAND)
                    .when(h.knowledgeBase).detectQuestionType(otherInput);
            var other = h.sendThroughFacade(com.cretas.aims.dto.ai.IntentExecuteRequest.builder()
                    .userInput(otherInput).mode("READ").build());
            assertThat(h.recognitionCalls()).isEqualTo(2);
            assertThat(other.getStatus()).isEqualTo("SUCCESS");
            verify(shiftTool).execute(any(), any());
            verify(orders).findByFactoryIdAndStatusInOrderByCreatedAtDesc(
                    org.mockito.ArgumentMatchers.eq(FACTORY), any(), any());
        } finally {
            executor.shutdown();
        }
    }

    private static SalesOrderRepository registerProductionDemandTool(
            StreamTurnCollectorEntryParityContractTest.Harness h, ObjectMapper mapper, String productSuffix,
            int overdueOrderCount, List<ProductionBatch> batches) {
        var orders = mock(SalesOrderRepository.class);
        var items = mock(SalesOrderItemRepository.class);
        var caps = mock(ProductionLineCapacityConfigRepository.class);
        var lines = mock(ProductionLineRepository.class);
        var order = new SalesOrder();
        order.setId("SO-STAFFING");
        order.setOrderNumber("SO-STAFFING");
        order.setRequiredDeliveryDate(LocalDate.of(2026, 11, 23));
        var item = new SalesOrderItem();
        item.setProductTypeId("PT-BEEF");
        item.setProductName("酱卤牛肉" + productSuffix);
        item.setQuantity(new BigDecimal("100"));
        item.setUnit("kg");
        var capacity = new ProductionLineCapacityConfig();
        capacity.setProductionLineId("LINE-1");
        capacity.setCapacityPerHour(BigDecimal.TEN);
        capacity.setCapacityUnit(ProductionLineCapacityConfig.CapacityUnit.KG);
        var line = new ProductionLine();
        line.setName("熟食线");
        line.setStandardWorkers(3);
        var chicken = new SalesOrderItem();
        chicken.setProductTypeId("PT-CHICKEN");
        chicken.setProductName("藤椒掌中宝" + productSuffix);
        chicken.setQuantity(new BigDecimal("60"));
        chicken.setUnit("kg");
        var duck = new SalesOrderItem();
        duck.setProductTypeId("PT-DUCK");
        duck.setProductName("卤鸭" + productSuffix);
        duck.setQuantity(new BigDecimal("30.05"));
        duck.setUnit("盒");
        List<SalesOrder> fixtureOrders;
        if (overdueOrderCount > 3) {
            fixtureOrders = largeOverdueOrderFixture(items, overdueOrderCount, item, chicken);
        } else if (overdueOrderCount == 3) {
            var today = demandOrder("SO-TODAY", "南京食品经销商", 21);
            var recent = demandOrder("SO-RECENT", "苏州精品商超", 20);
            var middle = demandOrder("SO-MIDDLE", "杭州团餐中心", 19);
            var old = demandOrder("SO-OLD", "上海连锁餐饮", 17);
            fixtureOrders = List.of(today, recent, middle, old);
            when(items.findBySalesOrderId(today.getId())).thenReturn(List.of(item));
            when(items.findBySalesOrderId(recent.getId())).thenReturn(List.of(chicken, duckDemand("1")));
            when(items.findBySalesOrderId(middle.getId())).thenReturn(List.of(duckDemand("19.05")));
            when(items.findBySalesOrderId(old.getId())).thenReturn(List.of(duckDemand("10")));
        } else {
            fixtureOrders = List.of(order);
            when(items.findBySalesOrderId(order.getId())).thenReturn(List.of(item, chicken, duck));
        }
        when(orders.findByFactoryIdAndStatusInOrderByCreatedAtDesc(
                org.mockito.ArgumentMatchers.eq(FACTORY), any(), any())).thenReturn(fixtureOrders);
        when(caps.findEffectiveForProduct(org.mockito.ArgumentMatchers.eq(FACTORY),
                anyString(), any())).thenReturn(List.of(capacity));
        when(lines.findByIdAndFactoryIdAndDeletedAtIsNull("LINE-1", FACTORY)).thenReturn(Optional.of(line));
        var tool = new ProductionDemandQueryTool();
        com.cretas.aims.security.CostAndOrderScopeTestSupport.allowFactoryOrders(tool, FACTORY);
        var settingsRepository = mock(FactorySettingsRepository.class);
        var settings = new FactorySettings();
        settings.setTimezone("Asia/Tokyo");
        when(settingsRepository.findByFactoryId(FACTORY)).thenReturn(Optional.of(settings));
        ReflectionTestUtils.setField(tool, "factorySettingsRepository", settingsRepository);
        ReflectionTestUtils.setField(tool, "clock", Clock.fixed(Instant.parse("2026-11-20T15:30:00Z"), ZoneOffset.UTC));
        ReflectionTestUtils.setField(tool, "salesOrderRepository", orders);
        ReflectionTestUtils.setField(tool, "salesOrderItemRepository", items);
        var batchRepository = mock(ProductionBatchRepository.class);
        when(batchRepository.findByFactoryIdAndCreatedAtAfter(org.mockito.ArgumentMatchers.eq(FACTORY), any()))
                .thenReturn(batches);
        ReflectionTestUtils.setField(tool, "productionBatchRepository", batchRepository);
        ReflectionTestUtils.setField(tool, "productionLineRepository", lines);
        ReflectionTestUtils.setField(tool, "capacityConfigRepository", caps);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        when(h.toolRegistry.hasExecutor(tool.getToolName())).thenReturn(true);
        return orders;
    }

    private static List<SalesOrder> largeOverdueOrderFixture(SalesOrderItemRepository items, int orderCount,
                                                            SalesOrderItem beef, SalesOrderItem chicken) {
        beef.setQuantity(new BigDecimal("4"));
        beef.setDeliveredQuantity(BigDecimal.ONE);
        chicken.setQuantity(BigDecimal.ONE);
        var orders = new ArrayList<SalesOrder>();
        for (int days = 1; days <= orderCount; days++) {
            var order = new SalesOrder();
            order.setId("SO-LONG-" + days);
            order.setOrderNumber(order.getId());
            order.setCustomerName("客户" + days);
            order.setRequiredDeliveryDate(LocalDate.of(2026, 11, 21).minusDays(days));
            var duck = duckDemand("2.50");
            duck.setDeliveredQuantity(new BigDecimal("0.25"));
            if (orderCount == 26 && days == 2) {
                duck.setUnit("袋");
            }
            when(items.findBySalesOrderId(order.getId()))
                    .thenReturn(days == 1 ? List.of(beef, duck, chicken) : List.of(beef, duck));
            orders.add(order);
        }
        return orders;
    }

    private static void assertOverdueOrderDetails(String reply, int orderCount) {
        String beefTotal = orderCount == 26 ? "78" : "15";
        String duckTotal = orderCount == 26 ? "58.5" : "11.25";
        LocalDate earliest = LocalDate.of(2026, 11, 21).minusDays(orderCount);
        String dateLabel = earliest + "，已逾期 " + orderCount + " 天";
        assertThat(reply).startsWith("有 " + orderCount + " 笔待交订单已逾期。建议安排 3 个产品生产。")
                .containsSubsequence(
                        "| 酱卤牛肉 | " + beefTotal + " kg | 1 个班、每班 3 人 | " + dateLabel + " |",
                        "| 卤鸭 | " + duckTotal + " 盒 | 班次待估、人数待定（缺该产品按「盒」计的产线小时产能） | "
                                + dateLabel + " |",
                        "| 藤椒掌中宝 | 1 kg | 1 个班、每班 3 人 | 2026-11-20，已逾期 1 天 |",
                        "客户与订单");
        var shownOrders = reply.lines().filter(line -> line.contains(" SO-LONG-")).toList();
        assertThat(shownOrders).as("逐笔逾期订单明细").hasSize(5);
        for (int offset = 0; offset < 5; offset++) {
            int days = orderCount - offset;
            assertThat(shownOrders.get(offset)).startsWith("客户" + days + " SO-LONG-" + days
                    + "（" + LocalDate.of(2026, 11, 21).minusDays(days) + "，已逾期 " + days + " 天）待交 ")
                    .contains("酱卤牛肉 3 kg", "卤鸭 2.25 盒");
        }
        var summaries = reply.lines().filter(line -> line.startsWith("另有 ")).toList();
        if (orderCount == 26) {
            assertThat(summaries).containsExactly("另有 21 笔逾期订单，合计 64 kg、45 盒、2.25 袋。");
            assertThat(reply).containsSubsequence(shownOrders.getLast(), summaries.getFirst());
        } else {
            assertThat(summaries).isEmpty();
        }
    }

    private static ProductionBatch inProgressDemandBatch(String productId, String quantity) {
        var batch = new ProductionBatch();
        batch.setProductTypeId(productId);
        batch.setStatus(ProductionBatchStatus.IN_PROGRESS);
        batch.setPlannedQuantity(new BigDecimal(quantity));
        return batch;
    }

    private static SalesOrder demandOrder(String number, String customer, int day) {
        var order = new SalesOrder();
        order.setId(number);
        order.setOrderNumber(number);
        order.setCustomerName(customer);
        order.setRequiredDeliveryDate(LocalDate.of(2026, 11, day));
        return order;
    }

    private static SalesOrderItem duckDemand(String quantity) {
        var item = new SalesOrderItem();
        item.setProductTypeId("PT-DUCK");
        item.setProductName("卤鸭");
        item.setQuantity(new BigDecimal(quantity));
        item.setUnit("盒");
        return item;
    }

    // ------------------------------------------------------------------ 对照: 现在好的两句不能变差

    @ParameterizedTest(name = "{0}「{1}」→ {2}")
    @CsvSource(delimiter = '|', value = {
            "accountant|演示·酱卤牛肉250g 的成本是怎么构成的？|COST_QUERY",
            "clerk|演示·南京食品经销商的订单发货了吗？|SHIPMENT_QUERY"})
    @DisplayName("阳性对照: 成本构成 / 发货查询照常落到决策层定的意图并执行")
    void goodSentencesStayGood(String member, String input, String intentCode) throws Exception {
        StreamTurnCollectorEntryParityContractTest.Harness h = harness();
        AIIntentConfig intent = h.intent(intentCode, intentCode, intentCode.toLowerCase(), ToolExecutor.AccessMode.READ);
        h.recognizerAnswers(answer(input, intent));

        Run run = ask(h, member, input);

        assertThat(h.executedIntents).containsExactly(intentCode);
        assertThat(run.view.intentCode()).isEqualTo(intentCode);
        assertThat(h.llmChatCalls()).isZero();
    }

    // ------------------------------------------------------------------ harness

    private record Run(DigitalCrewService.AskView view, List<IntentFlywheelTurnContext.Turn> turns) { }

    private static StreamTurnCollectorEntryParityContractTest.Harness harness() {
        return new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE);
    }

    private static IntentMatchResult answer(String input, AIIntentConfig intent) {
        return IntentMatchResult.builder().userInput(input).bestMatch(intent)
                .matchMethod(IntentMatchResult.MatchMethod.SEMANTIC).confidence(0.93)
                .requiresConfirmation(false).questionType(QuestionType.OPERATIONAL_COMMAND).build();
    }

    private static Run ask(StreamTurnCollectorEntryParityContractTest.Harness h, String member, String input)
            throws Exception {
        IntentExecutorServiceImpl facade = h.facade();
        IntentFlywheelRecorder recorder = mock(IntentFlywheelRecorder.class);
        List<IntentFlywheelTurnContext.Turn> turns = new ArrayList<>();
        doAnswer(inv -> {
            turns.add(inv.getArgument(5));
            return null;
        }).when(recorder).recordTurn(any(), any(), any(), any(), any(), any(), anyLong());
        ReflectionTestUtils.setField(facade, "flywheelRecorder", recorder);

        DigitalCrewWorkItemRepository items = mock(DigitalCrewWorkItemRepository.class);
        when(items.saveAndFlush(any())).thenAnswer(inv -> {
            DigitalCrewWorkItem w = inv.getArgument(0);
            w.setId(77L);
            return w;
        });
        DigitalCrewDelegationLockRepository locks = mock(DigitalCrewDelegationLockRepository.class);
        when(locks.existsById(anyString())).thenReturn(true);
        when(locks.lockForUpdate(anyString(), anyString())).thenReturn(Optional.of(new DigitalCrewDelegationLock()));
        UserRepository users = mock(UserRepository.class);
        User me = new User();
        me.setId(USER);
        when(users.findById(USER)).thenReturn(Optional.of(me));
        DigitalCrewService crew = new DigitalCrewService(items, mock(DigitalCrewMemberSettingRepository.class),
                mock(DigitalCrewRoleMappingRepository.class), mock(DigitalCrewSettingLogRepository.class),
                locks, users, mock(PermissionService.class), facade, h.recognizer,
                mock(PreviewTokenService.class), mock(FactoryCapabilityPackSelector.class),
                mock(FactoryBusinessTypeResolver.class), mock(com.cretas.aims.service.crew.DigitalCrewExecutionGate.class),
                mock(PlatformTransactionManager.class));
        DigitalCrewController controller = new DigitalCrewController(crew);
        MockHttpServletRequest http = new MockHttpServletRequest();
        AuthenticatedActor actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, FACTORY, ROLE);
        http.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
        DigitalCrewService.AskView view;
        try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            view = controller.ask(FACTORY, member, new DigitalCrewController.AskRequest(input, "web-session-1"), http)
                    .getData();
        }
        return new Run(view, turns);
    }
}
