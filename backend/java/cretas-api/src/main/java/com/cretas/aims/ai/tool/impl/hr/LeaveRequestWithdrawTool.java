package com.cretas.aims.ai.tool.impl.hr;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.WritePreviewSupport;
import com.cretas.aims.entity.hr.LeaveRequest;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.hr.LeaveRequestService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
@RequiredArgsConstructor
public class LeaveRequestWithdrawTool extends AbstractBusinessTool {
    private final LeaveRequestService leaves;

    @Override public String getToolName() { return "hr_leave_withdraw"; }
    @Override public String getDescription() {
        return "撤回本人尚未开始的请假（包括已批准的申请）。只提取用户提供的请假单号，不能代办。";
    }
    @Override public AccessMode getAccessMode() { return AccessMode.WRITE; }
    @Override public ActionType getActionType() { return ActionType.WRITE; }
    @Override public boolean supportsPreview() { return true; }
    @Override public boolean requiresPermissionForPreview() { return true; }
    @Override public Set<String> getRequiredPermissions() {
        return Set.of("hr:read", PermissionService.LEAVE_SUBMIT_SELF_PERMISSION, "hr:read_write");
    }

    @Override protected List<String> getRequiredParameters() { return List.of("leaveRequestId", "applicantScope"); }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("leaveRequestId", Map.of("type", "string", "description", "请假申请单号，不能猜测"));
        fields.put("applicantScope", Map.of("type", "string", "enum", List.of("SELF", "OTHER", "UNKNOWN"),
                "description", "明确撤回本人请假填 SELF，提到同事或代办填 OTHER，无法判断填 UNKNOWN"));
        fields.put("applicantName", Map.of("type", "string", "description", "代办时提到的姓名或称呼"));
        for (String key : List.of("applicantUserId", "employeeId", "userId")) {
            fields.put(key, Map.of("type", "integer", "description", "仅提取明确给出的员工编号"));
        }
        return Map.of("type", "object", "properties", fields, "required", getRequiredParameters(),
                "x-llm-extract-optional", true);
    }

    /** Check untrusted subject fields before dispatch replaces userId with the session actor. */
    public static boolean conflictingSubject(Map<String, Object> params, Object actor) {
        if (params == null) return false;
        return "OTHER".equals(params.get("applicantScope"))
                || List.of("applicantName", "employeeName").stream()
                .anyMatch(key -> params.get(key) != null && !params.get(key).toString().isBlank())
                || List.of("applicantUserId", "employeeId", "userId").stream()
                .anyMatch(key -> params.get(key) != null && !String.valueOf(actor).equals(params.get(key).toString()));
    }

    private Long actor(Map<String, Object> params, Map<String, Object> context) {
        Long actor = getUserId(context);
        if (actor == null || !"SELF".equals(getString(params, "applicantScope"))
                || conflictingSubject(params, actor)) {
            throw new BusinessException(403, "只能撤回本人的请假申请");
        }
        return actor;
    }

    @Override
    protected Map<String, Object> doPreview(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        try {
            LeaveRequest req = leaves.previewWithdrawal(factoryId, actor(params, context), getString(params, "leaveRequestId"));
            String dates = req.getStartDate() + " 至 " + req.getEndDate();
            String status = switch (req.getStatus()) {
                case APPROVED -> "已批准";
                case SUBMITTED -> "待审批";
                default -> "草稿";
            };
            String message = "确认撤回本人 " + dates + " 的请假？";
            Map<String, Object> current = Map.of("请假单号", req.getId(), "请假时间", dates, "状态", status,
                    "时长", req.getDurationHours().stripTrailingZeros().toPlainString() + " 小时");
            return WritePreviewSupport.ready(message, current,
                    Map.of("状态", "已取消"), Map.of("leaveRequestId", req.getId()));
        } catch (BusinessException ex) {
            return WritePreviewSupport.blocked("PREVIEW_ERROR", ex.getMessage(), null);
        }
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        LeaveRequest req = leaves.withdrawOwn(factoryId, actor(params, context), getString(params, "leaveRequestId"));
        return buildSimpleResult("已撤回本人的请假申请", Map.of("id", req.getId(), "status", req.getStatus().name()));
    }
}
