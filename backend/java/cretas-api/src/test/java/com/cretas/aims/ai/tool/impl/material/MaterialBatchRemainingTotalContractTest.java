package com.cretas.aims.ai.tool.impl.material;

import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.material.MaterialBatchDTO;
import com.cretas.aims.dto.material.MaterialBatchListFilter;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.repository.intent.FlywheelMasterDataRepository;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * STOCK-REMAINING-TOTAL-1215: 12-15 02:29 F006「这个月牛肉还剩多少」—— 句子里的「这个月」被当成入库日期窗口,
 * 回「没有找到名为 牛肉、入库日期不早于 2026-12-01、入库日期不晚于 2026-12-31 的原料批次（0 条）」, 读起来像没货。
 * 点名了一种原料 ⇒ 另给一行「当前剩余合计（不限入库日期）」; 批次列表照旧按窗口筛。
 * 真的: 工具、实体解析器、回复格式化; 桩: 批次服务 (按传进来的筛选条件作答) 与原料目录。
 */
@DisplayName("原料批次查询: 点名原料时另给不限入库日期的当前剩余合计")
class MaterialBatchRemainingTotalContractTest {

    private static final String FACTORY = "F006";
    private static final String LABEL = "当前剩余合计（不限入库日期）：";

    private final MaterialBatchService service = mock(MaterialBatchService.class);
    private final MaterialBatchQueryTool tool = new MaterialBatchQueryTool();
    private final List<PageRequest> requests = new ArrayList<>();
    private final List<MaterialBatchListFilter> filters = new ArrayList<>();
    /** 这一种原料的全部批次 (不限入库日期) 与落在入库日期窗口里的批次。 */
    private List<MaterialBatchDTO> all = List.of();
    private List<MaterialBatchDTO> inWindow = List.of();

    MaterialBatchRemainingTotalContractTest() {
        FactoryEntityDirectoryRepository directory = mock(FactoryEntityDirectoryRepository.class);
        ReflectionTestUtils.setField(tool, "materialBatchService", service);
        ReflectionTestUtils.setField(tool, "entityResolver",
                new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class)));
        when(directory.findMaterialRows(FACTORY)).thenReturn(List.<Object[]>of(
                new Object[]{"RMT-1", "牛肉", "M001", "肉类", "kg", true},
                new Object[]{"RMT-2", "牛腩", "M002", "肉类", "kg", true}));
        when(service.getMaterialBatchList(eq(FACTORY), any(), any())).thenAnswer(call -> {
            PageRequest request = call.getArgument(1);
            MaterialBatchListFilter filter = call.getArgument(2);
            requests.add(request);
            filters.add(filter);
            List<MaterialBatchDTO> rows = filter.receiptFrom() != null || filter.receiptTo() != null ? inWindow : all;
            int from = Math.min(rows.size(), (request.getPage() - 1) * request.getSize());
            int to = Math.min(rows.size(), from + request.getSize());
            return PageResponse.of(rows.subList(from, to), request.getPage(), request.getSize(), (long) rows.size());
        });
    }

    private static MaterialBatchDTO batch(String number, String quantity, String unit) {
        return MaterialBatchDTO.builder().batchNumber(number).materialTypeId("RMT-1").materialName("牛肉")
                .currentQuantity(quantity == null ? null : new BigDecimal(quantity)).quantityUnit(unit).build();
    }

    private String category = "MATERIAL";

    private String reply(Map<String, Object> params) throws Exception {
        // 线上结果先序列化成 JSON 形状再进格式化 (批次是 Map, 不是 DTO)
        Map<?, ?> result = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .convertValue(tool.doExecute(FACTORY, new HashMap<>(params), Map.of()), Map.class);
        return new ResultFormatterServiceImpl().format(IntentExecuteResponse.builder()
                .intentRecognized(true).intentCode("MATERIAL_BATCH_QUERY").intentCategory(category).status("SUCCESS").resultData(result).build());
    }

    private static Map<String, Object> thisMonth(String materialName) {
        return Map.of("materialName", materialName, "startDate", "2026-12-01", "endDate", "2026-12-31");
    }

    @Test
    @DisplayName("窗口里没有入库批次: 明说没有, 仍给当前剩余合计")
    void nothingReceivedInTheWindowStillShowsWhatIsLeft() throws Exception {
        all = List.of(batch("B-1101", "30", "kg"), batch("B-1120", "12.5", "kg"));
        String reply = reply(thisMonth("牛肉"));
        assertThat(reply).contains("没有找到名为 牛肉", "入库日期不早于 2026-12-01", "入库日期不晚于 2026-12-31", "（0 条）");
        assertThat(reply).contains(LABEL + "42.5kg（共 2 批）");
        // 合计那一次查询: 同一种原料, 不带入库日期
        assertThat(filters).anySatisfy(f -> {
            assertThat(f.materialTypeId()).isEqualTo("RMT-1");
            assertThat(f.receiptFrom()).isNull();
            assertThat(f.receiptTo()).isNull();
        });
        assertThat(filters).allSatisfy(f -> assertThat(f.materialTypeId()).isEqualTo("RMT-1"));
    }

    @Test
    @DisplayName("窗口里只有一部分批次: 列表只列窗口内的, 合计是全部")
    void partialReceiptsInTheWindowListTheWindowAndTotalEverything() throws Exception {
        all = List.of(batch("B-1101", "30", "kg"), batch("B-1205", "12.5", "kg"));
        inWindow = List.of(all.get(1));
        String reply = reply(thisMonth("牛肉"));
        assertThat(reply).contains("查询到 1 条原料记录", "B-1205").doesNotContain("B-1101");
        assertThat(reply).contains(LABEL + "42.5kg（共 2 批）");
        // 意图分类不同会走别的回复模板: 合计一行照样在, 且只出现一次
        category = "QUERY";
        assertThat(reply(thisMonth("牛肉"))).containsOnlyOnce(LABEL + "42.5kg（共 2 批）");
    }

    @Test
    @DisplayName("没有点名原料: 不加合计, 也不多查一次")
    void anUnnamedMaterialGetsNoTotalLine() throws Exception {
        all = List.of(batch("B-1101", "30", "kg"));
        inWindow = all;
        String reply = reply(Map.of("startDate", "2026-12-01", "endDate", "2026-12-31"));
        assertThat(reply).contains("B-1101").doesNotContain("当前剩余合计");
        assertThat(requests).hasSize(1);
    }

    @Test
    @DisplayName("没说入库日期且一页装得完: 合计直接用列表那一次查询, 不多查")
    void anUndatedQuestionThatFitsOnePageReadsOnce() throws Exception {
        all = List.of(batch("B-1101", "30", "kg"), batch("B-1120", "12.5", "kg"));
        assertThat(reply(Map.of("materialName", "牛肉"))).contains("B-1101").containsOnlyOnce(LABEL + "42.5kg（共 2 批）");
        assertThat(requests).hasSize(1);
    }

    @Test
    @DisplayName("没说入库日期但列表一页装不完: 合计不能只算这一页")
    void anUndatedQuestionBeyondOnePageStillTotalsEverything() throws Exception {
        List<MaterialBatchDTO> many = new ArrayList<>();
        for (int i = 0; i < 130; i++) many.add(batch("B-" + i, "1", "kg"));
        all = many;
        assertThat(reply(Map.of("materialName", "牛肉"))).contains(LABEL + "130kg（共 130 批）");
    }

    @Test
    @DisplayName("批次多于一页: 合计读完所有页, 不是第一页的和")
    void theTotalReadsEveryPage() throws Exception {
        List<MaterialBatchDTO> many = new ArrayList<>();
        for (int i = 0; i < 230; i++) many.add(batch("B-" + i, "1", "kg"));
        all = many;
        assertThat(reply(thisMonth("牛肉"))).contains(LABEL + "230kg（共 230 批）");
    }

    @Test
    @DisplayName("不同单位分别合计; 有批次没有账面数量就说算不出, 不给半个数")
    void unitsAreTotalledSeparatelyAndAMissingQuantityIsNotGuessed() throws Exception {
        all = List.of(batch("B-1", "30", "kg"), batch("B-2", "4", "箱"), batch("B-3", "2", "kg"));
        assertThat(reply(thisMonth("牛肉"))).contains(LABEL + "32kg、4箱（共 3 批）");
        all = List.of(batch("B-1", "30", "kg"), batch("B-2", null, "kg"));
        assertThat(reply(thisMonth("牛肉"))).contains(LABEL + "暂时算不出").doesNotContain("30kg（共");
    }

    @Test
    @DisplayName("说了状态: 合计按同一个状态算, 并写明")
    void aStatusConditionAppliesToTheTotalToo() throws Exception {
        all = List.of(batch("B-1", "30", "kg"));
        Map<String, Object> params = new HashMap<>(thisMonth("牛肉"));
        params.put("status", "AVAILABLE");
        String reply = reply(params);
        assertThat(reply).contains("当前剩余合计（不限入库日期，状态同上）：30kg（共 1 批）");
        assertThat(requests).allSatisfy(r -> assertThat(r.getStatus()).isEqualTo("AVAILABLE"));
    }
}
