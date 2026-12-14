package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.controller.inventory.InventoryLedgerController;
import com.cretas.aims.dto.inventory.InventoryLedgerLineDTO;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

class InventoryLedgerExportLocaleContractTest {
    @ParameterizedTest
    @CsvSource({
            "zh-CN,进销存台账,物料编码,期初数量,inventory-ledger",
            "en-US,Inventory ledger,Material code,Opening quantity,inventory-ledger",
            "it-IT,Registro di magazzino,Codice materiale,Quantità iniziale,registro-magazzino",
    })
    void exportPreservesNumericCellsAndPermissionScope(String language, String sheetName, String firstHeader,
                                                        String numberHeader, String filePrefix) throws Exception {
        LocalDate start = LocalDate.of(2026, 10, 1);
        LocalDate end = start.plusDays(30);
        var material = InventoryLedgerLineDTO.builder().materialCode("QA-R1").materialName("猪舌")
                .unit("kg").openingQty(new BigDecimal("12.3456")).openingAmount(new BigDecimal("99.99")).build();
        var ledger = spy(new InventoryLedgerServiceImpl(null, null, null, null));
        doReturn(List.of(material)).when(ledger).getLedger("F006", start, end, null);
        doReturn(List.of(material)).when(ledger).getLedgerByKind("F006", start, end, null);
        var controller = new InventoryLedgerController(ledger, mock(PermissionService.class), mock(UserRepository.class));
        try (var ignored = RequestLocaleContext.bind(language)) {
            for (boolean byKind : List.of(false, true)) {
                var request = new MockHttpServletRequest();
                var response = new MockHttpServletResponse();
                if (byKind) controller.exportLedgerByKind("F006", start, end, null, request, response);
                else controller.exportLedger("F006", start, end, null, request, response);

                assertThat(response.getHeader("Content-Disposition")).contains(filePrefix + "_F006_");
                try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(response.getContentAsByteArray()))) {
                    var sheet = workbook.getSheetAt(0);
                    assertThat(sheet.getSheetName()).isEqualTo(sheetName);
                    assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo(firstHeader);
                    assertThat(sheet.getRow(0).getCell(3).getStringCellValue()).isEqualTo(numberHeader);
                    assertThat(sheet.getRow(0).getLastCellNum()).isEqualTo((short) 22);
                    assertThat(sheet.getRow(0).getCell(21).getStringCellValue()).isEqualTo(switch (language) {
                        case "zh-CN" -> "客户期末数量";
                        case "it-IT" -> "Quantità finale del cliente";
                        default -> "Customer closing quantity";
                    });
                    var row = sheet.getRow(1);
                    assertThat(row.getCell(0).getStringCellValue()).isEqualTo("QA-R1");
                    assertThat(row.getCell(1).getStringCellValue()).isEqualTo("猪舌");
                    assertThat(row.getCell(2).getStringCellValue()).isEqualTo("kg");
                    assertThat(row.getCell(3).getCellType()).isEqualTo(CellType.NUMERIC);
                    assertThat(row.getCell(3).getNumericCellValue()).isEqualTo(12.3456);
                }
            }
        }
    }
}
