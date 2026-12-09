package com.cretas.aims.security;

import com.cretas.aims.controller.OutsourceOrderController;
import com.cretas.aims.dto.outsource.OutsourceDtos.OrderSummary;
import com.cretas.aims.service.outsource.OutsourceOrderExport;
import com.cretas.aims.service.outsource.OutsourceService;
import com.cretas.aims.utils.ExcelUtil;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class B172PriceExposureContractTest {
    @Test void exportDoesNotExposeFeeWithoutPricePermission() throws Exception {
        var service = mock(OutsourceService.class);
        var order = new OrderSummary("id", "ORDER-1", "s", "supplier", "DRAFT", null, 1,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("1234.56"), null);
        when(service.list(eq("F001"), any(), any(), any(), eq(1), anyInt()))
                .thenReturn(new PageImpl<>(List.of(order)));
        var exporter = new OutsourceOrderExport(service, new ExcelUtil());
        var controller = new OutsourceOrderController(service, exporter);
        var resolver = mock(PriceMaskResolver.class);
        when(resolver.shouldMaskPrice(any())).thenReturn(true);
        when(resolver.shouldMaskPrice(isNull())).thenReturn(true);
        when(resolver.shouldMaskPrice("Bearer permitted")).thenReturn(false);
        ReflectionTestUtils.setField(controller, "priceMaskResolver", resolver);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var response = mvc.perform(get("/api/mobile/F001/outsource-orders/export"))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(response.getContentAsByteArray()))) {
            var row = workbook.getSheetAt(0).getRow(1);
            assertThat(row.getCell(0).getStringCellValue()).isEqualTo("ORDER-1");
            assertThat(row.getCell(7) == null ? "" : row.getCell(7).toString()).doesNotContain("1234.56");
        }
        var permitted = mvc.perform(get("/api/mobile/F001/outsource-orders/export")
                .header("Authorization", "Bearer permitted")).andReturn().getResponse();
        assertThat(permitted.getStatus()).isEqualTo(200);
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(permitted.getContentAsByteArray()))) {
            assertThat(workbook.getSheetAt(0).getRow(1).getCell(7).toString()).isEqualTo("1234.56");
        }
    }
}
