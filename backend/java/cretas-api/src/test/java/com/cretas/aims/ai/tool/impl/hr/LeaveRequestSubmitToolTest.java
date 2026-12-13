package com.cretas.aims.ai.tool.impl.hr;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.entity.hr.LeaveBalance;
import com.cretas.aims.entity.hr.LeaveRequest;
import com.cretas.aims.entity.hr.enums.HrRequestStatus;
import com.cretas.aims.entity.hr.enums.LeaveType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.hr.LeaveBalanceService;
import com.cretas.aims.service.hr.LeaveRequestService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link LeaveRequestSubmitTool}.
 *
 * <p>Covers:
 * <ul>
 *   <li>Naming/type metadata (getToolName / ActionType=WRITE / RiskLevel=MEDIUM / supportsPreview)</li>
 *   <li>Preview path R1 — sufficient balance (canDo=true)</li>
 *   <li>Preview path R1 — insufficient balance (canDo=false + 缺 hours)</li>
 *   <li>Preview — non-tracked leave type (PERSONAL) skips balance check</li>
 *   <li>Execute happy path — create + submit + R2 context message</li>
 *   <li>Execute R4 — 时段重叠 BusinessException(409) → DUPLICATE + actionHint</li>
 *   <li>Default duration computation — (endDate - startDate + 1) * 8h</li>
 * </ul>
 *
 * @since 2026-05-17 (Sprint 5 Tool 4)
 */
@ExtendWith(MockitoExtension.class)
class LeaveRequestSubmitToolTest {

    private static final String FACTORY_ID = "F001";
    private static final Long USER_ID = 1001L;

    @InjectMocks
    private LeaveRequestSubmitTool submitTool;

    @Mock
    private LeaveRequestService leaveRequestService;

    @Mock
    private LeaveBalanceService leaveBalanceService;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        injectObjectMapper(submitTool);
    }

    @Test
    @DisplayName("UT-LV-01: Tool metadata — name/ActionType=WRITE/RiskLevel=MEDIUM/supportsPreview=true")
    void toolMetadata() {
        assertEquals("hr_leave_submit", submitTool.getToolName());
        assertEquals(ToolExecutor.ActionType.WRITE, submitTool.getActionType());
        assertEquals(ToolExecutor.RiskLevel.MEDIUM, submitTool.getRiskLevel());
        assertTrue(submitTool.supportsPreview());
        assertTrue(submitTool.getDescription().contains("请假"));
        assertEquals(2, submitTool.getRequiredParameters().size());
        assertTrue(submitTool.getRequiredParameters().contains("startDate"));
        assertTrue(submitTool.getRequiredParameters().contains("endDate"));
    }

    @Test
    @DisplayName("UT-LV-02: Preview ANNUAL with sufficient balance — canDo=true, message includes context")
    void previewSufficientBalance() throws Exception {
        LocalDate start = LocalDate.of(2026, 6, 1);
        LocalDate end = LocalDate.of(2026, 6, 3);  // 3 days = 24h
        String yearMonth = YearMonth.from(start).toString();

        LeaveBalance balance = LeaveBalance.builder()
                .factoryId(FACTORY_ID).userId(USER_ID)
                .leaveType(LeaveType.ANNUAL)
                .yearMonth(yearMonth)
                .earnedHours(new BigDecimal("40"))   // 5 days
                .usedHours(new BigDecimal("8"))      // 1 day used
                .balanceHours(new BigDecimal("32"))  // 32h available > 24h requested
                .build();
        when(leaveBalanceService.getBalance(FACTORY_ID, USER_ID, LeaveType.ANNUAL, yearMonth))
                .thenReturn(Optional.of(balance));

        Map<String, Object> params = new HashMap<>();
        params.put("leaveType", "ANNUAL");
        params.put("startDate", start.toString());
        params.put("endDate", end.toString());

        Map<String, Object> result = invokeDoPreview(submitTool, FACTORY_ID, params, ctx());

        assertEquals("PREVIEW", result.get("status"));
        assertEquals(true, result.get("canDo"));
        assertEquals("ANNUAL", result.get("leaveType"));
        assertEquals(USER_ID, result.get("userId"));
        assertEquals(3L, result.get("requestedDays"));
        assertEquals(0, ((BigDecimal) result.get("requestedHours")).compareTo(new BigDecimal("24")));
        assertEquals(0, ((BigDecimal) result.get("availableHours")).compareTo(new BigDecimal("32")));

        // 2026-10-06: 确认卡的文案改成人话 —— 旧断言守的是开发者口吻 (枚举码 ANNUAL / 用户编号 / 32h / ✓),
        // 那正是要消灭的东西 (形态 C‴: 守历史, 不是守需求)。改成守「性质」+ 阴性对照: 中文假别、中文单位在, 枚举码与编号不在。
        String msg = result.get("message").toString();
        assertTrue(msg.contains("年假"));
        assertTrue(msg.contains("32 小时"));
        assertTrue(msg.contains("24 小时"));
        assertTrue(msg.contains("够用"));
        assertFalse(msg.contains("ANNUAL"), msg);
        assertFalse(msg.contains(String.valueOf(USER_ID)), msg);
        assertEquals("年假", result.get("leaveTypeName"));

        // R1: preview does NOT call create/submit
        verify(leaveRequestService, never()).createAndSubmit(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("UT-LV-03: Preview ANNUAL with insufficient balance — canDo=false, shortage shown")
    void previewInsufficientBalance() throws Exception {
        LocalDate start = LocalDate.of(2026, 6, 1);
        LocalDate end = LocalDate.of(2026, 6, 5);  // 5 days = 40h
        String yearMonth = "2026-06";

        LeaveBalance balance = LeaveBalance.builder()
                .factoryId(FACTORY_ID).userId(USER_ID)
                .leaveType(LeaveType.ANNUAL)
                .yearMonth(yearMonth)
                .earnedHours(new BigDecimal("16"))
                .usedHours(new BigDecimal("0"))
                .balanceHours(new BigDecimal("16"))  // 16h < 40h requested → shortage 24h
                .build();
        when(leaveBalanceService.getBalance(FACTORY_ID, USER_ID, LeaveType.ANNUAL, yearMonth))
                .thenReturn(Optional.of(balance));

        Map<String, Object> params = new HashMap<>();
        params.put("leaveType", "ANNUAL");
        params.put("startDate", start.toString());
        params.put("endDate", end.toString());

        Map<String, Object> result = invokeDoPreview(submitTool, FACTORY_ID, params, ctx());

        assertEquals("PREVIEW", result.get("status"));
        assertEquals(false, result.get("canDo"));
        String msg = result.get("message").toString();
        assertTrue(msg.contains("40 小时"), msg);   // requestedHours
        assertTrue(msg.contains("16 小时"), msg);   // availableHours
        assertTrue(msg.contains("还差 24 小时"), msg);   // shortage = 40-16
        assertFalse(msg.contains("ANNUAL"), msg);
    }

    @Test
    @DisplayName("UT-LV-04: Preview PERSONAL (non-tracked) skips balance, canDo=true")
    void previewNonTrackedType() throws Exception {
        Map<String, Object> params = new HashMap<>();
        params.put("leaveType", "PERSONAL");
        params.put("startDate", "2026-06-10");
        params.put("endDate", "2026-06-10");  // 1 day = 8h

        Map<String, Object> result = invokeDoPreview(submitTool, FACTORY_ID, params, ctx());

        assertEquals("PREVIEW", result.get("status"));
        assertEquals(true, result.get("canDo"));
        assertEquals(1L, result.get("requestedDays"));
        String msg = result.get("message").toString();
        assertTrue(msg.contains("事假"), msg);
        assertFalse(msg.contains("PERSONAL"), msg);
        assertTrue(msg.contains("不占用月度余额"));
        assertEquals(true, result.get("canDo"));

        // 非跟踪型不查 balance
        verify(leaveBalanceService, never()).getBalance(any(), any(), any(), any());
    }

    @Test
    @DisplayName("UT-LV-05: Preview invalid date range (endDate < startDate) returns PREVIEW_INVALID early")
    void previewInvalidDateRange() throws Exception {
        Map<String, Object> params = new HashMap<>();
        params.put("leaveType", "ANNUAL");
        params.put("startDate", "2026-06-10");
        params.put("endDate", "2026-06-05");  // before start

        Map<String, Object> result = invokeDoPreview(submitTool, FACTORY_ID, params, ctx());

        assertEquals("PREVIEW_INVALID", result.get("status"));
        assertEquals(false, result.get("canDo"), "办不了必须带 canDo=false, 否则 ToolDispatchService 仍会铸确认 token");
        assertTrue(result.get("message").toString().contains("不能早于"));
        // 早期 short-circuit, 不查 balance, 不 create
        verify(leaveBalanceService, never()).getBalance(any(), any(), any(), any());
    }

    @Test
    @DisplayName("UT-LV-06: Execute happy path — create + submit, message contains R2 context")
    void executeHappyPath() throws Exception {
        LocalDate start = LocalDate.of(2026, 6, 1);
        LocalDate end = LocalDate.of(2026, 6, 2);  // 2 days = 16h

        LeaveRequest submitted = LeaveRequest.builder()
                .id("LR-001").factoryId(FACTORY_ID).userId(USER_ID)
                .leaveType(LeaveType.ANNUAL)
                .startDate(start).endDate(end)
                .durationHours(new BigDecimal("16"))
                .status(HrRequestStatus.SUBMITTED)
                .submittedAt(LocalDateTime.now())
                .build();

        when(leaveRequestService.createAndSubmit(eq(FACTORY_ID), eq(USER_ID), eq(LeaveType.ANNUAL),
                eq(start), eq(end), any(BigDecimal.class), any()))
                .thenReturn(submitted);

        Map<String, Object> params = new HashMap<>();
        params.put("leaveType", "ANNUAL");
        params.put("startDate", start.toString());
        params.put("endDate", end.toString());
        params.put("reason", "私事");

        Map<String, Object> result = invokeDoExecute(submitTool, FACTORY_ID, params, ctx());

        verify(leaveRequestService).createAndSubmit(eq(FACTORY_ID), eq(USER_ID), eq(LeaveType.ANNUAL),
                eq(start), eq(end), any(BigDecimal.class), eq("私事"));

        String msg = result.get("message").toString();
        // R2 context: id + user + type + date range + duration + status
        assertTrue(msg.contains("LR-001"));
        assertTrue(msg.contains(String.valueOf(USER_ID)));
        assertTrue(msg.contains("ANNUAL"));
        assertTrue(msg.contains("2026-06-01"));
        assertTrue(msg.contains("2026-06-02"));
        assertTrue(msg.contains("SUBMITTED"));
        assertTrue(msg.contains("待审批"));

        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        assertEquals("LR-001", data.get("id"));
        assertEquals(USER_ID, data.get("userId"));
        assertEquals("SUBMITTED", data.get("status"));
    }

    @Test
    @DisplayName("UT-LV-07: Execute auto-approve path — submit returns APPROVED (no approval chain)")
    void executeAutoApproved() throws Exception {
        LocalDate start = LocalDate.of(2026, 6, 1);
        LocalDate end = LocalDate.of(2026, 6, 1);  // 1 day

        LeaveRequest approved = LeaveRequest.builder().id("LR-002").factoryId(FACTORY_ID)
                .userId(USER_ID).leaveType(LeaveType.SICK)
                .startDate(start).endDate(end)
                .durationHours(new BigDecimal("8"))
                .status(HrRequestStatus.APPROVED)
                .submittedAt(LocalDateTime.now()).build();

        when(leaveRequestService.createAndSubmit(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(approved);

        Map<String, Object> params = new HashMap<>();
        params.put("leaveType", "SICK");
        params.put("startDate", start.toString());
        params.put("endDate", end.toString());

        Map<String, Object> result = invokeDoExecute(submitTool, FACTORY_ID, params, ctx());

        String msg = result.get("message").toString();
        assertTrue(msg.contains("APPROVED"));
        assertTrue(msg.contains("已自动批准"));
    }

    @Test
    @DisplayName("UT-LV-08: R4 — 时段重叠 BusinessException(409) → DUPLICATE status + actionHint")
    void executeOverlapReturnsDuplicate() throws Exception {
        LocalDate start = LocalDate.of(2026, 6, 1);
        LocalDate end = LocalDate.of(2026, 6, 3);

        when(leaveRequestService.createAndSubmit(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new BusinessException(409,
                        "您在 2026-06-01 ~ 2026-06-05 期间已有请假申请 (LR-EXIST, 状态=SUBMITTED), 请先撤回或修改原申请"));

        Map<String, Object> params = new HashMap<>();
        params.put("leaveType", "ANNUAL");
        params.put("startDate", start.toString());
        params.put("endDate", end.toString());

        Map<String, Object> result = invokeDoExecute(submitTool, FACTORY_ID, params, ctx());

        assertEquals("DUPLICATE", result.get("status"));
        String msg = result.get("message").toString();
        assertTrue(msg.contains("⚠️"));
        assertTrue(msg.contains("LR-EXIST"));
        assertTrue(msg.contains("SUBMITTED"));
        // actionHint present
        assertNotNull(result.get("actionHint"));
        assertTrue(result.get("actionHint").toString().contains("查看现有申请"));

        verify(leaveRequestService).createAndSubmit(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("UT-LV-09: Default duration — (end - start + 1) * 8h when durationHours not provided")
    void defaultDurationCalculation() throws Exception {
        when(leaveBalanceService.getBalance(any(), any(), any(), any())).thenReturn(Optional.empty());

        // 5 days inclusive = 40h
        Map<String, Object> params = new HashMap<>();
        params.put("leaveType", "ANNUAL");
        params.put("startDate", "2026-06-01");
        params.put("endDate", "2026-06-05");

        Map<String, Object> result = invokeDoPreview(submitTool, FACTORY_ID, params, ctx());

        assertEquals(0, ((BigDecimal) result.get("requestedHours")).compareTo(new BigDecimal("40")));
        assertEquals(5L, result.get("requestedDays"));
    }

    @Test
    @DisplayName("UT-LV-10: Explicit durationHours overrides default day*8 calculation (half-day support)")
    void explicitDurationOverridesDefault() throws Exception {
        when(leaveBalanceService.getBalance(any(), any(), any(), any())).thenReturn(Optional.empty());

        // 1 day default would be 8h, but explicit 4h (half-day)
        Map<String, Object> params = new HashMap<>();
        params.put("leaveType", "ANNUAL");
        params.put("startDate", "2026-06-01");
        params.put("endDate", "2026-06-01");
        params.put("durationHours", 4);  // explicit override

        Map<String, Object> result = invokeDoPreview(submitTool, FACTORY_ID, params, ctx());

        assertEquals(0, ((BigDecimal) result.get("requestedHours")).compareTo(new BigDecimal("4")));
    }

    @Test
    @DisplayName("UT-LV-11: Invalid leaveType returns PREVIEW_INVALID with friendly message (post-#810 audit fix)")
    void invalidLeaveTypeReturnsFriendlyPreviewInvalid() throws Exception {
        // Per audit fix #810: BusinessException at param-parse stage is now CAUGHT in doPreview
        // and returned as structured PREVIEW_INVALID map (instead of propagating + getting
        // sanitized to generic "操作执行失败" by AbstractBusinessTool framework wrap).
        Map<String, Object> params = new HashMap<>();
        params.put("leaveType", "INVALID_TYPE");
        params.put("startDate", "2026-06-01");
        params.put("endDate", "2026-06-01");

        Map<String, Object> result = invokeDoPreview(submitTool, FACTORY_ID, params, ctx());

        assertEquals("PREVIEW_INVALID", result.get("status"));
        assertEquals(false, result.get("canDo"));
        assertEquals(400, ((Number) result.get("code")).intValue());
        String message = String.valueOf(result.get("message"));
        // 2026-10-06: 可选项给中文名 (旧断言要求列出 ANNUAL 这种枚举码, 一线读不懂)
        assertTrue(message.contains("不认识的请假类型"),
                "Expected message to mention 不认识的请假类型, got: " + message);
        assertTrue(message.contains("年假"),
                "Expected message to list 年假 as valid option, got: " + message);
        assertFalse(message.contains("ANNUAL"), "枚举码不给一线看: " + message);
    }

    // ─────────── B452: who may file for whom ───────────

    private static final Long OTHER_ID = 2002L;

    private Map<String, Object> behalfParams() {
        Map<String, Object> params = new HashMap<>();
        params.put("leaveType", "PERSONAL");
        params.put("startDate", "2026-06-10");
        params.put("endDate", "2026-06-10");
        params.put("applicantUserId", OTHER_ID);
        params.put("applicantScope", "OTHER");
        return params;
    }

    @Test
    @DisplayName("UT-LV-12: any-of gate keeps hr:read next to the frontline self code and hr:read_write")
    void requiredPermissionsKeepHrReadForExistingSelfSubmitters() {
        assertEquals(java.util.Set.of("hr:read", "hr:leave_submit_self", "hr:read_write"),
                submitTool.getRequiredPermissions());
    }

    @Test
    @DisplayName("UT-LV-13: frontline cannot file for someone else, even if the factory gave the role hr:read_write")
    void frontlineCannotFileForOthers() {
        for (String role : com.cretas.aims.service.intent.FrontlineAiWriteGrantService.FRONTLINE_ROLES.keySet()) {
            for (boolean hrReadWrite : new boolean[] {false, true}) {
                var actor = Map.<String, Object>of("factoryId", FACTORY_ID, "userId", USER_ID,
                        "userRole", role, "permissions", hrReadWrite ? java.util.Set.of("hr:read_write") : java.util.Set.of());
                BusinessException preview = assertThrows(BusinessException.class,
                        () -> invokeDoPreview(submitTool, FACTORY_ID, behalfParams(), actor), role);
                assertEquals(403, preview.getCode().intValue(), role);
                assertTrue(preview.getMessage().contains("只能为本人"), preview.getMessage());
                BusinessException execute = assertThrows(BusinessException.class,
                        () -> invokeDoExecute(submitTool, FACTORY_ID, behalfParams(), actor), role);
                assertEquals(403, execute.getCode().intValue(), role);
            }
        }
        verify(leaveRequestService, never()).createAndSubmit(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("UT-LV-14: HR read-only non-frontline (dispatcher / workshop supervisor) files own leave, not others'")
    void hrReadOnlyNonFrontlineFilesOwnLeaveButNotForOthers() throws Exception {
        for (String role : new String[] {"dispatcher", "workshop_supervisor"}) {
            var actor = Map.<String, Object>of("factoryId", FACTORY_ID, "userId", USER_ID, "userRole", role);
            BusinessException denied = assertThrows(BusinessException.class,
                    () -> invokeDoPreview(submitTool, FACTORY_ID, behalfParams(), actor), role);
            assertEquals(403, denied.getCode().intValue(), role);
            assertThrows(BusinessException.class,
                    () -> invokeDoExecute(submitTool, FACTORY_ID, behalfParams(), actor), role);
        }
        verify(leaveRequestService, never()).createAndSubmit(any(), any(), any(), any(), any(), any(), any());

        // own leave: no delegation check at all, the record is written for the logged-in person
        Map<String, Object> own = behalfParams();
        own.remove("applicantUserId");
        own.put("applicantScope", "SELF");
        Map<String, Object> preview = invokeDoPreview(submitTool, FACTORY_ID, own, ctx());
        assertEquals("PREVIEW", preview.get("status"));
        assertEquals(USER_ID, preview.get("userId"));
        when(leaveRequestService.createAndSubmit(eq(FACTORY_ID), eq(USER_ID), any(), any(), any(), any(), any()))
                .thenReturn(LeaveRequest.builder().id("LR-OWN").factoryId(FACTORY_ID).userId(USER_ID)
                        .leaveType(LeaveType.PERSONAL).startDate(LocalDate.of(2026, 6, 10)).endDate(LocalDate.of(2026, 6, 10))
                        .durationHours(new BigDecimal("8")).status(HrRequestStatus.SUBMITTED).build());
        invokeDoExecute(submitTool, FACTORY_ID, own, ctx());
        verify(leaveRequestService).createAndSubmit(eq(FACTORY_ID), eq(USER_ID), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("UT-LV-15: HR writers cannot delegate in preview or execution")
    void hrWriterCannotFileForAnotherEmployee() {
        var actor = Map.<String, Object>of("factoryId", FACTORY_ID, "userId", USER_ID, "userRole", "hr_admin",
                "permissions", java.util.Set.of("hr:read_write"));
        for (String field : java.util.List.of("applicantUserId", "applicantName", "applicantScope")) {
            var params = behalfParams();
            params.remove("applicantUserId");
            params.put("applicantScope", "SELF");
            params.put(field, switch (field) {
                case "applicantName" -> "张三";
                case "applicantUserId" -> OTHER_ID;
                default -> "OTHER";
            });
            assertEquals(403, assertThrows(BusinessException.class,
                    () -> invokeDoPreview(submitTool, FACTORY_ID, params, actor)).getCode().intValue(), field);
            assertEquals(403, assertThrows(BusinessException.class,
                    () -> invokeDoExecute(submitTool, FACTORY_ID, params, actor)).getCode().intValue(), field);
        }
        verifyNoInteractions(leaveRequestService, leaveBalanceService);
    }

    // ─────────── Helpers ───────────

    private Map<String, Object> ctx() {
        return Map.of("factoryId", FACTORY_ID, "userId", USER_ID);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> invokeDoExecute(Object tool, String factoryId,
            Map<String, Object> params, Map<String, Object> context) throws Exception {
        var method = findMethod(tool.getClass(), "doExecute");
        method.setAccessible(true);
        try {
            return (Map<String, Object>) method.invoke(tool, factoryId, params, context);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            // Unwrap so test assertions on BusinessException etc. behave naturally
            if (ite.getCause() instanceof RuntimeException re) throw re;
            if (ite.getCause() instanceof Exception ee) throw ee;
            throw ite;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> invokeDoPreview(Object tool, String factoryId,
            Map<String, Object> params, Map<String, Object> context) throws Exception {
        var method = findMethod(tool.getClass(), "doPreview");
        method.setAccessible(true);
        try {
            return (Map<String, Object>) method.invoke(tool, factoryId, params, context);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            if (ite.getCause() instanceof RuntimeException re) throw re;
            if (ite.getCause() instanceof Exception ee) throw ee;
            throw ite;
        }
    }

    private java.lang.reflect.Method findMethod(Class<?> clazz, String name) {
        while (clazz != null) {
            for (var m : clazz.getDeclaredMethods()) {
                if (m.getName().equals(name)) return m;
            }
            clazz = clazz.getSuperclass();
        }
        throw new IllegalArgumentException("Method not found: " + name);
    }

    private void injectObjectMapper(Object tool) throws Exception {
        Field field = findField(tool.getClass(), "objectMapper");
        field.setAccessible(true);
        field.set(tool, objectMapper);
    }

    private Field findField(Class<?> clazz, String name) {
        while (clazz != null) {
            try {
                return clazz.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new IllegalArgumentException("Field not found: " + name);
    }
}
