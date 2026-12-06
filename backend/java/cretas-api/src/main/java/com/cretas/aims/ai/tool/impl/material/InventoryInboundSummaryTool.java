package com.cretas.aims.ai.tool.impl.material;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.TimeRangeFilter;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.service.inventory.InventoryInboundSummaryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * inventory_inbound_summary — 期间入库流水汇总 (B291, 只读)。
 *
 * <p>回答「本月入库重量 / 本月成品入库总重量 / 本月原料入库重量 / 今天入库了多少批」:
 * 按入库时间汇总入库流水, 原料与成品分开, 按单位分别合计。不要批次号, 不读当前库存快照。</p>
 */
@Component
@RequiredArgsConstructor
public class InventoryInboundSummaryTool extends AbstractBusinessTool {

    private final InventoryInboundSummaryService inboundSummaryService;
    private final FactorySettingsRepository factorySettingsRepository;
    private final Clock productionReadClock;

    @Override
    public String getToolName() {
        return "inventory_inbound_summary";
    }

    @Override
    public String getDescription() {
        return "按入库时间汇总本厂一段期间的入库流水：原料入库（按入库日期）与成品生产入库（按入库时间）分开，"
                + "各自按单位分别合计数量（kg 与箱等不同单位不相加）并给出入库批次数。"
                + "用于「本月入库重量」「本月原料/成品入库多少公斤」「今天入库了多少批」，不需要批次号。"
                + "不是当前库存余量或库存金额（那是库存报表），也不列逐批明细（那是原料批次查询）。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> inboundType = new LinkedHashMap<>();
        inboundType.put("type", "string");
        inboundType.put("enum", List.of("RAW", "FINISHED", "ALL"));
        inboundType.put("description", "RAW=只看原料入库, FINISHED=只看成品入库, ALL=两者都给但分开合计（默认）");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("startDate", TimeRangeFilter.dateProperty("入库时间开始（含）"));
        properties.put("endDate", TimeRangeFilter.dateProperty("入库时间结束（含）"));
        properties.put("inboundType", inboundType);
        return Map.of("type", "object", "properties", properties, TimeRangeFilter.DEFAULT_RECENT_DAYS, 7, "required", getRequiredParameters());
    }

    @Override
    protected List<String> getRequiredParameters() {
        return List.of();
    }

    @Override
    protected String getParameterQuestion(String paramName) {
        return switch (paramName) {
            case "startDate", "endDate" -> "请问要统计哪段时间的入库？例如本月、上周或具体日期。";
            default -> null;
        };
    }

    @Override
    protected String getParameterDisplayName(String paramName) {
        return switch (paramName) {
            case "startDate" -> "入库开始日期";
            case "endDate" -> "入库结束日期";
            case "inboundType" -> "入库类别";
            default -> paramName;
        };
    }

    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }

    /** 与原料批次查询 (material_batch_query) 同一组仓储/库存读权限, 不放宽。 */
    @Override
    public Set<String> getRequiredPermissions() {
        return Set.of("warehouse:read", "warehouse:read_write", "inventory:read", "inventory:read_write");
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        LocalDate from = TimeRangeFilter.parseDate(params.get("startDate"), "startDate");
        LocalDate to = TimeRangeFilter.parseDate(params.get("endDate"), "endDate");
        boolean defaultWindow = from == null && to == null;
        if (defaultWindow) {
            String zone = factorySettingsRepository.findByFactoryId(factoryId)
                    .map(FactorySettings::getTimezone).filter(value -> !value.isBlank()).orElse("Asia/Shanghai");
            try {
                to = LocalDate.now(productionReadClock.withZone(ZoneId.of(zone.trim())));
            } catch (DateTimeException e) {
                throw new BusinessException(400, "工厂时区无效，请检查工厂设置");
            }
            from = to.minusDays(6);
        }
        if (from == null || to == null || from.isAfter(to)) {
            throw new BusinessException(400, "请输入有效的入库日期范围（开始日期不晚于结束日期）");
        }
        InventoryInboundSummaryService.Scope scope = scopeOf(params.get("inboundType"));
        Map<String, Object> result = new LinkedHashMap<>(inboundSummaryService.summarize(factoryId, from, to, scope));
        if (defaultWindow) {
            result.put("message", "默认按最近 7 天（" + from + " 至 " + to + "）统计。\n" + result.get("message"));
        } else if (!Boolean.TRUE.equals(params.get(TimeRangeFilter.DEFAULT_WINDOW))) {
            result.put("message", "统计区间 " + from + " 至 " + to + "。\n" + result.get("message"));
        }
        result.put(TimeRangeFilter.APPLIED, Map.of("from", from.toString(), "to", to.toString()));
        return result;
    }

    private static InventoryInboundSummaryService.Scope scopeOf(Object raw) {
        if (raw == null || raw.toString().isBlank()) {
            return InventoryInboundSummaryService.Scope.ALL;
        }
        try {
            return InventoryInboundSummaryService.Scope.valueOf(raw.toString().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "入库类别只能是 RAW（原料）、FINISHED（成品）或 ALL（全部）");
        }
    }
}
