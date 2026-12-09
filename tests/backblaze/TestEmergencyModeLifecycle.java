import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.lock.EmergencyModeFileState;
import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;
import com.cluster.util.MiniJson;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;

public class TestEmergencyModeLifecycle {

    public static void main(String[] args) throws IOException {
        System.out.println("================================================================================");
        System.out.println("  [UNIT TEST] Emergency Local Mode Persistent Reservation                       ");
        System.out.println("================================================================================");

        int failures = 0;
        Path tempDir = Paths.get("tests", ".tmp_emergency_lifecycle_test");
        Files.createDirectories(tempDir);

        try {
            // Assertion 1: Fresh directory starts inactive
            EmergencyHosting.clearEmergencyMode(tempDir);
            if (!EmergencyModeFileState.isMarkerActive(tempDir)) {
                System.out.println("  ✓ PASS: Fresh workspace initial state is NOT in Emergency Mode");
            } else {
                System.err.println("  ✗ FAIL: Fresh workspace falsely reported Emergency Mode as active");
                failures++;
            }

            // Assertion 2: Activate Emergency Mode and verify disk state
            EmergencyHosting.activateEmergencyMode(tempDir, "TesterHost", 26, "QUOTA_EXCEEDED", "emergency-lock-1");
            Path flagFile = tempDir.resolve(".emergency_host.json");

            if (Files.exists(flagFile)) {
                System.out.println("  ✓ PASS: .emergency_host.json created on disk");
            } else {
                System.err.println("  ✗ FAIL: .emergency_host.json was not created on disk!");
                failures++;
            }

            String content = Files.readString(flagFile);
            String host = ClusterUtils.extractJsonString(content, "host");
            int gen = ClusterUtils.extractJsonInt(content, "local_generation", -1);
            String lockId = ClusterUtils.extractJsonString(content, "lock_id");

            if ("TesterHost".equals(host) && gen == 26 && "emergency-lock-1".equals(lockId)) {
                System.out.println("  ✓ PASS: Flag payload records host, generation, and persistent cloud lock ID");
            } else {
                System.err.println("  ✗ FAIL: Flag payload contains invalid properties: " + content);
                failures++;
            }

            if (!ClusterUtils.extractJsonString(content, "expires_at").isEmpty()) {
                System.err.println("  ✗ FAIL: Persistent emergency marker must not expire automatically");
                failures++;
            } else {
                System.out.println("  ✓ PASS: Emergency marker has no automatic expiry");
            }
            String resetInstructions = EmergencyHosting.getEmergencyQuotaResetInstructions(tempDir);
            if (resetInstructions.contains("00:00 GMT") && resetInstructions.contains("your local time:")) {
                System.out.println("  ✓ PASS: Emergency instructions show GMT quota reset and its local-time conversion");
            } else {
                System.err.println("  ✗ FAIL: Emergency instructions omitted GMT/local reset time: " + resetInstructions);
                failures++;
            }

            // Assertion 3: Active state verified via isEmergencyModeActive()
            if (EmergencyModeFileState.isMarkerActive(tempDir)) {
                System.out.println("  ✓ PASS: isEmergencyModeActive() evaluates to TRUE when valid flag is present");
            } else {
                System.err.println("  ✗ FAIL: isEmergencyModeActive() returned false with valid flag");
                failures++;
            }

            // Assertion 4: Legacy expiry metadata must not release a persistent reservation
            EmergencyHosting.clearEmergencyMode(tempDir);
            String expiredJson = "{\"host\":\"OldHost\",\"local_generation\":25,\"lock_id\":\"old-lock\",\"expires_at\":\"2020-01-01T00:00:00Z\"}";
            Files.writeString(flagFile, expiredJson);

            boolean expiredActive = EmergencyModeFileState.isMarkerActive(tempDir);
            if (expiredActive) {
                System.out.println("  ✓ PASS: Expired legacy marker remains active until explicitly released");
            } else {
                System.err.println("  ✗ FAIL: Emergency reservation was automatically expired");
                failures++;
            }

            Files.writeString(flagFile, "{\"host\":\"OldHost\",\"local_generation\":25}");
            if (EmergencyModeFileState.isMarkerActive(tempDir)) {
                System.out.println("  ✓ PASS: Legacy marker remains fail-closed pending reservation verification");
            } else {
                System.err.println("  ✗ FAIL: Legacy emergency marker was silently discarded");
                failures++;
            }

            // Assertion 5: Manual clearing
            EmergencyHosting.activateEmergencyMode(tempDir, "TesterHost", 26, "QUOTA_EXCEEDED", "emergency-lock-2");
            EmergencyHosting.clearEmergencyMode(tempDir);
            if (!Files.exists(flagFile) && !EmergencyModeFileState.isMarkerActive(tempDir)) {
                System.out.println("  ✓ PASS: clearEmergencyMode() cleanly deletes the workspace marker");
            } else {
                System.err.println("  ✗ FAIL: clearEmergencyMode() did not clean up properly");
                failures++;
            }

            // String fields containing quotes, slashes, and control characters must remain valid JSON.
            EmergencyHosting.activateEmergencyMode(tempDir, "Tester\"Host", 26, "quota\\limit\n\"reason\"", "emergency-lock-3");
            MiniJson.JsonObject escapedFlag = MiniJson.parseObjectStrict(Files.readString(flagFile));
            if ("Tester\"Host".equals(escapedFlag.getString("host"))
                    && "quota\\limit\n\"reason\"".equals(escapedFlag.getString("reason"))) {
                System.out.println("  ✓ PASS: Emergency marker correctly escapes JSON string values");
            } else {
                System.err.println("  ✗ FAIL: Emergency marker did not preserve escaped string values");
                failures++;
            }

            EmergencyHosting.activateEmergencyMode(tempDir, "  ", 26, "QUOTA_EXCEEDED", "emergency-lock-4");
            MiniJson.JsonObject fallbackHostMarker = MiniJson.parseObjectStrict(Files.readString(flagFile));
            String expectedHost = ClusterUtils.getHostName();
            if (expectedHost == null || expectedHost.trim().isEmpty()) expectedHost = "UnknownHost";
            if (expectedHost.equals(fallbackHostMarker.getString("host"))
                    && EmergencyModeFileState.isMarkerActive(tempDir)) {
                System.out.println("  ✓ PASS: Empty host uses a valid local-host fallback");
            } else {
                System.err.println("  ✗ FAIL: Empty host produced an invalid emergency marker");
                failures++;
            }

            // Assertion 6: Emergency mode refuses normal cluster lock heartbeats
            EmergencyHosting.activateEmergencyMode(tempDir, "TesterHost", 26, "QUOTA_EXCEEDED", "emergency-lock-5");
            CommandResult heartbeat = CloudLockManager.writeCloudHeartbeat(
                    tempDir, "unused-rclone", "unused:bucket/server", "TesterHost");
            if (heartbeat != null && heartbeat.toString().contains("Emergency mode heartbeat write rejected")) {
                System.out.println("  ✓ PASS: Emergency mode refuses normal cluster lock heartbeat writes");
            } else {
                System.err.println("  ✗ FAIL: Emergency mode wrote or allowed a normal cluster lock heartbeat");
                failures++;
            }

        } finally {
            if (Files.exists(tempDir)) {
                Files.walk(tempDir)
                        .sorted(Comparator.reverseOrder())
                        .map(Path::toFile)
                        .forEach(File::delete);
            }
        }

        System.out.println("--------------------------------------------------------------------------------");
        if (failures == 0) {
            System.out.println("[RESULT] ALL EMERGENCY MODE ASSERTIONS PASSED.\n");
            System.exit(0);
        } else {
            System.err.printf("[RESULT] %d ASSERTIONS FAILED.\n\n", failures);
            System.exit(1);
        }
    }
}
