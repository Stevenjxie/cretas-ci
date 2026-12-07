package com.cretas.aims.service.execution;

import com.cretas.aims.service.processsecret.ProcessSecretReadTracker;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Internal cache envelope. Its visibility keys survive replay without entering the tool's response.
 *
 * <p>{@code processSecretReads}: the process-secret content the tool read while producing the payload, so a cache
 * replay can re-scrub with the same reads as the tool exit did (B104 final review H1). {@code null} means the entry
 * predates this field: replay cannot prove the reads and must re-execute instead.</p>
 */
record PriceScopedToolResult(String payload, Set<String> visiblePriceKeys, List<SecretRead> processSecretReads) {

    PriceScopedToolResult(String payload, Set<String> visiblePriceKeys) {
        this(payload, visiblePriceKeys, null);
    }

    /** Flat form of {@link ProcessSecretReadTracker.Read} for the JSON envelope. */
    record SecretRead(String kind, String factoryId, String id, String member) {
        static SecretRead of(ProcessSecretReadTracker.Read read) {
            return new SecretRead(read.kind().name(), read.factoryId(), read.id(), read.member());
        }

        ProcessSecretReadTracker.Read toRead() {
            return new ProcessSecretReadTracker.Read(ProcessSecretReadTracker.Kind.valueOf(kind), factoryId, id, member);
        }
    }

    static List<SecretRead> secretReadsOf(Set<ProcessSecretReadTracker.Read> reads) {
        List<SecretRead> out = new ArrayList<>();
        for (ProcessSecretReadTracker.Read read : reads) out.add(SecretRead.of(read));
        return out;
    }

    /** Replay reads; {@code null} when the entry did not record them. */
    Set<ProcessSecretReadTracker.Read> secretReads() {
        if (processSecretReads == null) return null;
        Set<ProcessSecretReadTracker.Read> reads = new LinkedHashSet<>();
        for (SecretRead read : processSecretReads) reads.add(read.toRead());
        return reads;
    }

    static PriceScopedToolResult read(ObjectMapper mapper, String json) {
        try {
            var node = mapper.readTree(json);
            if (node == null || !node.path("payload").isTextual() || !node.path("visiblePriceKeys").isArray()) return null;
            Set<String> keys = new LinkedHashSet<>();
            for (var key : node.path("visiblePriceKeys")) {
                if (!key.isTextual()) return null;
                keys.add(key.textValue());
            }
            var payload = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(node.path("payload").textValue());
            if (payload == null || !payload.isObject()) return null;
            List<SecretRead> reads = null;
            var readsNode = node.get("processSecretReads");
            if (readsNode != null && readsNode.isArray()) {
                reads = new ArrayList<>();
                for (var read : readsNode) {
                    if (!read.path("kind").isTextual()) return null;
                    reads.add(new SecretRead(read.path("kind").textValue(), textOrNull(read, "factoryId"),
                            textOrNull(read, "id"), textOrNull(read, "member")));
                    ProcessSecretReadTracker.Kind.valueOf(read.path("kind").textValue()); // unknown kind: reject entry
                }
            }
            return new PriceScopedToolResult(node.path("payload").textValue(), keys, reads);
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    private static String textOrNull(com.fasterxml.jackson.databind.JsonNode node, String field) {
        var value = node.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }
}
