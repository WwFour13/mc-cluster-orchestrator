package com.cluster.cloud.sync;

import java.util.List;

/**
 * Result of inspecting the workspace directory layout against {@code rclone-filter.txt} rules.
 */
public record WorldStructureValidationResult(
        boolean valid,
        List<String> issues,
        String detailedMessage
) {}
