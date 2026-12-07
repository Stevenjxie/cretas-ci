package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.F006BossQuestionClient;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.impl.crm.CustomerSearchTool;
import com.cretas.aims.ai.tool.impl.factorycatalog.ProductSalesRankingTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.ai.tool.impl.material.MaterialCatalogSearchTool;
import com.cretas.aims.config.ColloquialMappings;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.config.TimeNormalizationRules;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.conversation.ConversationContext;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.material.MaterialBatchListFilter;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.repository.intent.FlywheelMasterDataRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository.SalesRankingRow;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.RawMaterialTypeService;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.impl.QueryPreprocessorServiceImpl;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.service.intent.catalog.ProductSalesRankingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class IntentRetest1124EntryContractTest {
    private static final String FACTORY = "F006";
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @ParameterizedTest
    @ValueSource(strings = {"鲜牛腱", "不存在测试料ZZRET1124"})
    void materialArchiveUsesTheSpokenName(String name) throws Exception {
        var h = harness();
        var directory = mock(FactoryEntityDirectoryRepository.class);
        when(directory.findMaterialRows(FACTORY)).thenReturn(List.of(
                new Object[]{"M1", "鲜牛腱", "RM-01", "肉类", "kg", true},
                new Object[]{"M2", "食品盒", "RM-02", "包装", "个", true}));
        var batchService = mock(MaterialBatchService.class);
        var resolver = new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class));
        var tool = new MaterialBatchQueryTool();
        ReflectionTestUtils.setField(tool, "entityResolver", resolver);
        ReflectionTestUtils.setField(tool, "materialBatchService", batchService);
        var intent = register(h, "MATERIAL_BATCH_QUERY", "原料批次查询", tool);
        h.chatReplies("请搜索物料编码 ZZRET1124。");
        String input = "鲜牛腱".equals(name) ? "查一下物料" + name + "的档案"
                : "查一下" + name + "的物料档案";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).bestMatch(intent)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).confidence(0.99)
                .questionType(QuestionType.OPERATIONAL_COMMAND).build());

        var response = h.send(request(input));

        verify(directory, atLeastOnce()).findMaterialRows(FACTORY);
        verifyNoInteractions(batchService);
        assertThat(tool.getAccessMode()).isEqualTo(ToolExecutor.AccessMode.READ);
        assertThat(response.getIntentCode()).isEqualTo("MATERIAL_BATCH_QUERY");
        assertThat(response.getMessage()).contains(name).doesNotContain("食品盒", "请搜索物料编码");
        if ("鲜牛腱".equals(name)) {
            assertThat(response.getMessage()).contains("RM-01", "kg");
        } else {
            assertThat(response.getMessage()).contains("本厂没有找到");
        }
        assertThat(h.recognitionCalls()).isEqualTo(1);
        assertThat(h.llmChatCalls()).isZero();
    }

    @Test
    void aNamedStockQueryFiltersBatchesBeforePaging() throws Exception {
        var h = harness();
        var directory = mock(FactoryEntityDirectoryRepository.class);
        when(directory.findMaterialRows(FACTORY)).thenReturn(List.<Object[]>of(
                new Object[]{"M1", "鲜牛腱", "RM-01", "肉类", "kg", true}));
        var resolver = new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class));
        var batches = mock(MaterialBatchService.class);
        when(batches.getMaterialBatchList(eq(FACTORY), any(PageRequest.class), any(MaterialBatchListFilter.class)))
                .thenReturn(PageResponse.of(List.of(), 1, 20, 0L));
        var filter = new MaterialBatchListFilter("M1", null, null);
        var tool = new MaterialBatchQueryTool();
        ReflectionTestUtils.setField(tool, "materialBatchService", batches);
        ReflectionTestUtils.setField(tool, "entityResolver", resolver);
        var configured = register(h, "MATERIAL_BATCH_QUERY", "原料批次查询", tool);
        String input = "查看物料鲜牛腱的库存";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).bestMatch(configured)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).confidence(0.99)
                .questionType(QuestionType.OPERATIONAL_COMMAND).build());

        var result = h.send(request(input));

        assertThat(result.getStatus()).isEqualTo("SUCCESS");
        verify(batches).getMaterialBatchList(eq(FACTORY), any(PageRequest.class), eq(filter));
    }

    @ParameterizedTest
    @ValueSource(strings = {"查一下青豆的物料档案", "请问物料青豆的档案是什么", "查询青豆物料的库存",
            "现在青豆还有多少库存", "查询青豆、玉米物料的库存", "查询青豆库存", "查询青豆、玉米库存",
            "看看青豆库存", "查查青豆库存"})
    void namedMaterialQueriesNeverReadUnfilteredBatches(String input) throws Exception {
        var h = harness();
        var directory = mock(FactoryEntityDirectoryRepository.class);
        when(directory.findMaterialRows(FACTORY)).thenReturn(List.of(
                new Object[]{"M1", "青豆", "BEAN-12", "蔬菜", "kg", true},
                new Object[]{"M2", "玉米", "CORN-12", "蔬菜", "kg", true}));
        var batches = mock(MaterialBatchService.class);
        when(batches.getMaterialBatchList(eq(FACTORY), any(PageRequest.class), any(MaterialBatchListFilter.class)))
                .thenReturn(PageResponse.of(List.of(), 1, 20, 0L));
        var tool = new MaterialBatchQueryTool();
        ReflectionTestUtils.setField(tool, "entityResolver",
                new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class)));
        ReflectionTestUtils.setField(tool, "materialBatchService", batches);
        var intent = register(h, "MATERIAL_BATCH_QUERY", "原料批次查询", tool);
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).bestMatch(intent)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).confidence(0.99)
                .questionType(QuestionType.OPERATIONAL_COMMAND).build());

        var response = h.send(request(input));

        if (input.contains("、")) {
            assertThat(response.getMessage()).contains("物料名称");
            verifyNoInteractions(batches);
            verify(directory).findMaterialRows(FACTORY);
        } else if (input.contains("库存")) {
            verify(batches).getMaterialBatchList(eq(FACTORY), any(PageRequest.class),
                    eq(new MaterialBatchListFilter("M1", null, null)));
        } else {
            assertThat(response.getMessage()).contains("青豆", "BEAN-12");
            verifyNoInteractions(batches);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(value = {
            "查询物料的库存|||", "查询过期的原料批次|EXPIRED||", "查询所有仓库的物料库存|||",
            "查看本厂所有物料批次|||", "查询本厂各个仓库内的原料库存|||", "查询全部库存|||",
            "查询过期库存|EXPIRED||", "查询2024年11月的库存||2024-11-01|2024-11-30",
            "看看预留的原料批次|RESERVED||", "查一查过期的原料批次|EXPIRED||"
    }, delimiter = '|')
    void inventoryAndStatusQueriesWithoutAMaterialNameKeepTheirFilters(
            String input, String status, LocalDate from, LocalDate to) throws Exception {
        var h = harness();
        var directory = mock(FactoryEntityDirectoryRepository.class);
        var batches = mock(MaterialBatchService.class);
        when(batches.getMaterialBatchList(eq(FACTORY), any(PageRequest.class), any(MaterialBatchListFilter.class)))
                .thenReturn(PageResponse.of(List.of(), 1, 20, 0L));
        var tool = new MaterialBatchQueryTool();
        ReflectionTestUtils.setField(tool, "entityResolver",
                new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class)));
        ReflectionTestUtils.setField(tool, "materialBatchService", batches);
        var intent = register(h, "MATERIAL_BATCH_QUERY", "原料批次查询", tool);
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).bestMatch(intent)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).confidence(0.99)
                .questionType(QuestionType.OPERATIONAL_COMMAND).build());

        var response = h.send(request(input));

        assertThat(response.getStatus()).isEqualTo("SUCCESS");
        var request = org.mockito.ArgumentCaptor.forClass(PageRequest.class);
        verify(batches).getMaterialBatchList(eq(FACTORY), request.capture(), eq(new MaterialBatchListFilter(null, from, to)));
        assertThat(request.getValue().getStatus()).isEqualTo(status);
        verify(directory).findMaterialRows(FACTORY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"物料青豆更新档案", "客户青禾新增资料", "查询物料青豆的报废风险档案",
            "查询客户青禾的应收风险资料", "查询物料青豆以及查看花生的档案",
            "物料板栗更正档案", "客户海桐补填资料", "查询物料板栗的卫生检测档案",
            "查询客户海桐的履约评价资料", "物料板栗的档案",
            "查询物料板栗的档案和客户海桐的档案"})
    void writeOtherDomainAndCompoundQuestionsReachNormalRecognition(String input) throws Exception {
        var h = harness();
        var material = new MaterialBatchQueryTool();
        var customer = new CustomerSearchTool();
        ReflectionTestUtils.setField(customer, "businessRowScope", mock(com.cretas.aims.security.BusinessRowScope.class));
        var directory = mock(FactoryEntityDirectoryRepository.class);
        when(directory.findMaterialRows(FACTORY)).thenReturn(List.<Object[]>of(
                new Object[]{"M1", "板栗", "NUT-12", "蔬菜", "kg", true}));
        var resolver = new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class));
        var customers = mock(CustomerService.class);
        when(customers.searchCustomersInActorScope(FACTORY, null)).thenReturn(List.of(
                CustomerDTO.builder().id("C-1").name("海桐").customerCode("ARCHIVE-01").isActive(true).build()));
        var batches = mock(MaterialBatchService.class);
        ReflectionTestUtils.setField(material, "entityResolver", resolver);
        ReflectionTestUtils.setField(material, "materialBatchService", batches);
        ReflectionTestUtils.setField(customer, "entityResolver", resolver);
        ReflectionTestUtils.setField(customer, "customerService", customers);
        register(h, "MATERIAL_BATCH_QUERY", "物料批次查询", material);
        register(h, "CUSTOMER_SEARCH", "客户查询", customer);
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).confidence(0.0)
                .matchMethod(IntentMatchResult.MatchMethod.NONE).questionType(QuestionType.OPERATIONAL_COMMAND).build());

        var response = h.send(request(input));

        verify(h.recognizer).recognizeIntentWithConfidence(eq(input), eq(FACTORY), eq(3), any(), any(),
                any(), any(), any(), any());
        verifyNoInteractions(batches);
        assertThat(response.getIntentCode()).isNotIn("MATERIAL_BATCH_QUERY", "CUSTOMER_SEARCH");
        assertThat(material.getAccessMode()).isEqualTo(ToolExecutor.AccessMode.READ);
        assertThat(customer.getAccessMode()).isEqualTo(ToolExecutor.AccessMode.READ);
    }

    @Test
    void aQuotedFullNameWithAConjunctionIsOneLookupTarget() throws Exception {
        var h = harness();
        var directory = mock(FactoryEntityDirectoryRepository.class);
        when(directory.findMaterialRows(FACTORY)).thenReturn(List.<Object[]>of(
                new Object[]{"M9", "研发以及试验用-42", "TEST-42", "配料", "kg", true}));
        var tool = new MaterialBatchQueryTool();
        ReflectionTestUtils.setField(tool, "entityResolver",
                new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class)));
        var intent = register(h, "MATERIAL_BATCH_QUERY", "物料批次查询", tool);
        String input = "查一下物料“研发以及试验用-42”的档案";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).bestMatch(intent)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).confidence(0.99).build());

        var response = h.send(request(input));

        assertThat(response.getMessage()).contains("研发以及试验用-42", "TEST-42");
        verify(directory, atLeastOnce()).findMaterialRows(FACTORY);
        assertThat(h.recognitionCalls()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"查看客户海桐的档案", "请问海桐的客户资料", "查询名叫海桐的客户档案，有同名的请全部列出来"})
    void anExplicitSingleCustomerArchiveUsesTheReadTool(String input) throws Exception {
        var h = harness();
        var customers = mock(CustomerService.class);
        when(customers.searchCustomersInActorScope(FACTORY, null))
                .thenReturn(List.of(CustomerDTO.builder().id("C-1").name("海桐").customerCode("ARCHIVE-01")
                        .isActive(true).build()));
        var tool = new CustomerSearchTool();
        ReflectionTestUtils.setField(tool, "businessRowScope", mock(com.cretas.aims.security.BusinessRowScope.class));
        ReflectionTestUtils.setField(tool, "customerService", customers);
        ReflectionTestUtils.setField(tool, "entityResolver",
                new FactoryEntityResolver(mock(FactoryEntityDirectoryRepository.class), mock(FlywheelMasterDataRepository.class)));
        var intent = register(h, "CUSTOMER_SEARCH", "客户查询", tool);
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).bestMatch(intent)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).confidence(0.99)
                .questionType(QuestionType.OPERATIONAL_COMMAND).build());

        var response = h.send(request(input));

        assertThat(tool.getAccessMode()).isEqualTo(ToolExecutor.AccessMode.READ);
        assertThat(response.getIntentCode()).isEqualTo("CUSTOMER_SEARCH");
        assertThat(response.getMessage()).contains("海桐", "ARCHIVE-01");
        verify(customers).searchCustomersInActorScope(FACTORY, null);
        assertThat(h.recognitionCalls()).isEqualTo(1);
    }

    @Test
    void quantityRankingUsesTheRequestedMetricForTheSamePeriod() throws Exception {
        var h = harness();
        var rankings = mock(ProductSalesRankingService.class);
        YearMonth month = YearMonth.now();
        var top = mock(SalesRankingRow.class);
        when(top.getProductTypeId()).thenReturn("SKU-1");
        when(top.getProductName()).thenReturn("酱卤牛肉");
        when(top.getQuantitiesByUnit()).thenReturn(Map.of("盒", new BigDecimal("17")));
        when(rankings.rankQuantity(FACTORY, month.atDay(1), month.atEndOfMonth())).thenReturn(List.of(top));
        var intent = register(h, "PRODUCT_PRODUCT_SALES_RANKING", "产品销售排行", new ProductSalesRankingTool(rankings));
        String input = "本月产品销售排行按销售数量排，不按金额，有哪些？";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).bestMatch(intent)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).confidence(0.99).build());
        doReturn(Map.of("metric", "quantity")).when(h.toolDispatch)
                .extractParametersWithLLM(eq(FACTORY), anyString(), any(), anyMap());

        var result = h.send(request(input));

        verify(rankings).rankQuantity(FACTORY, month.atDay(1), month.atEndOfMonth());
        assertThat(result.getIntentCode()).isEqualTo("PRODUCT_PRODUCT_SALES_RANKING");
        assertThat(result.getFormattedText()).contains("销售数量排行", "酱卤牛肉 17 盒")
                .doesNotContain("暂时只能按金额排", "不限时间");
        assertThat(mapper.writeValueAsString(result.getResultData())).contains("rankingsByUnit", "酱卤牛肉", "appliedTimeRange");
    }

    @Test
    void extractedValuesCannotReplaceTheUserTurnUsedToValidateTheMaterialName() throws Exception {
        var h = harness();
        var materials = mock(RawMaterialTypeService.class);
        var intent = register(h, "MATERIAL_CATALOG_SEARCH", "物料档案", new MaterialCatalogSearchTool(materials));
        String input = "查看未建档物料的档案";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).bestMatch(intent)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).confidence(0.99).build());
        doReturn(Map.of("keyword", "已有物料", "originalUserInput", "查询已有物料的档案")).when(h.toolDispatch)
                .extractParametersWithLLM(eq(FACTORY), anyString(), any(), anyMap());

        var response = h.send(request(input));

        assertThat(response.getMessage()).contains("物料名称或料号");
        verifyNoInteractions(materials);
    }

    @ParameterizedTest
    @ValueSource(strings = {"为什么利润下降", "你觉得我们厂怎么样"})
    void upstreamTimeoutYieldsOneReadableTerminalResult(String question) throws Exception {
        var h = harness();
        long userId = 1707L;
        String role = "factory_super_admin";
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, userId, FACTORY, role);
        String session = "timeout-test-session";
        h.streamMemory = h.memory;
        when(h.memory.getOrCreateContext(FACTORY, userId, session)).thenReturn(
                ConversationContext.builder().factoryId(FACTORY).userId(userId).sessionId(session).build());
        doReturn(QuestionType.OPERATIONAL_COMMAND).when(h.knowledgeBase).detectQuestionType(question);
        h.recognizerAnswers(IntentMatchResult.builder().userInput(question).confidence(0.0)
                .matchMethod(IntentMatchResult.MatchMethod.NONE).questionType(QuestionType.GENERAL_QUESTION).build());
        try (var upstream = new MockWebServer()) {
            upstream.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"type\":\"error\",\"code\":\"MINI_TIMEOUT\"}\n\n"));
            h.miniClient = new F006BossQuestionClient(upstream.url("/").toString(), "test-only", true,
                    new OkHttpClient(), mapper);
            h.build();
            var terminal = new ArrayList<String>();
            var terminalBodies = new ArrayList<Object>();
            doAnswer(invocation -> {
                String event = invocation.getArgument(1);
                if (List.of("result", "complete", "error", "token").contains(event)) {
                    terminal.add(event);
                    terminalBodies.add(invocation.getArgument(2));
                }
                return null;
            }).when(h.sse).sendSseEvent(any(), anyString(), any());
            try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
                ReflectionTestUtils.invokeMethod(h.sse, "executeStreamAsync", mock(SseEmitter.class), FACTORY,
                        IntentExecuteRequest.builder().userInput(question).sessionId(session).build(),
                        userId, role, new F006BossQuestionClient.Cancellation());
            }
            assertThat(upstream.getRequestCount()).isEqualTo(1);
            assertThat(terminal).containsExactly("result", "complete");
            String body = mapper.writeValueAsString(terminalBodies);
            assertThat(body).contains("超时", "fullContent").doesNotContain("销售额 ¥", "MINI_TIMEOUT");
            assertThat(h.llmChatCalls()).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"call-timeout", "upstream-timeout", "cancelled", "disconnect", "servlet-timeout", "servlet-race"})
    void terminalEventsFollowTheStreamTransportLifecycle(String scenario) throws Exception {
        var h = harness();
        long userId = 1707L;
        String role = "factory_super_admin";
        String question = "为什么利润下降";
        String session = "timeout-test-session";
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, userId, FACTORY, role);
        h.streamMemory = h.memory;
        when(h.memory.getOrCreateContext(FACTORY, userId, session)).thenReturn(
                ConversationContext.builder().factoryId(FACTORY).userId(userId).sessionId(session).build());
        doReturn(QuestionType.OPERATIONAL_COMMAND).when(h.knowledgeBase).detectQuestionType(question);
        h.recognizerAnswers(IntentMatchResult.builder().userInput(question).confidence(0.0)
                .matchMethod(IntentMatchResult.MatchMethod.NONE).questionType(QuestionType.GENERAL_QUESTION).build());

        try (var upstream = new MockWebServer()) {
            String upstreamError = "data: {\"type\":\"error\",\"code\":\"MINI_TIMEOUT\"}\n\n";
            var upstreamResponse = new MockResponse().setHeader("Content-Type", "text/event-stream");
            if ("upstream-timeout".equals(scenario)) {
                upstreamResponse.setBody("""
                        data: {"type":"meta","provider":"mac-mini","model":"test","thinking":false,"correlationId":"0123456789abcdef0123456789abcdef"}

                        data: {"type":"delta","content":"销售额 ¥876543219"}

                        """ + upstreamError);
            } else {
                upstreamResponse.setHeadersDelay("servlet-race".equals(scenario) ? 3 : 1,
                        java.util.concurrent.TimeUnit.SECONDS).setBody(upstreamError);
            }
            upstream.enqueue(upstreamResponse);
            h.miniClient = new F006BossQuestionClient(upstream.url("/").toString(), "test-only", true,
                    new OkHttpClient(), mapper);
            ReflectionTestUtils.setField(h.miniClient, "http", new OkHttpClient.Builder()
                    .callTimeout("call-timeout".equals(scenario) ? 300 : 5_000, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .build());
            h.build();
            var emitter = mock(SseEmitter.class);
            var frames = new ArrayList<String>();
            var attempts = new ArrayList<String>();
            doAnswer(call -> {
                SseEmitter.SseEventBuilder frame = call.getArgument(0);
                String wire = frame.build().stream().map(part -> String.valueOf(part.getData()))
                        .collect(java.util.stream.Collectors.joining());
                attempts.add(wire);
                if ("disconnect".equals(scenario) && wire.contains("event:progress") && wire.contains("generating")) {
                    throw new java.io.IOException("client disconnected");
                }
                frames.add(wire);
                return null;
            }).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
            var input = IntentExecuteRequest.builder().userInput(question).sessionId(session).build();
            if (scenario.startsWith("servlet-")) {
                var executor = mock(java.util.concurrent.ExecutorService.class);
                ReflectionTestUtils.setField(h.sse, "sseExecutor", executor);
                var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                        .standaloneSetup(new TestStreamController(h.sse)).build();
                var exchange = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                .post("/test-intents/execute/stream").contentType("application/json")
                                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                                .content(mapper.writeValueAsString(input)))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted())
                        .andReturn();
                var servletAsync = (org.springframework.mock.web.MockAsyncContext) exchange.getRequest().getAsyncContext();
                var worker = org.mockito.ArgumentCaptor.forClass(Runnable.class);
                verify(executor).execute(worker.capture());
                if ("servlet-race".equals(scenario)) {
                    var activeWorker = new java.util.concurrent.FutureTask<Void>(worker.getValue(), null);
                    Thread.ofVirtual().start(activeWorker);
                    try {
                        assertThat(upstream.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)).isNotNull();
                        fireServletTimeout(servletAsync);
                        activeWorker.get(2, java.util.concurrent.TimeUnit.SECONDS);
                    } finally {
                        activeWorker.cancel(true);
                    }
                } else {
                    fireServletTimeout(servletAsync);
                    worker.getValue().run();
                }
                fireServletTimeout(servletAsync);
                frames.add(exchange.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
            } else {
                var cancellation = new F006BossQuestionClient.Cancellation();
                if ("cancelled".equals(scenario)) cancellation.cancel();
                try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
                    h.sse.executeStreamAsync(emitter, FACTORY, input, userId, role, cancellation);
                }
            }
            String wire = String.join("", frames);
            if (scenario.endsWith("timeout") || "servlet-race".equals(scenario)) {
                assertThat(wire).containsOnlyOnce("event:result").containsOnlyOnce("event:complete")
                        .contains("超时", "fullContent", "FAILED")
                        .doesNotContain("event:error", "event:token", "MINI_TIMEOUT", "876543219");
            } else if ("cancelled".equals(scenario)) {
                assertThat(attempts).isEmpty();
            } else {
                assertThat(attempts).isNotEmpty();
                assertThat(attempts.getLast()).contains("generating");
                assertThat(String.join("", attempts)).doesNotContain("event:result", "event:error", "event:complete");
            }
            assertThat(upstream.getRequestCount()).isEqualTo(
                    List.of("call-timeout", "upstream-timeout", "servlet-race").contains(scenario) ? 1 : 0);
        }
    }

    private static void fireServletTimeout(org.springframework.mock.web.MockAsyncContext context) throws java.io.IOException {
        for (var listener : context.getListeners()) {
            listener.onTimeout(new jakarta.servlet.AsyncEvent(context));
        }
    }

    @org.springframework.web.bind.annotation.RestController
    static class TestStreamController {
        private final SseStreamingService service;

        TestStreamController(SseStreamingService service) {
            this.service = service;
        }

        @org.springframework.web.bind.annotation.PostMapping(value = "/test-intents/execute/stream",
                produces = "text/event-stream")
        SseEmitter stream(@org.springframework.web.bind.annotation.RequestBody IntentExecuteRequest request,
                          jakarta.servlet.http.HttpServletRequest servletRequest) {
            var actor = AuthenticatedActor.current(servletRequest).orElseThrow();
            return service.executeStream(actor.factoryId(), request, actor.id(), actor.role());
        }
    }

    StreamTurnCollectorEntryParityContractTest.Harness harness() {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.STREAM);
        h.useRealDispatch();
        var llm = (com.cretas.aims.ai.client.DashScopeClient) ReflectionTestUtils.getField(h.toolDispatch, "dashScopeClient");
        var extraction = mock(com.cretas.aims.ai.dto.ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), org.mockito.ArgumentMatchers.anyList())).thenReturn(extraction);
        when(llm.chatWithTools(anyString(), anyString(), org.mockito.ArgumentMatchers.anyList(), any())).thenReturn(extraction);
        when(llm.hasToolCalls(extraction)).thenReturn(true);
        when(llm.getFirstToolCall(extraction)).thenReturn(com.cretas.aims.ai.dto.ToolCall.of("call", "extract_parameters", "{}"));
        when(h.priceView.maskedViewFor(any(), any())).thenAnswer(invocation -> invocation.getArgument(0));
        var rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        ReflectionTestUtils.setField(h.toolDispatch, "toolRbacEnforcer", rbac);
        var formatter = new ResultFormatterServiceImpl();
        ReflectionTestUtils.setField(formatter, "priceView", h.priceView);
        when(h.formatter.formatAndSet(any(), any())).thenAnswer(
                invocation -> formatter.formatAndSet(invocation.getArgument(0), invocation.getArgument(1)));
        var preprocessor = new QueryPreprocessorServiceImpl(new TimeNormalizationRules(), new ColloquialMappings(),
                null, null, mapper, null, null);
        ReflectionTestUtils.setField(h.toolDispatch, "queryPreprocessorService", preprocessor);
        return h;
    }

    private com.cretas.aims.entity.config.AIIntentConfig register(
            StreamTurnCollectorEntryParityContractTest.Harness h, String code, String name, AbstractBusinessTool tool) {
        var config = h.intent(code, name, tool.getToolName(), ToolExecutor.AccessMode.READ);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        return config;
    }

    private static IntentExecuteRequest request(String input) {
        return IntentExecuteRequest.builder().userInput(input).build();
    }
}
