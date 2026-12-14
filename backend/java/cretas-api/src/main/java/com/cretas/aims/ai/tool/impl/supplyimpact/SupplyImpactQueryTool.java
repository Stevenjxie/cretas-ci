package com.cretas.aims.ai.tool.impl.supplyimpact;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.OperationalCostVisibility;
import com.cretas.aims.dto.supplyimpact.SupplyImpactDTO;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.supplyimpact.SupplyImpactService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 供应商 / 原料影响分析 (只读): 断供 / 质量 / 涨价三种事件, 与 web 的「影响分析」同一个服务。
 */
@Component
public class SupplyImpactQueryTool extends AbstractBusinessTool {

    @Autowired
    private SupplyImpactService supplyImpactService;

    @Autowired
    private PriceMaskResolver priceMaskResolver;

    @Override
    public String getToolName() {
        return "supply_impact_query";
    }

    @Override
    public String getDescription() {
        return "供应商/原料影响分析(只读)。event=disruption 断供: 依赖该供应商或原料的配方、未来计划、库存能撑几天、受影响订单; "
                + "event=quality 质量问题: 某时间段入库批次的全部下游在制品/成品/发货/客户; "
                + "event=price 涨价: 原料涨 percent% 对各产品单位成本和未完成订单的影响。缺数据会如实列出。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("event", Map.of("type", "string", "enum", List.of("disruption", "quality", "price"),
                "description", "事件类型"));
        props.put("supplierId", Map.of("type", "string", "description", "供应商ID (与 materialTypeId 二选一; price 只能用原料)"));
        props.put("materialTypeId", Map.of("type", "string", "description", "原料品种ID"));
        props.put("horizonDays", Map.of("type", "integer", "description", "断供: 向后看几天, 默认14"));
        props.put("from", Map.of("type", "string", "description", "质量: 入库起始日期 yyyy-MM-dd"));
        props.put("to", Map.of("type", "string", "description", "质量: 入库结束日期 yyyy-MM-dd"));
        props.put("percent", Map.of("type", "number", "description", "涨价: 涨幅百分比, 如 10 表示涨10%"));
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", Collections.singletonList("event"));
        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.singletonList("event");
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        String event = getString(params, "event");
        String supplierId = getString(params, "supplierId");
        String materialTypeId = getString(params, "materialTypeId");
        Map<String, Object> result = new HashMap<>();
        String message = "影响分析完成 (只读); 请如实转述 gaps 里列出的缺数据项";
        switch (event == null ? "" : event) {
            case "disruption" -> result.put("analysis", supplyImpactService.disruption(
                    factoryId, supplierId, materialTypeId, getInteger(params, "horizonDays")));
            case "quality" -> result.put("analysis", supplyImpactService.quality(factoryId, supplierId, materialTypeId,
                    parseDate(getString(params, "from")), parseDate(getString(params, "to"))));
            case "price" -> {
                var source = supplyImpactService.price(factoryId, materialTypeId, getBigDecimal(params, "percent"));
                boolean price = replyShowsPriceSpec(context, PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION);
                boolean cost = !OperationalCostVisibility.masked(priceMaskResolver);
                result.put("analysis", price && cost ? source : visiblePrice(source, price, cost));
                if (!price) message += "。原料采购单价按权限不显示";
                if (!cost) message += "。产品成本按权限不显示";
            }
            default -> throw new IllegalArgumentException("event 必须是 disruption / quality / price");
        }
        result.put("event", event);
        result.put("message", message);
        return result;
    }

    private static Map<String, Object> visiblePrice(SupplyImpactDTO.PriceView source, boolean price, boolean cost) {
        // 自由文本可能同时含单价和成本。保留缺数代码，不把原说明交给对话层。
        var gaps = source.getGaps().stream().map(gap -> SupplyImpactDTO.Gap.builder()
                .code(gap.getCode()).message(switch (gap.getCode()) {
                    case "MATERIAL_NO_UNIT_PRICE" -> "物料档案缺少单价，计算可能使用计划快照";
                    case "RECIPE_WITHOUT_OPEN_PLAN" -> "部分配方没有未完成计划，仅列依赖";
                    case "PLAN_NO_SOURCE_ORDER" -> "部分计划没有来源订单，仅列同产品未发订单";
                    default -> "数据不完整，部分分析不可用";
                }).build()).toList();
        var products = source.getProducts().stream().map(row -> {
            var item = new LinkedHashMap<String, Object>();
            item.put("productTypeId", row.getProductTypeId());
            item.put("productName", row.getProductName());
            item.put("planNumber", row.getPlanNumber());
            item.put("plannedUnit", row.getPlannedUnit());
            item.put("quantityUnit", row.getQuantityUnit());
            // 单位用料量能让单价与单位成本相互推算，仅双授权时返回。
            if (cost) {
                item.put("unitCostBefore", row.getUnitCostBefore());
                item.put("unitCostDelta", row.getUnitCostDelta());
                item.put("planCostDelta", row.getPlanCostDelta());
            }
            if (row.getReason() != null) item.put("reason", "数据不足，无法量化该计划的成本变化");
            return item;
        }).toList();
        var analysis = new LinkedHashMap<String, Object>();
        analysis.put("subject", source.getSubject());
        analysis.put("percent", source.getPercent());
        if (price) analysis.put("currentUnitPrice", source.getCurrentUnitPrice());
        analysis.put("recipes", source.getRecipes());
        analysis.put("orders", source.getOrders());
        analysis.put("products", products);
        analysis.put("gaps", gaps);
        return analysis;
    }

    private static LocalDate parseDate(String s) {
        return s == null || s.isBlank() ? null : LocalDate.parse(s.trim());
    }

    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }

    @Override
    public ActionType getActionType() {
        return ActionType.READ;
    }

    /** 与 SupplyImpactController 同一道闸 (S6: AI 能做的 = App 里本来就能做的)。 */
    @Override
    public Set<String> getRequiredPermissions() {
        return Set.of("finance:read", "finance:read_write", "procurement:price:view");
    }
}
