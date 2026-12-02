package com.cretas.aims.security;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.service.PermissionService;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * SEC-CREDIT-WRITE-AMOUNT-1202 (B577): the write side of the counterparty AR/AP amount gate.
 *
 * <p>The read side hides a customer's {@code creditLimit} / {@code currentBalance} / {@code creditStatus} and a
 * supplier's {@code creditLimit} / {@code currentBalance} unless {@link ArApAmountAccess#counterpartyOrDenied}
 * returns whole-factory scope ({@code CounterpartyStatisticsResponse#customerRow} / {@code #supplierRow}). A caller
 * who may not see those fields may not set them either. This is the only place that decision is made for writes;
 * every service method that lets a person set one of them calls {@link #require} before touching the entity
 * (source gate {@code CounterpartyAmountWriteGateSourceContractTest}).</p>
 *
 * <p>What counts as a write (organizer 口径 2): the requested value is not null and differs from the value that
 * would otherwise stay (the stored value on update, the create default on create). Absent, null or unchanged
 * values never trip the gate, so edit screens may echo back what they were shown. One write by a caller without
 * the amount view rejects the whole request with 403 (口径 3); callers check before any entity is modified.</p>
 *
 * <p>Ledger postings (shipments, receipts, payments, settlements, refunds) change balances as part of a business
 * process and are deliberately outside this gate (口径 8). Manual balance adjustments are a person changing the
 * balance: submitting and approving one go through {@link #requireBalanceChange} (SEC-ADJUST-AMOUNT-1202).</p>
 */
public final class CounterpartyAmountWriteGate {
    /** Machine-readable code on the 403, next to the localized message. */
    public static final String ERROR_CODE = "AR_AP_AMOUNT_WRITE_DENIED";

    /** Field keys of the managed amount fields; labels come from {@code finance.arApAmount.field.*}. */
    public static final String CREDIT_LIMIT = "creditLimit";
    public static final String CURRENT_BALANCE = "currentBalance";
    public static final String CREDIT_STATUS = "creditStatus";

    private CounterpartyAmountWriteGate() {
    }

    /**
     * One requested value against the value that stays when the request does not write it.
     *
     * @param leaveStored non-null only for {@link #savedAmount}: drops the requested value from the request so the
     *                    stored one stays (run by {@link #require} when a caller without the amount view sends 0)
     */
    public record Change(String field, Object requested, Object current, Runnable leaveStored) {
        public Change(String field, Object requested, Object current) {
            this(field, requested, current, null);
        }

        public boolean writes() {
            if (requested == null) return false;
            if (requested instanceof BigDecimal asked) {
                return !(current instanceof BigDecimal kept) || asked.compareTo(kept) != 0;
            }
            return !Objects.equals(requested, current);
        }

        /**
         * SEC-CREDIT-WRITE-AMOUNT-1202 P2-3: an App installed before the OTA shows hidden amounts as 0 and sends
         * that 0 back on every profile save. Such a 0 from a caller without the amount view means "unchanged".
         */
        boolean hiddenZeroEcho() {
            return leaveStored != null && requested instanceof BigDecimal asked
                    && asked.compareTo(BigDecimal.ZERO) == 0;
        }
    }

    public static Change change(String field, Object requested, Object current) {
        return new Change(field, requested, current);
    }

    /**
     * A managed amount on a customer / supplier profile save (PUT). Same as {@link #change} for a caller with the
     * amount view (0 is written as 0). For a caller without it, a requested 0 is treated as unchanged:
     * {@link #require} runs {@code leaveStored} (which must drop the value from the request before it is copied
     * onto the entity) and does not refuse; any other changed value is still refused with 403.
     */
    public static Change savedAmount(String field, BigDecimal requested, BigDecimal current, Runnable leaveStored) {
        return new Change(field, requested, current, Objects.requireNonNull(leaveStored, "leaveStored"));
    }

    /** Fields among {@code changes} that this request would really write. */
    public static List<String> written(Change... changes) {
        return Arrays.stream(changes).filter(Change::writes).map(Change::field).distinct().toList();
    }

    /**
     * Rejects the request with 403 when it writes a managed amount field and the current actor lacks the
     * whole-factory counterparty amount view. Nothing is resolved when nothing is written. For a caller without
     * the view, a {@link #savedAmount} sent as 0 is not a write: its {@code leaveStored} runs once nothing else
     * is refused (a refused request changes nothing, not even the request).
     */
    public static void require(ArApAmountAccess access, String factoryId, Change... changes) {
        List<String> fields = written(changes);
        if (fields.isEmpty()) return;
        var decision = ArApAmountAccess.counterpartyOrDenied(access, factoryId);
        if (decision.wholeFactory()) return;
        List<Change> echoes = Arrays.stream(changes).filter(Change::writes).filter(Change::hiddenZeroEcho).toList();
        List<String> refused = Arrays.stream(changes).filter(Change::writes)
                .filter(change -> !change.hiddenZeroEcho()).map(Change::field).distinct().toList();
        if (!refused.isEmpty()) throw denied(decision, refused);
        echoes.forEach(change -> change.leaveStored().run());
    }

    /**
     * SEC-ADJUST-AMOUNT-1202: the act itself changes the counterparty balance (submitting or approving a manual
     * balance adjustment), so there is no requested-vs-stored comparison and no "0 / null means unchanged" — the
     * adjustment amount is validated by the business rules of the entry, never by this gate. Same decision and
     * same 403 as {@link #require}; always resolves the current actor's whole-factory counterparty amount view.
     */
    public static void requireBalanceChange(ArApAmountAccess access, String factoryId) {
        var decision = ArApAmountAccess.counterpartyOrDenied(access, factoryId);
        if (decision.wholeFactory()) return;
        throw denied(decision, List.of(CURRENT_BALANCE));
    }

    /** The 403 for {@code fields}; names the missing grant with the same permission codes the read side checks. */
    public static BusinessException denied(ArApAmountAccess.Decision decision, List<String> fields) {
        String labels = String.join("、", fields.stream()
                .map(field -> ErrorMessages.text("finance.arApAmount.field." + field)).toList());
        String message = decision != null && decision.visible()
                ? ErrorMessages.text("finance.arApAmount.writeScopeDenied", "fields", labels)
                : ErrorMessages.text("finance.arApAmount.writeDenied", "fields", labels,
                        "priceView", PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION,
                        "financeRead", PermissionService.FINANCE_READ_PERMISSION,
                        "arApView", PermissionService.AR_AP_AMOUNT_VIEW_PERMISSION);
        return new BusinessException(403, message).withCode(ERROR_CODE).withHintTarget(fields.get(0));
    }
}
