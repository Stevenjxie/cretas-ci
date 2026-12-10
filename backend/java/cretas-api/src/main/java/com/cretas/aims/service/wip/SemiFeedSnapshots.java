package com.cretas.aims.service.wip;

import com.cretas.aims.dto.processentry.ProcessSheetRowRequest.SemiFeedDeduction;
import com.cretas.aims.dto.processentry.ProcessSheetRowRequest.UpstreamRef;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;

public final class SemiFeedSnapshots {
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
}
