package com.cretas.aims.service.processentry;

import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Optional;

/** 多产出关联以服务端物化时写入的组身份为准。客户端行号碰巧有相同前缀并不能证明是同组。 */
public record ProcessSheetOutputGroup(String factoryId, String planId, String processCode,
                                      Integer processOrder, String baseRowId) {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static Optional<ProcessSheetOutputGroup> of(ProcessSheetRow row) {
        if (row.getClientRowId() == null || row.getRowPayload() == null) {
            return Optional.empty();
        }
        try {
            JsonNode payload = MAPPER.readTree(row.getRowPayload());
            if (payload == null || !payload.path("multiOutputMember").isBoolean()
                    || !payload.path("multiOutputMember").booleanValue()) {
                return Optional.empty();
            }
            String base = payload.path("multiOutputBaseRowId").asText("");
            String prefix = base + "#";
            String id = row.getClientRowId();
            if (base.isBlank() || !id.startsWith(prefix) || !id.substring(prefix.length()).matches("[0-9]+")) {
                return Optional.empty();
            }
            return Optional.of(new ProcessSheetOutputGroup(row.getFactoryId(), row.getPlanId(),
                    row.getProcessCode(), row.getProcessOrder(), base));
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }
}
