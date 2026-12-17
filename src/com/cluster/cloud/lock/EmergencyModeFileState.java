package com.cluster.cloud.lock;

import com.cluster.cloud.sync.ClusterSessionState;

import java.nio.file.Path;

/**
 * File-backed {@link EmergencyModeState} reader backed by unified {@code .cluster_session}
 * (migrating legacy {@code .emergency_host.json} if present).
 */
public final class EmergencyModeFileState implements EmergencyModeState {

    public static final EmergencyModeFileState INSTANCE = new EmergencyModeFileState();

    public static boolean isMarkerActive(Path rootDir) {
        if (rootDir == null) return false;
        ClusterSessionState.RecoveryInspection inspection = ClusterSessionState.inspect(rootDir);
        return inspection.session().emergencyMode();
    }

    @Override
    public boolean isEmergencyModeActive(Path rootDir) {
        return isMarkerActive(rootDir);
    }
}
