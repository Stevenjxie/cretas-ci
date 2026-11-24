package com.cretas.aims.dto.workflow;

import java.util.Map;

/** A publish check or advisory, with the canvas node and optional port to locate. */
public record WorkflowCompletenessIssue(
        String code,
        String nodeId,
        String portId,
        String messageKey,
        String actionKey,
        Map<String, String> parameters) {
}
