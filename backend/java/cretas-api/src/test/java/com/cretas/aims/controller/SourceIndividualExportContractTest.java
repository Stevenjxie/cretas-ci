package com.cretas.aims.controller;

import com.cretas.aims.entity.source.SourceIndividual;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.repository.source.SourceIndividualRepository;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.source.SourceIndividualDetailService;
import com.cretas.aims.service.source.SourceIndividualService;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SourceIndividualExportContractTest {
    @Test
    void exportsEveryMatchingPageAsTextUsingTheFactoryAndKeywordFromTheRequest() throws Exception {
        var repository = mock(SourceIndividualRepository.class);
        var service = new SourceIndividualService(repository, mock(OperationLogRepository.class));
        var mvc = MockMvcBuilders.standaloneSetup(new SourceIndividualController(service,
                mock(SourceIndividualDetailService.class), mock(MobileService.class))).build();
        var sort = Sort.by(Sort.Direction.DESC, "createdAt", "id");
        var first = PageRequest.of(0, 200, sort);
        var second = PageRequest.of(1, 200, sort);
        var individuals = IntStream.range(0, 200)
                .<SourceIndividual>mapToObj(index -> SourceIndividual.builder().individualCode("QA-" + index).build())
                .toList();
        var last = SourceIndividual.builder().individualCode("QA-LAST").tagNumber("=1+1")
                .individualType("LIVE").entryDate(LocalDate.of(2026, 11, 26)).originFarm("QA-Farm").build();
        when(repository.searchByKeyword("F006", "QA-", first)).thenReturn(new PageImpl<>(individuals, first, 201));
        when(repository.searchByKeyword("F006", "QA-", second)).thenReturn(new PageImpl<>(List.of(last), second, 201));

        byte[] bytes = mvc.perform(get("/api/mobile/F006/source-individuals/export").param("keyword", " QA- "))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", "attachment; filename=source-individuals.xlsx"))
                .andReturn().getResponse().getContentAsByteArray();

        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getLastRowNum()).isEqualTo(201);
            assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo("档案编号");
            assertThat(sheet.getRow(1).getCell(0).getStringCellValue()).isEqualTo("QA-0");
            var row = sheet.getRow(201);
            assertThat(row.getCell(0).getStringCellValue()).isEqualTo("QA-LAST");
            assertThat(row.getCell(1).getCellType()).isEqualTo(CellType.STRING);
            assertThat(row.getCell(1).getStringCellValue()).isEqualTo("=1+1");
            assertThat(row.getCell(2).getStringCellValue()).isEqualTo("LIVE");
            assertThat(row.getCell(7).getStringCellValue()).isEqualTo("2026-11-26");
            assertThat(row.getCell(8).getStringCellValue()).isEqualTo("QA-Farm");
        }
        verify(repository).searchByKeyword("F006", "QA-", first);
        verify(repository).searchByKeyword("F006", "QA-", second);
        verifyNoMoreInteractions(repository);
    }
}
