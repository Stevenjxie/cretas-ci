package com.cretas.aims.service.finance;

import com.cretas.aims.dto.finance.report.BalanceSheetDTO;
import com.cretas.aims.dto.finance.report.CashFlowDTO;
import com.cretas.aims.dto.finance.report.IncomeStatementDTO;
import com.cretas.aims.security.BusinessRowScope;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * 财务三表的行级范围: 网页报表与 AI 工具共用的范围口径说明, 以及「以某个执行者的身份生成报表」的入口。
 *
 * <p>三表服务只认 {@link VoucherRowScopeContext}; 没打开它就是全厂。面向当前用户作答的入口必须经
 * {@link #generateAs}, 身份或范围算不出来时抛错, 不降级成全厂。
 */
@Component
@RequiredArgsConstructor
public class VoucherReportScope {

    private static final String RESTRICTED_LABEL = "授权凭证发生额投影";
    private static final String FACTORY_LABEL = "全工厂凭证报表";
    private static final String FACTORY_NOTE = "按全工厂凭证口径生成";

    private final BusinessRowScope businessRowScope;

    /**
     * 以 {@code userId} (服务端绑进工具上下文的执行者, 不是模型参数) 的数据范围生成报表。
     * 报表在当前线程上同步生成, 结束或抛错都还原原来的范围。
     */
    public <T> T generateAs(String factoryId, Long userId, String userRole,
                            Supplier<T> report, BiConsumer<T, Boolean> scopeMetadata) {
        List<Long> creators = businessRowScope.creatorIdsForExecution(factoryId, userId, userRole);
        T dto;
        try (VoucherRowScopeContext ignored = VoucherRowScopeContext.open(null, creators)) {
            dto = report.get();
        }
        scopeMetadata.accept(dto, creators != null);
        return dto;
    }

    public static void applyMetadata(BalanceSheetDTO dto, boolean restricted) {
        dto.setScopeApplied(restricted);
        dto.setScopeLabel(restricted ? RESTRICTED_LABEL : FACTORY_LABEL);
        dto.setScopeNote(restricted
                ? "仅统计可解析且归属当前账号的凭证；未知/损坏来源及其期初金额不计入，不等同完整法定报表"
                : FACTORY_NOTE);
    }

    public static void applyMetadata(IncomeStatementDTO dto, boolean restricted) {
        dto.setScopeApplied(restricted);
        dto.setScopeLabel(restricted ? RESTRICTED_LABEL : FACTORY_LABEL);
        dto.setScopeNote(restricted
                ? "仅统计可解析且归属当前账号的凭证；未知/损坏来源不计入，不等同完整法定报表"
                : FACTORY_NOTE);
    }

    public static void applyMetadata(CashFlowDTO dto, boolean restricted) {
        dto.setScopeApplied(restricted);
        dto.setScopeLabel(restricted ? RESTRICTED_LABEL : FACTORY_LABEL);
        dto.setScopeNote(restricted
                ? "仅统计可解析且归属当前账号的凭证；未知/损坏来源及其期初现金不计入，不等同完整法定报表"
                : FACTORY_NOTE);
    }

    /** 受限范围内一条数据都没有时的说法: 只说自己范围内没有, 不说全厂没有。 */
    public static String emptyInScopeMessage(String periodLabel, String reportName) {
        return periodLabel + " 在当前账号的数据范围内没有已过账的" + reportName
                + "数据（只统计归属当前账号数据范围的凭证，不代表全厂没有数据），不能给出金额，也不会用零值替代。"
                + "需要查看全厂数据，请联系工厂管理员调整本岗位的数据范围";
    }
}
