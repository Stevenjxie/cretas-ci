package com.cretas.aims.service.importrecon;

import com.cretas.aims.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ImportReconToleranceContractTest {
    private static final ImportReconTolerance PERCENT = new ImportReconTolerance(
            ImportReconTolerance.Mode.PERCENT, "0.1");

    @ParameterizedTest
    @ValueSource(strings = {"{", "null", "[]"})
    void toleranceWriteRejectsUnreadableSettingsButGeneralSettingsCanRepairThem(String stored) {
        assertThat(ImportReconTolerance.read(stored)).isEqualTo(ImportReconTolerance.DEFAULT);
        assertThatThrownBy(() -> ImportReconTolerance.write(stored, PERCENT))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        String incoming = "{\"defaultBatchSize\":140}";
        assertThat(ImportReconTolerance.preserveOnUpdate(stored, incoming)).isEqualTo(incoming);
    }

    @Test
    void toleranceCanBeInitializedWhenNoSettingsHaveBeenStored() {
        assertThat(ImportReconTolerance.read(ImportReconTolerance.write(null, PERCENT))).isEqualTo(PERCENT);
        assertThat(ImportReconTolerance.read(ImportReconTolerance.write(" ", PERCENT))).isEqualTo(PERCENT);
    }

    @Test
    void unrelatedInvalidOrDuplicateValuesDoNotBlockTolerance() {
        String stored = "{\"shippedRevenueBasis\":\"NET\",\"shippedRevenueBasis\":42}";
        assertThat(ImportReconTolerance.read(stored)).isEqualTo(ImportReconTolerance.DEFAULT);
        String updated = ImportReconTolerance.write(stored, PERCENT);
        assertThat(ImportReconTolerance.read(updated)).isEqualTo(PERCENT);
        assertThat(ImportReconTolerance.requestBody(updated).path("shippedRevenueBasis").intValue()).isEqualTo(42);
    }

    @Test
    void invalidToleranceOnlyBlocksToleranceReadsAndLegacySavePreservesIt() {
        String stored = "{\"importReconTolerance\":{\"mode\":\"PERCENT\",\"value\":\"101\"}}";
        String saved = ImportReconTolerance.preserveOnUpdate(stored, "{\"defaultBatchSize\":140}");
        assertThat(ImportReconTolerance.requestBody(saved).path("importReconTolerance"))
                .isEqualTo(ImportReconTolerance.requestBody(stored).path("importReconTolerance"));
        assertThat(ImportReconTolerance.requestBody(saved).path("defaultBatchSize").intValue()).isEqualTo(140);
        assertThatThrownBy(() -> ImportReconTolerance.read(saved))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
    }
}
