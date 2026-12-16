package com.cretas.aims.ai.tool.impl.material;

import java.util.Map;

/** Require the service's complete prior snapshot before dispatch can mint a confirmation token. */
final class MaterialWritePreview {
    private MaterialWritePreview() {}

    static Map<String, Object> checked(Map<String, Object> preview) {
        if (!(preview.get("currentValues") instanceof Map<?, ?> current) || current.isEmpty()) {
            throw new IllegalStateException("Material preview requires prior values");
        }
        return preview;
    }
}
