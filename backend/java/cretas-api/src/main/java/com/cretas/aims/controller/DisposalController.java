package com.cretas.aims.controller;

import com.cretas.aims.dto.disposal.ApproveDisposalRequest;
import com.cretas.aims.dto.disposal.CreateDisposalRecordRequest;
import com.cretas.aims.dto.disposal.RejectDisposalRequest;
import com.cretas.aims.dto.disposal.UpdateDisposalRecordRequest;
import com.cretas.aims.entity.DisposalRecord;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.service.DisposalRecordService;
import com.cretas.aims.util.ErrorSanitizer;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import com.cretas.aims.annotation.RequireModule;

/**
 * 报废记录控制器
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/disposal-records")
@RequiredArgsConstructor
@Tag(name = "报废管理", description = "报废记录管理相关接口，包括报废记录的创建、查询、审批、统计分析等功能，支持按类型（原材料/产品/设备）分类管理")
@RequireModule("quality_inspection")
public class DisposalController {

    /**
     * 报废审批要求「财务经理或工厂管理员」(DisposalRecordService#assertApprovalRole), 财务经理却没有
     * 质检模块 ⇒ 审批链最后一步没人走得到 (Owner 2026-11-04 裁定: 只放开这条路径)。
     *
     * <p>⛔ 不给财务质检模块: 只有 审批 / 拒绝 和审批要读的 列表 / 详情 / 待审批 / 凭证 这几条挂这个角色,
     * 新建、修改、删除、统计仍然只认质检模块; 同持 finance 的出纳也不在内。
     * 硬约束 8 登记: 本类 14 个端点, 改 6 处; 其余 8 处 (eligible-finished-goods / 新建 / 修改 /
     * 删除 / date-range / stats 两条 / recyclable) 故意不改, 都不在审批路径上。
     */
    private static final String APPROVER_ROLE = "finance_manager";

    private final DisposalRecordService disposalRecordService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.OssService ossService;

    /**
     * 当前账号能不能审批报废 —— App 审批按钮的唯一依据 (不再各留一份角色名单)。
     * 与 approve / reject 的后端守卫读同一份判断 ({@code DisposalRecordService#canApprove})。
     * 硬约束 8 登记: 本类 14 个端点 + 本条新增 1 个 = 15; 本条故意只挂模块 + alsoAllowRoles, 不加 @RequirePermission:
     * 它只回答「我能不能审批」, 谁都可以问。
     */
    @GetMapping("/approval-permission")
    @RequireModule(value = "quality_inspection", alsoAllowRoles = APPROVER_ROLE)
    @Operation(summary = "当前账号是否有报废审批权限")
    public ResponseEntity<?> getApprovalPermission(@PathVariable String factoryId, HttpServletRequest httpRequest) {
        return ResponseEntity.ok(Map.of("success", true, "data",
                Map.of("canApprove", disposalRecordService.canApprove(factoryId, extractRole(httpRequest)))));
    }

    @GetMapping("/{id}/vouchers")
    @RequirePermission({"finance:read", "finance:read_write"})
    @RequireModule(value = "quality_inspection", alsoAllowRoles = APPROVER_ROLE)
    @Operation(summary = "查看报废对应的原始、红字及成本修订凭证")
    public ResponseEntity<?> getAccountingVouchers(@PathVariable String factoryId, @PathVariable Long id) {
        return ResponseEntity.ok(Map.of("success",true,"data",disposalRecordService.getAccountingHistory(factoryId,id)));
    }

    @GetMapping("/eligible-finished-goods")
    @RequirePermission({"warehouse:read_write", "quality:read", "quality:read_write"})
    @Operation(summary = "废弃申请可选成品批次", description = "仅返回未发货、未预留且可用量大于零的成品余额")
    public ResponseEntity<?> getEligibleFinishedGoods(@PathVariable String factoryId) {
        return ResponseEntity.ok(Map.of("success", true,
                "data", disposalRecordService.getEligibleFinishedGoods(factoryId)));
    }

    /**
     * 获取报废记录列表（分页）
     */
    @GetMapping
    @RequireModule(value = "quality_inspection", alsoAllowRoles = APPROVER_ROLE)
    @Operation(summary = "获取报废记录列表", description = "分页查询指定工厂的报废记录，支持按类型筛选。返回分页信息和报废记录列表")
    public ResponseEntity<?> getDisposalRecords(
            @PathVariable @Parameter(description = "工厂ID", example = "F001", required = true) String factoryId,
            @RequestParam(defaultValue = "0") @Parameter(description = "页码（0-based）", example = "0") int page,
            @RequestParam(defaultValue = "10") @Parameter(description = "每页大小", example = "10") int size,
            @RequestParam(required = false) @Parameter(description = "报废类型过滤：material（原材料）/product（产品）/equipment（设备）", example = "material") String type,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String finishedGoodsBatchId) {
        try {
            Page<DisposalRecord> records = disposalRecordService.getByFactoryIdWithFilters(
                    factoryId, type, status, keyword, finishedGoodsBatchId, page, size);

            Map<String, Object> response = new HashMap<>();
            response.put("success", true);
            response.put("data", records.getContent());
            response.put("page", page);
            response.put("size", size);
            response.put("totalElements", records.getTotalElements());
            response.put("totalPages", records.getTotalPages());
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("获取报废记录失败", e);
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", ErrorSanitizer.sanitize(e)
            ));
        }
    }

    /**
     * 获取单个报废记录
     */
    @GetMapping("/{id}")
    @RequireModule(value = "quality_inspection", alsoAllowRoles = APPROVER_ROLE)
    @Operation(summary = "获取报废记录详情", description = "根据ID获取单个报废记录的详细信息，包括报废原因、数量、审批状态等")
    public ResponseEntity<?> getDisposalRecord(
            @PathVariable @Parameter(description = "工厂ID", example = "F001", required = true) String factoryId,
            @PathVariable @Parameter(description = "报废记录ID", example = "1", required = true) Long id) {
        try {
            return disposalRecordService.getById(factoryId, id)
                    .map(record -> ResponseEntity.ok(Map.of(
                        "success", true,
                        "data", record
                    )))
                    .orElse(ResponseEntity.notFound().build());
        } catch (Exception e) {
            log.error("获取报废记录失败", e);
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", ErrorSanitizer.sanitize(e)
            ));
        }
    }

    @GetMapping("/{id}/evidence/{source}/{index}/download-url")
    @RequireModule(value = "quality_inspection", alsoAllowRoles = APPROVER_ROLE)
    public ResponseEntity<?> evidenceDownloadUrl(
            @PathVariable String factoryId, @PathVariable Long id,
            @PathVariable EvidenceSource source, @PathVariable int index) {
        var missing = new com.cretas.aims.exception.BusinessException(404,
                com.cretas.aims.i18n.ErrorMessages.text("oss.readNotFound"));
        DisposalRecord record = disposalRecordService.getById(factoryId, id).orElseThrow(() -> missing);
        String stored = source == EvidenceSource.CONFIRMATION
                ? record.getCustomerConfirmationEvidence() : record.getEvidenceImages();
        String[] urls = stored == null ? new String[0] : stored.split(",");
        if (index < 0 || index >= urls.length) throw missing;
        String url = ossService.signBusinessRead(factoryId, urls[index].trim(),
                com.cretas.aims.service.attachment.AttachmentObjectScope.Purpose.DISPOSAL.directory(), "attachments");
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(Map.of("success", true, "data", Map.of("url", url)));
    }

    public enum EvidenceSource { EVIDENCE, CONFIRMATION }

    /**
     * 创建报废记录
     */
    // 🔴 2026-08-22: 加 quality。原来这个注解块**自相矛盾** ——
    //   @RequireModule 写着 quality_inspection, @RequirePermission 却只认 warehouse
    //   ⇒ 质检角色(quality_manager / quality_inspector / group_leader)在质检菜单里
    //     看得见报废入口, 点下去必 403。判定不合格 -> 报废本就是质检流程的一环。
    // ⚠️ 保留 warehouse: 仓储侧盘亏报废是另一条真实入口, ⛔ 不是替换。
    @RequirePermission({"warehouse:read_write", "quality:read_write"})
    @RequireModule("quality_inspection")
    @PostMapping
    @Operation(summary = "创建报废记录", description = "创建新的报废记录，需要指定报废类型、数量、原因等信息。创建后默认状态为待审批")
    public ResponseEntity<?> createDisposalRecord(
            @PathVariable @Parameter(description = "工厂ID", example = "F001", required = true) String factoryId,
            @Valid @RequestBody @Parameter(description = "报废记录请求") CreateDisposalRecordRequest request,
            HttpServletRequest httpRequest) {
        try {
            DisposalRecord record = toDisposalRecord(request);
            record.setFactoryId(factoryId);
            record.setApplicantId(extractApproverId(httpRequest));
            record.setApplicantName(extractApproverName(httpRequest));
            DisposalRecord created = disposalRecordService.createDisposalRecord(record);
            return ResponseEntity.ok(Map.of(
                "success", true,
                "data", created,
                "message", "报废记录创建成功"
            ));
        } catch (Exception e) {
            log.error("创建报废记录失败", e);
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", ErrorSanitizer.sanitize(e)
            ));
        }
    }

    /**
     * 更新报废记录
     */
    // 🔴 2026-08-22: 加 quality。原来这个注解块**自相矛盾** ——
    //   @RequireModule 写着 quality_inspection, @RequirePermission 却只认 warehouse
    //   ⇒ 质检角色(quality_manager / quality_inspector / group_leader)在质检菜单里
    //     看得见报废入口, 点下去必 403。判定不合格 -> 报废本就是质检流程的一环。
    // ⚠️ 保留 warehouse: 仓储侧盘亏报废是另一条真实入口, ⛔ 不是替换。
    @RequirePermission({"warehouse:read_write", "quality:read_write"})
    @RequireModule("quality_inspection")
    @PutMapping("/{id}")
    @Operation(summary = "更新报废记录", description = "更新指定的报废记录信息。注意：已审批通过的记录不可修改")
    public ResponseEntity<?> updateDisposalRecord(
            @PathVariable @Parameter(description = "工厂ID", example = "F001", required = true) String factoryId,
            @PathVariable @Parameter(description = "报废记录ID", example = "1", required = true) Long id,
            @Valid @RequestBody @Parameter(description = "更新数据，包含需要修改的字段") UpdateDisposalRecordRequest request) {
        try {
            DisposalRecord updateData = toUpdateDisposalRecord(request);
            DisposalRecord updated = disposalRecordService.updateDisposalRecord(factoryId, id, updateData);
            return ResponseEntity.ok(Map.of(
                "success", true,
                "data", updated,
                "message", "报废记录更新成功"
            ));
        } catch (BusinessException e) {
            // 改量重提要看到「最多可报损多少」原文
            throw e;
        } catch (IllegalStateException e) {
            // 状态机拒绝 (如"已审批的记录不能修改") 的 message 是安全的用户面文案,
            // 直接返回; 不经 ErrorSanitizer (它会把 IllegalStateException 抹成通用"操作失败")。
            log.warn("更新报废记录被拒绝: {}", e.getMessage());
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", e.getMessage() != null ? e.getMessage() : "记录当前状态不允许修改"
            ));
        } catch (Exception e) {
            log.error("更新报废记录失败", e);
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", ErrorSanitizer.sanitize(e)
            ));
        }
    }

    /**
     * 审批报废记录 (通过)。
     *
     * <p>F-BUG-1: 审批信息 (approverId/approverName) 不再来自请求体 (前端只传空 body 即可),
     * 而由后端从 JWT token 取 (F-BUG-4)。F-BUG-5: 强制财务/工厂管理员角色 (service 层守卫)。
     */
    // 🔴 2026-08-22: 加 quality。原来这个注解块**自相矛盾** ——
    //   @RequireModule 写着 quality_inspection, @RequirePermission 却只认 warehouse
    //   ⇒ 质检角色(quality_manager / quality_inspector / group_leader)在质检菜单里
    //     看得见报废入口, 点下去必 403。判定不合格 -> 报废本就是质检流程的一环。
    // ⚠️ 保留 warehouse: 仓储侧盘亏报废是另一条真实入口, ⛔ 不是替换。
    @RequirePermission({"warehouse:read_write", "quality:read_write", "finance:read_write"})
    @RequireModule(value = "quality_inspection", alsoAllowRoles = APPROVER_ROLE)
    @PutMapping("/{id}/approve")
    @Operation(summary = "审批报废记录(通过)", description = "审批通过指定报废记录。审批人从登录态取, 需财务/工厂管理员角色。通过后状态变更为已批准, 库存相应减少")
    public ResponseEntity<?> approveDisposal(
            @PathVariable @Parameter(description = "工厂ID", example = "F001", required = true) String factoryId,
            @PathVariable @Parameter(description = "报废记录ID", example = "1", required = true) Long id,
            @Valid @RequestBody(required = false) @Parameter(description = "审批信息 (可选备注)") ApproveDisposalRequest request,
            HttpServletRequest httpRequest) {
        try {
            DisposalRecord approved = disposalRecordService.approveDisposal(
                    factoryId, id, extractApproverId(httpRequest), extractApproverName(httpRequest),
                    extractRole(httpRequest));
            return ResponseEntity.ok(Map.of(
                "success", true,
                "data", approved,
                "message", "报废记录审批成功"
            ));
        } catch (BusinessException e) {
            // 状态机/权限/幂等拒绝 (403/409 等) message 安全, 直接返回保留 HTTP code 语义。
            log.warn("审批报废记录被拒绝: code={}, msg={}", e.getCode(), e.getMessage());
            throw e;  // GlobalExceptionHandler 映射 code → HTTP status + actionHint
        } catch (Exception e) {
            log.error("审批报废记录失败", e);
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", ErrorSanitizer.sanitize(e)
            ));
        }
    }

    /**
     * 拒绝报废记录。
     *
     * <p>F-BUG-2: 此前无 reject 端点, 前端 "拒绝" 错误地走 approve → 反而批准+扣库存。
     * 新增独立 reject 端点 → REJECTED 状态, 不扣库存, 记拒绝原因。审批人从 token 取,
     * 强制财务/工厂管理员角色。
     */
    // 🔴 2026-08-22: 加 quality。原来这个注解块**自相矛盾** ——
    //   @RequireModule 写着 quality_inspection, @RequirePermission 却只认 warehouse
    //   ⇒ 质检角色(quality_manager / quality_inspector / group_leader)在质检菜单里
    //     看得见报废入口, 点下去必 403。判定不合格 -> 报废本就是质检流程的一环。
    // ⚠️ 保留 warehouse: 仓储侧盘亏报废是另一条真实入口, ⛔ 不是替换。
    @RequirePermission({"warehouse:read_write", "quality:read_write", "finance:read_write"})
    @RequireModule(value = "quality_inspection", alsoAllowRoles = APPROVER_ROLE)
    @PutMapping("/{id}/reject")
    @Operation(summary = "拒绝报废记录", description = "拒绝指定报废记录。审批人从登录态取, 需财务/工厂管理员角色。拒绝后状态变更为已拒绝, 库存不变")
    public ResponseEntity<?> rejectDisposal(
            @PathVariable @Parameter(description = "工厂ID", example = "F001", required = true) String factoryId,
            @PathVariable @Parameter(description = "报废记录ID", example = "1", required = true) Long id,
            @Valid @RequestBody @Parameter(description = "拒绝信息 (原因必填)") RejectDisposalRequest request,
            HttpServletRequest httpRequest) {
        try {
            DisposalRecord rejected = disposalRecordService.rejectDisposal(
                    factoryId, id, extractApproverId(httpRequest), extractApproverName(httpRequest),
                    request.getReason(), extractRole(httpRequest));
            return ResponseEntity.ok(Map.of(
                "success", true,
                "data", rejected,
                "message", "报废记录已拒绝"
            ));
        } catch (BusinessException e) {
            log.warn("拒绝报废记录被拒绝: code={}, msg={}", e.getCode(), e.getMessage());
            throw e;
        } catch (Exception e) {
            log.error("拒绝报废记录失败", e);
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", ErrorSanitizer.sanitize(e)
            ));
        }
    }

    /**
     * 删除报废记录
     */
    // 🔴 2026-08-22: 加 quality。原来这个注解块**自相矛盾** ——
    //   @RequireModule 写着 quality_inspection, @RequirePermission 却只认 warehouse
    //   ⇒ 质检角色(quality_manager / quality_inspector / group_leader)在质检菜单里
    //     看得见报废入口, 点下去必 403。判定不合格 -> 报废本就是质检流程的一环。
    // ⚠️ 保留 warehouse: 仓储侧盘亏报废是另一条真实入口, ⛔ 不是替换。
    @RequirePermission({"warehouse:read_write", "quality:read_write"})
    @RequireModule("quality_inspection")
    @DeleteMapping("/{id}")
    @Operation(summary = "删除报废记录", description = "删除指定的报废记录。注意：已审批通过的记录不可删除")
    public ResponseEntity<?> deleteDisposalRecord(
            @PathVariable @Parameter(description = "工厂ID", example = "F001", required = true) String factoryId,
            @PathVariable @Parameter(description = "报废记录ID", example = "1", required = true) Long id) {
        try {
            disposalRecordService.deleteDisposalRecord(factoryId, id);
            return ResponseEntity.ok(Map.of(
                "success", true,
                "message", "报废记录删除成功"
            ));
        } catch (IllegalStateException e) {
            // 状态机拒绝 (如"已审批的记录不能删除") message 安全, 直接返回; 不经 ErrorSanitizer。
            log.warn("删除报废记录被拒绝: {}", e.getMessage());
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", e.getMessage() != null ? e.getMessage() : "记录当前状态不允许删除"
            ));
        } catch (Exception e) {
            log.error("删除报废记录失败", e);
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", ErrorSanitizer.sanitize(e)
            ));
        }
    }

    /**
     * 获取待审批的报废记录
     */
    @GetMapping("/pending")
    @RequireModule(value = "quality_inspection", alsoAllowRoles = APPROVER_ROLE)
    @Operation(summary = "获取待审批报废记录", description = "获取指定工厂所有待审批的报废记录列表，用于审批人员查看待处理的审批任务")
    public ResponseEntity<?> getPendingApprovals(
            @PathVariable @Parameter(description = "工厂ID", example = "F001", required = true) String factoryId) {
        try {
            List<DisposalRecord> pending = disposalRecordService.getPendingApprovals(factoryId);
            return ResponseEntity.ok(Map.of(
                "success", true,
                "data", pending
            ));
        } catch (Exception e) {
            log.error("获取待审批报废记录失败", e);
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", ErrorSanitizer.sanitize(e)
            ));
        }
    }

    /**
     * 按日期范围查询
     */
    @GetMapping("/date-range")
    @Operation(summary = "按日期范围查询报废记录", description = "根据时间范围查询报废记录，用于统计分析和报表生成")
    public ResponseEntity<?> getByDateRange(
            @PathVariable @Parameter(description = "工厂ID", example = "F001", required = true) String factoryId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) @Parameter(description = "开始时间", example = "2026-01-01T00:00:00", required = true) LocalDateTime startDate,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) @Parameter(description = "结束时间", example = "2026-01-31T23:59:59", required = true) LocalDateTime endDate) {
        try {
            List<DisposalRecord> records = disposalRecordService.getByDateRange(factoryId, startDate, endDate);
            return ResponseEntity.ok(Map.of(
                "success", true,
                "data", records
            ));
        } catch (Exception e) {
            log.error("按日期范围查询报废记录失败", e);
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", ErrorSanitizer.sanitize(e)
            ));
        }
    }

    /**
     * 获取报废统计
     */
    @GetMapping("/stats")
    @Operation(summary = "获取报废统计", description = "获取指定时间范围内的报废统计数据，包括总数量、总金额、各类型分布等")
    public ResponseEntity<?> getStats(
            @PathVariable @Parameter(description = "工厂ID", example = "F001", required = true) String factoryId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) @Parameter(description = "开始时间", example = "2026-01-01T00:00:00", required = true) LocalDateTime startDate,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) @Parameter(description = "结束时间", example = "2026-01-31T23:59:59", required = true) LocalDateTime endDate) {
        try {
            Map<String, Object> stats = disposalRecordService.getDisposalStats(factoryId, startDate, endDate);
            return ResponseEntity.ok(Map.of(
                "success", true,
                "data", stats
            ));
        } catch (Exception e) {
            log.error("获取报废统计失败", e);
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", ErrorSanitizer.sanitize(e)
            ));
        }
    }

    /**
     * 按类型统计
     */
    @GetMapping("/stats/by-type")
    @Operation(summary = "按类型统计报废", description = "按报废类型（原材料/产品/设备）分组统计指定时间范围内的报废数据，用于分析各类型报废占比")
    public ResponseEntity<?> getStatsByType(
            @PathVariable @Parameter(description = "工厂ID", example = "F001", required = true) String factoryId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) @Parameter(description = "开始时间", example = "2026-01-01T00:00:00", required = true) LocalDateTime startDate,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) @Parameter(description = "结束时间", example = "2026-01-31T23:59:59", required = true) LocalDateTime endDate) {
        try {
            List<Object[]> stats = disposalRecordService.getStatsByType(factoryId, startDate, endDate);
            return ResponseEntity.ok(Map.of(
                "success", true,
                "data", stats
            ));
        } catch (Exception e) {
            log.error("按类型统计报废记录失败", e);
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", ErrorSanitizer.sanitize(e)
            ));
        }
    }

    /**
     * 获取可回收报废记录
     */
    @GetMapping("/recyclable")
    @Operation(summary = "获取可回收报废记录", description = "获取指定工厂所有标记为可回收的报废记录列表，便于安排回收处理")
    public ResponseEntity<?> getRecyclableDisposals(
            @PathVariable @Parameter(description = "工厂ID", example = "F001", required = true) String factoryId) {
        try {
            List<DisposalRecord> recyclable = disposalRecordService.getRecyclableDisposals(factoryId);
            return ResponseEntity.ok(Map.of(
                "success", true,
                "data", recyclable
            ));
        } catch (Exception e) {
            log.error("获取可回收报废记录失败", e);
            return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", ErrorSanitizer.sanitize(e)
            ));
        }
    }

    // ===================================================================
    // Token extraction (F-BUG-4): 审批人身份从 JWT 取, 非请求体。
    // 与 StocktakeController 同模式 — 用 request.getAttribute (JwtAuthInterceptor 填),
    // 非 SecurityContext (本项目 SecurityUtils.getCurrentUserId 永返 null)。
    // ===================================================================

    /** 审批人ID (entity approvedBy 为 Integer)。 */
    private Integer extractApproverId(HttpServletRequest request) {
        Object userIdObj = request.getAttribute("userId");
        if (userIdObj instanceof Number) return ((Number) userIdObj).intValue();
        return null;  // JWT 拦截器已校验 token 合法性; approvedBy 可空
    }

    /** 审批人姓名 (从 token username)。 */
    private String extractApproverName(HttpServletRequest request) {
        Object username = request.getAttribute("username");
        return username != null ? username.toString() : null;
    }

    /** 调用方角色码 (用于财务角色守卫, F-BUG-5)。缺失抛 401。 */
    private String extractRole(HttpServletRequest request) {
        Object role = request.getAttribute("role");
        if (role == null || role.toString().isBlank()) {
            throw new BusinessException(401, "无法获取角色信息，请重新登录");
        }
        return role.toString();
    }

    // ===================================================================
    // Rule 17.1 — wire→entity mappers (Issue #384 batch 5).
    // Mapper deliberately does NOT replicate service-owned defaults:
    //   - factoryId from @PathVariable (set in createDisposalRecord)
    //   - disposalDate default LocalDateTime.now() (service-owned)
    //   - isApproved default false (service-owned)
    // ===================================================================

    /**
     * Map {@link CreateDisposalRecordRequest} → {@link DisposalRecord}.
     *
     * <p>Auto-managed by service / controller path-variable / DB:
     * {@code id}, {@code factoryId}, {@code disposalDate} (fallback only),
     * {@code isApproved} (forced false), {@code approvedBy} / {@code approvedByName} /
     * {@code approvalDate} (set later via approveDisposal),
     * {@code actualLoss} (only set post-approval), {@code createdAt}, {@code updatedAt},
     * {@code deletedAt}.
     */
    private static DisposalRecord toDisposalRecord(CreateDisposalRecordRequest r) {
        DisposalRecord rec = new DisposalRecord();
        rec.setDisposalQuantity(r.getDisposalQuantity());
        rec.setDisposalType(r.getDisposalType());
        rec.setDisposalReason(r.getDisposalReason());
        rec.setDisposalDate(r.getDisposalDate());
        rec.setDisposalMethod(r.getDisposalMethod());
        rec.setQualityInspectionId(r.getQualityInspectionId());
        rec.setReworkRecordId(r.getReworkRecordId());
        rec.setProductionBatchId(r.getProductionBatchId());
        rec.setMaterialBatchId(r.getMaterialBatchId());
        rec.setFinishedGoodsBatchId(r.getFinishedGoodsBatchId());
        rec.setEstimatedLoss(r.getEstimatedLoss());
        rec.setRecoveryValue(r.getRecoveryValue());
        rec.setEvidenceImages(r.getEvidenceImages());
        rec.setCustomerConfirmedBy(r.getCustomerConfirmedBy());
        rec.setCustomerConfirmedAt(r.getCustomerConfirmedAt());
        rec.setCustomerConfirmationEvidence(r.getCustomerConfirmationEvidence());
        rec.setNotes(r.getNotes());
        return rec;
    }

    /**
     * Map {@link UpdateDisposalRecordRequest} → partial {@link DisposalRecord}.
     *
     * <p>The resulting entity carries only the mutable fields. Service
     * iterates each field with an {@code if (... != null)} guard, so leaving
     * a wire field absent preserves the existing DB value.
     */
    private static DisposalRecord toUpdateDisposalRecord(UpdateDisposalRecordRequest r) {
        DisposalRecord rec = new DisposalRecord();
        rec.setDisposalQuantity(r.getDisposalQuantity());
        rec.setDisposalType(r.getDisposalType());
        rec.setDisposalReason(r.getDisposalReason());
        rec.setDisposalMethod(r.getDisposalMethod());
        rec.setEstimatedLoss(r.getEstimatedLoss());
        rec.setRecoveryValue(r.getRecoveryValue());
        rec.setEvidenceImages(r.getEvidenceImages());
        rec.setCustomerConfirmedBy(r.getCustomerConfirmedBy());
        rec.setCustomerConfirmedAt(r.getCustomerConfirmedAt());
        rec.setCustomerConfirmationEvidence(r.getCustomerConfirmationEvidence());
        rec.setNotes(r.getNotes());
        return rec;
    }
}
