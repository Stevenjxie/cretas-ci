package com.cretas.aims.service.yield.costview;

import com.alibaba.excel.EasyExcel;
import com.alibaba.excel.ExcelWriter;
import com.alibaba.excel.write.style.column.LongestMatchColumnWidthStyleStrategy;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.service.yield.costview.CostLaborReviewService.Result;
import com.cretas.aims.service.yield.costview.CostLaborReviewService.Row;
import org.apache.poi.ss.util.WorkbookUtil;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;

@Component
public class CostLaborReviewExport {
    private static final List<String> DETAIL_COLUMNS = List.of(
            "reportId", "reportDate", "process", "product", "order", "reporterId", "reporter",
            "basis", "goodQuantity", "outputUnit", "workMinutes", "personHours", "ruleStatus",
            "externalStatus", "ruleAmount", "externalAmount", "difference",
            "ruleSource", "costRuleId", "costRuleVersion", "revocationReason", "revocationDetail");

    public byte[] workbook(String factoryId, Result result) {
        var labels = ResourceBundle.getBundle("i18n.cost_labor_workbook",
                Locale.forLanguageTag(RequestLocaleContext.currentLanguage()),
                ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES));
        var filter = result.filter();
        List<List<Object>> metadata = List.of(
                List.of(labels.getString("factory"), factoryId),
                List.of(labels.getString("startDate"), filter.startDate().toString()),
                List.of(labels.getString("endDate"), filter.endDate().toString()),
                List.of(labels.getString("processFilter"), filter.process()),
                List.of(labels.getString("productFilter"), filter.productId()),
                List.of(labels.getString("orderFilter"), filter.order()),
                List.of(labels.getString("dataAsOf"), result.dataAsOf().toString()),
                List.of(labels.getString("exportedAt"), Instant.now().toString()),
                List.of(labels.getString("reporterPolicy"), labels.getString("reporterExplanation")),
                List.of(labels.getString("amountPolicy"), labels.getString("amountExplanation")),
                List.of(labels.getString("amountVisibility"),
                        labels.getString(result.amountsMasked() ? "masked" : "visible")),
                List.of(labels.getString("protectedScope"),
                        labels.getString(result.protectedReportsExcluded() ? "protectedExcluded" : "noProtected")),
                List.of(labels.getString("reviewCount"), Integer.toString(result.rows().size())));
        Map<Reporter, List<Row>> byReporter = new LinkedHashMap<>();
        for (Row row : result.rows()) {
            var reporter = new Reporter(row.reporterId(), row.reporterId() == null ? row.reporterName() : null);
            byReporter.computeIfAbsent(reporter, ignored -> new ArrayList<>()).add(row);
        }

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ExcelWriter writer = EasyExcel.write(output)
                .registerWriteHandler(new LongestMatchColumnWidthStyleStrategy()).build()) {
            writeSheet(writer, 0, labels.getString("guide"), labels, List.of("key", "value"), metadata);
            int index = 0;
            for (List<Row> rows : byReporter.values()) {
                Row first = rows.getFirst();
                String name = first.reporterName();
                if (name == null || name.isBlank()) {
                    name = first.reporterId() == null ? labels.getString("unknownReporter") : first.reporterId().toString();
                }
                String sheet = WorkbookUtil.createSafeSheetName(++index + "-" + name);
                writeSheet(writer, index, sheet, labels, DETAIL_COLUMNS,
                        rows.stream().map(row -> detail(row, labels)).toList());
            }
        }
        return output.toByteArray();
    }

    private static void writeSheet(ExcelWriter writer, int index, String name, ResourceBundle labels,
                                   List<String> columns, List<List<Object>> rows) {
        var headings = columns.stream().map(key -> List.of(labels.getString(key))).toList();
        writer.write(rows, EasyExcel.writerSheet(index, name).head(headings).build());
    }

    private static List<Object> detail(Row row, ResourceBundle labels) {
        // Null amount cells (including masked prices) stay blank, while identifiers remain text cells.
        return Arrays.asList(row.reportId().toString(), row.reportDate().toString(),
                row.processName() == null ? row.processId() : row.processName(),
                row.productName() == null ? row.productId() : row.productName(),
                row.orderNumber() == null ? row.orderId() : row.orderNumber(),
                row.reporterId() == null ? null : row.reporterId().toString(), row.reporterName(),
                labels.getString("basis." + row.basis().name()), row.goodQuantity(), row.outputUnit(),
                row.workMinutes(), row.personHours(),
                labels.getString("status." + row.ruleStatus().name()),
                labels.getString("status." + row.externalStatus().name()),
                row.ruleAmount(), row.externalAmount(), row.difference(),
                labels.getString("ruleSource." + row.ruleSource().name()),
                row.costRuleId() == null ? null : row.costRuleId().toString(), row.costRuleVersion(),
                row.revocationReason() == null ? null : labels.getString("revocation." + row.revocationReason().name()),
                row.revocationDetail());
    }

    private record Reporter(Long id, String nameWithoutId) {}
}
