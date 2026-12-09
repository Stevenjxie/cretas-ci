package com.cretas.aims.dto.inventory;

import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.dto.supplier.SupplierBankAccountDTO;
import com.cretas.aims.dto.supplier.SupplierDTO;
import com.cretas.aims.dto.supplier.UpdateSupplierRequest;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.service.inventory.TradeCaliberSettings;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.Comparator;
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
     * SEC-COUNTERPARTY-FIELDS-1202: one projection for every {@code CustomerDTO} the customer controller returns.
     * {@code creditLimit} / {@code currentBalance} are the per-customer balances of {@link Customer#from};
     * {@code totalSales} / {@code averageOrderValue} are amounts; {@code creditStatus} is derived from balance vs
     * limit (review P3-3). All follow the same {@code access.wholeFactory()}; hidden ones are null plus
     * {@code arApAmountNotice}. Always a copy: {@code getActiveCustomers} is {@code @Cacheable} (review P3-1).
     */
    public static CustomerDTO customerRow(CustomerDTO row, ArApAmountAccess.Decision access) {
        if (row == null || access.wholeFactory()) return row;
        return row.toBuilder().creditLimit(null).currentBalance(null).creditStatus(null).totalSales(null)
                .averageOrderValue(null).arApAmountNotice(notice(access)).build();
    }

    public static List<CustomerDTO> customerRows(List<CustomerDTO> rows, ArApAmountAccess.Decision access) {
        if (rows == null || access.wholeFactory()) return rows;
        // mutable: AI tools sort / slice the returned list (CustomerList / ranking-style callers)
        return rows.stream().map(row -> customerRow(row, access))
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
    }

    /** The page object is built per call by the service; only its rows are replaced, never mutated. */
    public static PageResponse<CustomerDTO> customerPage(PageResponse<CustomerDTO> page,
                                                         ArApAmountAccess.Decision access) {
        if (page != null) page.setContent(customerRows(page.getContent(), access));
        return page;
    }

    /**
     * Supplier counterpart of {@link #customerRow}. Supplier roster reads have no permission gate (every factory
     * role), so besides {@code creditLimit} / {@code currentBalance} / {@code totalAmount} the payment identity
     * ({@code bankName}, {@code bankAccount}, {@code taxNumber}) follows the same decision.
     */
    public static SupplierDTO supplierRow(SupplierDTO row, ArApAmountAccess.Decision access) {
        if (row == null || access.wholeFactory()) return row;
        return row.toBuilder().creditLimit(null).currentBalance(null).totalAmount(null).bankName(null)
                .bankAccount(null).taxNumber(null).arApAmountNotice(notice(access)).build();
    }

    public static List<SupplierDTO> supplierRows(List<SupplierDTO> rows, ArApAmountAccess.Decision access) {
        if (rows == null || access.wholeFactory()) return rows;
        // mutable: SupplierRankingTool sorts the list in place
        return rows.stream().map(row -> supplierRow(row, access))
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
    }

    /**
     * Supplier sub-ledger bank accounts follow the main-record {@code bankName/bankAccount} rule
     * (SEC-COUNTERPARTY-FIELDS-1202 follow-up): account holder, bank, branch, number and free-text notes are
     * nulled for callers without the whole-factory AR/AP view; id / primary flag / order stay so the drawer
     * still renders and the request does not 403 (the web loads it in one Promise.all with contacts and
     * addresses). Always a copy.
     */
    public static List<SupplierBankAccountDTO> supplierBankAccounts(List<SupplierBankAccountDTO> rows,
                                                                    ArApAmountAccess.Decision access) {
        if (rows == null || access.wholeFactory()) return rows;
        return rows.stream().map(row -> row == null ? null : row.toBuilder().accountName(null).bankName(null)
                        .branchName(null).accountNumber(null).notes(null).arApAmountNotice(notice(access)).build())
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
    }

    public static PageResponse<SupplierDTO> supplierPage(PageResponse<SupplierDTO> page,
                                                         ArApAmountAccess.Decision access) {
        if (page != null) page.setContent(supplierRows(page.getContent(), access));
        return page;
    }

    /**
     * A caller who cannot see the payment identity {@link #supplierRow} hides ({@code bankName},
     * {@code bankAccount}, {@code taxNumber}) must not overwrite it either: edit screens save back what they were
     * shown. Dropping them here means "no write" in {@code SupplierMapper#updateEntity}.
     *
     * <p>SEC-CREDIT-WRITE-AMOUNT-1202: {@code creditLimit} is no longer dropped here. It reaches
     * {@code SupplierServiceImpl#updateSupplier}, where {@code CounterpartyAmountWriteGate} rejects the whole request
     * with 403 if it changes the stored value (silently dropping it while the rest saved told the user it was saved).
     * Absent or unchanged values still save normally; RN no longer echoes a hidden limit as 0.</p>
     */
    public static UpdateSupplierRequest withoutHiddenSupplierWrites(UpdateSupplierRequest request,
                                                                    ArApAmountAccess.Decision access) {
        if (request != null && !access.wholeFactory()) {
            request.setBankName(null);
            request.setBankAccount(null);
            request.setTaxNumber(null);
        }
        return request;
    }

    private static final Comparator<String> NAME_ORDER = Comparator.nullsLast(Comparator.naturalOrder());

    /**
     * SEC-AMOUNT-TOTALS2-1201 / SEC-COUNTERPARTY-FIELDS-1202: {@code GET /customers/outstanding-balance}. Rows outside
     * the caller's record scope ({@link BusinessRowScope#isCustomerVisible}) are dropped. The repository orders by
     * balance DESC, which still ranks debtors when amounts are hidden (review P3-2), so hidden rows are re-ordered
     * by name, then code.
     */
    public static List<CustomerDTO> outstandingCustomers(String factoryId, List<CustomerDTO> rows,
                                                         ArApAmountAccess.Decision access, List<Long> creators) {
        var visible = rows.stream().filter(row ->
                BusinessRowScope.isCustomerVisible(factoryId, row.getFactoryId(), row.getCreatedBy(), creators));
        if (access.wholeFactory()) return visible.toList();
        return visible.map(row -> customerRow(row, access))
                .sorted(Comparator.comparing(CustomerDTO::getName, NAME_ORDER)
                        .thenComparing(CustomerDTO::getCustomerCode, NAME_ORDER))
                .toList();
    }

    /**
     * Same as {@link #outstandingCustomers} for {@code GET /suppliers/outstanding-balance}. Suppliers have no
     * record-scope filter (no supplier counterpart of {@code isCustomerVisible}); every factory role reads them.
     */
    public static List<SupplierDTO> outstandingSuppliers(List<SupplierDTO> rows, ArApAmountAccess.Decision access) {
        if (access.wholeFactory()) return rows;
        return rows.stream().map(row -> supplierRow(row, access))
                .sorted(Comparator.comparing(SupplierDTO::getName, NAME_ORDER)
                        .thenComparing(SupplierDTO::getSupplierCode, NAME_ORDER))
                .toList();
    }

    public record Customer(
            String customerId, String customerName, String type, String industry, Integer rating,
            @PriceSensitive(permission = PriceSensitive.AR_AP) BigDecimal creditLimit,
            @PriceSensitive(permission = PriceSensitive.AR_AP) BigDecimal currentBalance,
            @PriceSensitive(permission = PriceSensitive.AR_AP) BigDecimal creditAvailable,
            Boolean isActive, Long committedOrderCount,
            @PriceSensitive BigDecimal contractAmount,
            @PriceSensitive BigDecimal averageOrderValue,
            String lastOrderDate,
            @PriceSensitive BigDecimal pendingShipmentAmount,
            @PriceSensitive BigDecimal pendingInvoiceAmount,
            @PriceSensitive(permission = PriceSensitive.AR_AP) BigDecimal pendingCollection,
            @PriceSensitive(permission = PriceSensitive.AR_AP) BigDecimal receivedAmount,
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
            @PriceSensitive(permission = PriceSensitive.AR_AP) BigDecimal creditLimit,
            @PriceSensitive(permission = PriceSensitive.AR_AP) BigDecimal currentBalance,
            @PriceSensitive(permission = PriceSensitive.PURCHASE) BigDecimal purchaseAmount,
            @PriceSensitive(permission = PriceSensitive.PURCHASE) BigDecimal pendingReceiptAmount,
            @PriceSensitive(permission = PriceSensitive.PURCHASE) BigDecimal pendingInvoiceAmount,
            @PriceSensitive(permission = PriceSensitive.AR_AP) BigDecimal pendingPayable,
            @PriceSensitive(permission = PriceSensitive.AR_AP) BigDecimal paidAmount,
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
