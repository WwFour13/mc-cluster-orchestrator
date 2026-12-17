package com.cluster.cloud.lock;

import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;
import com.cluster.util.MiniJson;
import com.cluster.util.ProcessRunner;
import com.cluster.util.RuntimeLogger;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Manages Emergency Offline Hosting reservations, unified {@code .cluster_session} emergency fields,
 * pre-reset quota-out restarts, quota reset guidance, and verified post-reset final pushes.
 */
public final class EmergencyHosting {

    // Sentinel non-expiring timestamp for persistent emergency reservations.
    public static final String EMERGENCY_LOCK_TIMESTAMP = "9999-12-31T23:59:59Z";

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

        CloudLockInspection existing = CloudLockManager.inspectCloudLock(rootDir, rclone, b2Target);
        if (!existing.isReleasedOrMissing()) {
            if (existing.status() == CloudLockInspection.Status.ACTIVE_EMERGENCY) {
                CloudLockManager.setLastEmergencyReservation(existing.host(), existing.quotaResetAt());
                System.err.println("[EMERGENCY RESERVATION] Another emergency host already holds the persistent reservation.");
                return reportEmergencyLockRefusal(rootDir, "initial_read",
                        "persistent_emergency_reservation host=" + existing.host(), existing.rawResult());
            }
            if (existing.status() == CloudLockInspection.Status.ACTIVE_NORMAL) {
                System.err.printf("[EMERGENCY RESERVATION] Active persistent cloud lock belongs to '%s'; reservation refused.%n",
                        existing.host());
                return reportEmergencyLockRefusal(rootDir, "initial_read",
                        "active_persistent_lock host=" + existing.host(), existing.rawResult());
            }
            System.err.println("[EMERGENCY RESERVATION] Cannot verify cloud lock before claiming reservation: "
                    + existing.detailMessage());
            return reportEmergencyLockRefusal(rootDir, "initial_read",
                    existing.status() == CloudLockInspection.Status.TRANSIENT_ERROR
                            ? "cloud_read_error"
                            : "invalid_payload",
                    existing.rawResult());
        }

        String candidateLockId = UUID.randomUUID().toString();
        Instant quotaResetAt = Instant.now().atZone(ZoneOffset.UTC).toLocalDate()
                .plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        String quotaReset = DateTimeFormatter.ISO_INSTANT.format(quotaResetAt);
        String lockJson = String.format(
                "{\"host\":\"%s\",\"lock_id\":\"%s\",\"released\":false,\"emergency\":true,\"quota_reset_at\":\"%s\",\"timestamp\":\"%s\"}",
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
            if (resetAtStr != null && !resetAtStr.isBlank()) {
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
        String quotaResetIso = DateTimeFormatter.ISO_INSTANT.format(quotaResetAt);
        boolean saved = ClusterSessionState.activateEmergencyReservation(
                rootDir, emergencyHost, localGen, lockId, quotaResetIso);
        if (!saved) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "emergency.mode.activate.failed",
                    "reason=session_write_failed");
            return false;
        }
        CloudLockManager.setActiveLockId(lockId);
        CloudLockManager.clearCurrentSession();
        RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.mode.activated",
                "host=" + RuntimeLogger.sanitizeRuntimeLogValue(emergencyHost)
                        + ", localGeneration=" + localGen
                        + ", lockId=" + ClusterUtils.shortLockId(lockId)
                        + ", quotaResetAt=" + quotaResetIso
                        + ", reason=" + RuntimeLogger.sanitizeRuntimeLogValue(reason != null ? reason : "QUOTA_EXCEEDED"));
        System.out.println("[EMERGENCY MODE] Activated with a persistent cloud reservation. It remains until a verified final push and release.");
        return true;
    }

    /**
     * Narrow quota-out restart exception: returns {@code true} only when the local {@code .cluster_session}
     * holds an intact, non-superseded emergency reservation with a non-empty lock ID, host, and a
     * {@code quota_reset_at} timestamp strictly in the future.
     */
    public static boolean canResumeEmergencyOfflineBeforeReset(Path rootDir) {
        if (rootDir == null) return false;
        ClusterSessionState.RecoveryInspection inspection = ClusterSessionState.inspect(rootDir);
        if (inspection.sessionCorrupt() || inspection.legacyDivergentMarkerPresent()) {
            return false;
        }
        ClusterSessionState s = inspection.session();
        if (!s.emergencyMode() || s.supersededByForceUnlock()) {
            return false;
        }
        if (s.activeLockId().isBlank() || s.emergencyHost().isBlank() || s.quotaResetAt().isBlank()) {
            return false;
        }
        try {
            Instant resetAt = Instant.parse(s.quotaResetAt());
            return Instant.now().isBefore(resetAt);
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean verifyEmergencyCloudLock(Path rootDir, String rclone, String b2Target) {
        if (!EmergencyModeFileState.isMarkerActive(rootDir)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                    "verified=false, reason=no_local_emergency_marker");
            return false;
        }
        ClusterSessionState.RecoveryInspection inspection = ClusterSessionState.inspect(rootDir);
        if (inspection.sessionCorrupt()) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                    "verified=false, reason=corrupt_session");
            return false;
        }
        ClusterSessionState session = inspection.session();
        if (session.supersededByForceUnlock()) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                    "verified=false, reason=superseded_by_force_unlock");
            return false;
        }
        String markerLockId = session.activeLockId();
        String markerHost = session.emergencyHost();
        String markerResetAt = session.quotaResetAt();
        if (markerLockId.isBlank() || markerHost.isBlank()) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                    "verified=false, reason=missing_marker_lock_id_or_host");
            System.err.println("[EMERGENCY RESERVATION] Local emergency session lacks the reservation lock ID or host.");
            return false;
        }

        CloudLockInspection cloudInsp = CloudLockManager.inspectCloudLock(rootDir, rclone, b2Target);
        if (cloudInsp.status() != CloudLockInspection.Status.ACTIVE_EMERGENCY) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                    "verified=false, reason=" + cloudInsp.status()
                            + ", markerHost=" + RuntimeLogger.sanitizeRuntimeLogValue(markerHost)
                            + ", markerLockId=" + ClusterUtils.shortLockId(markerLockId));
            System.err.println("[EMERGENCY RESERVATION] Persistent cloud reservation could not be verified: "
                    + cloudInsp.detailMessage());
            return false;
        }

        boolean idMatches = markerLockId.equals(cloudInsp.lockId());
        boolean hostMatches = markerHost.equals(cloudInsp.host());
        boolean resetMatches = markerResetAt.isBlank() || markerResetAt.equals(cloudInsp.quotaResetAt());
        if (!idMatches || !hostMatches || !resetMatches) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                    "verified=false, reason=cloud_reservation_mismatch"
                            + ", markerHost=" + RuntimeLogger.sanitizeRuntimeLogValue(markerHost)
                            + ", cloudHost=" + RuntimeLogger.sanitizeRuntimeLogValue(cloudInsp.host())
                            + ", markerLockId=" + ClusterUtils.shortLockId(markerLockId)
                            + ", cloudLockId=" + ClusterUtils.shortLockId(cloudInsp.lockId()));
            System.err.println("[EMERGENCY RESERVATION] Cloud reservation does not match this host's local session.");
            return false;
        }

        CloudLockManager.setActiveLockId(markerLockId);
        CloudLockManager.clearCurrentSession();
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "emergency.lock.verify",
                "verified=true, host=" + RuntimeLogger.sanitizeRuntimeLogValue(markerHost)
                        + ", lockId=" + ClusterUtils.shortLockId(markerLockId));
        return true;
    }

    public static boolean isEmergencyCloudReservationReachable(Path rootDir, String rclone, String b2Target) {
        if (!EmergencyModeFileState.isMarkerActive(rootDir)) return false;
        ClusterSessionState.RecoveryInspection inspection = ClusterSessionState.inspect(rootDir);
        if (inspection.sessionCorrupt() || inspection.session().supersededByForceUnlock()) {
            return false;
        }
        ClusterSessionState session = inspection.session();
        if (session.activeLockId().isBlank() || session.emergencyHost().isBlank()) {
            return false;
        }
        CloudLockInspection cloudInsp = CloudLockManager.inspectCloudLock(rootDir, rclone, b2Target);
        if (cloudInsp.status() != CloudLockInspection.Status.ACTIVE_EMERGENCY) {
            return false;
        }
        return session.activeLockId().equals(cloudInsp.lockId())
                && session.emergencyHost().equals(cloudInsp.host())
                && (session.quotaResetAt().isBlank() || session.quotaResetAt().equals(cloudInsp.quotaResetAt()));
    }

    public static String getEmergencyQuotaResetInstructions(Path rootDir) {
        Instant resetAt = null;
        if (rootDir != null) {
            ClusterSessionState.RecoveryInspection inspection = ClusterSessionState.inspect(rootDir);
            String resetAtStr = inspection.session().quotaResetAt();
            if (!resetAtStr.isBlank()) {
                try {
                    resetAt = Instant.parse(resetAtStr);
                } catch (Exception e) {
                    System.err.println("[EMERGENCY MODE] Could not read recorded quota reset time: " + e.getMessage());
                }
            }
            String cachedReset = CloudLockManager.getLastEmergencyReservationResetAt();
            if (resetAt == null && cachedReset != null && !cachedReset.isBlank()) {
                try {
                    resetAt = Instant.parse(cachedReset);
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
        boolean wasActive = EmergencyModeFileState.isMarkerActive(rootDir);
        boolean cleared = ClusterSessionState.clearEmergencyFieldsOnly(rootDir);
        if (wasActive && cleared) {
            RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "emergency.mode.cleared", "marker=.cluster_session");
        }
        return cleared;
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
        ClusterSessionState session = ClusterSessionState.inspect(rootDir).session();
        String effectiveHost = (host != null && !host.isBlank()) ? host : session.emergencyHost();
        if (effectiveHost == null || effectiveHost.isBlank()) {
            effectiveHost = ClusterUtils.getHostName();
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
        if (!CloudSyncService.pushToB2(rootDir, rclone, b2Target, effectiveHost, staleMin, bwLimit, true)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "emergency.final_push.result",
                    "success=false, reason=cloud_push_failed");
            logger.accept("[EMERGENCY PUSH] Final upload did not complete; local world and reservation were retained.");
            return false;
        }

        try {
            java.nio.file.Files.deleteIfExists(rootDir.resolve(".server_active.lock"));
        } catch (Exception e) {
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
            logger.accept("[EMERGENCY PUSH] Cloud release succeeded, but local emergency fields could not be cleared.");
            return false;
        }

        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "emergency.final_push.result",
                "success=true, newGeneration=" + ClusterManifest.readLocalGeneration(rootDir));
        logger.accept("[SUCCESS] Emergency world pushed, cloud reservation released, and local emergency state cleared.");
        return true;
    }
}
