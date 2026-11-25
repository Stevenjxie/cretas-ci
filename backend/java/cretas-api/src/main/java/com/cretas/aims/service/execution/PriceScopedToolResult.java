package com.cretas.aims.service.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;

import java.io.IOException;
import java.util.Set;

/** Internal cache envelope. Its visibility keys survive replay without entering the tool's response. */
record PriceScopedToolResult(String payload, Set<String> visiblePriceKeys) {
    static PriceScopedToolResult read(ObjectMapper mapper, String json) {
        try {
            var node = mapper.readTree(json);
            if (node == null || !node.path("payload").isTextual() || !node.path("visiblePriceKeys").isArray()) return null;
            for (var key : node.path("visiblePriceKeys")) {
                if (!key.isTextual()) return null;
            }
            var payload = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(node.path("payload").textValue());
            if (payload == null || !payload.isObject()) return null;
            return mapper.treeToValue(node, PriceScopedToolResult.class);
        } catch (IOException e) {
            return null;
        }
    }
}
