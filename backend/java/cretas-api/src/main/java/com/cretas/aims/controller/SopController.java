package com.cretas.aims.controller;

import com.cretas.aims.ai.client.AliyunModelAccess;

import com.cretas.aims.config.OssConfig;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.sop.SopAnalysisResult;
import com.cretas.aims.dto.sop.SopUploadResponse;
import com.cretas.aims.event.SopUploadedEvent;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.OssService;
import com.cretas.aims.service.SopAgentOrchestrator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import com.cretas.aims.util.ErrorSanitizer;
import com.cretas.aims.util.SopDocumentLink;
import com.cretas.aims.exception.BusinessException;

/**
 * SOP 文档上传控制器
 *
 * <p>提供 SOP 文档上传和分析功能：
 * <ul>
 *   <li>上传 SOP 文档（PDF、Excel、图片）</li>
 *   <li>自动/手动触发 SOP 分析</li>
 *   <li>分析 SKU 生产复杂度</li>
 * </ul>
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-21
 */
@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/sop")
@RequiredArgsConstructor
@Tag(name = "SOP文档管理", description = "SOP文档上传、分析和复杂度评估相关接口")
public class SopController {

    private final ApplicationEventPublisher eventPublisher;
    private final OssConfig ossConfig;
    private final OssService ossService;
    private final SopAgentOrchestrator sopAgentOrchestrator;

    /**
     * 支持的文件类型
     */
    private static final Set<String> SUPPORTED_CONTENT_TYPES = Set.of(
            // PDF
            "application/pdf",
            // Excel
            "application/vnd.ms-excel",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            // 图片
            "image/jpeg",
            "image/png",
            "image/gif",
            "image/webp"
    );

    /**
     * 上传 SOP 文档
     *
     * @param factoryId 工厂ID
     * @param file SOP 文档文件
     * @param skuCode SKU 编码（可选）
     * @param productTypeId 产品类型ID（可选）
     * @param autoAnalyze 是否自动分析（默认 true）
     * @param request HTTP 请求
     * @return 上传响应
     */
    @RequirePermission({SopAgentOrchestrator.UPLOAD_PERMISSION})
    @PostMapping("/upload")
    @Operation(summary = "上传SOP文档", description = "上传SOP文档（支持PDF、Excel、图片），可选择自动触发复杂度分析")
    public ApiResponse<SopUploadResponse> uploadSop(
            @PathVariable @Parameter(description = "工厂ID") String factoryId,
            @RequestParam("file") @Parameter(description = "SOP文档文件") MultipartFile file,
            @RequestParam(value = "skuCode", required = false) @Parameter(description = "关联的SKU编码") String skuCode,
            @RequestParam(value = "productTypeId", required = false) @Parameter(description = "产品类型ID") String productTypeId,
            @RequestParam(value = "autoAnalyze", defaultValue = "true") @Parameter(description = "是否自动分析") Boolean autoAnalyze,
            HttpServletRequest request) {

        AuthenticatedActor uploader = AuthenticatedActor.current(request)
                .orElseThrow(() -> new BusinessException(401, "无法确认 SOP 上传者身份"));

        log.info("上传SOP文档: factoryId={}, fileName={}, skuCode={}, autoAnalyze={}",
                factoryId, file.getOriginalFilename(), skuCode, autoAnalyze);

        // 1. 验证文件类型
        String contentType = file.getContentType();
        if (contentType == null || !SUPPORTED_CONTENT_TYPES.contains(contentType)) {
            log.warn("不支持的文件类型: {}", contentType);
            throw new BusinessException(400, "不支持的文件类型，仅支持 PDF、Excel 和图片格式");
        }

        // 2. 生成唯一 sopId
        String sopId = UUID.randomUUID().toString().replace("-", "");

        // 3. 上传文件
        String fileUrl;
        try {
            if (isOssAvailable()) {
                fileUrl = ossService.uploadFile(file, "sop", factoryId);
            } else {
                // OSS 不可用时使用临时路径
                fileUrl = String.format("/tmp/sop/%s/%s/%s",
                        factoryId, sopId, file.getOriginalFilename());
                log.warn("OSS 不可用，使用临时路径: {}", fileUrl);
            }
        } catch (Exception e) {
            log.error("文件上传失败: {}", e.getMessage(), e);
            throw new BusinessException(500, "文件上传失败: " + ErrorSanitizer.sanitize(e), e);
        }

        // 5. 确定文件类型
        String fileType = determineFileType(contentType);
        String originalFileName = file.getOriginalFilename();
        boolean synchronousDefaultAnalysis = Boolean.TRUE.equals(autoAnalyze) && StringUtils.hasText(skuCode);

        // 6. 发布 SopUploadedEvent 事件
        SopUploadedEvent event = new SopUploadedEvent(
                this,
                factoryId,
                sopId,
                fileUrl,
                fileType,
                skuCode,
                productTypeId,
                uploader,
                originalFileName,
                synchronousDefaultAnalysis
        );
        eventPublisher.publishEvent(event);
        log.info("已发布 SopUploadedEvent: {}", event);

        // 7. 构建响应
        SopUploadResponse response = SopUploadResponse.builder()
                .sopId(sopId)
                .fileUrl(fileUrl)
                .fileType(fileType)
                .originalFileName(originalFileName)
                .skuCode(skuCode)
                .productTypeId(productTypeId)
                .autoAnalyzeTriggered(synchronousDefaultAnalysis)
                .uploadedAt(LocalDateTime.now())
                .uploadedBy(uploader.id())
                .build();
        try {
            response.setDisplayUrl(ossService.signBusinessRead(factoryId, fileUrl, "files/sop", "images/sop"));
        } catch (BusinessException failure) {
            response.setDisplayError(failure.getMessage());
        }

        // 8. 如果 autoAnalyze=true 且有 skuCode，直接调用分析
        if (synchronousDefaultAnalysis) {
            try {
                log.info("触发自动分析: factoryId={}, sopId={}, skuCode={}", factoryId, sopId, skuCode);
                Map<String, Object> analysisResultMap = sopAgentOrchestrator.analyzeUploadedSop(event);
                response.setAnalysisResultMap(analysisResultMap);
                // 同时转换为 SopAnalysisResult 对象
                response.setAnalysisResult(convertToAnalysisResult(analysisResultMap, fileUrl, skuCode));
                log.info("自动分析结束: sopId={}, success={}", sopId, Boolean.TRUE.equals(analysisResultMap.get("success")));
            } catch (Exception e) {
                log.error("自动分析失败: sopId={}, error={}", sopId, e.getClass().getSimpleName());
                String message = ErrorMessages.text("code.AI_005");
                response.setAnalysisResultMap(Map.of(
                        "success", false,
                        "errorMessage", message
                ));
                response.setAnalysisResult(SopAnalysisResult.builder()
                        .success(false)
                        .fileUrl(fileUrl)
                        .skuCode(skuCode)
                        .errorMessage(message)
                        .analyzedAt(LocalDateTime.now())
                        .build());
            }
        }

        if (synchronousDefaultAnalysis && !Boolean.TRUE.equals(response.getAnalysisResult().getSuccess())) {
            Map<String, Object> result = response.getAnalysisResultMap();
            boolean parseFailed = isReportedParseFailure(result);
            String reason = response.getAnalysisResult().getErrorMessage();
            if (parseFailed) {
                response.setParseStatus("FAILED");
                if (!ErrorMessages.text("sop.parse.unrecognized").equals(reason)) {
                    return ApiResponse.success(ErrorMessages.text("sop.upload.parse_failed", "reason", reason), response);
                }
            }
            String key = parseFailed ? "sop.upload.unrecognized" : "sop.upload.analysis_failed";
            String hint = ErrorMessages.text(key + ".hint");
            ApiResponse<SopUploadResponse> saved = ApiResponse.success(ErrorMessages.text(key) + " " + hint, response);
            saved.setActionHint(hint);
            return saved;
        }
        if (synchronousDefaultAnalysis && response.getAnalysisResultMap().get("warning") instanceof String warning) {
            return ApiResponse.success(warning, response);
        }
        return ApiResponse.success("SOP文档上传成功", response);
    }

    /**
     * 手动触发 SOP 分析
     *
     * @param factoryId 工厂ID
     * @param requestBody 分析请求
     * @return 分析结果
     */
    @RequirePermission({"production:read_write"})
    @PostMapping("/analyze")
    @Operation(summary = "手动触发SOP分析", description = "手动触发SOP文档分析，解析内容并更新SKU复杂度")
    public ApiResponse<SopAnalysisResult> analyzeSop(
            @PathVariable @Parameter(description = "工厂ID") String factoryId,
            @RequestBody @Parameter(description = "分析请求") Map<String, String> requestBody) {

        String fileUrl = requestBody.get("fileUrl");
        String skuCode = requestBody.get("skuCode");

        log.info("手动触发SOP分析: factoryId={}, skuCode={}", factoryId, skuCode);

        // 参数校验
        if (!StringUtils.hasText(fileUrl)) {
            throw new BusinessException(400, "fileUrl 不能为空");
        }
        String storageUrl = SopDocumentLink.storageReference(fileUrl);
        if (storageUrl == null) {
            throw new BusinessException(400, ErrorMessages.text("sop.parse.invalidLink"));
        }
        if (!StringUtils.hasText(skuCode)) {
            throw new BusinessException(400, "skuCode 不能为空");
        }

        try {
            Map<String, Object> result = sopAgentOrchestrator.analyzeSopAndUpdateComplexity(
                    factoryId, fileUrl, skuCode);

            // 转换为 SopAnalysisResult
            SopAnalysisResult analysisResult = convertToAnalysisResult(result, storageUrl, skuCode);
            log.info("SOP分析完成: skuCode={}, complexityScore={}", skuCode, analysisResult.getComplexityScore());

            if (isReportedParseFailure(result)) {
                if (AliyunModelAccess.VISION_DISABLED.equals(analysisResult.getErrorMessage())) {
                    return ApiResponse.error(503, AliyunModelAccess.VISION_DISABLED);
                }
                return ApiResponse.success(analysisResult.getErrorMessage(), analysisResult);
            }
            String message = result.get("warning") instanceof String warning ? warning : "SOP分析完成";
            return ApiResponse.success(message, analysisResult);
        } catch (Exception e) {
            log.error("SOP分析失败: {}", e.getClass().getSimpleName());
            throw new BusinessException(500, ErrorMessages.text("code.AI_005"));
        }
    }

    private static boolean isReportedParseFailure(Map<String, Object> result) {
        return "sop_parse_document".equals(result.get("failedStep"))
                && result.get("lastResult") instanceof Map<?, ?> step
                && (Integer.valueOf(422).equals(step.get("errorCode"))
                    || Integer.valueOf(413).equals(step.get("errorCode"))
                    || Integer.valueOf(503).equals(step.get("errorCode")))
                && result.get("error") instanceof String;
    }

    /**
     * 检查 OSS 服务是否可用
     */
    private boolean isOssAvailable() {
        try {
            return ossConfig != null
                    && StringUtils.hasText(ossConfig.getAccessKeyId())
                    && ossService != null
                    && ossService.isAvailable();
        } catch (Exception e) {
            log.warn("检查 OSS 可用性时出错: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 根据 contentType 确定文件类型
     */
    private String determineFileType(String contentType) {
        if (contentType == null) {
            return "UNKNOWN";
        }
        if (contentType.equals("application/pdf")) {
            return "PDF";
        } else if (contentType.contains("excel") || contentType.contains("spreadsheet")) {
            return "EXCEL";
        } else if (contentType.startsWith("image/")) {
            return "IMAGE";
        }
        return "UNKNOWN";
    }

    /**
     * 将分析结果 Map 转换为 SopAnalysisResult
     */
    @SuppressWarnings("unchecked")
    static SopAnalysisResult convertToAnalysisResult(Map<String, Object> result, String fileUrl, String skuCode) {
        SopAnalysisResult.SopAnalysisResultBuilder builder = SopAnalysisResult.builder()
                .success(Boolean.TRUE.equals(result.get("success")))
                .fileUrl(fileUrl)
                .skuCode(skuCode)
                .analyzedAt(LocalDateTime.now())
                .rawData(result);

        if (result.get("error") instanceof String error) {
            builder.errorMessage(error);
        }

        // 提取复杂度评分
        if (result.containsKey("complexityScore")) {
            Object score = result.get("complexityScore");
            if (score instanceof Number) {
                builder.complexityScore(new BigDecimal(score.toString()));
            }
        }

        // 提取预估工时
        if (result.containsKey("estimatedWorkMinutes")) {
            Object minutes = result.get("estimatedWorkMinutes");
            if (minutes instanceof Number) {
                builder.estimatedWorkMinutes(((Number) minutes).intValue());
            }
        }

        // 提取加工步骤
        if (result.containsKey("processingSteps")) {
            Object steps = result.get("processingSteps");
            if (steps instanceof List) {
                builder.processingSteps((List<Map<String, Object>>) steps);
            }
        }

        // 提取技能要求
        if (result.containsKey("skillRequirements")) {
            Object skills = result.get("skillRequirements");
            if (skills instanceof List) {
                builder.skillRequirements((List<String>) skills);
            }
        }

        // 提取设备要求
        if (result.containsKey("equipmentRequirements")) {
            Object equipment = result.get("equipmentRequirements");
            if (equipment instanceof List) {
                builder.equipmentRequirements((List<String>) equipment);
            }
        }

        // 提取摘要
        if (result.containsKey("summary")) {
            builder.summary((String) result.get("summary"));
        }

        applyToolChainOutputs(builder, result);

        return builder.build();
    }

    /**
     * 工具链真实回包形状: {success, outputs:{parseResult:{data:{steps,stepCount,...}},
     * complexityResult:{data:{level,reason,stepCount,...}}}, warning?}。
     * 解析结果的步骤数优先，其次复杂度结果的 stepCount；都取不到保持 null（不知道不是 0）。
     * 带 warning（只解析了前缀页）时不从步骤数推 stepCount。
     */
    @SuppressWarnings("unchecked")
    private static void applyToolChainOutputs(SopAnalysisResult.SopAnalysisResultBuilder builder,
                                              Map<String, Object> result) {
        if (!(result.get("outputs") instanceof Map<?, ?> outputs)) {
            return;
        }
        Map<String, Object> parse = outputData(outputs.get("parseResult"));
        Map<String, Object> complexity = outputData(outputs.get("complexityResult"));
        boolean partial = result.get("warning") != null;

        Integer stepCount = null;
        if (!partial && parse.get("steps") instanceof List<?> steps && !steps.isEmpty()) {
            stepCount = steps.size();
            builder.processingSteps((List<Map<String, Object>>) steps);
        }
        if (stepCount == null && !partial && complexity.get("stepCount") instanceof Number n && n.intValue() > 0) {
            stepCount = n.intValue();
        }
        builder.stepCount(stepCount);

        if (complexity.get("level") instanceof Number n) {
            builder.complexityLevel(n.intValue());
        }
        if (complexity.get("reason") instanceof String reason) {
            builder.analysisReason(reason);
        }
        if (complexity.get("skillRequired") instanceof Number n) {
            builder.minSkillRequired(n.intValue());
        }
        if (complexity.get("qualityCheckCount") instanceof Number n) {
            builder.qualityCheckCount(n.intValue());
        }
        if (complexity.get("specialEquipment") instanceof Boolean b) {
            builder.specialEquipmentRequired(b);
        }
        if (complexity.get("estimatedMinutes") instanceof Number n) {
            builder.estimatedMinutes(n.intValue());
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> outputData(Object output) {
        if (output instanceof Map<?, ?> m && m.get("data") instanceof Map<?, ?> data) {
            return (Map<String, Object>) data;
        }
        return Map.of();
    }
}
