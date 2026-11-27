package com.cretas.aims.service.importrecon;

import com.cretas.aims.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;

public record ImportReconTolerance(Mode mode, String value) {
    static final String KEY = "importReconTolerance";
    public static final ImportReconTolerance DEFAULT = new ImportReconTolerance(Mode.ABSOLUTE, "0.01");
    private static final BigDecimal MAX_PERCENT = BigDecimal.valueOf(100);
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private static final ObjectReader STORED_SETTINGS =
            JSON.reader().without(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    public enum Mode { ABSOLUTE, PERCENT }

    public ImportReconTolerance {
        if (mode == null || value == null || !value.matches("[0-9]{1,30}(\\.[0-9]{1,30})?")) {
            throw invalid();
        }
        BigDecimal amount = new BigDecimal(value);
        if (mode == Mode.PERCENT && amount.compareTo(MAX_PERCENT) > 0) throw invalid();
        value = amount.stripTrailingZeros().toPlainString();
    }

    public static ImportReconTolerance parse(JsonNode input) {
        if (input == null || !input.isObject() || input.size() != 2 || !input.path("mode").isTextual()) {
            throw invalid();
        }
        JsonNode amount = input.path("value");
        if (!amount.isTextual() && !amount.isNumber()) throw invalid();
        try {
            String value = amount.asText();
            if (amount.isNumber()) {
                BigDecimal number = amount.decimalValue();
                if (number.scale() > 30 || number.precision() - (long) number.scale() > 30) throw invalid();
                value = number.toPlainString();
            }
            return new ImportReconTolerance(Mode.valueOf(input.path("mode").textValue()), value);
        } catch (IllegalArgumentException exception) {
            throw invalid();
        }
    }

    public static JsonNode requestBody(String body) {
        try {
            return JSON.readTree(body);
        } catch (JsonProcessingException malformed) {
            throw invalid();
        }
    }

    BigDecimal limit(BigDecimal magnitude) {
        BigDecimal amount = new BigDecimal(value);
        return mode == Mode.ABSOLUTE ? amount : magnitude.multiply(amount).movePointLeft(2);
    }

    public static ImportReconTolerance read(String productionSettings) {
        ObjectNode document = document(productionSettings);
        if (document == null || !document.has(KEY)) return DEFAULT;
        try {
            return parse(document.get(KEY));
        } catch (BusinessException invalidSetting) {
            throw invalidStored();
        }
    }

    public static String write(String productionSettings, ImportReconTolerance tolerance) {
        ObjectNode document = document(productionSettings);
        if (document == null) document = JSON.createObjectNode();
        document.set(KEY, JSON.valueToTree(tolerance));
        return document.toString();
    }

    /** The general production settings form does not own this audited policy. */
    public static String preserveOnUpdate(String previous, String incoming) {
        ObjectNode target = document(incoming);
        if (target == null) return incoming;
        ObjectNode prior = document(previous);
        JsonNode stored = prior == null ? null : prior.get(KEY);
        if (stored == null && !target.has(KEY)) return incoming;
        if (stored == null) target.remove(KEY);
        else target.set(KEY, stored);
        return target.toString();
    }

    private static ObjectNode document(String raw) {
        if (raw == null || raw.isBlank()) return JSON.createObjectNode();
        try {
            return STORED_SETTINGS.readTree(raw) instanceof ObjectNode object ? object : null;
        } catch (JsonProcessingException malformed) {
            // Legacy settings writers can repair an unreadable document.
            return null;
        }
    }

    private static BusinessException invalid() {
        return new BusinessException(400, "请输入非负小数，百分比须在 0 到 100 之间")
                .withHint("请选择绝对值或百分比，并输入有效的十进制数值");
    }

    private static BusinessException invalidStored() {
        return new BusinessException(409, "无法核对本厂导入对账容差，请由管理员检查生产设置")
                .withHint("请检查本厂生产设置中的导入对账容差后重试");
    }
}
