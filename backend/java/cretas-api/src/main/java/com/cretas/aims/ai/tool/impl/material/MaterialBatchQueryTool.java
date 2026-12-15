package com.cretas.aims.ai.tool.impl.material;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.NamedReadQuery;
import com.cretas.aims.ai.tool.SameNameMatches;
import com.cretas.aims.config.NamedReadPhrases;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.material.MaterialBatchDTO;
import com.cretas.aims.dto.material.MaterialBatchListFilter;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.entity.EntityKind;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * 原料批次查询工具
 *
 * 提供原料批次的分页查询功能，支持按批次号、原料类型、状态等条件筛选。
 * 作为查询类Tool，无必需参数，所有参数均为可选。
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-07
 */
@Slf4j
@Component
public class MaterialBatchQueryTool extends AbstractBusinessTool {

    @Autowired
    private MaterialBatchService materialBatchService;

    @Autowired
    private FactoryEntityResolver entityResolver;

    @Override
    public String getToolName() {
        return "material_batch_query";
    }

    @Override
    public String getDescription() {
        return "查询原料批次列表。支持按批次号、原料类型ID、状态进行筛选，支持分页。" +
                "适用场景：查看库存批次、查找特定批次、查询某类原料的所有批次。";
    }

    @Override
    public ActionType getActionType() {
        return ActionType.READ;
    }

    @Override
    public RiskLevel getRiskLevel() {
        return RiskLevel.LOW;
    }

    @Override
    public boolean supportsPreview() {
        return false;
    }

    @Override
    public boolean requiresPermission() {
        return true;
    }

    @Override
    public boolean hasPermission(String userRole) {
        return false;
    }

    @Override
    public Set<String> getRequiredPermissions() {
        return Set.of(
                "warehouse:read",
                "warehouse:read_write",
                "inventory:read",
                "inventory:read_write");
    }

    @Override
    public String getVersion() {
        return "1.0.0";
    }

    @Override
    public Set<String> getDomainTags() {
        return Set.of("material");
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("x-llm-extract-optional", true);

        Map<String, Object> properties = new HashMap<>();

        properties.put("queryScope", Map.of("type", "string", "enum", List.of("ALL", "FILTERED"),
                "description", "ALL only when the user explicitly asks for all or gives no condition; otherwise FILTERED"));

        // batchNumber: 批次号（可选）
        Map<String, Object> batchNumber = new HashMap<>();
        batchNumber.put("type", "string");
        batchNumber.put("description", "仅填写用户指定的实际批次号，支持模糊查询；原料名称即使包含编码也应填写 materialName，不要填在这里");
        properties.put("batchNumber", batchNumber);

        // materialTypeId: 原料类型ID（可选）
        Map<String, Object> materialTypeId = new HashMap<>();
        materialTypeId.put("type", "string");
        materialTypeId.put("description", "原料类型ID，精确匹配");
        properties.put("materialTypeId", materialTypeId);

        // materialName: 用户说的原料名 (2026-11-17 F006「现在牛前腱还有多少库存？」没按物料过滤, 回了全部 84 条)
        Map<String, Object> materialName = new HashMap<>();
        materialName.put("type", "string");
        materialName.put("description", "原料名称（包括含编码或连字符的完整原料名；用户说了哪种原料就填它，不要当作批次号；按本厂原料主数据解析后筛选）");
        properties.put("materialName", materialName);

        // status: 状态（可选）
        // 状态词表 (含「即将过期」等要换个问法的说法): 对话里说的状态由 AbstractBusinessTool 统一认 (StatusFilter)
        // enum 取自批次状态枚举本身: 以前手写的列表里有不存在的状态、又漏了 DEPLETED。
        properties.put("status", MaterialBatchStatusPhrase.property());

        // page: 页码（可选，默认1）
        Map<String, Object> page = new HashMap<>();
        page.put("type", "integer");
        page.put("description", "页码，从1开始");
        page.put("default", 1);
        page.put("minimum", 1);
        properties.put("page", page);

        // size: 每页数量（可选，默认10）
        Map<String, Object> size = new HashMap<>();
        size.put("type", "integer");
        size.put("description", "每页记录数");
        size.put("default", 10);
        size.put("minimum", 1);
        size.put("maximum", 100);
        properties.put("size", size);

        // startDate: 入库日期开始（可选，格式 YYYY-MM-DD）
        Map<String, Object> startDate = new HashMap<>();
        startDate.put("type", "string");
        startDate.put("format", "date");
        startDate.put("description", "入库日期开始（含），格式：YYYY-MM-DD");
        properties.put("startDate", startDate);

        // endDate: 入库日期结束（可选，格式 YYYY-MM-DD）
        Map<String, Object> endDate = new HashMap<>();
        endDate.put("type", "string");
        endDate.put("format", "date");
        endDate.put("description", "入库日期结束（含），格式：YYYY-MM-DD");
        properties.put("endDate", endDate);

        schema.put("properties", properties);

        // 查询类Tool无必需参数
        schema.put("required", Collections.emptyList());

        return schema;
    }

    /**
     * 查询类Tool无必需参数
     */
    @Override
    protected List<String> getRequiredParameters() {
        return Collections.emptyList();
    }

    public boolean matchesArchiveTarget(String factoryId, String name) {
        return !entityResolver.materialReadCatalog(factoryId).resolveExact(name).matches().isEmpty();
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) throws Exception {
        log.info("执行原料批次查询 - 工厂ID: {}, 参数: {}", factoryId, params);

        String input = context.get("request") instanceof IntentExecuteRequest request
                ? request.getUserInput() : getString(params, "originalUserInput", getString(params, "userInput"));
        // 解析分页参数
        Integer page = getInteger(params, "page", 1);
        Integer size = getInteger(params, "size", 10);

        // 解析筛选参数
        String batchNumber = getString(params, "batchNumber");
        String materialTypeId = getString(params, "materialTypeId");
        String materialName = getString(params, "materialName");
        boolean explicitTypeAndName = materialTypeId != null && !materialTypeId.isBlank()
                && materialName != null && !materialName.isBlank();
        String status = getString(params, "status");
        FactoryEntityResolver.Resolution named = null;
        if (materialTypeId == null || materialTypeId.isBlank()) {
            if (materialName != null && !materialName.isBlank()) {
                named = entityResolver.resolve(factoryId, EntityKind.MATERIAL, materialName);
            } else if (input != null && !input.isBlank()) {
                var query = NamedReadQuery.resolve(input, NamedReadPhrases.Domain.MATERIAL,
                        entityResolver.materialReadCatalog(factoryId));
                if (query.targets().size() > 1) {
                    return SameNameMatches.archiveNameRequired("物料");
                }
                if (!query.targets().isEmpty()) {
                    named = query.targets().get(0);
                    if (query.archive() && named.status() != FactoryEntityResolver.Status.MULTIPLE) {
                        return SameNameMatches.archiveResult("物料", named, matchesOf(named));
                    }
                    materialName = named.query();
                }
            }
        }
        if (named != null) {
            if (named.status() == FactoryEntityResolver.Status.UNIQUE) {
                materialTypeId = named.unique().orElseThrow().id();
            } else if (named.status() == FactoryEntityResolver.Status.MULTIPLE) {
                Map<String, Object> result = new LinkedHashMap<>();
                if (!SameNameMatches.annotateSuggestions(result, "原料", named)) {
                    SameNameMatches.annotate(result, "原料", named, matchesOf(named));
                }
                result.put("data", Map.of("materialName", named.query(), "matchCount", named.matches().size(),
                        "suggestionCount", named.suggestions().size()));
                String clarification = SameNameMatches.reply(result) + "\n请选一个原料。";
                @SuppressWarnings("unchecked")
                Map<String, Object> marker = (Map<String, Object>) result.get(SameNameMatches.KEY);
                marker.put("clarification", clarification);
                result.put("message", clarification);
                return result;
            }
        }
        // ERP-S6-10: 对话里说的状态 (「已用完」) 已由 AbstractBusinessTool 按 status 词表认成代码放进 params;
        // 说了却认不出的在那里就 400 了, 不会静默变成「不限状态」。
        String startDateStr = getString(params, "startDate");
        String endDateStr = getString(params, "endDate");

        // 解析日期参数
        LocalDate startDate = parseDate(startDateStr);
        LocalDate endDate = parseDate(endDateStr);
        if ("FILTERED".equals(params.get("queryScope"))
                && (materialName == null || materialName.isBlank())
                && (materialTypeId == null || materialTypeId.isBlank())
                && (batchNumber == null || batchNumber.isBlank())
                && (status == null || status.isBlank()) && startDate == null && endDate == null) {
            throw new com.cretas.aims.exception.BusinessException(400, "查询条件无法识别，请重新描述条件。");
        }
        if (startDate != null || endDate != null) {
            log.info("日期过滤条件: {} ~ {}", startDate, endDate);
        }

        // 构建分页请求
        PageRequest pageRequest = new PageRequest();
        pageRequest.setPage(page);
        pageRequest.setSize(size);

        // 设置筛选条件
        if (batchNumber != null && !batchNumber.trim().isEmpty()) {
            pageRequest.setKeyword(batchNumber);
        } else if (materialName != null && !materialName.isBlank() && (materialTypeId == null || explicitTypeAndName)) {
            pageRequest.setKeyword(materialName);
        }
        if (status != null && !status.trim().isEmpty()) {
            pageRequest.setStatus(status);
        }

        // 调用服务获取数据
        // 原料类型 / 入库日期与状态一样交给数据库在分页之前过滤 (ERP-S6-02):
        // 以前是查回一页再在这一页里筛, 匹配项在第 2 页以后就读成「没有」, 总数也是错的。
        PageResponse<MaterialBatchDTO> pageResponse = materialBatchService.getMaterialBatchList(
                factoryId, pageRequest, new MaterialBatchListFilter(
                        materialTypeId != null && !materialTypeId.trim().isEmpty() ? materialTypeId.trim() : null,
                        startDate, endDate,
                        batchNumber != null && !batchNumber.isBlank() && materialName != null
                                && !materialName.isBlank() && (materialTypeId == null || explicitTypeAndName) ? materialName : null));
        if (pageResponse == null) {
            // ⛔ 不当成「0 条」: 服务没给出分页结果就是没查到, 明确报错而不是空列表或 NPE
            throw new IllegalStateException("原料批次查询没有返回分页结果 (factoryId=" + factoryId + ")");
        }

        List<MaterialBatchDTO> content = pageResponse.getContent();

        // 构建返回结果
        Map<String, Object> result = buildPageResult(content != null ? content : Collections.emptyList(), pageResponse);

        // 添加查询条件摘要
        Map<String, Object> queryConditions = new HashMap<>();
        if (batchNumber != null) queryConditions.put("batchNumber", batchNumber);
        if (materialTypeId != null && (materialName == null || explicitTypeAndName)) queryConditions.put("materialTypeId", materialTypeId);
        if (materialName != null) queryConditions.put("materialName", materialName);
        if (status != null) queryConditions.put("status", status);
        if (startDate != null) queryConditions.put("startDate", startDate.toString());
        if (endDate != null) queryConditions.put("endDate", endDate.toString());
        result.put("queryConditions", queryConditions);
        // totalElements 用数据库给的真实总数 (buildPageResult 已写入); ⛔ 不再改成「本页条数」
        // STOCK-REMAINING-TOTAL-1215: 点名了一种原料 ⇒ 另给它不限入库日期的当前剩余合计。
        // 12-15 线上「这个月牛肉还剩多少」: 句子里的「这个月」被当成入库日期窗口, 回「没有找到…批次（0 条）」, 读起来像没货。
        // 批次列表照旧按窗口筛; 合计不看入库日期, 其余条件 (本厂 / 原料 / 状态) 与列表同一个查询。
        if (named != null && named.status() == FactoryEntityResolver.Status.UNIQUE
                && materialTypeId != null && !materialTypeId.isBlank()) {
            // 列表这一次查询本身就是「这种原料、不限日期、没有别的关键字、一页装完」时, 合计直接用它, 不再查第二次。
            boolean sameScope = startDate == null && endDate == null && pageRequest.getKeyword() == null
                    && (batchNumber == null || batchNumber.isBlank()) && page == 1
                    && content != null && pageResponse.getTotalElements() != null
                    && pageResponse.getTotalElements() <= content.size();
            result.put(CURRENT_REMAINING, currentRemaining(factoryId, materialTypeId.trim(), status,
                    sameScope ? pageResponse : null));
        }

        log.info("原料批次查询完成 - 总记录数: {}, 当前页: {}",
                pageResponse.getTotalElements(), page);

        return result;
    }

    /** 结果键: 点名原料不限入库日期的当前剩余合计 {byUnit: [{unit, quantity}], batchCount, complete}。 */
    public static final String CURRENT_REMAINING = "currentRemainingTotal";
    private static final int REMAINING_PAGE_SIZE = 100;
    private static final int REMAINING_MAX_PAGES = 100;

    /**
     * 逐页读完这一种原料的全部批次 (与列表同一个服务方法, 只是不带入库日期), 按单位分别合计账面数量。
     * 有批次没有账面数量、或页数超过上限 ⇒ complete=false (回复如实说算不出), ⛔ 不给半个合计。
     */
    private Map<String, Object> currentRemaining(String factoryId, String materialTypeId, String status,
                                                 PageResponse<MaterialBatchDTO> alreadyRead) {
        // 没说状态 ⇒ 合计只算「可用」(与 MaterialBatchDTO#getAvailableQuantityReason 同一个判断); 其余状态各自单列, 不并入也不藏。
        // 说了状态 ⇒ 查询本身已按该状态筛过, 全部算进合计。
        boolean usableOnly = status == null || status.trim().isEmpty();
        Bucket total = new Bucket();
        Map<String, Bucket> others = new LinkedHashMap<>();
        boolean complete = true;
        for (int page = 1; ; page++) {
            if (page > REMAINING_MAX_PAGES) {
                complete = false;
                break;
            }
            PageRequest request = new PageRequest();
            request.setPage(page);
            request.setSize(REMAINING_PAGE_SIZE);
            if (status != null && !status.trim().isEmpty()) request.setStatus(status);
            PageResponse<MaterialBatchDTO> response = alreadyRead != null ? alreadyRead
                    : materialBatchService.getMaterialBatchList(
                            factoryId, request, new MaterialBatchListFilter(materialTypeId, null, null));
            if (response == null) {
                throw new IllegalStateException("原料批次查询没有返回分页结果 (factoryId=" + factoryId + ")");
            }
            List<MaterialBatchDTO> rows = response.getContent() == null ? List.of() : response.getContent();
            for (MaterialBatchDTO row : rows) {
                String other = usableOnly ? notUsableLabel(row) : null;
                Bucket bucket = other == null ? total : others.computeIfAbsent(other, key -> new Bucket());
                bucket.batchCount++;
                if (row.getCurrentQuantity() == null) {
                    complete = false;
                    continue;
                }
                String unit = row.getQuantityUnit() != null && !row.getQuantityUnit().isBlank()
                        ? row.getQuantityUnit().trim() : row.getUnit() != null ? row.getUnit().trim() : "";
                bucket.byUnit.merge(unit, row.getCurrentQuantity(), java.math.BigDecimal::add);
            }
            Integer totalPages = response.getTotalPages();
            if (alreadyRead != null || rows.isEmpty()) break;
            if (totalPages == null) {
                // 不知道一共几页: 这一页没装满才能确定读完了; 装满了就不知道后面还有没有, 不给半个数
                if (rows.size() >= REMAINING_PAGE_SIZE) complete = false;
                break;
            }
            if (page >= totalPages) break;
        }
        Map<String, Object> remaining = new LinkedHashMap<>();
        remaining.put("byUnit", total.totals());
        remaining.put("batchCount", total.batchCount);
        remaining.put("complete", complete);
        remaining.put("usableOnly", usableOnly);
        List<Map<String, Object>> excluded = new ArrayList<>();
        others.forEach((label, bucket) -> {
            // 数量全为 0 的 (已用完等) 不占一行; 有量的一个都不藏
            if (bucket.byUnit.values().stream().anyMatch(quantity -> quantity.signum() != 0)) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("label", label);
                entry.put("byUnit", bucket.totals());
                entry.put("batchCount", bucket.batchCount);
                excluded.add(entry);
            }
        });
        remaining.put("excluded", excluded);
        return remaining;
    }

    /** 不计入「可用」合计的批次归到哪一类 (给人看的名字); 可用批次返回 null。 */
    private static String notUsableLabel(MaterialBatchDTO row) {
        if (row.getStatus() == null) return "状态未知";
        if (row.getStatus() != com.cretas.aims.entity.enums.MaterialBatchStatus.AVAILABLE) return row.getStatus().getDisplayName();
        return row.getAvailableQuantityReason() != null ? "客户自有" : null;
    }

    private static final class Bucket {
        final Map<String, java.math.BigDecimal> byUnit = new LinkedHashMap<>();
        long batchCount;

        List<Map<String, Object>> totals() {
            List<Map<String, Object>> totals = new ArrayList<>();
            byUnit.forEach((unit, quantity) -> totals.add(Map.of("unit", unit, "quantity", quantity)));
            return totals;
        }
    }

    private static List<SameNameMatches.Match> matchesOf(FactoryEntityResolver.Resolution resolution) {
        return resolution.matches().stream().map(candidate -> SameNameMatches.matchOf(candidate, null)).toList();
    }

    /**
     * 解析日期字符串
     *
     * @param dateStr 日期字符串 (YYYY-MM-DD)
     * @return LocalDate 或 null
     */
    private LocalDate parseDate(String dateStr) {
        if (dateStr == null || dateStr.trim().isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(dateStr.trim());
        } catch (DateTimeParseException e) {
            // ⛔ 不静默当成「不限日期」: 那会把一个按日期查的问题答成全部批次
            throw new com.cretas.aims.exception.BusinessException(400,
                    "无法识别的日期: " + dateStr.trim())
                    .withHint("日期请用 YYYY-MM-DD, 例如 2026-11-03");
        }
    }

    /** spec §8.2 只读查询, 无副作用 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }
}
