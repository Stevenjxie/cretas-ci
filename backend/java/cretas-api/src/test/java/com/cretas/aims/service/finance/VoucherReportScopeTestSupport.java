package com.cretas.aims.service.finance;

import com.cretas.aims.security.BusinessRowScope;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import static org.mockito.ArgumentMatchers.any;

/**
 * 手工 new 出来的三表工具没有范围组件。测的不是行级范围、调用者本就看全厂的用例, 用这里装一个「全厂」的判定。
 * 受限 / 拒绝那一侧由 FinanceStatementToolRowScopeContractTest 与 FinanceStatementChatRowScopePostgresContractTest 覆盖。
 */
public final class VoucherReportScopeTestSupport {

    private VoucherReportScopeTestSupport() {
    }

    public static <T> T callerSeesWholeFactory(T tool) {
        BusinessRowScope scope = Mockito.mock(BusinessRowScope.class,
                Mockito.withSettings().strictness(org.mockito.quality.Strictness.LENIENT));
        Mockito.when(scope.creatorIdsForExecution(any(), any(), any())).thenReturn(null);
        ReflectionTestUtils.setField(tool, "voucherReportScope", new VoucherReportScope(scope));
        callerCanViewAmounts(tool);
        return tool;
    }

    public static void callerCanViewAmounts(Object tool) {
        StatementAmountAccess access = Mockito.mock(StatementAmountAccess.class,
                Mockito.withSettings().strictness(org.mockito.quality.Strictness.LENIENT));
        Mockito.when(access.canView(any(), any())).thenReturn(true);
        ReflectionTestUtils.setField(tool, "statementAmountAccess", access);
    }
}
