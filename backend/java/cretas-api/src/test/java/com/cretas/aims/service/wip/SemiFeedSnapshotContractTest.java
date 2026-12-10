package com.cretas.aims.service.wip;

import com.cretas.aims.dto.processentry.ProcessSheetRowRequest.UpstreamRef;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SemiFeedSnapshotContractTest {
    @ParameterizedTest
    @CsvSource({"zh-CN,管理员", "en-US,administrator", "it-IT,amministratore"})
    void historicalSnapshotFailureCarriesLocalizedAction(String locale, String administrator) throws Exception {
        UpstreamRef legacy = new ObjectMapper().readValue("""
                {"semiFinished":true,"stockConsumedAtSubmit":true,"sourceBatchNumber":"INTERNAL-SFI-ID","feedQuantityKg":4}
                """, UpstreamRef.class);
        try (RequestLocaleContext.Scope ignored = RequestLocaleContext.bind(locale)) {
            assertThatThrownBy(() -> SemiFeedSnapshots.require(legacy))
                    .isInstanceOfSatisfying(BusinessException.class, error -> {
                        assertThat(error.getCode()).isEqualTo(409);
                        assertThat(error.getErrorCode()).isEqualTo("SFI_REVERSE_SNAPSHOT_REQUIRED");
                        assertThat(error.getMessage()).doesNotContain("INTERNAL-SFI-ID", "unitConversion.");
                        assertThat(error.getActionHint()).contains(administrator);
                    });

        }
    }
}
