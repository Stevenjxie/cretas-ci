package com.cretas.aims.service.yield.costview;

import com.alibaba.excel.annotation.ExcelProperty;
import com.cretas.aims.service.yield.costview.CostLaborReviewService.Result;
import com.cretas.aims.service.yield.costview.CostLaborReviewService.Row;
import com.cretas.aims.service.yield.costview.CostLaborReviewService.Status;
import com.cretas.aims.utils.ExcelUtil;
import com.cretas.aims.utils.ExcelUtil.SheetData;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.apache.poi.ss.util.WorkbookUtil;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
public class CostLaborReviewExport {
    private final ExcelUtil excel;

    public byte[] workbook(String factoryId, Result result) {
        var filter = result.filter();
        List<Metadata> metadata = List.of(
                new Metadata("工厂", factoryId),
                new Metadata("开始报工日（含）", filter.startDate().toString()),
                new Metadata("截止报工日（含）", filter.endDate().toString()),
                new Metadata("工序筛选", filter.process()),
                new Metadata("产品筛选", filter.productId()),
                new Metadata("工单筛选", filter.order()),
                new Metadata("数据时点（UTC）", result.dataAsOf().toString()),
                new Metadata("导出时间（UTC）", Instant.now().toString()),
                new Metadata("责任人口径", "按报工人归组，同名按报工人 ID 区分。"),
                new Metadata("金额口径", "CNY。计件按良品件数，计时按人时。仅汇总已算出的金额。"),
                new Metadata("金额可见性", result.amountsMasked() ? "金额已遮罩" : "可见"),
                new Metadata("保密范围", result.protectedReportsExcluded() ? "已排除受保护报工" : "无受保护产品"),
                new Metadata("待补条数", Integer.toString(result.rows().size())));
        List<SheetData<?>> sheets = new ArrayList<>();
        sheets.add(new SheetData<>(metadata, Metadata.class, "导出说明"));
        Map<Reporter, List<Detail>> byReporter = new LinkedHashMap<>();
        for (Row row : result.rows()) {
            var reporter = new Reporter(row.reporterId(), row.reporterId() == null ? row.reporterName() : null);
            byReporter.computeIfAbsent(reporter, ignored -> new ArrayList<>()).add(new Detail(row));
        }
        int index = 0;
        for (List<Detail> rows : byReporter.values()) {
            Detail first = rows.get(0);
            String name = first.reporterName == null || first.reporterName.isBlank()
                    ? first.reporterId == null ? "未登记报工人" : first.reporterId
                    : first.reporterName;
            sheets.add(new SheetData<>(rows, Detail.class, WorkbookUtil.createSafeSheetName(++index + "-" + name)));
        }
        return excel.exportMultiSheetExcel(sheets);
    }

    private record Reporter(Long id, String nameWithoutId) {}

    @Getter
    @AllArgsConstructor
    public static class Metadata {
        @ExcelProperty("项目") private final String key;
        @ExcelProperty("值") private final String value;
    }

    @Getter
    public static class Detail {
        @ExcelProperty("报工 ID") private final String reportId;
        @ExcelProperty("报工日") private final String reportDate;
        @ExcelProperty("工序") private final String process;
        @ExcelProperty("产品") private final String product;
        @ExcelProperty("工单") private final String order;
        @ExcelProperty("报工人 ID") private final String reporterId;
        @ExcelProperty("报工人") private final String reporterName;
        @ExcelProperty("计价方式") private final String basis;
        @ExcelProperty("良品量") private final BigDecimal goodQuantity;
        @ExcelProperty("报工单位") private final String outputUnit;
        @ExcelProperty("登记时长（分钟）") private final Integer workMinutes;
        @ExcelProperty("人时") private final BigDecimal personHours;
        @ExcelProperty("规则状态") private final String ruleStatus;
        @ExcelProperty("外部状态") private final String externalStatus;
        @ExcelProperty("规则人工金额（CNY）") private final BigDecimal ruleAmount;
        @ExcelProperty("外部人工金额（CNY）") private final BigDecimal externalAmount;
        @ExcelProperty("差额（CNY）") private final BigDecimal difference;

        Detail(Row row) {
            reportId = row.reportId().toString();
            reportDate = row.reportDate().toString();
            process = row.processName() == null ? row.processId() : row.processName();
            product = row.productName() == null ? row.productId() : row.productName();
            order = row.orderNumber() == null ? row.orderId() : row.orderNumber();
            reporterId = row.reporterId() == null ? null : row.reporterId().toString();
            reporterName = row.reporterName();
            basis = row.basis() == CostLaborReviewService.Basis.PIECE ? "计件" : "计时";
            goodQuantity = row.goodQuantity();
            outputUnit = row.outputUnit();
            workMinutes = row.workMinutes();
            personHours = row.personHours();
            ruleStatus = label(row.ruleStatus());
            externalStatus = switch (row.externalStatus()) {
                case NO_EXTERNAL_DATA -> "无外部数据";
            };
            ruleAmount = row.ruleAmount();
            externalAmount = row.externalAmount();
            difference = row.difference();
        }

        private static String label(Status status) {
            return switch (status) {
                case MATCHED -> "已匹配";
                case UNMATCHED_RULE -> "未匹配规则";
                case MISSING_HOURS -> "缺工时";
                case MISSING_UNIT -> "缺单位";
                case INCOMPARABLE_UNIT -> "单位不可比";
                case MISSING_QUANTITY -> "缺数量";
                case INVALID_QUANTITY -> "数量无效";
                case RULE_DISABLED -> "规则已停用";
            };
        }
    }
}
