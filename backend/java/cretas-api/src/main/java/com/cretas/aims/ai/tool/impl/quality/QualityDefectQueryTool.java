package com.cretas.aims.ai.tool.impl.quality;

import com.cretas.aims.ai.tool.StatusFilter;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.BlacklakeSourceAnswer;
import com.cretas.aims.ai.tool.TimeRangeFilter;
import com.cretas.aims.client.BlacklakeMetricClient;
import com.cretas.aims.service.integration.ExternalIntegrationService;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.QualityDefect;
import com.cretas.aims.entity.enums.DefectStatus;
import com.cretas.aims.entity.enums.DefectType;
import com.cretas.aims.service.QualityDefectService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Sprint4-H Q-PROCESS-1: 查询质检不良 AI Tool.
 */
@Slf4j
@Component
public class QualityDefectQueryTool extends AbstractBusinessTool {

    @Autowired
    @Lazy
    private QualityDefectService qualityDefectService;

    @Autowired(required = false)
    private ExternalIntegrationService externalIntegrationService;

    @Autowired(required = false)
    private BlacklakeMetricClient blacklakeMetricClient;

    /** 黑湖来源工厂没说时间时的默认窗口 (含今天 7 天), 回答里写明起止日。 */
    static final int BLACKLAKE_DEFAULT_DAYS = 7;

    @Override
    public String getToolName() {
        return "quality_defect_query";
    }

    @Override
    public String getDescription() {
        return "查询工序质检不良记录列表。支持按状态(OPEN/IN_PROGRESS/CLOSED)、缺陷类型、" +
                "关联质检ID过滤，分页返回。适用场景：查看待处理不良、统计不良趋势、" +
                "按类型筛选历史不良。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("status", StatusFilter.property("状态过滤 (可选)", StatusFilter.wordsOf(DefectStatus.class, DefectStatus::getDisplayName, java.util.Map.of(
                DefectStatus.OPEN, List.of("未处理", "未关闭"),
                DefectStatus.CLOSED, List.of("已关闭", "已处理")))));
        properties.put("defectType", Map.of(
                "type", "string", "description", "缺陷类型过滤 (可选)",
                "enum", Arrays.asList("APPEARANCE", "WEIGHT", "COMPOSITION", "MICROBIAL",
                        "PACKAGING", "FOREIGN_OBJECT", "SENSORY", "SHELF_LIFE", "OTHER")));
        properties.put("qualityInspectionId", Map.of(
                "type", "string", "description", "关联质检记录 ID 过滤 (可选)"));
        properties.put("materialId", Map.of(
                "type", "string", "description", "物料 ID 过滤 (可选)"));
        properties.put("page", Map.of("type", "integer", "description", "页码, 默认 1", "minimum", 1));
        properties.put("size", Map.of("type", "integer", "description", "每页, 默认 20, 最大 200"));

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", Collections.emptyList());
        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.emptyList();
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params,
                                             Map<String, Object> context) throws Exception {
        DefectStatus status = parseEnum(getString(params, "status"), DefectStatus.class);
        DefectType defectType = parseEnum(getString(params, "defectType"), DefectType.class);
        String inspectionId = getString(params, "qualityInspectionId");
        String materialId = getString(params, "materialId");
        Integer page = getInteger(params, "page", 1);
        Integer size = getInteger(params, "size", 20);

        // B476: 黑湖来源工厂的不良在黑湖报工里 (各工序不良数量, 只列非零), 本系统不良单表没有它
        LocalDate[] window = blacklakeWindow(params);
        Map<String, Object> blacklake = BlacklakeSourceAnswer.answerIfBlacklake(externalIntegrationService,
                blacklakeMetricClient, factoryId, "defects", null, window[0], window[1], "不良");
        if (blacklake != null) {
            if (status != null || defectType != null || inspectionId != null || materialId != null) {
                // 黑湖报工没有处理状态/缺陷类型/质检单/物料这几个维度, 说出来, ⛔ 不静默丢掉
                String note = "（黑湖报工不区分处理状态、缺陷类型、质检单和物料，以下是全部不良。）";
                blacklake.put(BlacklakeSourceAnswer.KEY, note + blacklake.get(BlacklakeSourceAnswer.KEY));
            }
            return blacklake;
        }

        PageResponse<QualityDefect> pageResult = qualityDefectService.listDefects(
                factoryId, status, defectType, inspectionId, materialId,
                null, null, page, size);

        List<Map<String, Object>> rows = pageResult.getContent().stream()
                .map(this::toRow).collect(Collectors.toList());

        Map<String, Object> result = new HashMap<>();
        result.put("total", pageResult.getTotalElements());
        result.put("page", pageResult.getPage());
        result.put("size", pageResult.getSize());
        result.put("totalPages", pageResult.getTotalPages());
        result.put("rows", rows);
        result.put("message", String.format("共 %d 条不良记录, 当前第 %d 页",
                pageResult.getTotalElements(), pageResult.getPage()));
        return result;
    }

    /** 句子里的时间 (预处理放在 {@link TimeRangeFilter#SAID}, 形如 from~to); 没说时 = 含今天 7 天。 */
    private LocalDate[] blacklakeWindow(Map<String, Object> params) {
        if (params != null && params.get(TimeRangeFilter.SAID) instanceof String said) {
            String[] range = said.split("~", 2);
            if (range.length == 2) {
                LocalDate from = TimeRangeFilter.parseDate(range[0], "startDate");
                LocalDate to = TimeRangeFilter.parseDate(range[1], "endDate");
                if (from != null && to != null && !from.isAfter(to)) return new LocalDate[]{from, to};
            }
        }
        LocalDate today = today();
        return new LocalDate[]{today.minusDays(BLACKLAKE_DEFAULT_DAYS - 1), today};
    }

    protected LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai"));
    }

    private Map<String, Object> toRow(QualityDefect d) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", d.getId());
        m.put("qualityInspectionId", d.getQualityInspectionId());
        m.put("materialId", d.getMaterialId());
        m.put("defectType", d.getDefectType() != null ? d.getDefectType().name() : null);
        m.put("defectTypeDisplay", d.getDefectType() != null ? d.getDefectType().getDisplayName() : null);
        m.put("quantity", d.getQuantity());
        m.put("status", d.getStatus() != null ? d.getStatus().name() : null);
        m.put("statusDisplay", d.getStatus() != null ? d.getStatus().getDisplayName() : null);
        m.put("cause", d.getCause());
        m.put("handlingAction", d.getHandlingAction());
        m.put("closedAt", d.getClosedAt());
        m.put("createdAt", d.getCreatedAt());
        return m;
    }

    private <E extends Enum<E>> E parseEnum(String s, Class<E> cls) {
        if (s == null || s.trim().isEmpty()) return null;
        try {
            return Enum.valueOf(cls, s.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Override
    public boolean requiresPermission() {
        return true;
    }

    @Override
    public boolean hasPermission(String userRole) {
        return userRole != null && !userRole.isEmpty();
    }

    /** spec §8.2 只读查询, 无副作用 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }

    /**
     * S6 gated-data rule (2026-10-29): the AI / Skill path admits exactly who the direct API admits
     * for the same data; pinned by GatedDataToolAiPathPermissionTest.
     */
    @Override
    public java.util.Set<String> getRequiredPermissions() {
        return java.util.Set.of("quality:read", "quality:read_write");
    }
}
