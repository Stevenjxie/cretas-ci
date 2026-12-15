package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.crm.CustomerSearchTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.config.BusinessQueryPhrases;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.material.MaterialBatchDTO;
import com.cretas.aims.dto.material.MaterialBatchListFilter;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.mapper.CustomerMapper;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.repository.intent.FlywheelMasterDataRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.impl.CustomerServiceImpl;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class NamedReadParameterPrecedenceEntryContractTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private StreamTurnCollectorEntryParityContractTest.Harness harness;
    private AuthenticatedActor actor;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        harness = new IntentRetest1124EntryContractTest().harness();
        actor = harness.actor();
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                harness.recognizer, harness.facade(), null, null, null, jwt, harness.configService)).build();
    }

    @AfterEach
    void stopStreamExecutor() {
        harness.sse.destroy();
    }

    private record LegacyBatchQuestion(String text, String materialId, String status, boolean today, List<String> rows) {}

    private static List<LegacyBatchQuestion> legacyBatchQuestions() {
        return List.of(
                new LegacyBatchQuestion("查询今天入库的青豆的批次", "M1", null, true, List.of("SYN-BEAN-1")),
                new LegacyBatchQuestion("查一下板栗已过期的批次", "M2", "EXPIRED", false, List.of("SYN-NUT-1")),
                new LegacyBatchQuestion("查询可用库存的原料批次", null, "AVAILABLE", false,
                        List.of("SYN-BEAN-1", "SYN-HAZEL-1", "SYN-PEANUT-1")),
                new LegacyBatchQuestion("麻烦看下青豆的批次", "M1", null, false, List.of("SYN-BEAN-1")),
                new LegacyBatchQuestion("请帮忙查询青豆的原料批次", "M1", null, false, List.of("SYN-BEAN-1")),
                new LegacyBatchQuestion("查看 SKU-NUT2 的批次", "M5", null, false, List.of("SYN-HAZEL-1")),
                new LegacyBatchQuestion("查看 RM-NUT2 的批次", "M6", null, false, List.of("SYN-PEANUT-1")),
                new LegacyBatchQuestion("查看 SYN-BEAN-1", null, null, false,
                        List.of("SYN-BEAN-1", "SYN-NUT-1", "SYN-HAZEL-1", "SYN-PEANUT-1")));
    }

    @ParameterizedTest
    @MethodSource("legacyBatchQuestions")
    void modifiedBatchQuestionsKeepMainRoutingAndRows(LegacyBatchQuestion question) throws Exception {
        LocalDate date = question.today() ? LocalDate.now() : null;
        var batches = materialTool(true);
        bothEntries(question.text(), Map.of(), () -> clearInvocations(batches, harness.recognizer), wire -> {
            var numbers = java.util.regex.Pattern.compile("\"batchNumber\"\\s*:\\s*\"([A-Z0-9-]+)\"")
                    .matcher(wire).results().map(match -> match.group(1)).distinct().toList();
            assertThat(numbers).as(question.text()).containsExactlyInAnyOrderElementsOf(question.rows());
            assertThat(harness.recognitionCalls()).isEqualTo(1);
            verify(batches).getMaterialBatchList(eq(actor.factoryId()), argThat(req ->
                            req.getKeyword() == null && java.util.Objects.equals(req.getStatus(), question.status())),
                    eq(new MaterialBatchListFilter(question.materialId(), date, date)));
            if (date != null && question.materialId() != null) {
                // 点名原料 + 入库日期窗口: 另读一次不限入库日期的当前剩余合计 (STOCK-REMAINING-TOTAL-1215); 没有日期时不多查
                verify(batches).getMaterialBatchList(eq(actor.factoryId()), any(PageRequest.class),
                        eq(new MaterialBatchListFilter(question.materialId(), null, null)));
            }
            verifyNoMoreInteractions(batches);
        });
    }

    @Test
    void unnamedMaterialArchivesKeepMainListBehavior() throws Exception {
        var batches = materialTool();
        bothEntries("查询物料档案", Map.of(), () -> clearInvocations(batches), wire -> {
            assertThat(wire).contains("SYN-BEAN-1", "SYN-NUT-1").doesNotContain("NEED_CLARIFICATION");
            verify(batches).getMaterialBatchList(eq(actor.factoryId()), argThat(request ->
                            request.getKeyword() == null && request.getStatus() == null),
                    eq(new MaterialBatchListFilter(null, null, null)));
        });
    }

    @Test
    void unnamedCustomerProfilesKeepMainListBehavior() throws Exception {
        var service = mock(com.cretas.aims.service.CustomerService.class);
        when(service.searchCustomersInActorScope(actor.factoryId(), null)).thenReturn(List.of(
                CustomerDTO.builder().id("C1").name("海桐食品").customerCode("SYN-ARCHIVE-C1").build(),
                CustomerDTO.builder().id("C2").name("远航贸易").customerCode("SYN-ARCHIVE-C2").build()));
        var tool = new CustomerSearchTool();
        ReflectionTestUtils.setField(tool, "customerService", service);
        ReflectionTestUtils.setField(tool, "entityResolver", new FactoryEntityResolver(
                mock(FactoryEntityDirectoryRepository.class), mock(FlywheelMasterDataRepository.class)));
        register("CUSTOMER_SEARCH", tool);
        bothEntries("查询客户资料", Map.of(), () -> clearInvocations(service), wire -> {
            assertThat(wire).contains("海桐食品", "远航贸易").doesNotContain("NEED_CLARIFICATION");
            verify(service, atLeastOnce()).searchCustomersInActorScope(actor.factoryId(), null);
        });
    }

    @Test
    void todaysInboundBatchesAreFilteredByReceiptDate() throws Exception {
        var batches = materialTool();
        LocalDate today = LocalDate.now();
        for (String exact : List.of("今天入库的物料批次", "material batches received today", "lotti di materie prime ricevuti oggi")) {
            bothEntries(exact, Map.of(), () -> clearInvocations(batches, harness.recognizer), wire -> {
                assertThat(wire).contains("material_batch_query", "SYN-BEAN-1")
                        .doesNotContain("NEED_CLARIFICATION", "SYN-NUT-1");
                assertThat(harness.recognitionCalls()).isEqualTo(1);
                verify(batches).getMaterialBatchList(eq(actor.factoryId()), any(PageRequest.class),
                        eq(new MaterialBatchListFilter(null, today, today)));
            });
        }
        for (String modified : List.of("给我查今天入库的原料批次", "今天入库的可用原料批次",
                "show material batches received today", "mostra lotti di materie prime ricevuti oggi")) {
            assertThat(BusinessQueryPhrases.materialReceiptDate(modified)).as(modified).isEmpty();
        }
        for (String write : List.of("今天入库一批牛肉", "登记今天入库的物料批次", "把今天入库的批次删掉")) {
            boolean deletion = write.contains("删");
            String code = deletion ? "MATERIAL_BATCH_DELETE" : "MATERIAL_BATCH_CREATE";
            String tool = deletion ? "material_batch_delete" : "material_batch_create";
            var writeIntent = harness.intent(code, code, tool, ToolExecutor.AccessMode.WRITE);
            harness.toolPreviewsSuccessfully(tool);
            harness.recognizerAnswers(IntentMatchResult.builder().bestMatch(writeIntent).confidence(0.99)
                    .matchMethod(IntentMatchResult.MatchMethod.LLM).questionType(QuestionType.OPERATIONAL_COMMAND).build());
            bothEntries(write, Map.of(), () -> clearInvocations(batches, harness.recognizer, harness.toolRegistry),
                    null, wire -> {
                assertThat(wire).contains(code).doesNotContain("material_batch_query", "SYN-BEAN-1");
                verify(harness.toolRegistry, atLeastOnce()).getExecutor(tool);
                verifyNoInteractions(batches);
            });
        }
    }

    @Test
    void quotedFiltersReachBatchQueryEvenWhenTheLiteralIsARealMaterialName() throws Exception {
        var batches = materialTool();
        var today = LocalDate.now();
        assertBatch(batches, "查询状态为“过期”的物料批次", Map.of(), "SYN-NUT-1", null, null, "EXPIRED", null, null);
        assertBatch(batches, "查看“已过期”的原料批次", Map.of(), "SYN-NUT-1", null, null, "EXPIRED", null, null);
        assertBatch(batches, "列出标为“已用完”的原料批次", Map.of(), null, null, null, "USED_UP", null, null);
        assertBatch(batches, "查询“最近7天”的物料批次", Map.of(), "SYN-BEAN-1", null, null, null, today.minusDays(6), today);
        assertBatch(batches, "查看“今天入库”的原料批次", Map.of(), "SYN-BEAN-1", null, null, null, today, today);
        assertBatch(batches, "查询板栗的“过期”批次", Map.of(), "SYN-NUT-1", "M2", null, "EXPIRED", null, null);
        assertBatch(batches, "查询批号为“SYN-BEAN-1”的物料批次", Map.of("batchNumber", "SYN-BEAN-1"),
                "SYN-BEAN-1", null, "SYN-BEAN-1", null, null, null);
        assertBatch(batches, "查询编号为“SYN-NUT-1”的物料批次", Map.of("batchNumber", "SYN-NUT-1"),
                "SYN-NUT-1", null, "SYN-NUT-1", null, null, null);
        assertBatch(batches, "查询物料“板栗”的“过期”批次", Map.of(), "SYN-NUT-1", "M2", null, "EXPIRED", null, null);
        assertBatch(batches, "查询状态为‘过期’的物料批次", Map.of(), "SYN-NUT-1", null, null, "EXPIRED", null, null);
        bothEntries("查询物料“青豆”和“板栗”的批次", Map.of(), () -> clearInvocations(batches), wire -> {
            assertThat(wire).contains("一次查询一个名称").doesNotContain("SYN-BEAN-1", "SYN-NUT-1");
            verifyNoInteractions(batches);
        });
    }

    @Test
    void suppliedMaterialNameAndTypeIdTakePrecedenceOverCatalogMentions() throws Exception {
        var batches = materialTool();
        assertBatch(batches, "查一下这种原料的库存", Map.of("materialName", "青豆"),
                "SYN-BEAN-1", "M1", null, null, null, null);
        assertBatch(batches, "查询物料“板栗”的批次", Map.of("materialName", "青豆"),
                "SYN-BEAN-1", "M1", null, null, null, null);
        assertBatch(batches, "查询板栗库存", Map.of("materialTypeId", "M1"),
                "SYN-BEAN-1", "M1", null, null, null, null);
        assertBatch(batches, "查询板栗库存", Map.of("materialName", "板栗", "materialTypeId", "M1"),
                null, "M1", "板栗", null, null, null);
        bothEntries("查一下这种原料的库存", Map.of("materialName", "不存在的原料"), () -> clearInvocations(batches), wire -> {
            assertThat(wire).contains("不存在的原料", "0 条").doesNotContain("SYN-BEAN-1", "SYN-NUT-1");
            verify(batches).getMaterialBatchList(eq(actor.factoryId()), argThat(p -> "不存在的原料".equals(p.getKeyword())), any(MaterialBatchListFilter.class));
        });
        bothEntries("列出所有物料批次", Map.of(), () -> clearInvocations(batches), wire -> {
            assertThat(wire).contains("SYN-BEAN-1", "SYN-NUT-1");
            verify(batches).getMaterialBatchList(eq(actor.factoryId()), any(PageRequest.class),
                    eq(new MaterialBatchListFilter(null, null, null)));
        });
    }

    @Test
    void suppliedCustomerKeywordsKeepPartialAndEmptyResultsInsideSelfScope() throws Exception {
        var repo = mock(CustomerRepository.class);
        var data = List.of(customer(actor.factoryId(), actor.id(), "海桐食品", "SYN-CUST-HIT"),
                customer(actor.factoryId(), actor.id(), "远航贸易", "SYN-CUST-OTHER"),
                customer(actor.factoryId(), actor.id(), "停用", "SYN-CUST-DISABLED"),
                customer(actor.factoryId(), actor.id() + 1, "海桐食品", "SYN-CUST-PEER"),
                customer("SYN-OTHER-FACTORY", actor.id(), "海桐食品", "SYN-CUST-FOREIGN"));
        when(repo.searchByFiltersPagedAndCreatedBy(anyString(), any(), isNull(), isNull(), isNull(), anyLong(), any()))
                .thenAnswer(call -> {
                    String keyword = call.getArgument(1);
                    return new PageImpl<>(data.stream()
                            .filter(c -> c.getFactoryId().equals(call.getArgument(0)) && c.getCreatedBy().equals(call.getArgument(5)))
                            .filter(c -> keyword == null || c.getName().contains(keyword) || c.getCustomerCode().startsWith(keyword))
                            .toList());
                });
        var scope = mock(DataScopeResolver.class);
        when(scope.resolve(actor.id())).thenReturn(DataScopeContext.builder().factoryId(actor.factoryId())
                .userId(actor.id()).roleCode(actor.role()).scope(DataScope.SELF).build());
        var service = new CustomerServiceImpl(repo, new CustomerMapper(), null);
        ReflectionTestUtils.setField(service, "dataScopeResolver", scope);
        when(scope.resolveCreatedByChain(any())).thenReturn(List.of(actor.id()));
        ReflectionTestUtils.setField(service, "businessRowScope", new com.cretas.aims.security.BusinessRowScope(scope, mock(org.springframework.jdbc.core.JdbcTemplate.class)));
        var tool = new CustomerSearchTool();
        ReflectionTestUtils.setField(tool, "customerService", service);
        ReflectionTestUtils.setField(tool, "entityResolver", new FactoryEntityResolver(mock(FactoryEntityDirectoryRepository.class),
                mock(FlywheelMasterDataRepository.class)));
        register("CUSTOMER_SEARCH", tool);

        assertCustomers(repo, "查一下名称包含海桐的客户", "海桐", "SYN-CUST-HIT");
        assertCustomers(repo, "找名称里带桐的客户", "桐", "SYN-CUST-HIT");
        assertCustomers(repo, "有没有名字包含竹溪的客户", "竹溪");
        assertCustomers(repo, "查一下这家客户", "SYN-CUST-H", "SYN-CUST-HIT");
        assertCustomers(repo, "查询客户“远航贸易”", "海桐", "SYN-CUST-HIT");
        assertCustomers(repo, "看看本厂所有客户", null, "SYN-CUST-HIT", "SYN-CUST-OTHER", "SYN-CUST-DISABLED");
        assertCustomers(repo, "查看“停用”的客户", null, "SYN-CUST-HIT", "SYN-CUST-OTHER", "SYN-CUST-DISABLED");
        assertCustomers(repo, "查询客户“远航贸易”", null, "SYN-CUST-OTHER");
    }

    private void assertCustomers(CustomerRepository repo, String text, String keyword, String... expected) throws Exception {
        var allIds = List.of("SYN-CUST-HIT", "SYN-CUST-OTHER", "SYN-CUST-DISABLED", "SYN-CUST-PEER", "SYN-CUST-FOREIGN");
        bothEntries(text, keyword == null ? Map.of() : Map.of("keyword", keyword), () -> clearInvocations(repo), wire -> {
            assertThat(allIds.stream().filter(wire::contains)).as(text).containsExactlyInAnyOrder(expected);
            verify(repo).searchByFiltersPagedAndCreatedBy(actor.factoryId(), keyword, null, null, null, actor.id(), Pageable.unpaged());
            verifyNoMoreInteractions(repo);
        });
    }

    private MaterialBatchService materialTool() {
        return materialTool(false);
    }

    private MaterialBatchService materialTool(boolean legacyComparison) {
        var directory = mock(FactoryEntityDirectoryRepository.class);
        var materials = new java.util.ArrayList<>(List.of(
                new Object[]{"M1", "青豆", "RM-BEAN", "配料", "kg", true},
                new Object[]{"M2", "板栗", "RM-NUT", "配料", "kg", true}));
        var batches = mock(MaterialBatchService.class);
        var today = LocalDate.now();
        var rows = new java.util.ArrayList<>(List.of(new Batch("M1", "青豆", "SYN-BEAN-1", "AVAILABLE", today),
                new Batch("M2", "板栗", "SYN-NUT-1", "EXPIRED", today.minusDays(30))));
        if (legacyComparison) {
            materials.add(new Object[]{"M5", "榛子", "SKU-NUT2", "配料", "kg", true});
            materials.add(new Object[]{"M6", "花生", "RM-NUT2", "配料", "kg", true});
            rows.add(new Batch("M5", "榛子", "SYN-HAZEL-1", "AVAILABLE", today));
            rows.add(new Batch("M6", "花生", "SYN-PEANUT-1", "AVAILABLE", today));
        } else {
            materials.add(new Object[]{"M3", "过期", "RM-COLLISION", "配料", "kg", true});
            materials.add(new Object[]{"M4", "SYN-BEAN-1", "RM-BATCH-COLLISION", "配料", "kg", true});
        }
        when(directory.findMaterialRows(actor.factoryId())).thenReturn(materials);
        when(batches.getMaterialBatchList(eq(actor.factoryId()), any(PageRequest.class), any(MaterialBatchListFilter.class)))
                .thenAnswer(call -> {
                    var matching = rows.stream().filter(row -> row.matches(call.getArgument(1), call.getArgument(2)))
                            .map(row -> MaterialBatchDTO.builder().batchNumber(row.number()).materialName(row.name()).build()).toList();
                    return PageResponse.of(matching, 1, 20, (long) matching.size());
                });
        var tool = new MaterialBatchQueryTool();
        ReflectionTestUtils.setField(tool, "materialBatchService", batches);
        ReflectionTestUtils.setField(tool, "entityResolver", new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class)));
        register("MATERIAL_BATCH_QUERY", tool);
        return batches;
    }

    private void assertBatch(MaterialBatchService batches, String text, Map<String, String> params, String expected,
                             String materialId, String keyword, String status, LocalDate from, LocalDate to) throws Exception {
        bothEntries(text, params, () -> clearInvocations(batches), wire -> {
            var ids = List.of("SYN-BEAN-1", "SYN-NUT-1").stream().filter(wire::contains).toList();
            assertThat(ids).as(text).isEqualTo(expected == null ? List.of() : List.of(expected));
            verify(batches).getMaterialBatchList(eq(actor.factoryId()), argThat(request ->
                            java.util.Objects.equals(keyword, request.getKeyword()) && java.util.Objects.equals(status, request.getStatus())),
                    eq(new MaterialBatchListFilter(materialId, from, to)));
            verifyNoMoreInteractions(batches);
        });
    }

    private void register(String code, ToolExecutor tool) {
        ReflectionTestUtils.setField(tool, "objectMapper", JSON);
        var intent = harness.intent(code, code, tool.getToolName(), ToolExecutor.AccessMode.READ);
        when(harness.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        harness.recognizerAnswers(IntentMatchResult.builder().bestMatch(intent).confidence(0.99)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).questionType(QuestionType.OPERATIONAL_COMMAND).build());
    }

    private void bothEntries(String text, Map<String, String> params, Runnable before, Consumer<String> verifyResult) throws Exception {
        bothEntries(text, params, before, "SUCCESS", verifyResult);
    }

    private void bothEntries(String text, Map<String, String> params, Runnable before, String expectedStatus,
                             Consumer<String> verifyResult) throws Exception {
        for (String endpoint : List.of("/execute", "/execute/stream")) {
            before.run();
            var exchange = mvc.perform(post("/api/mobile/{factory}/ai-intents" + endpoint, actor.factoryId())
                            .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                            .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(Map.of("userInput", text, "context", params))))
                    .andExpect(status().isOk()).andReturn();
            if (endpoint.endsWith("stream")) {
                exchange.getAsyncResult(5000);
                exchange = mvc.perform(asyncDispatch(exchange)).andExpect(status().isOk()).andReturn();
            }
            String wire = exchange.getResponse().getContentAsString(StandardCharsets.UTF_8);
            if (expectedStatus != null) assertThat(wire).as(text + endpoint).contains(expectedStatus);
            if (endpoint.endsWith("stream")) {
                assertThat(wire).containsOnlyOnce("event:result").containsOnlyOnce("event:complete").doesNotContain("event:error");
            }
            verifyResult.accept(wire);
        }
    }

    private static Customer customer(String factory, Long creator, String name, String id) {
        var customer = new Customer();
        customer.setId(id);
        customer.setFactoryId(factory);
        customer.setCreatedBy(creator);
        customer.setName(name);
        customer.setCustomerCode(id);
        customer.setIsActive(true);
        return customer;
    }

    private record Batch(String id, String name, String number, String status, LocalDate day) {
        boolean matches(PageRequest request, MaterialBatchListFilter filter) {
            return (filter.materialTypeId() == null || id.equals(filter.materialTypeId()))
                    && (request.getKeyword() == null || number.contains(request.getKeyword()) || name.contains(request.getKeyword()))
                    && (request.getStatus() == null || status.equals(request.getStatus()))
                    && (filter.receiptFrom() == null || !day.isBefore(filter.receiptFrom()))
                    && (filter.receiptTo() == null || !day.isAfter(filter.receiptTo()));
        }
    }
}
