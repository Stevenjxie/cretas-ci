package com.cretas.aims.controller;

import com.cretas.aims.config.datasource.SmartBIPostgresTenantScope;

import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.smartbi.*;
import com.cretas.aims.entity.smartbi.postgres.SmartBiDynamicData;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgExcelUpload;
import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.exception.PythonServiceUnavailableException;
import com.cretas.aims.service.importrecon.ImportReconCapture;
import com.cretas.aims.service.smartbi.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgExcelUploadRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.validation.Valid;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import com.cretas.aims.util.ErrorSanitizer;
import com.cretas.aims.util.NormalizedFilenameMultipartFile;

/**
 * SmartBI Upload Controller
 *
 * Handles all Excel upload, batch processing, retry, data preview, and backfill endpoints.
 * AUDIT-085: Extracted from SmartBIController to reduce file size.
 *
 * @author Cretas Team
 * @since 2026-02-11
 */
@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/smart-bi")
@Tag(name = "SmartBI Upload", description = "SmartBI Excel upload and data management API")
public class SmartBIUploadController {

    /**
     * 单文件上传大小 sanity 上限 (300MB)。
     * 这只挡掉极端文件 (例如 251MB pivot CSV 整库导出)。真正防 OOM 的是 Python
     * 端按 cell budget 截断 (15M cells, 跟 CSV 路径一致), 见 fixed_executor.py 的
     * pd.read_excel nrows 截断逻辑。
     * 历史: 2026-04-29 v1 限 5MB → v2 限 2MB 都太激进伤 UX, 真问题是 xlsx 路径
     * 没有 cell-budget cap (CSV 路径有, 见 excel.py L1053)。修了 xlsx 路径之后
     * 这个上限只起 sanity 作用, 防 251MB+ 文件直接打爆 multipart parser 内存。
     */
    private static final long MAX_UPLOAD_BYTES = 300L * 1024 * 1024;

    /**
     * T-R5-1 (R5 audit §1 B1, 2026-05-12): Sync /upload route blocks the Tomcat
     * worker thread on Python `parseExcel` until the request body is fully
     * streamed and parsed. With 100 MB junk content this was observed to hang
     * 300 s+ with no terminating error — a DoS surface (one curl holds a worker
     * + a Python parse worker for 5 minutes). Reject early at 50 MB on /upload
     * (sync); larger files must use /upload-and-analyze which already routes to
     * Python async parse (line 204, `LARGE_FILE_ASYNC_BYTES`).
     */
    private static final long MAX_SYNC_UPLOAD_BYTES = 50L * 1024 * 1024;

    private final ExcelDynamicParserService excelParserService;
    private final SmartBIUploadFlowService uploadFlowService;
    private final PythonSmartBIClient pythonClient;
    private final PythonSmartBIConfig pythonConfig;
    private final ObjectMapper objectMapper;
    private final DynamicAnalysisService dynamicAnalysisService;
    private final SmartBiPgExcelUploadRepository pgUploadRepository;

    @Autowired(required = false)
    private ImportReconCapture importReconCapture;

    /** B150 选 A: 上传原始行的金额列按与 Python can_view_insight_prices 同一判定 (insight-price-view) 显隐。 */
    @Autowired(required = false)
    private com.cretas.aims.security.InsightPriceAccess insightPrices;

    private ResponseEntity<ApiResponse<?>> rejectIfTooLarge(MultipartFile file) {
        if (file == null || file.getSize() <= MAX_UPLOAD_BYTES) return null;
        double mb = file.getSize() / 1024.0 / 1024.0;
        long limitMb = MAX_UPLOAD_BYTES / 1024 / 1024;
        log.warn("Upload rejected — file too large: name={} size={} bytes (limit {} bytes)",
                file.getOriginalFilename(), file.getSize(), MAX_UPLOAD_BYTES);
        String msg = String.format(
                "文件过大 (%.2f MB)，AI 分析仅支持 %d MB 以内的文件。建议按月/按门店拆分后上传。",
                mb, limitMb);
        return ResponseEntity.ok(ApiResponse.error(msg));
    }

    /**
     * T-R5-1: tighter cap for the synchronous /upload path so junk binary
     * uploads can't tie up a worker thread for 5 minutes. Routes user to the
     * async /upload-and-analyze endpoint which already supports >50 MB via the
     * Python async parse path.
     */
    private ResponseEntity<ApiResponse<?>> rejectIfTooLargeForSyncUpload(MultipartFile file) {
        if (file == null || file.getSize() <= MAX_SYNC_UPLOAD_BYTES) return null;
        double mb = file.getSize() / 1024.0 / 1024.0;
        long limitMb = MAX_SYNC_UPLOAD_BYTES / 1024 / 1024;
        log.warn("Sync /upload rejected — exceeds {}MB sync cap: name={} size={} bytes",
                limitMb, file.getOriginalFilename(), file.getSize());
        String msg = String.format(
                "文件过大 (%.2f MB)，同步 /upload 仅支持 %d MB 以内。请改用异步路径 /upload-and-analyze (支持最大 %d MB)。",
                mb, limitMb, MAX_UPLOAD_BYTES / 1024 / 1024);
        return ResponseEntity.ok(ApiResponse.error(msg));
    }

    private ResponseEntity<ApiResponse<?>> handleServiceUnavailable(PythonServiceUnavailableException e) {
        log.warn("Python SmartBI 服务熔断中: state={}, retryAfterMs={}",
                e.getCircuitState(), e.getRetryAfterMs());
        long retrySec = Math.max(1, (e.getRetryAfterMs() + 999) / 1000);
        String msg = String.format(
                "AI 分析服务正在自动恢复中，请 %d 秒后重试。如果反复失败，可能是当前文件过大或服务繁忙。",
                retrySec);
        return ResponseEntity.ok(ApiResponse.error(msg));
    }

    @Autowired
    public SmartBIUploadController(
            ExcelDynamicParserService excelParserService,
            @Autowired(required = false) SmartBIUploadFlowService uploadFlowService,
            PythonSmartBIClient pythonClient,
            PythonSmartBIConfig pythonConfig,
            ObjectMapper objectMapper,
            @Autowired(required = false) DynamicAnalysisService dynamicAnalysisService,
            @Autowired(required = false) SmartBiPgExcelUploadRepository pgUploadRepository) {
        this.excelParserService = excelParserService;
        this.uploadFlowService = uploadFlowService;
        this.pythonClient = pythonClient;
        this.pythonConfig = pythonConfig;
        this.objectMapper = objectMapper;
        this.dynamicAnalysisService = dynamicAnalysisService;
        this.pgUploadRepository = pgUploadRepository;
    }

    // ==================== Excel Upload ====================

    @RequirePermission({"analytics:read_write"})
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Upload Excel file", description = "Upload and parse Excel file using Python SmartBI service")
    public ResponseEntity<ApiResponse<ExcelParseResponse>> uploadExcel(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Excel file") @RequestParam("file") MultipartFile file,
            @Parameter(description = "Data type: sales/finance/inventory") @RequestParam(required = false) String dataType,
            @Parameter(description = "Sheet index (0-based)") @RequestParam(required = false, defaultValue = "0") Integer sheetIndex,
            @Parameter(description = "Header row (0-based)") @RequestParam(required = false, defaultValue = "0") Integer headerRow,
            @Parameter(description = "Transpose data") @RequestParam(required = false, defaultValue = "false") Boolean transpose,
            @Parameter(description = "Row label column index for transpose") @RequestParam(required = false, defaultValue = "0") Integer rowLabelColumn,
            @Parameter(description = "Header row count for transpose") @RequestParam(required = false, defaultValue = "1") Integer headerRowCount) {

        // T-R5-2: defend against Tomcat ISO-8859-1 multipart filename mojibake.
        // Even with the application*.properties UTF-8 fix, an in-flight request
        // during a deploy window can still hit the old behavior — wrap once here
        // so downstream services (parseExcel, executeUploadFlow) see a clean name.
        file = new NormalizedFilenameMultipartFile(file);

        log.info("Upload Excel: factoryId={}, fileName={}, dataType={}, sheetIndex={}, headerRow={}, transpose={}",
                factoryId, file.getOriginalFilename(), dataType, sheetIndex, headerRow, transpose);

        ResponseEntity<ApiResponse<?>> sizeReject = rejectIfTooLarge(file);
        if (sizeReject != null) {
            // unchecked cast: ApiResponse<?> 与 ApiResponse<ExcelParseResponse> 在错误分支只用 message 字段
            @SuppressWarnings({"unchecked", "rawtypes"})
            ResponseEntity typed = sizeReject;
            return typed;
        }

        // T-R5-1: drop sync /upload cap to 50MB so junk binary can't hang a worker.
        ResponseEntity<ApiResponse<?>> syncReject = rejectIfTooLargeForSyncUpload(file);
        if (syncReject != null) {
            @SuppressWarnings({"unchecked", "rawtypes"})
            ResponseEntity typed = syncReject;
            return typed;
        }

        if (!pythonConfig.isEnabled()) {
            return ResponseEntity.ok(ApiResponse.error("Python SmartBI service not enabled"));
        }
        if (!pythonClient.isAvailable()) {
            return ResponseEntity.ok(ApiResponse.error(
                    "AI 分析服务正在自动恢复中，请稍后重试。如果反复失败，可能是当前文件过大或服务繁忙。"));
        }

        try {
            int headerRows;
            if (headerRow == null || headerRow < 0) {
                headerRows = 0;
                log.debug("Using Python auto-detect for header rows");
            } else {
                headerRows = headerRow + 1;
            }
            ExcelParseResponse response = pythonClient.parseExcel(file, factoryId, dataType, sheetIndex, headerRows);

            if (response == null || !response.isSuccess()) {
                String errorMsg = response != null ? response.getErrorMessage() : "Python service returned null";
                return ResponseEntity.ok(ApiResponse.error("Excel parse failed: " + errorMsg));
            }

            return ResponseEntity.ok(ApiResponse.success("Excel parsed successfully", response));
        } catch (PythonServiceUnavailableException e) {
            @SuppressWarnings({"unchecked", "rawtypes"})
            ResponseEntity typed = handleServiceUnavailable(e);
            return typed;
        } catch (IOException e) {
            log.error("Excel file read failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("File read failed: " + ErrorSanitizer.sanitize(e)));
        } catch (Exception e) {
            log.error("Excel parse error: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Parse failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    @RequirePermission({"analytics:read_write"})
    @PostMapping(value = "/upload-and-analyze", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Upload and analyze", description = "Upload Excel, auto-parse, save data and generate chart analysis")
    public ResponseEntity<ApiResponse<?>> uploadAndAnalyze(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Excel file") @RequestParam("file") MultipartFile file,
            @Parameter(description = "Data type") @RequestParam(required = false) String dataType,
            @Parameter(description = "Sheet index") @RequestParam(required = false, defaultValue = "0") Integer sheetIndex,
            @Parameter(description = "Header row") @RequestParam(required = false, defaultValue = "0") Integer headerRow,
            @Parameter(description = "Auto confirm field mappings") @RequestParam(name = "auto_confirm", required = false, defaultValue = "false") Boolean autoConfirm,
            @Parameter(description = "Transpose data") @RequestParam(required = false, defaultValue = "false") Boolean transpose,
            @Parameter(description = "Row label column index") @RequestParam(required = false, defaultValue = "0") Integer rowLabelColumn,
            @Parameter(description = "Header row count") @RequestParam(required = false, defaultValue = "1") Integer headerRowCount,
            // Bug #25b (2026-04-18): multi-stacked-table region bounds (0-indexed, inclusive)
            @Parameter(description = "Selected region start row (Bug #25b)") @RequestParam(required = false) Integer selectedRegionStart,
            @Parameter(description = "Selected region end row (Bug #25b)") @RequestParam(required = false) Integer selectedRegionEnd) {

        // T-R5-2: normalize filename for the async route too (same persistence target).
        file = new NormalizedFilenameMultipartFile(file);

        log.info("Upload and analyze: factoryId={}, fileName={}, dataType={}, autoConfirm={}, region=[{},{}]",
                factoryId, file.getOriginalFilename(), dataType, autoConfirm,
                selectedRegionStart, selectedRegionEnd);

        ResponseEntity<ApiResponse<?>> sizeReject = rejectIfTooLarge(file);
        if (sizeReject != null) return sizeReject;

        if (uploadFlowService == null) {
            return ResponseEntity.ok(ApiResponse.error("SmartBI upload flow service not configured"));
        }
        if (!pythonConfig.isEnabled() || !pythonClient.isAvailable()) {
            return ResponseEntity.ok(ApiResponse.error(
                    "AI 分析服务正在自动恢复中，请稍后重试。如果反复失败，可能是当前文件过大或服务繁忙。"));
        }

        // 大文件（> 50MB）走 Python 异步解析路径，避免同步 HTTP 超时。
        // Python worker 流式读 + bulk insert，内存占用与文件大小无关。
        if (file.getSize() > PythonSmartBIClient.LARGE_FILE_ASYNC_BYTES) {
            log.info("Large file detected ({}MB), routing to async parse: file={} factory={}",
                    file.getSize() / 1024 / 1024, file.getOriginalFilename(), factoryId);
            try {
                com.cretas.aims.dto.smartbi.ExcelParseResponse asyncResult =
                        pythonClient.parseExcelViaAsync(file, factoryId, sheetIndex != null ? sheetIndex : 0,
                                selectedRegionStart, selectedRegionEnd);
                if (!asyncResult.isSuccess()) {
                    return ResponseEntity.ok(ApiResponse.error(asyncResult.getErrorMessage()));
                }
                if (importReconCapture != null) importReconCapture.wake(factoryId);
                return ResponseEntity.ok(ApiResponse.success("大文件解析完成（异步路径）", browserPreview(factoryId, asyncResult)));
            } catch (Exception e) {
                log.error("Async parse failed: {}", e.getMessage(), e);
                return ResponseEntity.ok(ApiResponse.error("大文件解析失败: " + ErrorSanitizer.sanitize(e)));
            }
        }

        try {
            SmartBIUploadFlowService.UploadFlowResult result = uploadFlowService.executeUploadFlow(
                    factoryId, file, dataType, sheetIndex, headerRow, Boolean.TRUE.equals(autoConfirm),
                    selectedRegionStart, selectedRegionEnd);
            if (importReconCapture != null) {
                importReconCapture.completedSingle(factoryId, file, excelParserService, sheetIndex, headerRow,
                        Boolean.TRUE.equals(transpose) || !Integer.valueOf(1).equals(headerRowCount)
                                || selectedRegionStart != null || selectedRegionEnd != null, result);
            }
            if (result.isSuccess()) {
                return ResponseEntity.ok(ApiResponse.success(result.getMessage(), result));
            } else {
                return ResponseEntity.ok(ApiResponse.error(result.getMessage()));
            }
        } catch (PythonServiceUnavailableException e) {
            return handleServiceUnavailable(e);
        } catch (Exception e) {
            log.error("Upload and analyze failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Upload and analyze failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    @RequirePermission({"analytics:read_write"})
    @PostMapping("/upload/confirm")
    @Operation(summary = "Confirm field mappings", description = "Confirm field mappings, save data and generate chart")
    public ResponseEntity<ApiResponse<?>> confirmMappingsAndSave(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @RequestBody @Valid ConfirmMappingRequest request) {

        log.info("Confirm field mappings: factoryId={}, dataType={}, mappings={}",
                factoryId, request.getDataType(),
                request.getConfirmedMappings() != null ? request.getConfirmedMappings().size() : 0);

        if (uploadFlowService == null) {
            return ResponseEntity.ok(ApiResponse.error("Upload flow service not configured"));
        }

        try {
            List<FieldMappingResult> mappings = new java.util.ArrayList<>();
            if (request.getConfirmedMappings() != null) {
                request.getConfirmedMappings().forEach((original, standard) -> {
                    FieldMappingResult mapping = new FieldMappingResult();
                    mapping.setOriginalColumn(original);
                    mapping.setStandardField(standard);
                    mapping.setConfidence(100.0);
                    mappings.add(mapping);
                });
            }

            // Bug #43 fix: pass uploadId (pre-persisted during /upload-and-analyze)
            // so confirmAndPersist skips the 50-row-trim re-persist path.
            SmartBIUploadFlowService.UploadFlowResult result = uploadFlowService.confirmAndPersist(
                    factoryId, request.getUploadId(), request.getParseResponse(), mappings, request.getDataType());
            if (result.isSuccess()) {
                if (importReconCapture != null && result.getUploadId() != null) {
                    importReconCapture.wake(factoryId);
                }
                return ResponseEntity.ok(ApiResponse.success(result.getMessage(), result));
            } else {
                return ResponseEntity.ok(ApiResponse.error(result.getMessage()));
            }
        } catch (Exception e) {
            log.error("Confirm and save failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Save failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    // ==================== Batch Sheet Processing ====================

    @RequirePermission({"analytics:read_write"})
    @PostMapping(value = "/sheets", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "List sheets", description = "Preview all sheets in the Excel file")
    public ResponseEntity<ApiResponse<List<SheetInfo>>> listSheets(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Excel file") @RequestParam("file") MultipartFile file) {

        log.info("List sheets: factoryId={}, fileName={}", factoryId, file.getOriginalFilename());

        ResponseEntity<ApiResponse<?>> sizeReject = rejectIfTooLarge(file);
        if (sizeReject != null) {
            @SuppressWarnings({"unchecked", "rawtypes"})
            ResponseEntity typed = sizeReject;
            return typed;
        }

        try {
            List<SheetInfo> sheets = excelParserService.listSheets(file.getInputStream());
            return ResponseEntity.ok(ApiResponse.success("Success", sheets));
        } catch (IOException e) {
            log.error("File read failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("File read failed: " + ErrorSanitizer.sanitize(e)));
        } catch (Exception e) {
            log.error("List sheets failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    @RequirePermission({"analytics:read_write"})
    @PostMapping(value = "/upload-batch", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Batch upload sheets", description = "Upload and process multiple sheets from Excel file")
    public ResponseEntity<ApiResponse<BatchUploadResult>> uploadBatch(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Excel file") @RequestParam("file") MultipartFile file,
            @Parameter(description = "Sheet configs JSON array") @RequestParam("sheetConfigs") String sheetConfigsJson) {

        log.info("Batch upload: factoryId={}, fileName={}", factoryId, file.getOriginalFilename());

        ResponseEntity<ApiResponse<?>> sizeReject = rejectIfTooLarge(file);
        if (sizeReject != null) {
            @SuppressWarnings({"unchecked", "rawtypes"})
            ResponseEntity typed = sizeReject;
            return typed;
        }

        if (uploadFlowService == null) {
            return ResponseEntity.ok(ApiResponse.error("Batch upload service not available"));
        }

        try {
            List<SheetConfig> configs = objectMapper.readValue(sheetConfigsJson,
                    new TypeReference<List<SheetConfig>>() {});

            if (configs == null || configs.isEmpty()) {
                return ResponseEntity.ok(ApiResponse.error("sheetConfigs cannot be empty"));
            }

            BatchUploadResult result = uploadFlowService.executeBatchUpload(
                    factoryId, file.getInputStream(), file.getOriginalFilename(), configs);

            String statusPrefix;
            if (result.isAllSuccess()) {
                statusPrefix = "";
            } else if (result.getRequiresConfirmationCount() > 0) {
                statusPrefix = "Pending confirmation: ";
            } else if (result.isPartialSuccess()) {
                statusPrefix = "Partial success: ";
            } else {
                statusPrefix = "Failed: ";
            }
            return ResponseEntity.ok(ApiResponse.success(statusPrefix + result.getMessage(), result));

        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            log.error("Parse sheetConfigs failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("sheetConfigs format error: " + ErrorSanitizer.sanitize(e)));
        } catch (IOException e) {
            log.error("File read failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("File read failed: " + ErrorSanitizer.sanitize(e)));
        } catch (Exception e) {
            log.error("Batch upload failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Batch upload failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    @RequirePermission({"analytics:read_write"})
    @PostMapping(value = "/upload-batch-stream", consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
                 produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Batch upload sheets (streaming)", description = "SSE streaming progress for batch sheet upload")
    public SseEmitter uploadBatchStream(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Excel file") @RequestParam("file") MultipartFile file,
            @Parameter(description = "Sheet configs JSON array") @RequestParam("sheetConfigs") String sheetConfigsJson) {

        log.info("Batch upload (streaming): factoryId={}, fileName={}", factoryId, file.getOriginalFilename());

        SseEmitter emitter = new SseEmitter(600000L);

        // The permission and factory checks run before this servlet-thread capture.
        Runnable upload = SmartBIPostgresTenantScope.captureRunnable(RequestLocaleContext.capture(() -> {
            try {
                if (file != null && file.getSize() > MAX_UPLOAD_BYTES) {
                    double mb = file.getSize() / 1024.0 / 1024.0;
                    long limitMb = MAX_UPLOAD_BYTES / 1024 / 1024;
                    log.warn("Stream upload rejected — file too large: name={} size={} bytes",
                            file.getOriginalFilename(), file.getSize());
                    sendEvent(emitter, UploadProgressEvent.error(String.format(
                            "文件过大 (%.2f MB)，AI 分析仅支持 %d MB 以内的文件。建议按月/按门店拆分后上传。",
                            mb, limitMb)));
                    emitter.complete();
                    return;
                }
                if (uploadFlowService == null) {
                    sendEvent(emitter, UploadProgressEvent.error("Batch upload service not available"));
                    emitter.complete();
                    return;
                }

                List<SheetConfig> configs = objectMapper.readValue(sheetConfigsJson,
                        new TypeReference<List<SheetConfig>>() {});

                if (configs == null || configs.isEmpty()) {
                    sendEvent(emitter, UploadProgressEvent.error("sheetConfigs cannot be empty"));
                    emitter.complete();
                    return;
                }

                BatchUploadResult result = uploadFlowService.executeBatchUploadWithProgress(
                        factoryId, file.getInputStream(), file.getOriginalFilename(), configs,
                        event -> sendEvent(emitter, event));

                sendEvent(emitter, UploadProgressEvent.complete(result));
                emitter.complete();

            } catch (Exception e) {
                log.error("Batch upload (streaming) failed: {}", e.getMessage(), e);
                try {
                    sendEvent(emitter, UploadProgressEvent.error(ErrorSanitizer.sanitize(e)));
                    emitter.complete();
                } catch (Exception ex) {
                    emitter.completeWithError(ex);
                }
            }
        }));
        new Thread(upload, "upload-stream-" + System.currentTimeMillis()).start();

        emitter.onCompletion(() -> log.debug("SSE connection completed"));
        emitter.onTimeout(() -> log.warn("SSE connection timeout"));
        emitter.onError(e -> log.error("SSE connection error: {}", ErrorSanitizer.sanitize(e)));

        return emitter;
    }

    // ==================== Sheet Retry ====================

    @RequirePermission({"analytics:read_write"})
    @PostMapping("/retry-sheet/{uploadId}")
    @Operation(summary = "Retry failed sheet", description = "Re-parse and persist failed or stuck sheet data")
    public ResponseEntity<ApiResponse<Map<String, Object>>> retrySheet(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Upload record ID") @PathVariable Long uploadId) {

        log.info("Retry sheet upload: factoryId={}, uploadId={}", factoryId, uploadId);

        if (uploadFlowService == null) {
            return ResponseEntity.ok(ApiResponse.error("Upload service not available"));
        }

        try {
            SmartBIUploadFlowService.UploadFlowResult result = uploadFlowService.retrySheetUpload(factoryId, uploadId);
            if (importReconCapture != null) importReconCapture.changed(factoryId, uploadId);

            if (result.isSuccess()) {
                Map<String, Object> data = new HashMap<>();
                data.put("uploadId", result.getUploadId());
                data.put("message", result.getMessage());
                if (result.getParseResult() != null) {
                    data.put("rowCount", result.getParseResult().getRowCount());
                    data.put("headers", result.getParseResult().getHeaders());
                }
                return ResponseEntity.ok(ApiResponse.success("Retry succeeded", data));
            } else {
                return ResponseEntity.ok(ApiResponse.error(result.getMessage()));
            }
        } catch (Exception e) {
            log.error("Retry sheet failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Retry failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    // ==================== Upload History & Data Preview ====================

    @RequirePermission({"analytics:read"})
    @GetMapping("/uploads")
    @Operation(summary = "Get upload history", description = "Get uploaded Excel files for the factory (paginated, lightweight)")
    public ResponseEntity<ApiResponse<?>> getUploadHistory(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Status filter") @RequestParam(required = false) String status,
            @Parameter(description = "Page number (0-based)") @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size") @RequestParam(defaultValue = "50") int size) {

        log.info("Get upload history: factoryId={}, status={}, page={}, size={}", factoryId, status, page, size);

        if (pgUploadRepository == null) {
            // Issue #290: still wrap in paginated shape so FE upload history page
            // can render an "empty" state instead of crashing on data:null.
            return ResponseEntity.ok(ApiResponse.success(emptyPageMap(size)));
        }

        try {
            org.springframework.data.domain.Pageable pageable = org.springframework.data.domain.PageRequest.of(
                    page, Math.min(size, 200));
            org.springframework.data.domain.Page<UploadHistoryDTO> dtoPage =
                    filterUploadHistoryByStatus(
                            pgUploadRepository.findUploadHistoryLightweight(factoryId, pageable), status);
            // Issue #290: Spring Boot 3.2+ deprecated default Page Jackson
            // serialization → emits {} or null at FE which broke the upload
            // history page (data:null evidence in PR #286 §X.0). Explicit Map
            // wrapper mirrors what /uploads/{id}/data already does and matches
            // SmartBIConfigController.pageToMap shape.
            return ResponseEntity.ok(ApiResponse.success(pageToMap(dtoPage)));
        } catch (Exception e) {
            log.error("Get upload history failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Get upload history failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    /**
     * 味美 11-19 (B2): status 参数之前被整个忽略 —— AI 问数据按 status=COMPLETED 取数据源下拉，
     * 保存失败 (FAILED) 的上传照样出现在下拉里，还会被选成默认数据源。
     * 在当前页内按状态过滤 (列表页 size ≤ 200，问数据只取第一页)。
     */
    static org.springframework.data.domain.Page<UploadHistoryDTO> filterUploadHistoryByStatus(
            org.springframework.data.domain.Page<UploadHistoryDTO> page, String status) {
        if (page == null || status == null || status.isBlank()) return page;
        String wanted = status.trim();
        List<UploadHistoryDTO> kept = page.getContent().stream()
                .filter(d -> d.getStatus() != null && d.getStatus().equalsIgnoreCase(wanted))
                .collect(java.util.stream.Collectors.toList());
        return new org.springframework.data.domain.PageImpl<>(kept, page.getPageable(), kept.size());
    }

    /**
     * Convert Spring Data Page to plain Map for stable Jackson serialization
     * (Spring Boot 3.2+ deprecated default Page JSON encoding — Issue #290).
     */
    private static Map<String, Object> pageToMap(org.springframework.data.domain.Page<?> page) {
        Map<String, Object> body = new HashMap<>();
        body.put("content", page.getContent());
        body.put("totalElements", page.getTotalElements());
        body.put("totalPages", page.getTotalPages());
        body.put("size", page.getSize());
        body.put("number", page.getNumber());
        body.put("first", page.isFirst());
        body.put("last", page.isLast());
        body.put("numberOfElements", page.getNumberOfElements());
        body.put("empty", page.isEmpty());
        return body;
    }

    /**
     * Empty paginated wrapper for the "repository unavailable" fallback path.
     */
    private static Map<String, Object> emptyPageMap(int size) {
        Map<String, Object> body = new HashMap<>();
        body.put("content", java.util.Collections.emptyList());
        body.put("totalElements", 0L);
        body.put("totalPages", 0);
        body.put("size", size);
        body.put("number", 0);
        body.put("first", true);
        body.put("last", true);
        body.put("numberOfElements", 0);
        body.put("empty", true);
        return body;
    }

    /** 租户隔离：上传记录必须属于当前工厂；查不到（含仓库不可用）一律视为不属于。 */
    boolean uploadBelongsToFactory(String factoryId, Long uploadId) {
        return pgUploadRepository != null && uploadId != null && pgUploadRepository.findById(uploadId)
                .map(u -> factoryId != null && factoryId.equals(u.getFactoryId())).orElse(false);
    }

    @RequirePermission({"analytics:read"})
    @GetMapping("/uploads/{uploadId}/fields")
    @Operation(summary = "Get upload fields", description = "Get field definitions for uploaded data")
    public ResponseEntity<ApiResponse<List<DynamicAnalysisService.FieldDefinitionDTO>>> getUploadFields(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Upload ID") @PathVariable Long uploadId) {

        log.info("Get upload fields: factoryId={}, uploadId={}", factoryId, uploadId);

        if (dynamicAnalysisService == null) {
            return ResponseEntity.ok(ApiResponse.error("Dynamic analysis service not enabled"));
        }

        try {
            if (!uploadBelongsToFactory(factoryId, uploadId)) {
                return ResponseEntity.status(404).body(ApiResponse.error(404, "上传记录不存在: " + uploadId));
            }
            List<DynamicAnalysisService.FieldDefinitionDTO> fields =
                    dynamicAnalysisService.getFieldDefinitions(uploadId);
            return ResponseEntity.ok(ApiResponse.success(fields));
        } catch (Exception e) {
            log.error("Get upload fields failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Get fields failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    @RequirePermission({"analytics:read"})
    @GetMapping("/uploads/{uploadId}/data")
    @Operation(summary = "Get upload data", description = "Paginated view of persisted Excel data rows")
    public ResponseEntity<ApiResponse<TableDataResponse>> getUploadData(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Upload ID") @PathVariable Long uploadId,
            @Parameter(description = "Page (0-based)") @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size") @RequestParam(defaultValue = "50") int size) {

        log.info("Get upload data: factoryId={}, uploadId={}, page={}, size={}", factoryId, uploadId, page, size);

        if (dynamicAnalysisService == null) {
            return ResponseEntity.ok(ApiResponse.error("Dynamic analysis service not enabled"));
        }

        try {
            if (!uploadBelongsToFactory(factoryId, uploadId)) {
                return ResponseEntity.status(404).body(ApiResponse.error(404, "上传记录不存在: " + uploadId));
            }
            List<DynamicAnalysisService.FieldDefinitionDTO> fields =
                    dynamicAnalysisService.getFieldDefinitions(uploadId);
            List<String> headers = fields.stream()
                    .map(DynamicAnalysisService.FieldDefinitionDTO::getOriginalName)
                    .collect(java.util.stream.Collectors.toList());

            org.springframework.data.domain.Page<SmartBiDynamicData> dataPage =
                    dynamicAnalysisService.getDataPage(factoryId, uploadId, page, size);

            List<Map<String, Object>> rows = dataPage.getContent().stream()
                    .map(SmartBiDynamicData::getRowData)
                    .collect(java.util.stream.Collectors.toList());

            List<String> maskedColumns = List.of();
            if (uploadAmountsVisible(factoryId)) {
                // Keep the same UPLOAD decision through response serialization.
                markUploadAmountsVisible();
            } else {
                var denied = fields.stream().filter(field -> monetaryDefinition(field)
                                || (operatingDimension(field.getOriginalName())
                                    && (Boolean.TRUE.equals(field.getIsMeasure())
                                        || "measure".equalsIgnoreCase(field.getSemanticType())
                                        || "measure".equalsIgnoreCase(field.getFieldType()))))
                        .map(DynamicAnalysisService.FieldDefinitionDTO::getOriginalName)
                        .filter(java.util.Objects::nonNull).map(String::strip).collect(java.util.stream.Collectors.toSet());
                maskedColumns = maskedColumns(headers, rows, denied);
                rows = keepOperatingCells(rows, maskedColumns, denied);
            }

            TableDataResponse response = TableDataResponse.builder()
                    .headers(headers)
                    .data(rows)
                    .maskedColumns(maskedColumns)
                    .priceRestricted(!maskedColumns.isEmpty())
                    .total(dataPage.getTotalElements())
                    .page(page)
                    .size(size)
                    .totalPages(dataPage.getTotalPages())
                    .build();

            return ResponseEntity.ok(ApiResponse.success(response));
        } catch (Exception e) {
            log.error("Get upload data failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Get data failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    // Metadata can veto an operating alias. Missing or stale classifications never grant access.
    private static boolean monetaryDefinition(DynamicAnalysisService.FieldDefinitionDTO field) {
        return monetaryHint(field.getFormatPattern())
                || java.util.stream.Stream.of(field.getStandardName(), field.getSemanticType(), field.getFieldType())
                .filter(hint -> !(currencyField(field.getOriginalName()) && currencyField(hint)))
                .anyMatch(SmartBIUploadController::monetaryHint);
    }

    private static boolean monetaryHint(String hint) {
        return hint != null && (com.cretas.aims.security.PriceFieldResponseAdvice.looksLikeMoneyKey(hint)
                || hint.matches("(?i).*(?:currency|monetary|毛利|[价元￥¥$€£]|CNY|RMB|USD|EUR).*"));
    }

    /** Same UPLOAD check as Python's analysis cache and quick summary. */
    private boolean uploadAmountsVisible(String factoryId) {
        try {
            return insightPrices != null && insightPrices.currentUpload(factoryId);
        } catch (RuntimeException denied) {
            log.warn("Upload amount visibility check failed for factory {}, masking: {}", factoryId, denied.getMessage());
            return false;
        }
    }

    /**
     * B150 选 A (BI-EXCEL-PARSE-1210 F2): 大文件异步解析的预览行回浏览器前按同一判定 + 同一允许名单遮盖。
     * 行已由 Python worker 全量落库 (Java 内部轮询读全量); 这里只换掉响应里的 previewData 为副本, 原行不动。
     */
    com.cretas.aims.dto.smartbi.ExcelParseResponse browserPreview(
            String factoryId, com.cretas.aims.dto.smartbi.ExcelParseResponse parsed) {
        List<Map<String, Object>> rows = parsed.getPreviewData();
        if (uploadAmountsVisible(factoryId)) {
            markUploadAmountsVisible();
            return parsed;
        }
        rows = rows == null ? List.of() : rows;
        List<String> headers = parsed.getHeaders() == null ? List.of() : parsed.getHeaders();
        List<String> masked = maskedColumns(headers, rows, java.util.Set.of());
        parsed.setPreviewData(keepOperatingCells(rows, masked, java.util.Set.of()));
        parsed.setMaskedColumns(masked);
        parsed.setPriceRestricted(true);
        return parsed;
    }

    private static void markUploadAmountsVisible() {
        var attributes = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attributes != null) {
            attributes.setAttribute(com.cretas.aims.security.PriceFieldResponseAdvice.UPLOAD_AMOUNTS_VISIBLE_ATTRIBUTE,
                    "true", org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
        }
    }

    /**
     * B150 选 A / 终审 F1: 无价档用**允许名单**, 与 Python {@code insight_price_visibility.OPERATING_MEASURE} 和
     * {@code chat._OPERATING_DIMENSIONS} 是同一份 (Python 测试 test_java_upload_keep_list_matches_python 逐字钉住)。
     * 只留数量类数值列和不含金额的维度文本, 其余一律置空 —— 不再靠金额词表去猜 (销售额/毛利/总价/应收 都猜漏过)。
     */
    static final String OPERATING_MEASURE_ALTERNATIVES =
            "quantity|qty|count|order_count|bill_count|store_count|production_quantity|sales_quantity|output_quantity"
            + "|数量|产量|销量|销售数量|生产数量|完成数量|合格数量|订单数|账单数|门店数|件数|重量";
    private static final java.util.regex.Pattern OPERATING_MEASURE = java.util.regex.Pattern.compile(
            "^(?:" + OPERATING_MEASURE_ALTERNATIVES + ")$",
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);
    static final java.util.Set<String> OPERATING_DIMENSIONS = java.util.Set.of(
            "date", "month", "product", "product_name", "category", "store", "region", "channel",
            "日期", "月份", "产品", "产品名称", "分类", "门店", "地区", "渠道",
            "备注", "note", "notes", "remark", "remarks", "nota",
            "订单日期", "订单时间", "时间", "年月", "下单时间", "生产日期", "销售日期", "发货日期",
            "order_date", "order_time", "time", "datetime", "timestamp", "time_period", "production_date", "sales_date",
            "编码", "编号", "产品编码", "产品编号", "商品编码", "商品编号", "客户编码", "客户编号", "门店编码", "门店编号",
            "供应商编码", "供应商编号", "订单编号", "单号", "规格", "spec", "", "订单号", "批次号", "工单号", "sku", "code", "id", "product_code",
            "product_id", "sku_code", "customer_code", "supplier_code", "store_code", "order_id", "order_no",
            "产品名", "商品名称", "客户", "客户名称", "供应商", "供应商名称", "门店名称", "商品分类", "产品分类", "状态", "订单状态",
            "customer", "customer_name", "supplier", "supplier_name", "store_name", "status", "order_status",
            "省份", "省", "城市", "市", "区域", "网点", "网点名称", "province", "city", "area", "outlet",
            "币种", "币种代码", "货币代码", "currency", "currency_code");
    private static final java.util.Set<String> CURRENCY_FIELDS = java.util.Set.of(
            "币种", "币种代码", "货币代码", "currency", "currency_code");
    // Pinned with chat._CURRENCY_CODES, including historical currency prefixes.
    private static final java.util.Set<String> CURRENCIES = java.util.Set.of(
            "AED", "AFN", "ALL", "AMD", "ANG", "AOA", "ARS", "AUD", "AWG", "AZN", "BAM", "BBD",
            "BDT", "BGN", "BHD", "BIF", "BMD", "BND", "BOB", "BRL", "BSD", "BTN", "BWP", "BYN",
            "BZD", "CAD", "CDF", "CHF", "CLP", "CNY", "COP", "CRC", "CUC", "CUP", "CVE", "CZK",
            "DJF", "DKK", "DOP", "DZD", "EGP", "ERN", "ETB", "EUR", "FJD", "FKP", "GBP", "GEL",
            "GHS", "GIP", "GMD", "GNF", "GTQ", "GYD", "HKD", "HNL", "HRK", "HTG", "HUF", "IDR",
            "ILS", "INR", "IQD", "IRR", "ISK", "JMD", "JOD", "JPY", "KES", "KGS", "KHR", "KMF",
            "KPW", "KRW", "KWD", "KYD", "KZT", "LAK", "LBP", "LKR", "LRD", "LSL", "LYD", "MAD",
            "MDL", "MGA", "MKD", "MMK", "MNT", "MOP", "MRO", "MUR", "MVR", "MWK", "MXN", "MYR",
            "MZN", "NAD", "NGN", "NIO", "NOK", "NPR", "NZD", "OMR", "PAB", "PEN", "PGK", "PHP",
            "PKR", "PLN", "PYG", "QAR", "RON", "RSD", "RUB", "RWF", "SAR", "SBD", "SCR", "SDG",
            "SEK", "SGD", "SHP", "SLL", "SOS", "SRD", "SSP", "STD", "SVC", "SYP", "SZL", "THB",
            "TJS", "TMT", "TND", "TOP", "TRY", "TTD", "TWD", "TZS", "UAH", "UGX", "USD", "UYU",
            "UZS", "VEF", "VND", "VUV", "WST", "XAF", "XAG", "XAU", "XBA", "XBB", "XBC", "XBD",
            "XCD", "XDR", "XOF", "XPD", "XPF", "XPT", "XSU", "XTS", "XUA", "XXX", "YER", "ZAR",
            "ZMW", "ZWL", "MRU", "STN", "SLE", "VES", "VED", "UYW", "ZWG", "XCG",
            "ADP", "AFA", "ATS", "AYM", "AZM", "BEF", "BGL", "BOV", "BYB", "BYR", "CHE", "CHW",
            "CLF", "COU", "CSD", "CYP", "DEM", "EEK", "ESP", "FIM", "FRF", "GHC", "GRD", "GWP",
            "IEP", "ITL", "LTL", "LUF", "LVL", "MGF", "MTL", "MXV", "MZM", "NLG", "PTE", "ROL",
            "RUR", "SDD", "SIT", "SKK", "SRG", "TMM", "TPE", "TRL", "USN", "USS", "UYI", "VEB",
            "XAD", "XFO", "XFU", "YUM", "ZMK", "ZWD", "ZWN", "ZWR");
    private static final java.util.Set<String> CURRENCY_NAMES = java.util.Set.of(
            "人民币", "美元", "欧元", "英镑", "日元", "港币", "港元", "澳元", "加元", "新加坡元", "韩元", "新台币", "RMB");
    private static final String YEAR_PART = "(?:19|20)\\d\\d";
    private static final String TIME_PART = "(?:[01]?\\d|2[0-3]):[0-5]\\d(?::[0-5]\\d(?:\\.\\d+)?)?Z?";
    private static final java.util.regex.Pattern DIMENSION_DATE = java.util.regex.Pattern.compile(
            YEAR_PART + "[-/]\\d{1,2}(?:[-/]\\d{1,2})?|" + YEAR_PART + "年(?:\\d{1,2}月(?:\\d{1,2}[日号])?)?"
            + "|\\d{1,2}月(?:\\d{1,2}[日号])?"
            + "|(?:" + YEAR_PART + "-\\d{1,2}-\\d{1,2}[ T])?" + TIME_PART);

    private static boolean validDimensionDate(String text) {
        if (!DIMENSION_DATE.matcher(text).matches()) return false;
        String day = text.split("[ T]", 2)[0];
        if (day.contains(":")) return true;
        // A yearless month/day may include Feb 29, just like Python's _valid_cell_date.
        if (day.contains("月") && !day.contains("年")) day = "2000年" + day;
        String[] parts = day.split("[-/年月日号]");
        try {
            java.time.LocalDate.of(Integer.parseInt(parts[0]),
                    parts.length > 1 ? Integer.parseInt(parts[1]) : 1,
                    parts.length > 2 ? Integer.parseInt(parts[2]) : 1);
            return true;
        } catch (java.time.DateTimeException invalid) {
            return false;
        }
    }

    private static final java.util.regex.Pattern CODE_FIELD = java.util.regex.Pattern.compile(
            ".*(?:编码|编号|号|_id|_code|_no)|sku|id|code");
    private static final String UPLOAD_CN = "金额|价格|单价|售价|成本|利润|收入|营收|营业|营业额|销售额|总额|毛利|实付|应收|应付|费用|支出|租金|工资|薪酬|薪资|奖金|补贴|社保|税|增值税|税额|发票|报销|预算|实际额";
    private static final String UPLOAD_KEYS = "price|cost|amount|revenue|profit|expense|salary|wage|bonus|rent|tax|labor|labour";
    private static final String UPLOAD_WORDS = "prices|costs|amounts|revenues|profits|sales|turnover|margins?|prezz[oi]|cost[oi]|import[oi]|ricav[oi]|fatturat[oi]|util[ei]|profitt[oi]|margin[ei]|vendit[ae]";
    private static final java.util.regex.Pattern UPLOAD_CELL_PRICE_WORDS = java.util.regex.Pattern.compile(
            "(?i)" + UPLOAD_CN + "|\\b(?:" + UPLOAD_KEYS + "|" + UPLOAD_WORDS + ")\\b");

    private static final String CN_DIGITS = "零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟廿卅卌";
    private static final java.util.regex.Pattern AMOUNT_HINT = java.util.regex.Pattern.compile(
            "[\\p{Nd}\\p{Sc}元]|^[" + CN_DIGITS + "]+$|[" + CN_DIGITS + "]\\s*[块圆点]");
    private static final java.util.regex.Pattern NUMBER_HINT = java.util.regex.Pattern.compile(
            "[\\p{Nd}" + CN_DIGITS + "]");
    private static final java.util.regex.Pattern CN_RUN = java.util.regex.Pattern.compile(
            "([" + CN_DIGITS + "]+)\\s*([号楼店层期区线路栋室班组]|车间)?");
    private static final java.util.regex.Pattern CN_SCALE = java.util.regex.Pattern.compile("[十百千万亿拾佰仟廿卅卌]");

    // Keep these upload checks aligned with insight_price_visibility.contains_amount_label.
    private static final String SPELLED_CURRENCY = "[¥$€£]|元|人民币|美元|港元|日元|欧元|(?:CNY|RMB|USD|EUR|HKD|JPY|GBP|yuan|renminbi|euros?|dollars?|dollari|"
            + "pounds?|sterling|sterline)(?![a-z])";
    private static final String SPELLED_NUMBER = "\\b(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|"
            + "sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|un|una|uno|"
            + "due|tre|quattro|cinque|sei|sette|otto|nove|dieci|undici|dodici|tredici|quattordici|quindici|sedici|"
            + "diciassette|diciotto|diciannove|(?:vent|trent|quarant|cinquant|sessant|settant|ottant|novant)(?:uno|otto)|"
            + "(?:venti|trenta|quaranta|cinquanta|sessanta|settanta|ottanta|novanta)"
            + "(?:due|tr[eé]|quattro|cinque|sei|sette|nove)?)\\b";
    private static final String SPELLED_SCALE = "\\b(?:hundreds?|thousands?|millions?|billions?|\\w*cento\\w*|mille\\w*|\\w+mila|milion[ei]|"
            + "miliard[oi])\\b";
    private static final String SPELLED_PRICE_LABEL = "售价|单价|价格|成本|金额|营业额|销售额|营收|总额|利润|毛利|实付|应收|应付|\\b(?:prices?|costs?|amounts?|revenues?|profits?|sales|"
            + "turnover|margins?|prezz[oi]|cost[oi]|import[oi]|ricav[oi]|fatturat[oi]|util[ei]|profitt[oi]|"
            + "margin[ei]|vendit[ae])\\b";
    private static final int WORD_FLAGS = java.util.regex.Pattern.CASE_INSENSITIVE
            | java.util.regex.Pattern.UNICODE_CHARACTER_CLASS;
    // Guard only ambiguous Italian words followed by prose (e.g. "USD due next").
    // Keep terminal amounts, punctuation, rates and numeric continuations. SCALE_WORD
    // covers hundred, cento etc. but not standalone mila.
    private static final java.util.regex.Pattern SPELLED_CURRENCY_AMOUNT = java.util.regex.Pattern.compile(
            SPELLED_NUMBER + "\\s+(?:" + SPELLED_CURRENCY + ")"
            + "|(?<![a-z])(?:" + SPELLED_CURRENCY + ")\\s+"
            + "(?!(?:un|una|uno|due|sei|tre)\\s+(?!" + SPELLED_NUMBER
            + "|(?:mila|per|al|alla|allo|all|a|ad|each|il|la|x|cad|ciascuno|ciascuna|for|ogni)\\b)[^\\W\\d_])"
            + SPELLED_NUMBER, WORD_FLAGS);
    private static final java.util.regex.Pattern SCALE_WORD = java.util.regex.Pattern.compile(SPELLED_SCALE, WORD_FLAGS);
    private static final java.util.regex.Pattern SCALE_CONTEXT = java.util.regex.Pattern.compile(
            SPELLED_PRICE_LABEL + "|" + SPELLED_CURRENCY, WORD_FLAGS);

    private static boolean spelledAmount(String text) {
        return SPELLED_CURRENCY_AMOUNT.matcher(text).find()
                || (SCALE_CONTEXT.matcher(text).find() && SCALE_WORD.matcher(text).find());
    }

    private static boolean scaledChineseAmount(String text) {
        var run = CN_RUN.matcher(text);
        while (run.find()) {
            String number = run.group(1);
            // 一百二层 can encode an amount even with a floor suffix. Keep 一百店 and 二十三楼.
            int limit = number.contains("百") || number.contains("佰") ? 2 : 3;
            if (run.group(2) != null && number.length() <= limit && !number.matches(".*[千仟万亿].*")) continue;
            if (CN_SCALE.matcher(number).find()) return true;
        }
        return false;
    }

    private static final java.util.regex.Pattern SPEC_UNIT = java.util.regex.Pattern.compile(
            "(?i)[-+]?(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?\\s*"
            + "(?:g|kg|t|ml|l|m|cm|mm|小时|分钟|个|箱|袋|件|批|卷|托盘|升|毫升|米|厘米|毫米|斤|两|市斤|公斤|千克|克|吨|秒|度|千瓦时|kwh|wh|pcs)");

    private static boolean currencyField(String name) {
        return name != null && CURRENCY_FIELDS.contains(name.strip().toLowerCase(java.util.Locale.ROOT));
    }

    private static boolean operatingMeasure(String column) {
        return column != null && OPERATING_MEASURE.matcher(column.strip()).matches();
    }

    static boolean registeredDimension(String field) {
        return OPERATING_DIMENSIONS.contains(field);
    }

    private static boolean operatingDimension(String column) {
        if (column == null) return false;
        String field = column.strip().toLowerCase(java.util.Locale.ROOT);
        return registeredDimension(field) && (currencyField(field) || !CODE_FIELD.matcher(field).matches()
                || !monetaryHint(field));
    }

    /** Lists columns with any denied cells, including partially visible dimensions. */
    private static List<String> maskedColumns(List<String> headers, List<Map<String, Object>> rows,
                                               java.util.Set<String> denied) {
        var names = new java.util.LinkedHashSet<>(headers);
        var unsafe = new java.util.HashSet<>(denied);
        for (var row : rows) {
            if (row == null) continue;
            names.addAll(row.keySet());
            row.forEach((name, value) -> {
                if (operatingDimension(name) && value != null && !safeDimension(name, value)) {
                    unsafe.add(name.strip());
                }
            });
        }
        return names.stream().filter(name -> name == null || unsafe.contains(name.strip())
                || (!operatingMeasure(name) && !operatingDimension(name))).toList();
    }

    private static List<Map<String, Object>> keepOperatingCells(List<Map<String, Object>> rows, List<String> masked,
                                                                 java.util.Set<String> denied) {
        var hidden = new java.util.HashSet<>(masked);
        List<Map<String, Object>> kept = new java.util.ArrayList<>(rows.size());
        for (var row : rows) {
            if (row == null) {
                kept.add(null);
                continue;
            }
            var copy = new java.util.LinkedHashMap<>(row);
            copy.replaceAll((name, value) -> {
                if (value == null || name == null || denied.contains(name.strip())) return null;
                if (operatingDimension(name)) {
                    if (!hidden.contains(name)) return value;
                    if (name.isBlank()) return null;
                    return safeDimension(name, value) ? value : null;
                }
                if (hidden.contains(name)) return null;
                return value instanceof Number number && Double.isFinite(number.doubleValue()) ? value : null;
            });
            kept.add(copy);
        }
        return kept;
    }

    private static boolean safeDimension(String name, Object value) {
        String field = name.strip().toLowerCase(java.util.Locale.ROOT);
        boolean code = !currencyField(field) && CODE_FIELD.matcher(field).matches();
        if (value instanceof Number) return code && value.toString().matches("[0-9]+");
        if (!(value instanceof String text)) return false;
        String trimmed = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC).strip();
        if (trimmed.isEmpty()) return true;
        if (currencyField(field)) {
            String currency = trimmed.toUpperCase(java.util.Locale.ROOT);
            return CURRENCIES.contains(currency) || CURRENCY_NAMES.contains(currency);
        }
        if ((field.equals("spec") || field.equals("规格")) && SPEC_UNIT.matcher(trimmed).matches()) return true;
        if (validDimensionDate(trimmed)) return true;
        if (NUMBER_HINT.matcher(trimmed).find() && (monetaryHint(trimmed) || UPLOAD_CELL_PRICE_WORDS.matcher(trimmed).find())) return false;
        if (spelledAmount(trimmed)) return false;
        if (scaledChineseAmount(trimmed)) return false;
        if (!AMOUNT_HINT.matcher(trimmed).find()) return true;
        boolean product = java.util.Set.of("产品名称", "产品名", "产品", "product", "product_name").contains(field);
        if (!(code && trimmed.matches("[A-Za-z0-9]+(?:[-_][A-Za-z0-9]+)*"))
                && !(product && trimmed.matches("[A-Za-z]+(?:[-_][A-Za-z]+)*[-_]\\d+(?:[-_]\\d+)*"))) return false;
        for (String word : trimmed.toUpperCase(java.util.Locale.ROOT).split("[^A-Z]+")) {
            if (CURRENCIES.contains(word) || CURRENCY_NAMES.contains(word) || monetaryHint(word)
                    || UPLOAD_CELL_PRICE_WORDS.matcher(word).find() || "RS".equals(word) || "YUAN".equals(word)
                    || (!code && "P".equals(word))) return false;
        }
        return true;
    }

    // ==================== Field Definition Backfill ====================

    @RequirePermission({"analytics:read"})
    @GetMapping("/uploads-missing-fields")
    @Operation(summary = "Diagnose missing field definitions", description = "Count uploads missing field definitions")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getUploadsMissingFields(
            @Parameter(description = "Factory ID") @PathVariable String factoryId) {

        log.info("Diagnose missing fields: factoryId={}", factoryId);

        if (pgUploadRepository == null) {
            return ResponseEntity.ok(ApiResponse.error("PostgreSQL not enabled"));
        }

        try {
            List<SmartBiPgExcelUpload> allUploads = pgUploadRepository.findByFactoryIdOrderByCreatedAtDesc(factoryId);
            int totalCount = allUploads.size();
            int missingCount = 0;

            for (SmartBiPgExcelUpload upload : allUploads) {
                if (dynamicAnalysisService != null) {
                    long fieldCount = dynamicAnalysisService.getFieldCount(upload.getId());
                    if (fieldCount == 0) {
                        missingCount++;
                    }
                }
            }

            Map<String, Object> result = new HashMap<>();
            result.put("totalUploads", totalCount);
            result.put("missingFieldsCount", missingCount);
            result.put("hasIssues", missingCount > 0);

            return ResponseEntity.ok(ApiResponse.success(result));
        } catch (Exception e) {
            log.error("Diagnose failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Diagnose failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    @RequirePermission({"analytics:read_write"})
    @PostMapping("/backfill/fields/{uploadId}")
    @Operation(summary = "Backfill field definitions", description = "Rebuild missing field definitions from field_mappings")
    public ResponseEntity<ApiResponse<BackfillResult>> backfillFieldDefinitions(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Upload ID") @PathVariable Long uploadId) {

        log.info("Backfill field definitions: factoryId={}, uploadId={}", factoryId, uploadId);

        if (dynamicAnalysisService == null || pgUploadRepository == null) {
            return ResponseEntity.ok(ApiResponse.error("Dynamic analysis service not enabled"));
        }

        try {
            BackfillResult result = dynamicAnalysisService.backfillFieldDefinitions(factoryId, uploadId);
            return ResponseEntity.ok(ApiResponse.success(result));
        } catch (Exception e) {
            log.error("Backfill failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Backfill failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    @RequirePermission({"analytics:read_write"})
    @PostMapping("/backfill/batch")
    @Operation(summary = "Batch backfill field definitions", description = "Backfill all uploads missing field definitions")
    public ResponseEntity<ApiResponse<BatchBackfillResult>> batchBackfill(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Max items to process") @RequestParam(defaultValue = "100") int limit) {

        log.info("Batch backfill: factoryId={}, limit={}", factoryId, limit);

        if (dynamicAnalysisService == null || pgUploadRepository == null) {
            return ResponseEntity.ok(ApiResponse.error("Dynamic analysis service not enabled"));
        }

        try {
            BatchBackfillResult result = dynamicAnalysisService.batchBackfillFieldDefinitions(factoryId, limit);
            return ResponseEntity.ok(ApiResponse.success(result));
        } catch (Exception e) {
            log.error("Batch backfill failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Batch backfill failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    // ==================== Helper ====================

    private void sendEvent(SseEmitter emitter, UploadProgressEvent event) {
        try {
            emitter.send(SseEmitter.event()
                    .name(event.getType().name().toLowerCase())
                    .data(event, MediaType.APPLICATION_JSON));
        } catch (Exception e) {
            log.warn("Send SSE event failed: {}", e.getMessage());
        }
    }
}
