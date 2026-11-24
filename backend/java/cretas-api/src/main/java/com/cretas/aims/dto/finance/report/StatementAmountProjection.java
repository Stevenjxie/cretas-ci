package com.cretas.aims.dto.finance.report;

import com.cretas.aims.dto.finance.MonthCloseReconciliationDTO;
import com.cretas.aims.entity.finance.AccountingPeriod;
import org.springframework.beans.BeanUtils;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Copies the JSON response data before removing amounts and amount-derived fields. */
public final class StatementAmountProjection {
    // Existing summaries (including stored history) delimit each check with "; ".
    private static final Pattern INCOME_STATEMENT_SUMMARY = Pattern.compile(
            "(\\[[✓✗]\\]" + MonthCloseReconciliationDTO.INCOME_STATEMENT_CHECK_NAME + ": )[^;]*");

    private StatementAmountProjection() {
    }

    public static BalanceSheetDTO withoutAmounts(BalanceSheetDTO report) {
        return report.toBuilder()
                .assets(withoutLineAmounts(report.getAssets()))
                .liabilities(withoutLineAmounts(report.getLiabilities()))
                .equity(withoutLineAmounts(report.getEquity()))
                .totalAssets(null).totalLiabilities(null).totalEquity(null).totalLiabilitiesAndEquity(null)
                .balanceCheck(null)
                .build();
    }

    public static IncomeStatementDTO withoutAmounts(IncomeStatementDTO report) {
        return report.toBuilder()
                .revenues(withoutLineAmounts(report.getRevenues()))
                .costs(withoutLineAmounts(report.getCosts()))
                .expenses(withoutLineAmounts(report.getExpenses()))
                .totalRevenue(null).totalCost(null).grossProfit(null).totalExpense(null)
                .operatingProfit(null).incomeTax(null).netProfit(null)
                .grossMarginStatus(null).grossMarginStatusMessage(null)
                .build();
    }

    public static CashFlowDTO withoutAmounts(CashFlowDTO report) {
        return report.toBuilder()
                .operatingActivities(withoutActivityAmounts(report.getOperatingActivities()))
                .investingActivities(withoutActivityAmounts(report.getInvestingActivities()))
                .financingActivities(withoutActivityAmounts(report.getFinancingActivities()))
                .operatingNetCashFlow(null).investingNetCashFlow(null).financingNetCashFlow(null)
                .netIncreaseInCash(null).beginningCash(null).endingCash(null)
                .build();
    }

    /** Period endpoints also carry the frozen income statement and its two headline totals. */
    public static AccountingPeriod withoutStatementSnapshot(AccountingPeriod period, String deniedMessage) {
        if (period == null) {
            return null;
        }
        var projected = new AccountingPeriod();
        BeanUtils.copyProperties(period, projected, "totalRevenueSnapshot", "netProfitSnapshot",
                "incomeStatementSnapshot", "reconciliationSummary");
        projected.setReconciliationSummary(withoutStatementSummary(period.getReconciliationSummary(), deniedMessage));
        return projected;
    }

    public static MonthCloseReconciliationDTO withoutStatementAmounts(MonthCloseReconciliationDTO reconciliation,
                                                                      String deniedMessage) {
        return reconciliation.toBuilder()
                .checks(reconciliation.getChecks().stream().map(check ->
                        MonthCloseReconciliationDTO.INCOME_STATEMENT_CHECK_NAME.equals(check.getName())
                                ? check.toBuilder().detail(deniedMessage).value(null).build() : check).toList())
                .summary(withoutStatementSummary(reconciliation.getSummary(), deniedMessage))
                .build();
    }

    private static String withoutStatementSummary(String summary, String deniedMessage) {
        return summary == null ? null : INCOME_STATEMENT_SUMMARY.matcher(summary)
                .replaceAll(match -> Matcher.quoteReplacement(match.group(1) + deniedMessage));
    }

    private static List<BalanceSheetDTO.LineItem> withoutLineAmounts(List<BalanceSheetDTO.LineItem> rows) {
        return rows == null ? null : rows.stream().map(row -> row.toBuilder().amount(null).build()).toList();
    }

    private static List<CashFlowDTO.Activity> withoutActivityAmounts(List<CashFlowDTO.Activity> rows) {
        return rows == null ? null : rows.stream()
                .map(row -> row.toBuilder().inflow(null).outflow(null).netAmount(null).build()).toList();
    }
}
