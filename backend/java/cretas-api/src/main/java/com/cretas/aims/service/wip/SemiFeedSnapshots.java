package com.cretas.aims.service.wip;

import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.dto.processentry.ProcessSheetRowRequest.SemiFeedDeduction;
import com.cretas.aims.dto.processentry.ProcessSheetRowRequest.UpstreamRef;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

public final class SemiFeedSnapshots {
    private static final ObjectMapper PAYLOAD_JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final String DEDUCTION = "semiFeedDeduction";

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

    /** Patch the original references in place so historical fields survive settlement. */
    public static void mergeDeferred(ProcessSheetRow row, ProcessSheetRowRequest request) {
        List<UpstreamRef> sources = request.getUpstreamSources();
        JsonNode payload = readPayload(row);
        JsonNode refs = payload.path("upstreamSources");
        for (int index = 0; index < sources.size(); index++) {
            UpstreamRef source = sources.get(index);
            if (source != null && source.isSemiFinished() && !source.isStockConsumedAtSubmit()
                    && source.getSemiFeedDeduction() != null) {
                ObjectNode ref = (ObjectNode) refs.get(index);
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
        boolean changed = false;
        for (JsonNode ref : payload.path("upstreamSources")) {
            if (ref instanceof ObjectNode object && (reportReversed || !ref.path("stockConsumedAtSubmit").asBoolean())) {
                changed |= object.remove(DEDUCTION) != null;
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
