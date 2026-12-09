package com.cretas.aims.service.execution;

import org.springframework.stereotype.Component;
import java.util.Arrays;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

/** Server-owned candidate groups; a group never changes an intent's persisted tool binding. */
@Component
public class IntentToolGroups {
    private final Map<String, Set<String>> groups;
    private final String uploadOnlyTool;
    public IntentToolGroups() {
        Properties source = new Properties();
        try (var in = getClass().getClassLoader().getResourceAsStream("ai/intent-tool-groups.properties")) {
            if (in == null) throw new IllegalStateException("intent tool groups missing");
            source.load(in);
        } catch (java.io.IOException e) { throw new IllegalStateException("cannot load intent tool groups", e); }
        uploadOnlyTool = source.getProperty("upload-only");
        if (uploadOnlyTool == null || uploadOnlyTool.isBlank()) throw new IllegalStateException("upload-only tool missing");
        source.remove("upload-only");
        groups = source.stringPropertyNames().stream().collect(Collectors.toUnmodifiableMap(k -> k,
                k -> Arrays.stream(source.getProperty(k).split(",")).map(String::trim)
                        .filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet())));
        if (groups.values().stream().anyMatch(s -> s.size() < 2))
            throw new IllegalStateException("each intent tool group must have at least two tools");
    }
    public Set<String> candidates(String intentCode) { return groups.get(intentCode); }
    public String uploadOnlyTool() { return uploadOnlyTool; }
}
