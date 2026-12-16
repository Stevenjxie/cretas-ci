package com.cretas.aims.security;

import java.util.Currency;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Shared prose redaction. AI and notifications use different placeholders. */
public final class AmountTextMask {
    private AmountTextMask() {}

    private static final String CURRENCY = "(?:\\p{Sc}|人民币|美元|美金|欧元|英镑|日元|港币|港元|澳元|加元|新加坡元|韩元|新台币|元|块|"
            + "RMB|yuan|renminbi|euros?|dollars?|dollar[oi]|pounds?|sterlin[ae]|yen|rupees?|"
            + Currency.getAvailableCurrencies().stream().map(Currency::getCurrencyCode).sorted()
                    .collect(Collectors.joining("|")) + ")";
    private static final String NUMBER = "[+−-]?(?:\\p{Nd}++(?:[.,，．'’\\h]++\\p{Nd}++)*+(?:[eE][+-]?\\d++)?"
            + "|[零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟]++)";
    private static final String SCALED = NUMBER + "\\s*(?:万亿|[万亿千])";
    private static final String SCALED_MONEY = CURRENCY + "\\s*" + SCALED + "(?:\\s*(?:元|块))?"
            + "|(?<!\\p{Nd})" + SCALED + "\\s*" + CURRENCY;

    /**
     * Amount-shaped substring detector for AI-insight text redaction. Matches:
     *   • Currency-prefixed: ¥1,234.56 / ￥123 / $1,000
     *   • Comma-grouped: 1,234,567.89 (≥1 comma group required to avoid plain "123")
     *   • Suffix-units: 1.2万 / 23亿 / 5000 元 / 1234 RMB / 999 CNY
     */
    private static final Pattern AMOUNT_PATTERN = Pattern.compile(
            "(?iU:" + SCALED_MONEY + ")"
                    + "|[¥￥$]\\s*[0-9]+(?:[,.][0-9]+)*"
                    + "|[0-9]{1,3}(?:,[0-9]{3})+(?:\\.[0-9]+)?"
                    + "|[0-9]+(?:\\.[0-9]+)?\\s*(?:元|[万亿](?!\\s*[人件台吨个批家条箱公斤克趟天])|RMB|CNY)"
    );

    /** Sentinel inserted in AI-insight text to replace matched amount substrings. */
    private static final String REDACTED_AMOUNT_PLACEHOLDER = "[REDACTED]";

    /** Replace amount-shaped substrings with the redaction placeholder. */
    static String redactAmounts(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return AMOUNT_PATTERN.matcher(text).replaceAll(REDACTED_AMOUNT_PLACEHOLDER);
    }

    private static final String HIDDEN = "按权限不显示";
    // In "PO-17 ¥40,000.00" the symbol starts the price, not a suffix on the document number.
    private static final Pattern MONEY = Pattern.compile("(\\b(?:PO|SO|DN)-[A-Z0-9_-]+\\h+)?"
            + "(?:" + SCALED_MONEY + "|" + CURRENCY + "\\s*" + NUMBER
            + "|(?<!\\p{Nd})" + NUMBER + "\\s*" + CURRENCY + ")", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern LABEL = Pattern.compile("总额|金额|合计|含税|未税");
    private static final Pattern VALUE = Pattern.compile(SCALED_MONEY + "|" + NUMBER, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    /** Unclassified notifications may contain quantities, even grouped or following a label. */
    static String maskCurrencyAmounts(String text) {
        return text == null ? null : MONEY.matcher(text).replaceAll("$1" + HIDDEN);
    }

    // return.priceDiff.line and arPosting.failed.amount embed plain BigDecimal strings without currency.
    private static final Pattern NOTIFICATION_PRICE = Pattern.compile(
            "(按发货价|订单价|应挂金额|shipment price|order price|amount to post|"
                    + "prezzo di spedizione|prezzo d'ordine|importo da registrare)(\\s*)" + NUMBER);

    static String maskNotificationAmounts(String text) {
        return text == null ? null : NOTIFICATION_PRICE.matcher(maskCurrencyAmounts(text)).replaceAll("$1$2" + HIDDEN);
    }

    /** Historical approval prose can include a second amount in the trigger reason. */
    public static String maskPurchaseAmounts(String text) {
        if (text == null) return null;
        var label = LABEL.matcher(text);
        if (label.find()) {
            text = text.substring(0, label.end()) + VALUE.matcher(text.substring(label.end())).replaceAll(HIDDEN);
        }
        return AMOUNT_PATTERN.matcher(maskCurrencyAmounts(text)).replaceAll(HIDDEN);
    }
}
