package com.cretas.aims.ai.tool.impl.hr;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.WritePreviewSupport;
import com.cretas.aims.entity.hr.LeaveRequest;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.hr.LeaveRequestService;
import com.cretas.aims.ai.tool.ParameterChoiceResolver;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.FormRelativeDateResolver;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
@RequiredArgsConstructor
public class LeaveRequestWithdrawTool extends AbstractBusinessTool implements ParameterChoiceResolver {
    private final LeaveRequestService leaves;
    private final UserRepository users;

    @Override public String getToolName() { return "hr_leave_withdraw"; }
    @Override public String getDescription() {
        return "撤回本人尚未开始的请假（包括已批准的申请）。可按请假日期或明确提供的单号查找，不能代办。";
    }
    @Override public AccessMode getAccessMode() { return AccessMode.WRITE; }
    @Override public ActionType getActionType() { return ActionType.WRITE; }
    @Override public boolean supportsPreview() { return true; }
    @Override public boolean requiresPermissionForPreview() { return true; }
    @Override public Set<String> getRequiredPermissions() {
        return Set.of("hr:read", PermissionService.LEAVE_SUBMIT_SELF_PERMISSION, "hr:read_write");
    }

    @Override protected List<String> getRequiredParameters() { return List.of(); }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("leaveDate", Map.of("type", "string", "format", "date",
                "description", "用户提到的请假日期，按 YYYY-MM-DD 填写，未提及则省略"));
        fields.put("leaveRequestId", Map.of("type", "string", "description", "仅逐字提取明确提供的请假单号，日期不是单号，不能猜测"));
        fields.put("applicantScope", Map.of("type", "string", "enum", List.of("SELF", "OTHER", "UNKNOWN"),
                "description", "未提及他人（如“帮我把 12 月 29 号的请假撤回”“撤回我的请假”）填 SELF 或省略，"
                        + "仅明确提及同事或他人姓名时填 OTHER，仅申请人确有歧义时填 UNKNOWN"));
        fields.put("applicantName", Map.of("type", "string", "description", "代办时提到的姓名或称呼"));
        for (String key : List.of("applicantUserId", "employeeId", "userId")) {
            fields.put(key, Map.of("type", "integer", "description", "仅提取明确给出的员工编号"));
        }
        return Map.of("type", "object", "properties", fields, "required", getRequiredParameters(),
                "x-llm-extract-optional", true, "x-llm-relative-dates", true);
    }

    /** Check untrusted subject fields before dispatch replaces userId with the session actor. */
    public boolean conflictingSubject(String factoryId, Map<String, Object> params, Object actor) {
        if (params == null) return false;
        Object scope = params.get("applicantScope");
        if (scope != null && !"SELF".equals(scope)) return true;
        for (String key : List.of("applicantUserId", "employeeId", "userId")) {
            Object value = params.get(key);
            if (value != null && !ParameterChoiceResolver.sameChoiceValue(String.valueOf(actor), value)) return true;
        }
        for (String key : List.of("applicantName", "employeeName")) {
            String name = getString(params, key);
            if (name == null || name.isBlank()) continue;
            if (!(actor instanceof Long id) || users.findByIdAndFactoryId(id, factoryId)
                    .filter(user -> name.strip().equals(user.getUsername())
                            || user.getFullName() != null && name.strip().equals(user.getFullName().strip()))
                    .isEmpty() || users.hasOtherActiveUserNamed(factoryId, id, name.strip())) return true;
        }
        return false;
    }

    // The model already chose withdrawal. This factory-scoped write guard can only
    // refuse a subject, never route or override intent. Confirmation rechecks the
    // preview token's bound utterance even if the extracted scope says SELF.
    private boolean mentionsOther(String factoryId, Long actor, String input) {
        return input != null && !input.isBlank() && users.mentionsOtherActiveUser(factoryId, actor, input);
    }

    private Long actor(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        Long actor = getUserId(context);
        String input = getString(params, "userInput");
        String original = getString(params, "originalUserInput");
        if (actor == null || conflictingSubject(factoryId, params, actor)
                || mentionsOther(factoryId, actor, input)
                || (original != null && !original.equals(input) && mentionsOther(factoryId, actor, original))) {
            throw new BusinessException(403, "只能撤回本人的请假申请");
        }
        return actor;
    }

    @Override public String choiceParameter() { return "leaveRequestId"; }
    @Override public String choiceLabel() { return "要撤回的请假"; }

    // Never replace an explicit foreign, started or stale id with a different request.
    // Only literal identifiers from the utterance may bypass date resolution.
    public boolean literalRequestId(String input, Object value) {
        if (!(value instanceof String id) || input == null || !input.contains(id)) return false;
        try {
            return java.util.UUID.fromString(id).toString().equalsIgnoreCase(id);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    @Override
    public Resolution resolveChoices(String factoryId, Long userId, Map<String, Object> params, String userInput) {
        if (userId == null || conflictingSubject(factoryId, params, userId)
                || mentionsOther(factoryId, userId, userInput)) {
            return Resolution.none("只能撤回本人的请假申请");
        }
        LocalDate today;
        try {
            today = leaves.withdrawalToday(factoryId);
        } catch (BusinessException invalidZone) {
            return Resolution.none(invalidZone.getMessage());
        }
        String raw = getString(params, "leaveDate");
        LocalDate date = null;
        if (raw != null && !raw.isBlank()) {
            try {
                date = LocalDate.parse(raw.strip());
            } catch (java.time.format.DateTimeParseException invalid) {
                return Resolution.none("请提供有效的请假日期");
            }
        } else if (userInput != null) {
            // Speech input may insert spaces between the month number and 月.
            var dates = FormRelativeDateResolver.findAll(userInput.replace(" ", ""), today).stream()
                    .map(FormRelativeDateResolver.Hit::date).distinct().toList();
            if (dates.size() > 1) return Resolution.none("请一次指定一个请假日期");
            if (!dates.isEmpty()) date = dates.get(0);
        }
        var active = leaves.findOverlappingActive(factoryId, userId,
                date == null ? today : date, date == null ? LocalDate.of(9999, 12, 31) : date);
        List<Choice> choices = active.stream().filter(req -> req.getStartDate().isAfter(today))
                .sorted(java.util.Comparator.comparing(LeaveRequest::getStartDate).thenComparing(LeaveRequest::getId))
                .map(req -> new Choice(req.getId(), req.getStartDate() + " 至 " + req.getEndDate()
                        + " · " + req.getLeaveType().getDisplayName() + " · " + status(req),
                        List.of(req.getLeaveType().getDisplayName()))).toList();
        if (choices.isEmpty()) {
            if (!active.isEmpty()) return Resolution.none("假期已开始，请联系主管处理");
            String when = date == null ? "" : date.getMonthValue() + "月" + date.getDayOfMonth() + "日";
            return Resolution.none("没有找到你" + when + "可撤回的请假");
        }
        if (choices.size() == 1) return Resolution.single(choices.get(0));
        StringBuilder message = new StringBuilder("你想撤回哪一条请假？");
        for (int i = 0; i < choices.size(); i++) {
            message.append("\n").append(i + 1).append(". ").append(choices.get(i).label());
        }
        return Resolution.many(choices, message.toString(), "请回复序号。", "请说一下要撤回哪天的请假。");
    }

    private String status(LeaveRequest req) {
        return switch (req.getStatus()) {
            case APPROVED -> "已批准";
            case SUBMITTED -> "待审批";
            default -> "草稿";
        };
    }

    @Override
    protected Map<String, Object> doPreview(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        try {
            Long userId = actor(factoryId, params, context);
            String id = getString(params, choiceParameter());
            if (id == null || id.isBlank()) {
                Resolution resolution = resolveChoices(factoryId, userId, params, getString(params, "userInput"));
                if (resolution.kind() != Kind.SINGLE) {
                    return WritePreviewSupport.blocked("PREVIEW_ERROR", resolution.message(), null);
                }
                id = resolution.choices().get(0).value();
            }
            LeaveRequest req = leaves.previewWithdrawal(factoryId, userId, id);
            String dates = req.getStartDate() + " 至 " + req.getEndDate();
            String status = status(req);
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
        Long userId = actor(factoryId, params, context);
        String id = getString(params, choiceParameter());
        if (id == null || id.isBlank()) throw new BusinessException(400, "请先预览要撤回的请假");
        LeaveRequest req = leaves.withdrawOwn(factoryId, userId, id);
        return buildSimpleResult("已撤回本人的请假申请", Map.of("id", req.getId(), "status", req.getStatus().name()));
    }
}
