package com.cretas.aims.service.impl;

import com.cretas.aims.dto.WorkReportSubmitRequest;
import com.cretas.aims.dto.WorkReportResponse;
import com.cretas.aims.service.report.WorkReportResponseMapper;
import com.cretas.aims.entity.BatchWorkSession;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.enums.ReportMode;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.event.BatchCompletedEvent;
import com.cretas.aims.repository.BatchWorkSessionRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.UnitConversionContext;
import com.cretas.aims.service.unit.UnitConversionResult;
import com.cretas.aims.service.unit.UnitNormalizationResult;
import com.cretas.aims.service.unit.UnitUsageScene;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class WorkReportingServiceImpl {

    private final ProductionReportRepository reportRepository;
    private final BatchWorkSessionRepository batchWorkSessionRepository;
    private final ProductionBatchRepository productionBatchRepository;
    private final UserRepository userRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final UnitContractService unitContractService;
    /** 补录窗口 (纪律排查 A14): 报工日期与其它报工入口同一个工厂级口径。final = 构造期必有, 不允许静默跳过。 */
    private final com.cretas.aims.util.BackdateWindowValidator backdateWindowValidator;

    /**
     * 提交报工
     */
    @Transactional
    public WorkReportResponse submitReport(String factoryId, Long workerId, WorkReportSubmitRequest request) {
        log.info("提交报工: factoryId={}, workerId={}, type={}", factoryId, workerId, request.getReportType());

        // 工厂 App 的两类报工字段不同：产量报工不强制工时，工时报工不虚构产量。
        String reportType = request.getReportType();
        if (!"PROGRESS".equals(reportType) && !"HOURS".equals(reportType)) {
            throw new BusinessException(400, "不支持的报工类型: " + reportType)
                    .withHint("请选择产量报工(PROGRESS)或工时报工(HOURS)").withHintTarget("reportType");
        }

        // P0-15: 报工模式差异化校验
        ReportMode mode = request.getReportMode() != null ? request.getReportMode() : ReportMode.MODE_1;
        if ("PROGRESS".equals(reportType)
                && (request.getOutputQuantity() == null || request.getOutputQuantity().signum() <= 0)) {
            throw new BusinessException(400, "产量(outputQuantity)必填且>0")
                    .withHint("请输入大于 0 的本次报工产量").withHintTarget("outputQuantity");
        }
        if ("HOURS".equals(reportType)
                && (request.getTotalWorkMinutes() == null || request.getTotalWorkMinutes() <= 0)) {
            throw new BusinessException(400, "耗时(totalWorkMinutes)必填且>0")
                    .withHint("请输入大于 0 的本次报工耗时(分钟)").withHintTarget("totalWorkMinutes");
        }
        if (mode == ReportMode.MODE_2 && request.getBatchId() == null) {
            throw new BusinessException(400, "MODE_2 按批次报工必须关联生产批次(batchId)")
                    .withHint("请选择关联的生产批次").withHintTarget("batchId");
        }
        if (mode == ReportMode.MODE_3 && (request.getWorkerIds() == null || request.getWorkerIds().isEmpty())) {
            throw new BusinessException(400, "MODE_3 按人头报工必须提供 workerIds 列表")
                    .withHint("请选择参与报工的工人").withHintTarget("workerIds");
        }

        // 跨租户校验 (edge-case 审计 2026-06-24 抓): batchId 须属于当前工厂, 否则别厂 batchId 会被
        // 接受并持久化一条跨租户关联的报工行 + 返 200 (虽 updateBatchActualQuantity 有 findByIdAndFactoryId
        // 防住别厂批次产量被改, 但仍产生垃圾行+误导成功)。提前校验 → 404, 与项目跨租户红线一致。
        // 产量单位: 手填单位必须是系统认得的单位, 认不出直接拒绝 (不猜); 没带单位 = 老客户端, 按批次单位处理并标出
        String requestedUnit = null;
        if (request.getUnit() != null && !request.getUnit().isBlank()) {
            UnitNormalizationResult norm = unitContractService.normalize(factoryId, request.getUnit());
            if (norm == null || !norm.recognized()) {
                throw new BusinessException(400, "不认识的计量单位: " + com.cretas.aims.service.unit.UnitDisplayNames.display(request.getUnit()))
                        .withHint("请从单位列表里选择, 或先在单位管理里登记该单位").withHintTarget("unit");
            }
            requestedUnit = unitContractService.storageUnit(factoryId, request.getUnit());
        }
        BigDecimal batchOutput = request.getOutputQuantity();
        String batchUnit = null;
        boolean unitAssumed = requestedUnit == null;
        if (request.getBatchId() != null) {
            com.cretas.aims.entity.ProductionBatch reportBatch = productionBatchRepository
                    .findByIdAndFactoryId(request.getBatchId(), factoryId)
                    .orElseThrow(() -> new com.cretas.aims.exception.EntityNotFoundException(
                            "生产批次不存在或不属于当前工厂: " + request.getBatchId()));
            // 开工守卫 (edge-case 审计 2026-06-24, Steve 批): legacy 路径漏批次开工守卫
            // (新 YieldReport/ProcessWorkReporting 路径已有)。未开工/终态批次不可报工。
            ProductionBatchStatus st = reportBatch.getStatus();
            if (st == ProductionBatchStatus.PLANNED || st == ProductionBatchStatus.PLANNING) {
                throw new BusinessException(409, "批次尚未开始生产, 不可报工")
                        .withHint("请先点击『开始生产』后再报工").withHintTarget("batchId");
            }
            if (st == ProductionBatchStatus.COMPLETED || st == ProductionBatchStatus.CANCELLED) {
                throw new BusinessException(409, "批次已" + st.getDescription() + ", 不可报工")
                        .withHint("已完工/已取消的批次不能再报工");
            }
            // null status = 旧数据/迁移遗留 (status 列历史未设), 放行交下游处理, 与 YieldReport 向后兼容口径一致。
            batchUnit = reportBatch.getUnit();
            if (request.getOutputQuantity() != null && !unitAssumed && batchUnit != null && !batchUnit.isBlank()) {
                batchOutput = toBatchUnit(factoryId, reportBatch, request.getOutputQuantity(), requestedUnit, batchUnit);
            }
        }

        // A14: 报工日期走与报工/领料/班组报工同一个工厂级补录窗口 (原来这里直接收, 不过窗口)
        backdateWindowValidator.assertWithinWindow(factoryId, request.getReportDate(), "报工单");

        // 单元B (F006 REQ-17): 防重提交改为 5 分钟窗口 — 只拦 double-click, 不再封锁同日累加。
        // 客户张权要"累加式分时段报工"(每小时报一次后台累加), 旧的全天去重把累加封死。
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(5);
        boolean duplicate;
        if (request.getBatchId() != null) {
            duplicate = reportRepository.existsByFactoryIdAndWorkerIdAndBatchIdAndReportTypeAndCreatedAtAfterAndDeletedAtIsNull(
                    factoryId, workerId, request.getBatchId(), request.getReportType(), cutoff);
        } else {
            duplicate = reportRepository.existsByFactoryIdAndWorkerIdAndReportTypeAndCreatedAtAfterAndBatchIdIsNullAndDeletedAtIsNull(
                    factoryId, workerId, request.getReportType(), cutoff);
        }
        if (duplicate) {
            throw new BusinessException(409, "5分钟内已对该批次提交过报工, 请勿重复点击 (如需累加报工请稍后再报)")
                    .withHint("同一批次同一工序可多次报工累加, 仅 5 分钟内的重复提交被拦截");
        }

        // 自动填充报告人姓名
        String reporterName = request.getReporterName();
        if (reporterName == null || reporterName.isBlank()) {
            reporterName = userRepository.findById(workerId)
                    .map(u -> u.getFullName() != null ? u.getFullName() : u.getUsername())
                    .orElse(null);
        }

        com.cretas.aims.service.attachment.AttachmentObjectScope.requireYieldEvidenceOwner(
                factoryId, workerId, request.getPhotos(), null);
        ProductionReport report = ProductionReport.builder()
                .factoryId(factoryId)
                .workerId(workerId)
                .batchId(request.getBatchId())
                .reportType(request.getReportType())
                .reportMode(mode)
                .schemaId(request.getSchemaId())
                .reportDate(request.getReportDate())
                .reporterName(reporterName)
                .processCategory(request.getProcessCategory())
                .productName(request.getProductName())
                .outputQuantity(request.getOutputQuantity())
                .goodQuantity(request.getGoodQuantity())
                .defectQuantity(request.getDefectQuantity())
                .totalWorkMinutes(request.getTotalWorkMinutes())
                .totalWorkers(request.getTotalWorkers())
                .operationVolume(request.getOperationVolume())
                .hourEntries(request.getHourEntries())
                .nonProductionEntries(request.getNonProductionEntries())
                .productionStartTime(request.getProductionStartTime())
                .productionEndTime(request.getProductionEndTime())
                .customFields(withoutQuantityLedgerMarker(request.getCustomFields()))
                .photos(request.getPhotos())
                .build();

        report = reportRepository.save(report);

        // 如果关联批次且有产量，更新批次实际产量
        if (request.getBatchId() != null && request.getOutputQuantity() != null) {
            updateBatchActualQuantity(factoryId, request.getBatchId(), batchOutput);
        }

        WorkReportResponse response = toResponse(report);
        response.setUnit(batchUnit != null ? batchUnit : requestedUnit);
        response.setUnitAssumed(unitAssumed && request.getOutputQuantity() != null);
        return response;
    }

    /**
     * 查询报工列表
     */
    public Page<WorkReportResponse> getReports(String factoryId, String reportType,
                                                 LocalDate startDate, LocalDate endDate,
                                                 int page, int size) {
        PageRequest pageRequest = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "reportDate"));

        Page<ProductionReport> reports;
        if (reportType != null && startDate != null && endDate != null) {
            reports = reportRepository.findByFactoryIdAndReportTypeAndReportDateBetweenAndDeletedAtIsNull(
                    factoryId, reportType, startDate, endDate, pageRequest);
        } else if (reportType != null) {
            reports = reportRepository.findByFactoryIdAndReportTypeAndDeletedAtIsNull(
                    factoryId, reportType, pageRequest);
        } else if (startDate != null && endDate != null) {
            reports = reportRepository.findByFactoryIdAndReportDateBetweenAndDeletedAtIsNull(
                    factoryId, startDate, endDate, pageRequest);
        } else {
            reports = reportRepository.findByFactoryIdAndDeletedAtIsNull(factoryId, pageRequest);
        }

        return reports.map(this::toResponse);
    }

    /**
     * 获取报工详情
     */
    public WorkReportResponse getReport(String factoryId, Long reportId) {
        ProductionReport report = reportRepository.findById(reportId)
                .orElseThrow(() -> new RuntimeException("报工记录不存在: " + reportId));
        if (!report.getFactoryId().equals(factoryId)) {
            throw new RuntimeException("无权访问此报工记录");
        }
        return toResponse(report);
    }

    /**
     * 修改草稿 (P0-3: APPROVED/REJECTED不可修改)
     */
    @Transactional
    public WorkReportResponse updateReport(String factoryId, Long reportId, WorkReportSubmitRequest request) {
        ProductionReport report = reportRepository.findById(reportId)
                .orElseThrow(() -> new RuntimeException("报工记录不存在: " + reportId));
        if (!report.getFactoryId().equals(factoryId)) {
            throw new RuntimeException("无权修改此报工记录");
        }
        if (ProductionReport.Status.APPROVED.equals(report.getStatus())
                || ProductionReport.Status.REJECTED.equals(report.getStatus())) {
            throw new RuntimeException("已审批的报工不可修改，当前状态: " + report.getStatus());
        }

        if (request.getReportDate() != null) {
            // A14: 只在日期真的改了时过补录窗口 —— 原样回传旧日期 (编辑 4 天前未审批的报工改别的字段) 不算补录
            if (!request.getReportDate().equals(report.getReportDate())) {
                backdateWindowValidator.assertWithinWindow(factoryId, request.getReportDate(), "修改报工单");
            }
            report.setReportDate(request.getReportDate());
        }
        if (request.getProcessCategory() != null) report.setProcessCategory(request.getProcessCategory());
        if (request.getProductName() != null) report.setProductName(request.getProductName());
        if (request.getOutputQuantity() != null) report.setOutputQuantity(request.getOutputQuantity());
        if (request.getGoodQuantity() != null) report.setGoodQuantity(request.getGoodQuantity());
        if (request.getDefectQuantity() != null) report.setDefectQuantity(request.getDefectQuantity());
        if (request.getTotalWorkMinutes() != null) report.setTotalWorkMinutes(request.getTotalWorkMinutes());
        if (request.getTotalWorkers() != null) report.setTotalWorkers(request.getTotalWorkers());
        if (request.getOperationVolume() != null) report.setOperationVolume(request.getOperationVolume());
        if (request.getHourEntries() != null) report.setHourEntries(request.getHourEntries());
        if (request.getProductionStartTime() != null) report.setProductionStartTime(request.getProductionStartTime());
        if (request.getProductionEndTime() != null) report.setProductionEndTime(request.getProductionEndTime());
        if (request.getCustomFields() != null) {
            Map<String, Object> customFields = withoutQuantityLedgerMarker(request.getCustomFields());
            if (report.hasClerkQuantityLedgerMarker()) {
                customFields.put(ProductionReport.CLERK_QUANTITY_LEDGER_KEY, true);
            }
            report.setCustomFields(customFields);
        }
        if (request.getPhotos() != null) {
            Long actorId = com.cretas.aims.security.AuthenticatedActor.fromCurrentExecution()
                    .map(com.cretas.aims.security.AuthenticatedActor::id).orElse(null);
            com.cretas.aims.service.attachment.AttachmentObjectScope.requireYieldEvidenceOwner(
                    factoryId, actorId, request.getPhotos(), report.getPhotos());
            report.setPhotos(request.getPhotos());
        }

        report = reportRepository.save(report);
        return toResponse(report);
    }

    private static Map<String, Object> withoutQuantityLedgerMarker(Map<String, Object> submittedFields) {
        if (submittedFields == null) {
            return null;
        }
        Map<String, Object> fields = new LinkedHashMap<>(submittedFields);
        fields.remove(ProductionReport.CLERK_QUANTITY_LEDGER_KEY);
        return fields;
    }

    /**
     * 审批报工 (P0-3: 仅SUBMITTED状态可审批)
     */
    @Transactional
    public WorkReportResponse approveReport(String factoryId, Long reportId, boolean approved, String rejectionReason) {
        ProductionReport report = reportRepository.findById(reportId)
                .orElseThrow(() -> new RuntimeException("报工记录不存在: " + reportId));
        if (!report.getFactoryId().equals(factoryId)) {
            throw new RuntimeException("无权审批此报工记录");
        }
        if (!ProductionReport.Status.SUBMITTED.equals(report.getStatus())) {
            throw new RuntimeException("仅SUBMITTED状态的报工可以审批，当前状态: " + report.getStatus());
        }

        report.setStatus(approved ? ProductionReport.Status.APPROVED : ProductionReport.Status.REJECTED);
        if (!approved && rejectionReason != null) {
            report.setRejectionReason(rejectionReason);
        }
        report = reportRepository.save(report);
        return toResponse(report);
    }

    /**
     * 签到
     */
    @Transactional
    public BatchWorkSession checkin(String factoryId, Long batchId, Long employeeId,
                                     String checkinMethod, Long assignedBy) {
        log.info("签到: factoryId={}, batchId={}, employeeId={}, method={}",
                factoryId, batchId, employeeId, checkinMethod);

        // 检查是否已签到
        Optional<BatchWorkSession> existing = batchWorkSessionRepository
                .findByBatchIdAndEmployeeId(batchId, employeeId);
        if (existing.isPresent() && BatchWorkSession.Status.WORKING.equals(existing.get().getStatus())) {
            throw new RuntimeException("该员工已签到此批次");
        }

        BatchWorkSession session = new BatchWorkSession();
        session.setBatchId(batchId);
        session.setEmployeeId(employeeId);
        session.setCheckInTime(LocalDateTime.now());
        session.setStatus(BatchWorkSession.Status.WORKING);
        session.setCheckinMethod(checkinMethod != null ? checkinMethod : "MANUAL");
        session.setAssignedBy(assignedBy);

        return batchWorkSessionRepository.save(session);
    }

    /**
     * 签退
     */
    @Transactional
    public BatchWorkSession checkout(String factoryId, Long batchId, Long employeeId) {
        BatchWorkSession session = batchWorkSessionRepository
                .findByBatchIdAndEmployeeId(batchId, employeeId)
                .orElseThrow(() -> new RuntimeException("未找到签到记录"));

        session.setCheckOutTime(LocalDateTime.now());
        session.setStatus(BatchWorkSession.Status.COMPLETED);

        if (session.getCheckInTime() != null) {
            long minutes = java.time.Duration.between(session.getCheckInTime(), session.getCheckOutTime()).toMinutes();
            session.setWorkMinutes((int) minutes);
        }

        return batchWorkSessionRepository.save(session);
    }

    /**
     * 获取汇总统计（含报工看板增强字段）
     */
    public Map<String, Object> getSummary(String factoryId, LocalDate startDate, LocalDate endDate) {
        if (startDate == null) startDate = LocalDate.now().minusDays(7);
        if (endDate == null) endDate = LocalDate.now();

        Map<String, Object> summary = new HashMap<>();
        summary.put("progressSummary", reportRepository.getProgressSummary(factoryId, startDate, endDate));
        summary.put("hoursSummary", reportRepository.getHoursSummary(factoryId, startDate, endDate));
        summary.put("todayCount", reportRepository.countByFactoryIdAndDate(factoryId, LocalDate.now()));

        // 报工看板增强字段
        summary.put("pendingApprovalCount", countPendingReports(factoryId));

        // 今日产出与良品率
        Map<String, Object> todayProgress = reportRepository.getProgressSummary(
                factoryId, LocalDate.now(), LocalDate.now());
        BigDecimal todayOutput = BigDecimal.ZERO;
        BigDecimal todayGood = BigDecimal.ZERO;
        if (todayProgress != null) {
            Object outputObj = todayProgress.get("total_output");
            Object goodObj = todayProgress.get("total_good");
            if (outputObj != null) todayOutput = new BigDecimal(outputObj.toString());
            if (goodObj != null) todayGood = new BigDecimal(goodObj.toString());
        }
        summary.put("todayOutputTotal", todayOutput);
        BigDecimal yieldRate = BigDecimal.ZERO;
        if (todayOutput.compareTo(BigDecimal.ZERO) > 0) {
            yieldRate = todayGood.multiply(BigDecimal.valueOf(100))
                    .divide(todayOutput, 1, java.math.RoundingMode.HALF_UP);
        }
        summary.put("todayYieldRate", yieldRate);

        // 近7天每日产出（用于趋势图）
        LocalDate weekStart = LocalDate.now().minusDays(6);
        summary.put("weeklyOutput", reportRepository.getDailyProductionTrend(factoryId, weekStart, LocalDate.now()));

        return summary;
    }

    /**
     * 获取最近一次报工记录（傻瓜化预填）
     */
    public WorkReportResponse getLastReport(String factoryId, Long workerId, String reportType) {
        ProductionReport report = reportRepository
                .findTopByFactoryIdAndWorkerIdAndReportTypeAndDeletedAtIsNullOrderByCreatedAtDesc(
                        factoryId, workerId, reportType);
        return report != null ? toResponse(report) : null;
    }

    /**
     * 获取历史均值（异常检测用）
     */
    public Map<String, Object> getHistoricalAverage(String factoryId, String processCategory, int days) {
        LocalDate sinceDate = LocalDate.now().minusDays(days);
        Map<String, Object> raw = reportRepository.getHistoricalAverageByProcess(
                factoryId, processCategory, sinceDate);
        if (raw == null) return null;

        Map<String, Object> result = new HashMap<>();
        result.put("avgOutput", toDouble(raw.get("avg_output")));
        result.put("stddevOutput", toDouble(raw.get("stddev_output")));
        result.put("avgDefect", toDouble(raw.get("avg_defect")));
        result.put("sampleCount", toLong(raw.get("sample_count")));
        return result;
    }

    private double toDouble(Object obj) {
        return obj != null ? Double.parseDouble(obj.toString()) : 0.0;
    }

    private long toLong(Object obj) {
        return obj != null ? Long.parseLong(obj.toString()) : 0L;
    }

    // --- private helpers ---

    /** 把报工产量换成批次单位; 换不了就拒绝 (不猜, 不原样累加)。 */
    private BigDecimal toBatchUnit(String factoryId, ProductionBatch batch, BigDecimal quantity,
                                   String fromUnit, String batchUnit) {
        UnitConversionResult result = unitContractService.convert(quantity, new UnitConversionContext(
                factoryId, batch.getProductTypeId(), fromUnit, batchUnit, LocalDateTime.now(),
                UnitUsageScene.PRODUCTION, 6, RoundingMode.HALF_UP));
        if (result == null || !result.succeeded()) {
            String why = result == null || result.message() == null ? "" : " (" + result.message() + ")";
            throw new BusinessException(400, "报工单位「" + com.cretas.aims.service.unit.UnitDisplayNames.display(fromUnit) + "」无法换算成批次单位「" + com.cretas.aims.service.unit.UnitDisplayNames.display(batchUnit) + "」" + why)
                    .withHint("请改用批次单位「" + com.cretas.aims.service.unit.UnitDisplayNames.display(batchUnit) + "」报工, 或先登记两个单位之间的换算").withHintTarget("unit");
        }
        return result.quantity();
    }

    private void updateBatchActualQuantity(String factoryId, Long batchId, BigDecimal outputQuantity) {
        try {
            // 跨租户校验: 批次须属于当前工厂 (findByIdAndFactoryId 过滤, 避免把产量累计到别厂批次)
            Optional<ProductionBatch> batchOpt = productionBatchRepository.findByIdAndFactoryId(batchId, factoryId);
            if (batchOpt.isPresent()) {
                ProductionBatch batch = batchOpt.get();
                BigDecimal current = batch.getActualQuantity() != null ? batch.getActualQuantity() : BigDecimal.ZERO;
                batch.setActualQuantity(current.add(outputQuantity));
                productionBatchRepository.save(batch);

                // 自动完成：累计产量达到计划量 → 完成批次 → 发布事件
                checkAndCompleteBatch(batch);
            } else {
                log.warn("⚠️ 报工关联的批次不存在: batchId={}, outputQuantity={}，产量未累计到批次", batchId, outputQuantity);
            }
        } catch (Exception e) {
            log.warn("更新批次实际产量失败: batchId={}, error={}", batchId, e.getMessage());
        }
    }

    /**
     * 检查并完成批次：若 actualQuantity >= plannedQuantity 且状态非 COMPLETED，则自动完成
     *
     * <p>⚠️ {@code plannedQuantity == 0} 必须<b>不</b>触发自动完成。
     * {@code planned_quantity} 列在 prod 是 {@code NOT NULL}，于是存货生产把
     * 「没有计划数量」<b>存成了 0</b>（`373d3dbb6d`）—— 这里的 0 表示
     * <b>「不知道计划多少」，不是「计划产 0 个」</b>。不加这道守卫时
     * {@code actual >= 0} 恒真，<b>第一次报工就把整个批次关掉</b>，
     * 而批次下面还挂着未完成的工序 → 后续报工一律 409「批次已完成, 不可报工」。
     *
     * <p>实测（2026-08-16 F006 受控走查）：批次 `10759` {@code planned_quantity=0.00}，
     * 报一次 3 盒 → `IN_PROGRESS` 直接变 `COMPLETED`，而 w2/w3 两道工序仍是 `PENDING`。
     *
     * <p>同一个根因此前已在<b>调拨单</b>那条路修过（`02c2777d33` / #1239），
     * 全仓另有 10 处比较都带了 {@code > 0} 守卫 —— <b>只有这里和
     * {@code FuturePlanMatchingServiceImpl} 漏了</b>。现由
     * {@code PlannedQuantityZeroGuardContractTest} 钉住，不再靠人记得。
     */
    private void checkAndCompleteBatch(ProductionBatch batch) {
        if (batch.getStatus() == ProductionBatchStatus.COMPLETED) {
            return; // 幂等：已完成不重复触发
        }
        if (batch.getPlannedQuantity() == null || batch.getActualQuantity() == null) {
            return;
        }
        // ⛔ planned = 0 是「未知」的编码, 不是「一报就完工」。读不到计划数量就不替用户收口。
        if (batch.getPlannedQuantity().compareTo(BigDecimal.ZERO) <= 0) {
            log.info("批次无有效计划数量, 不自动完成: batchId={}, planned={}",
                    batch.getId(), batch.getPlannedQuantity());
            return;
        }
        if (batch.getActualQuantity().compareTo(batch.getPlannedQuantity()) >= 0) {
            batch.setStatus(ProductionBatchStatus.COMPLETED);
            batch.setEndTime(LocalDateTime.now());
            // ⛔ 这里原本写着「goodQuantity 未设置就默认等于 actualQuantity」——
            //    那是把「**没人填不良品**」写成「**零不良**」, 而且一旦落库就
            //    再也分不开: NULL 与「真的零不良」在表里长得一模一样。
            //
            // 🔴 2026-08-26 生产实测 (cretas_prod_db, 只读):
            //      61 个批次 / 8 个 COMPLETED
            //      good_quantity = actual_quantity : 8 个  (100%)
            //      good_quantity < actual_quantity : 0 个  ← 从来没有一条记录过不良品
            //      时间窗 2026-08-17 → 2026-08-25, 仍在产生
            //    ⇒ 不是「我们的良品率恰好 100%」, 是这行代码替所有人填了 100%。
            //    这也是车间大屏刻意不放不良品率的原因 —— 那个数没有意义。
            //
            // ⇒ 不知道就留 null。与本方法上面那条「planned = 0 是『未知』的编码,
            //   读不到就不替用户收口」是同一条纪律。
            // ⚠️ 消费方本来就得处理 null (全仓 35 处读取点多数已是
            //   `!= null ? … : ZERO`), 留 null 不会把它们打崩。
            productionBatchRepository.save(batch);
            log.info("报工触发批次自动完成: batchId={}, actual={}, planned={}",
                    batch.getId(), batch.getActualQuantity(), batch.getPlannedQuantity());

            // 发布 BatchCompletedEvent → SupplyChainOrchestrator.onBatchCompleted()
            eventPublisher.publishEvent(new BatchCompletedEvent(this, batch));
        }
    }

    /**
     * 手动完成批次（管理员操作：部分生产、物料不足等场景）
     */
    @Transactional
    public void manualCompleteBatch(String factoryId, Long batchId) {
        ProductionBatch batch = productionBatchRepository.findByIdAndFactoryIdForUpdate(batchId, factoryId)
                .orElseThrow(() -> new RuntimeException("生产批次不存在: " + batchId));
        if (!batch.getFactoryId().equals(factoryId)) {
            throw new RuntimeException("无权操作此批次");
        }
        if (batch.getStatus() == ProductionBatchStatus.COMPLETED) {
            throw new RuntimeException("批次已完成，无需重复操作");
        }
        if (batch.getStatus() != ProductionBatchStatus.IN_PROGRESS) {
            throw new RuntimeException("仅进行中的批次可标记完成，当前状态: " + batch.getStatus());
        }

        batch.setStatus(ProductionBatchStatus.COMPLETED);
        batch.setEndTime(LocalDateTime.now());
        // ⛔ 同上: 不替用户填不良品。原来这里比自动完成那处更糟 —— 它连
        //    actualQuantity 都没有时还会兜底成 ZERO, 等于断言「一件良品都没有」。
        //    见自动完成分支里的生产实测数据。
        productionBatchRepository.save(batch);
        log.info("手动完成批次: batchId={}, actual={}", batch.getId(), batch.getActualQuantity());

        eventPublisher.publishEvent(new BatchCompletedEvent(this, batch));
    }

    /**
     * 查询待审批报工列表
     */
    public Page<WorkReportResponse> getPendingReports(String factoryId, int page, int size) {
        PageRequest pageRequest = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        return reportRepository.findByFactoryIdAndStatusAndDeletedAtIsNull(
                factoryId, ProductionReport.Status.SUBMITTED, pageRequest)
                .map(this::toResponse);
    }

    /**
     * 统计待审批报工数
     */
    public long countPendingReports(String factoryId) {
        return reportRepository.countByFactoryIdAndStatusAndDeletedAtIsNull(
                factoryId, ProductionReport.Status.SUBMITTED);
    }

    /** 映射已抽到 {@link WorkReportResponseMapper} —— 新的 process-work-reporting
     *  只读端点也要用它。⛔ 不许在这里再留一份, 两份必然漂。 */
    private WorkReportResponse toResponse(ProductionReport r) {
        return WorkReportResponseMapper.toResponse(r);
    }
}
