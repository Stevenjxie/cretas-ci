package com.cretas.aims.security;

import com.cretas.aims.i18n.NotificationText;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.SupportedLocale;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationTitleContractTest {
    // Operational notices retain the conservative purchase-price requirement.
    private static final Map<String, Set<String>> DOMAINS = Map.of(
            PriceSensitive.SALES, Set.of("return.priceDiff"),
            PriceSensitive.AR_AP_FINANCE, Set.of("arPosting.failed", "reminder.paymentDue",
                    "invoiceChase", "invoiceChaseEscalated"),
            PriceSensitive.PURCHASE, Set.of("purchase.pendingApproval", "purchase.financeReview",
                    "purchase.exception", "purchase.variance.over", "purchase.variance.under",
                    "deliveryNote.priceAnomaly", "supplierQual.expired", "supplierQual.urgent",
                    "supplierQual.warning", "fmr.stuck", "coldchain.deviation", "asyncBacklog",
                    "shortage.report", "shortage.failure", "costDeviation.variance", "costDeviation.loss",
                    "sampleApproved.withBom", "sampleApproved.noBom", "schedule.created", "schedule.confirmed",
                    "schedule.delayed", "schedule.urgentInsert", "alert.event", "alert.production"));

    @Test
    void everyCatalogTitleHasExactlyOnePermission() {
        var expected = DOMAINS.values().stream().flatMap(Set::stream).map(key -> key + ".title").toList();
        assertThat(expected).doesNotHaveDuplicates();
        for (String lang : SupportedLocale.languages()) {
            var actual = OutputMessages.keys(NotificationText.BUNDLE, lang).stream()
                    .filter(key -> key.endsWith(".title")).collect(Collectors.toSet());
            assertThat(actual).as(lang).containsExactlyInAnyOrderElementsOf(expected);
            DOMAINS.forEach((permission, keys) -> keys.forEach(key -> {
                String title = NotificationText.of(key, "SO-836", "B", "C", "D", "E", 7).title(lang);
                assertThat(NotificationAmountMask.permissionFor(title)).as("%s %s", lang, title).isEqualTo(permission);
            }));
        }
    }

    @Test
    void lookalikesStayClosedAndUnlabelledIdsSurvivePriceRedaction() {
        for (String lang : SupportedLocale.languages()) {
            for (String key : Set.of("return.priceDiff", "reminder.paymentDue", "arPosting.failed", "invoiceChase")) {
                String title = NotificationText.of(key, "SO-836").title(lang);
                assertThat(NotificationAmountMask.permissionFor(title + " extra")).isEqualTo(PriceSensitive.PURCHASE);
            }
            String line = NotificationText.lazy("return.priceDiff.line", "SKU-1", "123.45", "543.21", "DN-7").apply(lang);
            String posting = NotificationText.lazy("arPosting.failed.amount", "678.90").apply(lang);
            assertThat(AmountTextMask.maskNotificationAmounts(line + posting)).contains("SKU-1", "DN-7", "按权限不显示")
                    .doesNotContain("123", "543", "678");
        }
    }
}
