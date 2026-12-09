package com.cluster.cloud.lock;

import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;
import com.cluster.util.MiniJson;
import com.cluster.util.ProcessRunner;
import com.cluster.util.RuntimeLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Manages Emergency Offline Hosting reservations, local owner markers ({@code .emergency_host.json}),
 * quota reset guidance, and verified post-reset final pushes.
 */
public final class EmergencyHosting {

    // Older clients ignore the emergency flag and rely only on lease age.
    private static final String EMERGENCY_LOCK_TIMESTAMP = "9999-12-31T23:59:59Z";

    private EmergencyHosting() {}

    private static String reportEmergencyLockRefusal(Path rootDir, String phase, String reason, CommandResult result) {
        CloudLockManager.reportLockPhaseFailure(rootDir, "WARN", "lock.emergency.refused.detail", phase, reason, result);
        return null;
    }

    public static String acquireEmergencyCloudLock(Path rootDir, String rclone, String b2Target,
                                                   String host, int staleMin) {
        CloudLockManager.setLastEmergencyReservation(null, null);
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.emergency.begin",
                "host=" + RuntimeLogger.sanitizeRuntimeLogValue(host) + ", staleTimeoutMinutes=" + staleMin);
        CommandResult catRes = CloudLockManager.readCloudLock(rootDir, rclone, b2Target);
        if (catRes.exitCode() == 0) {
            String out = catRes.stdout() != null ? catRes.stdout().trim() : "";
            MiniJson.JsonObject obj;
            try {
                obj = MiniJson.parseObjectStrict(out);
                if (!obj.has("released") || !obj.has("host") || !obj.has("timestamp")) {
                    throw new IllegalArgumentException("Cloud lock is missing mandatory fields.");
                }
                boolean released = obj.getStrictBoolean("released");
                if (!released) {
                    if (obj.has("emergency") && obj.getStrictBoolean("emergency")) {
                        String existingHost = obj.getString("host");
                        CloudLockManager.setLastEmergencyReservation(existingHost, obj.getString("quota_reset_at"));
                        System.err.println("[EMERGENCY RESERVATION] Another emergency host already holds the persistent reservation.");
                        return reportEmergencyLockRefusal(rootDir, "initial_read",
                                "persistent_emergency_reservation host=" + existingHost, catRes);
                    }
                    String activeHost = obj.getString("host");
                    if (activeHost == null || activeHost.trim().isEmpty()) {
                        System.err.println("[EMERGENCY RESERVATION] Existing cloud lock has no identifiable host.");
                        return reportEmergencyLockRefusal(rootDir, "initial_read", "missing_active_host", catRes);
                    }
                    Instant lockTime = Instant.parse(obj.getString("timestamp"));
                    long elapsedMinutes = Duration.between(lockTime, Instant.now()).toMinutes();
                    if (elapsedMinutes < staleMin) {
                        System.err.printf("[EMERGENCY RESERVATION] Active cloud lock belongs to '%s'; reservation refused.%n",
                                activeHost);
                        return reportEmergencyLockRefusal(rootDir, "initial_read",
                                "active_lease host=" + activeHost + " elapsedMinutes=" + elapsedMinutes, catRes);
                    }
                }
            } catch (Exception e) {
                System.err.println("[EMERGENCY RESERVATION] Cannot safely inspect existing cloud lock: " + e.getMessage());
                return reportEmergencyLockRefusal(rootDir, "initial_read",
                        "invalid_payload:" + e.getClass().getSimpleName(), catRes);
            }
        } else if (!CloudLockManager.isExplicitNotFound(catRes)) {
            System.err.println("[EMERGENCY RESERVATION] Cannot verify cloud lock before claiming reservation: "
                    + (catRes.stderr() != null && !catRes.stderr().isEmpty() ? catRes.stderr() : "Exit code " + catRes.exitCode()));
            return reportEmergencyLockRefusal(rootDir, "initial_read", "cloud_read_error", catRes);
        }

        String candidateLockId = UUID.randomUUID().toString();
        Instant quotaResetAt = Instant.now().atZone(ZoneOffset.UTC).toLocalDate()
                .plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        String quotaReset = DateTimeFormatter.ISO_INSTANT.format(quotaResetAt);
        String lockJson = String.format("{\"host\":\"%s\",\"lock_id\":\"%s\",\"released\":false,\"emergency\":true,\"quota_reset_at\":\"%s\",\"timestamp\":\"%s\"}",
                ClusterUtils.escapeJsonString(host), candidateLockId, quotaReset, EMERGENCY_LOCK_TIMESTAMP);
        CommandResult writeRes = ProcessRunner.runCommandWithInput(15, lockJson, rootDir, rclone, "rcat",
                b2Target + "/cluster.lock", "--s3-no-head", "--s3-no-head-object");
        if (writeRes.exitCode() != 0) {
            System.err.println("[EMERGENCY RESERVATION] Could not write persistent cloud reservation: " + writeRes.stderr());
            return reportEmergencyLockRefusal(rootDir, "candidate_write", "cloud_write_error", writeRes);
        }
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.emergency.candidate.published",
                "host=" + RuntimeLogger.sanitizeRuntimeLogValue(host)
                        + ", lockId=" + ClusterUtils.shortLockId(candidateLockId)
                        + ", quotaResetAt=" + quotaReset);

        try {
            Thread.sleep(2500 + (int) (Math.random() * 1000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("[EMERGENCY RESERVATION] Interrupted before reservation verification.");
            return reportEmergencyLockRefusal(rootDir, "quiescence", "interrupted", null);
        }

        CommandResult verifyRes = CloudLockManager.readCloudLock(rootDir, rclone, b2Target);
        if (verifyRes.exitCode() != 0 || verifyRes.stdout() == null || verifyRes.stdout().trim().isEmpty()) {
            System.err.println("[EMERGENCY RESERVATION] Reservation write could not be verified; emergency hosting is blocked.");
            return reportEmergencyLockRefusal(rootDir, "readback", "verification_read_failed", verifyRes);
        }
        try {
            MiniJson.JsonObject verified = MiniJson.parseObjectStrict(verifyRes.stdout());
            if (!verified.has("host") || !verified.has("lock_id") || !verified.has("released")
                    || !verified.has("emergency") || !verified.has("quota_reset_at") || !verified.has("timestamp")
                    || verified.getStrictBoolean("released")
                    || !verified.getStrictBoolean("emergency")
                    || !candidateLockId.equals(verified.getString("lock_id"))
                    || !host.equals(verified.getString("host"))
                    || !quotaReset.equals(verified.getString("quota_reset_at"))
                    || !EMERGENCY_LOCK_TIMESTAMP.equals(verified.getString("timestamp"))) {
                System.err.println("[EMERGENCY RESERVATION] Read-back did not confirm ownership; emergency hosting is blocked.");
                return reportEmergencyLockRefusal(rootDir, "readback", "ownership_mismatch", verifyRes);
            }
        } catch (Exception e) {
            System.err.println("[EMERGENCY RESERVATION] Read-back was malformed; emergency hosting is blocked: " + e.getMessage());
            return reportEmergencyLockRefusal(rootDir, "readback",
                    "malformed_json:" + e.getClass().getSimpleName(), verifyRes);
        }

        CloudLockManager.setActiveLockId(candidateLockId);
        CloudLockManager.clearCurrentSession();
        CloudLockManager.setLastEmergencyReservation(host, quotaReset);
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.emergency.verified",
                "host=" + RuntimeLogger.sanitizeRuntimeLogValue(host)
                        + ", lockId=" + ClusterUtils.shortLockId(candidateLockId)
                        + ", quotaResetAt=" + quotaReset);
        System.out.println("[EMERGENCY RESERVATION] Persistent cloud lock verified for " + host + ".");
        return candidateLockId;
    }

    public static boolean activateEmergencyMode(Path rootDir, String host, int localGen, String reason, String lockId) {
        if (rootDir == null || lockId == null || lockId.trim().isEmpty()) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "emergency.mode.activate.failed",
                    "reason=missing_workspace_or_lock_id");
            System.err.println("[EMERGENCY MODE] Cannot activate without a workspace and verified cloud reservation.");
            return false;
        }
        Instant now = Instant.now();
        Instant quotaResetAt = null;
        try {
            String resetAtStr = CloudLockManager.getLastEmergencyReservationResetAt();
            if (resetAtStr != null) {
                quotaResetAt = Instant.parse(resetAtStr);
            }
        } catch (Exception ignored) {}
        if (quotaResetAt == null) {
            quotaResetAt = now.atZone(ZoneOffset.UTC).toLocalDate()
                    .plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        }
        String emergencyHost = host != null && !host.trim().isEmpty() ? host.trim() : ClusterUtils.getHostName();
        if (emergencyHost == null || emergencyHost.trim().isEmpty()) {
            emergencyHost = "UnknownHost";
        }
        String json = String.format("{\"host\":\"%s\",\"local_generation\":%d,\"lock_id\":\"%s\",\"activated_at\":\"%s\",\"quota_reset_at\":\"%s\",\"reason\":\"%s\"}",
                ClusterUtils.escapeJsonString(emergencyHost), localGen, ClusterUtils.escapeJsonString(lockId),
                DateTimeFormatter.ISO_INSTANT.format(now), DateTimeFormatter.ISO_INSTANT.format(quotaResetAt),
                ClusterUtils.escapeJsonString(reason != null ? reason : "QUOTA_EXCEEDED"));
        try {
            Files.createDirectories(rootDir);
            Files.writeString(rootDir.resolve(".emergency_host.json"), json);
            CloudLockManager.setActiveLockId(lockId);
            CloudLockManager.clearCurrentSession();
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.mode.activated",
                    "host=" + RuntimeLogger.sanitizeRuntimeLogValue(emergencyHost)
                            + ", localGeneration=" + localGen
                            + ", lockId=" + ClusterUtils.shortLockId(lockId)
                            + ", quotaResetAt=" + DateTimeFormatter.ISO_INSTANT.format(quotaResetAt)
                            + ", reason=" + RuntimeLogger.sanitizeRuntimeLogValue(reason != null ? reason : "QUOTA_EXCEEDED"));
            System.out.println("[EMERGENCY MODE] Activated with a persistent cloud reservation. It remains until a verified final push and release.");
            return true;
        } catch (IOException e) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "emergency.mode.activate.failed",
                    "reason=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            System.err.println("[WARN] Failed to write .emergency_host.json: " + e.getMessage());
            return false;
        }
    }

    public static boolean verifyEmergencyCloudLock(Path rootDir, String rclone, String b2Target) {
        if (!EmergencyModeFileState.isMarkerActive(rootDir)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                    "verified=false, reason=no_local_emergency_marker");
            return false;
        }
        try {
            MiniJson.JsonObject marker = MiniJson.parseObjectStrict(Files.readString(rootDir.resolve(".emergency_host.json")));
            if (!marker.has("lock_id") || marker.getString("lock_id").trim().isEmpty()) {
                RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                        "verified=false, reason=missing_marker_lock_id");
                System.err.println("[EMERGENCY RESERVATION] Local marker lacks the reservation lock ID.");
                return false;
            }
            String markerHost = marker.getString("host");
            String markerLockId = marker.getString("lock_id");
            CommandResult lockRes = CloudLockManager.readCloudLock(rootDir, rclone, b2Target);
            if (lockRes.exitCode() != 0 || lockRes.stdout() == null || lockRes.stdout().trim().isEmpty()) {
                RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                        "verified=false, reason=cloud_read_failed, exitCode=" + lockRes.exitCode()
                                + ", markerHost=" + RuntimeLogger.sanitizeRuntimeLogValue(markerHost)
                                + ", markerLockId=" + ClusterUtils.shortLockId(markerLockId));
                System.err.println("[EMERGENCY RESERVATION] Could not read back the persistent cloud lock.");
                return false;
            }
            MiniJson.JsonObject cloudLock = MiniJson.parseObjectStrict(lockRes.stdout());
            if (!cloudLock.has("lock_id") || !cloudLock.has("host") || !cloudLock.has("released")
                    || !cloudLock.has("emergency") || !cloudLock.has("quota_reset_at")
                    || cloudLock.getStrictBoolean("released")
                    || !cloudLock.getStrictBoolean("emergency")
                    || !markerLockId.equals(cloudLock.getString("lock_id"))
                    || !markerHost.equals(cloudLock.getString("host"))
                    || !marker.getString("quota_reset_at").equals(cloudLock.getString("quota_reset_at"))) {
                RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                        "verified=false, reason=cloud_reservation_mismatch"
                                + ", markerHost=" + RuntimeLogger.sanitizeRuntimeLogValue(markerHost)
                                + ", cloudHost=" + RuntimeLogger.sanitizeRuntimeLogValue(cloudLock.getString("host"))
                                + ", markerLockId=" + ClusterUtils.shortLockId(markerLockId)
                                + ", cloudLockId=" + ClusterUtils.shortLockId(cloudLock.getString("lock_id")));
                System.err.println("[EMERGENCY RESERVATION] Cloud reservation does not match this host's local marker.");
                return false;
            }
            CloudLockManager.setActiveLockId(markerLockId);
            CloudLockManager.clearCurrentSession();
            RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "emergency.lock.verify",
                    "verified=true, host=" + RuntimeLogger.sanitizeRuntimeLogValue(markerHost)
                            + ", lockId=" + ClusterUtils.shortLockId(markerLockId));
            return true;
        } catch (Exception e) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "emergency.lock.verify",
                    "verified=false, reason=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            System.err.println("[EMERGENCY RESERVATION] Could not verify persistent cloud lock: " + e.getMessage());
            return false;
        }
    }

    public static boolean isEmergencyCloudReservationReachable(Path rootDir, String rclone, String b2Target) {
        if (!EmergencyModeFileState.isMarkerActive(rootDir)) return false;
        try {
            MiniJson.JsonObject marker = MiniJson.parseObjectStrict(
                    Files.readString(rootDir.resolve(".emergency_host.json")));
            CommandResult lockRes = CloudLockManager.readCloudLock(rootDir, rclone, b2Target);
            if (lockRes.exitCode() != 0 || lockRes.stdout() == null || lockRes.stdout().isBlank()) {
                return false;
            }
            MiniJson.JsonObject cloudLock = MiniJson.parseObjectStrict(lockRes.stdout());
            return marker.has("lock_id") && marker.has("host") && marker.has("quota_reset_at")
                    && cloudLock.has("lock_id") && cloudLock.has("host") && cloudLock.has("released")
                    && cloudLock.has("emergency") && cloudLock.has("quota_reset_at")
                    && !cloudLock.getStrictBoolean("released")
                    && cloudLock.getStrictBoolean("emergency")
                    && marker.getString("lock_id").equals(cloudLock.getString("lock_id"))
                    && marker.getString("host").equals(cloudLock.getString("host"))
                    && marker.getString("quota_reset_at").equals(cloudLock.getString("quota_reset_at"));
        } catch (Exception e) {
            return false;
        }
    }

    public static String getEmergencyQuotaResetInstructions(Path rootDir) {
        Instant resetAt = null;
        if (rootDir != null) {
            Path markerPath = rootDir.resolve(".emergency_host.json");
            if (Files.exists(markerPath)) {
                try {
                    MiniJson.JsonObject marker = MiniJson.parseObjectStrict(Files.readString(markerPath));
                    if (marker.has("quota_reset_at")) {
                        resetAt = Instant.parse(marker.getString("quota_reset_at"));
                    }
                } catch (Exception e) {
                    System.err.println("[EMERGENCY MODE] Could not read recorded quota reset time: " + e.getMessage());
                }
            }
            String resetAtStr = CloudLockManager.getLastEmergencyReservationResetAt();
            if (resetAt == null && resetAtStr != null) {
                try {
                    resetAt = Instant.parse(resetAtStr);
                } catch (Exception ignored) {}
            }
        }
        if (resetAt == null) {
            resetAt = Instant.now().atZone(ZoneOffset.UTC).toLocalDate()
                    .plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        }

        String gmtDate = DateTimeFormatter.ofPattern("EEEE, MMMM d, uuuu", Locale.UK)
                .withZone(ZoneOffset.UTC).format(resetAt);
        String localDateTime = DateTimeFormatter.ofPattern("EEEE, MMMM d 'at' h:mm a z", Locale.getDefault())
                .withZone(ZoneId.systemDefault()).format(resetAt);
        if (Instant.now().isBefore(resetAt)) {
            return "The quota resets at 00:00 GMT on " + gmtDate + " (your local time: " + localDateTime + ").";
        }
        return "The 00:00 GMT quota reset on " + gmtDate + " (your local time: " + localDateTime + ") has passed; retry the final push now.";
    }

    public static boolean clearEmergencyMode(Path rootDir) {
        if (rootDir == null) return false;
        Path markerPath = rootDir.resolve(".emergency_host.json");
        boolean existed = Files.exists(markerPath);
        try {
            Files.deleteIfExists(markerPath);
            boolean cleared = !Files.exists(markerPath);
            if (existed && cleared) {
                RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "emergency.mode.cleared", "marker=.emergency_host.json");
            }
            return cleared;
        } catch (IOException e) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "emergency.mode.clear.failed",
                    "reason=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            System.err.println("[EMERGENCY MODE] Could not remove the local emergency marker: " + e.getMessage());
        }
        return false;
    }

    public static boolean retryEmergencyFinalPush(Path rootDir, String rclone, String b2Target,
                                                  String host, int staleMin, String bwLimit,
                                                  Consumer<String> progress) {
        Consumer<String> logger = progress != null ? progress : message -> {};
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "emergency.final_push.begin",
                "host=" + RuntimeLogger.sanitizeRuntimeLogValue(host)
                        + ", localGeneration=" + ClusterManifest.readLocalGeneration(rootDir));
        if (!EmergencyModeFileState.isMarkerActive(rootDir)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.final_push.result",
                    "success=false, reason=no_local_emergency_marker");
            logger.accept("[EMERGENCY PUSH] No local emergency reservation is active.");
            return false;
        }
        logger.accept("[EMERGENCY PUSH] Verifying ownership of the persistent Backblaze B2 reservation...");
        if (!verifyEmergencyCloudLock(rootDir, rclone, b2Target)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.final_push.result",
                    "success=false, reason=reservation_verification_failed");
            logger.accept("[EMERGENCY PUSH] Reservation verification failed; local world and reservation were retained.");
            return false;
        }

        String lockId = CloudLockManager.getActiveLockId();
        logger.accept("[EMERGENCY PUSH] Uploading and verifying the final world snapshot...");
        if (!CloudSyncService.pushToB2(rootDir, rclone, b2Target, host, staleMin, bwLimit, true)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "emergency.final_push.result",
                    "success=false, reason=cloud_push_failed");
            logger.accept("[EMERGENCY PUSH] Final upload did not complete; local world and reservation were retained.");
            return false;
        }

        try {
            Files.deleteIfExists(rootDir.resolve(".server_active.lock"));
        } catch (IOException e) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "emergency.final_push.result",
                    "success=false, reason=local_lock_delete_failed");
            logger.accept("[EMERGENCY PUSH] Could not clear the local server lock: " + e.getMessage());
            return false;
        }
        if (!RemoteStopService.cancelRemoteStop(rootDir, rclone, b2Target)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "emergency.final_push.result",
                    "success=false, reason=remote_stop_cleanup_failed");
            logger.accept("[EMERGENCY PUSH] Could not clear the cloud stop signal; reservation was retained.");
            return false;
        }
        logger.accept("[EMERGENCY PUSH] Final world verified. Releasing the persistent cloud reservation...");
        if (!CloudLockManager.releaseCloudLock(rootDir, rclone, b2Target, lockId, true)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "emergency.final_push.result",
                    "success=false, reason=cloud_release_failed");
            logger.accept("[EMERGENCY PUSH] Cloud release was not verified; the emergency marker was retained.");
            return false;
        }
        if (!clearEmergencyMode(rootDir)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "emergency.final_push.result",
                    "success=false, reason=clear_emergency_marker_failed");
            logger.accept("[EMERGENCY PUSH] Cloud release succeeded, but the local emergency marker could not be removed.");
            return false;
        }

        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "emergency.final_push.result",
                "success=true, newGeneration=" + ClusterManifest.readLocalGeneration(rootDir));
        logger.accept("[SUCCESS] Emergency world pushed, cloud reservation released, and local emergency artifacts cleared.");
        return true;
    }
}
