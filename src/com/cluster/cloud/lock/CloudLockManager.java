package com.cluster.cloud.lock;

import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;
import com.cluster.util.FailStopHandler;
import com.cluster.util.MiniJson;
import com.cluster.util.ProcessRunner;
import com.cluster.util.RuntimeLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Manages persistent cloud-lock acquisition, liveness verification (with transient-outage tolerance
 * for already-running hosts), guarded Force Unlock preflight/revalidation, tombstones, and maintenance locking.
 */
public final class CloudLockManager {

    public enum OwnershipVerification {
        VERIFIED,
        UNVERIFIED_TRANSIENT,
        DEFINITIVE_LOSS
    }

    public record ForceUnlockPreflight(
            Status status,
            String detailMessage,
            CloudLockInspection lockInspection,
            CloudGenerationResult manifestResult
    ) {
        public enum Status {
            READY,
            ALREADY_FREE,
            BLOCKED
        }
    }

    public record ForceUnlockExecutionResult(
            boolean unlocked,
            boolean alreadyFree,
            boolean revalidationChanged,
            String detailMessage,
            ForceUnlockPreflight refreshedPreflight
    ) {}

    @FunctionalInterface
    public interface MaintenanceTask<T> {
        T execute(MaintenanceContext context) throws Exception;
    }

    public static final class MaintenanceContext {
        private final AtomicBoolean leaseLostFlag;

        private MaintenanceContext(AtomicBoolean leaseLostFlag) {
            this.leaseLostFlag = leaseLostFlag;
        }

        public boolean isLeaseActive() {
            CloudLockLease session = currentSession;
            return !leaseLostFlag.get()
                    && session != null
                    && session.getState() == LeaseState.ACTIVE;
        }
    }

    public record MaintenanceResult<T>(boolean lockAcquired, boolean lockReleased, T value) {}

    private static volatile CloudLockLease currentSession = null;
    private static volatile String activeLockId = null;
    private static volatile String lastEmergencyReservationHost = null;
    private static volatile String lastEmergencyReservationResetAt = null;
    private static final Object heartbeatExecutionLock = new Object();

    private static volatile FailStopHandler failStopHandler = null;
    private static volatile Predicate<Path> divergentMarkerChecker = null;
    private static volatile EmergencyModeState emergencyModeState = EmergencyModeFileState.INSTANCE;
    private static final ThreadLocal<Boolean> maintenanceTaskContext = ThreadLocal.withInitial(() -> false);

    private CloudLockManager() {}

    public static void registerFailStopHandler(FailStopHandler handler) {
        failStopHandler = handler;
    }

    public static void registerDivergentMarkerChecker(Predicate<Path> checker) {
        divergentMarkerChecker = checker;
    }

    public static void setEmergencyModeState(EmergencyModeState state) {
        emergencyModeState = state != null ? state : EmergencyModeFileState.INSTANCE;
    }

    public static void triggerFailStop(Path rootDir, String reason) {
        if (rootDir != null) {
            ClusterSessionState.markSupersededByForceUnlock(rootDir);
        }
        FailStopHandler handler = failStopHandler;
        if (handler != null) {
            handler.failStop(rootDir, reason);
            return;
        }
        CloudLockLease session = currentSession;
        if (session != null) {
            session.transitionToLost(reason);
        }
    }

    public static String getActiveLockId() {
        return activeLockId;
    }

    public static void setActiveLockId(String lockId) {
        activeLockId = lockId;
    }

    public static CloudLockLease getCurrentSession() {
        return currentSession;
    }

    public static void setCurrentSession(CloudLockLease session) {
        currentSession = session;
    }

    public static boolean isMaintenanceTaskActive() {
        return maintenanceTaskContext.get();
    }

    public static void clearCurrentSession() {
        currentSession = null;
    }

    public static String getLastEmergencyReservationHost() {
        return lastEmergencyReservationHost;
    }

    public static String getLastEmergencyReservationResetAt() {
        return lastEmergencyReservationResetAt;
    }

    public static void setLastEmergencyReservation(String host, String resetAt) {
        lastEmergencyReservationHost = host;
        lastEmergencyReservationResetAt = resetAt;
    }

    public static long calculateLeaseDurationSeconds(int staleTimeoutMinutes) {
        long staleSeconds = Math.max(2, (long) staleTimeoutMinutes * 60L);
        long leaseSeconds = Math.max(10, (long) (staleSeconds * 0.75));
        return Math.min(leaseSeconds, staleSeconds - 1);
    }

    public static int getEffectiveHeartbeatSeconds(int staleTimeoutMinutes, int configuredHeartbeatSeconds) {
        long maxInterval = Math.max(1, calculateLeaseDurationSeconds(staleTimeoutMinutes) / 2);
        return (int) Math.max(1, Math.min(Math.max(1, configuredHeartbeatSeconds), maxInterval));
    }

    public static void writeLockFile(Path path, String host) throws IOException {
        String json = String.format("{\"host\":\"%s\",\"timestamp\":\"%s\"}",
                ClusterUtils.escapeJsonString(host != null ? host : "UnknownHost"),
                DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        Files.writeString(path, json, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    public static boolean isHostingSessionValidForLaunch(Path rootDir) {
        CloudLockLease session = currentSession;
        if (session != null) {
            if (session.getState() == LeaseState.LOST) {
                triggerFailStop(rootDir, "Hosting session was already superseded before Minecraft process launch.");
                return false;
            }
            if (!session.isOwnershipVerified()) {
                return false;
            }
        }
        Predicate<Path> checker = divergentMarkerChecker;
        if (checker != null && checker.test(rootDir)) {
            return false;
        }
        return rootDir == null || (!Files.exists(rootDir.resolve(ClusterSessionState.LEGACY_DIVERGENT_FILE))
                && !ClusterSessionState.inspect(rootDir).session().supersededByForceUnlock());
    }

    /**
     * Acquires a temporary maintenance cloud lock (when no hosting session is active), sustains it
     * with a daemon liveness loop during {@code task}, and verifies release afterward.
     */
    public static <T> MaintenanceResult<T> withMaintenanceLock(
            Path rootDir,
            String rclone,
            String b2Target,
            String host,
            int staleMin,
            String threadName,
            Consumer<String> log,
            Runnable registerFailStopHook,
            Runnable onLockReleased,
            MaintenanceTask<T> task
    ) throws Exception {
        boolean nestedMaintenance = maintenanceTaskContext.get();
        if (currentSession != null && !nestedMaintenance) {
            throw new IOException("Cannot acquire a maintenance lock while a hosting session is active.");
        }
        boolean maintenanceLockAcquired = false;
        boolean maintenanceLockReleased = true;
        String maintenanceLockId = null;
        ScheduledExecutorService maintenanceHeartbeat = null;
        AtomicBoolean maintenanceSuperseded = new AtomicBoolean(false);
        T value = null;
        try {
            if (currentSession == null) {
                int effectiveStale = Math.max(1, staleMin);
                int heartbeatSeconds = getEffectiveHeartbeatSeconds(effectiveStale, 30);
                if (!acquireCloudLock(rootDir, rclone, b2Target, host, effectiveStale, heartbeatSeconds)) {
                    throw new IOException("Could not acquire and verify the cluster maintenance lock. "
                            + "Another host may be active, or cloud lock status could not be verified.");
                }
                maintenanceLockAcquired = true;
                maintenanceLockId = activeLockId;
                if (registerFailStopHook != null) {
                    registerFailStopHook.run();
                }
                maintenanceHeartbeat = Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, threadName);
                    thread.setDaemon(true);
                    return thread;
                });
                maintenanceHeartbeat.scheduleAtFixedRate(() -> {
                    renewHostingLease(rootDir, rclone, b2Target, host);
                    CloudLockLease cur = currentSession;
                    if (cur != null && cur.getState() == LeaseState.LOST) {
                        maintenanceSuperseded.set(true);
                    }
                }, heartbeatSeconds, heartbeatSeconds, TimeUnit.SECONDS);
            }
            boolean previousMaintenanceContext = maintenanceTaskContext.get();
            maintenanceTaskContext.set(true);
            try {
                value = task.execute(new MaintenanceContext(maintenanceSuperseded));
            } finally {
                maintenanceTaskContext.set(previousMaintenanceContext);
            }
        } finally {
            boolean heartbeatStopped = true;
            if (maintenanceHeartbeat != null) {
                maintenanceHeartbeat.shutdownNow();
                try {
                    heartbeatStopped = maintenanceHeartbeat.awaitTermination(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    heartbeatStopped = false;
                }
            }
            if (maintenanceLockAcquired) {
                CloudLockLease session = currentSession;
                if (!heartbeatStopped || maintenanceSuperseded.get() || session == null
                        || session.getState() == LeaseState.LOST) {
                    maintenanceLockReleased = false;
                    if (log != null) {
                        log.accept("Maintenance lock was retained because ownership was lost or interrupted.");
                    }
                } else {
                    OwnershipVerification verified = verifyOwnershipForCloudWrite(
                            rootDir, rclone, b2Target, maintenanceLockId, false);
                    if (verified == OwnershipVerification.VERIFIED) {
                        maintenanceLockReleased = releaseCloudLock(rootDir, rclone, b2Target, maintenanceLockId);
                        if (maintenanceLockReleased) {
                            clearCurrentSession();
                            if (onLockReleased != null) {
                                onLockReleased.run();
                            }
                        } else if (log != null) {
                            log.accept("Maintenance lock release could not be verified; Force Unlock may be required.");
                        }
                    } else {
                        maintenanceLockReleased = false;
                        if (log != null) {
                            log.accept("Maintenance lock release skipped because cloud ownership could not be verified.");
                        }
                    }
                }
            }
        }
        return new MaintenanceResult<>(maintenanceLockAcquired, maintenanceLockReleased, value);
    }

    public static CommandResult readCloudLock(Path rootDir, String rclone, String b2Target) {
        // Zero-Class-B guard: check if cluster.lock exists via 1 Class C listing (lsf) to prevent Class B 404 reads when idle
        String readId = UUID.randomUUID().toString().substring(0, 8);
        RuntimeLogger.logRuntimeEvent(rootDir, "DEBUG", "lock.read.begin",
                "readId=" + readId + ", remoteObject=cluster.lock");
        String lsfTarget = b2Target.endsWith("/") ? b2Target : b2Target + "/";
        CommandResult lsRes = ProcessRunner.runCommand(10, rootDir, rclone, "lsf", lsfTarget, "--files-only", "--include", "/cluster.lock", "--retries", "1");
        if (lsRes.exitCode() == 0) {
            if (lsRes.stdout() == null || !lsRes.stdout().contains("cluster.lock")) {
                CommandResult notFound = new CommandResult(4, "", "Object not found (cluster.lock does not exist)");
                logCloudLockRead(rootDir, readId, "listing_not_found", notFound);
                return notFound;
            }
        } else {
            logCloudLockRead(rootDir, readId, "listing_failed", lsRes);
            return lsRes;
        }
        CommandResult catRes = ProcessRunner.runCommand(15, rootDir, rclone, "cat", b2Target + "/cluster.lock", "--retries", "1");
        logCloudLockRead(rootDir, readId, "payload", catRes);
        return catRes;
    }

    public static CloudLockInspection inspectCloudLock(Path rootDir, String rclone, String b2Target) {
        if (b2Target == null || b2Target.isBlank()) {
            return new CloudLockInspection(CloudLockInspection.Status.TRANSIENT_ERROR,
                    "", "", false, false, "", "", "No Backblaze B2 target configured.", null);
        }
        CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
        return parseCloudLockInspection(catRes);
    }

    public static CloudLockInspection parseCloudLockInspection(CommandResult catRes) {
        if (catRes == null) {
            return new CloudLockInspection(CloudLockInspection.Status.TRANSIENT_ERROR,
                    "", "", false, false, "", "", "Null rclone result.", null);
        }
        if (catRes.exitCode() != 0) {
            if (isExplicitNotFound(catRes)) {
                return new CloudLockInspection(CloudLockInspection.Status.NOT_FOUND,
                        "", "", true, false, "", "", "cluster.lock not found in bucket", catRes);
            }
            String err = catRes.stderr() != null && !catRes.stderr().isBlank()
                    ? catRes.stderr().trim()
                    : "Exit code " + catRes.exitCode();
            return new CloudLockInspection(CloudLockInspection.Status.TRANSIENT_ERROR,
                    "", "", false, false, "", "", err, catRes);
        }

        String out = catRes.stdout() != null ? catRes.stdout().trim() : "";
        if (out.isEmpty()) {
            return new CloudLockInspection(CloudLockInspection.Status.CORRUPT_OR_INVALID,
                    "", "", false, false, "", "", "Cloud lock payload is empty or blank", catRes);
        }

        MiniJson.JsonObject obj;
        try {
            obj = MiniJson.parseObjectStrict(out);
        } catch (Exception e) {
            return new CloudLockInspection(CloudLockInspection.Status.CORRUPT_OR_INVALID,
                    "", "", false, false, "", "", "Malformed JSON: " + e.getMessage(), catRes);
        }

        if (!obj.has("released") || !obj.has("host") || !obj.has("timestamp")) {
            return new CloudLockInspection(CloudLockInspection.Status.CORRUPT_OR_INVALID,
                    "", "", false, false, "", "",
                    "Cloud lock payload missing mandatory fields ('released', 'host', 'timestamp')", catRes);
        }

        boolean released;
        try {
            released = obj.getStrictBoolean("released");
        } catch (MiniJson.ParseException pe) {
            return new CloudLockInspection(CloudLockInspection.Status.CORRUPT_OR_INVALID,
                    "", "", false, false, "", "", "Cloud lock 'released' field is not a strict boolean", catRes);
        }

        Object hostObj = obj.get("host");
        Object tsObj = obj.get("timestamp");
        if (!(hostObj instanceof String activeHost) || !(tsObj instanceof String timestampStr)) {
            return new CloudLockInspection(CloudLockInspection.Status.CORRUPT_OR_INVALID,
                    "", "", released, false, "", "", "Cloud lock 'host' and 'timestamp' must be strings", catRes);
        }
        try {
            Instant.parse(timestampStr);
        } catch (Exception e) {
            return new CloudLockInspection(CloudLockInspection.Status.CORRUPT_OR_INVALID,
                    activeHost, "", released, false, timestampStr, "",
                    "Malformed timestamp in cloud lock: " + timestampStr, catRes);
        }

        String lockId = "";
        if (obj.has("lock_id")) {
            Object lockIdObj = obj.get("lock_id");
            if (!(lockIdObj instanceof String lid)) {
                return new CloudLockInspection(CloudLockInspection.Status.CORRUPT_OR_INVALID,
                        activeHost, "", released, false, timestampStr, "",
                        "Cloud lock 'lock_id' field must be a string", catRes);
            }
            lockId = lid;
        }

        boolean emergency = false;
        String quotaResetAt = "";
        if (obj.has("emergency")) {
            try {
                emergency = obj.getStrictBoolean("emergency");
            } catch (MiniJson.ParseException pe) {
                return new CloudLockInspection(CloudLockInspection.Status.CORRUPT_OR_INVALID,
                        activeHost, lockId, released, false, timestampStr, "",
                        "Cloud lock 'emergency' field is malformed", catRes);
            }
        }
        if (obj.has("quota_reset_at")) {
            Object resetObj = obj.get("quota_reset_at");
            if (!(resetObj instanceof String q)) {
                return new CloudLockInspection(CloudLockInspection.Status.CORRUPT_OR_INVALID,
                        activeHost, lockId, released, emergency, timestampStr, "",
                        "Cloud lock 'quota_reset_at' field must be a string", catRes);
            }
            quotaResetAt = q;
        }

        if (released) {
            return new CloudLockInspection(CloudLockInspection.Status.RELEASED,
                    activeHost, lockId, true, emergency, timestampStr, quotaResetAt,
                    "Cluster lock tombstone (released=true)", catRes);
        }

        if (activeHost.trim().isEmpty()) {
            return new CloudLockInspection(CloudLockInspection.Status.CORRUPT_OR_INVALID,
                    "", lockId, false, emergency, timestampStr, quotaResetAt,
                    "Active cloud lock lacks host identification", catRes);
        }
        if (emergency && quotaResetAt.trim().isEmpty()) {
            return new CloudLockInspection(CloudLockInspection.Status.CORRUPT_OR_INVALID,
                    activeHost, lockId, false, true, timestampStr, "",
                    "Emergency reservation lacks quota_reset_at", catRes);
        }

        return new CloudLockInspection(
                emergency ? CloudLockInspection.Status.ACTIVE_EMERGENCY : CloudLockInspection.Status.ACTIVE_NORMAL,
                activeHost, lockId, false, emergency, timestampStr, quotaResetAt,
                emergency ? "Persistent emergency reservation held by " + activeHost : "Persistent lock held by " + activeHost,
                catRes);
    }

    public static boolean isExplicitNotFound(CommandResult res) {
        if (res == null) return false;
        if (res.exitCode() == 3 || res.exitCode() == 4) return true;
        if (res.exitCode() == 0 && (res.stdout() == null || res.stdout().isEmpty())) return true;
        String err = res.stderr() != null ? res.stderr().toLowerCase() : "";
        return err.contains("status code: 404")
                || err.contains("status code 404")
                || err.contains("404 not found")
                || err.contains("http status 404")
                || err.contains("nosuchkey")
                || err.contains("object not found")
                || err.contains("file not found")
                || err.contains("lock does not exist")
                || err.contains("does not exist")
                || err.contains("directory not found");
    }

    // ---------------------------------------------------------------------------
    // PROVIDER LIMITATION (Recorded as UNRESOLVED):
    // Backblaze B2's S3-compatible API does not support conditional PutObject
    // (If-Match / If-None-Match headers). Atomic compare-and-swap at the storage
    // layer is therefore unavailable on this provider. The protocol narrows
    // the race window using UUID candidate tokens with quiescence delay and
    // read-back verification, and rejects any active lock regardless of timestamp age.
    // ---------------------------------------------------------------------------
    public static boolean isCloudLocked(Path rootDir, String rclone, String b2Target, int staleMin) {
        lastEmergencyReservationHost = null;
        lastEmergencyReservationResetAt = null;
        String inspectionId = UUID.randomUUID().toString().substring(0, 8);
        CloudLockInspection insp = inspectCloudLock(rootDir, rclone, b2Target);
        CommandResult catRes = insp.rawResult();

        return switch (insp.status()) {
            case RELEASED -> reportCloudLockDecision(rootDir, inspectionId, catRes, false, "released_tombstone",
                    "host=" + RuntimeLogger.quoteRuntimeLogField(insp.host()));
            case NOT_FOUND -> reportCloudLockDecision(rootDir, inspectionId, catRes, false, "lock_not_found", null);
            case ACTIVE_EMERGENCY -> {
                lastEmergencyReservationHost = insp.host();
                lastEmergencyReservationResetAt = insp.quotaResetAt();
                yield reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                        "persistent_emergency_reservation",
                        "host=" + RuntimeLogger.quoteRuntimeLogField(insp.host())
                                + ", quotaResetAt=" + RuntimeLogger.quoteRuntimeLogField(insp.quotaResetAt()));
            }
            case ACTIVE_NORMAL -> {
                System.err.printf("[ABORT] Cannot sync: Server lock is held by '%s' (persistent lock; Force Unlock required if orphaned).%n",
                        insp.host());
                yield reportCloudLockDecision(rootDir, inspectionId, catRes, true, "active_persistent_lock",
                        "host=" + RuntimeLogger.quoteRuntimeLogField(insp.host())
                                + ", timestamp=" + RuntimeLogger.quoteRuntimeLogField(insp.timestamp()));
            }
            case TRANSIENT_ERROR -> {
                System.err.println("[SPLIT-BRAIN GUARD] Cannot verify cloud lock status due to network or quota error: "
                        + insp.detailMessage());
                System.err.println("  Failing closed: Treating cluster as locked to prevent world corruption.");
                yield reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                        "cloud_read_error", "staleTimeoutMinutes=" + staleMin);
            }
            case CORRUPT_OR_INVALID -> {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload is invalid (" + insp.detailMessage()
                        + "). Failing closed: Treating cluster as locked.");
                yield reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                        "invalid_payload", "detail=" + RuntimeLogger.quoteRuntimeLogField(insp.detailMessage()));
            }
        };
    }

    public static String readLockHost(Path rootDir, String rclone, String b2Target) {
        CloudLockInspection insp = inspectCloudLock(rootDir, rclone, b2Target);
        if (insp.isActiveLock() && !insp.host().isBlank()) {
            return insp.host();
        }
        return "Active Peer";
    }

    public static boolean acquireCloudLock(Path rootDir, String rclone, String b2Target, String host, int staleMin) {
        return acquireCloudLock(rootDir, rclone, b2Target, host, staleMin, 300);
    }

    public static boolean acquireCloudLock(Path rootDir, String rclone, String b2Target, String host, int staleMin, int heartbeatSeconds) {
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.acquire.begin",
                "host=" + host + ", staleTimeoutMinutes=" + staleMin + ", heartbeatSeconds=" + heartbeatSeconds);
        boolean acquired = acquireCloudLockInternal(rootDir, rclone, b2Target, host, staleMin, heartbeatSeconds);
        RuntimeLogger.logRuntimeEvent(rootDir, acquired ? "INFO" : "WARN",
                acquired ? "lock.acquire.verified" : "lock.acquire.refused",
                "host=" + host + ", lockId=" + ClusterUtils.shortLockId(activeLockId));
        return acquired;
    }

    private static boolean acquireCloudLockInternal(Path rootDir, String rclone, String b2Target, String host,
                                                    int staleMin, int heartbeatSeconds) {
        lastEmergencyReservationHost = null;
        lastEmergencyReservationResetAt = null;

        CloudLockInspection existing = inspectCloudLock(rootDir, rclone, b2Target);
        if (!existing.isReleasedOrMissing()) {
            if (existing.status() == CloudLockInspection.Status.ACTIVE_EMERGENCY) {
                lastEmergencyReservationHost = existing.host();
                lastEmergencyReservationResetAt = existing.quotaResetAt();
                System.err.printf("[EMERGENCY RESERVATION] Cluster is persistently reserved by '%s'.%n", existing.host());
                return reportLockAcquireRefusal(rootDir, "initial_read",
                        "persistent_emergency_reservation host=" + existing.host(), existing.rawResult());
            }
            if (existing.status() == CloudLockInspection.Status.ACTIVE_NORMAL) {
                System.err.printf("[ABORT] Cluster lock is currently held by '%s' (since %s).%n",
                        existing.host(), existing.timestamp());
                System.err.println("  Persistent locks never expire automatically. Wait for them to stop, or use Force Unlock if their machine crashed.");
                return reportLockAcquireRefusal(rootDir, "initial_read",
                        "active_persistent_lock host=" + existing.host() + " timestamp=" + existing.timestamp(),
                        existing.rawResult());
            }
            System.err.println("[SPLIT-BRAIN GUARD] Cannot safely acquire lock: " + existing.detailMessage());
            return reportLockAcquireRefusal(rootDir, "initial_read",
                    existing.status() == CloudLockInspection.Status.TRANSIENT_ERROR
                            ? "cloud_read_error"
                            : "invalid_payload:" + existing.detailMessage(),
                    existing.rawResult());
        }

        // 2. Fenced Write: Generate unique cryptographic candidate token
        String candidateLockId = UUID.randomUUID().toString();
        System.out.println("[Split-Brain Guard] Publishing fenced lock candidate (ID: " + candidateLockId.substring(0, 8) + ")...");
        CommandResult writeRes = writeCloudLockPayload(rootDir, rclone, b2Target, host, candidateLockId);
        if (writeRes.exitCode() != 0) {
            System.err.println("[SPLIT-BRAIN GUARD] Failed to publish cloud lock to B2 (Code: " + writeRes.exitCode() + "): " + writeRes.stderr());
            return reportLockAcquireRefusal(rootDir, "candidate_write", "cloud_write_error", writeRes);
        }
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.acquire.candidate.published",
                "host=" + host + ", lockId=" + ClusterUtils.shortLockId(candidateLockId));

        // 3. Quiescence Delay with Randomized Jitter (2500ms - 3500ms) to allow competing writes to settle
        int settleMs = 2500 + (int) (Math.random() * 1000);
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.acquire.quiescence.begin",
                "durationMs=" + settleMs + ", lockId=" + ClusterUtils.shortLockId(candidateLockId));
        System.out.println("[Split-Brain Guard] Awaiting distributed quiescence (" + settleMs + "ms)...");
        try {
            Thread.sleep(settleMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return reportLockAcquireRefusal(rootDir, "quiescence", "interrupted", null);
        }

        // 4. Authoritative Read-Back Verification
        CloudLockInspection verifyInsp = inspectCloudLock(rootDir, rclone, b2Target);
        if (verifyInsp.status() != CloudLockInspection.Status.ACTIVE_NORMAL) {
            System.err.println("[SPLIT-BRAIN GUARD] Verification read-back failed (" + verifyInsp.detailMessage()
                    + "). Standing down to prevent split-brain.");
            return reportLockAcquireRefusal(rootDir, "readback",
                    verifyInsp.status() == CloudLockInspection.Status.TRANSIENT_ERROR
                            ? "verification_read_failed"
                            : "invalid_or_released_readback:" + verifyInsp.detailMessage(),
                    verifyInsp.rawResult());
        }

        boolean won = candidateLockId.equals(verifyInsp.lockId()) && host.equals(verifyInsp.host());
        if (!won) {
            System.err.println("\n========================================================");
            System.err.println("[SPLIT-BRAIN GUARD] CONCURRENCY COLLISION DETECTED!");
            System.err.printf("  Our candidate lock (%s, ID: %s) was overwritten%n", host, candidateLockId.substring(0, 8));
            System.err.printf("  Authoritative cloud lock belongs to: %s (ID: %s)%n",
                    verifyInsp.host(), !verifyInsp.lockId().isEmpty() ? verifyInsp.lockId() : "legacy");
            System.err.println("  Launch aborted cleanly to protect world integrity.");
            System.err.println("========================================================\n");
            return reportLockAcquireRefusal(rootDir, "readback",
                    "candidate_superseded expectedHost=" + host
                            + " expectedLockId=" + ClusterUtils.shortLockId(candidateLockId)
                            + " actualHost=" + verifyInsp.host()
                            + " actualLockId=" + ClusterUtils.shortLockId(verifyInsp.lockId()),
                    verifyInsp.rawResult());
        }

        activeLockId = candidateLockId;
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.acquire.quiescence.complete",
                "lockId=" + ClusterUtils.shortLockId(candidateLockId));
        currentSession = new CloudLockLease(candidateLockId, host, staleMin, heartbeatSeconds);
        System.out.println("Cloud lock successfully acquired and verified by: " + host + " (ID: " + activeLockId.substring(0, 8) + ")");
        return true;
    }

    /**
     * Authoritatively checks whether {@code expectedLockId} is still the active cloud lock holder.
     * Used before cloud writes (incremental pushes, final pushes, maintenance releases) and during resume.
     */
    public static OwnershipVerification verifyOwnershipForCloudWrite(
            Path rootDir,
            String rclone,
            String b2Target,
            String expectedLockId,
            boolean allowEmergency
    ) {
        if (expectedLockId == null || expectedLockId.isBlank()) {
            return OwnershipVerification.DEFINITIVE_LOSS;
        }
        CloudLockLease session = currentSession;
        if (session != null && session.getState() == LeaseState.LOST) {
            return OwnershipVerification.DEFINITIVE_LOSS;
        }
        if (rootDir != null && ClusterSessionState.inspect(rootDir).session().supersededByForceUnlock()) {
            if (session != null) {
                session.transitionToLost("Session previously marked superseded_by_force_unlock.");
            }
            return OwnershipVerification.DEFINITIVE_LOSS;
        }

        CloudLockInspection insp = inspectCloudLock(rootDir, rclone, b2Target);
        if (insp.status() == CloudLockInspection.Status.TRANSIENT_ERROR) {
            if (session != null) {
                session.markOwnershipUnverified(insp.detailMessage());
            }
            return OwnershipVerification.UNVERIFIED_TRANSIENT;
        }

        boolean expectedTypeOk = allowEmergency
                ? insp.isActiveLock()
                : insp.status() == CloudLockInspection.Status.ACTIVE_NORMAL;
        if (!expectedTypeOk || !expectedLockId.equals(insp.lockId()) || insp.host().isBlank()) {
            String reason = "Cloud lock ownership definitively lost (" + insp.status()
                    + ": remoteHost=" + insp.host() + ", remoteLockId=" + insp.lockId() + ")";
            triggerFailStop(rootDir, reason);
            return OwnershipVerification.DEFINITIVE_LOSS;
        }

        if (session != null && expectedLockId.equals(session.getLockId())) {
            session.updateVerifiedHeartbeat();
        }
        return OwnershipVerification.VERIFIED;
    }

    public static boolean releaseCloudLock(Path rootDir, String rclone, String b2Target) {
        return releaseCloudLock(rootDir, rclone, b2Target, activeLockId);
    }

    public static boolean releaseCloudLock(Path rootDir, String rclone, String b2Target, String expectedLockId) {
        return releaseCloudLock(rootDir, rclone, b2Target, expectedLockId, false);
    }

    public static boolean releaseCloudLock(Path rootDir, String rclone, String b2Target,
                                           String expectedLockId, boolean allowEmergencyRelease) {
        return releaseCloudLockInternalSynced(rootDir, rclone, b2Target, expectedLockId, allowEmergencyRelease, false);
    }

    /**
     * Releases a brand-new cloud lock acquired during Case C recovery when verification or pull aborts,
     * refusing to release the prior superseded session lock ID and preserving local supersession state.
     */
    public static boolean releaseFreshlyAcquiredRecoveryLock(Path rootDir, String rclone, String b2Target,
                                                             String newLockId, String supersededSessionLockId) {
        if (newLockId == null || newLockId.isBlank()) {
            return false;
        }
        if (supersededSessionLockId != null && !supersededSessionLockId.isBlank() && newLockId.equals(supersededSessionLockId)) {
            return reportLockReleaseRefusal(rootDir, "ownership_check", "superseded_recovery_lock_mismatch", null);
        }
        if (rootDir != null) {
            String persistedId = ClusterSessionState.inspect(rootDir).session().activeLockId();
            if (!persistedId.isBlank() && newLockId.equals(persistedId)) {
                return reportLockReleaseRefusal(rootDir, "ownership_check", "superseded_session_lock_cannot_release", null);
            }
        }
        return releaseCloudLockInternalSynced(rootDir, rclone, b2Target, newLockId, false, true);
    }

    private static boolean releaseCloudLockInternalSynced(Path rootDir, String rclone, String b2Target,
                                                          String expectedLockId, boolean allowEmergencyRelease,
                                                          boolean allowWhileSupersededRecovery) {
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.release.begin",
                "lockId=" + ClusterUtils.shortLockId(expectedLockId)
                        + ", emergency=" + allowEmergencyRelease
                        + (allowWhileSupersededRecovery ? ", recoveryRollback=true" : ""));
        boolean released;
        synchronized (heartbeatExecutionLock) {
            released = releaseCloudLockInternal(
                    rootDir, rclone, b2Target, expectedLockId, allowEmergencyRelease, allowWhileSupersededRecovery);
        }
        RuntimeLogger.logRuntimeEvent(rootDir, released ? "INFO" : "ERROR",
                released ? "lock.release.verified" : "lock.release.failed",
                "lockId=" + ClusterUtils.shortLockId(expectedLockId) + ", emergency=" + allowEmergencyRelease);
        return released;
    }

    private static boolean releaseCloudLockInternal(Path rootDir, String rclone, String b2Target,
                                                    String expectedLockId, boolean allowEmergencyRelease,
                                                    boolean allowWhileSupersededRecovery) {
        CloudLockLease session = currentSession;
        if (session != null && session.getState() == LeaseState.LOST) {
            System.err.println("[STALE-HOST GUARD] Refusing to release cloud lock: Session is permanently LOST/superseded.");
            return reportLockReleaseRefusal(rootDir, "ownership_check", "hosting_session_lost", null);
        }
        if (!allowWhileSupersededRecovery && rootDir != null && ClusterSessionState.inspect(rootDir).session().supersededByForceUnlock()) {
            System.err.println("[STALE-HOST GUARD] Refusing to release cloud lock: Local session was superseded by Force Unlock.");
            return reportLockReleaseRefusal(rootDir, "ownership_check", "superseded_by_force_unlock", null);
        }

        String currentHeldLock = activeLockId;
        String lockToCheck = (expectedLockId != null && !expectedLockId.isEmpty()) ? expectedLockId : currentHeldLock;
        if (lockToCheck == null || lockToCheck.isEmpty()) {
            System.err.println("[SAFETY GUARD] Refusing to release active cloud lock without holding a valid lock ID.");
            return reportLockReleaseRefusal(rootDir, "ownership_check", "no_local_lock_id", null);
        }

        CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
        if (catRes.exitCode() != 0) {
            System.err.println("[SAFETY GUARD] Cloud lock read failed; release aborted to avoid clobbering unknown remote state.");
            return reportLockReleaseRefusal(rootDir, "initial_read", "cloud_read_error", catRes);
        }

        CloudLockInspection insp = parseCloudLockInspection(catRes);
        if (insp.status() == CloudLockInspection.Status.CORRUPT_OR_INVALID) {
            System.err.println("[SAFETY GUARD] Cloud lock payload is invalid (" + insp.detailMessage() + "). Release aborted.");
            return reportLockReleaseRefusal(rootDir, "initial_read", "invalid_payload", catRes);
        }

        if (insp.status() == CloudLockInspection.Status.RELEASED) {
            if (lockToCheck.equals(insp.lockId()) && insp.host().isEmpty()) {
                activeLockId = null;
                clearCurrentSession();
                if (rootDir != null) {
                    ClusterSessionState.clearCloudLockAndEmergencyFields(rootDir);
                }
                return true;
            }
            System.err.println("[SAFETY GUARD] Remote tombstone identity does not match the requested release.");
            return reportLockReleaseRefusal(rootDir, "initial_read",
                    "existing_tombstone_identity_mismatch", catRes);
        }

        if (insp.status() == CloudLockInspection.Status.ACTIVE_EMERGENCY && !allowEmergencyRelease) {
            System.err.println("[EMERGENCY RESERVATION] Refusing to release persistent reservation before a verified final push.");
            return reportLockReleaseRefusal(rootDir, "ownership_check", "emergency_release_not_authorized", catRes);
        }

        if (!insp.lockId().isEmpty()) {
            if (!insp.lockId().equals(lockToCheck)) {
                System.err.printf("[SAFETY GUARD] Refusing to release foreign cloud lock! (Our lock: %s, Cloud lock: %s)%n",
                        ClusterUtils.shortLockId(lockToCheck), ClusterUtils.shortLockId(insp.lockId()));
                return reportLockReleaseRefusal(rootDir, "ownership_check",
                        "foreign_lock_id cloudHost=" + insp.host() + " cloudLockId=" + ClusterUtils.shortLockId(insp.lockId()),
                        catRes);
            }
        } else if (!insp.host().equalsIgnoreCase(ClusterUtils.getHostName())) {
            System.err.printf("[SAFETY GUARD] Refusing to release legacy foreign cloud lock held by '%s'!%n", insp.host());
            return reportLockReleaseRefusal(rootDir, "ownership_check", "foreign_legacy_host host=" + insp.host(), catRes);
        }

        // Write Class A tombstone with this release's matching identity (persistent locks have no time expiry on release)
        String tombstoneId = lockToCheck;
        String tombstone = String.format("{\"host\":\"\",\"lock_id\":\"%s\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}",
                ClusterUtils.escapeJsonString(tombstoneId));
        CommandResult res = ProcessRunner.runCommandWithInput(15, tombstone, rootDir, rclone, "rcat",
                b2Target + "/cluster.lock", "--s3-no-head", "--s3-no-head-object");
        if (res.exitCode() != 0) {
            System.err.println("[SAFETY GUARD] Failed to write release tombstone to cloud (Exit: " + res.exitCode() + "): " + res.stderr());
            return reportLockReleaseRefusal(rootDir, "tombstone_write", "cloud_write_error", res);
        }
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.release.tombstone.written",
                "lockId=" + ClusterUtils.shortLockId(tombstoneId));

        CommandResult verifyRes = readCloudLock(rootDir, rclone, b2Target);
        if (verifyRes.exitCode() != 0 || verifyRes.stdout() == null || verifyRes.stdout().trim().isEmpty()) {
            System.err.println("[SAFETY GUARD] Post-release verification read-back failed. Lock state unconfirmed.");
            return reportLockReleaseRefusal(rootDir, "readback", "verification_read_failed", verifyRes);
        }
        CloudLockInspection vInsp = parseCloudLockInspection(verifyRes);
        if (vInsp.status() != CloudLockInspection.Status.RELEASED) {
            System.err.printf("[SAFETY GUARD] Post-release verification failed: remote lock is not released (status=%s, host=%s).%n",
                    vInsp.status(), vInsp.host());
            return reportLockReleaseRefusal(rootDir, "readback", "remote_lock_still_active", verifyRes);
        }
        if (!vInsp.host().isEmpty() || !tombstoneId.equals(vInsp.lockId())) {
            System.err.printf("[SAFETY GUARD] Post-release verification failed: tombstone lock ID '%s' mismatch (actual '%s', host '%s').%n",
                    tombstoneId, vInsp.lockId(), vInsp.host());
            return reportLockReleaseRefusal(rootDir, "readback",
                    "tombstone_superseded expectedLockId=" + ClusterUtils.shortLockId(tombstoneId)
                            + " actualLockId=" + ClusterUtils.shortLockId(vInsp.lockId()),
                    verifyRes);
        }

        activeLockId = null;
        clearCurrentSession();
        if (rootDir != null) {
            ClusterSessionState.clearCloudLockAndEmergencyFields(rootDir);
        }
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.release.readback.verified",
                "lockId=" + ClusterUtils.shortLockId(tombstoneId) + ", released=true");
        return true;
    }

    /**
     * Step 1 of Guarded Force Unlock: reads and strictly validates BOTH {@code cluster.lock} and {@code manifest.json}.
     * Never writes any tombstone if either object fails to read or parse.
     */
    public static ForceUnlockPreflight prepareForceUnlock(Path rootDir, String rclone, String b2Target) {
        CloudLockInspection lockInsp = inspectCloudLock(rootDir, rclone, b2Target);
        if (lockInsp.status() == CloudLockInspection.Status.RELEASED
                || lockInsp.status() == CloudLockInspection.Status.NOT_FOUND) {
            return new ForceUnlockPreflight(ForceUnlockPreflight.Status.ALREADY_FREE,
                    "Cluster lock is already free (" + lockInsp.detailMessage() + ").",
                    lockInsp, null);
        }
        if (!lockInsp.isActiveLock()) {
            return new ForceUnlockPreflight(ForceUnlockPreflight.Status.BLOCKED,
                    "Cannot Force Unlock because cluster.lock could not be read or parsed safely: "
                            + lockInsp.detailMessage(),
                    lockInsp, null);
        }

        CloudGenerationResult manifest = ClusterManifest.checkCloudGeneration(rootDir, rclone, b2Target);
        if (manifest.status() != CloudGenerationResult.Status.OK) {
            return new ForceUnlockPreflight(ForceUnlockPreflight.Status.BLOCKED,
                    "Cannot Force Unlock because manifest.json could not be read or parsed safely: "
                            + manifest.detailMessage(),
                    lockInsp, manifest);
        }

        return new ForceUnlockPreflight(ForceUnlockPreflight.Status.READY,
                "Cloud lock and manifest verified for guarded Force Unlock.",
                lockInsp, manifest);
    }

    /**
     * Step 2 of Guarded Force Unlock (post-operator-confirmation): re-reads BOTH {@code cluster.lock}
     * and {@code manifest.json}, aborts if either became unreadable or changed since preflight,
     * and only then writes and read-back-verifies the tombstone.
     */
    public static ForceUnlockExecutionResult executeGuardedForceUnlock(
            Path rootDir,
            String rclone,
            String b2Target,
            ForceUnlockPreflight expected
    ) {
        if (expected == null || expected.status() != ForceUnlockPreflight.Status.READY) {
            return new ForceUnlockExecutionResult(false, false, false,
                    "Invalid Force Unlock preflight state.", expected);
        }
        ForceUnlockPreflight recheck = prepareForceUnlock(rootDir, rclone, b2Target);
        if (recheck.status() == ForceUnlockPreflight.Status.ALREADY_FREE) {
            return new ForceUnlockExecutionResult(false, true, false,
                    recheck.detailMessage(), recheck);
        }
        if (recheck.status() != ForceUnlockPreflight.Status.READY) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "lock.force_unlock.revalidation_failed",
                    "reason=" + RuntimeLogger.quoteRuntimeLogField(recheck.detailMessage()));
            return new ForceUnlockExecutionResult(false, false, true,
                    "Revalidation before tombstone write failed: " + recheck.detailMessage(), recheck);
        }

        CloudLockInspection prevLock = expected.lockInspection();
        CloudLockInspection nowLock = recheck.lockInspection();
        CloudGenerationResult prevMan = expected.manifestResult();
        CloudGenerationResult nowMan = recheck.manifestResult();

        boolean lockSame = Objects.equals(prevLock.lockId(), nowLock.lockId())
                && Objects.equals(prevLock.host(), nowLock.host())
                && Objects.equals(prevLock.timestamp(), nowLock.timestamp())
                && prevLock.emergency() == nowLock.emergency()
                && Objects.equals(prevLock.quotaResetAt(), nowLock.quotaResetAt());
        boolean manifestSame = prevMan.generation() == nowMan.generation()
                && prevMan.incrementalGen() == nowMan.incrementalGen()
                && Objects.equals(prevMan.lastSaveTimestamp(), nowMan.lastSaveTimestamp())
                && Objects.equals(prevMan.timestamp(), nowMan.timestamp());
        if (!lockSame || !manifestSame) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "lock.force_unlock.changed_during_confirm",
                    "prevLockId=" + ClusterUtils.shortLockId(prevLock.lockId())
                            + ", nowLockId=" + ClusterUtils.shortLockId(nowLock.lockId())
                            + ", prevTuple=" + prevMan.worldTuple().format()
                            + ", nowTuple=" + nowMan.worldTuple().format());
            return new ForceUnlockExecutionResult(false, false, true,
                    "Cloud lock or manifest changed while awaiting confirmation. Force Unlock aborted so you can inspect the updated state.",
                    recheck);
        }

        boolean ok = forceReleaseCloudLock(rootDir, rclone, b2Target);
        return new ForceUnlockExecutionResult(ok, false, false,
                ok ? "Cloud lock forcefully released and verified." : "Failed to write or verify Force Unlock tombstone.",
                recheck);
    }

    public static boolean forceReleaseCloudLock(Path rootDir, String rclone, String b2Target) {
        synchronized (heartbeatExecutionLock) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "lock.force_unlock.begin", "action=write_tombstone");
            String tombstone = "{\"host\":\"\",\"lock_id\":\"\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}";
            CommandResult res = ProcessRunner.runCommandWithInput(15, tombstone, rootDir, rclone, "rcat", b2Target + "/cluster.lock", "--s3-no-head", "--s3-no-head-object");
            if (res.exitCode() != 0) {
                return reportLockPhaseFailure(rootDir, "ERROR", "lock.force_unlock.failed",
                        "tombstone_write", "cloud_write_error", res);
            }
            CommandResult verifyRes = readCloudLock(rootDir, rclone, b2Target);
            if (verifyRes.exitCode() != 0 || verifyRes.stdout() == null || verifyRes.stdout().trim().isEmpty()) {
                return reportLockPhaseFailure(rootDir, "ERROR", "lock.force_unlock.failed",
                        "readback", "verification_read_failed", verifyRes);
            }
            try {
                MiniJson.JsonObject verified = MiniJson.parseObjectStrict(verifyRes.stdout());
                if (!verified.has("released") || !verified.has("host") || !verified.has("lock_id")
                        || !verified.getStrictBoolean("released")
                        || !"".equals(verified.getString("host"))
                        || !"".equals(verified.getString("lock_id"))) {
                    return reportLockPhaseFailure(rootDir, "ERROR", "lock.force_unlock.failed",
                            "readback", "tombstone_verification_mismatch", verifyRes);
                }
            } catch (Exception e) {
                return reportLockPhaseFailure(rootDir, "ERROR", "lock.force_unlock.failed",
                        "readback", "malformed_json:" + e.getClass().getSimpleName(), verifyRes);
            }
            activeLockId = null;
            clearCurrentSession();
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "lock.force_unlock.verified", "released=true");
            return true;
        }
    }

    public static CommandResult writeCloudHeartbeat(Path rootDir, String rclone, String b2Target, String host) {
        CloudLockLease session = currentSession;
        String lockId = (session != null) ? session.getLockId() : activeLockId;
        return writeCloudHeartbeat(rootDir, rclone, b2Target, host, lockId);
    }

    public static CommandResult writeCloudHeartbeat(Path rootDir, String rclone, String b2Target, String host, String lockId) {
        if (rootDir != null && emergencyModeState.isEmergencyModeActive(rootDir)) {
            System.err.println("[EMERGENCY MODE] Refusing normal cluster lock heartbeat write.");
            return new CommandResult(1, "", "Emergency mode heartbeat write rejected.");
        }
        CloudLockLease session = currentSession;
        if (session != null && session.getState() == LeaseState.LOST) {
            System.err.println("[STALE-HOST GUARD] Refusing to write cloud heartbeat: Session is permanently LOST.");
            return new CommandResult(1, "", "Session permanently LOST. Heartbeat refused.");
        }
        if (lockId == null || lockId.trim().isEmpty()) {
            System.err.println("[STALE-HOST GUARD] Refusing unowned heartbeat write without valid lock ID.");
            return new CommandResult(1, "", "Unowned heartbeat write rejected.");
        }
        return writeCloudLockPayload(rootDir, rclone, b2Target, host, lockId);
    }

    private static CommandResult writeCloudLockPayload(Path rootDir, String rclone, String b2Target, String host, String lockId) {
        String lockJson = String.format(
                "{\"host\":\"%s\",\"lock_id\":\"%s\",\"released\":false,\"emergency\":false,\"timestamp\":\"%s\"}",
                ClusterUtils.escapeJsonString(host != null ? host : "UnknownHost"),
                ClusterUtils.escapeJsonString(lockId),
                DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        return ProcessRunner.runCommandWithInput(15, lockJson, rootDir, rclone, "rcat", b2Target + "/cluster.lock", "--s3-no-head", "--s3-no-head-object");
    }

    /**
     * Lightweight liveness check & heartbeat refresh for an already-running hosting session.
     * Tolerates transient network/quota errors without stopping PaperMC/Playit (marking cloud
     * ownership unverified and pausing cloud pushes), while immediately fail-stopping on Force Unlock
     * ({@code released: true} or foreign {@code lock_id}) or missing/malformed lock payloads.
     */
    public static boolean renewHostingLease(Path rootDir, String rclone, String b2Target, String host) {
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "heartbeat.verify.begin",
                "host=" + host + ", lockId=" + ClusterUtils.shortLockId(activeLockId));
        boolean renewed;
        synchronized (heartbeatExecutionLock) {
            renewed = renewHostingLeaseInternal(rootDir, rclone, b2Target, host);
        }
        RuntimeLogger.logRuntimeEvent(rootDir, renewed ? "INFO" : "WARN",
                renewed ? "heartbeat.verify.success" : "heartbeat.verify.incomplete",
                "host=" + host + ", lockId=" + ClusterUtils.shortLockId(activeLockId)
                        + ", sessionState=" + (currentSession != null ? currentSession.getState() : "legacy"));
        return renewed;
    }

    private static boolean renewHostingLeaseInternal(Path rootDir, String rclone, String b2Target, String host) {
        CloudLockLease session = currentSession;
        if (session == null) {
            if (activeLockId == null || activeLockId.isEmpty()) {
                System.err.println("[SAFETY GUARD] No active hosting session or lock ID to renew.");
                return false;
            }
            OwnershipVerification check = verifyOwnershipForCloudWrite(rootDir, rclone, b2Target, activeLockId, false);
            if (check != OwnershipVerification.VERIFIED) {
                return false;
            }
            CommandResult res = writeCloudHeartbeat(rootDir, rclone, b2Target, host, activeLockId);
            return res.exitCode() == 0;
        }

        if (session.getState() == LeaseState.LOST) {
            System.err.println("[STALE-HOST GUARD] Cannot renew lock: Session was already superseded.");
            return false;
        }

        String ourLockId = session.getLockId();

        // Step 1: Liveness pre-check (1 Class C/B read)
        CloudLockInspection preCheck = inspectCloudLock(rootDir, rclone, b2Target);
        if (preCheck.status() == CloudLockInspection.Status.TRANSIENT_ERROR) {
            session.markOwnershipUnverified(preCheck.detailMessage());
            System.err.println("[Heartbeat] Cloud unreachable (holding local state): " + preCheck.detailMessage());
            return false;
        }
        if (preCheck.status() == CloudLockInspection.Status.NOT_FOUND) {
            triggerFailStop(rootDir, "Cloud lock object was deleted/missing from cloud storage.");
            return false;
        }
        if (preCheck.status() == CloudLockInspection.Status.CORRUPT_OR_INVALID) {
            triggerFailStop(rootDir, "Cloud lock object invalid during liveness check: " + preCheck.detailMessage());
            return false;
        }
        if (preCheck.status() == CloudLockInspection.Status.RELEASED) {
            triggerFailStop(rootDir, "Cloud lock was Force-Unlocked (released=true) by an external process.");
            return false;
        }
        if (preCheck.status() != CloudLockInspection.Status.ACTIVE_NORMAL
                || !ourLockId.equals(preCheck.lockId()) || preCheck.host().trim().isEmpty()) {
            triggerFailStop(rootDir, String.format("Cloud lock owned by foreign lock ID '%s' (ours: '%s', host: '%s')",
                    preCheck.lockId(), ourLockId, preCheck.host()));
            return false;
        }

        // Step 2: Refresh heartbeat timestamp
        CommandResult writeRes = writeCloudHeartbeat(rootDir, rclone, b2Target, host, ourLockId);
        if (writeRes.exitCode() != 0) {
            session.markOwnershipUnverified("Heartbeat write failed: " + writeRes.stderr());
            System.err.println("[Heartbeat] Cloud unreachable on write (holding local state, Code "
                    + writeRes.exitCode() + "): " + writeRes.stderr());
            return false;
        }

        // Step 3: Authoritative read-back verification
        CloudLockInspection verifyInsp = inspectCloudLock(rootDir, rclone, b2Target);
        if (verifyInsp.status() == CloudLockInspection.Status.TRANSIENT_ERROR) {
            session.markOwnershipUnverified("Heartbeat read-back transient failure: " + verifyInsp.detailMessage());
            System.err.println("[Heartbeat] Cloud unreachable during read-back (holding local state): "
                    + verifyInsp.detailMessage());
            return false;
        }
        if (verifyInsp.status() == CloudLockInspection.Status.NOT_FOUND
                || verifyInsp.status() == CloudLockInspection.Status.CORRUPT_OR_INVALID) {
            triggerFailStop(rootDir, "Heartbeat read-back returned invalid/missing lock: " + verifyInsp.detailMessage());
            return false;
        }
        if (verifyInsp.status() != CloudLockInspection.Status.ACTIVE_NORMAL
                || !ourLockId.equals(verifyInsp.lockId()) || verifyInsp.host().trim().isEmpty()) {
            triggerFailStop(rootDir, String.format("Heartbeat was superseded/clobbered (remote ID: '%s', host: '%s', released: %b)",
                    verifyInsp.lockId(), verifyInsp.host(), verifyInsp.released()));
            return false;
        }

        session.updateVerifiedHeartbeat();
        System.out.println("[Heartbeat] Verified ownership for persistent lock ID: "
                + ourLockId.substring(0, Math.min(8, ourLockId.length())));
        return true;
    }

    private static boolean reportCloudLockDecision(Path rootDir, String inspectionId,
                                                   CommandResult result, boolean locked,
                                                   String reason, String additionalDetails) {
        String details = "inspectionId=" + inspectionId
                + ", decision=" + (locked ? "LOCKED" : "UNLOCKED")
                + ", reason=" + reason
                + ", exitCode=" + (result != null ? result.exitCode() : "unavailable")
                + ", rawPayload=" + RuntimeLogger.quoteRuntimeLogField(result != null ? result.stdout() : null)
                + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(result != null ? RuntimeLogger.sanitizeRcloneStderrForLog(result.stderr()) : null);
        if (additionalDetails != null && !additionalDetails.isBlank()) {
            details += ", " + additionalDetails;
        }
        RuntimeLogger.logRuntimeEvent(rootDir, locked ? "WARN" : "INFO", "lock.inspect.decision", details);
        return locked;
    }

    private static void logCloudLockRead(Path rootDir, String readId, String stage, CommandResult result) {
        RuntimeLogger.logRuntimeEvent(rootDir, result.exitCode() == 0 ? "DEBUG" : "WARN", "lock.read.result",
                "readId=" + readId + ", stage=" + stage + ", exitCode=" + result.exitCode()
                        + ", stdout=" + RuntimeLogger.quoteRuntimeLogField(result.stdout())
                        + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(RuntimeLogger.sanitizeRcloneStderrForLog(result.stderr())));
    }

    public static boolean reportLockPhaseFailure(Path rootDir, String level, String event,
                                                 String phase, String reason, CommandResult result) {
        RuntimeLogger.logRuntimeEvent(rootDir, level, event,
                "phase=" + phase + ", reason=" + reason
                        + ", exitCode=" + (result != null ? result.exitCode() : "unavailable")
                        + ", rawPayload=" + RuntimeLogger.quoteRuntimeLogField(result != null ? result.stdout() : null)
                        + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(result != null ? RuntimeLogger.sanitizeRcloneStderrForLog(result.stderr()) : null));
        return false;
    }

    private static boolean reportLockAcquireRefusal(Path rootDir, String phase, String reason,
                                                    CommandResult result) {
        return reportLockPhaseFailure(rootDir, "WARN", "lock.acquire.refused.detail", phase, reason, result);
    }

    private static boolean reportLockReleaseRefusal(Path rootDir, String phase, String reason,
                                                    CommandResult result) {
        return reportLockPhaseFailure(rootDir, "ERROR", "lock.release.refused.detail", phase, reason, result);
    }
}
