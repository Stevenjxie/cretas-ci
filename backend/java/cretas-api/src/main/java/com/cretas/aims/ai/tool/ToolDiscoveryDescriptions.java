package com.cretas.aims.ai.tool;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Discovery descriptions are shared by model tool definitions and vector backfill. */
final class ToolDiscoveryDescriptions {
    private static final Map<String, String> DESCRIPTIONS = load();
    private ToolDiscoveryDescriptions() {}

    static String forTool(ToolExecutor executor) {
        return DESCRIPTIONS.getOrDefault(executor.getToolName(), executor.getDescription());
    }

    private static Map<String, String> load() {
        new com.cretas.aims.ai.tool.gateway.descriptor.ToolDescriptorInventoryLoader().loadDefault();
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setCodePointLimit(1_000_000);
        try (InputStream input = ToolDiscoveryDescriptions.class.getClassLoader()
                .getResourceAsStream("ai/tool/gateway/tool-descriptors.yaml")) {
            if (input == null) throw new IllegalStateException("tool descriptor inventory missing");
            Map<?, ?> root = new Yaml(new SafeConstructor(options)).load(input);
            return ((List<?>) root.get("descriptors")).stream().map(Map.class::cast)
                    .filter(e -> e.containsKey("description"))
                    .collect(Collectors.toUnmodifiableMap(e -> (String) e.get("toolName"), e -> {
                        String description = (String) e.get("description");
                        List<?> examples = (List<?>) e.get("examples");
                        return description + " 例句：" + examples.stream().map(String::valueOf)
                                .collect(Collectors.joining("；"));
                    }));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot load tool descriptions", e);
        }
    }
}
