package com.cretas.aims.service.finance;

import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.dto.finance.report.ShippedRevenueBasis;
import com.cretas.aims.dto.smartbi.IntentResult;
import com.cretas.aims.entity.smartbi.enums.SmartBIIntent;
import com.cretas.aims.i18n.ChatReadMessages;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Applies the chat reader's access checks before calling the whole-factory shipment report. */
@Service
@RequiredArgsConstructor
public class ShippedGrossProfitChatQuery {
    private static final String INVALID_PERIOD = "INVALID_PERIOD";
    private static final String COST_HIDDEN = "COST_HIDDEN";
    private final ShipmentSkuMarginService shipments;
    private final InsightPriceAccess priceAccess;
    private final BusinessRowScope rowScope;
    private final ProcessSecretLlmCostScope costScope;

    public static boolean handles(IntentResult result) {
        return result.getIntent() == SmartBIIntent.QUERY_PROFIT_ANALYSIS && result.getParameters() != null
                && "毛利".equals(result.getParameters().get("metric"));
    }

    @Transactional(readOnly = true, timeout = 30)
    public ShippedGrossProfitDTO load(String factoryId, LocalDate start, LocalDate end) {
        if (AuthenticatedActor.fromCurrentExecution().isEmpty() || !priceAccess.currentShippedRevenue(factoryId)
                || !ShippedGrossProfitScope.permits(factoryId, rowScope, costScope)) {
            return null;
        }
        if (start == null || end == null || end.isBefore(start) || !end.isBefore(start.plusYears(1))) {
            return ShippedGrossProfitDTO.builder().status(INVALID_PERIOD).build();
        }
        var summary = shipments.summarize(factoryId, start, end);
        if (summary == null || priceAccess.currentFinance(factoryId)) return summary;
        return ShippedGrossProfitDTO.builder().periodStart(start).periodEnd(end)
                .status(COST_HIDDEN).basis(summary.getBasis()).revenueBasis(summary.getRevenueBasis())
                .shipmentLineCount(summary.getShipmentLineCount()).revenue(summary.getRevenue())
                .unavailableReason(ChatReadMessages.text("shippedProfit.hidden")).build();
    }

    public String answer(ShippedGrossProfitDTO result) {
        if (result == null) {
            return ChatReadMessages.text("shippedProfit.hidden");
        }
        if (INVALID_PERIOD.equals(result.getStatus())) {
            return ChatReadMessages.text("shippedProfit.periodLimit");
        }
        String basis = ChatReadMessages.text(result.getBasis() == ShippedRevenueBasis.NET
                ? "shippedProfit.net" : "shippedProfit.gross");
        if (COST_HIDDEN.equals(result.getStatus())) {
            return ChatReadMessages.text("shippedProfit.revenueOnly", result.getPeriodStart(),
                    result.getPeriodEnd(), basis, amount(result.getRevenue()));
        }
        return ChatReadMessages.text("shippedProfit.answer", result.getPeriodStart(), result.getPeriodEnd(), basis,
                amount(result.getRevenue()), amount(result.getCost()), amount(result.getGrossProfit()),
                result.getMarginRate() == null ? amount(null) : result.getMarginRate().toPlainString() + "%",
                switch (result.getStatus()) {
                    case ShippedGrossProfitDTO.OK -> "";
                    case ShippedGrossProfitDTO.COST_PENDING ->
                            FinanceReportText.pendingShipmentCost(result.getPendingProductionCostCount());
                    case ShippedGrossProfitDTO.COST_INCOMPLETE -> FinanceReportText.incompleteBatchCost("");
                    default -> ChatReadMessages.text("shippedProfit.status." + result.getStatus());
                });
    }

    private static String amount(BigDecimal value) {
        return value == null ? ChatReadMessages.text("shippedProfit.unknown") : value.toPlainString();
    }
}
