package com.cretas.aims.ai.tool.impl.production;

import com.cretas.aims.exception.BusinessException;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.ZoneId;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

public record ProductionReadWindow(LocalDate start, LocalDate end, String period) {
    public static LocalDate today(Clock clock) {
        return LocalDate.ofInstant(clock.instant(), ZoneId.of("Asia/Shanghai"));
    }

    public static void addParameters(Map<String, Object> properties, String defaultPeriod) {
        properties.put("period", Map.of("type", "string", "default", defaultPeriod,
                "enum", List.of("today", "week", "last_week", "month", "last_month", "quarter", "year"),
                "description", "自然周期：今日、本周、上周、本月、上月、本季度、本年。显式起止日期优先。"));
        properties.put("startDate", Map.of("type", "string", "format", "date", "description", "开始日期（含）"));
        properties.put("endDate", Map.of("type", "string", "format", "date", "description", "结束日期（含）"));
    }

    public static ProductionReadWindow resolve(String period, String startDate, String endDate, LocalDate today) {
        if (startDate != null || endDate != null) {
            if (startDate == null || endDate == null) {
                throw new BusinessException(400, "请同时提供开始日期和结束日期");
            }
            try {
                LocalDate start = LocalDate.parse(startDate);
                LocalDate end = LocalDate.parse(endDate);
                if (start.isAfter(end)) throw new BusinessException(400, "开始日期不能晚于结束日期");
                return new ProductionReadWindow(start, end, "custom");
            } catch (DateTimeParseException ex) {
                throw new BusinessException(400, "日期格式应为 yyyy-MM-dd");
            }
        }
        LocalDate monday = today.with(DayOfWeek.MONDAY);
        LocalDate monthStart = today.withDayOfMonth(1);
        return switch (period) {
            case "today" -> new ProductionReadWindow(today, today, period);
            case "week", "this_week" -> new ProductionReadWindow(monday, monday.plusDays(6), "week");
            case "last_week" -> new ProductionReadWindow(monday.minusWeeks(1), monday.minusDays(1), period);
            case "month", "this_month" -> new ProductionReadWindow(monthStart,
                    monthStart.plusMonths(1).minusDays(1), "month");
            case "last_month" -> new ProductionReadWindow(monthStart.minusMonths(1), monthStart.minusDays(1), period);
            case "quarter" -> new ProductionReadWindow(monthStart.minusMonths((today.getMonthValue() - 1) % 3), today, period);
            case "year" -> new ProductionReadWindow(today.withDayOfYear(1), today, period);
            default -> throw new BusinessException(400, "不支持的生产查询周期");
        };
    }

    public String dates() {
        return start + " 至 " + end;
    }
}
