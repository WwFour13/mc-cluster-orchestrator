package com.cluster.cloud.lock;

import com.cluster.util.MiniJson;

import java.nio.file.Files;
import java.nio.file.Path;

/** File-backed EmergencyModeState reader validating the local emergency reservation marker. */
public final class EmergencyModeFileState implements EmergencyModeState {

    public static final EmergencyModeFileState INSTANCE = new EmergencyModeFileState();

    public static boolean isMarkerActive(Path rootDir) {
        if (rootDir == null) return false;
        Path p = rootDir.resolve(".emergency_host.json");
        if (!Files.exists(p)) return false;
        try {
            MiniJson.JsonObject marker = MiniJson.parseObjectStrict(Files.readString(p));
            if (!marker.has("host") || !marker.has("local_generation")
                    || marker.getString("host").trim().isEmpty()) {
                return false;
            }
            marker.getStrictInt("local_generation");
            return true;
        } catch (Exception e) {
            System.err.println("[EMERGENCY MODE] Ignoring invalid workspace marker: " + e.getMessage());
            return false;
        }
    }

    @Override
    public boolean isEmergencyModeActive(Path rootDir) {
        return isMarkerActive(rootDir);
    }
}
