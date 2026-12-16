package com.cretas.aims.security;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class AmountTextMaskContractTest {
    // Captured by invoking PriceFieldResponseAdvice.redactAmounts at 355ce4042e.
    @ParameterizedTest
    @CsvFileSource(resources = "/b825-amounts.tsv", delimiter = '\t')
    void preservesAiOutput(String input, String expected) {
        assertThat(AmountTextMask.redactAmounts(input).getBytes(UTF_8)).isEqualTo(expected.getBytes(UTF_8));
    }
}
