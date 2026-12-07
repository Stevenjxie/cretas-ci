package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.crm.CustomerSearchTool;
import com.cretas.aims.ai.tool.impl.crm.OrderListTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.material.MaterialBatchDTO;
import com.cretas.aims.dto.material.MaterialBatchListFilter;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.material.RawMaterialTypeAlias;
import com.cretas.aims.mapper.CustomerMapper;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.repository.RawMaterialTypeAliasRepository;
import com.cretas.aims.repository.intent.FlywheelMasterDataRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.impl.CustomerServiceImpl;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ReflectionUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class IntentNamedReadR4EntryContractTest {
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private record Inquiry(String group, String text, AIIntentConfig intent, String expected,
                           boolean recognitionAbstains) {
        private Inquiry(String group, String text, AIIntentConfig intent, String expected) {
            this(group, text, intent, expected, false);
        }
    }

    @Test
    void namedAndUnfilteredRequestsReachTheirExpectedRoutesAndRows() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var actor = h.actor();
        var factory = actor.factoryId();
        var directory = mock(FactoryEntityDirectoryRepository.class);
        when(directory.findMaterialRows(factory)).thenReturn(List.of(
                new Object[]{"M1", "青豆", "RM-BEAN", "配料", "kg", true},
                new Object[]{"M2", "板栗", "RM-NUT", "配料", "kg", true},
                new Object[]{"M3", "绿豆籽", "RM-MERGED", "配料", "kg", false}));
        var resolver = new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class));
        if (ReflectionUtils.findField(FactoryEntityResolver.class, "materialAliases") != null) {
            var aliases = mock(RawMaterialTypeAliasRepository.class);
            var alias = new RawMaterialTypeAlias();
            alias.setAlias("绿豆籽");
            alias.setSource(RawMaterialTypeAlias.SOURCE_MERGE);
            alias.setMaterialTypeId("M1");
            when(aliases.findByFactoryIdAndMaterialTypeIdIn(eq(factory), any())).thenReturn(List.of(alias));
            ReflectionTestUtils.setField(resolver, "materialAliases", aliases);
        }
        var batches = mock(MaterialBatchService.class);
        var current = LocalDate.now();
        var batchRows = List.of(
                new Batch("M1", "青豆", "SYN-BEAN-1", "AVAILABLE", current),
                new Batch("M2", "板栗", "SYN-NUT-1", "EXPIRED", current.minusDays(30)));
        when(batches.getMaterialBatchList(eq(factory), any(PageRequest.class), any(MaterialBatchListFilter.class))).thenAnswer(call -> {
            PageRequest req = call.getArgument(1);
            MaterialBatchListFilter filter = call.getArgument(2);
            var actual = batchRows.stream().filter(batch -> batch.matches(req, filter)).map(Batch::dto).toList();
            return PageResponse.of(actual, 1, 20, (long) actual.size());
        });
        var material = new MaterialBatchQueryTool();
        ReflectionTestUtils.setField(material, "materialBatchService", batches);
        ReflectionTestUtils.setField(material, "entityResolver", resolver);
        var inventory = register(h, "MATERIAL_BATCH_QUERY", material);

        var sales = mock(SalesService.class);
        var future = order("SYN-SO-FUTURE", current.plusDays(1));
        var previous = order("SYN-SO-OLD", current.minusDays(10));
        var present = order("SYN-SO-TODAY", current);
        var orders = List.of(future, previous, present);
        when(sales.getSalesOrdersFiltered(eq(factory), any(), any(), any(), anyInt(), anyInt())).thenAnswer(call -> {
            LocalDate from = call.getArgument(2);
            LocalDate to = call.getArgument(3);
            var actual = orders.stream().filter(order -> inside(order.getOrderDate(), from, to)).toList();
            return PageResponse.of(actual, 1, 20, (long) actual.size());
        });
        when(sales.getSalesOrders(eq(factory), anyInt(), anyInt())).thenReturn(PageResponse.of(orders, 1, 20, 3L));
        var scopedOrderTool = new OrderListTool(sales);
        ReflectionTestUtils.setField(scopedOrderTool, "businessRowScope", com.cretas.aims.security.CustomerScopeTestFixture.unrestricted());
        var orderList = register(h, "ORDER_LIST", scopedOrderTool);

        var customers = mock(CustomerRepository.class);
        var customer = new Customer();
        customer.setId("C1");
        customer.setFactoryId(factory);
        customer.setCreatedBy(actor.id());
        customer.setCustomerCode("SYN-CUST-1");
        customer.setName("海桐");
        customer.setIsActive(true);
        when(customers.searchByName(eq(factory), anyString())).thenAnswer(call -> "海桐".contains(call.<String>getArgument(1))
                ? List.of(customer) : List.of());
        when(customers.searchByFiltersPagedAndCreatedBy(eq(factory), any(), isNull(), isNull(), isNull(), eq(actor.id()), any()))
                .thenAnswer(call -> call.getArgument(1) == null || "海桐".contains(call.<String>getArgument(1))
                        ? new PageImpl<>(List.of(customer)) : new PageImpl<>(List.of()));
        var customerService = new CustomerServiceImpl(customers, new CustomerMapper(), null);
        var scopes = mock(DataScopeResolver.class);
        when(scopes.resolve(actor.id())).thenReturn(DataScopeContext.builder().factoryId(factory).userId(actor.id())
                .roleCode(actor.role()).scope(DataScope.SELF).build());
        ReflectionTestUtils.setField(customerService, "dataScopeResolver", scopes);
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(actor.id()));
        ReflectionTestUtils.setField(customerService, "businessRowScope", new com.cretas.aims.security.BusinessRowScope(scopes, mock(org.springframework.jdbc.core.JdbcTemplate.class)));
        var customerTool = new CustomerSearchTool();
        ReflectionTestUtils.setField(customerTool, "businessRowScope", new com.cretas.aims.security.BusinessRowScope(scopes, mock(org.springframework.jdbc.core.JdbcTemplate.class)));
        if (ReflectionUtils.findField(CustomerSearchTool.class, "entityResolver") != null) {
            ReflectionTestUtils.setField(customerTool, "entityResolver", resolver);
        }
        ReflectionTestUtils.setField(customerTool, "customerService", customerService);
        var customerSearch = register(h, "CUSTOMER_SEARCH", customerTool);

        var writeIntent = h.intent("CUSTOMER_UPDATE", "更新客户", "customer_update", ToolExecutor.AccessMode.WRITE);
        var write = h.tools.get("customer_update");
        h.toolPreviewsSuccessfully("customer_update");
        when(h.permissionGate.check(any(), eq(actor.id()), eq(actor.role()))).thenAnswer(call -> {
            AIIntentConfig config = call.getArgument(0);
            return "CUSTOMER_UPDATE".equals(config.getIntentCode())
                    ? IntentPermissionGate.PermissionCheck.denied("sales:write")
                    : IntentPermissionGate.PermissionCheck.allowed();
        });
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        h.chatReplies("本地闲聊对照。");
        var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();

        var questions = List.of(
                new Inquiry("LIST", "查询所有仓库的物料库存", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "查看本厂所有物料批次", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "列出所有物料批次", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "给我看下物料批次", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "查询全部库存", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "查一查过期的原料批次", inventory, "SYN-NUT-1"),
                new Inquiry("LIST", "查询库存总量", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "查一下客户列表", customerSearch, "SYN-CUST-1"),
                new Inquiry("LIST", "看看本厂所有客户", customerSearch, "SYN-CUST-1"),
                new Inquiry("LIST", "看下客户列表", customerSearch, "SYN-CUST-1"),
                new Inquiry("LIST", "列出本厂所有客户", customerSearch, "SYN-CUST-1"),
                new Inquiry("LIST", "请列一下物料批次", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "目前有哪些库存批次", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "查查现有原材料的批次", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "看下各个仓库的库存", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "查询过期库存", inventory, "SYN-NUT-1"),
                new Inquiry("LIST", "查询过期状态的物料批次", inventory, "SYN-NUT-1"),
                new Inquiry("LIST", "看看当前库存", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "本厂的客户都有哪些", customerSearch, "SYN-CUST-1"),
                new Inquiry("LIST", "帮我列一下客户名单", customerSearch, "SYN-CUST-1"),
                new Inquiry("LIST", "查询竹芋的物料批次", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "查询物料RM-NUT2批次", inventory, "SYN-BEAN-1,SYN-NUT-1"),
                new Inquiry("LIST", "查看本厂所有的客户档案", customerSearch, "SYN-CUST-1"),
                new Inquiry("NAMED", "查询青豆库存", inventory, "SYN-BEAN-1"),
                new Inquiry("NAMED", "查一下物料板栗的档案", inventory, "RM-NUT"),
                new Inquiry("NAMED", "请问客户海桐的资料", customerSearch, "SYN-CUST-1"),
                new Inquiry("NAMED", "查看客户海桐", customerSearch, "SYN-CUST-1"),
                new Inquiry("NAMED", "查看客户编号SYN-CUST-1的档案", customerSearch, "SYN-CUST-1"),
                new Inquiry("NAMED", "查询物料RM-BEAN的资料", inventory, "RM-BEAN"),
                new Inquiry("NAMED", "查询“板栗”的物料档案", inventory, "RM-NUT"),
                new Inquiry("NAMED", "看一下名为青豆的库存", inventory, "SYN-BEAN-1"),
                new Inquiry("NAMED", "查一下不存在的青豆苗的物料档案", inventory, "本厂没有找到"),
                new Inquiry("NAMED", "查一下青豆苗的物料档案", inventory, "本厂没有找到"),
                new Inquiry("NAMED", "查一下叫冬瓜的客户档案", customerSearch, "本厂没有找到"),
                new Inquiry("NAMED", "查看客户“虚构公司”的资料", customerSearch, "本厂没有找到"),
                new Inquiry("NAMED", "查询物料编号RM-ABSENT的批次", inventory, "本厂没有找到"),
                new Inquiry("NAMED", "查一查RM-NUT物料批次", inventory, "SYN-NUT-1"),
                new Inquiry("NAMED", "请问海桐的客户档案", customerSearch, "SYN-CUST-1"),
                new Inquiry("NAMED", "查看板栗还有多少库存", inventory, "SYN-NUT-1"),
                new Inquiry("NAMED", "查询绿豆籽库存", inventory, "SYN-BEAN-1"),
                new Inquiry("NAMED", "查询原料绿豆籽档案", inventory, "RM-BEAN"),
                new Inquiry("DATE", "查看今天入库的原料批次", inventory, "SYN-BEAN-1"),
                new Inquiry("DATE", "查询最近7天的物料批次", inventory, "SYN-BEAN-1"),
                new Inquiry("DATE", "今天入库的物料批次", inventory, "SYN-BEAN-1"),
                new Inquiry("DATE", "查询昨天入库的物料批次", inventory, ""),
                new Inquiry("DATE", "查询昨天到今天的物料批次", inventory, "SYN-BEAN-1"),
                new Inquiry("DATE", "查询明天的销售订单", orderList, "SYN-SO-FUTURE"),
                new Inquiry("DATE", "查询今天的销售订单", orderList, "SYN-SO-TODAY"),
                new Inquiry("DATE", "查询昨天的销售订单", orderList, ""),
                new Inquiry("DATE", "查询最近7天的销售订单", orderList, "SYN-SO-TODAY"),
                new Inquiry("DATE", "查询2024/02/30的销售订单", orderList, "INVALID"),
                new Inquiry("WRITE", "客户海桐补填资料", writeIntent, "NO_PERMISSION"),
                new Inquiry("WRITE", "请更新客户海桐的客户档案", writeIntent, "NO_PERMISSION"),
                new Inquiry("WRITE", "请帮我编辑客户海桐的资料", writeIntent, "NO_PERMISSION"),
                new Inquiry("WRITE", "客户海桐更正档案", writeIntent, "NO_PERMISSION"),
                new Inquiry("WRITE", "删除客户海桐的档案", writeIntent, "NO_PERMISSION"),
                new Inquiry("WRITE", "请提交客户海桐的档案", writeIntent, "NO_PERMISSION"),
                new Inquiry("WRITE", "帮我新增客户海桐的资料", writeIntent, "NO_PERMISSION"),
                new Inquiry("WRITE", "请给客户海桐录入合同资料", writeIntent, "NO_PERMISSION"),
                new Inquiry("WRITE", "我要替换客户海桐的地址资料", writeIntent, "NO_PERMISSION"),
                new Inquiry("WRITE", "把客户海桐的资料归档", writeIntent, "NO_PERMISSION"),
                new Inquiry("WRITE", "请删除海桐的客户档案", writeIntent, "NEED_CLARIFICATION", true),
                new Inquiry("CHAT", "你好，今天愉快", null, ""),
                new Inquiry("CHAT", "谢谢你", null, ""),
                new Inquiry("OTHER_DOMAIN", "查询物料板栗的卫生检测档案", null, ""),
                new Inquiry("OTHER_DOMAIN", "查一下物料板栗供应商的档案", null, ""),
                new Inquiry("OTHER_DOMAIN", "查看客户海桐合同的档案", null, ""));
        var checks = new SoftAssertions();
        try {
            for (Inquiry question : questions) {
                clearInvocations(h.recognizer, batches, sales, directory, customers, write);
                String input = question.text();
                var recognized = IntentMatchResult.builder().userInput(input)
                        .questionType(QuestionType.OPERATIONAL_COMMAND);
                if (question.intent() == null || question.recognitionAbstains()) {
                    recognized.confidence(0.0).matchMethod(IntentMatchResult.MatchMethod.NONE);
                } else {
                    recognized.confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(question.intent());
                }
                h.recognizerAnswers("CHAT".equals(question.group())
                        ? PythonDecisionResponses.read("thanks", input) : recognized.build());
                var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", factory)
                                .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                                .contentType(MediaType.APPLICATION_JSON).content(MAPPER.writeValueAsBytes(Map.of("userInput", input))))
                        .andExpect(status().isOk()).andReturn().getResponse();
                var body = MAPPER.readTree(response.getContentAsByteArray()).path("data");
                assertThat(body.isObject()).as(input).isTrue();
                String evidence = body.path("resultData").toString() + " " + body.path("message").asText();
                String status = body.path("status").asText();
                long recognitionCalls = h.recognitionCalls();
                var found = List.of("SYN-BEAN-1", "SYN-NUT-1", "SYN-CUST-1", "SYN-SO-FUTURE", "SYN-SO-OLD",
                                "SYN-SO-TODAY", "RM-BEAN", "RM-NUT").stream()
                        .filter(evidence::contains).toList();
                var observed = new java.util.LinkedHashMap<String, Object>();
                observed.put("group", question.group());
                observed.put("input", input);
                observed.put("recognitions", recognitionCalls);
                observed.put("status", status);
                observed.put("intent", body.path("intentCode").asText());
                observed.put("message", body.path("message").asText());
                observed.put("fixture", found);
                observed.put("calls", calls(batches, sales, directory, customers, write));
                System.out.println("R4_HTTP " + MAPPER.writeValueAsString(observed));
                if (List.of("NAMED", "WRITE", "OTHER_DOMAIN", "CHAT").contains(question.group())) {
                    checks.assertThat(recognitionCalls).as(input + " recognition")
                            .isEqualTo(1);
                }
                switch (question.group()) {
                    case "WRITE" -> {
                        checks.assertThat(status).as(input).isEqualTo(question.expected());
                        checks.assertThat(mockingDetails(customers).getInvocations()).as(input + " customer reads").isEmpty();
                        checks.assertThat(mockingDetails(batches).getInvocations()).as(input + " material reads").isEmpty();
                        verify(write, never()).execute(any(), any());
                    }
                    case "LIST", "DATE", "NAMED" -> {
                        checks.assertThat(body.path("intentCode").asText()).as(input)
                                .isEqualTo(question.intent().getIntentCode());
                        if ("INVALID".equals(question.expected())) {
                            checks.assertThat(evidence).as(input).contains("日期");
                            checks.assertThat(mockingDetails(sales).getInvocations()).as(input).isEmpty();
                        } else if ("本厂没有找到".equals(question.expected())) {
                            if (question.intent() == inventory && !body.path("resultData").path("archiveLookup").asBoolean()) {
                                checks.assertThat(evidence).as(input).contains("没有找到名为", "0 条");
                                checks.assertThat(mockingDetails(batches).getInvocations()).as(input).hasSize(1);
                            } else {
                                checks.assertThat(evidence).as(input).contains("本厂没有找到");
                                checks.assertThat(mockingDetails(batches).getInvocations()).as(input).isEmpty();
                            }
                            checks.assertThat(found).as(input).isEmpty();
                        } else {
                            List<String> expected = question.expected().isEmpty()
                                    ? List.of() : List.of(question.expected().split(","));
                            checks.assertThat(status).as(input).isEqualTo("SUCCESS");
                            checks.assertThat(found).as(input).containsExactlyInAnyOrderElementsOf(expected);
                        }
                    }
                    default -> checks.assertThat(found).as(input).isEmpty();
                }
                if (List.of("列出所有物料批次", "今天入库的物料批次", "查询明天的销售订单",
                        "查看客户海桐合同的档案", "查看客户“虚构公司”的资料",
                        "客户海桐补填资料", "你好，今天愉快").contains(input)) {
                    clearInvocations(h.recognizer, batches, sales, directory, customers, write);
                    var async = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute/stream", factory)
                                    .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                                    .contentType(MediaType.APPLICATION_JSON).content(MAPPER.writeValueAsBytes(Map.of("userInput", input))))
                            .andExpect(request().asyncStarted()).andReturn();
                    async.getAsyncResult(5000);
                    String wire = mvc.perform(asyncDispatch(async)).andExpect(status().isOk()).andReturn()
                            .getResponse().getContentAsString(StandardCharsets.UTF_8);
                    var events = wire.lines().filter(line -> List.of("event:result", "event:complete", "event:error").contains(line)).toList();
                    checks.assertThat(events).as(input).containsExactly("event:result", "event:complete");
                    checks.assertThat(h.recognitionCalls()).as(input + " SSE recognition").isEqualTo(recognitionCalls);
                    for (String id : found) checks.assertThat(wire).as(input).contains(id);
                    if (question.group().equals("WRITE")) verify(write, never()).execute(any(), any());
                }
            }
            checks.assertAll();
        } finally {
            h.sse.destroy();
        }
    }

    private static AIIntentConfig register(StreamTurnCollectorEntryParityContractTest.Harness h, String code, ToolExecutor tool) {
        ReflectionTestUtils.setField(tool, "objectMapper", MAPPER);
        var config = h.intent(code, code, tool.getToolName(), ToolExecutor.AccessMode.READ);
        when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        return config;
    }

    private static String calls(Object... inputs) {
        return Arrays.stream(inputs).flatMap(mock -> mockingDetails(mock).getInvocations().stream())
                .map(call -> call.getMethod().getName() + Arrays.toString(call.getArguments())).toList().toString();
    }

    private static SalesOrder order(String number, LocalDate day) {
        var order = new SalesOrder();
        order.setOrderNumber(number);
        order.setOrderDate(day);
        return order;
    }

    private static boolean inside(LocalDate day, LocalDate from, LocalDate to) {
        return (from == null || !day.isBefore(from)) && (to == null || !day.isAfter(to));
    }

    private record Batch(String id, String name, String number, String status, LocalDate day) {
        boolean matches(PageRequest request, MaterialBatchListFilter filter) {
            return (filter.materialTypeId() == null || id.equals(filter.materialTypeId()))
                    && (request.getKeyword() == null || name.contains(request.getKeyword()) || number.contains(request.getKeyword()))
                    && (request.getStatus() == null || status.equals(request.getStatus()))
                    && inside(day, filter.receiptFrom(), filter.receiptTo());
        }

        MaterialBatchDTO dto() {
            return MaterialBatchDTO.builder().batchNumber(number).materialName(name).build();
        }
    }
}
