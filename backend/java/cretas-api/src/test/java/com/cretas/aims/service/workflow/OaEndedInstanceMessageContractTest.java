package com.cretas.aims.service.workflow;

import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-APPROVAL-NODE-1201 R4: 「审批已结束」的 409 给客户看的是中文状态 (已通过 / 已驳回 …),
 * 不是英文枚举名 ({@code 当前：APPROVED})。文案走错误文案目录 (三种语言同一套键)。
 */
class OaEndedInstanceMessageContractTest {

    @Test
    void endedMessageShowsTheLocalizedStatusNotTheEnumName() {
        BusinessException approved = WorkflowEngineService.actionOnEndedInstance(InstanceStatus.APPROVED);
        System.out.println("R4-OBSERVE " + approved.getMessage() + " | hint=" + approved.getActionHint());
        assertThat(approved.getCode()).isEqualTo(409);
        assertThat(approved.getErrorCode()).isEqualTo("OA_TASK_ALREADY_ENDED");
        assertThat(approved.getMessage())
                .contains("当前：已通过")
                .contains("本次操作没有执行")
                .doesNotContain("APPROVED");
        assertThat(WorkflowEngineService.actionOnEndedInstance(InstanceStatus.REJECTED).getMessage())
                .contains("当前：已驳回").doesNotContain("REJECTED");
    }

    @Test
    void everyInstanceStatusHasALabelInEveryLanguage() {
        for (String language : List.of("zh-CN", "en-US", "it-IT")) {
            for (InstanceStatus status : InstanceStatus.values()) {
                String label = ErrorMessages.textIn(language, "oaWorkflow.status." + status.name());
                assertThat(label).as(language + " " + status).isNotBlank().isNotEqualTo(status.name());
            }
        }
    }
}
