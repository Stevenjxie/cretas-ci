package com.cretas.aims.controller;

import com.cretas.aims.service.smartbi.impl.ExcelDynamicParserServiceImpl;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SmartBICsvSheetContractTest {
    private final SmartBIUploadController controller = new SmartBIUploadController(
            new ExcelDynamicParserServiceImpl(null), null, null, null, null, null, null);

    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "UTF-8-BOM", "GBK"})
    void previewsOneCsvSheet(String encoding) {
        String csv = "\"品名,规格\",数量\r\n\"红茶\r\n大杯\",2\r\n";
        if (encoding.endsWith("-BOM")) csv = "\uFEFF" + csv;
        var file = new MockMultipartFile("file", "销量.CSV", "text/csv",
                csv.getBytes(Charset.forName(encoding.replace("-BOM", ""))));
        var body = controller.listSheets("F006", file).getBody();
        assertTrue(body.getSuccess(), body.getMessage());
        assertEquals(1, body.getData().size());
        var sheet = body.getData().getFirst();
        assertEquals(0, sheet.getIndex());
        assertEquals("销量", sheet.getName());
        assertFalse(sheet.getEmpty());
        assertEquals(2, sheet.getRowCount());
        assertEquals(2, sheet.getColumnCount());
        assertEquals(List.of("品名,规格", "数量"), sheet.getPreviewHeaders());
    }

    @Test
    void keepsWorkbookSheetsInOrder() throws Exception {
        try (var workbook = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            workbook.createSheet("Sales").createRow(0).createCell(0).setCellValue("SKU");
            workbook.createSheet("Empty");
            workbook.write(out);
            var file = new MockMultipartFile("file", "sales.xlsx", null, out.toByteArray());
            var body = controller.listSheets("F006", file).getBody();
            assertTrue(body.getSuccess(), body.getMessage());
            var sheets = body.getData();
            assertEquals(2, sheets.size());
            assertEquals("Sales", sheets.getFirst().getName());
            assertEquals(List.of("SKU"), sheets.getFirst().getPreviewHeaders());
            assertEquals("Empty", sheets.getLast().getName());
            assertEquals(1, sheets.getLast().getIndex());
            assertTrue(sheets.getLast().getEmpty());
        }
    }
}
