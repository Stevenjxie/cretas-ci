package com.cretas.aims.ai.tool.impl.report;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.dto.report.CostVarianceReportDTO;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.ReportService;
import org.springframework.beans.BeanUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Cost Variance Report Tool
 *
 * Provides cost variance analysis reports including BOM theoretical cost vs actual cost comparison,
 * variance analysis, and cost anomaly detection.
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-14
 */
@Slf4j
@Component
public class ReportCostVarianceTool extends AbstractBusinessTool {

    /**
     * 成本差异报表按批次创建日期取批次 (含未完工), 成本查询 / 成本分析页按完工日只算已完成批次;
     * 同一期间两个数会不同, 回复里写明口径, ⛔ 不让用户看到两个对不上的「批次数」(演示题 Q14 vs Q07, 2026-11-17)。
     */
    static final String CREATED_DATE_BASIS = "（口径：按批次创建日期统计，含未完工批次；与「成本查询」按完工日只算已完成批次的口径不同，两个数不能直接对比。）";

    @Autowired
    private ReportService reportService;

    @Autowired
    private PriceMaskResolver priceMaskResolver;

    @Autowired(required = false)
    private com.cretas.aims.repository.ProductTypeRepository productTypeRepository;

    /** 工艺保密: 文案直接进模型上下文, 含保密产品的全厂总成本不写进文案 (Steve 10-28)。 */
    @Autowired
    private com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope llmCostScope =
            com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.standalone();

    @Override
    public String getToolName() {
        return "report_cost_variance";
    }

    @Override
    public String getDescription() {
        return "获取成本差异分析报表：标准成本 = 计划锁定配方的标准用量 × 开计划时物料单价快照，" +
                "与实际成本对比，差异拆成价格差、用量差、替代料差、人工差；缺单价或缺快照的项说无法比较。" +
                "适用场景：成本控制、BOM优化、降本增效分析。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");

        Map<String, Object> properties = new HashMap<>();

        // period: 时间周期（可选）
        Map<String, Object> period = new HashMap<>();
        period.put("type", "string");
        period.put("description", "时间周期：today(今日), week(本周), month(本月), quarter(本季度), year(本年)");
        period.put("enum", Arrays.asList("today", "week", "month", "quarter", "year"));
        period.put("default", "month");
        properties.put("period", period);

        // startDate: 开始日期（可选）
        Map<String, Object> startDate = new HashMap<>();
        startDate.put("type", "string");
        startDate.put("description", "开始日期，格式: yyyy-MM-dd");
        startDate.put("format", "date");
        properties.put("startDate", startDate);

        // endDate: 结束日期（可选）
        Map<String, Object> endDate = new HashMap<>();
        endDate.put("type", "string");
        endDate.put("description", "结束日期，格式: yyyy-MM-dd");
        endDate.put("format", "date");
        properties.put("endDate", endDate);

        // productTypeId: 产品类型ID（可选）
        Map<String, Object> productTypeId = new HashMap<>();
        productTypeId.put("type", "string");
        productTypeId.put("description", "产品类型ID，筛选特定产品的成本差异数据");
        properties.put("productTypeId", productTypeId);

        // productName: 产品名（可选）, 本厂在用产品里解析成 productTypeId
        Map<String, Object> productName = new HashMap<>();
        productName.put("type", "string");
        productName.put("description", "产品名（可选）；按本厂在用产品名完整匹配，没找到如实说明，不合计多个产品");
        properties.put("productName", productName);

        // varianceThreshold: 差异阈值百分比（可选）
        Map<String, Object> varianceThreshold = new HashMap<>();
        varianceThreshold.put("type", "number");
        varianceThreshold.put("description", "差异阈值百分比，只显示差异超过此阈值的数据（例如: 5 表示只显示差异超过5%的）");
        properties.put("varianceThreshold", varianceThreshold);

        schema.put("properties", properties);
        schema.put("required", Collections.emptyList());

        return ReportToolSchemas.withOptionalExtraction(schema);
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.emptyList();
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) throws Exception {
        log.info("执行成本差异报表查询 - 工厂ID: {}, 参数: {}", factoryId, params);

        // 解析时间参数
        String period = getString(params, "period", "month");
        String startDateStr = getString(params, "startDate");
        String endDateStr = getString(params, "endDate");
        String productTypeId = getString(params, "productTypeId");
        String rawProductName = getString(params, "productName");
        // 本厂在用产品目录本次请求只查一次 (口径表 B 规则 3): ID 校验和产品名解析共用
        java.util.List<com.cretas.aims.entity.ProductType> catalog = productTypeRepository == null ? null
                : java.util.Objects.requireNonNullElse(productTypeRepository.findByFactoryIdAndIsActiveTrue(factoryId), java.util.List.of());
        String productNote = null;   // 回复开头写明按哪个产品 / 全厂统计
        // 产品 ID 可能是大模型从原话里抽出来的 (可选参数抽取): 必须是本厂目录里真实存在的 ID; 不是 (比如把产品名填进了 ID) 就当产品名再解析
        if (productTypeId != null && catalog != null) {
            final String candidateId = productTypeId;
            boolean inCatalog = catalog.stream().anyMatch(t -> candidateId.equals(t.getId()));
            if (inCatalog) {
                productNote = catalog.stream().filter(pt -> candidateId.equals(pt.getId())).findFirst()
                        .map(pt -> "按产品「" + pt.getName() + "」统计：").orElse(null);
            }
            if (!inCatalog) {
                if (rawProductName == null || rawProductName.isBlank()) rawProductName = productTypeId;
                productTypeId = null;
            }
        }
        if (productTypeId == null && catalog != null) {
            ReportToolSchemas.ProductResolution product = ReportToolSchemas.resolveProduct(catalog, rawProductName);
            String msg = product.refusalMessage("给出成本差异", true);
            productNote = product.leadIn(true);
            if (msg != null) {
                Map<String, Object> none = new LinkedHashMap<>();
                none.put("productFilter", product.label());
                none.put("candidates", product.candidateNames());
                return buildSimpleResult(msg, none);
            }
            if (product.scope() == ReportToolSchemas.ProductScope.MATCHED) {
                productTypeId = product.products().get(0).getId();
            }
        }
        // 差异阈值: 只接受 (0, 1000] 的数值; 抽参给的其它值 (0、负数、文字) 忽略, 不悄悄过滤掉产品
        Double varianceThreshold = params.get("varianceThreshold") instanceof Number n
                && n.doubleValue() > 0 && n.doubleValue() <= 1000
                ? Double.valueOf(n.doubleValue())
                : null;

        // 计算日期范围
        LocalDate endDate = LocalDate.now();
        LocalDate startDate;

        if (startDateStr != null && endDateStr != null) {
            // 使用用户指定的日期范围
            startDate = LocalDate.parse(startDateStr);
            endDate = LocalDate.parse(endDateStr);
        } else {
            // 根据 period 计算日期范围
            startDate = calculateStartDate(period, endDate);
        }

        // 指定了产品时只读这个产品的批次 (⛔ 不取全厂再筛: 别的保密产品的批次被读到, 出口会把整份遮掉; 清点 A5)
        CostVarianceReportDTO costVarianceData = productTypeId != null
                ? reportService.getCostVarianceReport(factoryId, startDate, endDate, productTypeId)
                : reportService.getCostVarianceReport(factoryId, startDate, endDate);

        // 无权时先投影，也不按隐藏的差异率筛选，避免通过调整阈值推算比率。
        boolean hidden = costVarianceData.isAmountsHidden() || maskOperationalCost();
        if (hidden) {
            costVarianceData = costVarianceData.withoutAmounts();
            varianceThreshold = null;
        }
        // 如果指定了差异阈值，过滤异常产品
        if (varianceThreshold != null && costVarianceData.getProductVariances() != null) {
            double threshold = varianceThreshold;
            List<CostVarianceReportDTO.ProductCostVariance> filteredProducts = costVarianceData.getProductVariances().stream()
                    .filter(p -> p.getVarianceRate() != null &&
                                 Math.abs(p.getVarianceRate().doubleValue()) >= threshold)
                    .toList();
            CostVarianceReportDTO filtered = new CostVarianceReportDTO();
            BeanUtils.copyProperties(costVarianceData, filtered);
            filtered.setProductVariances(filteredProducts);
            costVarianceData = filtered;
        }

        // 构建返回结果
        Map<String, Object> result = new HashMap<>();
        result.put("reportType", "COST_VARIANCE");
        result.put("period", period);

        // 日期范围
        Map<String, String> dateRange = new HashMap<>();
        dateRange.put("startDate", startDate.format(DateTimeFormatter.ISO_DATE));
        dateRange.put("endDate", endDate.format(DateTimeFormatter.ISO_DATE));
        result.put("dateRange", dateRange);

        result.put("generatedAt", LocalDate.now().format(DateTimeFormatter.ISO_DATE));
        result.put("data", costVarianceData);
        // 投影后比率为空不代表没有可比计划。
        boolean comparable = hidden ? Boolean.TRUE.equals(costVarianceData.getComparable())
                : !Boolean.FALSE.equals(costVarianceData.getComparable()) && costVarianceData.getTotalVarianceRate() != null;
        result.put("comparable", comparable);
        if (hidden) {
            String language = RequestLocaleContext.currentLanguage();
            String note = "zh-CN".equals(language) ? "当前权限下不显示成本金额。"
                    : OutputMessages.render("ai-output", language, "statement.hidden", "",
                            OutputMessages.render("ai-output", language, "variance.title"));
            if (costVarianceData.getBatchCount() != null) {
                note += " " + OutputMessages.render("ai-output", language, "variance.batches",
                        startDate, endDate, costVarianceData.getBatchCount());
            }
            if (costVarianceData.getComparabilityReason() != null) {
                note += costVarianceData.getComparabilityReason();
            }
            if (costVarianceData.getProcessSecretNote() != null) note += costVarianceData.getProcessSecretNote();
            result.put("message", note);
        } else if (!comparable) {
            String why = costVarianceData.getComparabilityReason() == null
                    ? CostVarianceReportDTO.NO_INDEPENDENT_STANDARD_REASON : costVarianceData.getComparabilityReason();
            StringBuilder msg = new StringBuilder("成本差异无法比较：").append(why)
                    .append("。本期不给出差异金额与差异率。");
            if (costVarianceData.getTotalActualCost() != null) {
                // 工艺保密: 报表服务已按调用者只算他能看的批次并给出说明 (processSecretNote) —— 照写合计并带上说明;
                // 调用者对本厂某个保密产品无权、而数据没带说明 (未按调用者裁剪过, 例如旧缓存) 时不写这个总数 (fail-closed)。
                // 按产品查的报表不走缓存、每次按调用者现算, 没带说明就是这个产品的批次一个都没被隐藏 —— 照写它自己的合计
                if (totalWithheld(factoryId, productTypeId, costVarianceData)) {
                    msg.append("可提供的真实读数：").append(startDate).append(" ~ ").append(endDate)
                            .append(" 期间创建的批次 ").append(costVarianceData.getBatchCount()).append(" 个")
                            .append("；实际总成本含工艺保密产品，不提供给 AI。");
                } else {
                    msg.append("可提供的真实读数：").append(startDate).append(" ~ ").append(endDate)
                            .append(" 期间创建的批次 ").append(costVarianceData.getBatchCount())
                            .append(" 个，实际总成本 ¥").append(costVarianceData.getTotalActualCost().toPlainString())
                            .append("。").append(CREATED_DATE_BASIS);
                    if (costVarianceData.getProcessSecretNote() != null) msg.append(costVarianceData.getProcessSecretNote());
                }
            }
            result.put("message", msg.toString());
        } else {
            // 可比: 把口径与分项一起交给模型, ⛔ 不让它自己拆「材料/人工」比例
            StringBuilder sum = new StringBuilder(CostVarianceReportDTO.STANDARD_COST_BASIS).append("。")
                    .append(startDate).append(" ~ ").append(endDate)
                    .append(" 可比部分: 标准成本 ¥").append(plain(costVarianceData.getTotalBomCost()))
                    .append("，差异 ¥").append(plain(costVarianceData.getTotalVariance()))
                    .append(" (").append(plain(costVarianceData.getTotalVarianceRate())).append("%)")
                    .append("，其中价格差 ¥").append(plain(costVarianceData.getPriceVariance()))
                    .append("、用量差 ¥").append(plain(costVarianceData.getUsageVariance()))
                    .append("、替代料差 ¥").append(plain(costVarianceData.getSubstituteVariance()))
                    .append("、人工差 ¥").append(plain(costVarianceData.getLaborVariance()))
                    // 回料差 null 时不写数字 (⛔ 不写成「回料差 ¥0」), 由下面的回料摘要说清是没有回料还是算不出
                    .append(costVarianceData.getReworkVariance() == null ? ""
                            : "、回料差 ¥" + plain(costVarianceData.getReworkVariance())).append("。");
            if (costVarianceData.getReworkSummary() != null) {
                sum.append("回料: ").append(costVarianceData.getReworkSummary()).append("。");
            }
            if (costVarianceData.getComparabilityReason() != null) {
                sum.append(costVarianceData.getComparabilityReason()).append("。");
            }
            sum.append("回料差 = 从别的计划回投的回料按回料池单位成本加、本计划产出转给别人的回料按同一单价减 (配方不含回料时标准为 0); 本计划自产自用是内部转移不另计; 主料用量差算不出时回料差无法比较。");
            if (costVarianceData.getProcessSecretNote() != null) sum.append(costVarianceData.getProcessSecretNote());
            // 保密兜底命中 (调用者对保密产品无权、数据没带说明): summary 也只给口径和计划数, 不写任何金额 (与 message 一致)
            if (totalWithheld(factoryId, productTypeId, costVarianceData)) {
                sum = new StringBuilder(CostVarianceReportDTO.STANDARD_COST_BASIS).append("。")
                        .append(startDate).append(" ~ ").append(endDate)
                        // 计划数为 null 时不写「可比计划 null 个」(与 humanMessage 同口径)
                        .append(costVarianceData.getComparedPlanCount() == null ? ""
                                : " 可比计划 " + costVarianceData.getComparedPlanCount() + " 个")
                        .append("；成本金额含工艺保密产品，不提供给 AI。");
            }
            result.put("summary", sum.toString());
            result.put("message", humanMessage(costVarianceData, startDate, endDate,
                    totalWithheld(factoryId, productTypeId, costVarianceData)));
        }

        // 添加查询条件摘要
        Map<String, Object> queryConditions = new HashMap<>();
        queryConditions.put("period", period);
        queryConditions.put("startDate", startDate.format(DateTimeFormatter.ISO_DATE));
        queryConditions.put("endDate", endDate.format(DateTimeFormatter.ISO_DATE));
        if (productTypeId != null) queryConditions.put("productTypeId", productTypeId);
        if (varianceThreshold != null) queryConditions.put("varianceThreshold", varianceThreshold);
        result.put("queryConditions", queryConditions);

        log.info("成本差异报表查询完成 - 工厂ID: {}, 日期范围: {} ~ {}", factoryId, startDate, endDate);

        return ReportToolSchemas.withNote(result, productNote);
    }

    private boolean maskOperationalCost() {
        try {
            String authorization = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                    ? attrs.getRequest().getHeader("Authorization") : null;
            return priceMaskResolver == null || priceMaskResolver.shouldMaskOperationalCost(authorization);
        } catch (RuntimeException unavailable) {
            log.warn("Cost variance permission unavailable, masking costs");
            return true;
        }
    }

    /** 可比时给人看的话 (没有 message 键时通用格式化器会把字段打成 key: value 串, 2026-11-15 Q14)。 */
    /**
     * 工艺保密 fail-closed (不可比 / 可比两个分支共用): 调用者对本厂某个保密产品无权、而数据没带说明
     * (未按调用者裁剪过, 例如旧缓存) 时, 全厂实际总成本不写进文案。按产品查的报表不走缓存、每次按调用者现算,
     * 没带说明就是这个产品的批次一个都没被隐藏 —— 照写它自己的合计。
     */
    private boolean totalWithheld(String factoryId, String productTypeId, CostVarianceReportDTO d) {
        return productTypeId == null && !llmCostScope.forCurrentCaller(factoryId).isEmpty()
                && d.getProcessSecretNote() == null;
    }

    static String humanMessage(CostVarianceReportDTO d, LocalDate start, LocalDate end, boolean totalWithheld) {
        int compared = d.getComparedPlanCount() == null ? 0 : d.getComparedPlanCount();
        int incomparable = d.getIncomparablePlanCount() == null ? 0 : d.getIncomparablePlanCount();
        StringBuilder sb = new StringBuilder();
        sb.append(start).append(" 至 ").append(end).append("：共 ").append(compared + incomparable)
                .append(" 个生产计划，").append(compared).append(" 个能和标准成本比较");
        if (incomparable > 0) {
            sb.append("，").append(incomparable).append(" 个无法比较（常见原因：开计划时没有标准成本快照、快照缺物料单价、还没产出）");
        }
        sb.append("。\n");
        if (totalWithheld) {
            // 同「不可比」分支: 数据没带保密说明而调用者对保密产品无权 → 金额不写进文案 (fail-closed)
            return sb.append("成本金额含工艺保密产品，不提供给 AI。").toString();
        }
        sb.append("可比部分：标准成本 ¥").append(plain(d.getTotalBomCost()))
                .append("，实际成本 ¥").append(plain(d.getComparedActualCost()))
                .append("，差额 ¥").append(plain(d.getTotalVariance()))
                .append("（").append(plain(d.getTotalVarianceRate())).append("%）。");
        if (d.getPriceVariance() != null) {
            sb.append("其中价格差 ¥").append(plain(d.getPriceVariance()))
                    .append("、用量差 ¥").append(plain(d.getUsageVariance()))
                    .append("、替代料差 ¥").append(plain(d.getSubstituteVariance()));
            if (d.getLaborVariance() != null) sb.append("、人工差 ¥").append(plain(d.getLaborVariance()));
            sb.append("。");
        }
        if (d.getTotalActualCost() != null && incomparable > 0 && !totalWithheld) {
            sb.append("\n注意：期间全部批次的实际总成本是 ¥").append(plain(d.getTotalActualCost()))
                    .append("，包含上面无法比较的计划，不能拿它和可比部分的标准成本相减。");
        }
        if (d.getAnomalyProducts() != null && !d.getAnomalyProducts().isEmpty()) {
            List<String> names = new ArrayList<>();
            d.getAnomalyProducts().stream()
                    .sorted(Comparator.comparing((CostVarianceReportDTO.ProductCostVariance p) -> p.getVarianceRate().abs()).reversed())
                    .limit(3)
                    .forEach(p -> names.add(p.getProductName() + "（" + plain(p.getVarianceRate()) + "%）"));
            sb.append("\n差异率超过 5% 的产品共 ").append(d.getAnomalyProducts().size()).append(" 个，最大的：")
                    .append(String.join("、", names)).append("。");
        }
        if (d.getProcessSecretNote() != null) sb.append(d.getProcessSecretNote());
        return sb.toString();
    }

    private static String plain(java.math.BigDecimal value) {
        return value == null ? "无法比较" : value.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    /**
     * 根据周期计算开始日期
     */
    private LocalDate calculateStartDate(String period, LocalDate endDate) {
        switch (period.toLowerCase()) {
            case "today":
                return endDate;
            case "week":
                return endDate.minusDays(endDate.getDayOfWeek().getValue() - 1);
            case "month":
                return endDate.withDayOfMonth(1);
            case "quarter":
                int quarterStartMonth = ((endDate.getMonthValue() - 1) / 3) * 3 + 1;
                return endDate.withMonth(quarterStartMonth).withDayOfMonth(1);
            case "year":
                return endDate.withDayOfYear(1);
            default:
                return endDate.withDayOfMonth(1); // 默认本月
        }
    }

    @Override
    protected String getParameterQuestion(String paramName) {
        Map<String, String> questions = Map.of(
            "period", "请问您想查看哪个时间段的成本差异数据？可选：今日、本周、本月、本季度、本年。",
            "startDate", "请问报表的开始日期是？（格式：yyyy-MM-dd）",
            "endDate", "请问报表的结束日期是？（格式：yyyy-MM-dd）",
            "productTypeId", "请问要查看哪个产品的成本差异？如需全部产品可不指定。",
            "varianceThreshold", "请问要筛选差异超过多少百分比的数据？（例如输入5表示只显示差异超过5%的）"
        );
        return questions.get(paramName);
    }

    @Override
    protected String getParameterDisplayName(String paramName) {
        Map<String, String> displayNames = Map.of(
            "period", "时间周期",
            "startDate", "开始日期",
            "endDate", "结束日期",
            "productTypeId", "产品类型ID",
            "varianceThreshold", "差异阈值"
        );
        return displayNames.getOrDefault(paramName, paramName);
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
        return java.util.Set.of("finance:read", "finance:read_write", "procurement:price:view");
    }
}
