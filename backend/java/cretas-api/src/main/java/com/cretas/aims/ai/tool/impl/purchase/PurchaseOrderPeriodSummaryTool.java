package com.cretas.aims.ai.tool.impl.purchase;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.TimeRangeFilter;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.service.listsummary.ListSummaryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
@RequiredArgsConstructor
public class PurchaseOrderPeriodSummaryTool extends AbstractBusinessTool {

    private final ListSummaryService listSummaryService;
    private final BusinessRowScope rowScope;

    @Override
    public String getToolName() {
        return "purchase_order_period_summary";
    }

    @Override
    public String getDescription() {
        return "汇总本厂向供应商下的采购订单，按下单日期 orderDate（含首尾日）统计期间订单单数及下单金额（未税）。"
                + "金额类问题使用此工具，列表或仅查单数使用采购订单查询。收货、应付及付款是其他业务口径。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        return Map.of("type", "object", "properties", Map.of(
                "startDate", TimeRangeFilter.dateProperty("下单日期开始（含）"),
                "endDate", TimeRangeFilter.dateProperty("下单日期结束（含）")),
                "required", getRequiredParameters());
    }

    @Override
    protected List<String> getRequiredParameters() {
        return List.of("startDate", "endDate");
    }

    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }

    @Override
    public Set<String> getRequiredPermissions() {
        return Set.of("procurement:read", "procurement:read_write");
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        LocalDate from = TimeRangeFilter.parseDate(params.get("startDate"), "startDate");
        LocalDate to = TimeRangeFilter.parseDate(params.get("endDate"), "endDate");
        if (from == null || to == null || from.isAfter(to)) {
            throw new BusinessException(400, "请输入有效的下单日期范围（开始日期不晚于结束日期）");
        }
        var access = rowScope.recordAccessForExecution(factoryId, getUserId(context), getUserRole(context));
        boolean includeAmount = access.factoryUser() && replyShowsPriceSpec(context, PriceSensitive.PURCHASE_PRICE);
        var totals = listSummaryService.summarizePurchaseOrders(factoryId, from, to, access.creatorIds(),
                false, includeAmount);
        var result = new LinkedHashMap<String, Object>();
        result.put("totalElements", totals.count());
        if (includeAmount) {
            result.put("orderAmount", new OrderAmount(totals.totalAmount()));
        }
        result.put(TimeRangeFilter.APPLIED, Map.of("from", from.toString(), "to", to.toString()));
        return result;
    }

    public record OrderAmount(@PriceSensitive(permission = PriceSensitive.PURCHASE_PRICE) BigDecimal totalAmount) {}
}
