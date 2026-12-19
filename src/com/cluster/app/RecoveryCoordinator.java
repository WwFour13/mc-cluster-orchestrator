package com.cluster.app;

import com.cluster.cloud.lock.CloudLockInspection;
import com.cluster.cloud.lock.CloudLockLease;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.lock.RemoteStopService;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.util.ClusterUtils;
import com.cluster.util.RuntimeLogger;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Coordinates Case A/B/C/D probing and execution for dirty unpushed sessions,
 * emergency reservations, Force-Unlocked sessions, and legacy {@code .lost_host_recovery.json} states
 * across both GUI and headless CLI entry points.
 */
public final class RecoveryCoordinator {

    public enum RecoveryCase {
        NONE,
        VERSION_GATE_BLOCKED,
        CASE_A_OWNED_NORMAL,
        CASE_A_OWNED_EMERGENCY,
        CASE_B_EMERGENCY_PRE_RESET,
        CASE_B_CLOUD_UNREACHABLE_HOLD,
        CASE_C_BLOCKED_FOREIGN_HOST,
        CASE_C_MATCHING_TUPLE,
        CASE_C_STASH_ONLY,
        CASE_D_FAIL_CLOSED
    }

    public record RecoveryProbe(
            RecoveryCase recoveryCase,
            ClusterSessionState.RecoveryInspection localInspection,
            CloudLockInspection cloudLock,
            CloudGenerationResult cloudManifest,
            String summaryMessage
    ) {
        public boolean needsAction() {
            return recoveryCase != RecoveryCase.NONE;
        }
    }

    public record RecoveryActionOutcome(
            boolean success,
            boolean launchShouldContinue,
            boolean shouldSkipWorldPull,
            String message
    ) {}

    private RecoveryCoordinator() {}

    public static RecoveryProbe probe(Path rootDir, String rclone, String b2Target) {
        return probe(rootDir, rclone, b2Target, null);
    }

    public static RecoveryProbe probe(
            Path rootDir,
            String rclone,
            String b2Target,
            CloudGenerationResult preReadManifest
    ) {
        ClusterSessionState.RecoveryInspection local = ClusterSessionState.inspect(rootDir);
        if (!local.requiresRecoveryOrDirtyPrompt()) {
            return new RecoveryProbe(RecoveryCase.NONE, local, null, preReadManifest, "");
        }

        CloudLockInspection lockInsp = CloudLockManager.inspectCloudLock(rootDir, rclone, b2Target);
        CloudGenerationResult manifest = preReadManifest != null
                ? preReadManifest
                : ClusterManifest.checkCloudGeneration(rootDir, rclone, b2Target);

        // Enforce version gate whenever cloud manifest is readable
        if ((manifest.status() == CloudGenerationResult.Status.OK
                || manifest.status() == CloudGenerationResult.Status.FRESH_BUCKET)
                && !ClusterManifest.isVersionCompatible(manifest.minOrchestratorVersion())) {
            return new RecoveryProbe(
                    RecoveryCase.VERSION_GATE_BLOCKED, local, lockInsp, manifest,
                    "Cluster requires orchestrator v" + manifest.minOrchestratorVersion()
                            + " (Local is v" + ClusterUtils.APP_VERSION + "). Update before resolving recovery.");
        }

        ClusterSessionState s = local.session();

        // Corrupt session file itself (when not merely a legacy recovery marker case)
        if (local.sessionCorrupt() && !local.legacyDivergentMarkerPresent()) {
            return new RecoveryProbe(
                    RecoveryCase.CASE_D_FAIL_CLOSED, local, lockInsp, manifest,
                    "Local session metadata is corrupted (" + local.detailMessage()
                            + "). Local world preserved; manual recovery required.");
        }

        if (lockInsp.status() == CloudLockInspection.Status.CORRUPT_OR_INVALID) {
            return new RecoveryProbe(
                    RecoveryCase.CASE_D_FAIL_CLOSED, local, lockInsp, manifest,
                    "Cloud lock payload is invalid or lacks required ownership fields: " + lockInsp.detailMessage());
        }

        // Case B: Cloud unreachable / quota exceeded
        if (lockInsp.status() == CloudLockInspection.Status.TRANSIENT_ERROR) {
            boolean quotaOut = CloudSyncService.isQuotaExceeded(lockInsp.rawResult())
                    || manifest.status() == CloudGenerationResult.Status.QUOTA_EXCEEDED;
            if (quotaOut && s.emergencyMode() && EmergencyHosting.canResumeEmergencyOfflineBeforeReset(rootDir)) {
                return new RecoveryProbe(
                        RecoveryCase.CASE_B_EMERGENCY_PRE_RESET, local, lockInsp, manifest,
                        "Backblaze B2 daily quota is still exhausted. Pre-verified emergency reservation allows resuming offline before quota reset. "
                                + EmergencyHosting.getEmergencyQuotaResetInstructions(rootDir));
            }
            return new RecoveryProbe(
                    RecoveryCase.CASE_B_CLOUD_UNREACHABLE_HOLD, local, lockInsp, manifest,
                    "Cloud ownership cannot be verified right now (" + lockInsp.detailMessage()
                            + "). Your local progress is preserved safely; wait for connectivity or quota reset.");
        }

        // Case A: We hold an active matching cloud lock and were NOT superseded
        boolean notSuperseded = !s.supersededByForceUnlock() && !local.legacyDivergentMarkerPresent();
        if (notSuperseded && !s.activeLockId().isBlank() && lockInsp.isActiveLock()
                && s.activeLockId().equals(lockInsp.lockId())) {
            if (s.emergencyMode()) {
                boolean emergencyMatches = lockInsp.status() == CloudLockInspection.Status.ACTIVE_EMERGENCY
                        && s.emergencyHost().equals(lockInsp.host())
                        && (s.quotaResetAt().isBlank() || s.quotaResetAt().equals(lockInsp.quotaResetAt()));
                if (!emergencyMatches) {
                    return new RecoveryProbe(
                            RecoveryCase.CASE_D_FAIL_CLOSED, local, lockInsp, manifest,
                            "Cloud lock does not match local emergency reservation metadata. Local save preserved.");
                }
                return new RecoveryProbe(
                        RecoveryCase.CASE_A_OWNED_EMERGENCY, local, lockInsp, manifest,
                        "Your persistent emergency reservation is verified in Backblaze B2.");
            }
            if (lockInsp.status() == CloudLockInspection.Status.ACTIVE_NORMAL) {
                if (manifest.status() != CloudGenerationResult.Status.OK
                        && manifest.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
                    boolean quotaOrNet = manifest.status() == CloudGenerationResult.Status.QUOTA_EXCEEDED
                            || manifest.status() == CloudGenerationResult.Status.NETWORK_ERROR
                            || manifest.status() == CloudGenerationResult.Status.TIMEOUT;
                    return new RecoveryProbe(
                            quotaOrNet ? RecoveryCase.CASE_B_CLOUD_UNREACHABLE_HOLD : RecoveryCase.CASE_D_FAIL_CLOSED,
                            local, lockInsp, manifest,
                            "Cloud manifest could not be verified: " + manifest.detailMessage());
                }
                if (s.baseTuple().compareTo(manifest.worldTuple()) < 0) {
                    return new RecoveryProbe(
                            RecoveryCase.CASE_D_FAIL_CLOSED, local, lockInsp, manifest,
                            "Cloud generation (#" + manifest.worldTuple().format()
                                    + ") is ahead of local base (#" + s.baseTuple().format()
                                    + ") despite matching lock ID. Local world preserved for inspection.");
                }
                String ownedMsg = s.unpushedChanges()
                        ? "You have unpushed local changes and still hold the active cloud lock."
                        : "Your previous session pushed its world state, but the active cloud lock is still held.";
                return new RecoveryProbe(
                        RecoveryCase.CASE_A_OWNED_NORMAL, local, lockInsp, manifest, ownedMsg);
            }
        }

        // Case C: Unowned or superseded local save
        if (lockInsp.isActiveLock()) {
            return new RecoveryProbe(
                    RecoveryCase.CASE_C_BLOCKED_FOREIGN_HOST, local, lockInsp, manifest,
                    "Another host ('" + lockInsp.host() + "') currently holds the cloud lock. "
                            + "Your unpushed local save is preserved; wait until they finish or Force Unlock if crashed.");
        }

        // Cloud lock is RELEASED or NOT_FOUND
        if (manifest.status() != CloudGenerationResult.Status.OK
                && manifest.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
            boolean quotaOrNet = manifest.status() == CloudGenerationResult.Status.QUOTA_EXCEEDED
                    || manifest.status() == CloudGenerationResult.Status.NETWORK_ERROR
                    || manifest.status() == CloudGenerationResult.Status.TIMEOUT;
            return new RecoveryProbe(
                    quotaOrNet ? RecoveryCase.CASE_B_CLOUD_UNREACHABLE_HOLD : RecoveryCase.CASE_D_FAIL_CLOSED,
                    local, lockInsp, manifest,
                    "Cloud manifest could not be verified (" + manifest.detailMessage() + "). Local save preserved.");
        }

        ClusterManifest.WorldTuple localTuple = s.baseTuple();
        ClusterManifest.WorldTuple cloudTuple = manifest.worldTuple();

        if (!local.baseTupleReliable()) {
            return new RecoveryProbe(
                    RecoveryCase.CASE_C_STASH_ONLY, local, lockInsp, manifest,
                    "Local recovery metadata lacks a verified base generation (" + local.detailMessage()
                            + "). Stash local world to backups/ and pull cloud Gen #" + cloudTuple.format() + " to continue.");
        }

        int cmp = localTuple.compareTo(cloudTuple);
        if (cmp == 0) {
            return new RecoveryProbe(
                    RecoveryCase.CASE_C_MATCHING_TUPLE, local, lockInsp, manifest,
                    "Local base (#" + localTuple.format() + ") matches cloud (#" + cloudTuple.format()
                            + "), and the cloud lock is free.");
        }
        if (cmp < 0) {
            return new RecoveryProbe(
                    RecoveryCase.CASE_C_STASH_ONLY, local, lockInsp, manifest,
                    "Cloud progressed to Generation #" + cloudTuple.format() + " (your local base is #"
                            + localTuple.format() + "). Local resume is disabled; stash & pull cloud to sync.");
        }

        // Cloud tuple is strictly older than local base -> anomaly, fail closed
        return new RecoveryProbe(
                RecoveryCase.CASE_D_FAIL_CLOSED, local, lockInsp, manifest,
                "Local base (#" + localTuple.format() + ") is unexpectedly ahead of cloud (#"
                        + cloudTuple.format() + "). Failing closed and preserving local world for operator recovery.");
    }

    public static RecoveryActionOutcome executeCaseAPushAndUnlock(
            Path rootDir,
            String rclone,
            String b2Target,
            String localHost,
            int staleMin,
            String bwLimit,
            RecoveryProbe probe,
            Consumer<String> logger
    ) {
        Consumer<String> log = logger != null ? logger : System.out::println;
        ClusterSessionState s = probe.localInspection().session();
        boolean isEmergency = s.emergencyMode();
        String lockId = s.activeLockId();
        String effectiveHost = isEmergency && !s.emergencyHost().isBlank() ? s.emergencyHost() : localHost;

        CloudLockManager.setActiveLockId(lockId);
        CloudLockManager.clearCurrentSession();

        log.accept("[Recovery] Pushing local world state to Backblaze B2...");
        boolean pushed = CloudSyncService.pushToB2(rootDir, rclone, b2Target, effectiveHost, staleMin, bwLimit, true);
        if (!pushed) {
            return new RecoveryActionOutcome(false, false, false,
                    "Push failed or cloud ownership changed. Local world and lock state were preserved.");
        }

        boolean stopCleared = !isEmergency || RemoteStopService.cancelRemoteStop(rootDir, rclone, b2Target);
        boolean released = stopCleared && CloudLockManager.releaseCloudLock(rootDir, rclone, b2Target, lockId, isEmergency);
        if (!released) {
            return new RecoveryActionOutcome(false, false, false,
                    "World pushed, but cloud lock release could not be verified. Retry Push & Unlock or inspect logs.");
        }
        if (!isEmergency) {
            RemoteStopService.cancelRemoteStop(rootDir, rclone, b2Target);
        } else {
            EmergencyHosting.clearEmergencyMode(rootDir);
        }
        ClusterSessionState.clearCloudLockAndEmergencyFields(rootDir);
        int newGen = ClusterManifest.readLocalGeneration(rootDir);
        return new RecoveryActionOutcome(true, false, false,
                "Local world synced cleanly (Generation #" + newGen + ") and cloud lock released.");
    }

    public static RecoveryActionOutcome executeCaseAResumeHosting(
            Path rootDir,
            String rclone,
            String b2Target,
            String localHost,
            int staleMin,
            int heartbeatSec,
            RecoveryProbe probe
    ) {
        ClusterSessionState s = probe.localInspection().session();
        String lockId = s.activeLockId();

        if (probe.recoveryCase() == RecoveryCase.CASE_B_EMERGENCY_PRE_RESET) {
            if (!EmergencyHosting.canResumeEmergencyOfflineBeforeReset(rootDir)) {
                return new RecoveryActionOutcome(false, false, false,
                        "Emergency quota-reset window has elapsed or marker is invalid; fresh cloud verification is required.");
            }
            CloudLockManager.setActiveLockId(lockId);
            CloudLockManager.clearCurrentSession();
            return new RecoveryActionOutcome(true, true, true,
                    "Resuming Emergency Local Mode before quota reset (no cloud reads/writes).");
        }

        if (s.emergencyMode()) {
            if (!EmergencyHosting.verifyEmergencyCloudLock(rootDir, rclone, b2Target)) {
                return new RecoveryActionOutcome(false, false, false,
                        "Persistent emergency cloud reservation could not be verified.");
            }
            return new RecoveryActionOutcome(true, true, true,
                    "Persistent emergency reservation verified; booting directly from local world.");
        }

        CloudLockLease session = new CloudLockLease(lockId, localHost, staleMin, heartbeatSec);
        CloudLockManager.setActiveLockId(lockId);
        CloudLockManager.setCurrentSession(session);
        if (!CloudLockManager.renewHostingLease(rootDir, rclone, b2Target, localHost)) {
            CloudLockManager.clearCurrentSession();
            CloudLockManager.setActiveLockId(null);
            return new RecoveryActionOutcome(false, false, false,
                    "Could not verify and refresh your active cloud lock before resuming.");
        }
        return new RecoveryActionOutcome(true, true, true,
                "Cloud lock ownership verified and refreshed; resuming from unpushed local world.");
    }

    public static RecoveryActionOutcome executeCaseCLocalResume(
            Path rootDir,
            String rclone,
            String b2Target,
            String localHost,
            int staleMin,
            int heartbeatSec,
            RecoveryProbe probe
    ) {
        if (probe.recoveryCase() != RecoveryCase.CASE_C_MATCHING_TUPLE || !probe.localInspection().baseTupleReliable()) {
            return new RecoveryActionOutcome(false, false, false,
                    "Local resume is not permitted because base tuple does not match verified cloud state.");
        }
        ClusterManifest.WorldTuple expectedTuple = probe.localInspection().session().baseTuple();

        // 1. Preserve a recovery copy in backups/ before touching lock/session
        if (!ClusterUtils.isWorldEmpty(rootDir) && ServerKiller.preserveLocalWorldAsRecovery(rootDir) == null) {
            return new RecoveryActionOutcome(false, false, false,
                    "Failed to create recovery backup in backups/; aborting local resume to protect world data.");
        }

        // 2. Acquire fresh fenced cloud lock
        String supersededSessionLockId = probe.localInspection().session().activeLockId();
        if (!CloudLockManager.acquireCloudLock(rootDir, rclone, b2Target, localHost, staleMin, heartbeatSec)) {
            return new RecoveryActionOutcome(false, false, false,
                    "Could not acquire a fresh cloud lock for local resume.");
        }
        String newLockId = CloudLockManager.getActiveLockId();

        // 3. Re-read and verify BOTH the newly acquired lock and exact manifest tuple equality
        CloudLockInspection lockCheck = CloudLockManager.inspectCloudLock(rootDir, rclone, b2Target);
        CloudGenerationResult manifestCheck = ClusterManifest.checkCloudGeneration(rootDir, rclone, b2Target);
        boolean lockValid = lockCheck.status() == CloudLockInspection.Status.ACTIVE_NORMAL
                && Objects.equals(newLockId, lockCheck.lockId())
                && Objects.equals(localHost, lockCheck.host());
        boolean manifestValid = (manifestCheck.status() == CloudGenerationResult.Status.OK
                || manifestCheck.status() == CloudGenerationResult.Status.FRESH_BUCKET)
                && ClusterManifest.isVersionCompatible(manifestCheck.minOrchestratorVersion())
                && expectedTuple.equals(manifestCheck.worldTuple());
        if (!lockValid || !manifestValid) {
            CloudLockManager.releaseFreshlyAcquiredRecoveryLock(rootDir, rclone, b2Target, newLockId, supersededSessionLockId);
            return new RecoveryActionOutcome(false, false, false,
                    "Post-acquisition verification failed or cloud manifest changed (expected #"
                            + expectedTuple.format() + ", observed #"
                            + manifestCheck.worldTuple().format() + "). Retained dirty local state.");
        }

        // 4. Atomically transition .cluster_session & clear legacy .lost_host_recovery.json
        if (!ClusterSessionState.completeLocalResumeRecovery(
                rootDir, newLockId, expectedTuple.generation(), expectedTuple.incrementalGen())) {
            CloudLockManager.releaseFreshlyAcquiredRecoveryLock(rootDir, rclone, b2Target, newLockId, supersededSessionLockId);
            return new RecoveryActionOutcome(false, false, false,
                    "Could not atomically update .cluster_session for local resume.");
        }
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "recovery.local_resume.authorized",
                "tuple=" + expectedTuple.format() + ", newLockId=" + ClusterUtils.shortLockId(newLockId));
        return new RecoveryActionOutcome(true, true, true,
                "Acquired fresh lock (" + ClusterUtils.shortLockId(newLockId)
                        + ") and verified tuple #" + expectedTuple.format() + "; resuming local world.");
    }

    public static RecoveryActionOutcome executeCaseCPushAndUnlock(
            Path rootDir,
            String rclone,
            String b2Target,
            String localHost,
            int staleMin,
            int heartbeatSec,
            String bwLimit,
            RecoveryProbe probe,
            Consumer<String> logger
    ) {
        Consumer<String> log = logger != null ? logger : System.out::println;
        if (probe.recoveryCase() != RecoveryCase.CASE_C_MATCHING_TUPLE || !probe.localInspection().baseTupleReliable()) {
            return new RecoveryActionOutcome(false, false, false,
                    "Direct push is not permitted because local base tuple does not match verified cloud state.");
        }
        RecoveryActionOutcome acquired = executeCaseCLocalResume(
                rootDir, rclone, b2Target, localHost, staleMin, heartbeatSec, probe);
        if (!acquired.success()) {
            return acquired;
        }
        String newLockId = CloudLockManager.getActiveLockId();
        log.accept("[Recovery] Fresh lock acquired (" + ClusterUtils.shortLockId(newLockId)
                + ") and exact tuple verified; pushing local world state to Backblaze B2...");
        boolean pushed = CloudSyncService.pushToB2(rootDir, rclone, b2Target, localHost, staleMin, bwLimit, true);
        if (!pushed) {
            return new RecoveryActionOutcome(false, false, false,
                    "Push failed or cloud ownership changed. Local world and fresh lock ("
                            + ClusterUtils.shortLockId(newLockId)
                            + ") were preserved; retry Push & Unlock once reachable.");
        }
        boolean released = CloudLockManager.releaseCloudLock(rootDir, rclone, b2Target, newLockId, false);
        if (!released) {
            return new RecoveryActionOutcome(false, false, false,
                    "World pushed, but cloud lock release could not be verified. Retry Push & Unlock or inspect logs.");
        }
        RemoteStopService.cancelRemoteStop(rootDir, rclone, b2Target);
        ClusterSessionState.clearCloudLockAndEmergencyFields(rootDir);
        int newGen = ClusterManifest.readLocalGeneration(rootDir);
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "recovery.push_and_unlock.complete",
                "newGeneration=" + newGen + ", lockId=" + ClusterUtils.shortLockId(newLockId));
        return new RecoveryActionOutcome(true, false, false,
                "Local world synced cleanly (Generation #" + newGen + ") and cloud lock released.");
    }

    public static RecoveryActionOutcome executeCaseCStashAndPull(
            Path rootDir,
            String rclone,
            String b2Target,
            String localHost,
            int staleMin,
            int heartbeatSec,
            RecoveryProbe probe
    ) {
        if (probe.recoveryCase() != RecoveryCase.CASE_C_MATCHING_TUPLE
                && probe.recoveryCase() != RecoveryCase.CASE_C_STASH_ONLY) {
            return new RecoveryActionOutcome(false, false, false,
                    "Stash & Pull is not available in current state (" + probe.recoveryCase() + ").");
        }
        String supersededSessionLockId = probe.localInspection().session().activeLockId();
        if (!CloudLockManager.acquireCloudLock(rootDir, rclone, b2Target, localHost, staleMin, heartbeatSec)) {
            return new RecoveryActionOutcome(false, false, false,
                    "Could not acquire cloud lock before stashing and pulling cloud state.");
        }
        String lockId = CloudLockManager.getActiveLockId();
        CloudGenerationResult cm = probe.cloudManifest();
        boolean pulled = CloudSyncService.pullFromB2(
                rootDir, rclone, b2Target, staleMin, true,
                cm.generation(), cm.incrementalGen(), -1.0,
                true, true);
        if (!pulled) {
            CloudLockManager.releaseFreshlyAcquiredRecoveryLock(rootDir, rclone, b2Target, lockId, supersededSessionLockId);
            return new RecoveryActionOutcome(false, false, false,
                    "Cloud pull failed or was blocked. Local world was preserved and lock released.");
        }
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "recovery.stash_and_pull.complete",
                "cloudTuple=" + cm.worldTuple().format() + ", lockId=" + ClusterUtils.shortLockId(lockId));
        return new RecoveryActionOutcome(true, true, true,
                "Local save stashed to backups/ and cloud state (#" + cm.worldTuple().format() + ") pulled cleanly.");
    }
}
