package com.cretas.aims.controller;

import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.security.QualityReadAccess;
import com.cretas.aims.dto.quality.*;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.entity.DecisionAuditLog;
import com.cretas.aims.exception.EntityNotFoundException;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.QualityInspectionRepository;
import com.cretas.aims.repository.DecisionAuditLogRepository;
import com.cretas.aims.service.QualityDispositionRuleService;
import com.cretas.aims.service.QualityDispositionRuleService.DispositionAction;
import com.cretas.aims.service.QualityDispositionRuleService.DispositionResult;
import com.cretas.aims.service.QualityDispositionRuleService.DispositionExecutionResult;
import com.cretas.aims.service.StateMachineService;
import com.cretas.aims.service.NotificationService;
import com.cretas.aims.service.PushNotificationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import jakarta.validation.Valid;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.transaction.annotation.Transactional;

/**
 * 质检处置规则控制器
 *
 * 功能：
 * 1. 根据质检结果评估处置建议
 * 2. 获取可用的处置动作列表
 * 3. 执行处置动作（集成状态机门禁）
 * 4. 查看处置历史
 * 5. 配置处置规则
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-12-31
 */
@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/quality-disposition")
@RequiredArgsConstructor
@Tag(name = "质检处置管理", description = "质检处置规则与执行管理")
@RequireModule("quality_inspection")
public class QualityDispositionController {
    private final com.cretas.aims.service.quality.QualityDispositionDecisionGuard decisionGuard;

    /** 纪律排查 B3: 工厂级「允许本人审批」。未注入 = 开关关 (四眼照旧)。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.workflow.FactorySelfApprovalGate selfApprovalGate;

    /** 审批留痕上的姓名取登录账号, 不取请求体 (SEC-C)。未注入 (手工构造的单测) = 取令牌里的用户名。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.UserRepository userRepository;

    private String authenticatedUserName(String factoryId, Long authenticatedUserId) {
        String name = userRepository == null ? null
                // R6: 平台账号不按编号回查工厂 users (同号会记成工厂里的另一个人)
                : com.cretas.aims.security.ActorIdentityGuard.resolveActingUser(
                                userRepository, authenticatedUserId, factoryId)
                        .map(user -> user.getName() != null && !user.getName().isBlank()
                                ? user.getName() : user.getUsername())
                        .orElse(null);
        return name != null ? name : com.cretas.aims.utils.SecurityUtils.currentUsername();
    }

    private com.cretas.aims.service.workflow.FactorySelfApprovalGate.Decision validatePendingApprovalIdentity(
            DecisionAuditLog auditLog, DispositionApproveRequest request, Long authenticatedUserId) {
        if (!Boolean.TRUE.equals(auditLog.getRequiresApproval())
                || auditLog.getApprovalStatus() != DecisionAuditLog.ApprovalStatus.PENDING) {
            throw new BusinessException(409, "该处置申请已处理或不是待审批状态");
        }
        if (!Objects.equals(request.getApproverId(), authenticatedUserId)) {
            throw new BusinessException(400, "审批人必须与当前登录用户一致");
        }
        // 纪律排查 B3 (Owner 2026-11-10): 工厂开了「允许本人审批」时申请人可自批, 必须写原因并留痕。
        String reason = request.getSelfApprovalReason() != null && !request.getSelfApprovalReason().isBlank()
                ? request.getSelfApprovalReason() : request.getComment();
        com.cretas.aims.service.workflow.FactorySelfApprovalGate.Decision selfDecision =
                com.cretas.aims.service.workflow.FactorySelfApprovalGate.decide(selfApprovalGate,
                        auditLog.getFactoryId(),
                        // R6: 比 (类型, 编号), 平台 900 的申请不算工厂用户 900 本人的
                        com.cretas.aims.security.ActorIdentityGuard.sameActor(auditLog.getExecutorActorType(), auditLog.getExecutorId(),
                                com.cretas.aims.security.ActorIdentityGuard.actingActorType(authenticatedUserId), authenticatedUserId),
                        reason);
        if (selfDecision.forbidden()) {
            throw new BusinessException(403, "申请人与审批人不能为同一用户")
                    .withHint(com.cretas.aims.service.workflow.FactorySelfApprovalGate.SWITCH_HINT);
        }
        return selfDecision;
    }

    private final QualityDispositionRuleService qualityDispositionRuleService;
    private final QualityInspectionRepository qualityInspectionRepository;
    private final DecisionAuditLogRepository decisionAuditLogRepository;
    private final com.cretas.aims.repository.ProductionBatchRepository productionBatchRepository;
    private final StateMachineService stateMachineService;
    private final NotificationService notificationService;
    private final PushNotificationService pushNotificationService;

    /** 列「成品仍在隔离的已放行批次」用; 可选注入只为兼容手工构造控制器的单测。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.quality.QualityDispositionInventoryService heldGoodsService;

    /**
     * 根据质检结果评估处置建议
     *
     * 业务规则：
     * 1. 合格率 >= 95%: RELEASE (无需审批)
     * 2. 合格率 80-95%: REWORK (主管审批)
     * 3. 合格率 60-80%: DOWNGRADE (经理审批)
     * 4. 合格率 < 60%: SCRAP (质量主管审批)
     * 5. 存在安全隐患: HOLD (立即暂停，等待高层决定)
     */
    @RequirePermission({"quality:read_write"})
    @RequireModule("quality_inspection")
    @PostMapping("/evaluate")
    @Operation(summary = "评估质检处置", description = "根据质检结果评估推荐的处置动作")
    public ApiResponse<DispositionEvaluationDTO> evaluateDisposition(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @Valid @RequestBody @Parameter(description = "质检结果") QualityCheckResultDTO qualityResult) {

        log.info("评估质检处置 - factoryId={}, inspectionId={}", factoryId, qualityResult.getInspectionId());

        // 查找质检记录
        QualityInspection inspection = qualityInspectionRepository.findById(qualityResult.getInspectionId())
                .orElseThrow(() -> new EntityNotFoundException("Quality inspection", qualityResult.getInspectionId()));
        validateInspectionScope(factoryId, qualityResult.getProductionBatchId(), inspection);

        // 评估处置
        DispositionResult result = qualityDispositionRuleService.evaluateDisposition(factoryId, inspection);

        // 转换为 DTO
        DispositionEvaluationDTO dto = DispositionEvaluationDTO.builder()
                .inspectionId(inspection.getId())
                .productionBatchId(inspection.getProductionBatchId())
                .recommendedAction(result.getRecommendedAction().name())
                .recommendedActionDescription(result.getRecommendedAction().getDescription())
                .requiresApproval(result.isRequiresApproval())
                .triggeredRuleName(result.getTriggeredRuleName())
                .ruleConfigId(result.getRuleConfigId())
                .ruleVersion(result.getRuleVersion())
                .confidence(result.getConfidence())
                .reason(result.getReason())
                .alternativeActions(Arrays.stream(result.getAlternativeActions())
                        .map(action -> DispositionEvaluationDTO.AlternativeAction.builder()
                                .action(action.name())
                                .description(action.getDescription())
                                .requiresApproval(action.requiresApproval())
                                .build())
                        .collect(Collectors.toList()))
                .inspectionSummary(DispositionEvaluationDTO.InspectionSummary.builder()
                        .passRate(inspection.getPassRate())
                        .defectRate(inspection.getDefectRate())
                        .inspectionResult(inspection.getResult())
                        .qualityGrade(inspection.getQualityGrade())
                        .sampleSize(inspection.getSampleSize())
                        .passCount(inspection.getPassCount())
                        .failCount(inspection.getFailCount())
                        .build())
                .build();

        log.info("质检处置评估完成 - action={}, requiresApproval={}",
                result.getRecommendedAction(), result.isRequiresApproval());

        return ApiResponse.success(dto);
    }

    /**
     * 获取可用的处置动作列表
     */
    @GetMapping("/actions")
    @Operation(summary = "获取可用处置动作", description = "获取所有可用的质检处置动作列表")
    public ApiResponse<List<DispositionActionDTO>> getAvailableActions(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId) {

        log.info("获取可用处置动作 - factoryId={}", factoryId);

        List<DispositionActionDTO> actions = new ArrayList<>();

        for (DispositionAction action : DispositionAction.values()) {
            DispositionActionDTO dto = DispositionActionDTO.builder()
                    .actionCode(action.name())
                    .actionName(action.getDescription())
                    .description(getActionFullDescription(action))
                    .requiresApproval(getActionRequiresApproval(action))
                    .approvalLevel(getActionApprovalLevel(action))
                    .applicableCondition(getActionApplicableCondition(action))
                    .build();
            actions.add(dto);
        }

        return ApiResponse.success(actions);
    }

    /**
     * 执行处置动作
     *
     * 步骤：
     * 1. 验证状态机转换合法性
     * 2. 执行处置动作
     * 3. 记录审计日志
     * 4. 发送通知
     */
    /**
     * 已放行、但所在计划还有成品在隔离的批次 (Owner 2026-11-09)。web 端只给这些批次显示「重新核对并放行成品」。
     */
    @RequirePermission({QualityReadAccess.READ, QualityReadAccess.READ_WRITE})
    @RequireModule("quality_inspection")
    @GetMapping("/held-goods-batches")
    @Operation(summary = "成品仍在隔离的已放行批次")
    public ApiResponse<List<com.cretas.aims.service.quality.QualityDispositionInventoryService.HeldGoodsBatch>>
            listHeldGoodsBatches(@PathVariable String factoryId) {
        if (heldGoodsService == null) {
            throw new IllegalStateException("质检处置库存服务未注入，查不了成品隔离情况");
        }
        return ApiResponse.success(heldGoodsService.listPassedBatchesWithHeldGoods(factoryId));
    }

    /**
     * 已放行批次申请放行隔离成品 (Owner 2026-11-09): 一个人决定, 不要另一人复核; 用现在的数据把计划级放行重跑一遍,
     * 每道检查重新来。权限与执行处置相同。操作人取登录身份, 不取请求体。
     */
    @RequirePermission({"quality:read_write"})
    @RequireModule("quality_inspection")
    @PostMapping("/batches/{batchId}/release-held-goods")
    @Operation(summary = "已放行批次申请放行隔离成品")
    public ApiResponse<DispositionResultDTO> releaseHeldGoods(
            @PathVariable String factoryId,
            @PathVariable Long batchId,
            @RequestAttribute("userId") @Parameter(hidden = true) Long authenticatedUserId) {
        // ⛔ 这里故意不加 @Transactional: 申请在服务自己的事务里跑, 被拒时那个事务回滚;
        //    拒绝的审计在另一个事务里写, 才不会跟着回滚掉 (#1548 第二轮审查 5)。
        DispositionExecutionResult result;
        try {
            result = qualityDispositionRuleService.recheckPlanRelease(factoryId, batchId, authenticatedUserId);
        } catch (BusinessException refused) {
            qualityDispositionRuleService.recordRefusedPlanRelease(factoryId, batchId, authenticatedUserId,
                    refused.getErrorCode(), refused.getMessage());
            throw refused;
        }
        return ApiResponse.success(DispositionResultDTO.builder()
                .dispositionId(result.getAuditLogId())
                .status("EXECUTED")
                .executedAction(result.getExecutedAction().name())
                .message(result.getMessage())
                .newBatchStatus(result.getNewBatchStatus())
                .finishedGoodsHeld(result.getFinishedGoodsHeld())
                .approvalInitiated(false)
                .auditLogId(result.getAuditLogId())
                .executedAt(LocalDateTime.now())
                .build());
    }

    @RequirePermission({"quality:read_write"})
    @RequireModule("quality_inspection")
    @PostMapping("/execute")
    @Transactional
    @Operation(summary = "执行处置动作", description = "执行质检处置动作，集成状态机门禁")
    public ApiResponse<DispositionResultDTO> executeDisposition(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @Valid @RequestBody @Parameter(description = "执行处置请求") ExecuteDispositionRequest request,
            @RequestAttribute("userId") @Parameter(hidden = true) Long authenticatedUserId) {

        log.info("执行质检处置 - factoryId={}, batchId={}, action={}",
                factoryId, request.getBatchId(), request.getActionCode());

        if (!Objects.equals(request.getExecutorId(), authenticatedUserId)) {
            throw new BusinessException(400, "处置执行人必须与当前登录用户一致");
        }

        // 查找质检记录
        QualityInspection inspection = qualityInspectionRepository.findById(request.getInspectionId())
                .orElseThrow(() -> new EntityNotFoundException("Quality inspection", request.getInspectionId()));
        validateInspectionScope(factoryId, request.getBatchId(), inspection);

        // 解析处置动作
        DispositionAction action;
        try {
            action = DispositionAction.valueOf(request.getActionCode());
        } catch (BusinessException be) {
            throw be;
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "无效的处置动作: " + request.getActionCode());
        }

        // 构建处置原因
        String reason = request.getOperatorComment() != null
                ? request.getOperatorComment()
                : "质检处置: " + action.getDescription();

        // 执行处置
        DispositionExecutionResult executionResult = qualityDispositionRuleService.executeDisposition(
                factoryId,
                inspection,
                action,
                authenticatedUserId,
                reason
        );

        // 发送通知
        try {
            if (executionResult.isApprovalInitiated()) {
                notificationService.sendNotification(
                        factoryId,
                        "QUALITY_APPROVAL_REQUIRED",
                        "质检处置需要审批",
                        String.format("批次 %d 的质检处置（%s）需要审批",
                                request.getBatchId(), action.getDescription()),
                        Map.of("batchId", request.getBatchId(),
                                "action", action.name(),
                                "approvalRequestId", executionResult.getApprovalRequestId())
                );
            } else {
                notificationService.sendNotification(
                        factoryId,
                        "QUALITY_DISPOSITION_EXECUTED",
                        "质检处置已执行",
                        String.format("批次 %d 已完成质检处置: %s",
                                request.getBatchId(), action.getDescription()),
                        Map.of("batchId", request.getBatchId(),
                                "action", action.name(),
                                "newStatus", executionResult.getNewBatchStatus())
                );
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            log.warn("发送处置通知失败", e);
        }

        // 转换为 DTO
        DispositionResultDTO dto = DispositionResultDTO.builder()
                .dispositionId(executionResult.getAuditLogId())
                .status(executionResult.isApprovalInitiated() ? "PENDING_APPROVAL" : "EXECUTED")
                .executedAction(executionResult.getExecutedAction().name())
                .message(executionResult.getMessage())
                .nextSteps(buildNextSteps(executionResult))
                .newBatchStatus(executionResult.getNewBatchStatus())
                .finishedGoodsHeld(executionResult.getFinishedGoodsHeld())
                .approvalInitiated(executionResult.isApprovalInitiated())
                .approvalRequestId(executionResult.getApprovalRequestId())
                .auditLogId(executionResult.getAuditLogId())
                .executedAt(LocalDateTime.now())
                .build();

        log.info("质检处置执行完成 - dispositionId={}, status={}",
                dto.getDispositionId(), dto.getStatus());

        return ApiResponse.success(dto);
    }

    /**
     * 获取处置历史
     * 优化：使用批量查询避免 N+1 问题
     */
    @RequirePermission({QualityReadAccess.READ, QualityReadAccess.READ_WRITE})
    @GetMapping("/history/{batchId}")
    @Operation(summary = "获取处置历史", description = "获取指定批次的质检处置历史记录")
    public ApiResponse<List<DispositionHistoryDTO>> getDispositionHistory(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @PathVariable @Parameter(description = "生产批次ID", example = "1") Long batchId) {

        log.info("获取处置历史 - factoryId={}, batchId={}", factoryId, batchId);

        // 查找该批次的所有质检记录
        List<QualityInspection> inspections = qualityInspectionRepository
                .findByFactoryIdAndProductionBatchId(factoryId, batchId);

        if (inspections.isEmpty()) {
            return ApiResponse.success(Collections.emptyList());
        }

        // 优化：批量查询所有质检记录的审计日志，避免 N+1 问题
        Set<String> inspectionIds = inspections.stream()
                .map(QualityInspection::getId)
                .collect(Collectors.toSet());

        List<DecisionAuditLog> allAuditLogs = decisionAuditLogRepository
                .findByFactoryIdAndEntityTypeAndEntityIdIn(factoryId, "QualityInspection", inspectionIds);

        // 构建 inspectionId -> List<DecisionAuditLog> 的映射
        Map<String, List<DecisionAuditLog>> auditLogsByInspectionId = allAuditLogs.stream()
                .collect(Collectors.groupingBy(DecisionAuditLog::getEntityId));

        // 构建 inspectionId -> QualityInspection 的映射
        Map<String, QualityInspection> inspectionMap = inspections.stream()
                .collect(Collectors.toMap(QualityInspection::getId, Function.identity()));

        List<DispositionHistoryDTO> history = new ArrayList<>();

        for (QualityInspection inspection : inspections) {
            List<DecisionAuditLog> auditLogs = auditLogsByInspectionId.getOrDefault(
                    inspection.getId(), Collections.emptyList());

            for (DecisionAuditLog auditLog : auditLogs) {
                DispositionHistoryDTO dto = DispositionHistoryDTO.builder()
                        .id(auditLog.getId())
                        .batchId(batchId)
                        .inspectionId(inspection.getId())
                        .action(auditLog.getDecisionMade())
                        .actionDescription(auditLog.getDecisionMade())
                        .reason(auditLog.getReason())
                        .passRate(inspection.getPassRate())
                        .defectRate(inspection.getDefectRate())
                        .qualityGrade(inspection.getQualityGrade())
                        .executorId(auditLog.getExecutorId())
                        .executorName(auditLog.getExecutorName())
                        .executorRole(auditLog.getExecutorRole())
                        .requiresApproval(auditLog.getRequiresApproval())
                        .approvalStatus(auditLog.getApprovalStatus() != null
                                ? auditLog.getApprovalStatus().name()
                                : null)
                        .approverName(auditLog.getApproverName())
                        .approvedAt(auditLog.getApprovedAt())
                        .newStatus(auditLog.getNewState())
                        .createdAt(auditLog.getCreatedAt())
                        .build();
                history.add(dto);
            }
        }

        // 按时间倒序排序
        history.sort((a, b) -> b.getCreatedAt().compareTo(a.getCreatedAt()));

        return ApiResponse.success(history);
    }

    /**
     * 配置处置规则
     */
    @RequirePermission({"quality:read_write"})
    @RequireModule("quality_inspection")
    @PostMapping("/rules")
    @Operation(summary = "创建处置规则", description = "创建新的质检处置规则")
    public ApiResponse<DispositionRuleDTO> createRule(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @Valid @RequestBody @Parameter(description = "规则创建请求") CreateDispositionRuleRequest request) {

        log.info("创建处置规则 - factoryId={}, ruleName={}", factoryId, request.getRuleName());

        // 注意：这里应该有一个 DispositionRuleEntity 和对应的 Service
        // 当前实现只是返回一个示例响应
        // TODO: 实现完整的规则配置功能

        DispositionRuleDTO dto = DispositionRuleDTO.builder()
                .id(UUID.randomUUID().toString())
                .factoryId(factoryId)
                .ruleName(request.getRuleName())
                .description(request.getDescription())
                .minPassRate(request.getMinPassRate())
                .maxDefectRate(request.getMaxDefectRate())
                .action(request.getAction())
                .requiresApproval(request.getRequiresApproval())
                .approvalLevel(request.getApprovalLevel())
                .priority(request.getPriority())
                .version(1)
                .enabled(request.getEnabled())
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();

        log.warn("处置规则配置功能尚未完全实现，返回模拟数据");

        return ApiResponse.success(dto);
    }

    /**
     * 获取处置规则列表
     */
    @GetMapping("/rules")
    @Operation(summary = "获取处置规则列表", description = "获取工厂的所有质检处置规则")
    public ApiResponse<List<DispositionRuleDTO>> getRules(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId) {

        log.info("获取处置规则列表 - factoryId={}", factoryId);

        // TODO: 实现从数据库读取规则配置
        // 当前返回默认规则示例

        List<DispositionRuleDTO> rules = new ArrayList<>();

        rules.add(DispositionRuleDTO.builder()
                .id("rule-1")
                .factoryId(factoryId)
                .ruleName("高合格率自动放行")
                .description("当合格率 >= 95% 时自动放行")
                .minPassRate(new BigDecimal("95.00"))
                .action("RELEASE")
                .requiresApproval(false)
                .priority(10)
                .version(1)
                .enabled(true)
                .build());

        rules.add(DispositionRuleDTO.builder()
                .id("rule-2")
                .factoryId(factoryId)
                .ruleName("中等合格率返工")
                .description("当合格率在 70-95% 之间时需要返工")
                .minPassRate(new BigDecimal("70.00"))
                .action("REWORK")
                .requiresApproval(true)
                .approvalLevel("SUPERVISOR")
                .priority(5)
                .version(1)
                .enabled(true)
                .build());

        rules.add(DispositionRuleDTO.builder()
                .id("rule-3")
                .factoryId(factoryId)
                .ruleName("高缺陷率报废")
                .description("当缺陷率 >= 50% 时建议报废")
                .maxDefectRate(new BigDecimal("50.00"))
                .action("SCRAP")
                .requiresApproval(true)
                .approvalLevel("QUALITY_HEAD")
                .priority(8)
                .version(1)
                .enabled(true)
                .build());

        log.warn("处置规则列表功能尚未完全实现，返回模拟数据");

        return ApiResponse.success(rules);
    }

    // ==================== 待处置列表与审批 ====================

    /**
     * 获取待处置列表
     * 返回所有需要审批或处理的质检记录
     */
    @RequirePermission({QualityReadAccess.READ, QualityReadAccess.READ_WRITE})
    @GetMapping("/pending")
    @Operation(summary = "获取待处置列表", description = "获取所有待处理的质检处置请求")
    public ApiResponse<List<PendingDispositionDTO>> getPendingDispositions(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @RequestParam(required = false) @Parameter(description = "按处置动作筛选(RELEASE/CONDITIONAL_RELEASE/REWORK/SCRAP/SPECIAL_APPROVAL/HOLD)") String decisionMade) {

        log.info("获取待处置列表 - factoryId={}, decisionMade={}", factoryId, decisionMade);

        // 使用专门的查询方法获取质检待审批列表 (可选按处置动作过滤, 新重载不影响其他调用方)
        List<DecisionAuditLog> pendingLogs = decisionAuditLogRepository
                .findQualityPendingApprovals(factoryId, decisionMade);

        // 优化：批量查询质检记录避免 N+1 问题
        Set<String> entityIds = pendingLogs.stream()
                .map(DecisionAuditLog::getEntityId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<String, QualityInspection> inspectionMap = entityIds.isEmpty() ? Collections.emptyMap() :
                qualityInspectionRepository.findAllById(entityIds).stream()
                        .collect(Collectors.toMap(QualityInspection::getId, Function.identity()));

        // 批次号 / 品名: 一次批量查生产批次 (只认本厂的, 查不到就留空, 不编)
        Set<Long> batchIds = inspectionMap.values().stream()
                .map(QualityInspection::getProductionBatchId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, com.cretas.aims.entity.ProductionBatch> batchMap = batchIds.isEmpty() ? Collections.emptyMap() :
                productionBatchRepository.findAllById(batchIds).stream()
                        .filter(b -> factoryId.equals(b.getFactoryId()))
                        .collect(Collectors.toMap(com.cretas.aims.entity.ProductionBatch::getId,
                                Function.identity(), (x, y) -> x));

        List<PendingDispositionDTO> pendingList = pendingLogs.stream()
                .map(auditLog -> {
                    PendingDispositionDTO dto = new PendingDispositionDTO();
                    dto.setId(auditLog.getId());
                    dto.setEntityType(auditLog.getEntityType());
                    dto.setEntityId(auditLog.getEntityId());
                    dto.setDecisionMade(auditLog.getDecisionMade());
                    dto.setReason(auditLog.getReason());
                    dto.setExecutorId(auditLog.getExecutorId());
                    dto.setExecutorName(auditLog.getExecutorName());
                    dto.setExecutorRole(auditLog.getExecutorRole());
                    dto.setRuleConfigName(auditLog.getRuleConfigName());
                    dto.setCreatedAt(auditLog.getCreatedAt());

                    // 从预加载的 Map 中获取质检记录并提取批次信息
                    if (auditLog.getEntityId() != null) {
                        QualityInspection inspection = inspectionMap.get(auditLog.getEntityId());
                        if (inspection != null) {
                            dto.setProductionBatchId(inspection.getProductionBatchId());
                            com.cretas.aims.entity.ProductionBatch batch = inspection.getProductionBatchId() == null
                                    ? null : batchMap.get(inspection.getProductionBatchId());
                            if (batch != null) {
                                dto.setBatchNumber(batch.getBatchNumber());
                                dto.setProductName(batch.getProductName());
                            }
                        }
                    }

                    // 根据处置动作推断审批级别
                    dto.setApprovalLevel(getApprovalLevelForAction(auditLog.getDecisionMade()));

                    return dto;
                })
                .collect(Collectors.toList());

        return ApiResponse.success(pendingList);
    }

    /**
     * 申请处置
     * 创建一个新的处置申请，需要后续审批
     */
    @RequirePermission({"quality:read_write"})
    @RequireModule("quality_inspection")
    @PostMapping("/apply")
    @Transactional
    @Operation(summary = "申请处置", description = "提交质检处置申请")
    public ApiResponse<DispositionApplicationDTO> applyDisposition(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @Valid @RequestBody @Parameter(description = "处置申请请求") DispositionApplyRequest request,
            @RequestAttribute("userId") @Parameter(hidden = true) Long authenticatedUserId) {

        log.info("申请处置 - factoryId={}, batchId={}, action={}",
                factoryId, request.getBatchId(), request.getActionCode());

        if (!Objects.equals(request.getApplicantId(), authenticatedUserId)) {
            throw new BusinessException(400, "处置申请人必须与当前登录用户一致");
        }
        QualityInspection scopedInspection = qualityInspectionRepository.findById(request.getInspectionId())
                .orElseThrow(() -> new EntityNotFoundException("Quality inspection", request.getInspectionId()));
        validateInspectionScope(factoryId, request.getBatchId(), scopedInspection);
        scopedInspection = decisionGuard.lockInspection(factoryId, scopedInspection);
        decisionGuard.assertCanStart(scopedInspection);

        DispositionAction requestedAction;
        try {
            requestedAction = DispositionAction.valueOf(request.getActionCode());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "无效的处置动作: " + request.getActionCode());
        }
        // Q6: 已报废批次不能申请返工, 在写申请行之前拒绝 (批次锁已由 lockInspection 拿到)
        decisionGuard.assertReworkAllowed(factoryId, scopedInspection.getProductionBatchId(), requestedAction.name());
        // 动作本身不用审批的「放行」, 落在不合格未解除的批次上一样要复核 (D-S302-01)
        boolean unclearedRelease = requestedAction == DispositionAction.RELEASE
                && qualityDispositionRuleService.isAwaitingDisposition(scopedInspection);
        if (!requestedAction.requiresApproval() && !unclearedRelease) {
            throw new BusinessException(400, "该处置动作无需审批，请直接执行");
        }
        String approvalLevel = unclearedRelease
                ? DispositionAction.CONDITIONAL_RELEASE.getApprovalLevel() : requestedAction.getApprovalLevel();

        // 创建审计日志记录申请
        DecisionAuditLog auditLog = DecisionAuditLog.builder()
                .factoryId(factoryId)
                .entityType("QualityInspection")
                .entityId(request.getInspectionId())
                .decisionType(DecisionAuditLog.DecisionType.APPROVAL)
                .decisionMade(requestedAction.name())
                .reason(request.getReason())
                .executorId(authenticatedUserId)
                .executorActorType(com.cretas.aims.security.ActorIdentityGuard.actingActorType(authenticatedUserId))
                .executorName(authenticatedUserName(factoryId, authenticatedUserId))
                .executionMode(DecisionAuditLog.ExecutionMode.MANUAL)
                .requiresApproval(true)
                .approvalStatus(DecisionAuditLog.ApprovalStatus.PENDING)
                .previousState("PENDING_REVIEW")
                .newState("PENDING_APPROVAL")
                .build();

        auditLog = decisionAuditLogRepository.save(auditLog);

        // 发送审批通知
        try {
            notificationService.sendNotification(
                    factoryId,
                    "QUALITY_DISPOSITION_APPLY",
                    "质检处置申请",
                    String.format("批次 %d 的质检处置申请（%s）需要审批",
                            request.getBatchId(), request.getActionCode()),
                    Map.of("applicationId", auditLog.getId(),
                            "batchId", request.getBatchId(),
                            "action", request.getActionCode())
            );
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            log.warn("发送处置申请通知失败", e);
        }

        // 发送质检处置申请推送通知
        try {
            Map<String, Object> pushData = new HashMap<>();
            pushData.put("type", "quality_disposition_apply");
            pushData.put("applicationId", auditLog.getId());
            pushData.put("batchId", request.getBatchId());
            pushData.put("actionCode", request.getActionCode());
            pushData.put("screen", "QualityDispositionApproval");

            // 发送到工厂相关人员（审批人）
            Long inspectionIdLong = null;
            try {
                inspectionIdLong = Long.parseLong(request.getInspectionId());
            } catch (BusinessException be) {
                throw be;
            } catch (NumberFormatException e) {
                log.warn("无法解析 inspectionId: {}", request.getInspectionId());
            }
            pushNotificationService.sendQualityNotification(
                    authenticatedUserId, // 暂时发给申请人，实际应发给审批人
                    inspectionIdLong,
                    request.getActionCode(),
                    String.format("批次 %d 的质检处置申请需要审批", request.getBatchId())
            );
            log.info("质检处置申请推送通知已发送: applicationId={}", auditLog.getId());
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            log.warn("发送质检处置申请推送通知失败", e);
        }

        DispositionApplicationDTO dto = DispositionApplicationDTO.builder()
                .applicationId(auditLog.getId())
                .batchId(request.getBatchId())
                .inspectionId(request.getInspectionId())
                .actionCode(request.getActionCode())
                .status("PENDING_APPROVAL")
                .approvalLevel(approvalLevel)
                .applicantId(authenticatedUserId)
                .applicantName(auditLog.getExecutorName())
                .createdAt(auditLog.getCreatedAt())
                .message("处置申请已提交，等待审批")
                .build();

        log.info("处置申请已创建 - applicationId={}", auditLog.getId());

        return ApiResponse.success(dto);
    }

    /**
     * 审批处置申请
     */
    // 纪律排查 B3: 谁能审批按权限码 (默认 = 原名单 quality_manager / factory_super_admin / permission_admin, 各厂可改)
    @RequirePermission({"approval_quality_disposition:approve"})
    @RequireModule("quality_inspection")
    @PostMapping("/{id}/approve")
    @Transactional
    @Operation(summary = "审批处置", description = "审批或拒绝质检处置申请")
    public ApiResponse<DispositionApprovalResultDTO> approveDisposition(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @PathVariable @Parameter(description = "处置申请ID", example = "a1b2c3d4-e5f6-7890-abcd-ef1234567890") String id,
            @Valid @RequestBody @Parameter(description = "审批请求") DispositionApproveRequest request,
            @RequestAttribute("userId") @Parameter(hidden = true) Long authenticatedUserId) {

        log.info("审批处置 - factoryId={}, id={}, approved={}", factoryId, id, request.getApproved());

        // 查找审计日志
        DecisionAuditLog auditLog = decisionAuditLogRepository.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("Decision audit log", id));

        // 验证工厂ID
        if (!auditLog.getFactoryId().equals(factoryId)) {
            throw new BusinessException(400, "无权审批此处置申请");
        }
        validatePendingApprovalIdentity(auditLog, request, authenticatedUserId);
        if (!"QualityInspection".equals(auditLog.getEntityType())) {
            throw new BusinessException(400, "该申请不是质检处置申请");
        }
        String linkedInspectionId = auditLog.getEntityId();
        QualityInspection currentInspection = qualityInspectionRepository.findById(linkedInspectionId)
                .orElseThrow(() -> new BusinessException(500, "审批执行失败，处置申请未生效"));
        currentInspection = decisionGuard.lockInspection(factoryId, currentInspection);
        // Lock order: production batch, inspection refresh, approval row, then inventory.
        // Reload the managed audit after waiting so a concurrent winner cannot be overwritten.
        decisionGuard.refreshApproval(auditLog);
        com.cretas.aims.service.workflow.FactorySelfApprovalGate.Decision selfDecision =
                validatePendingApprovalIdentity(auditLog, request, authenticatedUserId);
        if (request.getApproved()) {
            // Q6: 返工申请提交后批次被报废 (或报废前留下的旧申请) —— 批准之前、改审批行之前拒绝
            decisionGuard.assertReworkAllowed(factoryId, currentInspection.getProductionBatchId(),
                    auditLog.getDecisionMade());
            decisionGuard.assertApprovalCurrent(currentInspection);
        }

        // 更新审批状态
        auditLog.setApprovalStatus(request.getApproved()
                ? DecisionAuditLog.ApprovalStatus.APPROVED
                : DecisionAuditLog.ApprovalStatus.REJECTED);
        auditLog.setApproverId(authenticatedUserId);
        auditLog.setApproverActorType(com.cretas.aims.security.ActorIdentityGuard.actingActorType(authenticatedUserId));
        auditLog.setApproverName(authenticatedUserName(factoryId, authenticatedUserId));
        auditLog.setApprovalComment(request.getComment());
        auditLog.setApprovedAt(LocalDateTime.now());
        auditLog.setSelfApproved(selfDecision.selfApproved());
        auditLog.setSelfApprovalReason(selfDecision.selfApproved() ? selfDecision.reason() : null);

        if (request.getApproved()) {
            auditLog.setNewState("APPROVED");
        } else {
            auditLog.setNewState("REJECTED");
        }

        auditLog = decisionAuditLogRepository.save(auditLog);

        // 获取批次ID用于通知
        Long productionBatchId = null;
        String executionStatus = null;
        String newBatchStatus = null;
        String executionMessage = null;
        Integer finishedGoodsHeld = null;

        // 如果批准，执行处置动作
        if (request.getApproved()) {
            try {
                String inspectionId = auditLog.getEntityId();
                QualityInspection inspection = qualityInspectionRepository.findById(inspectionId)
                        .orElseThrow(() -> new EntityNotFoundException(
                                "Quality inspection", inspectionId));
                validateInspectionScope(factoryId, inspection.getProductionBatchId(), inspection);
                productionBatchId = inspection.getProductionBatchId();
                DispositionAction action = DispositionAction.valueOf(auditLog.getDecisionMade());
                var executionResult = qualityDispositionRuleService.executeApprovedDisposition(
                        factoryId, inspection, action,
                        authenticatedUserId,
                        "审批通过后执行: " + request.getComment()
                );
                executionStatus = "EXECUTED";
                newBatchStatus = executionResult.getNewBatchStatus();
                // Q2/Q4: 还有成品留在隔离 (同计划还有几批没解除 / 报废召回批次的货 / 分不清归属) 要原话告诉审批人
                executionMessage = executionResult.getMessage();
                finishedGoodsHeld = executionResult.getFinishedGoodsHeld();
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                log.error("审批通过后执行处置失败，回滚审批", e);
                throw new BusinessException(500, "审批执行失败，处置申请未生效");
            }
        }

        // 发送通知
        try {
            String notificationMessage = productionBatchId != null
                    ? String.format("批次 %d 的质检处置申请已%s", productionBatchId, request.getApproved() ? "批准" : "拒绝")
                    : String.format("质检处置申请 %s 已%s", id, request.getApproved() ? "批准" : "拒绝");

            Map<String, Object> notificationData = new HashMap<>();
            notificationData.put("applicationId", id);
            notificationData.put("approved", request.getApproved());
            if (productionBatchId != null) {
                notificationData.put("batchId", productionBatchId);
            }

            notificationService.sendNotification(
                    factoryId,
                    request.getApproved() ? "QUALITY_DISPOSITION_APPROVED" : "QUALITY_DISPOSITION_REJECTED",
                    request.getApproved() ? "质检处置已批准" : "质检处置已拒绝",
                    notificationMessage,
                    notificationData
            );
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            log.warn("发送审批通知失败", e);
        }

        // 发送审批结果推送通知给申请人
        try {
            Long applicantId = auditLog.getExecutorId();
            // R6: 推送按工厂 users 编号发; 平台账号的申请不能推给同号的工厂用户
            if (applicantId != null && auditLog.getExecutorActorType()
                    != com.cretas.aims.security.AuthenticatedActorType.PLATFORM_ADMIN) {
                Long entityIdLong = null;
                try {
                    entityIdLong = Long.parseLong(auditLog.getEntityId());
                } catch (BusinessException be) {
                    throw be;
                } catch (NumberFormatException e) {
                    log.warn("无法解析 entityId: {}", auditLog.getEntityId());
                }
                String resultText = request.getApproved() ? "已批准" : "已拒绝";
                pushNotificationService.sendQualityNotification(
                        applicantId,
                        entityIdLong,
                        request.getApproved() ? "APPROVED" : "REJECTED",
                        String.format("您的质检处置申请%s: %s", resultText,
                                request.getComment() != null ? request.getComment() : auditLog.getDecisionMade())
                );
                log.info("质检处置审批结果推送通知已发送: applicationId={}, applicantId={}", id, applicantId);
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            log.warn("发送审批结果推送通知失败", e);
        }

        DispositionApprovalResultDTO dto = DispositionApprovalResultDTO.builder()
                .applicationId(id)
                .batchId(productionBatchId)
                .approved(request.getApproved())
                .approverId(authenticatedUserId)
                .approverName(auditLog.getApproverName())
                .comment(request.getComment())
                .approvedAt(auditLog.getApprovedAt())
                .executionStatus(executionStatus)
                .newBatchStatus(newBatchStatus)
                .finishedGoodsHeld(finishedGoodsHeld)
                .message(request.getApproved()
                        ? "处置申请已批准" + (executionMessage != null ? "；" + executionMessage : "")
                        : "处置申请已拒绝")
                .build();

        log.info("处置审批完成 - id={}, approved={}", id, request.getApproved());

        return ApiResponse.success(dto);
    }

    /**
     * 获取处置动作对应的审批级别
     */
    private String getApprovalLevelForAction(String actionCode) {
        try {
            DispositionAction action = DispositionAction.valueOf(actionCode);
            return getActionApprovalLevel(action);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            return "SUPERVISOR";
        }
    }

    // ==================== 私有辅助方法 ====================

    private void validateInspectionScope(
            String factoryId,
            Long requestedBatchId,
            QualityInspection inspection) {
        if (!Objects.equals(factoryId, inspection.getFactoryId())) {
            throw new BusinessException(400, "质检记录不属于当前工厂");
        }
        if (!Objects.equals(requestedBatchId, inspection.getProductionBatchId())) {
            throw new BusinessException(400, "质检记录与生产批次不匹配");
        }
    }

    /**
     * 获取动作完整描述
     */
    private String getActionFullDescription(DispositionAction action) {
        switch (action) {
            case RELEASE:
                return "直接放行 - 质检合格，允许进入下一工序";
            case CONDITIONAL_RELEASE:
                return "条件放行 - 有限期或有条件使用";
            case REWORK:
                return "返工 - 可修复的不合格品，需要重新加工";
            case SCRAP:
                return "报废 - 无法修复的严重不合格品";
            case SPECIAL_APPROVAL:
                return "特批申请 - 超出常规规则，需要高级审批";
            case HOLD:
                return "待定 - 需要进一步检测或评估";
            default:
                return action.getDescription();
        }
    }

    /**
     * 判断动作是否需要审批
     */
    private Boolean getActionRequiresApproval(DispositionAction action) {
        return action.requiresApproval();
    }

    /**
     * 获取审批级别
     */
    private String getActionApprovalLevel(DispositionAction action) {
        return action.getApprovalLevel();
    }

    /**
     * 获取适用条件说明
     */
    private String getActionApplicableCondition(DispositionAction action) {
        switch (action) {
            case RELEASE:
                return "合格率 >= 95%";
            case CONDITIONAL_RELEASE:
                return "合格率 85-95%";
            case REWORK:
                return "合格率 70-85%";
            case SCRAP:
                return "缺陷率 >= 50% 或合格率 < 60%";
            case SPECIAL_APPROVAL:
                return "不满足常规规则";
            case HOLD:
                return "需要进一步评估";
            default:
                return "";
        }
    }

    /**
     * 构建下一步操作说明
     */
    private String buildNextSteps(DispositionExecutionResult result) {
        if (result.isApprovalInitiated()) {
            return "处置请求已提交审批，请等待审批结果";
        }

        switch (result.getExecutedAction()) {
            case RELEASE:
                return "批次已放行，可以进入下一工序或出库";
            case CONDITIONAL_RELEASE:
                return "批次已条件放行，请注意使用限制";
            case REWORK:
                return "批次需要返工，请安排返工计划";
            case SCRAP:
                return "批次已标记为报废，请执行报废流程";
            case HOLD:
                return "批次已暂停，请等待进一步指示";
            default:
                return "请查看处置结果并采取相应行动";
        }
    }
}
