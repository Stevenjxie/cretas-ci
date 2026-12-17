package com.cretas.aims.service.report.impl;

import com.cretas.aims.dto.report.CostVarianceReportDTO;
import com.cretas.aims.dto.report.KpiMetricsDTO;
import com.cretas.aims.dto.report.OeeReportDTO;
import com.cretas.aims.dto.report.PlanCostVarianceDTO;
import com.cretas.aims.dto.report.ProductionByProductDTO;
import com.cretas.aims.entity.FactoryEquipment;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.repository.*;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.repository.ProductionLineRepository;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.service.AIAnalysisService;
import com.cretas.aims.ai.tool.OperationalCostVisibility;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.ProcessingService;
import com.cretas.aims.service.finance.FinanceReportText;
import com.cretas.aims.service.report.ProductionReportService;
import com.cretas.aims.service.report.ArApReportProjection;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.ProductionLine;
import java.util.Objects;

/**
 * 生产报表服务实现
 * 包含所有生产统计、基础报表、分析报表、Dashboard 委托及专项报表
 *
 * @author Cretas Team
 * @since 2026-03-28
 */
@Service
@RequiredArgsConstructor
public class ProductionReportServiceImpl implements ProductionReportService {

    private static final Logger log = LoggerFactory.getLogger(ProductionReportServiceImpl.class);

    private final ProductionPlanRepository productionPlanRepository;
    private final MaterialBatchRepository materialBatchRepository;
    private final UserRepository userRepository;
    private final EquipmentRepository equipmentRepository;
    private final SupplierRepository supplierRepository;
    private final CustomerRepository customerRepository;
    private final AIAnalysisService aiAnalysisService;
    private final ProcessingService processingService;
    private final ProductionBatchRepository productionBatchRepository;
    private final QualityInspectionRepository qualityInspectionRepository;
    private final ShipmentRecordRepository shipmentRecordRepository;
    private final TimeClockRecordRepository timeClockRecordRepository;
    private final ReworkRecordRepository reworkRecordRepository;
    private final SalesOrderRepository salesOrderRepository;
    private final ProductionLineRepository productionLineRepository;
    private final FactorySettingsRepository factorySettingsRepository;

    @org.springframework.beans.factory.annotation.Autowired
    private ArApReportProjection arApReportProjection;

    @org.springframework.beans.factory.annotation.Autowired
    private PriceMaskResolver priceMaskResolver;

    /** 食品 DAG 缺口 09: 逐计划的标准成本差异 (开计划时快照)。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.production.PlanCostVarianceService planCostVarianceService;

    /** 工艺保密: 发给 AI 的成本合计不含当前账号无权查看的保密产品 (Steve 10-29); 字段注入, 单测按构造器装配时用「没有保密产品」的默认实例。 */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope llmCostScope = com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.standalone();

    /**
     * 当前调用者能看的计划成本 (Steve 10-29: 无权的人看到的合计只算他能看的行, 不做「总数 − 保密」)。
     * 口径与 calculate*CostBetweenDates 一致: 结束时间在区间内; 分项为 SUM 语义 (无行 / 全空为 null),
     * 合计为 SUM(COALESCE(四项, 0)) 语义 (无行为 null)。{@code perDayBounds}: 与按天查询一致, 每天只算到 23:59:59。
     */
    /** 调用者对本厂保密产品都有完整查看权 (或本厂没有保密产品) 时返回 null —— 调用方沿用原查询, 行为不变。 */
    com.cretas.aims.service.processsecret.ProcessSecretPlanCosts visiblePlanCosts(String factoryId, LocalDateTime from, LocalDateTime to, boolean perDayBounds) {
        com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Excluded excluded = llmCostScope.forCurrentCaller(factoryId);
        if (excluded.isEmpty()) return null;
        // 读全厂计划不打标: 结果已按调用者只算他能看的计划
        return com.cretas.aims.service.processsecret.ProcessSecretReadTracker.untracked(() -> com.cretas.aims.service.processsecret.ProcessSecretPlanCosts.of(excluded,
                productionPlanRepository.findByFactoryId(factoryId), from, to, perDayBounds));
    }

    /** 区间总成本: 能看全 → 原查询; 否则可见计划逐行累加, 并在返回给调用方 (页面 / AI 工具) 的数据上注明。 */
    private BigDecimal totalCostFor(String factoryId, LocalDateTime from, LocalDateTime to, Map<String, Object> report) {
        com.cretas.aims.service.processsecret.ProcessSecretPlanCosts visible = visiblePlanCosts(factoryId, from, to, false);
        if (visible == null) return productionPlanRepository.calculateTotalCostBetweenDates(factoryId, from, to);
        markPartial(report, visible);
        return visible.total();
    }

    /** 「不含 N 个保密产品」写进返回数据 (多个区间取最大 N)。 */
    private static void markPartial(Map<String, Object> report, com.cretas.aims.service.processsecret.ProcessSecretPlanCosts visible) {
        if (report == null || visible == null || !visible.partial()) return;
        int n = Math.max(visible.excludedProducts(),
                report.get("excludedProtectedProductCount") instanceof Integer prior ? prior : 0);
        report.put("excludedProtectedProductCount", n);
        report.put("processSecretNote", com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.note(n));
    }

    private static BigDecimal nz(BigDecimal value) {
        return value != null ? value : BigDecimal.ZERO;
    }

    // ==================== 基础报表 ====================

    @Override
    public Map<String, Object> getProductionReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取生产报表: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);
        Map<String, Object> report = new HashMap<>();
        // 产量统计
        BigDecimal totalOutput = productionPlanRepository.calculateOutputBetweenDates(factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        report.put("totalOutput", totalOutput != null ? totalOutput : BigDecimal.ZERO);
        // 成本统计
        BigDecimal totalCost = totalCostFor(factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59), report);
        report.put("totalCost", totalCost != null ? totalCost : BigDecimal.ZERO);
        // 日产量趋势
        List<Map<String, Object>> dailyOutput = new ArrayList<>();
        LocalDate current = startDate;
        while (!current.isAfter(endDate)) {
            BigDecimal output = productionPlanRepository.calculateOutputBetweenDates(
                    factoryId, current.atStartOfDay(), current.atTime(23, 59, 59));
            Map<String, Object> daily = new HashMap<>();
            daily.put("date", current);
            daily.put("output", output != null ? output : BigDecimal.ZERO);
            dailyOutput.add(daily);
            current = current.plusDays(1);
        }
        report.put("dailyOutput", dailyOutput);
        return report;
    }

    @Override
    public Map<String, Object> getInventoryReport(String factoryId, LocalDate date) {
        log.info("获取库存报表: factoryId={}, date={}", factoryId, date);
        Map<String, Object> report = new HashMap<>();
        // 库存总览
        long totalBatches = materialBatchRepository.countByFactoryId(factoryId);
        BigDecimal totalValue = materialBatchRepository.calculateInventoryValue(factoryId);
        report.put("totalBatches", totalBatches);
        report.put("totalValue", totalValue != null ? totalValue : BigDecimal.ZERO);
        // 按状态统计
        Map<String, Long> statusDistribution = new HashMap<>();
        for (MaterialBatchStatus status : MaterialBatchStatus.values()) {
            long count = materialBatchRepository.countByFactoryIdAndStatus(factoryId, status);
            statusDistribution.put(status.name(), count);
        }
        report.put("statusDistribution", statusDistribution);
        // 按材料类型统计
        //
        // 🔴 2026-08-27: 这里原来是 `typeDistribution.put((String) row[0], …)` 直接塞。
        //    `sumQuantityByMaterialType` 按 `m.materialTypeId` 分组，而**半成品/WIP 批次
        //    的 materialTypeId 是 null**（它们用 productTypeId），于是这张 map 里出现一个
        //    null 键，整个接口在**序列化那一步**炸：
        //
        //      HttpMessageNotWritableException:
        //        Could not write JSON: Null key for a Map not allowed in JSON
        //
        //    生产实测（2026-08-27，`cretas_prod_db` 只读）：
        //      F006  AVAILABLE 批次 64 条，其中 14 条 materialTypeId 为 null —— 14 条**全部**
        //            有 productTypeId，即全是 WIP
        //      MOCK_REST / LIUSHANMEN  0 条
        //    ⇒ `GET /api/mobile/{factoryId}/reports/inventory` 恰好**只对真客户租户 F006
        //      返回 500**，其余租户看起来一切正常。实测拿 f006_admin 打这 22 个报表端点，
        //      21 个返回真数据，坏的就这一个。
        //
        // ⚠️ 同一张 map 还被 `ReportInventoryTool` / `ReportMrpCalculationTool`
        //    原样透传（`result.put("data", inventoryData)`），所以它们的产出一旦被
        //    序列化成 JSON 会撞同一处。
        //
        // ⛔ 修法不是「把 null 那行跳过就完了」—— 那会让 14 条批次的数量**静默消失**，
        //    报表加起来对不上。本方法的口径写着「按**原材料**类型统计」，WIP 本来就不属于
        //    这张表；但它的量必须**显式**记在另一个字段里，而不是被吞掉。
        List<Object[]> inventoryByType = materialBatchRepository.sumQuantityByMaterialType(factoryId);
        Map<String, BigDecimal> typeDistribution = new HashMap<>();
        BigDecimal quantityWithoutMaterialType = BigDecimal.ZERO;
        for (Object[] row : inventoryByType) {
            String materialTypeId = (String) row[0];
            BigDecimal quantity = row[1] == null ? BigDecimal.ZERO : (BigDecimal) row[1];
            if (materialTypeId == null) {
                // 半成品/WIP：没有原材料类型。⛔ 不塞 null 键（会炸），也⛔ 不丢掉这个量。
                quantityWithoutMaterialType = quantityWithoutMaterialType.add(quantity);
                continue;
            }
            typeDistribution.put(materialTypeId, quantity);
        }
        report.put("typeDistribution", typeDistribution);
        report.put("quantityWithoutMaterialType", quantityWithoutMaterialType);
        // 库存预警
        List<MaterialBatch> expiringBatches = materialBatchRepository.findExpiringBatches(
                factoryId, date.plusDays(7));
        List<MaterialBatch> expiredBatches = materialBatchRepository.findExpiredBatches(factoryId);
        report.put("expiringBatches", expiringBatches.size());
        report.put("expiredBatches", expiredBatches.size());
        List<Object> lowStockItems = materialBatchRepository.findLowStockMaterials(factoryId);
        report.put("lowStockItems", lowStockItems.size());
        return report;
    }

    @Override
    public Map<String, Object> getFinanceReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取财务报表: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);
        Map<String, Object> report = new HashMap<>();
        // 收入统计 - 从出货记录计算
        BigDecimal totalRevenue = shipmentRecordRepository.calculateTotalRevenue(factoryId, startDate, endDate);
        if (totalRevenue == null) totalRevenue = BigDecimal.ZERO;
        report.put("totalRevenue", totalRevenue);
        // 成本统计
        // 工艺保密: 无权调用者的成本只算他能看的计划 (生产成本口径, 不是已过账会计合计)
        com.cretas.aims.service.processsecret.ProcessSecretPlanCosts visibleCosts = visiblePlanCosts(factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59), false);
        markPartial(report, visibleCosts);
        BigDecimal materialCost = visibleCosts != null ? visibleCosts.material() : productionPlanRepository.calculateMaterialCostBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        BigDecimal laborCost = visibleCosts != null ? visibleCosts.labor() : productionPlanRepository.calculateLaborCostBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        BigDecimal equipmentCost = visibleCosts != null ? visibleCosts.equipment() : productionPlanRepository.calculateEquipmentCostBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        BigDecimal otherCost = visibleCosts != null ? visibleCosts.other() : productionPlanRepository.calculateOtherCostBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        BigDecimal totalCost = Stream.of(materialCost, laborCost, equipmentCost, otherCost)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        // 🔴 2026-08-29 真机走查: 屏上「¥0 总成本 / ¥0 材料 / ¥0 人工 / ¥0 制造费用」,
        //    而同屏「总产出 8 kg」、近 30 天有 46 个生产计划。查库:
        //      46 个计划, actual_/estimated_ x material_/labor_ 成本列**一个都没填**(全 null)
        //    ⇒ SUM 返 null -> 兜成 0 -> 屏上读成「生产不花钱」。
        //
        // ⚠️ 与营收区别开(这是本处唯一需要判断的地方):
        //      营收 SUM 为 null 是因为**一条出货记录都没有** -> 没卖就是没收入, ¥0 **正确**
        //      成本 SUM 为 null 却有 46 个计划          -> 成本**未知**, ⛔ 不是 ¥0
        //    ⇒ 判据: 窗口内有没有计划。没有计划 = 没生产 = 成本确实 0;
        //             有计划而成本列为空 = 没录 = 算不出来。
        // 成本按完工时间 (endTime) 落期, 所以「窗口内有没有计划」也要看完工的计划 (#1911 终审 P1):
        // 10 天前创建、昨天完工、成本没录 —— 只看创建时间会判成「没生产」, 把不知道的成本写成 ¥0。
        // 创建时间仍保留: 窗口内新建了计划也说明在生产, 成本空就是没录。
        long endedPlans = productionPlanRepository.countEndedBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        boolean hasPlansInWindow = endedPlans > 0 || productionPlanRepository.countByFactoryIdAndCreatedAtBetween(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59)) > 0;
        report.put("materialCost", costOrNull(materialCost, hasPlansInWindow));
        report.put("laborCost", costOrNull(laborCost, hasPlansInWindow));
        report.put("equipmentCost", costOrNull(equipmentCost, hasPlansInWindow));
        report.put("otherCost", costOrNull(otherCost, hasPlansInWindow));
        report.put("totalCost", (materialCost == null && laborCost == null
                && equipmentCost == null && otherCost == null && hasPlansInWindow) ? null : totalCost);
        // 完工计划数 / 平均每计划成本 (LSM-COSTBI 第 12 项): 与成本同口径 (结束时间在区间内);
        // 有工艺保密时成本只算能看的计划, 计划数也只数能看的; 成本未知或没有计划 ⇒ 平均值 null (⛔ 不当 0)
        long planCount = Math.max(0, endedPlans - (visibleCosts != null ? visibleCosts.excludedPlans() : 0));
        report.put("planCount", planCount);
        // 有完工计划没录成本: 总额只含录了的, 除以全部完工数会把没录的当 0 拉低平均值 (10 个只录 2 个各 1000 → ¥200)。
        // 全厂都录齐了才算平均值 (能看的计划是全厂的子集, 也一定录齐); 否则 null 并说明, 不编。
        long costRecorded = planCount == 0 ? 0 : productionPlanRepository.countCostRecordedEndedBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        BigDecimal costForAvg = (BigDecimal) report.get("totalCost");
        boolean allRecorded = planCount > 0 && costRecorded >= endedPlans;
        report.put("avgCostPerPlan", costForAvg == null || !allRecorded ? null
                : costForAvg.divide(BigDecimal.valueOf(planCount), 2, RoundingMode.HALF_UP));
        if (planCount > 0 && !allRecorded) {
            report.put("avgCostPerPlanNote", visibleCosts == null
                    ? FinanceReportText.say("avgCost.missingCount", endedPlans, costRecorded)
                    : FinanceReportText.say("avgCost.missingScoped"));
        }
        // 利润计算
        // ⛔ 成本未知时利润**算不出来** —— 原来 totalCost 兜 0, 于是「利润 = 营收」,
        //    一家没录成本的工厂会被报成「全额都是利润」。
        BigDecimal costForProfit = (BigDecimal) report.get("totalCost");
        BigDecimal totalProfit = costForProfit == null ? null : totalRevenue.subtract(costForProfit);
        report.put("totalProfit", totalProfit);
        // ⛔ 营收为 0 时利润率没有定义 —— 原来兜 0.0, 读起来是「利润率 0%」。
        Double profitMargin = (totalProfit != null && totalRevenue.compareTo(BigDecimal.ZERO) > 0)
                ? totalProfit.divide(totalRevenue, 4, RoundingMode.HALF_UP)
                        .multiply(BigDecimal.valueOf(100)).doubleValue()
                : null;
        report.put("profitMargin", profitMargin);
        // 工艺保密: 营收含保密产品而成本不含, 两者相减不是利润 —— 不给, 说明原因 (不编)
        if (visibleCosts != null && visibleCosts.partial()) {
            report.put("totalProfit", null);
            report.put("profitMargin", null);
            report.put("profitUnavailableReason", FinanceReportText.say("profit.unavailableScoped"));
        }
        // 应收应付: 与「财务管理 → 应收应付」同一份实现 (ArApService#getFinanceOverview, 挂账单据口径)。
        // PROTO-DEMO-ARAP (2026-11-18): 原来读客户/供应商主数据上的 current_balance —— 那是可手改、可随整厂复制
        // 带过来的缓存, 与挂账单据脱节 (LSMDEMO: 挂账单据 0 条, 经营分析页却显示应收 2.23 万 / 应付 288.87 万)。
        arApReportProjection.appendTo(report, factoryId);
        return report;
    }

    @Override
    public Map<String, Object> getQualityReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取质量报表: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);
        Map<String, Object> report = new HashMap<>();
        BigDecimal totalSampleSize = qualityInspectionRepository.calculateTotalSampleSize(factoryId, startDate, endDate);
        BigDecimal passCount = qualityInspectionRepository.calculateTotalPassCount(factoryId, startDate, endDate);
        BigDecimal failCount = qualityInspectionRepository.calculateTotalFailCount(factoryId, startDate, endDate);
        if (totalSampleSize == null) totalSampleSize = BigDecimal.ZERO;
        if (passCount == null) passCount = BigDecimal.ZERO;
        if (failCount == null) failCount = BigDecimal.ZERO;
        // ⛔ 没有质检样本时这三个率**算不出来** —— 原来分别兜底成 98.0 / 2.0 / 96.0,
        //    那是编出来的数, 而它们会被 AI 报表工具原样喂给模型、也进 /reports/export。
        //    (2026-08-29 逐屏走查; 与本文件另外 13 个编造常量同一族。)
        boolean hasSamples = totalSampleSize.compareTo(BigDecimal.ZERO) > 0;
        Double qualityRate = !hasSamples ? null
                : passCount.divide(totalSampleSize, 4, RoundingMode.HALF_UP)
                        .multiply(BigDecimal.valueOf(100)).doubleValue();
        Double firstPassRate = qualityInspectionRepository.calculateFirstPassRate(factoryId, startDate, endDate);
        Double reworkRate = !hasSamples ? null
                : failCount.divide(totalSampleSize, 4, RoundingMode.HALF_UP)
                        .multiply(BigDecimal.valueOf(100)).doubleValue();
        report.put("totalProduction", totalSampleSize);
        report.put("qualifiedProduction", passCount);
        report.put("defectiveProduction", failCount);
        report.put("qualityRate", qualityRate);
        report.put("firstPassRate", firstPassRate);   // ⛔ 原来是 `: 96.0`
        report.put("reworkRate", reworkRate);
        return report;
    }

    @Override
    public Map<String, Object> getEquipmentEfficiencyReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取设备效率报表: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);
        Map<String, Object> report = new HashMap<>();
        List<Object[]> statusCount = equipmentRepository.countByStatus(factoryId);
        Map<String, Long> statusDistribution = new HashMap<>();
        for (Object[] row : statusCount) {
            statusDistribution.put((String) row[0], (Long) row[1]);
        }
        report.put("statusDistribution", statusDistribution);
        BigDecimal totalValue = equipmentRepository.calculateTotalEquipmentValue(factoryId);
        report.put("totalValue", totalValue != null ? totalValue : BigDecimal.ZERO);
        BigDecimal operatingCost = equipmentRepository.calculateTotalOperatingCost(factoryId);
        report.put("operatingCost", operatingCost != null ? operatingCost : BigDecimal.ZERO);
        Double avgRunningHours = equipmentRepository.calculateAverageRunningHours(factoryId);
        report.put("averageRunningHours", avgRunningHours != null ? avgRunningHours : 0.0);
        // 🔴 这四个原来是**写死的常量**(90 / 85 / 98 / 75) —— 整份 OEE 是编出来的。
        //    OEE = 时间开动率 x 性能开动率 x 良品率, 三者都需要设备级的
        //    计划工时 / 理论节拍 / 良品数, 这些数据本系统当前**没有采集**。
        //    ⇒ 算不出来就是 null, 屏上说没有。⛔ 不拿一组看起来合理的数顶上。
        //    (可达: /reports/custom 与 /reports/export 的 reportType=equipment)
        report.put("availability", null);
        report.put("performance", null);
        report.put("quality", null);
        report.put("oee", null);
        return report;
    }

    @Override
    public Map<String, Object> getPersonnelPerformanceReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取人员绩效报表: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);
        Map<String, Object> report = new HashMap<>();
        long totalEmployees = userRepository.countByFactoryId(factoryId);
        long activeEmployees = userRepository.countActiveUsers(factoryId);
        report.put("totalEmployees", totalEmployees);
        report.put("activeEmployees", activeEmployees);
        List<Object[]> departmentCount = userRepository.countByDepartment(factoryId);
        Map<String, Long> departmentDistribution = new HashMap<>();
        for (Object[] row : departmentCount) {
            departmentDistribution.put((String) row[0], (Long) row[1]);
        }
        report.put("departmentDistribution", departmentDistribution);
        // 出勤率
        Double attendanceRate = null;   // ⛔ 原来是 95.0
        if (totalEmployees > 0) {
            LocalDateTime start = startDate.atStartOfDay();
            LocalDateTime end = endDate.plusDays(1).atStartOfDay();
            long attendedUsers = timeClockRecordRepository.countDistinctUsersByFactoryIdAndClockDateBetween(
                    factoryId, start, end);
            attendanceRate = (double) attendedUsers / totalEmployees * 100;
            attendanceRate = Math.min(100.0, Math.round(attendanceRate * 10) / 10.0);
        }
        report.put("attendanceRate", attendanceRate);
        // 生产效率
        Double productivity = null;   // ⛔ 原来是 88.0
        List<ProductionBatch> batches = productionBatchRepository.findByFactoryIdAndCreatedAtBetween(
                factoryId, startDate.atStartOfDay(), endDate.plusDays(1).atStartOfDay());
        if (!batches.isEmpty()) {
            BigDecimal totalPlanned = BigDecimal.ZERO;
            BigDecimal totalActual = BigDecimal.ZERO;
            for (ProductionBatch batch : batches) {
                if (batch.getPlannedQuantity() != null) {
                    totalPlanned = totalPlanned.add(batch.getPlannedQuantity());
                }
                if (batch.getActualQuantity() != null) {
                    totalActual = totalActual.add(batch.getActualQuantity());
                }
            }
            if (totalPlanned.compareTo(BigDecimal.ZERO) > 0) {
                productivity = totalActual.divide(totalPlanned, 4, RoundingMode.HALF_UP)
                        .multiply(BigDecimal.valueOf(100)).doubleValue();
                productivity = Math.round(productivity * 10) / 10.0;
            }
        }
        report.put("productivity", productivity);
        // 满意度
        Double satisfaction = null;   // ⛔ 原来是 4.2
        try {
            BigDecimal totalSamples = qualityInspectionRepository.calculateTotalSampleSize(factoryId, startDate, endDate);
            BigDecimal passCount = qualityInspectionRepository.calculateTotalPassCount(factoryId, startDate, endDate);
            if (totalSamples != null && totalSamples.compareTo(BigDecimal.ZERO) > 0 && passCount != null) {
                double passRate = passCount.divide(totalSamples, 4, RoundingMode.HALF_UP)
                        .multiply(BigDecimal.valueOf(100)).doubleValue();
                satisfaction = 5.0 - Math.max(0, (98.0 - passRate) / 2 * 0.2);
                satisfaction = Math.max(3.0, Math.round(satisfaction * 10) / 10.0);
            }
        } catch (Exception e) {
            log.warn("计算满意度时出错: {}", e.getMessage());
        }
        report.put("satisfaction", satisfaction);
        return report;
    }

    @Override
    public Map<String, Object> getSupplyChainReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取供应链报表: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);
        Map<String, Object> report = new HashMap<>();
        long totalSuppliers = supplierRepository.countByFactoryId(factoryId);
        long activeSuppliers = supplierRepository.countByFactoryIdAndIsActive(factoryId, true);
        report.put("totalSuppliers", totalSuppliers);
        report.put("activeSuppliers", activeSuppliers);
        long totalCustomers = customerRepository.countByFactoryId(factoryId);
        long activeCustomers = customerRepository.countByFactoryIdAndIsActive(factoryId, true);
        report.put("totalCustomers", totalCustomers);
        report.put("activeCustomers", activeCustomers);
        // 供应商评级分布
        List<Object[]> supplierRating = supplierRepository.getSupplierRatingDistribution(factoryId);
        Map<Integer, Long> supplierRatingDistribution = new HashMap<>();
        for (Object[] row : supplierRating) {
            Integer rating = (Integer) row[0];
            Long count = (Long) row[1];
            if (rating != null) {
                supplierRatingDistribution.put(rating, count);
            } else {
                supplierRatingDistribution.put(0, supplierRatingDistribution.getOrDefault(0, 0L) + count);
            }
        }
        for (int i = 0; i <= 5; i++) {
            supplierRatingDistribution.putIfAbsent(i, 0L);
        }
        report.put("supplierRatingDistribution", supplierRatingDistribution);
        // 客户评级分布
        List<Object[]> customerRating = customerRepository.getCustomerRatingDistribution(factoryId);
        Map<Integer, Long> customerRatingDistribution = new HashMap<>();
        for (Object[] row : customerRating) {
            Integer rating = (Integer) row[0];
            Long count = (Long) row[1];
            if (rating != null) {
                customerRatingDistribution.put(rating, count);
            } else {
                customerRatingDistribution.put(0, customerRatingDistribution.getOrDefault(0, 0L) + count);
            }
        }
        for (int i = 0; i <= 5; i++) {
            customerRatingDistribution.putIfAbsent(i, 0L);
        }
        report.put("customerRatingDistribution", customerRatingDistribution);
        return report;
    }

    @Override
    public Map<String, Object> getSalesReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取销售报表: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);
        Map<String, Object> report = new HashMap<>();
        long totalOrders = shipmentRecordRepository.countByFactoryIdAndDateRange(factoryId, startDate, endDate);
        report.put("totalOrders", totalOrders);
        BigDecimal totalRevenue = shipmentRecordRepository.calculateTotalRevenue(factoryId, startDate, endDate);
        report.put("totalRevenue", totalRevenue != null ? totalRevenue : BigDecimal.ZERO);
        BigDecimal averageOrderValue = shipmentRecordRepository.calculateAverageOrderValue(factoryId, startDate, endDate);
        report.put("averageOrderValue", averageOrderValue != null ? averageOrderValue : BigDecimal.ZERO);
        // 🔴 原来是 `double conversionRate = 100.0;` —— 一张订单都没有时报「转化率 100%」。
        //    与准时交付率那三个 100 同一族。⇒ 没有分母就算不出来。
        Double conversionRate = null;
        if (totalOrders > 0) {
            long shippedOrders = shipmentRecordRepository.countByFactoryIdAndStatus(factoryId, "shipped");
            long deliveredOrders = shipmentRecordRepository.countByFactoryIdAndStatus(factoryId, "delivered");
            conversionRate = (double) (shippedOrders + deliveredOrders) / totalOrders * 100;
            conversionRate = Math.round(conversionRate * 10) / 10.0;
        }
        report.put("conversionRate", conversionRate);
        return report;
    }

    @Override
    public Map<String, Object> getCostAnalysisReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取成本分析报表: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);
        Map<String, Object> report = new HashMap<>();
        // 工艺保密: 无权调用者的成本只算他能看的计划 (生产成本口径, 不是已过账会计合计)
        com.cretas.aims.service.processsecret.ProcessSecretPlanCosts visibleCosts = visiblePlanCosts(factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59), false);
        markPartial(report, visibleCosts);
        BigDecimal materialCost = visibleCosts != null ? visibleCosts.material() : productionPlanRepository.calculateMaterialCostBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        BigDecimal laborCost = visibleCosts != null ? visibleCosts.labor() : productionPlanRepository.calculateLaborCostBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        BigDecimal equipmentCost = visibleCosts != null ? visibleCosts.equipment() : productionPlanRepository.calculateEquipmentCostBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        BigDecimal otherCost = visibleCosts != null ? visibleCosts.other() : productionPlanRepository.calculateOtherCostBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        BigDecimal totalCost = Stream.of(materialCost, laborCost, equipmentCost, otherCost)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        report.put("materialCost", materialCost != null ? materialCost : BigDecimal.ZERO);
        report.put("laborCost", laborCost != null ? laborCost : BigDecimal.ZERO);
        report.put("equipmentCost", equipmentCost != null ? equipmentCost : BigDecimal.ZERO);
        report.put("otherCost", otherCost != null ? otherCost : BigDecimal.ZERO);
        report.put("totalCost", totalCost);
        if (totalCost.compareTo(BigDecimal.ZERO) > 0) {
            report.put("materialCostRatio", materialCost != null ?
                    materialCost.divide(totalCost, 4, RoundingMode.HALF_UP)
                            .multiply(BigDecimal.valueOf(100)) : BigDecimal.ZERO);
            report.put("laborCostRatio", laborCost != null ?
                    laborCost.divide(totalCost, 4, RoundingMode.HALF_UP)
                            .multiply(BigDecimal.valueOf(100)) : BigDecimal.ZERO);
            report.put("equipmentCostRatio", equipmentCost != null ?
                    equipmentCost.divide(totalCost, 4, RoundingMode.HALF_UP)
                            .multiply(BigDecimal.valueOf(100)) : BigDecimal.ZERO);
            report.put("otherCostRatio", otherCost != null ?
                    otherCost.divide(totalCost, 4, RoundingMode.HALF_UP)
                            .multiply(BigDecimal.valueOf(100)) : BigDecimal.ZERO);
        }
        return report;
    }

    // ==================== 汇总报表 ====================

    @Override
    public Map<String, Object> getMonthlyReport(String factoryId, Integer year, Integer month) {
        log.info("获取月度报表: factoryId={}, year={}, month={}", factoryId, year, month);
        LocalDate startDate = LocalDate.of(year, month, 1);
        LocalDate endDate = startDate.plusMonths(1).minusDays(1);
        Map<String, Object> report = new HashMap<>();
        report.put("year", year);
        report.put("month", month);
        report.put("production", getProductionReport(factoryId, startDate, endDate));
        report.put("finance", getFinanceReport(factoryId, startDate, endDate));
        report.put("quality", getQualityReport(factoryId, startDate, endDate));
        report.put("equipment", getEquipmentEfficiencyReport(factoryId, startDate, endDate));
        return report;
    }

    @Override
    public Map<String, Object> getYearlyReport(String factoryId, Integer year) {
        log.info("获取年度报表: factoryId={}, year={}", factoryId, year);
        LocalDate startDate = LocalDate.of(year, 1, 1);
        LocalDate endDate = LocalDate.of(year, 12, 31);
        Map<String, Object> report = new HashMap<>();
        List<Map<String, Object>> monthlyTrend = new ArrayList<>();
        for (int month = 1; month <= 12; month++) {
            Map<String, Object> monthData = getMonthlyReport(factoryId, year, month);
            monthlyTrend.add(monthData);
        }
        report.put("monthlyTrend", monthlyTrend);
        report.put("yearSummary", getProductionReport(factoryId, startDate, endDate));
        report.put("yearFinance", getFinanceReport(factoryId, startDate, endDate));
        return report;
    }

    @Override
    public Map<String, Object> getCustomReport(String factoryId, Map<String, Object> parameters) {
        log.info("获取自定义报表: factoryId={}, parameters={}", factoryId, parameters);
        Map<String, Object> report = new HashMap<>();
        String reportType = (String) parameters.getOrDefault("reportType", "production");
        LocalDate startDate = parameters.containsKey("startDate") ?
                LocalDate.parse((String) parameters.get("startDate")) : LocalDate.now().minusDays(30);
        LocalDate endDate = parameters.containsKey("endDate") ?
                LocalDate.parse((String) parameters.get("endDate")) : LocalDate.now();
        report.put("parameters", parameters);
        report.put("startDate", startDate.toString());
        report.put("endDate", endDate.toString());
        Map<String, Object> data;
        switch (reportType.toLowerCase()) {
            case "production":
                data = getProductionReport(factoryId, startDate, endDate);
                break;
            case "finance":
                data = getFinanceReport(factoryId, startDate, endDate);
                break;
            case "quality":
                data = getQualityReport(factoryId, startDate, endDate);
                break;
            case "equipment":
                data = getEquipmentEfficiencyReport(factoryId, startDate, endDate);
                break;
            case "personnel":
                data = getPersonnelPerformanceReport(factoryId, startDate, endDate);
                break;
            case "supply_chain":
                data = getSupplyChainReport(factoryId, startDate, endDate);
                break;
            case "sales":
                data = getSalesReport(factoryId, startDate, endDate);
                break;
            case "cost":
                data = getCostAnalysisReport(factoryId, startDate, endDate);
                break;
            case "comprehensive":
                data = new HashMap<>();
                data.put("production", getProductionReport(factoryId, startDate, endDate));
                data.put("finance", getFinanceReport(factoryId, startDate, endDate));
                data.put("quality", getQualityReport(factoryId, startDate, endDate));
                data.put("equipment", getEquipmentEfficiencyReport(factoryId, startDate, endDate));
                break;
            default:
                log.warn("未知的报表类型: {}, 使用生产报表", reportType);
                data = getProductionReport(factoryId, startDate, endDate);
        }
        report.put("data", data);
        return report;
    }

    // ==================== 实时 & KPI ====================

    @Override
    public Map<String, Object> getRealTimeProductionData(String factoryId) {
        log.info("获取实时生产数据: factoryId={}", factoryId);
        Map<String, Object> data = new HashMap<>();
        long runningPlans = productionPlanRepository.countByFactoryIdAndStatus(
                factoryId, ProductionPlanStatus.IN_PROGRESS);
        data.put("runningPlans", runningPlans);
        BigDecimal todayOutput = productionPlanRepository.calculateOutputBetweenDates(
                factoryId, LocalDate.now().atStartOfDay(), LocalDate.now().atTime(23, 59, 59));
        data.put("todayOutput", todayOutput != null ? todayOutput : BigDecimal.ZERO);
        List<Object[]> equipmentStatus = equipmentRepository.countByStatus(factoryId);
        Map<String, Long> statusMap = new HashMap<>();
        for (Object[] row : equipmentStatus) {
            statusMap.put((String) row[0], (Long) row[1]);
        }
        data.put("equipmentStatus", statusMap);
        return data;
    }

    @Override
    public Map<String, Object> getKPIMetrics(String factoryId, LocalDate date) {
        log.info("获取KPI指标: factoryId={}, date={}", factoryId, date);
        // 真实计算 (替换原硬编码 85/98/95/75 假数据). 统计窗口: 近 30 天 (与 getKpiMetricsDTO 一致)。
        //
        // 🔴 这里原来写着「无数据 → 返 0, 诚实空, 不造假」——**返 0 恰恰是造假**:
        //    「良品率 0%」读起来是全不合格,「单位成本 ¥0」读起来是不要钱,
        //    「完成率 0%」读起来是一件没做完。而真相是这段期间没有数据。
        //    最明显的自证: 无质检时它同时报「良品率 0%」和「缺陷率 0%」——
        //    两个互斥的结论同时成立, 说明它们都不是读数。
        // ⇒ 2026-08-29 起: 算不出来一律 null。web-admin 的 KPI 看板早就把这些字段
        //    声明成 `number | null` 并初始化为 null, 接得住。
        LocalDate endDate = date != null ? date : LocalDate.now();
        LocalDate startDate = endDate.minusDays(30);
        final BigDecimal HUNDRED = new BigDecimal("100");

        // 产出 / 计划 → 产能完成率 + 吞吐量
        BigDecimal output = productionPlanRepository.calculateOutputBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        if (output == null) output = BigDecimal.ZERO;
        BigDecimal plannedOutput = productionPlanRepository.calculatePlannedOutputBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        // ⛔ 没有计划产量时是 null, 不是 0 —— 「完成率 0%」读起来是**一件没做完**。
        BigDecimal completionRate = (plannedOutput != null && plannedOutput.compareTo(BigDecimal.ZERO) > 0)
                ? output.divide(plannedOutput, 4, RoundingMode.HALF_UP).multiply(HUNDRED).setScale(2, RoundingMode.HALF_UP)
                : null;

        // 质检 → 良品率 / 首检合格率 (FPY) + 缺陷率
        List<QualityInspection> inspections = qualityInspectionRepository.findByFactoryIdAndDateRange(
                factoryId, startDate, endDate);
        long totalInspections = inspections.size();
        long passedInspections = inspections.stream()
                .filter(q -> "PASS".equalsIgnoreCase(q.getResult()) || "passed".equalsIgnoreCase(q.getResult()))
                .count();
        // 🔴 这两个原来都兜 0, 而它们**自相矛盾**: 没有质检记录时同时报
        //    「良品率 0%」(全不合格) 和「缺陷率 0%」(零缺陷)。
        //    两个互斥的结论同时成立, 本身就说明它们都不是读数。
        BigDecimal fpy = rateOrNull(passedInspections, totalInspections);
        BigDecimal defectRate = fpy == null ? null : HUNDRED.subtract(fpy).setScale(2, RoundingMode.HALF_UP);

        // 出货 → 准时交付率
        List<ShipmentRecord> shipments = shipmentRecordRepository.findByFactoryIdAndDateRange(
                factoryId, startDate, endDate);
        long totalShipments = shipments.size();
        long onTimeShipments = shipments.stream()
                .filter(s -> "delivered".equalsIgnoreCase(s.getStatus()) || "shipped".equalsIgnoreCase(s.getStatus()))
                .count();
        // 🔴 原来无发货时兜 BigDecimal.ZERO —— 屏上「准时交付率 0%」读起来是**业绩很差**,
        //    而真相是这段期间一单都没发。同一个量在 getKpiMetricsDto 里(本文件另一处)
        //    已经正确地返回 null —— 同一件事两份, 已经漂了。⇒ 统一走 rateOrNull。
        BigDecimal onTimeRate = rateOrNull(onTimeShipments, totalShipments);

        // 设备 → 真实 OEE (复用 getOeeReport, 已 .min(100) 封顶 + downtime 防负)
        // ⛔ 算不出来(含抛异常)时是 null, 不是 0 —— 「OEE 0%」是一个**很像真的**坏读数。
        BigDecimal oee;
        try {
            OeeReportDTO oeeReport = getOeeReport(factoryId, startDate, endDate);
            oee = oeeReport != null && oeeReport.getOeeValue() != null
                    ? oeeReport.getOeeValue().setScale(2, RoundingMode.HALF_UP) : null;
        } catch (Exception e) {
            log.warn("KPI OEE 计算失败, 返 null (⛔ 不返 0): {}", e.getMessage());
            oee = null;
        }

        // 成本 → 单位成本 (期间实际成本 / 产出)。
        // ⛔ 无产出 / 无成本数据时是 **null**, 不是 0 —— 「单位成本 ¥0」读起来是「不要钱」。
        BigDecimal unitCost = null;
        try {
            CostVarianceReportDTO costReport = getCostVarianceReport(factoryId, startDate, endDate);
            BigDecimal totalActualCost = costReport != null ? costReport.getTotalActualCost() : null;
            // 工艺保密: 成本只算了调用者能看的批次而产出是全厂的 —— 两者相除不是单位成本, 不给 (说明见成本差异报表)
            if (costReport != null && costReport.getProcessSecretNote() != null) totalActualCost = null;
            if (totalActualCost != null && output.compareTo(BigDecimal.ZERO) > 0) {
                unitCost = totalActualCost.divide(output, 2, RoundingMode.HALF_UP);
            }
        } catch (Exception e) {
            log.warn("KPI 单位成本计算失败, 返 null (⛔ 不返 0): {}", e.getMessage());
        }

        Map<String, Object> kpi = new HashMap<>();

        // 嵌套结构 (web-admin KPI 看板 views/analytics/kpi 期望的形状, 真实值)
        Map<String, Object> production = new HashMap<>();
        production.put("oee", oee);
        production.put("yield", fpy);              // 良品率 ≈ 首检合格率
        // 🔴 这一组原来写 0, 注释叫它「诚实 0」—— 而**没有数据源时 0 不是诚实, 是编的**:
        //    屏上「返工率 0% / 废品率 0% / 订单满足率 0%」看起来是业绩, 不是「没有数据」。
        //    web-admin 的 KPI 看板已经把这些字段声明成 `number | null` 并初始化为 null,
        //    接得住 —— 是后端在发假的 0。(2026-08-29 走查)
        production.put("cycleTime", null);          // 无数据源
        production.put("throughput", output);
        kpi.put("production", production);

        Map<String, Object> quality = new HashMap<>();
        quality.put("fpy", fpy);
        quality.put("defectRate", defectRate);
        quality.put("reworkRate", null);
        quality.put("scrapRate", null);
        kpi.put("quality", quality);

        Map<String, Object> delivery = new HashMap<>();
        delivery.put("onTimeRate", onTimeRate);
        delivery.put("leadTime", null);
        delivery.put("fillRate", null);
        kpi.put("delivery", delivery);

        Map<String, Object> cost = new HashMap<>();
        cost.put("unitCost", unitCost);
        cost.put("materialCost", null);            // 占比拆分无数据源
        cost.put("laborCost", null);
        cost.put("overheadCost", null);
        kpi.put("cost", cost);

        // 扁平 key (向后兼容旧调用方, 同样真实值)
        kpi.put("productionEfficiency", completionRate);
        kpi.put("qualityRate", fpy);
        kpi.put("deliveryOnTime", onTimeRate);
        kpi.put("equipmentOEE", oee);

        return kpi;
    }

    @Override
    public Map<String, Object> getRealtimeData(String factoryId) {
        return getRealTimeProductionData(factoryId);
    }

    // ==================== 分析报表 ====================

    @Override
    public Map<String, Object> getComparativeAnalysis(String factoryId, LocalDate period1Start, LocalDate period1End,
                                                      LocalDate period2Start, LocalDate period2End) {
        log.info("获取对比分析: factoryId={}", factoryId);
        Map<String, Object> analysis = new HashMap<>();
        Map<String, Object> period1 = new HashMap<>();
        BigDecimal output1 = productionPlanRepository.calculateOutputBetweenDates(
                factoryId, period1Start.atStartOfDay(), period1End.atTime(23, 59, 59));
        BigDecimal cost1 = totalCostFor(factoryId, period1Start.atStartOfDay(), period1End.atTime(23, 59, 59), analysis);
        period1.put("output", output1 != null ? output1 : BigDecimal.ZERO);
        period1.put("cost", cost1 != null ? cost1 : BigDecimal.ZERO);
        analysis.put("period1", period1);
        Map<String, Object> period2 = new HashMap<>();
        BigDecimal output2 = productionPlanRepository.calculateOutputBetweenDates(
                factoryId, period2Start.atStartOfDay(), period2End.atTime(23, 59, 59));
        BigDecimal cost2 = totalCostFor(factoryId, period2Start.atStartOfDay(), period2End.atTime(23, 59, 59), analysis);
        period2.put("output", output2 != null ? output2 : BigDecimal.ZERO);
        period2.put("cost", cost2 != null ? cost2 : BigDecimal.ZERO);
        analysis.put("period2", period2);
        Map<String, Double> changeRate = new HashMap<>();
        if (output1 != null && output1.compareTo(BigDecimal.ZERO) > 0 && output2 != null) {
            changeRate.put("outputChange",
                    output2.subtract(output1).divide(output1, 4, RoundingMode.HALF_UP)
                            .multiply(BigDecimal.valueOf(100)).doubleValue());
        }
        if (cost1 != null && cost1.compareTo(BigDecimal.ZERO) > 0 && cost2 != null) {
            changeRate.put("costChange",
                    cost2.subtract(cost1).divide(cost1, 4, RoundingMode.HALF_UP)
                            .multiply(BigDecimal.valueOf(100)).doubleValue());
        }
        analysis.put("changeRate", changeRate);
        return analysis;
    }

    @Override
    public Map<String, Object> getForecastReport(String factoryId, Integer forecastDays) {
        log.info("获取预测分析: factoryId={}, forecastDays={}", factoryId, forecastDays);
        Map<String, Object> forecast = new HashMap<>();
        forecast.put("forecastDays", forecastDays);
        LocalDate today = LocalDate.now();
        LocalDate historyStart = today.minusDays(30);
        int historyDaysCount = 30;
        BigDecimal historyOutput = productionPlanRepository.calculateOutputBetweenDates(
                factoryId, historyStart.atStartOfDay(), today.atStartOfDay());
        BigDecimal avgDailyProduction = BigDecimal.ZERO;
        if (historyOutput != null && historyOutput.compareTo(BigDecimal.ZERO) > 0) {
            avgDailyProduction = historyOutput.divide(BigDecimal.valueOf(historyDaysCount), 2, RoundingMode.HALF_UP);
        }
        BigDecimal expectedProduction = avgDailyProduction.multiply(BigDecimal.valueOf(forecastDays));
        forecast.put("expectedProduction", expectedProduction);
        forecast.put("avgDailyProduction", avgDailyProduction);
        BigDecimal historyRevenue = shipmentRecordRepository.calculateTotalRevenue(factoryId, historyStart, today);
        BigDecimal avgDailyRevenue = BigDecimal.ZERO;
        if (historyRevenue != null && historyRevenue.compareTo(BigDecimal.ZERO) > 0) {
            avgDailyRevenue = historyRevenue.divide(BigDecimal.valueOf(historyDaysCount), 2, RoundingMode.HALF_UP);
        }
        BigDecimal expectedRevenue = avgDailyRevenue.multiply(BigDecimal.valueOf(forecastDays));
        forecast.put("expectedRevenue", expectedRevenue);
        forecast.put("avgDailyRevenue", avgDailyRevenue);
        BigDecimal historyCost = totalCostFor(factoryId, historyStart.atStartOfDay(), today.atStartOfDay(), forecast);
        BigDecimal avgDailyCost = BigDecimal.ZERO;
        if (historyCost != null && historyCost.compareTo(BigDecimal.ZERO) > 0) {
            avgDailyCost = historyCost.divide(BigDecimal.valueOf(historyDaysCount), 2, RoundingMode.HALF_UP);
        }
        BigDecimal expectedCost = avgDailyCost.multiply(BigDecimal.valueOf(forecastDays));
        forecast.put("expectedCost", expectedCost);
        forecast.put("avgDailyCost", avgDailyCost);
        BigDecimal expectedProfit = expectedRevenue.subtract(expectedCost);
        forecast.put("expectedProfit", expectedProfit);
        double profitMargin = 0.0;
        if (expectedRevenue.compareTo(BigDecimal.ZERO) > 0) {
            profitMargin = expectedProfit.divide(expectedRevenue, 4, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100)).doubleValue();
        }
        forecast.put("profitMargin", profitMargin);
        // 工艺保密: 营收含保密产品而成本不含, 预期利润 / 利润率不给 (不编)
        if (forecast.containsKey("processSecretNote")) {
            forecast.put("expectedProfit", null);
            forecast.put("profitMargin", null);
        }
        LocalDate prevStart = historyStart.minusDays(30);
        BigDecimal prevOutput = productionPlanRepository.calculateOutputBetweenDates(
                factoryId, prevStart.atStartOfDay(), historyStart.atStartOfDay());
        double productionGrowth = 0.0;
        if (prevOutput != null && prevOutput.compareTo(BigDecimal.ZERO) > 0 && historyOutput != null) {
            productionGrowth = historyOutput.subtract(prevOutput)
                    .divide(prevOutput, 4, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100)).doubleValue();
        }
        forecast.put("productionGrowth", productionGrowth);
        long dataPoints = productionPlanRepository.countByFactoryIdAndCreatedAtBetween(
                factoryId, historyStart.atStartOfDay(), today.atStartOfDay());
        double confidence = Math.min(100.0, dataPoints * 3.3);
        forecast.put("confidence", confidence);
        return forecast;
    }

    @Override
    public Map<String, Object> getAnomalyReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取异常分析(AI增强): factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);
        Map<String, Object> report = new HashMap<>();
        List<Map<String, Object>> anomalies = new ArrayList<>();
        Map<String, Object> dataContext = new HashMap<>();

        BigDecimal totalOutput = productionPlanRepository.calculateOutputBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        BigDecimal totalCost = totalCostFor(factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59), dataContext);
        dataContext.put("totalOutput", totalOutput != null ? totalOutput : BigDecimal.ZERO);
        dataContext.put("totalCost", totalCost != null ? totalCost : BigDecimal.ZERO);

        List<MaterialBatch> expiringBatches = materialBatchRepository.findExpiringBatches(
                factoryId, LocalDate.now().plusDays(7));
        List<MaterialBatch> expiredBatches = materialBatchRepository.findExpiredBatches(factoryId);
        List<Object> lowStockItems = materialBatchRepository.findLowStockMaterials(factoryId);
        dataContext.put("expiringBatches", expiringBatches.size());
        dataContext.put("expiredBatches", expiredBatches.size());
        dataContext.put("lowStockItems", lowStockItems.size());

        List<FactoryEquipment> needsMaintenance = equipmentRepository.findEquipmentNeedingMaintenance(
                factoryId, LocalDate.now());
        dataContext.put("equipmentNeedingMaintenance", needsMaintenance.size());

        if (!expiringBatches.isEmpty()) {
            anomalies.add(Map.of(
                "type", "INVENTORY",
                "level", "WARNING",
                "title", "原材料即将过期",
                "description", String.format("有%d个批次将在7天内过期", expiringBatches.size()),
                "count", expiringBatches.size(),
                "detectedAt", LocalDate.now().toString()
            ));
        }
        if (!expiredBatches.isEmpty()) {
            anomalies.add(Map.of(
                "type", "INVENTORY",
                "level", "CRITICAL",
                "title", "已过期原材料",
                "description", String.format("有%d个批次已过期，需要立即处理", expiredBatches.size()),
                "count", expiredBatches.size(),
                "detectedAt", LocalDate.now().toString()
            ));
        }
        if (!needsMaintenance.isEmpty()) {
            anomalies.add(Map.of(
                "type", "EQUIPMENT",
                "level", "INFO",
                "title", "设备维护提醒",
                "description", String.format("有%d台设备需要维护", needsMaintenance.size()),
                "count", needsMaintenance.size(),
                "detectedAt", LocalDate.now().toString()
            ));
        }

        report.put("anomalies", anomalies);
        report.put("totalAnomalies", anomalies.size());
        report.put("period", Map.of("startDate", startDate.toString(), "endDate", endDate.toString()));
        report.put("dataContext", dataContext);
        if (OperationalCostVisibility.masked(priceMaskResolver)) {
            dataContext.remove("totalCost");
            report.put("amountsHidden", true);
            report.put("message", OperationalCostVisibility.notice());
            return report;
        }
        try {
            // 工艺保密: dataContext 的总成本已按调用者只算他能看的计划, 发给 AI 的就是这一份
            BigDecimal aiTotalCost = (BigDecimal) dataContext.get("totalCost");
            String secretNote = dataContext.get("processSecretNote") instanceof String note ? note + "\n" : "";
            Map<String, Object> aiData = new HashMap<>(dataContext);
            // 说明文字只放正文: 留在结构化数据里会被脱敏器当成自由文本认出来, 连带正文里的同一句一起换成代号
            aiData.remove("processSecretNote");
            aiData.put("totalCost", aiTotalCost);
            String aiMessage = String.format(
                "分析以下工厂数据，识别潜在的异常和风险：\n" +
                "- 期间：%s 至 %s\n" +
                "- 总产量：%.2f\n" +
                "- 总成本：%.2f\n%s" +
                "- 即将过期批次：%d个\n" +
                "- 已过期批次：%d个\n" +
                "- 低库存项目：%d个\n" +
                "- 需维护设备：%d台\n" +
                "请识别异常模式，分析潜在风险，并提供预警建议。",
                startDate, endDate,
                dataContext.get("totalOutput"),
                aiTotalCost,
                secretNote,
                expiringBatches.size(),
                expiredBatches.size(),
                lowStockItems.size(),
                needsMaintenance.size()
            );
            Map<String, Object> aiResult = aiAnalysisService.analyzeCost(
                factoryId, "anomaly_detection", aiData, null, aiMessage
            );
            if (Boolean.TRUE.equals(aiResult.get("success"))) {
                report.put("aiAnalysis", aiResult.get("aiAnalysis"));
                report.put("reasoningContent", aiResult.get("reasoningContent"));
                report.put("analysisMethod", "AI Enhanced Detection");
            }
        } catch (Exception e) {
            log.warn("AI异常检测服务暂时不可用，使用规则检测: {}", e.getMessage());
            report.put("analysisMethod", "Rule-based Detection (AI Fallback)");
        }

        return report;
    }

    @Override
    public Map<String, Object> getEquipmentReport(String factoryId, LocalDate date) {
        log.info("获取设备报表: factoryId={}, date={}", factoryId, date);
        Map<String, Object> report = new HashMap<>();
        long totalEquipment = equipmentRepository.countByFactoryId(factoryId);
        report.put("totalEquipment", totalEquipment);
        List<Object[]> statusCount = equipmentRepository.countByStatus(factoryId);
        Map<String, Long> statusDistribution = new HashMap<>();
        for (Object[] row : statusCount) {
            statusDistribution.put(row[0].toString(), (Long) row[1]);
        }
        report.put("statusDistribution", statusDistribution);
        List<FactoryEquipment> needsMaintenance = equipmentRepository.findEquipmentNeedingMaintenance(factoryId, LocalDate.now());
        report.put("maintenanceRequired", needsMaintenance.size());
        return report;
    }

    @Override
    public Map<String, Object> getPersonnelReport(String factoryId, LocalDate date) {
        log.info("获取人员报表: factoryId={}, date={}", factoryId, date);
        Map<String, Object> report = new HashMap<>();
        long totalUsers = userRepository.countByFactoryId(factoryId);
        report.put("totalUsers", totalUsers);
        long activeUsers = userRepository.countActiveUsers(factoryId);
        report.put("activeUsers", activeUsers);
        List<Object[]> departmentStats = userRepository.countByDepartment(factoryId);
        Map<String, Long> departmentDistribution = new HashMap<>();
        for (Object[] row : departmentStats) {
            if (row[0] != null) {
                departmentDistribution.put(row[0].toString(), (Long) row[1]);
            }
        }
        report.put("departmentDistribution", departmentDistribution);
        return report;
    }

    @Override
    public Map<String, Object> getEfficiencyAnalysisReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取效率分析报表: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);
        Map<String, Object> report = new HashMap<>();
        BigDecimal totalOutput = productionPlanRepository.calculateOutputBetweenDates(
                factoryId, startDate.atStartOfDay(), endDate.atTime(23, 59, 59));
        report.put("totalOutput", totalOutput != null ? totalOutput : BigDecimal.ZERO);
        // 真实 OEE (替换硬编码 75.0); 无设备数据 → 0 诚实空。
        try {
            OeeReportDTO oeeReport = getOeeReport(factoryId, startDate, endDate);
            report.put("equipmentOEE", oeeReport != null && oeeReport.getOeeValue() != null
                    ? oeeReport.getOeeValue().setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO);
        } catch (Exception e) {
            log.warn("效率分析 OEE 计算失败, 返 0: {}", e.getMessage());
            report.put("equipmentOEE", BigDecimal.ZERO);
        }
        return report;
    }

    /** 趋势报表最多回看的天数 (每天一次查询)。 */
    static final int MAX_TREND_DAYS = 366;

    @Override
    public Map<String, Object> getTrendAnalysisReport(String factoryId, String type, Integer period) {
        log.info("获取趋势分析报表: factoryId={}, type={}, period={}", factoryId, type, period);
        // 天数没给 / 非正数: 按 30 天 (与生产周报对比工具的默认一致), 不再空指针
        if (period == null || period <= 0) period = 30;
        period = Math.min(period, MAX_TREND_DAYS);    // 逐日查询: 上限一年
        // 类型没给: 按产量 (与工具 schema 的默认一致); 不认识的类型照旧给 0 值序列
        if (type == null || type.isBlank()) type = "production";
        Map<String, Object> report = new HashMap<>();
        List<Map<String, Object>> trendData = new ArrayList<>();
        // 工艺保密: 成本趋势按调用者只算他能看的计划 (一次取全区间, 按天分)
        com.cretas.aims.service.processsecret.ProcessSecretPlanCosts visibleCosts = "cost".equals(type) ? visiblePlanCosts(factoryId,
                LocalDate.now().minusDays(period - 1).atStartOfDay(), LocalDate.now().atTime(23, 59, 59), true) : null;
        markPartial(report, visibleCosts);
        for (int i = period - 1; i >= 0; i--) {
            LocalDate date = LocalDate.now().minusDays(i);
            Map<String, Object> dataPoint = new HashMap<>();
            dataPoint.put("date", date);
            switch (type) {
                case "production":
                    BigDecimal output = productionPlanRepository.calculateOutputBetweenDates(
                            factoryId, date.atStartOfDay(), date.atTime(23, 59, 59));
                    dataPoint.put("value", output != null ? output : BigDecimal.ZERO);
                    break;
                case "cost":
                    BigDecimal cost = visibleCosts != null ? visibleCosts.totalByDay().get(date)
                            : productionPlanRepository.calculateTotalCostBetweenDates(
                                    factoryId, date.atStartOfDay(), date.atTime(23, 59, 59));
                    dataPoint.put("value", cost != null ? cost : BigDecimal.ZERO);
                    break;
                default:
                    dataPoint.put("value", BigDecimal.ZERO);
            }
            trendData.add(dataPoint);
        }
        report.put("type", type);
        report.put("period", period);
        report.put("trendData", trendData);
        return report;
    }

    @Override
    public Map<String, Object> getPeriodComparisonReport(String factoryId, LocalDate period1Start, LocalDate period1End,
                                                         LocalDate period2Start, LocalDate period2End) {
        log.info("获取周期对比报表: factoryId={}, period1={}-{}, period2={}-{}",
                factoryId, period1Start, period1End, period2Start, period2End);
        Map<String, Object> report = new HashMap<>();
        BigDecimal output1 = productionPlanRepository.calculateOutputBetweenDates(
                factoryId, period1Start.atStartOfDay(), period1End.atTime(23, 59, 59));
        BigDecimal cost1 = totalCostFor(factoryId, period1Start.atStartOfDay(), period1End.atTime(23, 59, 59), report);
        Map<String, Object> period1Data = new HashMap<>();
        period1Data.put("output", output1);
        period1Data.put("cost", cost1);
        report.put("period1", period1Data);
        BigDecimal output2 = productionPlanRepository.calculateOutputBetweenDates(
                factoryId, period2Start.atStartOfDay(), period2End.atTime(23, 59, 59));
        BigDecimal cost2 = totalCostFor(factoryId, period2Start.atStartOfDay(), period2End.atTime(23, 59, 59), report);
        Map<String, Object> period2Data = new HashMap<>();
        period2Data.put("output", output2);
        period2Data.put("cost", cost2);
        report.put("period2", period2Data);
        Map<String, Object> comparison = new HashMap<>();
        if (output1 != null && output1.compareTo(BigDecimal.ZERO) > 0 && output2 != null) {
            BigDecimal outputChange = output2.subtract(output1).divide(output1, 4, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100));
            comparison.put("outputChangeRate", outputChange);
        } else {
            comparison.put("outputChangeRate", null);
        }
        if (cost1 != null && cost1.compareTo(BigDecimal.ZERO) > 0 && cost2 != null) {
            BigDecimal costChange = cost2.subtract(cost1).divide(cost1, 4, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100));
            comparison.put("costChangeRate", costChange);
        } else {
            comparison.put("costChangeRate", null);
        }
        report.put("comparison", comparison);
        return report;
    }

    @Override
    public Map<String, Object> getForecastReport(String factoryId, String type, Integer days) {
        log.info("获取预测报表(AI增强): factoryId={}, type={}, days={}", factoryId, type, days);
        Map<String, Object> report = new HashMap<>();

        LocalDate today = LocalDate.now();
        if ("cost".equalsIgnoreCase(type) && OperationalCostVisibility.masked(priceMaskResolver)) {
            return Map.of("type", type, "forecastDays", days, "amountsHidden", true,
                    "message", OperationalCostVisibility.notice());
        }
        int historicalDays = 30;
        List<Map<String, Object>> historicalData = new ArrayList<>();
        BigDecimal totalHistorical = BigDecimal.ZERO;
        // 工艺保密: 成本历史按调用者只算他能看的计划 (一次取全区间, 按天分); 返回给页面 / 工具 / AI 的都是这一份
        com.cretas.aims.service.processsecret.ProcessSecretPlanCosts visibleCosts = "cost".equals(type) ? visiblePlanCosts(factoryId,
                today.minusDays(historicalDays - 1).atStartOfDay(), today.atTime(23, 59, 59), true) : null;
        markPartial(report, visibleCosts);

        for (int i = historicalDays - 1; i >= 0; i--) {
            LocalDate date = today.minusDays(i);
            BigDecimal value = BigDecimal.ZERO;
            if ("production".equals(type)) {
                value = productionPlanRepository.calculateOutputBetweenDates(
                        factoryId, date.atStartOfDay(), date.atTime(23, 59, 59));
            } else if ("cost".equals(type)) {
                value = visibleCosts != null ? visibleCosts.totalByDay().get(date)
                        : productionPlanRepository.calculateTotalCostBetweenDates(
                                factoryId, date.atStartOfDay(), date.atTime(23, 59, 59));
            }
            if (value == null) value = BigDecimal.ZERO;
            totalHistorical = totalHistorical.add(value);
            Map<String, Object> dataPoint = new HashMap<>();
            dataPoint.put("date", date.toString());
            dataPoint.put("value", value);
            historicalData.add(dataPoint);
        }

        BigDecimal dailyAverage = totalHistorical.divide(BigDecimal.valueOf(historicalDays), 2, RoundingMode.HALF_UP);

        try {
            // 工艺保密: 历史值已按调用者只算他能看的计划, 发给 AI 的就是这一份
            List<Map<String, Object>> aiHistorical = historicalData;
            BigDecimal aiTotal = totalHistorical;
            BigDecimal aiAverage = dailyAverage;
            String secretNote = report.get("processSecretNote") instanceof String note ? note + "\n" : "";
            Map<String, Object> aiContext = new HashMap<>();
            aiContext.put("factoryId", factoryId);
            aiContext.put("forecastType", type);
            aiContext.put("forecastDays", days);
            aiContext.put("historicalData", aiHistorical);
            aiContext.put("dailyAverage", aiAverage);
            aiContext.put("totalHistorical", aiTotal);

            String aiMessage = String.format(
                "基于以下%d天的历史数据进行%s预测分析，预测未来%d天的趋势：\n" +
                "- 历史数据总计：%.2f\n" +
                "- 日均值：%.2f\n%s" +
                "请分析数据趋势，识别周期性规律，并给出预测建议。",
                historicalDays, "production".equals(type) ? "产量" : "成本", days,
                aiTotal.doubleValue(), aiAverage.doubleValue(), secretNote
            );
            Map<String, Object> aiResult = aiAnalysisService.analyzeCost(
                factoryId, "forecast_" + type, aiContext, null, aiMessage
            );
            if (Boolean.TRUE.equals(aiResult.get("success"))) {
                report.put("aiAnalysis", aiResult.get("aiAnalysis"));
                report.put("reasoningContent", aiResult.get("reasoningContent"));
                report.put("method", "AI Enhanced Forecast");
            }
        } catch (Exception e) {
            log.warn("AI预测服务暂时不可用，使用基础预测: {}", e.getMessage());
            report.put("method", "Linear Average (AI Fallback)");
        }

        List<Map<String, Object>> forecastData = new ArrayList<>();
        for (int i = 1; i <= days; i++) {
            Map<String, Object> forecast = new HashMap<>();
            forecast.put("date", today.plusDays(i).toString());
            forecast.put("value", dailyAverage);
            // ⛔ 原来固定写 75 —— 一个**每个预测点都一样**的「置信度」不是置信度。
            //    没有区间估计就别报置信度。
            forecast.put("confidence", null);
            forecastData.add(forecast);
        }

        report.put("type", type);
        report.put("forecastDays", days);
        report.put("forecastData", forecastData);
        report.put("historicalSummary", Map.of(
            "days", historicalDays,
            "total", totalHistorical,
            "average", dailyAverage
        ));
        return report;
    }

    // ==================== Dashboard 委托 (ProcessingService) ====================

    /**
     * ⚠️ {@code period} 当前被<b>丢弃</b> —— 下游的
     * {@code processingService.getDashboardOverview(factoryId)} 根本没有这个参数，
     * 返回的永远是<b>当日</b>口径（响应里 {@code period} 恒为 {@code "today"}）。
     *
     * <p>2026-08-29 逐屏走查实测 F006：传 {@code today} / {@code week} / {@code month}
     * 三次返回的 {@code summary} <b>完全相同</b>。而 App 端当时传的是
     * {@code week}，屏上还写着「统计周期: 近7天」—— 一句给六张卡背书的假标签。
     *
     * <p>⬛ 保留参数是为了不改对外契约；要真支持时间窗口得改
     * {@code ProcessingServiceImpl} 里那一整组查询，<b>那需要它自己的一轮验证</b>，
     * —— 不搭在走查修复里。（登记是留痕，不是豁免。）
     */
    @Override
    public Map<String, Object> getDashboardOverview(String factoryId, String period) {
        log.info("获取生产概览Dashboard (委托ProcessingService, period 暂不生效): factoryId={}, period={}",
                factoryId, period);
        return processingService.getDashboardOverview(factoryId);
    }

    @Override
    public Map<String, Object> getProductionDashboard(String factoryId, String period) {
        log.info("获取生产统计Dashboard (委托ProcessingService): factoryId={}, period={}", factoryId, period);
        return processingService.getProductionStatistics(factoryId, period);
    }

    @Override
    public Map<String, Object> getQualityDashboard(String factoryId) {
        log.info("获取质量Dashboard (委托ProcessingService): factoryId={}", factoryId);
        return processingService.getQualityDashboard(factoryId);
    }

    @Override
    public Map<String, Object> getEquipmentDashboard(String factoryId) {
        log.info("获取设备Dashboard (委托ProcessingService): factoryId={}", factoryId);
        return processingService.getEquipmentDashboard(factoryId);
    }

    @Override
    public Map<String, Object> getAlertsDashboard(String factoryId, String period) {
        log.info("获取告警Dashboard (委托ProcessingService): factoryId={}, period={}", factoryId, period);
        return processingService.getAlertsDashboard(factoryId);
    }

    @Override
    public Map<String, Object> getTrendsDashboard(String factoryId, String period, String metric, Integer days) {
        log.info("获取趋势Dashboard (委托ProcessingService): factoryId={}, period={}, metric={}, days={}",
                factoryId, period, metric, days);
        return processingService.getTrendAnalysis(factoryId, metric, resolveTrendDays(period, days));
    }

    /**
     * 趋势回看天数: 显式 days 优先; 没传时按 period 推导 (原来控制器给 days 默认 30、period 被丢弃,
     * 前端选「全部历史」(period=year) 也只拿到最近 30 天)。period 认不出按 30 天。
     */
    static Integer resolveTrendDays(String period, Integer days) {
        if (days != null && days > 0) return days;
        if (period == null) return 30;
        return switch (period.trim().toLowerCase()) {
            case "week" -> 7;
            case "quarter" -> 90;
            case "year" -> 365;
            default -> 30;
        };
    }

    // ==================== 生产统计报表 ====================

    @Override
    @Cacheable(value = "productionByProduct", key = "#factoryId + '_' + #startDate + '_' + #endDate", unless = "#result == null || #result.isEmpty()")
    public List<ProductionByProductDTO> getProductionByProduct(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("按产品统计生产数量: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);

        LocalDate effectiveStartDate = startDate;
        LocalDate effectiveEndDate = endDate;

        if (effectiveStartDate == null || effectiveEndDate == null) {
            LocalDate today = LocalDate.now();
            effectiveStartDate = today.with(java.time.DayOfWeek.MONDAY);
            effectiveEndDate = today;
        }

        LocalDateTime startTime = effectiveStartDate.atStartOfDay();
        LocalDateTime endTime = effectiveEndDate.plusDays(1).atStartOfDay();

        List<Object[]> results = productionBatchRepository.findProductionByProduct(factoryId, startTime, endTime);

        List<ProductionByProductDTO> dtoList = new ArrayList<>();
        for (Object[] row : results) {
            String productTypeId = (String) row[0];
            String productName = (String) row[1];
            BigDecimal totalQuantity = (BigDecimal) row[2];
            String unit = (String) row[3];

            if (productName == null || productName.isEmpty()) {
                productName = "未知产品";
            }

            ProductionByProductDTO dto = ProductionByProductDTO.builder()
                    .productTypeId(productTypeId)
                    .productName(productName)
                    .totalQuantity(totalQuantity != null ? totalQuantity : BigDecimal.ZERO)
                    .unit(unit != null ? unit : "kg")
                    .build();
            dtoList.add(dto);
        }

        log.info("按产品统计完成: factoryId={}, 产品数量={}", factoryId, dtoList.size());
        return dtoList;
    }

    // ==================== 专项报表 (2026-01-14) ====================

    @Override
    @Cacheable(value = "oeeReport", key = "#factoryId + '_' + #startDate + '_' + #endDate", unless = "#result == null")
    public OeeReportDTO getOeeReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取OEE报表: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);

        LocalDateTime startTime = startDate.atStartOfDay();
        LocalDateTime endTime = endDate.plusDays(1).atStartOfDay();

        List<ProductionBatch> batches = productionBatchRepository.findByFactoryIdAndCreatedAtBetween(
                factoryId, startTime, endTime);

        BigDecimal totalPlannedQuantity = BigDecimal.ZERO;
        BigDecimal totalActualQuantity = BigDecimal.ZERO;
        BigDecimal totalGoodQuantity = BigDecimal.ZERO;
        BigDecimal qualityBaseQuantity = BigDecimal.ZERO;
        int batchesReportingGood = 0;

        for (ProductionBatch batch : batches) {
            if (batch.getPlannedQuantity() != null) {
                totalPlannedQuantity = totalPlannedQuantity.add(batch.getPlannedQuantity());
            }
            if (batch.getActualQuantity() != null) {
                totalActualQuantity = totalActualQuantity.add(batch.getActualQuantity());
            }
            // ⛔ 原来良品 = 产出 × 0.95 —— 编出来的常量, 良品率恒 95%。
            //    改读批次真实报的良品数; 分母只取同时报了良品的那些批次的产出,
            //    没报良品的批次不进良品率 (不当 0 也不当 100%)。
            if (batch.getActualQuantity() != null && batch.getGoodQuantity() != null) {
                totalGoodQuantity = totalGoodQuantity.add(batch.getGoodQuantity());
                qualityBaseQuantity = qualityBaseQuantity.add(batch.getActualQuantity());
                batchesReportingGood++;
            }
        }

        List<FactoryEquipment> equipments = equipmentRepository.findByFactoryId(factoryId);
        long totalRunningHours = 0;
        long totalEquipment = equipments.size();

        // 🔴 「一台设备都没上报运行时长」和「设备确实全停」在原来的写法里是**同一个 0**。
        //    实测 F006: 8 台设备 totalRunningHours 全为 null -> 可用率 0% -> OEE 0.0,
        //    屏上读起来是「设备全停」, 而真相是这项数据没有采集。
        //    ⇒ 数一下有几台真的报了数; 一台都没有就是 null。
        long equipmentsReportingHours = 0;
        for (FactoryEquipment eq : equipments) {
            if (eq.getTotalRunningHours() != null) {
                totalRunningHours += eq.getTotalRunningHours();
                equipmentsReportingHours++;
            }
        }

        // ⛔ 原来写死 `* 8` —— 又一个编出来的工作日长度(与产能利用率那处的
        //    `totalDays * 8` 同源, 那处已改)。用工厂真实配置的工时; 没配就算不出来。
        Integer oeeWorkingHours = factorySettingsRepository.findByFactoryId(factoryId)
                .map(FactorySettings::getWorkingHours)
                .filter(h -> h > 0)
                .orElse(null);
        long plannedHours = oeeWorkingHours == null ? 0
                : (long) ChronoUnit.DAYS.between(startDate, endDate) * oeeWorkingHours * totalEquipment;
        // OEE 三因子(可用率/性能率/良品率)均为比率, 定义上 <=100%. 比值可能 >100%
        // (设备实跑 >8h/天 → availability>100; 超产 actual>planned → performance>100),
        // 不封顶会让 OEE = a*p*q/10000 算出 >100% 的不可能值, 且 *Loss 字段变负数. 一律 clamp 到 100.
        BigDecimal hundred = new BigDecimal("100");
        // 没有排产工时 / 没有计划量 / 没有产出时, 这三个因子【算不出来】。
        // 返回 null(诚实空)而不是一个好看的常量 —— 常量会被前端当成真实读数画进仪表盘,
        // 而 null 会走到 MetricItem 的 "--" 分支。⛔ 也不能返 0: 0% 在比率语境里是合法读数。
        // 三个前提缺任一都算不出来: 有排产工时 / 有设备 / **至少一台上报过运行时长**。
        BigDecimal availability = (plannedHours > 0 && equipmentsReportingHours > 0) ?
                new BigDecimal(totalRunningHours).divide(new BigDecimal(plannedHours), 4, RoundingMode.HALF_UP)
                        .multiply(hundred).min(hundred) : null;

        BigDecimal performance = totalPlannedQuantity.compareTo(BigDecimal.ZERO) > 0 ?
                totalActualQuantity.divide(totalPlannedQuantity, 4, RoundingMode.HALF_UP)
                        .multiply(hundred).min(hundred) : null;

        BigDecimal quality = qualityBaseQuantity.compareTo(BigDecimal.ZERO) > 0 ?
                totalGoodQuantity.divide(qualityBaseQuantity, 4, RoundingMode.HALF_UP)
                        .multiply(hundred).min(hundred) : null;

        // 三因子缺任意一个, OEE 就没有定义 —— 用剩下两个乘出来的数没有意义。
        BigDecimal oee = (availability != null && performance != null && quality != null) ?
                availability.multiply(performance).multiply(quality)
                        .divide(new BigDecimal("10000"), 2, RoundingMode.HALF_UP) : null;

        return OeeReportDTO.builder()
                .factoryId(factoryId)
                .startDate(startDate)
                .endDate(endDate)
                .oeeValue(oee)
                .oeeGrade(OeeReportDTO.calculateGrade(oee))
                .availability(scaleOrNull(availability))
                .performance(scaleOrNull(performance))
                .quality(scaleOrNull(quality))
                .plannedProductionTime(plannedHours * 60)
                .actualRunTime(totalRunningHours * 60)
                // 防负: 设备实跑 >8h/天 时 totalRunningHours 可超 plannedHours → 停机为负 (物理不可能)。
                // 与 availability 的 .min(hundred) 封顶对齐, 停机量封到 0 下限。
                .downtime(Math.max(0, plannedHours - totalRunningHours) * 60)
                .totalOutput(totalActualQuantity)
                // 一个批次都没报良品数 ⇒ 良品/不良品都不知道, 为 null (⛔ 不是 0)
                .goodOutput(batchesReportingGood == 0 ? null
                        : totalGoodQuantity.setScale(2, RoundingMode.HALF_UP))
                .defectOutput(batchesReportingGood == 0 ? null
                        : qualityBaseQuantity.subtract(totalGoodQuantity).setScale(2, RoundingMode.HALF_UP))
                .availabilityLoss(lossOrNull(availability))
                .performanceLoss(lossOrNull(performance))
                .qualityLoss(lossOrNull(quality))
                .build();
    }

    @Override
    // 工艺保密: 结果按调用者裁剪 ⇒ 共享缓存键带调用者保密档位 (本厂没有保密产品时档位为空串)
    @Cacheable(value = "costVarianceReport", key = "#factoryId + '_' + #startDate + '_' + #endDate + '_' + @processSecretLlmCostScope.accessTier(#factoryId)", unless = "#result == null")
    public CostVarianceReportDTO getCostVarianceReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        return buildCostVarianceReport(factoryId, startDate, endDate, null);
    }

    /**
     * 只看一个产品 (AI 工具 report_cost_variance 按产品查): 只从数据库读这个产品的批次。
     * ⛔ 不取全厂再筛: 读到的每个批次都会记进工艺保密读数 (ProcessSecretReadTracker), 别的保密产品的批次
     * 被读到、却不在输出里, 出口会把整份按受限处理, 非保密产品的成本也被遮 (2026-11-03 清点 A5)。
     * 本产品的批次照常打标 —— 保密产品的读数照样进 AI 访问审计; 与保密产品同计划的兄弟产出照样按计划遮。
     * 不缓存: 缓存命中时不读库, 审计就记不到这次读了保密产品。
     */
    @Override
    public CostVarianceReportDTO getCostVarianceReport(String factoryId, LocalDate startDate, LocalDate endDate,
                                                       String productTypeId) {
        if (productTypeId == null || productTypeId.isBlank()) {
            return getCostVarianceReport(factoryId, startDate, endDate);
        }
        return buildCostVarianceReport(factoryId, startDate, endDate, productTypeId);
    }

    private CostVarianceReportDTO buildCostVarianceReport(String factoryId, LocalDate startDate, LocalDate endDate,
                                                          String productTypeId) {
        log.info("获取成本差异报表: factoryId={}, startDate={}, endDate={}, productTypeId={}",
                factoryId, startDate, endDate, productTypeId);

        LocalDateTime startTime = startDate.atStartOfDay();
        LocalDateTime endTime = endDate.plusDays(1).atStartOfDay();

        List<ProductionBatch> batches = productTypeId == null
                ? productionBatchRepository.findByFactoryIdAndCreatedAtBetween(factoryId, startTime, endTime)
                : productionBatchRepository.findByFactoryIdAndProductTypeIdAndCreatedAtBetween(
                        factoryId, productTypeId, startTime, endTime);

        BigDecimal totalActualCost = BigDecimal.ZERO;
        int batchCount = batches.size();
        // 工艺保密: 无权调用者的实际成本只算他能看的批次 (数量照常), 保密产品的单位成本不给
        com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Excluded hidden = llmCostScope.forCurrentCaller(factoryId);
        Set<String> hiddenProducts = new LinkedHashSet<>();
        int hiddenBatches = 0;

        Map<String, List<ProductionBatch>> productBatches = new HashMap<>();
        for (ProductionBatch batch : batches) {
            String productId = batch.getProductTypeId() != null ? batch.getProductTypeId() : "UNKNOWN";
            productBatches.computeIfAbsent(productId, k -> new ArrayList<>()).add(batch);
            if (hidden.coversBatch(batch.getProductTypeId(), batch.getProductionPlanId())) {
                hiddenBatches++;
                hiddenProducts.addAll(hidden.protectedBehind(batch.getProductTypeId(),
                        batch.getProductionPlanId() == null ? List.of() : List.of(batch.getProductionPlanId())));
                continue;
            }
            if (batch.getTotalCost() != null) {
                totalActualCost = totalActualCost.add(batch.getTotalCost());
            }
        }

        // 食品 DAG 缺口 09 (Steve 2026-11-03): 标准成本 = 计划锁定配方的标准用量 × 开计划时物料单价快照,
        //    逐计划算 (PlanCostVarianceService), 这里只汇总。合计只含「能完整比较」的部分 ——
        //    无快照 / 快照缺价 / 没产出的那些如实说无法比较, ⛔ 不按 0 计入, 也 ⛔ 不回到「实际 × 0.95」。
        //    ⚠️ 差异率为 null 时 KpiMetricsDTO.calculateOverallScore 把成本这一维排除出加权 (见 getKpiMetricsDTO)。
        Map<String, PlanCostVarianceDTO> planVariances = new LinkedHashMap<>();
        if (planCostVarianceService != null) {
            for (ProductionBatch batch : batches) {
                String planId = batch.getProductionPlanId();
                if (planId == null || planVariances.containsKey(planId)
                        || hidden.coversBatch(batch.getProductTypeId(), planId)) {
                    continue;
                }
                try {
                    PlanCostVarianceDTO pv = planCostVarianceService.computeForPlan(factoryId, planId, false);
                    pv.setLines(new ArrayList<>()); // 期间报表只给摘要, 明细走单计划接口
                    planVariances.put(planId, pv);
                } catch (RuntimeException e) {
                    log.warn("计划 {} 成本差异算不出, 记为无法比较: {}", planId, e.getMessage());
                }
            }
        }
        List<PlanCostVarianceDTO> comparedPlans = planVariances.values().stream()
                .filter(PlanCostVarianceDTO::isComparable).toList();
        boolean anyComparable = !comparedPlans.isEmpty();
        BigDecimal totalBomCost = anyComparable ? sumOf(comparedPlans, PlanCostVarianceDTO::getStandardCost) : null;
        BigDecimal comparedActual = anyComparable ? sumOf(comparedPlans, PlanCostVarianceDTO::getActualCost) : null;
        BigDecimal totalVariance = anyComparable ? comparedActual.subtract(totalBomCost) : null;
        BigDecimal varianceRate = anyComparable && totalBomCost.signum() > 0
                ? totalVariance.multiply(new BigDecimal("100")).divide(totalBomCost, 2, RoundingMode.HALF_UP) : null;
        BigDecimal priceVariance = anyComparable ? sumOf(comparedPlans, PlanCostVarianceDTO::getPriceVariance) : null;
        BigDecimal usageVariance = anyComparable ? sumOf(comparedPlans, PlanCostVarianceDTO::getUsageVariance) : null;
        BigDecimal substituteVariance = anyComparable ? sumOf(comparedPlans, PlanCostVarianceDTO::getSubstituteVariance) : null;
        BigDecimal laborVariance = sumOrNull(comparedPlans, PlanCostVarianceDTO::getLaborVariance);
        // 回料差 (缺口 09 补齐): 没有任何计划有可比回料 → null (⛔ 不报 ¥0); 材料差含回料差, 材料 + 人工 = 合计差
        BigDecimal reworkVariance = sumOrNull(comparedPlans, PlanCostVarianceDTO::getReworkVariance);
        int partialPlans = (int) comparedPlans.stream().filter(p -> p.getIncomparableItemCount() > 0).count();
        String reportReason = !anyComparable
                ? (planVariances.isEmpty() ? CostVarianceReportDTO.NO_INDEPENDENT_STANDARD_REASON
                        : "所选期间的计划都无法比较 (无标准成本快照 / 快照缺单价 / 还没产出), 见各计划原因")
                : partialPlans > 0 || comparedPlans.size() < planVariances.size()
                        ? "合计只含能完整比较的部分: " + (planVariances.size() - comparedPlans.size()) + " 个计划无法比较, "
                                + partialPlans + " 个计划有部分项无法比较"
                        : null;

        List<CostVarianceReportDTO.ProductCostVariance> productVariances = new ArrayList<>();
        for (Map.Entry<String, List<ProductionBatch>> entry : productBatches.entrySet()) {
            List<ProductionBatch> productBatchList = entry.getValue();
            if (!productBatchList.isEmpty()) {
                ProductionBatch firstBatch = productBatchList.get(0);

                BigDecimal prodQuantity = productBatchList.stream()
                        .map(b -> b.getActualQuantity() != null ? b.getActualQuantity() : BigDecimal.ZERO)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                // 工艺保密: 单位成本只用调用者能看的批次; 一个都看不到就不给 (数量照常)
                List<ProductionBatch> visibleBatchList = productBatchList.stream()
                        .filter(b -> !hidden.coversBatch(b.getProductTypeId(), b.getProductionPlanId()))
                        .collect(Collectors.toList());
                BigDecimal visibleQuantity = visibleBatchList.stream()
                        .map(b -> b.getActualQuantity() != null ? b.getActualQuantity() : BigDecimal.ZERO)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                BigDecimal prodActualCost = visibleBatchList.stream()
                        .map(b -> b.getTotalCost() != null ? b.getTotalCost() : BigDecimal.ZERO)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);

                // 实际单位成本是真实读数; 没有产量时算不出来 —— ⛔ 不是 0。
                BigDecimal unitActualCost = visibleQuantity.compareTo(BigDecimal.ZERO) > 0 ?
                        prodActualCost.divide(visibleQuantity, 4, RoundingMode.HALF_UP) : null;

                // 这个产品的可比计划 (计划主产品 = 本产品)
                List<PlanCostVarianceDTO> productPlans = comparedPlans.stream()
                        .filter(pv -> entry.getKey().equals(pv.getProductTypeId())).toList();
                boolean productComparable = !productPlans.isEmpty();
                BigDecimal prodStd = productComparable ? sumOf(productPlans, PlanCostVarianceDTO::getStandardCost) : null;
                BigDecimal prodVar = productComparable
                        ? sumOf(productPlans, PlanCostVarianceDTO::getActualCost).subtract(prodStd) : null;
                BigDecimal prodOutput = productComparable ? sumOf(productPlans, PlanCostVarianceDTO::getOutputQuantity) : null;
                BigDecimal prodMaterialVar = productComparable ? sumOf(productPlans, PlanCostVarianceDTO::getPriceVariance)
                        .add(sumOf(productPlans, PlanCostVarianceDTO::getUsageVariance))
                        .add(sumOf(productPlans, PlanCostVarianceDTO::getSubstituteVariance))
                        .add(sumOf(productPlans, PlanCostVarianceDTO::getReworkVariance)) : null;
                BigDecimal prodReworkVar = sumOrNull(productPlans, PlanCostVarianceDTO::getReworkVariance);
                BigDecimal prodLaborVar = sumOrNull(productPlans, PlanCostVarianceDTO::getLaborVariance);
                BigDecimal bomUnit = productComparable && prodOutput.signum() > 0
                        ? prodStd.divide(prodOutput, 4, RoundingMode.HALF_UP) : null;

                productVariances.add(CostVarianceReportDTO.ProductCostVariance.builder()
                        .productTypeId(entry.getKey())
                        .productName(productVarianceName(factoryId, entry.getKey(), firstBatch))
                        .quantity(prodQuantity)
                        .bomUnitCost(bomUnit)
                        .actualUnitCost(scaleOrNull(unitActualCost))
                        .unitVariance(bomUnit == null ? null : prodVar.divide(prodOutput, 4, RoundingMode.HALF_UP))
                        .varianceRate(productComparable && prodStd.signum() > 0
                                ? prodVar.multiply(new BigDecimal("100")).divide(prodStd, 2, RoundingMode.HALF_UP) : null)
                        .totalVariance(scaleOrNull(prodVar))
                        .batchCount(productBatchList.size())
                        .varianceReason(productComparable ? varianceReasonOf(productPlans) : null)
                        .materialVariance(scaleOrNull(prodMaterialVar))
                        .reworkVariance(scaleOrNull(prodReworkVar))
                        .laborVariance(scaleOrNull(prodLaborVar))
                        .comparable(productComparable)
                        .comparabilityReason(productComparable ? null : productIncomparableReason(entry.getKey(), planVariances))
                        .build());
            }
        }

        List<CostVarianceReportDTO.ProductCostVariance> anomalyProducts =
                productVariances.stream()
                        .filter(p -> p.getVarianceRate() != null &&
                                p.getVarianceRate().abs().compareTo(new BigDecimal("5")) > 0)
                        .collect(Collectors.toList());

        return CostVarianceReportDTO.builder()
                .factoryId(factoryId)
                .startDate(startDate)
                .endDate(endDate)
                .comparable(anyComparable)
                .comparabilityReason(reportReason)
                .standardCostBasis(CostVarianceReportDTO.STANDARD_COST_BASIS)
                .totalBomCost(scaleOrNull(totalBomCost))
                .comparedActualCost(scaleOrNull(comparedActual))
                .totalActualCost(totalActualCost.setScale(2, RoundingMode.HALF_UP))
                .totalVariance(scaleOrNull(totalVariance))
                .totalVarianceRate(scaleOrNull(varianceRate))
                .varianceStatus(CostVarianceReportDTO.calculateStatus(varianceRate))
                .priceVariance(scaleOrNull(priceVariance))
                .usageVariance(scaleOrNull(usageVariance))
                .substituteVariance(scaleOrNull(substituteVariance))
                .materialVariance(anyComparable ? scaleOrNull(priceVariance.add(usageVariance).add(substituteVariance)
                        .add(reworkVariance == null ? BigDecimal.ZERO : reworkVariance)) : null)
                .reworkVariance(scaleOrNull(reworkVariance))
                .reworkStatus(periodReworkStatus(planVariances.values(), reworkVariance))
                .reworkSummary(periodReworkSummary(planVariances.values()))
                .laborVariance(scaleOrNull(laborVariance))
                .overheadVariance(null)
                .comparedPlanCount(comparedPlans.size())
                .incomparablePlanCount(planVariances.size() - comparedPlans.size())
                .planVariances(new ArrayList<>(planVariances.values()))
                .productCount(productBatches.size())
                .batchCount(batchCount)
                // ⛔ 原来是三个无条件写死的常量(60/25/15, 恰好合计 100)。它们看起来像一次
                //    成本结构分析的结论, 实际与 batches / totalActualCost 都没有关系。
                //    在成本按要素分摊落库之前, 一律为 null。
                .materialCostRatio(null)
                .laborCostRatio(null)
                .overheadCostRatio(null)
                .productVariances(productVariances)
                .anomalyProducts(anomalyProducts)
                .processSecretNote(hiddenBatches > 0 ? com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.note(hiddenProducts.size()) : null)
                .build();
    }

    private static BigDecimal sumOf(List<PlanCostVarianceDTO> plans,
                                    java.util.function.Function<PlanCostVarianceDTO, BigDecimal> field) {
        return plans.stream().map(field).filter(java.util.Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** 一个都没算出来 → null (人工差: 没有任何计划的人工可比时, ⛔ 不报 ¥0)。 */
    private static BigDecimal sumOrNull(List<PlanCostVarianceDTO> plans,
                                        java.util.function.Function<PlanCostVarianceDTO, BigDecimal> field) {
        return plans.stream().map(field).anyMatch(java.util.Objects::nonNull) ? sumOf(plans, field) : null;
    }

    /** 期间回料状态: 有计入合计的回料差就是 COMPARABLE, 否则按「有无法比较 > 只有内部转移 > 没有回料」说清。 */
    static String periodReworkStatus(java.util.Collection<PlanCostVarianceDTO> plans, BigDecimal reworkVariance) {
        if (reworkVariance != null) {
            return PlanCostVarianceDTO.REWORK_COMPARABLE;
        }
        if (plans.stream().anyMatch(p -> PlanCostVarianceDTO.REWORK_INCOMPARABLE.equals(p.getReworkStatus())
                || PlanCostVarianceDTO.REWORK_COMPARABLE.equals(p.getReworkStatus()))) {
            return PlanCostVarianceDTO.REWORK_INCOMPARABLE; // 有回料, 但没有一项进了合计
        }
        if (plans.stream().anyMatch(p -> PlanCostVarianceDTO.REWORK_INTERNAL_ONLY.equals(p.getReworkStatus()))) {
            return PlanCostVarianceDTO.REWORK_INTERNAL_ONLY;
        }
        return PlanCostVarianceDTO.REWORK_NONE;
    }

    /** 期间回料摘要: 「3 个计划有回料: 1 个回料差已计入合计, 2 个无法比较」。 */
    static String periodReworkSummary(java.util.Collection<PlanCostVarianceDTO> plans) {
        long counted = plans.stream().filter(p -> p.isComparable() && p.getReworkVariance() != null).count();
        long incomparable = plans.stream().filter(p -> PlanCostVarianceDTO.REWORK_INCOMPARABLE.equals(p.getReworkStatus())
                || (PlanCostVarianceDTO.REWORK_COMPARABLE.equals(p.getReworkStatus()) && !p.isComparable())).count();
        long internal = plans.stream().filter(p -> PlanCostVarianceDTO.REWORK_INTERNAL_ONLY.equals(p.getReworkStatus())).count();
        long total = counted + incomparable + internal;
        if (total == 0) {
            return "期间内没有回投或产出回料";
        }
        List<String> parts = new ArrayList<>();
        if (counted > 0) parts.add(counted + " 个回料差已计入合计");
        if (incomparable > 0) parts.add(incomparable + " 个回料差无法比较 (见各计划原因)");
        if (internal > 0) parts.add(internal + " 个只有本计划自产自用 (内部转移)");
        String text = total + " 个计划有回料: " + String.join(", ", parts);
        if (counted > 0 && incomparable > 0) {
            // 回投方和产出转出方可能只有一头进了合计 (另一头无法比较), 期间回料差不一定两相抵消
            text += "; 回投与产出转出可能只计入了一头, 期间回料差看不全";
        }
        return text;
    }

    /** 差异原因: 由实际算出的分项拼成 (⛔ 不再按 60/30/10 编)。 */
    static String varianceReasonOf(List<PlanCostVarianceDTO> plans) {
        List<String> parts = new ArrayList<>();
        appendVariancePart(parts, "价格差", sumOf(plans, PlanCostVarianceDTO::getPriceVariance));
        appendVariancePart(parts, "用量差", sumOf(plans, PlanCostVarianceDTO::getUsageVariance));
        appendVariancePart(parts, "替代料差", sumOf(plans, PlanCostVarianceDTO::getSubstituteVariance));
        appendVariancePart(parts, "人工差", sumOf(plans, PlanCostVarianceDTO::getLaborVariance));
        appendVariancePart(parts, "回料差", sumOf(plans, PlanCostVarianceDTO::getReworkVariance));
        return parts.isEmpty() ? "成本与标准一致" : String.join(", ", parts);
    }

    private static void appendVariancePart(List<String> parts, String label, BigDecimal value) {
        if (value != null && value.abs().compareTo(new BigDecimal("0.005")) >= 0) {
            parts.add(label + (value.signum() > 0 ? " +¥" : " −¥") + value.abs().setScale(2, RoundingMode.HALF_UP).toPlainString());
        }
    }

    /**
     * 「按产品」一行的显示名。⛔ 不直接取批次上冗余存的名字: 多产出计划的批次挂在内部原料锚点上, 那个名字是
     * {@code __RAW_WORKFLOW_OWNER__<原料id>} (统一验收 2026-11-10: 汇总层仍漏出占位符)。
     * 与计划明细同一份规则 (PlanCostVarianceService#productName → ScheduleProductNames); 查不到产品行时,
     * 批次名也要去掉占位前缀, 都没有才写「未知产品」。
     */
    private String productVarianceName(String factoryId, String productTypeId, ProductionBatch firstBatch) {
        String resolved = planCostVarianceService == null ? null
                : planCostVarianceService.productName(factoryId, productTypeId);
        if (resolved != null && !resolved.isBlank()) {
            return resolved;
        }
        String batchName = firstBatch.getProductName();
        if (batchName != null && batchName.startsWith(
                com.cretas.aims.service.scheduling.daily.ScheduleProductNames.RAW_OWNER_PREFIX)) {
            batchName = batchName.substring(
                    com.cretas.aims.service.scheduling.daily.ScheduleProductNames.RAW_OWNER_PREFIX.length());
        }
        return batchName != null && !batchName.isBlank() ? batchName : "未知产品";
    }

    private static String productIncomparableReason(String productTypeId, Map<String, PlanCostVarianceDTO> plans) {
        return plans.values().stream()
                .filter(pv -> productTypeId.equals(pv.getProductTypeId()))
                .map(PlanCostVarianceDTO::getComparabilityReason)
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .orElse(CostVarianceReportDTO.NO_INDEPENDENT_STANDARD_REASON);
    }

    @Override
    // 工艺保密: 内含按调用者裁剪的成本合计 ⇒ 缓存键带调用者保密档位
    @Cacheable(value = "kpiMetrics", key = "#factoryId + '_' + #date + '_' + @processSecretLlmCostScope.accessTier(#factoryId)", unless = "#result == null")
    public KpiMetricsDTO getKpiMetricsDTO(String factoryId, LocalDate date) {
        log.info("获取完整KPI指标: factoryId={}, date={}", factoryId, date);

        LocalDateTime dayEnd = date.plusDays(1).atStartOfDay();
        LocalDateTime monthStart = date.minusDays(30).atStartOfDay();

        OeeReportDTO oeeReport = getOeeReport(factoryId, date.minusDays(7), date);
        CostVarianceReportDTO costReport = getCostVarianceReport(factoryId, date.minusDays(30), date);

        BigDecimal totalOutput = productionPlanRepository.calculateOutputBetweenDates(
                factoryId, monthStart, dayEnd);
        BigDecimal plannedOutput = productionPlanRepository.calculatePlannedOutputBetweenDates(
                factoryId, monthStart, dayEnd);

        List<QualityInspection> inspections = qualityInspectionRepository.findByFactoryIdAndDateRange(
                factoryId, date.minusDays(30), date);
        long totalInspections = inspections.size();
        long passedInspections = inspections.stream()
                .filter(q -> "PASS".equalsIgnoreCase(q.getResult()) || "passed".equalsIgnoreCase(q.getResult()))
                .count();

        List<ShipmentRecord> shipments = shipmentRecordRepository.findByFactoryIdAndDateRange(
                factoryId, date.minusDays(30), date);
        long totalShipments = shipments.size();
        long onTimeShipments = shipments.stream()
                .filter(s -> "delivered".equalsIgnoreCase(s.getStatus()) || "shipped".equalsIgnoreCase(s.getStatus()))
                .count();

        List<FactoryEquipment> equipments = equipmentRepository.findByFactoryId(factoryId);
        long runningEquipment = equipments.stream()
                .filter(e -> "RUNNING".equals(e.getStatus()) || "运行中".equals(e.getStatus()))
                .count();

        long totalUsers = userRepository.countByFactoryId(factoryId);
        long activeUsers = userRepository.countActiveUsers(factoryId);

        BigDecimal safeOutput = totalOutput != null ? totalOutput : BigDecimal.ZERO;
        // 下面四个比率在没有对应事实时【算不出来】, 一律返 null(诚实空)。
        //
        // ⚠️ 这里原来分别兜底成 85 / 96 / 95 / 85 / 95, 于是一家一条数据都没有的工厂
        //    会读到「产出完成率 85% / 一次合格率 96% / 准时交付 95%」, 并且这些数还进了
        //    calculateOverallScore ⇒ 连「综合评分」都有一部分是拿编出来的输入算的。
        //    2026-08-28 逐屏走查在 F006 上实测到: 同一个 tab 里 KPIReport 说 OTIF 95%,
        //    而 OnTimeDeliveryReport 说「暂无OTIF数据」—— 说没有数据的那个才是对的。
        //
        // ⛔ 也不要兜底成 0: 0% 合格率是一个合法读数, 会被下游当成真值(见 measurement-and-wiring 形态 A¹⁰)。
        BigDecimal outputCompletionRate = plannedOutput != null && plannedOutput.compareTo(BigDecimal.ZERO) > 0
                && safeOutput.compareTo(BigDecimal.ZERO) > 0 ?
                safeOutput.divide(plannedOutput, 4, RoundingMode.HALF_UP).multiply(new BigDecimal("100")) :
                null;

        BigDecimal fpy = totalInspections > 0 ?
                new BigDecimal(passedInspections).divide(new BigDecimal(totalInspections), 4, RoundingMode.HALF_UP)
                        .multiply(new BigDecimal("100")) : null;

        BigDecimal otif = totalShipments > 0 ?
                new BigDecimal(onTimeShipments).divide(new BigDecimal(totalShipments), 4, RoundingMode.HALF_UP)
                        .multiply(new BigDecimal("100")) : null;

        // 单位成本 = 期间实际生产成本 / 期间产出. 无产出(如纯零售租户)或没有成本数据时返 null
        // (B484: 原来返 0, 页面把「没成本数据」显示成「单位成本 0.00 元」; 0 只留给真实为 0 的情况, 这里成本合计 ≤0 视为没有成本数据)。
        BigDecimal totalActualCost = costReport != null ? costReport.getTotalActualCost() : null;
        BigDecimal unitCost = (totalActualCost != null && totalActualCost.compareTo(BigDecimal.ZERO) > 0
                && safeOutput.compareTo(BigDecimal.ZERO) > 0) ?
                totalActualCost.divide(safeOutput, 2, RoundingMode.HALF_UP) : null;
        // 工艺保密: 成本只算了调用者能看的批次而产出是全厂的, 相除不是单位成本 —— 不给
        if (costReport != null && costReport.getProcessSecretNote() != null) unitCost = null;

        BigDecimal equipmentAvailability = equipments.size() > 0 ?
                new BigDecimal(runningEquipment).divide(new BigDecimal(equipments.size()), 4, RoundingMode.HALF_UP)
                        .multiply(new BigDecimal("100")) : null;

        BigDecimal attendanceRate = totalUsers > 0 ?
                new BigDecimal(activeUsers).divide(new BigDecimal(totalUsers), 4, RoundingMode.HALF_UP)
                        .multiply(new BigDecimal("100")) : null;

        // ===== KPI 补充指标 (真实计算, 无数据返 null 诚实空, 不造假; B484: 原来返 0, 页面显示成假零) =====
        // 平均生产周期(分钟): 已完成批次 end_time - start_time 均值
        Double avgCycleMin = productionBatchRepository.calculateAvgCycleTimeMinutes(factoryId, monthStart, dayEnd);
        BigDecimal avgCycleTime = avgCycleMin != null ?
                BigDecimal.valueOf(avgCycleMin).setScale(2, RoundingMode.HALF_UP) : null;

        // 平均交期(天): 已交付订单 交付日 - 下单日 均值
        Double avgLeadDays = salesOrderRepository.calculateAvgLeadTimeDays(factoryId, date.minusDays(30), date);
        BigDecimal avgLeadTime = avgLeadDays != null ?
                BigDecimal.valueOf(avgLeadDays).setScale(2, RoundingMode.HALF_UP) : null;

        // 返工率(%): 期间返工记录数 / 期间完成批次数
        long reworkCount = reworkRecordRepository.countByFactoryIdAndStartTimeBetween(factoryId, monthStart, dayEnd);
        long completedBatchCount = productionBatchRepository.countByFactoryIdAndStatusAndCreatedAtBetween(
                factoryId, ProductionBatchStatus.COMPLETED, monthStart, dayEnd);
        BigDecimal reworkRate = completedBatchCount > 0 ?
                new BigDecimal(reworkCount).divide(new BigDecimal(completedBatchCount), 4, RoundingMode.HALF_UP)
                        .multiply(new BigDecimal("100")).setScale(2, RoundingMode.HALF_UP) : null;

        // 订单满足率(%): 已完成订单 / 有效订单(非草稿/取消)
        List<SalesOrder> periodOrders = salesOrderRepository.findByFactoryIdAndDateRange(
                factoryId, date.minusDays(30), date);
        long activeOrders = periodOrders.stream()
                .filter(o -> o.getStatus() != SalesOrderStatus.DRAFT && o.getStatus() != SalesOrderStatus.CANCELLED)
                .count();
        long fulfilledOrders = periodOrders.stream()
                .filter(o -> o.getStatus() == SalesOrderStatus.COMPLETED)
                .count();
        BigDecimal orderFulfillmentRate = activeOrders > 0 ?
                new BigDecimal(fulfilledOrders).divide(new BigDecimal(activeOrders), 4, RoundingMode.HALF_UP)
                        .multiply(new BigDecimal("100")).setScale(2, RoundingMode.HALF_UP) : null;

        KpiMetricsDTO kpi = KpiMetricsDTO.builder()
                .factoryId(factoryId)
                .reportDate(date)
                .updatedAt(LocalDateTime.now())
                .oee(oeeReport.getOeeValue())
                .outputCompletionRate(scaleOrNull(outputCompletionRate))
                // 🔴 这里原来是 `oeeReport.getAvailability()` —— **产能利用率不是设备可用率**。
                //
                // 2026-08-29 逐屏走查实测, 同一个租户同一天:
                //     GET /reports/capacity-utilization  ->  averageUtilization = 2.3
                //     GET /reports/kpi-metrics           ->  capacityUtilization = 0.0
                // 老板在「报表」tab 看到 2.3%, 在「数据洞察」看到 0.0% —— 同一个名字两个数。
                //
                // 而且它根本不是两份实现: 同一个 DTO 里 `equipmentAvailability` 已经装了
                // availability 一次, 这里等于把**同一个量装第二次并挂上别的名字**。
                // ⇒ 形态 D 的一种更隐蔽的长相: 不是两份会漂, 是两个量共用一个标签。
                //
                // 真正的产能利用率在 getCapacityUtilizationReport 里(产线小时产能 × 工厂工时
                // 作分母), 那一份有来源、有口径说明。这里取它, 让两屏说同一件事。
                // ⚠️ 同类内部调用绕过 @Cacheable 代理 —— 只是不吃缓存, 结果一样。
                .capacityUtilization(capacityUtilizationFromReport(factoryId, date))
                .throughput(totalOutput != null ? totalOutput.divide(new BigDecimal("30"), 2, RoundingMode.HALF_UP) : null)
                .fpy(scaleOrNull(fpy))
                .overallQualityRate(oeeReport.getQuality())
                .scrapRate(lossOrNull(oeeReport.getQuality()))
                // 成本差异不可比较(缺独立标准成本)时为 null ⇒ calculateOverallScore 不计这一维:
                // ⛔ 不加分(原来 ×0.95 恒给 5.26% ⇒ 恒得 47.4 分), ⛔ 也不按 0 分记。
                .bomVarianceRate(Boolean.FALSE.equals(costReport.getComparable())
                        ? null : costReport.getTotalVarianceRate())
                .materialCostRatio(costReport.getMaterialCostRatio())
                .laborCostRatio(costReport.getLaborCostRatio())
                .overheadCostRatio(costReport.getOverheadCostRatio())
                .unitCost(unitCost)
                .avgCycleTime(avgCycleTime)
                .avgLeadTime(avgLeadTime)
                .reworkRate(reworkRate)
                .orderFulfillmentRate(orderFulfillmentRate)
                .otif(scaleOrNull(otif))
                .onTimeDeliveryRate(scaleOrNull(otif))
                .equipmentAvailability(scaleOrNull(equipmentAvailability))
                // ⛔ MTBF/MTTR 原来是两个写死的字面量(168 小时 / 2 小时), 与设备表、
                //    故障记录都没有任何关系 —— 那不是兜底, 是无条件编造。
                //    在有故障与维修工时的事实表之前, 这两项一律为 null(前端显示 "--")。
                .mtbf(null)
                .mttr(null)
                // 没有在岗人数 / 没有产出时人均产出算不出来 —— ⛔ 不是「人均 0」。
                .outputPerWorker(activeUsers > 0 && totalOutput != null ?
                        totalOutput.divide(new BigDecimal(activeUsers), 2, RoundingMode.HALF_UP) : null)
                .attendanceRate(scaleOrNull(attendanceRate))
                .build();

        kpi.setOverallScore(KpiMetricsDTO.calculateOverallScore(kpi));
        kpi.setScoreGrade(KpiMetricsDTO.calculateGrade(kpi.getOverallScore()));

        return kpi;
    }

    /**
     * 取「产能利用率」这一个数，口径与 {@link #getCapacityUtilizationReport} 完全一致。
     *
     * <p>存在的理由：KPI 那边原来拿 {@code oeeReport.getAvailability()} 当产能利用率，
     * 于是同一个租户同一天，「报表」tab 说 2.3%、「数据洞察」说 0.0%。
     * <b>同一个名字两个数</b>，而用户没有任何办法知道哪个是对的。
     *
     * <p>⛔ 不在这里重算一遍 —— 那就真成了两份，一定会漂。
     *
     * @return 平均产能利用率；算不出来时 {@code null}（⛔ 不是 0）
     */
    private BigDecimal capacityUtilizationFromReport(String factoryId, LocalDate date) {
        Map<String, Object> report = getCapacityUtilizationReport(factoryId, date.minusDays(30), date);
        Object value = report == null ? null : report.get("averageUtilization");
        if (value instanceof BigDecimal bd) {
            return bd;
        }
        if (value instanceof Number n) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        return null;
    }

    @Override
    @Cacheable(value = "capacityUtilization", key = "#factoryId + '_' + #startDate + '_' + #endDate", unless = "#result == null")
    public Map<String, Object> getCapacityUtilizationReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取产能利用率报表: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);

        Map<String, Object> report = new HashMap<>();
        report.put("factoryId", factoryId);
        report.put("startDate", startDate);
        report.put("endDate", endDate);

        List<FactoryEquipment> equipments = equipmentRepository.findByFactoryId(factoryId);
        int totalEquipment = equipments.size();

        // 「产能利用率」的分母必须是**这家工厂真实配置的产能**。
        //
        // 🔴 2026-08-29 逐屏走查实测: 这里原来写死 `new BigDecimal("1000")`,
        //    于是屏上那个「产能利用率」是 `当日产量 ÷ 1000`, 与这家工厂无关。
        //    F006 的真实值是 产线小时产能 50 × 工厂工时 10 = **500** —— 差一倍,
        //    线上读数 2026-08-24 output=21 报 2.1%, 真值是 4.2%。
        //
        // ⛔ 两个来源缺任何一个就返回 null(屏上说「算不出」),
        //    ⛔ 不许用 8 小时 / 1000 这类看起来合理的数顶上 —— 那正是这次要修的东西。
        Integer workingHours = factorySettingsRepository.findByFactoryId(factoryId)
                .map(FactorySettings::getWorkingHours)
                .filter(h -> h > 0)
                .orElse(null);
        BigDecimal hourlyCapacity = productionLineRepository.findActiveLinesByFactory(factoryId).stream()
                .map(ProductionLine::getHourlyCapacity)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (hourlyCapacity.compareTo(BigDecimal.ZERO) <= 0) {
            hourlyCapacity = null;
        }
        BigDecimal dailyCapacity = (workingHours == null || hourlyCapacity == null) ? null
                : hourlyCapacity.multiply(new BigDecimal(workingHours));

        List<Map<String, Object>> dailyUtilization = new ArrayList<>();
        long totalDays = ChronoUnit.DAYS.between(startDate, endDate) + 1;

        for (int i = 0; i < totalDays; i++) {
            LocalDate date = startDate.plusDays(i);
            LocalDateTime dayStart = date.atStartOfDay();
            LocalDateTime dayEnd = date.plusDays(1).atStartOfDay();

            BigDecimal dayOutput = productionPlanRepository.calculateOutputBetweenDates(
                    factoryId, dayStart, dayEnd);
            if (dayOutput == null) dayOutput = BigDecimal.ZERO;

            // ⛔ 没有真实日产能就**算不出**利用率 —— 不是 0, 也不是拿 1000 顶上。
            BigDecimal utilization = dailyCapacity == null ? null
                    : dayOutput.divide(dailyCapacity, 4, RoundingMode.HALF_UP)
                            .multiply(new BigDecimal("100"))
                            .min(new BigDecimal("100")).setScale(2, RoundingMode.HALF_UP);

            Map<String, Object> dayData = new HashMap<>();
            dayData.put("date", date.toString());
            dayData.put("dayOfWeek", date.getDayOfWeek().getValue());
            dayData.put("weekOfYear", date.get(java.time.temporal.WeekFields.ISO.weekOfYear()));
            dayData.put("output", dayOutput);
            dayData.put("utilization", utilization);
            dailyUtilization.add(dayData);
        }

        // 算不出来的天不参与平均; 一天都算不出就是 null, ⛔ 不是 0。
        List<BigDecimal> measuredDays = dailyUtilization.stream()
                .map(d -> (BigDecimal) d.get("utilization"))
                .filter(Objects::nonNull)
                .toList();
        BigDecimal avgUtilization = measuredDays.isEmpty() ? null
                : measuredDays.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                        .divide(new BigDecimal(measuredDays.size()), 2, RoundingMode.HALF_UP);

        List<Map<String, Object>> equipmentUtilization = new ArrayList<>();
        for (FactoryEquipment eq : equipments) {
            Map<String, Object> eqData = new HashMap<>();
            eqData.put("equipmentId", eq.getId());
            eqData.put("equipmentName", eq.getEquipmentName());
            eqData.put("status", eq.getStatus());
            // ⛔ 原来写的是 `totalDays * 8` —— 又一个编出来的工作日长度。
            //    用工厂真实配置的工时; 没配就算不出来(null), 不拿 8 顶。
            Integer runningHours = eq.getTotalRunningHours();
            Long plannedHours = workingHours == null ? null : Long.valueOf(totalDays * workingHours);
            BigDecimal eqUtilization = (runningHours == null || plannedHours == null || plannedHours <= 0) ? null
                    : new BigDecimal(runningHours).divide(new BigDecimal(plannedHours), 4, RoundingMode.HALF_UP)
                            .multiply(new BigDecimal("100"))
                            .min(new BigDecimal("100")).setScale(2, RoundingMode.HALF_UP);
            eqData.put("utilization", eqUtilization);
            equipmentUtilization.add(eqData);
        }

        report.put("totalEquipment", totalEquipment);
        report.put("averageUtilization", avgUtilization);
        report.put("dailyUtilization", dailyUtilization);
        report.put("equipmentUtilization", equipmentUtilization);
        // ⛔ 80% 这个「目标」在库里**没有任何来源** —— 它是被编出来的。
        //    发 null, 让屏上不画这条目标线, 而不是画一条假的。
        report.put("utilizationTarget", null);
        // 把分母的来源一起发下去 —— 读数要自己说清它是怎么算出来的。
        report.put("dailyCapacity", dailyCapacity);
        report.put("capacityBasis", dailyCapacity == null
                ? "未配置产能: 需要产线小时产能 + 工厂工时, 缺一不可"
                : String.format("产线小时产能合计 %s × 工厂工时 %d 小时", hourlyCapacity.toPlainString(), workingHours));
        return report;
    }

    @Override
    @Cacheable(value = "onTimeDelivery", key = "#factoryId + '_' + #startDate + '_' + #endDate", unless = "#result == null")
    public Map<String, Object> getOnTimeDeliveryReport(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取准时交付报表: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);

        Map<String, Object> report = new HashMap<>();
        report.put("factoryId", factoryId);
        report.put("startDate", startDate);
        report.put("endDate", endDate);

        List<ShipmentRecord> shipments = shipmentRecordRepository.findByFactoryIdAndDateRange(
                factoryId, startDate, endDate);

        int totalOrders = shipments.size();
        int onTimeOrders = 0;
        int inFullOrders = 0;
        int otifOrders = 0;

        List<Map<String, Object>> orderDetails = new ArrayList<>();
        for (ShipmentRecord shipment : shipments) {
            Map<String, Object> orderData = new HashMap<>();
            orderData.put("shipmentId", shipment.getId());
            orderData.put("orderNumber", shipment.getOrderNumber() != null ? shipment.getOrderNumber() : shipment.getShipmentNumber());
            orderData.put("shipmentDate", shipment.getShipmentDate());
            orderData.put("quantity", shipment.getQuantity());
            orderData.put("status", shipment.getStatus());

            boolean isOnTime = "delivered".equalsIgnoreCase(shipment.getStatus()) ||
                    "shipped".equalsIgnoreCase(shipment.getStatus());
            orderData.put("onTime", isOnTime);
            if (isOnTime) onTimeOrders++;

            boolean isInFull = shipment.getQuantity() != null && shipment.getQuantity().compareTo(BigDecimal.ZERO) > 0;
            orderData.put("inFull", isInFull);
            if (isInFull) inFullOrders++;

            boolean isOtif = isOnTime && isInFull;
            orderData.put("otif", isOtif);
            if (isOtif) otifOrders++;

            orderDetails.add(orderData);
        }

        // 🔴 这三个原来在 totalOrders == 0 时返回 **100** —— 一张订单都没有的期间
        //    被报成「准时交付率 100%」。实测 F006 2026-08-01~08-29:
        //    totalOrders=0 而 onTimeRate=100.0。
        //    ⇒ 没有分母就算不出来, 返回 null; 屏上说「没有订单」, ⛔ 不报满分。
        //    (报 0 同样是编的 —— 0% 在这里是「全部延误」这个合法读数。)
        BigDecimal onTimeRate = rateOrNull(onTimeOrders, totalOrders);
        BigDecimal inFullRate = rateOrNull(inFullOrders, totalOrders);
        BigDecimal otifRate = rateOrNull(otifOrders, totalOrders);

        List<Map<String, Object>> dailyTrend = new ArrayList<>();
        Map<LocalDate, List<ShipmentRecord>> dailyShipments = shipments.stream()
                .collect(Collectors.groupingBy(ShipmentRecord::getShipmentDate));

        for (LocalDate date = startDate; !date.isAfter(endDate); date = date.plusDays(1)) {
            Map<String, Object> dayData = new HashMap<>();
            dayData.put("date", date.toString());

            List<ShipmentRecord> dayShipments = dailyShipments.getOrDefault(date, Collections.emptyList());
            int dayTotal = dayShipments.size();
            int dayOnTime = (int) dayShipments.stream()
                    .filter(s -> "delivered".equalsIgnoreCase(s.getStatus()) ||
                            "shipped".equalsIgnoreCase(s.getStatus()))
                    .count();

            dayData.put("totalOrders", dayTotal);
            dayData.put("onTimeOrders", dayOnTime);
            // 同上: 没有发货的那一天不是「100% 准时」, 是**算不出来**。
            // 原来那份写法会让趋势图上每个空白日都长出一根满分柱子。
            dayData.put("otifRate", rateOrNull(dayOnTime, dayTotal));

            dailyTrend.add(dayData);
        }

        report.put("totalOrders", totalOrders);
        report.put("onTimeOrders", onTimeOrders);
        report.put("inFullOrders", inFullOrders);
        report.put("otifOrders", otifOrders);
        report.put("onTimeRate", onTimeRate);
        report.put("inFullRate", inFullRate);
        report.put("otifRate", otifRate);
        // ⛔ 原来写死 95 —— 与产能利用率那个写死的 80 同一族: 库里没有目标值的来源。
        report.put("target", null);
        report.put("dailyTrend", dailyTrend);
        // 🔴 必须包成 ArrayList —— ⛔ 不能直接放 subList 的返回值。
        //
        // 本方法带 @Cacheable("onTimeDelivery"), 结果整个进 Redis。
        // List.subList() 返回的是 java.util.ArrayList$SubList, 它**能被 Jackson 写出去,
        // 却读不回来**(没有无参构造):
        //
        //     SerializationException: Could not read JSON: Cannot construct instance of
        //     `java.util.ArrayList$SubList` (no Creators, like default constructor, exist)
        //       (through reference chain: java.util.HashMap["orderDetails"])
        //
        // ⚠️ 于是这是一个**自我投毒**的缓存: 第一次调用(未命中)成功, 顺手把毒条目写进去;
        //    此后每一次命中缓存都 500, 直到 TTL 过期。
        //    2026-08-29 逐屏走查实测: 同一屏先看到数据、几分钟后变成「暂无OTIF数据」——
        //    第一个打开这张报表的人, 把它给所有人弄坏了。
        //
        // ⛔ 「写出去成功」不等于「读得回来」。缓存的判据必须是**往返**。
        report.put("orderDetails",
                new ArrayList<>(orderDetails.subList(0, Math.min(20, orderDetails.size()))));
        return report;
    }

    /**
     * 比率类读数「算不出来」时的统一出口: 保持 null, ⛔ 不要变成 0。
     *
     * <p>0 在比率语境里是一个<b>合法读数</b>(0% 合格率 = 全部不合格), 下游分不清
     * 「我不知道」和「确实是 0」。前端 {@code MetricItem} 对 null 已经有 "--" 分支,
     * 对 0 则会画出一个红色的 0.0%。
     */
    /**
     * 成本读数: <b>有生产计划但成本列为空 ⇒ null（未录）</b>；没有计划 ⇒ 0（没生产，确实没花钱）。
     *
     * <p>⛔ 一律兜 0 会让「成本没录进来」和「这段期间没生产」变成同一个 ¥0，
     * 而前者在屏上读起来是<b>生产不花钱</b>。
     */
    private static BigDecimal costOrNull(BigDecimal value, boolean hasPlansInWindow) {
        if (value != null) {
            return value;
        }
        return hasPlansInWindow ? null : BigDecimal.ZERO;
    }

    /**
     * 比率 = 分子 / 分母 x 100; <b>分母为 0 时返回 null</b>。
     *
     * <p>⛔ 不要在这里兜 0 或 100 —— 两者在比率语境里都是**合法读数**
     * (0% = 全部延误; 100% = 全部准时), 下游分不清它们和「我不知道」。
     * 2026-08-29 实测: 原来分母为 0 时返回 100, 于是没有订单的期间报「准时率 100%」。
     */
    private static BigDecimal rateOrNull(long numerator, long denominator) {
        if (denominator <= 0) {
            return null;
        }
        return new BigDecimal(numerator)
                .divide(new BigDecimal(denominator), 4, RoundingMode.HALF_UP)
                .multiply(new BigDecimal("100"))
                .setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal scaleOrNull(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.HALF_UP);
    }

    /** 损失率 = 100 - 该因子; 因子算不出来时损失率同样没有定义。 */
    private static BigDecimal lossOrNull(BigDecimal rate) {
        return rate == null ? null : new BigDecimal("100").subtract(rate).setScale(2, RoundingMode.HALF_UP);
    }
}
