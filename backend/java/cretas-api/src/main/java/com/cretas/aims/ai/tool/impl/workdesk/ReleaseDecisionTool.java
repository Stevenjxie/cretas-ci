package com.cretas.aims.ai.tool.impl.workdesk;

import com.cretas.aims.security.QualityReadAccess;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.service.quality.QualityDispositionInventoryService;
import com.cretas.aims.service.quality.QualityDispositionInventoryService.FlipDecision;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 质量主管放行决策 Tool — Sprint 8 P4c (质量主管 Workdesk 灵魂 Tool).
 *
 * <p>用于质量主管基于综合 audit (质检 + HACCP + 添加剂 + 客户标准) 后做出最终
 * 放行 / 退货决策, 修改 MaterialBatch.status:
 * <ul>
 *   <li>{@code RELEASED} → INSPECTING / FRESH / FROZEN → AVAILABLE (放行进入流转)</li>
 *   <li>{@code REJECTED} → INSPECTING / FRESH / FROZEN → DEFECTIVE (拒收/退货)</li>
 * </ul>
 *
 * <p>防呆 4 位一体 + R1+R2+R3+R4:
 * <ul>
 *   <li>R1 max preview: 显当前 status + 新 status + 数量 + audit 结果</li>
 *   <li>R2 context: 含批次号 / 物料名 / 决策类型</li>
 *   <li>R3 dropdown: decision 限 'RELEASED' | 'REJECTED'</li>
 *   <li>R4 幂等: 已是 AVAILABLE → 重复放行返 ALREADY_RELEASED; 已 DEFECTIVE → ALREADY_REJECTED</li>
 * </ul>
 *
 * <p>WRITE + Preview BLOCKING (放行决策不可撤销, 必须确认).
 *
 * <p>LLM 触发场景:
 * <ul>
 *   <li>"放行 B-X"</li>
 *   <li>"卤猪蹄批次放行"</li>
 *   <li>"退货 B-X 不合格"</li>
 *   <li>"质检通过准放"</li>
 * </ul>
 *
 * <p>Intent Code: {@code RELEASE_DECISION}
 *
 * @author Cretas Team
 * @since 2026-05-20 (Sprint 8 P4c)
 */
@Slf4j
@Component
public class ReleaseDecisionTool extends AbstractBusinessTool {

    /** R3 valid decisions (dropdown, not free text). */
    private static final Set<String> VALID_DECISIONS = Set.of("RELEASED", "REJECTED");

    /**
     * 可放行/拒收的源 status 白名单 — 与质检处置→库存桥接 {@link QualityDispositionInventoryService#RELEASABLE_FROM}
     * <b>共用同一 single source of truth</b> (防两条放行路径逻辑漂移)。DEFECTIVE / USED_UP 等已是终态不可改。
     */
    private static final Set<MaterialBatchStatus> RELEASABLE_FROM =
            QualityDispositionInventoryService.RELEASABLE_FROM;

    @Autowired
    private MaterialBatchRepository materialBatchRepository;

    @Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    /**
     * 纪律排查 A3: 这是质检放行的一条路, 必须与 HTTP 质检放行同一权限 ({@code quality:read_write}),
     * 否则仓管经 AI 说一句「放行」就绕过了「只能质检放行」。required=false 仅为单测; 未装配一律拒绝 (fail-closed)。
     */
    @Autowired(required = false)
    private com.cretas.aims.ai.tool.ToolRbacGuard rbacGuard;

    /** 纪律排查 A3: 放行台账。required=false 仅为单测; 未装配时放行拒绝 (fail-closed)。 */
    @Autowired(required = false)
    private com.cretas.aims.service.discipline.MaterialBatchReleaseGuard releaseGuard;

    /** D-S411-04 M2: 质检放行判了不合格的原料不能经本工具放回可用。必注入 (缺了直接报错, 不当「没判过」)。 */
    @Autowired
    private com.cretas.aims.repository.quality.QcReleaseRecordRepository qcReleaseRecordRepository;

    /** 工序超时复检判废同样不能经本工具放回可用 (与质检放行记录一起进 MaterialQcRejectionGuard)。必注入。 */
    @Autowired
    private com.cretas.aims.repository.foodsafety.ProcessTimeLimitEventRepository processTimeLimitEventRepository;

    /** SEC-QUALITY-READS-REST-1206: write tool, quality:read_write only (same as the App's quality writes). */
    @Override
    public java.util.Set<String> getRequiredPermissions() {
        return QualityReadAccess.WRITE_PERMISSIONS;
    }

    @Override
    public String getToolName() {
        return "release_decision";
    }

    @Override
    public String getDescription() {
        return "质量主管批次放行决策 (WRITE + Preview BLOCKING) — 修改 MaterialBatch.status: " +
                "RELEASED → AVAILABLE (放行进入流转) / REJECTED → DEFECTIVE (退货). " +
                "LLM 触发: '放行 B-X' / '卤猪蹄批次放行' / '退货 B-X 不合格' / '质检通过准放'. " +
                "防呆 R1+R2+R3+R4: preview 必显当前/新 status + 数量 + 决策类型. " +
                "R3 decision 限 'RELEASED' | 'REJECTED'. R4 幂等防重复决策.";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> properties = new HashMap<>();

        Map<String, Object> batchNumber = new HashMap<>();
        batchNumber.put("type", "string");
        batchNumber.put("description", "批次号 (必填), e.g. B-20260518-A03");
        properties.put("batchNumber", batchNumber);

        Map<String, Object> decision = new HashMap<>();
        decision.put("type", "string");
        decision.put("enum", List.of("RELEASED", "REJECTED"));
        decision.put("description", "决策: RELEASED (放行进入流转) | REJECTED (退货/废弃)");
        properties.put("decision", decision);

        Map<String, Object> notes = new HashMap<>();
        notes.put("type", "string");
        notes.put("description",
                "决策理由 (REJECTED 必填). e.g. '质检合格率 99%, 放行' / '亚硝酸盐超限, 退货'");
        properties.put("notes", notes);

        schema.put("properties", properties);
        schema.put("required", List.of("batchNumber", "decision"));
        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return List.of("batchNumber", "decision");
    }

    @Override
    public boolean supportsPreview() {
        return true;
    }

    @Override
    public ToolExecutor.ActionType getActionType() {
        return ToolExecutor.ActionType.WRITE;
    }

    @Override
    public ToolExecutor.RiskLevel getRiskLevel() {
        return ToolExecutor.RiskLevel.HIGH;
    }

    @Override
    protected Map<String, Object> doPreview(String factoryId,
            Map<String, Object> params, Map<String, Object> context) throws Exception {
        String batchNumber = getString(params, "batchNumber");
        String decision = getString(params, "decision");
        String notes = getString(params, "notes", "");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "PREVIEW");
        result.put("severity", "BLOCKING");
        result.put("batchNumber", batchNumber);
        result.put("decision", decision);
        result.put("notes", notes);

        // R3 校验 decision enum
        if (!VALID_DECISIONS.contains(decision)) {
            result.put("canDo", false);
            result.put("status", "INVALID_DECISION");
            result.put("message", String.format(
                    "⚠️ decision='%s' 非法, 必须是 'RELEASED' 或 'REJECTED'", decision));
            return result;
        }

        // REJECTED 必填 notes
        if ("REJECTED".equals(decision) && notes.isBlank()) {
            result.put("canDo", false);
            result.put("status", "MISSING_REJECT_REASON");
            result.put("message", "⚠️ 退货决策必须填 notes (拒收理由), 例如: '亚硝酸盐超限'");
            return result;
        }

        Optional<MaterialBatch> opt = materialBatchRepository
                .findByFactoryIdAndBatchNumber(factoryId, batchNumber);
        if (opt.isEmpty()) {
            result.put("canDo", false);
            result.put("status", "BATCH_NOT_FOUND");
            result.put("message", String.format("⚠️ 批次 %s 不存在或非本工厂", batchNumber));
            return result;
        }

        MaterialBatch batch = opt.get();
        MaterialBatchStatus currentStatus = batch.getStatus();
        result.put("materialTypeId", batch.getMaterialTypeId());
        result.put("currentStatus", currentStatus != null ? currentStatus.name() : "UNKNOWN");
        result.put("currentStatusDisplay",
                currentStatus != null ? currentStatus.getDisplayName() : "未知");
        result.put("currentQuantity", batch.getReceiptQuantity());
        result.put("quantityUnit", batch.getQuantityUnit());
        result.put("productionDate", batch.getProductionDate());
        result.put("expireDate", batch.getExpireDate());

        MaterialBatchStatus newStatus = "RELEASED".equals(decision)
                ? MaterialBatchStatus.AVAILABLE
                : MaterialBatchStatus.DEFECTIVE;
        result.put("newStatus", newStatus.name());
        result.put("newStatusDisplay", newStatus.getDisplayName());

        // R4 幂等检查
        if ("RELEASED".equals(decision) && currentStatus == MaterialBatchStatus.AVAILABLE) {
            result.put("canDo", false);
            result.put("status", "ALREADY_RELEASED");
            result.put("message", String.format(
                    "ℹ️ 批次 %s 已是「%s」(已放行), 无需重复决策", batchNumber, statusLabel(currentStatus)));
            return result;
        }
        if ("REJECTED".equals(decision) && currentStatus == MaterialBatchStatus.DEFECTIVE) {
            result.put("canDo", false);
            result.put("status", "ALREADY_REJECTED");
            result.put("message", String.format(
                    "ℹ️ 批次 %s 已是「%s」(已退货), 无需重复决策", batchNumber, statusLabel(currentStatus)));
            return result;
        }

        // 缺口 11 (审查低 10): 在制批次的待检只能走质检放行
        if (QualityDispositionInventoryService.evaluateMaterialFlip(batch, newStatus)
                == FlipDecision.QC_RELEASE_REQUIRED) {
            result.put("canDo", false);
            result.put("status", "QC_RELEASE_REQUIRED");
            result.put("message", "⛔ 批次 " + batchNumber + "："
                    + QualityDispositionInventoryService.QC_RELEASE_REQUIRED_MESSAGE);
            return result;
        }

        // D-S411-04 M2: 质检放行判了不合格的原料, 这里不能放回可用
        if (com.cretas.aims.service.quality.release.MaterialQcRejectionGuard.blocks(
                qcReleaseRecordRepository, processTimeLimitEventRepository, batch, newStatus)) {
            result.put("canDo", false);
            result.put("status", com.cretas.aims.service.quality.release.MaterialQcRejectionGuard.CODE);
            result.put("message", "⛔ " + com.cretas.aims.service.quality.release.MaterialQcRejectionGuard.message(batch)
                    + "。" + com.cretas.aims.service.quality.release.MaterialQcRejectionGuard.HINT);
            return result;
        }

        // 状态合法性: 是否可改
        if (currentStatus != null && !RELEASABLE_FROM.contains(currentStatus)
                && currentStatus != MaterialBatchStatus.AVAILABLE
                && currentStatus != MaterialBatchStatus.DEFECTIVE) {
            result.put("canDo", false);
            result.put("status", "INVALID_TRANSITION");
            result.put("message", String.format(
                    "⛔ 批次 %s 当前状态是「%s」, 不可修改 (已耗尽 / 已用完 / 已过期 / 已报废等终态)",
                    batchNumber, statusLabel(currentStatus)));
            return result;
        }

        result.put("canDo", true);
        result.put("message", String.format(
                "🔒 [BLOCKING] 确认决策 → 批次 %s (%s %s), 从「%s」变更为「%s」. " +
                "%s. 此决策记入 audit log 不可撤销.",
                batchNumber, batch.getReceiptQuantity(), batch.getQuantityUnit(),
                statusLabel(currentStatus),
                statusLabel(newStatus),
                "RELEASED".equals(decision) ? "放行后可用于生产/出货" : "退货后不可用, 待后续处置"));
        return result;
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId,
            Map<String, Object> params, Map<String, Object> context) throws Exception {
        String batchNumber = getString(params, "batchNumber");
        String decision = getString(params, "decision");
        String notes = getString(params, "notes", "");
        Long userId = getUserId(context);

        log.info("release_decision — factory={} batch={} decision={} notes={} userId={}",
                factoryId, batchNumber, decision, notes, userId);

        if (rbacGuard == null || !rbacGuard.hasAnyPermission(context, "quality:read_write")) {
            log.warn("W5 AI-RBAC: release_decision 被拒, userId={}", context != null ? context.get("userId") : null);
            Map<String, Object> denied = new LinkedHashMap<>();
            denied.put("denied", true);
            denied.put("message", rbacGuard != null
                    ? rbacGuard.denyMessage(context, "质检放行/退货决策", "quality:read_write")
                    : "质检放行权限校验未装配, 拒绝执行");
            return denied;
        }

        // R3 重做校验 (防 client 绕 preview)
        if (!VALID_DECISIONS.contains(decision)) {
            throw new IllegalArgumentException(
                    String.format("decision='%s' 非法, 必须是 RELEASED 或 REJECTED", decision));
        }
        if ("REJECTED".equals(decision) && notes.isBlank()) {
            throw new IllegalArgumentException("退货决策必须填 notes (拒收理由)");
        }

        Optional<MaterialBatch> opt = materialBatchRepository
                .findByFactoryIdAndBatchNumber(factoryId, batchNumber);
        if (opt.isEmpty()) {
            throw new IllegalArgumentException(
                    String.format("批次 %s 不存在或非本工厂", batchNumber));
        }
        MaterialBatch batch = opt.get();
        MaterialBatchStatus prevStatus = batch.getStatus();

        MaterialBatchStatus newStatus = "RELEASED".equals(decision)
                ? MaterialBatchStatus.AVAILABLE
                : MaterialBatchStatus.DEFECTIVE;

        // R4 幂等 + 终态校验 — 复用与质检处置桥接共享的纯函数守卫 (single source of truth, 防漂移)
        FlipDecision flip = QualityDispositionInventoryService.evaluateMaterialFlip(batch, newStatus);
        if (flip == FlipDecision.QC_RELEASE_REQUIRED) {
            throw new IllegalStateException("批次 " + batchNumber + "："
                    + QualityDispositionInventoryService.QC_RELEASE_REQUIRED_MESSAGE);
        }
        if (flip == FlipDecision.ALREADY_IN_TARGET) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", "RELEASED".equals(decision) ? "ALREADY_RELEASED" : "ALREADY_REJECTED");
            data.put("batchNumber", batchNumber);
            data.put("currentStatus", prevStatus.name());
            data.put("message", String.format(
                    "ℹ️ 批次 %s 已是「%s」, 决策未重复执行", batchNumber, statusLabel(prevStatus)));
            return data;
        }
        if (flip == FlipDecision.INVALID_TERMINAL) {
            throw new IllegalStateException(String.format(
                    "批次 %s 当前状态是「%s」, 不可修改 (终态)", batchNumber, statusLabel(prevStatus)));
        }
        // D-S411-04 M2 (防 client 绕 preview): 质检放行判了不合格的原料不能放回可用
        com.cretas.aims.service.quality.release.MaterialQcRejectionGuard.assertMayBecome(
                qcReleaseRecordRepository, processTimeLimitEventRepository, batch, newStatus);

        boolean release = com.cretas.aims.service.discipline.MaterialBatchReleaseGuard.isRelease(prevStatus, newStatus);
        if (release && releaseGuard == null) {
            throw new IllegalStateException("批次放行台账未装配, 拒绝放行 (纪律排查 A3)");
        }
        // 走共用翻转 (改状态 + 保存 + 放行 / 离开质检中事件); 上面已排除非 FLIP 的情形 (D-S411-04 复审 R1)
        QualityDispositionInventoryService.applyMaterialFlip(materialBatchRepository, eventPublisher, this, batch, newStatus);
        // #1590 遗留 M5: 放行被冻结的批次还原冻结前状态 (冻品回冻品等), 回执与台账按实际写入的状态
        newStatus = batch.getStatus();
        if (release) {
            releaseGuard.recordIfRelease(factoryId, batch, prevStatus, newStatus,
                    com.cretas.aims.entity.material.MaterialBatchRelease.Channel.QC_RELEASE_DECISION,
                    notes, null, userId, getUserRole(context));
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("batchNumber", batchNumber);
        data.put("decision", decision);
        data.put("previousStatus", prevStatus != null ? prevStatus.name() : null);
        data.put("newStatus", newStatus.name());
        data.put("notes", notes);
        data.put("decidedBy", userId);
        data.put("nextActionHint", "RELEASED".equals(decision)
                ? "批次已放行, 可在生产/出货流程中使用"
                : "批次已退货, 请联系采购员协调退货流程");

        String message = String.format(
                "%s 批次 %s 决策已执行: 「%s」→「%s」%s",
                "RELEASED".equals(decision) ? "✅" : "⛔",
                batchNumber,
                statusLabel(prevStatus),
                statusLabel(newStatus),
                notes.isBlank() ? "" : " (备注: " + notes + ")");
        return buildSimpleResult(message, data);
    }

    /** 给人看的状态名 (枚举自带的中文名); 没有状态写「未知」。⛔ 不把 INSPECTING 这类状态码拼进文案。 */
    private static String statusLabel(MaterialBatchStatus status) {
        return status != null ? status.getDisplayName() : "未知";
    }

    /** spec §8.2 有副作用, 须走 W0 写确认闸 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.WRITE;
    }
}
