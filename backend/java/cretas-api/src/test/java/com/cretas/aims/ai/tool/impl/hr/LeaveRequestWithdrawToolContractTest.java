package com.cretas.aims.ai.tool.impl.hr;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.hr.LeaveRequestService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class LeaveRequestWithdrawToolContractTest {
    private final LeaveRequestService leaves = mock(LeaveRequestService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final LeaveRequestWithdrawTool tool = new LeaveRequestWithdrawTool(leaves, users);
    private static final String NAMED = "帮张三撤回 12 月 29 号的请假";

    @Test
    void omittedNameCannotSelectOrWithdrawMyLeave() {
        when(users.mentionsOtherActiveUser("F006", 1562L, NAMED)).thenReturn(true);
        for (var slots : List.<Map<String, Object>>of(Map.of(), Map.of("applicantScope", "SELF"))) {
            assertThat(tool.resolveChoices("F006", 1562L, slots, NAMED).message())
                    .isEqualTo("只能撤回本人的请假申请");
        }
        var context = Map.<String, Object>of("userId", 1562L);
        var forged = Map.<String, Object>of("userInput", NAMED, "applicantScope", "SELF",
                "factoryId", "OTHER", "leaveRequestId", "mine");
        assertThat(tool.doPreview("F006", forged, context).toString()).contains("只能撤回本人的请假申请");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tool.doExecute("F006", forged, context))
                .isInstanceOf(com.cretas.aims.exception.BusinessException.class).hasMessage("只能撤回本人的请假申请");
        verifyNoInteractions(leaves);
        verify(users, times(4)).mentionsOtherActiveUser("F006", 1562L, NAMED);
        verifyNoMoreInteractions(users);
    }

    @Test
    void sharedNameIsAmbiguousEvenWhenOnlyPresentInSlots() {
        var caller = new com.cretas.aims.entity.User();
        caller.setFullName(" 张三 ");
        when(users.findByIdAndFactoryId(1562L, "F006")).thenReturn(java.util.Optional.of(caller));
        when(users.hasOtherActiveUserNamed("F006", 1562L, "张三")).thenReturn(false, true);
        assertThat(tool.conflictingSubject("F006", Map.of("applicantName", "张三"), 1562L)).isFalse();
        assertThat(tool.conflictingSubject("F006", Map.of("employeeName", "张三"), 1562L)).isTrue();
    }

    @Test
    void implicitSelfIsExplicitInExtractorInstructions() {
        var schema = new ObjectMapper().valueToTree(tool.getParametersSchema());
        assertThat(schema.at("/properties/applicantScope/description").asText())
                .contains("未提及他人", "SELF 或省略", "帮我把 12 月 29 号的请假撤回", "撤回我的请假",
                        "仅明确提及同事或他人姓名时填 OTHER", "仅申请人确有歧义时填 UNKNOWN");
    }

    @Test
    void ownDecimalIdIsSelf() {
        for (String field : List.of("employeeId", "userId", "applicantUserId")) {
            for (Object id : List.of("1562.0", 1562.0, " 1562 ", 1562L)) {
                assertThat(tool.conflictingSubject("F006",
                        Map.of("applicantScope", "SELF", field, id), 1562L)).isFalse();
            }
            assertThat(tool.conflictingSubject("F006", Map.of(field, "1562.01"), 1562L)).isTrue();
        }
    }

    @Test
    void dateOnlyDoesNotDemandInternalId() throws Exception {
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        LocalDate date = LocalDate.of(2026, 12, 29);
        when(leaves.withdrawalToday("F006")).thenReturn(date.minusDays(1));
        String result = tool.preview(ToolCall.of("date", tool.getToolName(), "{\"leaveDate\":\"2026-12-29\"}"),
                Map.of("factoryId", "F006", "userId", 1562L));
        assertThat(result).contains("没有找到你12月29日可撤回的请假");
        verify(leaves).findOverlappingActive("F006", 1562L, date, date);
    }

    @Test
    void unspokenIdCannotDisplaceTheDateAndMissingDateIncludesOngoingLeave() {
        String text = "帮我把 12 月 29 号的请假撤回";
        String id = java.util.UUID.randomUUID().toString();
        assertThat(tool.literalRequestId(text, id)).isFalse();
        assertThat(tool.literalRequestId(text, "29")).isFalse();
        assertThat(tool.literalRequestId("撤回单号 " + id, id)).isTrue();
        LocalDate today = LocalDate.of(2026, 12, 15);
        when(leaves.withdrawalToday("F006")).thenReturn(today);
        tool.resolveChoices("F006", 1562L, Map.of(), text);
        verify(leaves).findOverlappingActive("F006", 1562L, today.withDayOfMonth(29), today.withDayOfMonth(29));
        tool.resolveChoices("F006", 1562L, Map.of(), "撤回我的请假");
        verify(leaves).findOverlappingActive("F006", 1562L, today, LocalDate.of(9999, 12, 31));
    }
}
