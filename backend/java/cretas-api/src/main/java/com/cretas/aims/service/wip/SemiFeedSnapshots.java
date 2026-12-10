package com.cretas.aims.service.wip;

import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.dto.processentry.ProcessSheetRowRequest.SemiFeedDeduction;
import com.cretas.aims.dto.processentry.ProcessSheetRowRequest.UpstreamRef;
import com.cretas.aims.entity.SemiFinishedInventoryTransaction;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.List;

public final class SemiFeedSnapshots {
    private static final ObjectMapper PAYLOAD_JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final String DEDUCTION = "semiFeedDeduction";
    private static final String SETTLEMENT_EXCLUSION = "semiFeedSettlementExclusion";
    public static final String MANUAL_LEDGER_REFS = "manualSemiFeedLedgerRefs";

    private SemiFeedSnapshots() {
    }

    public static SemiFeedDeduction require(UpstreamRef ref) {
        SemiFeedDeduction deduction = ref.getSemiFeedDeduction();
        if (deduction == null || deduction.quantity() == null || deduction.quantity().signum() <= 0) {
            throw missing();
        }
        return deduction;
    }

    public static BusinessException missing() {
        return new BusinessException(409, ErrorMessages.text("unitConversion.reverseSnapshotRequired"))
                .withCode("SFI_REVERSE_SNAPSHOT_REQUIRED")
                .withHint(ErrorMessages.text("unitConversion.reverseSnapshotHint"))
                .withSeverity("BLOCKING");
    }

    public record ManualCost(BigDecimal quantity, BigDecimal amount) {
    }

    /** Price the actual manual OUT entries at their posted prices, including explicitly unpriced entries. */
    public static ManualCost manualCost(String factoryId, List<String> sourceRefs,
                                        SemiFinishedInventoryTransactionRepository ledger) {
        BigDecimal quantity = BigDecimal.ZERO;
        BigDecimal amount = BigDecimal.ZERO;
        for (String sourceRef : sourceRefs) {
            if (ledger == null || sourceRef == null
                    || !sourceRef.startsWith(WipLedgerEntries.SETTLEMENT_CONSUMPTION_REF_PREFIX)) {
                throw missing();
            }
            var out = ledger.findByFactoryIdAndSourceRefAndTxnType(
                    factoryId, sourceRef, SemiFinishedInventoryTransaction.TxnType.OUT)
                    .filter(txn -> txn.getQuantity() != null && txn.getQuantity().signum() < 0)
                    .orElseThrow(SemiFeedSnapshots::missing);
            BigDecimal drawn = out.getQuantity().negate();
            quantity = quantity.add(drawn);
            amount = amount == null || out.getUnitCostAtTxn() == null
                    ? null : amount.add(drawn.multiply(out.getUnitCostAtTxn()));
        }
        return new ManualCost(quantity, amount);
    }

    /** Record why a stamped draft has no deduction. Preserve its original references. */
    public static boolean markDraftExcluded(ProcessSheetRow row) {
        if (row.getRowPayload() == null || row.getRowPayload().isBlank()) {
            return false;
        }
        JsonNode payload = readPayload(row);
        for (JsonNode ref : payload.path("upstreamSources")) {
            if (ref.path("semiFinished").asBoolean()) {
                ((ObjectNode) payload).put(SETTLEMENT_EXCLUSION, ProcessSheetRow.SUBMISSION_DRAFT);
                row.setRowPayload(payload.toString());
                return true;
            }
        }
        return false;
    }

    /** Patch the original references in place so historical fields survive settlement. */
    public static void mergeDeferred(ProcessSheetRow row, ProcessSheetRowRequest request) {
        List<UpstreamRef> sources = request.getUpstreamSources();
        JsonNode payload = readPayload(row);
        JsonNode refs = payload.path("upstreamSources");
        for (int index = 0; index < sources.size(); index++) {
            UpstreamRef source = sources.get(index);
            if (source == null || !source.isSemiFinished() || source.isStockConsumedAtSubmit()) {
                continue;
            }
            ObjectNode ref = (ObjectNode) refs.get(index);
            if (source.getManualSemiFeedLedgerRefs() != null) {
                ref.remove(DEDUCTION);
                var ledgerRefs = ref.putArray(MANUAL_LEDGER_REFS);
                source.getManualSemiFeedLedgerRefs().forEach(ledgerRefs::add);
            } else if (source.getSemiFeedDeduction() != null) {
                if (ref.hasNonNull(MANUAL_LEDGER_REFS)) {
                    ref.remove(MANUAL_LEDGER_REFS);
                }
                ObjectNode snapshot = ref.putObject(DEDUCTION);
                snapshot.put("quantity", source.getSemiFeedDeduction().quantity());
                snapshot.put("unitCost", source.getSemiFeedDeduction().unitCost());
            }
        }
        row.setRowPayload(payload.toString());
    }

    /** Reopening a settlement preserves submit-time deductions that are still posted. */
    public static void clear(ProcessSheetRow row, boolean reportReversed) {
        if (row.getRowPayload() == null || row.getRowPayload().isBlank()) {
            return;
        }
        JsonNode payload = readPayload(row);
        boolean changed = payload instanceof ObjectNode object && object.remove(SETTLEMENT_EXCLUSION) != null;
        for (JsonNode ref : payload.path("upstreamSources")) {
            if (ref instanceof ObjectNode object && (reportReversed || !ref.path("stockConsumedAtSubmit").asBoolean())) {
                changed |= object.remove(DEDUCTION) != null;
                changed |= object.remove(MANUAL_LEDGER_REFS) != null;
            }
        }
        if (changed) {
            row.setRowPayload(payload.toString());
        }
    }

    private static JsonNode readPayload(ProcessSheetRow row) {
        try {
            return PAYLOAD_JSON.readTree(row.getRowPayload());
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot update semi-finished feed snapshots on an invalid row payload", ex);
        }
    }
}
