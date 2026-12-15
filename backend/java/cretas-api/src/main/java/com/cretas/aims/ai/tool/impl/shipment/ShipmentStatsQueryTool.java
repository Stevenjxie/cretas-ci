package com.cretas.aims.ai.tool.impl.shipment;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.security.ShipmentRecordReadAccess;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.service.ShipmentRecordService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.cretas.aims.ai.tool.TimeRangeFilter;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.util.DateRangeUtils;
import java.time.Clock;
import java.time.ZoneId;
import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.*;

/**
 * 出货统计查询工具
 *
 * 查询出货统计数据，支持按时间周期或客户维度统计。
 * 返回总数、各状态数量、时间段内出货情况等统计信息。
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-07
 */
@Slf4j
@Component
public class ShipmentStatsQueryTool extends AbstractBusinessTool {

    @Autowired
    private ShipmentRecordService shipmentRecordService;
    @Autowired
    private FactorySettingsRepository factorySettingsRepository;
    private Clock clock = Clock.systemDefaultZone();

    @Override
    public java.util.Set<String> getRequiredPermissions() {
        return ShipmentRecordReadAccess.PERMISSIONS;
    }

    @Override
    public String getToolName() {
        return "shipment_stats_query";
    }

    @Override
    public String getDescription() {
        return "查询出货统计数据。" +
                "支持按时间周期（今日/本周/本月）或按客户维度统计。" +
                "返回总数、各状态数量（待发货、已发货、已送达、已退回）等信息。" +
                "适用场景：查看出货概况、业务报表、绩效统计。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");

        Map<String, Object> properties = new HashMap<>();

        // period: 时间周期（可选）
        Map<String, Object> period = new HashMap<>();
        period.put("type", "string");
        period.put("description", "统计时间周期");
        period.put("enum", Arrays.asList("today", "week", "month", "all"));
        properties.put("startDate", TimeRangeFilter.dateProperty("出货日期起（含）"));
        properties.put("endDate", TimeRangeFilter.dateProperty("出货日期止（含）"));
        properties.put("period", period);

        // customerId: 客户ID（可选）
        Map<String, Object> customerId = new HashMap<>();
        customerId.put("type", "string");
        customerId.put("description", "按客户ID筛选统计，可选");
        properties.put("customerId", customerId);

        schema.put("properties", properties);
        schema.put("required", Collections.emptyList());

        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.emptyList();
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) throws Exception {
        // 1. 获取参数
        String period = getString(params, "period", "all");
        String customerId = getString(params, "customerId");

        log.info("查询出货统计: factoryId={}, period={}, customerId={}",
                factoryId, period, customerId);

        LocalDate startDate = TimeRangeFilter.parseDate(params.get("startDate"), "startDate");
        LocalDate endDate = TimeRangeFilter.parseDate(params.get("endDate"), "endDate");
        String input = getString(params, "originalUserInput", getString(params, "userInput"));
        if (input == null && context != null) {
            input = getString(context, "userInput");
            if (input == null && context.get("request") instanceof com.cretas.aims.dto.ai.IntentExecuteRequest request) {
                input = request.getUserInput();
            }
        }
        if (startDate != null && endDate != null && !startDate.isAfter(endDate)) {
            period = "custom";
        } else if (startDate != null || endDate != null || params.containsKey(TimeRangeFilter.SAID)
                || ("all".equalsIgnoreCase(period) && TimeRangeFilter.mentionsOrderTime(input))) {
            return clarifyPeriod();
        } else if (!"all".equalsIgnoreCase(period)) {
            Clock local = factorySettingsRepository.findByFactoryId(factoryId)
                    .map(com.cretas.aims.entity.FactorySettings::getTimezone)
                    .filter(zone -> !zone.isBlank()).map(zone -> clock.withZone(ZoneId.of(zone.trim()))).orElse(clock);
            endDate = LocalDate.now(local);
            startDate = switch (period.toLowerCase(Locale.ROOT)) {
                case "today" -> endDate;
                case "week" -> DateRangeUtils.getWeekStart(endDate);
                case "month" -> DateRangeUtils.getMonthStart(endDate);
                default -> null;
            };
            if (startDate == null) return clarifyPeriod();
        }

        // 3. 获取统计数据
        long total;
        long pending;
        long shipped;
        long delivered;
        long returned;

        List<ShipmentRecord> records = new ArrayList<>();
        int page = 0;
        org.springframework.data.domain.Page<ShipmentRecord> batch;
        do {
            batch = shipmentRecordService.searchFiltered(factoryId,
                    customerId == null || customerId.isBlank() ? null : customerId, null,
                    startDate, startDate == null ? null : endDate, page++, 500);
            batch.getContent().stream().filter(r -> r.getDeletedAt() == null).forEach(records::add);
        } while (batch.hasNext());
        total = records.size();
        pending = countByStatus(records, "pending");
        shipped = countByStatus(records, "shipped");
        delivered = countByStatus(records, "delivered");
        returned = countByStatus(records, "returned");
        Map<String, BigDecimal> quantitiesByUnit = new TreeMap<>();
        for (ShipmentRecord record : records) {
            if (("shipped".equalsIgnoreCase(record.getStatus()) || "delivered".equalsIgnoreCase(record.getStatus()))
                    && record.getQuantity() != null) {
                String unit = record.getUnit() == null || record.getUnit().isBlank() ? "单位未记录" : record.getUnit().trim();
                quantitiesByUnit.merge(unit, record.getQuantity(), BigDecimal::add);
            }
        }

        // 4. 计算完成率
        double completionRate = total > 0 ? (double) delivered / total * 100 : 0;
        double inProgressRate = total > 0 ? (double) (pending + shipped) / total * 100 : 0;

        // 5. 构建返回结果
        Map<String, Object> result = new HashMap<>();
        result.put("period", period);
        if (startDate != null) {
            result.put(TimeRangeFilter.APPLIED, Map.of("from", startDate.toString(), "to", endDate.toString()));
        }
        if (customerId != null) {
            result.put("customerId", customerId);
        }

        // 统计数据
        Map<String, Object> stats = new HashMap<>();
        stats.put("total", total);
        stats.put("pending", pending);
        stats.put("shipped", shipped);
        stats.put("delivered", delivered);
        stats.put("returned", returned);
        if (total > 0) {
            stats.put("completionRate", String.format("%.1f%%", completionRate));
            stats.put("inProgressRate", String.format("%.1f%%", inProgressRate));
        }
        result.put("stats", stats);
        result.put("quantitiesByUnit", quantitiesByUnit);
        String range = startDate == null ? "全部" : startDate.equals(endDate)
                ? startDate.toString() : startDate + " 至 " + endDate;
        String summary = String.format(
                "出货统计（%s）：单据总计%d条，待发货%d，已发货%d，已送达%d，已退回%d",
                range, total, pending, shipped, delivered, returned);
        if (total > 0) summary += "，完成率" + stats.get("completionRate");
        if (records.stream().anyMatch(r -> r.getQuantity() == null &&
                ("shipped".equalsIgnoreCase(r.getStatus()) || "delivered".equalsIgnoreCase(r.getStatus())))) {
            summary += "；有单据数量缺失，仅汇总已记录数量";
        }
        if (!quantitiesByUnit.isEmpty()) {
            summary += "；已发货及已送达数量：" + quantitiesByUnit.entrySet().stream()
                    .map(e -> e.getValue().stripTrailingZeros().toPlainString() + e.getKey())
                    .collect(java.util.stream.Collectors.joining("、"));
        }
        result.put("summary", summary);
        result.put("message", summary);

        log.info("出货统计查询完成: {}", summary);

        return result;
    }

    /**
     * 按状态统计数量
     */
    private long countByStatus(List<ShipmentRecord> records, String status) {
        return records.stream()
                .filter(r -> status.equalsIgnoreCase(r.getStatus()))
                .count();
    }

    /**
     * 获取周期描述
     */
    private Map<String, Object> clarifyPeriod() {
        String question = getParameterQuestion("period");
        return Map.of("needMoreInfo", true, "summary", question, "message", question);
    }

    @Override
    protected String getParameterQuestion(String paramName) {
        Map<String, String> questions = new HashMap<>();
        questions.put("period", "请问您要查询哪个时间段的统计？可选：today（今日）、week（本周）、month（本月）、all（全部）");
        questions.put("customerId", "请问您要按哪个客户筛选统计？请提供客户ID。");

        String question = questions.get(paramName);
        return question != null ? question : super.getParameterQuestion(paramName);
    }

    @Override
    protected String getParameterDisplayName(String paramName) {
        Map<String, String> displayNames = new HashMap<>();
        displayNames.put("period", "统计周期");
        displayNames.put("customerId", "客户ID");

        String name = displayNames.get(paramName);
        return name != null ? name : super.getParameterDisplayName(paramName);
    }

    /** spec §8.2 只读查询, 无副作用 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }
}
