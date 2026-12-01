package com.cretas.aims.dto.inventory;

import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.dto.supplier.SupplierDTO;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.service.inventory.TradeCaliberSettings;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** HTTP projections of the ledger statistics, including the existing compatibility keys. */
public final class CounterpartyStatisticsResponse {
    private CounterpartyStatisticsResponse() {
    }

    private static BigDecimal balance(Map<String, Object> statistics, String key, boolean visible) {
        return visible ? (BigDecimal) statistics.get(key) : null;
    }

    private static String notice(ArApAmountAccess.Decision access) {
        if (access.wholeFactory()) return null;
        return access.visible() ? ErrorMessages.text("finance.arApAmount.counterpartyScopeDenied")
                : ArApAmountAccess.deniedMessage();
    }

    /**
     * Factory-wide balance totals in {@code CustomerService#getOverallCustomerStatistics}: the sum of every
     * customer's {@code currentBalance} / {@code creditLimit}. With one customer the total IS that customer's
     * balance, so they follow the same decision as {@link Customer#from}'s balances.
     */
    public static final List<String> CUSTOMER_OVERALL_BALANCE_KEYS =
            List.of("totalOutstandingBalance", "totalCreditLimit");

    /**
     * SEC-CUSTSTATS-TOTALS-1201: one projection for {@code GET /customers/overall-statistics} and
     * {@code customer_stats} without customerId. Balance totals only for whole-factory AR/AP scope (same
     * {@code access.wholeFactory()} as the per-customer balances); hidden totals are omitted, not null/0.
     * Counts and distributions stay. Returns a copy: the service result is cached and must not be mutated.
     */
    public static Map<String, Object> customerOverall(Map<String, Object> statistics, ArApAmountAccess.Decision access) {
        Map<String, Object> out = new LinkedHashMap<>(statistics);
        if (!access.wholeFactory()) {
            CUSTOMER_OVERALL_BALANCE_KEYS.forEach(out::remove);
            out.put("arApAmountNotice", notice(access));
        }
        return out;
    }

    /**
     * SEC-AMOUNT-TOTALS2-1201: {@code GET /customers/outstanding-balance} rows carry the same {@code creditLimit} /
     * {@code currentBalance} as {@link Customer#from}, so they follow the same {@code access.wholeFactory()}.
     * Rows are fresh mapper output (not cached); hidden amounts are nulled like the price mask does.
     */
    public static List<CustomerDTO> outstandingCustomers(List<CustomerDTO> rows, ArApAmountAccess.Decision access) {
        if (!access.wholeFactory()) {
            rows.forEach(row -> {
                row.setCreditLimit(null);
                row.setCurrentBalance(null);
            });
        }
        return rows;
    }

    /** Same as {@link #outstandingCustomers} for {@code GET /suppliers/outstanding-balance} vs {@link Supplier#from}. */
    public static List<SupplierDTO> outstandingSuppliers(List<SupplierDTO> rows, ArApAmountAccess.Decision access) {
        if (!access.wholeFactory()) {
            rows.forEach(row -> {
                row.setCreditLimit(null);
                row.setCurrentBalance(null);
            });
        }
        return rows;
    }

    public record Customer(
            String customerId, String customerName, String type, String industry, Integer rating,
            @PriceSensitive BigDecimal creditLimit,
            @PriceSensitive BigDecimal currentBalance,
            @PriceSensitive BigDecimal creditAvailable,
            Boolean isActive, Long committedOrderCount,
            @PriceSensitive BigDecimal contractAmount,
            @PriceSensitive BigDecimal averageOrderValue,
            String lastOrderDate,
            @PriceSensitive BigDecimal pendingShipmentAmount,
            @PriceSensitive BigDecimal pendingInvoiceAmount,
            @PriceSensitive BigDecimal pendingCollection,
            @PriceSensitive BigDecimal receivedAmount,
            Long totalOrders,
            @PriceSensitive BigDecimal totalSales, TradeCaliberSettings.LedgerMode counterpartyLedgerScopeMode,
            @JsonInclude(JsonInclude.Include.NON_NULL) String arApAmountNotice) {

        public static Customer from(Map<String, Object> statistics, ArApAmountAccess.Decision access,
                                    boolean showLedger) {
            boolean showBalances = access.wholeFactory();
            return new Customer((String) statistics.get("customerId"), (String) statistics.get("customerName"),
                    (String) statistics.get("type"), (String) statistics.get("industry"),
                    (Integer) statistics.get("rating"), balance(statistics, "creditLimit", showBalances),
                    balance(statistics, "currentBalance", showBalances),
                    balance(statistics, "creditAvailable", showBalances),
                    (Boolean) statistics.get("isActive"), (Long) statistics.get("committedOrderCount"),
                    (BigDecimal) statistics.get("contractAmount"), (BigDecimal) statistics.get("averageOrderValue"),
                    (String) statistics.get("lastOrderDate"), (BigDecimal) statistics.get("pendingShipmentAmount"),
                    (BigDecimal) statistics.get("pendingInvoiceAmount"), balance(statistics, "pendingCollection", showLedger),
                    balance(statistics, "receivedAmount", showLedger), (Long) statistics.get("totalOrders"),
                    (BigDecimal) statistics.get("totalSales"),
                    (TradeCaliberSettings.LedgerMode) statistics.get(TradeCaliberSettings.LEDGER_KEY),
                    notice(access));
        }
    }

    public record Supplier(
            String supplierId, String supplierName, Integer rating, Boolean isActive, Long committedOrderCount,
            @PriceSensitive(permission = PriceSensitive.PURCHASE_OR_FINANCE) BigDecimal creditLimit,
            @PriceSensitive(permission = PriceSensitive.PURCHASE_OR_FINANCE) BigDecimal currentBalance,
            @PriceSensitive(permission = PriceSensitive.PURCHASE) BigDecimal purchaseAmount,
            @PriceSensitive(permission = PriceSensitive.PURCHASE) BigDecimal pendingReceiptAmount,
            @PriceSensitive(permission = PriceSensitive.PURCHASE) BigDecimal pendingInvoiceAmount,
            @PriceSensitive(permission = PriceSensitive.PURCHASE_OR_FINANCE) BigDecimal pendingPayable,
            @PriceSensitive(permission = PriceSensitive.PURCHASE_OR_FINANCE) BigDecimal paidAmount,
            Long totalOrders,
            @PriceSensitive(permission = PriceSensitive.PURCHASE) BigDecimal totalAmount,
            Number averageDeliveryDays, Number onTimeDeliveryRate,
            TradeCaliberSettings.LedgerMode counterpartyLedgerScopeMode,
            @JsonInclude(JsonInclude.Include.NON_NULL) String arApAmountNotice) {

        public static Supplier from(Map<String, Object> statistics, ArApAmountAccess.Decision access,
                                    boolean showLedger) {
            boolean showBalances = access.wholeFactory();
            return new Supplier((String) statistics.get("supplierId"), (String) statistics.get("supplierName"),
                    (Integer) statistics.get("rating"), (Boolean) statistics.get("isActive"),
                    (Long) statistics.get("committedOrderCount"), balance(statistics, "creditLimit", showBalances),
                    balance(statistics, "currentBalance", showBalances), (BigDecimal) statistics.get("purchaseAmount"),
                    (BigDecimal) statistics.get("pendingReceiptAmount"), (BigDecimal) statistics.get("pendingInvoiceAmount"),
                    balance(statistics, "pendingPayable", showLedger), balance(statistics, "paidAmount", showLedger),
                    (Long) statistics.get("totalOrders"), (BigDecimal) statistics.get("totalAmount"),
                    (Number) statistics.get("averageDeliveryDays"), (Number) statistics.get("onTimeDeliveryRate"),
                    (TradeCaliberSettings.LedgerMode) statistics.get(TradeCaliberSettings.LEDGER_KEY),
                    notice(access));
        }
    }
}
