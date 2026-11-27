package com.cretas.aims.ai.tool.impl.sop;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.consent.LlmEgressRedactor;
import com.cretas.aims.ai.dto.ChatCompletionRequest;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ChatMessage;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.event.SopUploadedEvent;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.OssService;
import com.cretas.aims.util.SopDocumentLink;
import com.fasterxml.jackson.core.type.TypeReference;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SOP 文档解析工具
 *
 * <p>解析 SOP 文档(PDF/Excel/图片)，提取工序步骤、时间要求、技能要求等信息。
 *
 * <p>支持的文件类型:
 * <ul>
 *   <li>PDF: 使用文本提取（通过 AI 解析），针对中文PDF优化</li>
 *   <li>Excel: 直接解析表格结构</li>
 *   <li>图片: 调用 OCR（DashScope Vision）</li>
 * </ul>
 *
 * <p>中文PDF优化:
 * <ul>
 *   <li>自动检测中文字符提取质量</li>
 *   <li>当文本提取失败或乱码时，自动切换到Vision AI OCR</li>
 *   <li>支持扫描件PDF的OCR识别</li>
 * </ul>
 *
 * @author Cretas Team
 * @version 1.1.0
 * @since 2026-01-21
 */
@Slf4j
@Component
public class SopParseDocumentTool extends AbstractBusinessTool {

    @Autowired
    @Lazy
    private DashScopeClient dashScopeClient;

    @Autowired
    @Lazy
    private DashScopeConfig dashScopeConfig;

    @Autowired
    @Lazy
    private OssService ossService;

    /** 文档正文发给模型前脱敏; 单测直接 new 本类时用默认实例。 */
    @Autowired
    private LlmEgressGuard llmEgressGuard = LlmEgressGuard.standalone();

    static final String EGRESS_SITE = "sop-parse";
    private static final int DEFAULT_PDF_OCR_MAX_PAGES = 5;
    private static final int HARD_PDF_OCR_MAX_PAGES = 10;
    private static final int MAX_PDF_MIB = 20;
    private static final int MAX_PDF_BYTES = MAX_PDF_MIB * 1024 * 1024;
    private static final float OCR_DPI = 150;
    private static final int MAX_RENDER_EDGE_PIXELS = 2000;

    private int pdfOcrMaxPages = DEFAULT_PDF_OCR_MAX_PAGES;

    @Value("${cretas.sop.pdf.ocr-max-pages:" + DEFAULT_PDF_OCR_MAX_PAGES + "}")
    void setPdfOcrMaxPages(int maxPages) {
        if (maxPages < 1 || maxPages > HARD_PDF_OCR_MAX_PAGES) {
            throw new IllegalArgumentException("cretas.sop.pdf.ocr-max-pages must be between 1 and "
                    + HARD_PDF_OCR_MAX_PAGES);
        }
        pdfOcrMaxPages = maxPages;
    }

    // 中文字符范围的正则表达式
    private static final Pattern CHINESE_CHAR_PATTERN = Pattern.compile("[\\u4e00-\\u9fff]");
    // 常见乱码字符模式
    private static final Pattern GARBLED_PATTERN = Pattern.compile("[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f]|[\ufffd]{2,}");

    @Override
    public String getToolName() {
        return "sop_parse_document";
    }

    @Override
    public String getDescription() {
        return "解析SOP文档(PDF/Excel/图片)，提取工序步骤、时间要求、技能要求等信息。" +
               "支持自动识别文件类型并选择相应的解析策略。针对中文PDF进行了特别优化，" +
               "当文本提取失败时会自动切换到OCR模式。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");

        Map<String, Object> properties = new HashMap<>();

        // fileUrl: 文件URL（必需）
        Map<String, Object> fileUrl = new HashMap<>();
        fileUrl.put("type", "string");
        fileUrl.put("description", "SOP文档的URL地址，支持PDF、Excel、图片格式");
        properties.put("fileUrl", fileUrl);

        // fileType: 文件类型（可选，自动检测）
        Map<String, Object> fileType = new HashMap<>();
        fileType.put("type", "string");
        fileType.put("description", "文件类型: PDF, EXCEL, IMAGE。如不提供则自动检测。");
        fileType.put("enum", Arrays.asList("PDF", "EXCEL", "IMAGE"));
        properties.put("fileType", fileType);

        // forceOcr: 强制使用OCR（可选）
        Map<String, Object> forceOcr = new HashMap<>();
        forceOcr.put("type", "boolean");
        forceOcr.put("description", "是否强制使用Vision AI OCR解析PDF，适用于扫描件");
        properties.put("forceOcr", forceOcr);

        schema.put("properties", properties);
        schema.put("required", Collections.singletonList("fileUrl"));

        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.singletonList("fileUrl");
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) throws Exception {
        String fileUrl = getString(params, "fileUrl");
        String storageUrl = SopDocumentLink.storageReference(fileUrl);
        if (storageUrl == null) {
            throw new BusinessException(400, ErrorMessages.text("sop.parse.invalidLink"));
        }
        String fileType = getString(params, "fileType");
        Boolean forceOcr = getBoolean(params, "forceOcr", false);
        boolean matchingUpload = false;
        Object source = context.get(SopUploadedEvent.class.getName());
        AuthenticatedActor uploader = null;
        if (source instanceof SopUploadedEvent upload && factoryId.equals(upload.getFactoryId())) {
            uploader = upload.getUploader();
            matchingUpload = fileUrl.equals(upload.getFileUrl());
            if (matchingUpload) {
                if (fileType == null || fileType.isEmpty()) {
                    fileType = upload.getFileType();
                }
            }
        }

        // 自动检测文件类型
        if (fileType == null || fileType.isEmpty()) {
            fileType = detectFileType(storageUrl);
        }

        log.info("开始解析SOP文档: factoryId={}, fileType={}, forceOcr={}",
                factoryId, fileType, forceOcr);

        // 根据文件类型选择解析策略
        SopParseResult result;
        String readUrl = fileUrl;
        try (var scope = uploader == null ? null : AuthenticatedActor.trustedAsyncScope(uploader)) {
            // PDFBox reads the bytes locally, so use only the factory's OSS SOP object.
            if (matchingUpload || "PDF".equalsIgnoreCase(fileType)) {
                readUrl = ossService.signBusinessRead(factoryId, storageUrl, "files/sop", "images/sop");
            }
            result = parseDocument(factoryId, readUrl, fileType, forceOcr);
        }
        if (hasReadQuery(readUrl) && result.failed) {
            throw new BusinessException(422, ErrorMessages.text("sop.parse.unrecognized"));
        }

        log.info("SOP文档解析完成: 识别到 {} 个工序步骤, 解析方式: {}",
                result.getSteps().size(), result.getParseMethod());

        if (result.getMetadata().containsKey("fileUrl")) {
            result.getMetadata().put("fileUrl", storageUrl);
        }

        // 构建返回结果
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("fileUrl", storageUrl);
        response.put("fileType", fileType);
        response.put("content", result.getContent());
        response.put("steps", result.getSteps());
        response.put("stepCount", result.getSteps().size());
        response.put("metadata", result.getMetadata());
        response.put("parseMethod", result.getParseMethod());
        if (result.warning != null) {
            response.put("warning", result.warning);
        }
        response.put("message", String.format("成功解析SOP文档，识别到 %d 个工序步骤 (方式: %s)",
                result.getSteps().size(), result.getParseMethod()));

        return response;
    }

    private SopParseResult parseDocument(String factoryId, String readUrl, String fileType, boolean forceOcr) {
        return switch (fileType.toUpperCase()) {
            case "PDF" -> parsePdfDocument(factoryId, readUrl, forceOcr);
            case "EXCEL", "XLS", "XLSX" -> parseExcelDocument(readUrl);
            case "IMAGE", "PNG", "JPG", "JPEG" -> parseImageDocument(factoryId, readUrl);
            default -> throw new IllegalArgumentException("不支持的文件类型: " + fileType);
        };
    }

    /**
     * 获取布尔类型参数
     */
    @Override
    protected Boolean getBoolean(Map<String, Object> params, String key, Boolean defaultValue) {
        Object value = params.get(key);
        if (value == null) return defaultValue;
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof String) return Boolean.parseBoolean((String) value);
        return defaultValue;
    }

    /**
     * 检测文件类型
     */
    private String detectFileType(String fileUrl) {
        String url = fileUrl.toLowerCase();
        if (url.endsWith(".pdf")) {
            return "PDF";
        } else if (url.endsWith(".xlsx") || url.endsWith(".xls")) {
            return "EXCEL";
        } else if (url.endsWith(".png") || url.endsWith(".jpg") || url.endsWith(".jpeg")) {
            return "IMAGE";
        }

        // 尝试从Content-Type判断
        log.warn("无法从URL后缀判断文件类型，默认使用PDF");
        return "PDF";
    }

    private SopParseResult parsePdfDocument(String factoryId, String fileUrl, boolean forceOcr) {
        byte[] pdf;
        try (InputStream input = openPdfStream(fileUrl)) {
            pdf = input.readNBytes(MAX_PDF_BYTES + 1);
        } catch (IOException | IllegalArgumentException e) {
            log.warn("SOP PDF 下载失败: {}", e.getClass().getSimpleName());
            throw new BusinessException(422, ErrorMessages.text("sop.pdf.unreadable"));
        }
        if (pdf.length > MAX_PDF_BYTES) {
            throw new BusinessException(413,
                    ErrorMessages.text("sop.pdf.tooLarge", "maxMiB", Integer.toString(MAX_PDF_MIB)));
        }

        try (PDDocument document = PDDocument.load(pdf)) {
            if (document.isEncrypted()) {
                throw new BusinessException(422, ErrorMessages.text("sop.pdf.encrypted"));
            }
            if (document.getNumberOfPages() == 0) {
                throw new BusinessException(422, ErrorMessages.text("sop.pdf.unreadable"));
            }
            if (!forceOcr) {
                String text = extractPdfText(document);
                if (StringUtils.hasText(text) && text.trim().length() >= 10
                        && assessChineseExtractionQuality(text).score >= 0.3) {
                    return parsePdfText(fileUrl, factoryId, text);
                }
            }
            return parsePdfWithVision(factoryId, fileUrl, document);
        } catch (InvalidPasswordException e) {
            throw new BusinessException(422, ErrorMessages.text("sop.pdf.encrypted"));
        } catch (BusinessException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            log.warn("SOP PDF 读取失败: {}", e.getClass().getSimpleName());
            throw new BusinessException(422, ErrorMessages.text("sop.pdf.unreadable"));
        }
    }

    private SopParseResult parsePdfText(String fileUrl, String factoryId, String pdfText) {
        // 3. 使用AI来解析提取的文本内容
        String systemPrompt = """
            你是一个SOP文档解析专家。请分析提供的SOP文档内容，提取以下信息：
            1. 工序步骤列表（按顺序）
            2. 每个步骤的时间要求
            3. 每个步骤的技能要求
            4. 质检点
            5. 特殊设备要求

            请以JSON格式输出：
            {
                "steps": [
                    {
                        "orderIndex": 1,
                        "name": "步骤名称",
                        "description": "步骤描述",
                        "timeLimitMinutes": 10,
                        "skillLevel": 2,
                        "isQualityCheckpoint": false,
                        "equipmentRequired": []
                    }
                ],
                "metadata": {
                    "productName": "产品名称",
                    "totalEstimatedMinutes": 60,
                    "specialNotes": "特殊注意事项"
                }
            }

            仅返回JSON，不要包含其他文字。
            """;

        // 限制文本长度，避免超出token限制
        boolean signed = hasReadQuery(fileUrl);
        String safeText = signed ? redactReadLink(pdfText, readLinkPatterns(fileUrl)) : pdfText;
        String truncatedText = safeText.length() > 8000 ? safeText.substring(0, 8000) + "\n...(内容已截断)" : safeText;
        String userPrompt = "请解析以下SOP文档内容:\n\n" + truncatedText;

        // 文档里的公司名、负责人、电话、本厂工艺保密产品名换代号再发; 脱敏不了就只返回原文、不做结构化
        LlmEgressRedactor.Result redacted = llmEgressGuard.texts(EGRESS_SITE, factoryId, userPrompt);
        SopParseResult result;
        if (redacted.refused()) {
            result = createEmptyResult(fileUrl, "文档里有无法脱敏的内容, 未发给 AI 解析");
            result.setParseMethod("PDFBox文本提取(未发给AI)");
        } else {
            try {
                String response = dashScopeClient.chat(systemPrompt, redacted.text(0));
                result = parseAiResponse(redacted.restoreJsonText(response), fileUrl, false);
                result.setParseMethod("PDFBox文本提取");
            } catch (Exception e) {
                log.error("AI解析PDF内容失败: {}", e.getClass().getSimpleName());
                result = createEmptyResult(fileUrl, "AI解析失败");
                result.setParseMethod("PDFBox文本提取(AI解析失败)");
            }
        }
        // 已提取的正文可供后续复杂度分析，即使没有结构化步骤。
        result.setContent(safeText);
        result.failed = false;
        return result;
    }

    /**
     * 评估中文提取质量
     * 用于判断是否需要切换到Vision AI OCR
     */
    private ChineseExtractionQuality assessChineseExtractionQuality(String text) {
        ChineseExtractionQuality quality = new ChineseExtractionQuality();

        if (text == null || text.isEmpty()) {
            quality.score = 0;
            return quality;
        }

        // 统计中文字符数量
        Matcher chineseMatcher = CHINESE_CHAR_PATTERN.matcher(text);
        int chineseCount = 0;
        while (chineseMatcher.find()) {
            chineseCount++;
        }

        // 统计总可见字符数（排除空白）
        int totalVisibleChars = text.replaceAll("\\s", "").length();

        // 计算中文字符比例
        quality.chineseCharRatio = totalVisibleChars > 0 ?
                (double) chineseCount / totalVisibleChars : 0;

        // 检测乱码字符
        Matcher garbledMatcher = GARBLED_PATTERN.matcher(text);
        quality.hasGarbledChars = garbledMatcher.find();

        // 检测是否有大量连续的问号或替换字符（乱码的典型特征）
        int replacementCharCount = (int) text.chars().filter(c -> c == '\ufffd' || c == '?').count();
        double replacementRatio = totalVisibleChars > 0 ?
                (double) replacementCharCount / totalVisibleChars : 0;

        // 计算综合得分
        if (quality.hasGarbledChars || replacementRatio > 0.1) {
            quality.score = 0.1; // 有明显乱码
        } else if (quality.chineseCharRatio > 0.1) {
            // 预期是中文文档，中文比例越高得分越高
            quality.score = Math.min(1.0, quality.chineseCharRatio * 2);
        } else {
            // 可能是英文或中英混合文档，给予中等得分
            quality.score = 0.7;
        }

        // 额外检查：如果有大量不可打印字符，降低得分
        int unprintableCount = (int) text.chars()
                .filter(c -> c < 32 && c != '\n' && c != '\r' && c != '\t')
                .count();
        if (unprintableCount > totalVisibleChars * 0.05) {
            quality.score *= 0.5;
        }

        return quality;
    }

    private SopParseResult parsePdfWithVision(String factoryId, String fileUrl, PDDocument document) {
        String prompt = """
            你是一个SOP文档OCR和解析专家。图片按原PDF页序排列。请仅根据提供的页面提取以下信息：
            1. 工序步骤列表（按顺序）
            2. 每个步骤的时间要求
            3. 每个步骤的技能要求
            4. 质检点
            5. 特殊设备要求

            请以JSON格式输出：
            {
                "content": "识别到的文档原始内容摘要",
                "steps": [
                    {
                        "orderIndex": 1,
                        "name": "步骤名称",
                        "description": "步骤描述",
                        "timeLimitMinutes": 10,
                        "skillLevel": 2,
                        "isQualityCheckpoint": false,
                        "equipmentRequired": []
                    }
                ],
                "metadata": {
                    "productName": "产品名称",
                    "totalEstimatedMinutes": 60,
                    "specialNotes": "特殊注意事项"
                }
            }

            仅返回JSON，不要包含其他文字。
            """;

        int totalPages = document.getNumberOfPages();
        int pagesToRender = Math.min(totalPages, pdfOcrMaxPages);
        List<ChatMessage.ContentPart> parts = new ArrayList<>();
        PDFRenderer renderer = new PDFRenderer(document);
        renderer.setSubsamplingAllowed(true);
        try {
            for (int pageIndex = 0; pageIndex < pagesToRender; pageIndex++) {
                PDRectangle crop = document.getPage(pageIndex).getCropBox();
                float longestEdge = Math.max(crop.getWidth(), crop.getHeight());
                if (!Float.isFinite(longestEdge) || crop.getWidth() <= 0 || crop.getHeight() <= 0) {
                    throw new IOException("Invalid PDF page dimensions");
                }
                float scale = Math.min(OCR_DPI / 72, MAX_RENDER_EDGE_PIXELS / longestEdge);
                BufferedImage image = renderer.renderImage(pageIndex, scale);
                try {
                    ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
                    if (!ImageIO.write(image, "jpeg", jpeg)) {
                        throw new IOException("JPEG writer unavailable");
                    }
                    parts.add(ChatMessage.ContentPart.image(Base64.getEncoder().encodeToString(jpeg.toByteArray())));
                } finally {
                    image.flush();
                }
            }
        } catch (IOException | RuntimeException e) {
            log.warn("SOP PDF 页面渲染失败: {}", e.getClass().getSimpleName());
            throw new BusinessException(422, ErrorMessages.text("sop.pdf.renderFailed"));
        }

        parts.add(ChatMessage.ContentPart.text(prompt));
        ChatMessage message = ChatMessage.builder().role("user").content(parts).build();
        SopParseResult result = parseWithVision(factoryId, fileUrl, message, 4000, true);
        if (result.failed) {
            throw new BusinessException(422, ErrorMessages.text("sop.parse.unrecognized"));
        }
        if (pagesToRender < totalPages) {
            result.warning = ErrorMessages.text("sop.pdf.partial",
                    "pages", Integer.toString(pagesToRender), "total", Integer.toString(totalPages));
        }
        return result;
    }

    // Package-visible for upload tests to substitute the signed object's bytes.
    InputStream openPdfStream(String fileUrl) throws IOException {
        URLConnection connection = new URL(fileUrl).openConnection();
        if (connection instanceof HttpURLConnection http) {
            http.setInstanceFollowRedirects(false);
        }
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(15000);
        return connection.getInputStream();
    }

    String extractPdfText(PDDocument document) throws IOException {
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setSortByPosition(true);
        stripper.setAddMoreFormatting(true);
        stripper.setSpacingTolerance(0.5f);
        stripper.setAverageCharTolerance(0.3f);

        String text = stripper.getText(document);
        log.info("PDF解析成功，页数: {}, 文本长度: {}", document.getNumberOfPages(), text.length());
        return text;
    }

    /**
     * 解析Excel文档
     */
    private SopParseResult parseExcelDocument(String fileUrl) {
        SopParseResult result = new SopParseResult();
        result.setContent("");
        result.setSteps(new ArrayList<>());
        result.setMetadata(new HashMap<>());
        result.setParseMethod("Excel直接解析");

        try (InputStream is = new URL(fileUrl).openStream();
             Workbook workbook = new XSSFWorkbook(is)) {

            Sheet sheet = workbook.getSheetAt(0);
            List<Pattern> readLink = hasReadQuery(fileUrl) ? readLinkPatterns(fileUrl) : List.of();
            StringBuilder content = new StringBuilder();
            List<Map<String, Object>> steps = new ArrayList<>();

            // 解析表头
            Row headerRow = sheet.getRow(0);
            List<String> headers = new ArrayList<>();
            if (headerRow != null) {
                for (Cell cell : headerRow) {
                    headers.add(getCellValueAsString(cell));
                }
            }

            // 解析数据行
            int orderIndex = 1;
            for (int i = 1; i <= sheet.getLastRowNum(); i++) {
                Row row = sheet.getRow(i);
                if (row == null) continue;

                Map<String, Object> step = new LinkedHashMap<>();
                step.put("orderIndex", orderIndex++);

                StringBuilder rowContent = new StringBuilder();
                for (int j = 0; j < headers.size() && j < row.getLastCellNum(); j++) {
                    Cell cell = row.getCell(j);
                    String value = redactReadLink(getCellValueAsString(cell), readLink);
                    String header = headers.get(j).toLowerCase();

                    // 映射常见列名
                    if (header.contains("步骤") || header.contains("name") || header.contains("工序")) {
                        step.put("name", value);
                    } else if (header.contains("描述") || header.contains("description")) {
                        step.put("description", value);
                    } else if (header.contains("时间") || header.contains("time") || header.contains("分钟")) {
                        step.put("timeLimitMinutes", parseMinutes(value));
                    } else if (header.contains("技能") || header.contains("skill") || header.contains("等级")) {
                        step.put("skillLevel", parseSkillLevel(value));
                    } else if (header.contains("质检") || header.contains("检查") || header.contains("quality")) {
                        step.put("isQualityCheckpoint", parseBoolean(value));
                    }

                    rowContent.append(value).append("\t");
                }

                // 确保步骤有名称
                if (!step.containsKey("name") || step.get("name") == null) {
                    Cell firstCell = row.getCell(0);
                    step.put("name", redactReadLink(getCellValueAsString(firstCell), readLink));
                }

                if (step.get("name") != null && !step.get("name").toString().trim().isEmpty()) {
                    steps.add(step);
                }

                content.append(rowContent).append("\n");
            }

            result.setContent(content.toString());
            result.setSteps(steps);
            result.getMetadata().put("sheetName", redactReadLink(sheet.getSheetName(), readLink));
            result.getMetadata().put("totalRows", sheet.getLastRowNum());

        } catch (Exception e) {
            log.error("Excel解析失败: {}", e.getClass().getSimpleName());
            return createEmptyResult(fileUrl, "Excel解析失败");
        }

        return result;
    }

    /**
     * 解析图片文档（通过Vision AI OCR）
     */
    private SopParseResult parseImageDocument(String factoryId, String fileUrl) {
        String prompt = """
            你是一个SOP文档OCR专家。请识别图片中的SOP文档内容，提取以下信息：
            1. 工序步骤列表（按顺序）
            2. 每个步骤的时间要求
            3. 每个步骤的技能要求
            4. 质检点
            5. 特殊设备要求

            请以JSON格式输出：
            {
                "steps": [
                    {
                        "orderIndex": 1,
                        "name": "步骤名称",
                        "description": "步骤描述",
                        "timeLimitMinutes": 10,
                        "skillLevel": 2,
                        "isQualityCheckpoint": false,
                        "equipmentRequired": []
                    }
                ],
                "metadata": {
                    "productName": "产品名称",
                    "totalEstimatedMinutes": 60,
                    "specialNotes": "特殊注意事项"
                }
            }

            仅返回 JSON，不要包含其他文字。
            """;

        return parseWithVision(factoryId, fileUrl, ChatMessage.userWithImageUrl(prompt, fileUrl), 2000, false);
    }

    private SopParseResult parseWithVision(String factoryId, String fileUrl, ChatMessage message,
                                          int maxTokens, boolean pdf) {
        try {
            ChatCompletionRequest request = ChatCompletionRequest.builder()
                    .model(dashScopeConfig.getVisionModel())
                    .messages(List.of(message))
                    .maxTokens(maxTokens)
                    .temperature(0.3)
                    .build();

            ChatCompletionResponse response = dashScopeClient.chatCompletionForSopVision(factoryId, request);

            if (response.hasError()) {
                log.error("Vision API 调用失败");
                if (pdf) {
                    throw new BusinessException(503, ErrorMessages.text("sop.pdf.visionUnavailable"));
                }
                return createEmptyResult(fileUrl, "Vision API 调用失败");
            }

            SopParseResult result = parseAiResponse(response.getContent(), fileUrl, pdf);
            result.setParseMethod(pdf ? "Vision AI OCR (PDF)" : "Vision AI OCR (图片)");
            return result;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.error("Vision OCR解析失败: {}", e.getClass().getSimpleName());
            if (pdf) {
                throw new BusinessException(503, ErrorMessages.text("sop.pdf.visionUnavailable"));
            }
            return createEmptyResult(fileUrl, "图片OCR解析失败");
        }
    }

    private static boolean hasReadQuery(String url) {
        int queryAt = url.indexOf('?');
        return queryAt >= 0 && queryAt + 1 < url.length();
    }

    private static List<Pattern> readLinkPatterns(String readUrl) {
        String query = readUrl.substring(readUrl.indexOf('?') + 1).split("#", 2)[0];
        List<String> secrets = new ArrayList<>(List.of(readUrl, query));
        for (String pair : query.split("&")) {
            secrets.add(pair);
            int equalsAt = pair.indexOf('=');
            if (equalsAt > 0 && SopDocumentLink.isSigningParameter(pair.substring(0, equalsAt))) {
                secrets.add(pair.substring(equalsAt + 1));
            }
        }
        Set<String> variants = new LinkedHashSet<>();
        for (String secret : secrets) {
            if (secret.isEmpty()) continue;
            variants.add(secret);
            variants.add(SopDocumentLink.decodePercentEscapes(secret));
        }
        for (String variant : List.copyOf(variants)) {
            variants.add(variant.replace("&", "&amp;"));
            variants.add(URLEncoder.encode(variant, StandardCharsets.UTF_8));
        }
        return variants.stream()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .map(variant -> Pattern.compile(variant, Pattern.LITERAL | Pattern.CASE_INSENSITIVE))
                .toList();
    }

    private static String redactReadLink(String text, List<Pattern> patterns) {
        for (Pattern pattern : patterns) {
            text = pattern.matcher(text).replaceAll("");
        }
        // Match partially encoded echoes without decoding or altering unrelated document text.
        if (!patterns.isEmpty() && containsEncodedReadLink(text, patterns)) {
            return "";
        }
        return text;
    }

    private static boolean containsEncodedReadLink(String text, List<Pattern> patterns) {
        for (int depth = 0; depth < 3 && text.indexOf('%') >= 0; depth++) {
            String decoded = SopDocumentLink.decodePercentEscapes(text);
            if (decoded.equals(text)) return false;
            if (patterns.stream().anyMatch(pattern -> pattern.matcher(decoded).find())) return true;
            text = decoded;
        }
        // Discard text whose percent encoding still has another layer at this point.
        return text.indexOf('%') >= 0 && !SopDocumentLink.decodePercentEscapes(text).equals(text);
    }

    private Object withoutReadUrl(Object value, List<Pattern> patterns) {
        if (value instanceof String text) {
            return redactReadLink(text, patterns);
        }
        if (value instanceof Map<?, ?> fields) {
            Map<String, Object> scrubbed = new LinkedHashMap<>();
            fields.forEach((key, child) -> scrubbed.put(redactReadLink((String) key, patterns),
                    withoutReadUrl(child, patterns)));
            return scrubbed;
        }
        if (value instanceof List<?> entries) {
            return entries.stream().map(entry -> withoutReadUrl(entry, patterns)).toList();
        }
        return value;
    }

    /**
     * 解析AI响应
     */
    private SopParseResult parseAiResponse(String response, String fileUrl, boolean requireStructured) {
        SopParseResult result = new SopParseResult();
        boolean temporaryLink = hasReadQuery(fileUrl);
        boolean structuredRequired = temporaryLink || requireStructured;
        result.setContent(structuredRequired ? "" : response);
        result.setSteps(new ArrayList<>());
        result.setMetadata(new HashMap<>());

        try {
            // 提取JSON部分
            String jsonStr = response == null ? null : extractJson(response);
            if (jsonStr == null && structuredRequired) {
                return createEmptyResult(fileUrl, "无法识别 SOP 文档正文");
            }
            if (jsonStr != null) {
                Map<String, Object> parsed = objectMapper.readValue(jsonStr,
                        new TypeReference<Map<String, Object>>() {});
                if (temporaryLink) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> checked = (Map<String, Object>) withoutReadUrl(parsed, readLinkPatterns(fileUrl));
                    parsed = checked;
                }
                if (parsed.get("content") instanceof String content) {
                    result.setContent(content);
                }

                if (parsed.get("steps") != null) {
                    List<?> parsedSteps = (List<?>) parsed.get("steps");
                    if (structuredRequired && parsedSteps.stream().anyMatch(step -> !(step instanceof Map))) {
                        return createEmptyResult(fileUrl, "无法识别 SOP 文档步骤");
                    }
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> steps = (List<Map<String, Object>>) parsedSteps;
                    result.setSteps(steps);
                }

                if (parsed.get("metadata") != null) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> metadata = (Map<String, Object>) parsed.get("metadata");
                    result.setMetadata(metadata);
                }

                if (structuredRequired) {
                    if (result.getSteps().isEmpty() && !StringUtils.hasText(result.getContent())) {
                        return createEmptyResult(fileUrl, "无法识别 SOP 文档正文");
                    }
                    Map<String, Object> structured = new LinkedHashMap<>();
                    structured.put("steps", result.getSteps());
                    structured.put("metadata", result.getMetadata());
                    if (StringUtils.hasText(result.getContent())) {
                        structured.put("content", result.getContent());
                    }
                    result.setContent(objectMapper.writeValueAsString(structured));
                }
            }
        } catch (Exception e) {
            log.warn("AI响应解析失败: {}", e.getClass().getSimpleName());
            if (structuredRequired) {
                return createEmptyResult(fileUrl, "无法识别 SOP 文档正文");
            }
        }

        return result;
    }

    /**
     * 从文本中提取JSON
     */
    private String extractJson(String text) {
        // 尝试匹配 {...} 或 ```json ... ```
        Pattern jsonPattern = Pattern.compile("```json\\s*([\\s\\S]*?)\\s*```|\\{[\\s\\S]*\\}");
        Matcher matcher = jsonPattern.matcher(text);
        if (matcher.find()) {
            String match = matcher.group(1) != null ? matcher.group(1) : matcher.group();
            if (!match.startsWith("{")) {
                match = "{" + match + "}";
            }
            return match.trim();
        }
        return null;
    }

    /**
     * 获取单元格值为字符串
     */
    private String getCellValueAsString(Cell cell) {
        if (cell == null) return "";
        switch (cell.getCellType()) {
            case STRING:
                return cell.getStringCellValue();
            case NUMERIC:
                if (DateUtil.isCellDateFormatted(cell)) {
                    return cell.getLocalDateTimeCellValue().toString();
                }
                return String.valueOf((int) cell.getNumericCellValue());
            case BOOLEAN:
                return String.valueOf(cell.getBooleanCellValue());
            case FORMULA:
                try {
                    return cell.getStringCellValue();
                } catch (Exception e) {
                    return String.valueOf(cell.getNumericCellValue());
                }
            default:
                return "";
        }
    }

    /**
     * 解析分钟数
     */
    private Integer parseMinutes(String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            return Integer.parseInt(value.replaceAll("[^0-9]", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 解析技能等级
     */
    private Integer parseSkillLevel(String value) {
        if (value == null || value.isEmpty()) return 1;
        try {
            int level = Integer.parseInt(value.replaceAll("[^0-9]", ""));
            return Math.min(Math.max(level, 1), 5);
        } catch (NumberFormatException e) {
            // 尝试解析文字描述
            if (value.contains("高级") || value.contains("专家")) return 5;
            if (value.contains("中级") || value.contains("熟练")) return 3;
            if (value.contains("初级") || value.contains("基础")) return 1;
            return 2;
        }
    }

    /**
     * 解析布尔值
     */
    private Boolean parseBoolean(String value) {
        if (value == null || value.isEmpty()) return false;
        return value.contains("是") || value.contains("yes") ||
               value.contains("true") || value.equals("1") ||
               value.contains("需要") || value.contains("必须");
    }

    /**
     * 创建空结果
     */
    private SopParseResult createEmptyResult(String fileUrl, String error) {
        SopParseResult result = new SopParseResult();
        result.setContent("");
        result.setSteps(new ArrayList<>());
        result.setMetadata(new HashMap<>());
        result.getMetadata().put("error", error);
        result.getMetadata().put("fileUrl", SopDocumentLink.storageReference(fileUrl));
        result.setParseMethod("解析失败");
        result.failed = true;
        return result;
    }

    @Override
    protected String getParameterQuestion(String paramName) {
        if ("fileUrl".equals(paramName)) {
            return "请提供SOP文档的URL地址。";
        }
        return super.getParameterQuestion(paramName);
    }

    /**
     * 中文提取质量评估结果
     */
    private static class ChineseExtractionQuality {
        double score = 0;           // 综合得分 0-1
        double chineseCharRatio = 0; // 中文字符比例
        boolean hasGarbledChars = false; // 是否有乱码
    }

    /**
     * SOP解析结果内部类
     */
    private static class SopParseResult {
        private String warning;
        private String content;
        private List<Map<String, Object>> steps;
        private Map<String, Object> metadata;
        private String parseMethod;  // 解析方法：PDFBox/Vision AI OCR
        private boolean failed;

        public String getContent() { return content; }
        public void setContent(String content) { this.content = content; }
        public List<Map<String, Object>> getSteps() { return steps; }
        public void setSteps(List<Map<String, Object>> steps) { this.steps = steps; }
        public Map<String, Object> getMetadata() { return metadata; }
        public void setMetadata(Map<String, Object> metadata) { this.metadata = metadata; }
        public String getParseMethod() { return parseMethod; }
        public void setParseMethod(String parseMethod) { this.parseMethod = parseMethod; }
    }

    /** spec §8.2 只读查询, 无副作用 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }
}
