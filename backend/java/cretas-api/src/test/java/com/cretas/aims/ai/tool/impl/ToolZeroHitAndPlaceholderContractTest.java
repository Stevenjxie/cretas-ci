package com.cretas.aims.ai.tool.impl;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.impl.crm.CustomerSearchTool;
import com.cretas.aims.ai.tool.impl.hr.EmployeeWorkLocationQueryTool;
import com.cretas.aims.ai.tool.impl.material.MaterialCatalogSearchTool;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.dto.material.RawMaterialTypeDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.repository.LineScheduleRepository;
import com.cretas.aims.repository.ProductionLineRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.WorkerAssignmentRepository;
import com.cretas.aims.repository.intent.FlywheelMasterDataRepository;
import com.cretas.aims.security.CustomerScopeTestFixture;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.RawMaterialTypeService;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** B199/B200-TOOL-FIX-1202: 三个只读工具的零命中与占位词语义, 全部走工具真实的 execute 入口。 */
class ToolZeroHitAndPlaceholderContractTest {
    private static final String F = "F006";
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private JsonNode execute(AbstractBusinessTool tool, String args) throws Exception {
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        return mapper.readTree(tool.execute(ToolCall.of("test", tool.getToolName(), args),
                Map.of("factoryId", F, "userId", 1L)));
    }

    // ---------------------------------------------------------------- 1. 客户零命中不能变全表

    private CustomerSearchTool customerTool(CustomerService service) {
        var tool = new CustomerSearchTool();
        ReflectionTestUtils.setField(tool, "businessRowScope", CustomerScopeTestFixture.unrestricted());
        ReflectionTestUtils.setField(tool, "customerService", service);
        ReflectionTestUtils.setField(tool, "entityResolver", new FactoryEntityResolver(
                mock(FactoryEntityDirectoryRepository.class), mock(FlywheelMasterDataRepository.class)));
        return tool;
    }

    private CustomerService customers() {
        var service = mock(CustomerService.class);
        when(service.searchCustomersInActorScope(F, null)).thenReturn(List.of(
                CustomerDTO.builder().id("C1").name("甲客户").customerCode("K-1").build(),
                CustomerDTO.builder().id("C2").name("乙客户").customerCode("K-2").build(),
                CustomerDTO.builder().id("C3").name("丙客户").customerCode("K-3").build()));
        when(service.searchCustomersInActorScope(eq(F), eq("零命中词"))).thenReturn(List.of());
        return service;
    }

    @Test
    void keywordGivenByTheModelForAMissingCustomerSaysNoneInsteadOfListingEveryone() throws Exception {
        var tool = customerTool(customers());
        String out = execute(tool, "{\"keyword\":\"不存在测试客户ZZRET1202\","
                + "\"originalUserInput\":\"查一下客户不存在测试客户ZZRET1202的档案\"}").toString();
        assertThat(out).contains("没有找到", "不存在测试客户ZZRET1202")
                .doesNotContain("甲客户", "乙客户", "丙客户", "K-1", "K-2", "K-3");
    }

    @Test
    void explicitlyMarkedMissingCustomerStillReportsMissing() throws Exception {
        var tool = customerTool(customers());
        String out = execute(tool, "{\"originalUserInput\":\"查一下叫冬瓜的客户档案\"}").toString();
        assertThat(out).contains("没有找到", "冬瓜").doesNotContain("甲客户", "乙客户", "丙客户");
    }

    /** 普通名词 (信息/订单/列表/清单) 不是客户名: 没有 keyword、也没有显式标记时不得报「没有找到」, 保持原行为列全表。 */
    @Test
    void ordinaryNounsAfterTheWordCustomerAreNotTreatedAsAMissingCustomerName() throws Exception {
        var tool = customerTool(customers());
        for (String input : List.of("查看客户信息的档案", "查看客户订单的档案", "查看客户列表的档案",
                "查看客户清单的资料", "列出所有客户", "客户有哪些")) {
            String out = execute(tool, "{\"originalUserInput\":\"" + input + "\"}").toString();
            assertThat(out).as(input).doesNotContain("没有找到").contains("甲客户", "乙客户", "丙客户");
        }
    }

    @Test
    void keywordWithZeroHitsReturnsNoCustomersAndAHint() throws Exception {
        var tool = customerTool(customers());
        JsonNode data = execute(tool, "{\"keyword\":\"零命中词\"}").path("data");
        assertThat(data.path("count").asInt(-1)).isZero();
        assertThat(data.path("customers").size()).isZero();
        assertThat(data.toString()).contains("没有找到", "零命中词", "去掉条件").doesNotContain("甲客户");
    }

    @Test
    void listingEveryoneStillWorksWhenNoNameWasGiven() throws Exception {
        var tool = customerTool(customers());
        for (String input : List.of("查一下客户列表", "查看客户全部的档案")) {
            String out = execute(tool, "{\"originalUserInput\":\"" + input + "\"}").toString();
            assertThat(out).as(input).contains("甲客户", "乙客户", "丙客户");
        }
        String noInput = execute(tool, "{}").toString();
        assertThat(noInput).contains("甲客户", "乙客户", "丙客户");
    }

    // ---------------------------------------------------------------- 2. 物料: 品类泛词前缀

    private MaterialCatalogSearchTool materialTool(RawMaterialTypeService service) {
        return new MaterialCatalogSearchTool(service);
    }

    private static PageResponse<RawMaterialTypeDTO> page(String... names) {
        var rows = java.util.Arrays.stream(names).map(n -> RawMaterialTypeDTO.builder().name(n).code("C-" + n)
                .unit("kg").build()).toList();
        return PageResponse.of(rows, 1, 20, (long) rows.size());
    }

    @Test
    void genericCategoryPrefixIsStrippedOnlyAfterTheLiteralKeywordMisses() throws Exception {
        var service = mock(RawMaterialTypeService.class);
        when(service.searchMaterialTypes(eq(F), eq("物料演示·鲜牛腱"), any())).thenReturn(page());
        when(service.searchMaterialTypes(eq(F), eq("演示·鲜牛腱"), any())).thenReturn(page("演示·鲜牛腱"));
        String out = execute(materialTool(service),
                "{\"keyword\":\"物料演示·鲜牛腱\",\"originalUserInput\":\"查一下物料演示·鲜牛腱的档案\"}").toString();
        assertThat(out).contains("演示·鲜牛腱").doesNotContain("没有找到")
                // 去前缀后才命中: 回答里要说明是按去掉前缀后的词查到的, 不能当成原词精确命中
                .contains("原词「物料演示·鲜牛腱」没有直接命中", "去掉品类前缀后的「演示·鲜牛腱」");
    }

    @Test
    void aMaterialWhoseRealNameStartsWithTheGenericWordIsFoundByTheLiteralKeyword() throws Exception {
        var service = mock(RawMaterialTypeService.class);
        when(service.searchMaterialTypes(eq(F), eq("物料架"), any())).thenReturn(page("物料架"));
        String out = execute(materialTool(service), "{\"keyword\":\"物料架\"}").toString();
        assertThat(out).contains("物料架").doesNotContain("没有直接命中", "去掉品类前缀");
        verify(service, never()).searchMaterialTypes(eq(F), eq("架"), any());
    }

    @Test
    void missingMaterialStillReportsNotFoundWithTheOriginalKeyword() throws Exception {
        var service = mock(RawMaterialTypeService.class);
        when(service.searchMaterialTypes(eq(F), any(), any())).thenReturn(page());
        String out = execute(materialTool(service), "{\"keyword\":\"物料不存在ZZ\"}").toString();
        assertThat(out).contains("没有找到", "物料不存在ZZ");
        verify(service).searchMaterialTypes(eq(F), eq("不存在ZZ"), any());
    }

    // ---------------------------------------------------------------- 3. 员工车间: 占位词不是人名

    private EmployeeWorkLocationQueryTool employeeTool(UserRepository users) {
        var tool = new EmployeeWorkLocationQueryTool();
        ReflectionTestUtils.setField(tool, "userRepository", users);
        ReflectionTestUtils.setField(tool, "workerAssignmentRepository", mock(WorkerAssignmentRepository.class));
        ReflectionTestUtils.setField(tool, "lineScheduleRepository", mock(LineScheduleRepository.class));
        ReflectionTestUtils.setField(tool, "productionLineRepository", mock(ProductionLineRepository.class));
        return tool;
    }

    @Test
    void placeholderNamesAreTreatedAsNoNameAndAskForTheName() throws Exception {
        var users = mock(UserRepository.class);
        var tool = employeeTool(users);
        String noName = execute(tool, "{}").toString();
        assertThat(noName).contains("NEED_MORE_INFO");
        for (String placeholder : List.of("员工", "员工车间", "工人", "人员", "某某", "xx", "XX")) {
            String out = execute(tool, "{\"name\":\"" + placeholder + "\"}").toString();
            assertThat(out).as(placeholder).contains("NEED_MORE_INFO").doesNotContain("没有找到叫");
        }
        verifyNoInteractions(users);
    }

    @Test
    void realNamesStillGoToTheLookup() throws Exception {
        var users = mock(UserRepository.class);
        var u = new User();
        u.setId(1L);
        u.setFactoryId(F);
        u.setFullName("张三");
        u.setUsername("u011");
        u.setDepartment("production");
        when(users.findByFactoryIdAndIsActive(F, true)).thenReturn(List.of(u));
        var tool = employeeTool(users);
        assertThat(execute(tool, "{\"name\":\"张三\"}").toString()).contains("FOUND").doesNotContain("NEED_MORE_INFO");
        // 名字里带「工人」二字但不全是泛指词, 仍按人名查 (查不到如实说没有)
        assertThat(execute(tool, "{\"name\":\"张工人\"}").toString()).contains("没有找到叫");
    }
}
