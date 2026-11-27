package com.cretas.aims.service.yield.costview;

import com.cretas.aims.service.yield.costview.CostLaborReviewService.Filter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CostLaborImportWorkbookContractTest {
    @ParameterizedTest
    @CsvSource({
            "numeric, 40, 40.00",
            "numeric, 35.25, 35.25",
            "numeric, 12.345,",
            "numeric, -1,",
            "formula, 20+20,",
            "date, 40,"
    })
    void readsOnlyValidAmountsFromExcelCells(String kind, String contents, String expected) throws Exception {
        var parser = new CostLaborImportWorkbook();
        var date = LocalDate.of(2026, 11, 27);
        byte[] template = parser.template("F-TEST", new Filter(date, date, "", "", ""), Instant.EPOCH,
                List.of(new CostLaborImportWorkbook.TemplateRow("PLAN", "ORDER", "SKU", "Packing", null)));
        byte[] file;
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(template));
             var output = new ByteArrayOutputStream()) {
            var cell = book.getSheetAt(1).getRow(1).getCell(4);
            if ("formula".equals(kind)) {
                cell.setCellFormula(contents);
                book.getCreationHelper().createFormulaEvaluator().evaluateFormulaCell(cell);
            } else {
                cell.setCellValue(Double.parseDouble(contents));
            }
            if ("date".equals(kind)) {
                var style = book.createCellStyle();
                style.setDataFormat(book.createDataFormat().getFormat("yyyy-mm-dd"));
                cell.setCellStyle(style);
            }
            book.write(output);
            file = output.toByteArray();
        }
        var rows = parser.read(file);
        assertThat(rows).hasSize(1);
        var row = rows.getFirst();
        assertThat(row.planId()).isEqualTo("PLAN");
        if (expected == null) {
            assertThat(row.problem()).isEqualTo("invalidAmount");
            assertThat(row.amount()).isNull();
        } else {
            assertThat(row.problem()).isNull();
            assertThat(row.amount()).isEqualTo(new BigDecimal(expected));
            assertThat(row.amount().toString()).isEqualTo(expected);
        }
    }
}
