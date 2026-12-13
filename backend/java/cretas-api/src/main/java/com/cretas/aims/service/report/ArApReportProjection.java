package com.cretas.aims.service.report;

import com.cretas.aims.ai.tool.TimeRangeFilter;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.FinanceReportText;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** Projects the AR/AP ledger into an operating report before formatting, caching or export. */
@Component
public class ArApReportProjection {
    public static final String NOTICE = "arApAmountNotice";

    private final ArApAmountAccess access;
    private final ArApService ledger;

    public ArApReportProjection(ArApAmountAccess access, @Lazy ArApService ledger) {
        this.access = access;
        this.ledger = ledger;
    }

    public void appendTo(Map<String, Object> report, String factoryId) {
        var decision = ArApAmountAccess.currentOrDenied(access, factoryId);
        if (!decision.visible() || !decision.reportAmountGrant()) {
            report.put(NOTICE, ArApAmountAccess.deniedMessage());
            return;
        }
        Map<String, Object> overview = ledger.getFinanceRecordOverview(factoryId, decision);
        report.put("accountsReceivable", overview.get("totalReceivable"));
        report.put("accountsPayable", overview.get("totalPayable"));
        report.put("customerPrepayments", overview.get("customerPrepayments"));
        report.put("arApLedgerEntryCount", overview.get("ledgerEntryCount"));
        report.put("hasArApLedgerEntries", overview.get("hasLedgerEntries"));
        if (Boolean.TRUE.equals(overview.get("scopeApplied"))) report.put("arApScopeApplied", true);
        if (Boolean.FALSE.equals(overview.get("hasLedgerEntries"))) report.put("arApNote", FinanceReportText.say("arAp.noLedger"));
    }

    /** The four finance tools wrap the same report under either data or financeData. */
    public static String noticeInToolResult(Object result) {
        if (!(TimeRangeFilter.toolResultOf(result) instanceof Map<?, ?> data)) return null;
        for (String key : List.of("data", "financeData")) {
            if (data.get(key) instanceof Map<?, ?> report && report.get(NOTICE) instanceof String notice) {
                return notice;
            }
        }
        return null;
    }

}
