package com.cretas.aims.controller;

import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.dto.smartbi.ExcelParseResponse;
import com.cretas.aims.dto.smartbi.FieldMappingResult;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgExcelUpload;
import com.cretas.aims.repository.smartbi.SmartBiExcelUploadRepository;
import com.cretas.aims.repository.smartbi.SmartBiFinanceDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgExcelUploadRepository;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.service.smartbi.ChartTemplateService;
import com.cretas.aims.service.smartbi.DynamicAnalysisService;
import com.cretas.aims.service.smartbi.DynamicChartConfigBuilderService;
import com.cretas.aims.service.smartbi.DynamicDataPersistenceService;
import com.cretas.aims.service.smartbi.ExcelDataPersistenceService;
import com.cretas.aims.service.smartbi.ExcelDynamicParserService;
import com.cretas.aims.service.smartbi.LLMFieldMappingService;
import com.cretas.aims.service.smartbi.SmartBIUploadFlowService;
import com.cretas.aims.service.smartbi.impl.SmartBIUploadFlowServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B150 选 A (BI-EXCEL-PARSE-1210 终审 F1/F2): 大文件 (>50MB) 异步解析的预览行。
 *
 * F1: 带 uploadId 的 confirm 失败时不得回落到全量 confirm —— 那条路会把浏览器给的预览行 (≤20 行, 无价档金额列为
 *     null) 经 persistDynamic 在独立 PG 事务里写成一份新的 COMPLETED 上传。断言 persistDynamic 0 次。
 * F2: Java /upload-and-analyze 大文件分支把 Python 返回的全量预览回给浏览器前, 按 insight-price-view 判定 +
 *     与 /uploads/{id}/data 同一份允许名单遮盖; 只换响应里的副本, 已落库 / 内部链拿到的原行不变。
 */
class SmartBIAsyncPreviewPriceMaskContractTest {
    private static final List<String> HEADERS = List.of("产品名称", "数量", "销售额", "成本");

    private static Map<String, Object> row(String product, int qty, double sales, double cost) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("产品名称", product);
        row.put("数量", qty);
        row.put("销售额", sales);
        row.put("成本", cost);
        return row;
    }

    // ───────────────────────── F1 ─────────────────────────

    @Test
    void confirmWithUploadIdThatFailsNeverPersistsBrowserPreviewRows() {
        DynamicDataPersistenceService dynamic = mock(DynamicDataPersistenceService.class);
        SmartBiPgExcelUploadRepository uploads = mock(SmartBiPgExcelUploadRepository.class);
        SmartBIUploadFlowServiceImpl flow = new SmartBIUploadFlowServiceImpl(
                mock(ExcelDynamicParserService.class), mock(ExcelDataPersistenceService.class),
                mock(ChartTemplateService.class), mock(SmartBiSalesDataRepository.class),
                mock(SmartBiFinanceDataRepository.class), mock(LLMFieldMappingService.class),
                mock(DynamicChartConfigBuilderService.class));
        ReflectionTestUtils.setField(flow, "postgresEnabled", true);
        ReflectionTestUtils.setField(flow, "dynamicPersistenceService", dynamic);
        ReflectionTestUtils.setField(flow, "pgUploadRepository", uploads);
        ReflectionTestUtils.setField(flow, "excelUploadRepository", mock(SmartBiExcelUploadRepository.class));
        when(uploads.findById(9L)).thenReturn(Optional.of(
                SmartBiPgExcelUpload.builder().id(9L).factoryId("F006").build()));
        doThrow(new IllegalStateException("pg down")).when(dynamic).saveFieldDefinitions(eq(9L), anyList());

        Map<String, Object> masked = new LinkedHashMap<>(row("鸡腿", 120, 0, 0));
        masked.put("销售额", null);
        masked.put("成本", null);
        ExcelParseResponse browserPreview = ExcelParseResponse.builder()
                .success(true).headers(HEADERS).rowCount(200000).previewData(List.of(masked)).build();
        FieldMappingResult mapping = new FieldMappingResult();
        mapping.setOriginalColumn("销售额");
        mapping.setStandardField("sales_amount");

        SmartBIUploadFlowService.UploadFlowResult result =
                flow.confirmAndPersist("F006", 9L, browserPreview, List.of(mapping), "SALES");

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("保存失败");
        verify(dynamic, never()).persistDynamic(any(), any());
        verify(dynamic, never()).persistDynamic(any(), any(), anyString());
        verify(dynamic, never()).persistDynamic(any(), any(), anyList());
        verify(dynamic, never()).persistDynamic(any(), any(), anyList(), anyString());
        verify(dynamic).markUploadFailed(eq(9L), anyString());
    }

    // ───────────────────────── F2 ─────────────────────────

    private record Upload(ResponseEntity<ApiResponse<?>> response, List<Map<String, Object>> pythonRows) {}

    private Upload uploadLarge(boolean insightAllows, RuntimeException insightFailure) throws Exception {
        PythonSmartBIClient python = mock(PythonSmartBIClient.class);
        PythonSmartBIConfig config = mock(PythonSmartBIConfig.class);
        when(config.isEnabled()).thenReturn(true);
        when(python.isAvailable()).thenReturn(true);
        List<Map<String, Object>> pythonRows = new ArrayList<>(List.of(
                row("鸡腿", 120, 98765.43, 51234.57), row("鸡翅", 80, 87654.32, 41234.56)));
        ExcelParseResponse parsed = ExcelParseResponse.builder()
                .success(true).uploadId(91L).headers(HEADERS).rowCount(2).columnCount(4)
                .previewData(pythonRows).build();
        when(python.parseExcelViaAsync(any(MultipartFile.class), eq("F006"), eq(0), isNull(), isNull()))
                .thenReturn(parsed);

        SmartBIUploadController controller = new SmartBIUploadController(mock(ExcelDynamicParserService.class),
                mock(SmartBIUploadFlowService.class), python, config, new ObjectMapper(),
                mock(DynamicAnalysisService.class), mock(SmartBiPgExcelUploadRepository.class));
        InsightPriceAccess insight = mock(InsightPriceAccess.class);
        if (insightFailure != null) {
            when(insight.currentUpload("F006")).thenThrow(insightFailure);
        } else {
            when(insight.currentUpload("F006")).thenReturn(insightAllows);
        }
        ReflectionTestUtils.setField(controller, "insightPrices", insight);

        MultipartFile big = spy(new MockMultipartFile("file", "big.csv", "text/csv", new byte[]{1}));
        doReturn(PythonSmartBIClient.LARGE_FILE_ASYNC_BYTES + 1).when(big).getSize();
        ResponseEntity<ApiResponse<?>> response = controller.uploadAndAnalyze("F006", big, null, 0, 0, false,
                false, 0, 1, null, null);
        verify(python).parseExcelViaAsync(any(MultipartFile.class), eq("F006"), eq(0), isNull(), isNull());
        return new Upload(response, pythonRows);
    }

    private static ExcelParseResponse body(Upload upload) {
        ApiResponse<?> api = upload.response().getBody();
        assertThat(api).isNotNull();
        assertThat(api.getSuccess()).isTrue();
        return (ExcelParseResponse) api.getData();
    }

    private static void assertMaskedForBrowserButPersistedRowsWhole(Upload upload) throws Exception {
        ExcelParseResponse sent = body(upload);
        assertThat(sent.getPriceRestricted()).isTrue();
        assertThat(sent.getMaskedColumns()).containsExactly("销售额", "成本");
        assertThat(sent.getPreviewData()).hasSize(2);
        for (Map<String, Object> cell : sent.getPreviewData()) {
            assertThat(cell).containsEntry("销售额", null).containsEntry("成本", null);
        }
        // 阳性: 数量与产品照常
        assertThat(sent.getPreviewData().get(0)).containsEntry("数量", 120).containsEntry("产品名称", "鸡腿");
        String json = new ObjectMapper().writeValueAsString(sent);
        for (String leaked : List.of("98765", "87654", "51234", "41234")) {
            assertThat(json).as("amount %s leaked to the browser", leaked).doesNotContain(leaked);
        }
        // 落库 / 内部链拿到的原行不变 (只遮了响应副本)
        assertThat(upload.pythonRows().get(0)).containsEntry("销售额", 98765.43).containsEntry("成本", 51234.57);
        assertThat(upload.pythonRows().get(1)).containsEntry("销售额", 87654.32);
    }

    @Test
    void largeUploadPreviewForUserWithoutPricePermissionIsMaskedButPythonRowsStayWhole() throws Exception {
        assertMaskedForBrowserButPersistedRowsWhole(uploadLarge(false, null));
    }

    @Test
    void largeUploadPreviewWhenPriceCheckFailsIsMasked() throws Exception {
        assertMaskedForBrowserButPersistedRowsWhole(uploadLarge(true, new IllegalStateException("java check down")));
    }

    @Test
    void largeUploadPreviewForUserWithPricePermissionKeepsAmounts() throws Exception {
        ExcelParseResponse sent = body(uploadLarge(true, null));
        assertThat(sent.getPriceRestricted()).isNotEqualTo(Boolean.TRUE);
        assertThat(sent.getMaskedColumns()).isNullOrEmpty();
        assertThat(sent.getPreviewData().get(0)).containsEntry("销售额", 98765.43).containsEntry("成本", 51234.57);
    }
}
