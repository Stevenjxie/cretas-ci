package com.cretas.aims.ai.tool;

import java.util.Map;

/** Binds the stable identifiers resolved by a successful preview to its confirmation command. */
public interface PreviewParameterBinder {
    Map<String, Object> bindPreviewParameters(Map<String, Object> parameters, Map<String, Object> currentValues);
}
