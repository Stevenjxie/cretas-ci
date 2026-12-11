package com.cretas.aims.ai.tool;

import java.util.Map;

/** Supports digital crew write preview and binds resolved identifiers to its confirmation command. */
public interface PreviewParameterBinder {
    Map<String, Object> crewPreviewParametersSchema();

    Map<String, Object> bindPreviewParameters(Map<String, Object> parameters, Map<String, Object> currentValues);
}
