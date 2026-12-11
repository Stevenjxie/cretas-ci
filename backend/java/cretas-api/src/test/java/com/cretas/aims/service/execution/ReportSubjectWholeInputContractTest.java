package com.cretas.aims.service.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * RW-STATS-EXTRACT-1211 follow-up: the query subject may only absorb a condition when the model really
 * separated "what is queried" from the conditions. A subject that is the whole user sentence separates
 * nothing, so every reported condition must stay (the unsupported-filter refusal of P0-3 is unchanged).
 */
class ReportSubjectWholeInputContractTest {

    @Test
    void subjectThatIsTheWholeSentenceDoesNotAbsorbARealFilter() {
        String input = "A线的报工产量统计";
        Object kept = ToolDispatchService.rowNarrowingConditions(List.of("A线"), "A线的报工产量统计", input);
        assertThat(kept).as("整句当主题 = 没分出条件, A线 仍是筛选条件").isEqualTo(List.of("A线"));
    }

    @Test
    void separatedSubjectStillAbsorbsTheTopicWordButNotTheFilter() {
        String input = "A线的报工产量统计";
        Object kept = ToolDispatchService.rowNarrowingConditions(List.of("报工", "A线"), "报工产量统计", input);
        assertThat(kept).as("主题里的「报工」放过, 主题外的「A线」保留").isEqualTo(List.of("A线"));
    }

    @Test
    void wholeSentenceSubjectKeepsReportedConditionsFailClosed() {
        String input = "报工产量统计";
        // 取舍 (organizer 12-11): 结构上分不清「整句即主题」和「整句含筛选条件」, 宁可拒绝也不查出范围错的数;
        // 原题能否放行取决于模型按新提示把主题与条件分开 (主题短于整句), 不靠这里放宽。
        Object kept = ToolDispatchService.rowNarrowingConditions(List.of("报工"), "报工产量统计", input);
        assertThat(kept).isEqualTo(List.of("报工"));
    }
}
