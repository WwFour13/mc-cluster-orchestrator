package com.cluster.cloud.lock;

import java.nio.file.Path;

/** Narrow read-only port for checking whether emergency offline hosting mode is active. */
@FunctionalInterface
public interface EmergencyModeState {
    boolean isEmergencyModeActive(Path rootDir);
}
