package com.cretas.aims.security;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class AmountTextMaskContractTest {
    @ParameterizedTest
    @ValueSource(strings = {
            "5万元", "1.2万元", "3亿元", "5千元", "4 万元", "¥5万", "5万块", "2.5亿美元", "¥1,200 万元"})
    void masksWholeCurrencyAmount(String amount) {
        assertThat(AmountTextMask.maskPurchaseAmounts("总额" + amount)).isEqualTo("总额按权限不显示");
        assertThat(AmountTextMask.maskCurrencyAmounts("支付" + amount + "，采购5万件、3千克"))
                .isEqualTo("支付按权限不显示，采购5万件、3千克");
    }

    // AI baseline at 355ce4042e, updated for scaled currency amounts (B835).
    @ParameterizedTest
    @CsvFileSource(resources = "/b825-amounts.tsv", delimiter = '\t')
    void preservesAiOutput(String input, String expected) {
        assertThat(AmountTextMask.redactAmounts(input).getBytes(UTF_8)).isEqualTo(expected.getBytes(UTF_8));
    }
}
