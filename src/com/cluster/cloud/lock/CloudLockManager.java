package com.cluster.cloud.lock;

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
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Manages distributed cloud-lock acquisition, heartbeat lease renewal, tombstones, and maintenance locking. */
public final class CloudLockManager {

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
                    && session.getState() == LeaseState.ACTIVE
                    && session.isLeaseValid();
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
                host, DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        Files.writeString(path, json, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    public static boolean isHostingSessionValidForLaunch(Path rootDir) {
        CloudLockLease session = currentSession;
        if (session != null) {
            if (session.getState() == LeaseState.LOST) {
                triggerFailStop(rootDir, "Hosting lease was already lost before Minecraft process launch.");
                return false;
            }
            if (!session.isLeaseValid()) {
                triggerFailStop(rootDir, "Lease expired before Minecraft process launch.");
                return false;
            }
        }
        Predicate<Path> checker = divergentMarkerChecker;
        if (checker != null) {
            return !checker.test(rootDir);
        }
        return rootDir == null || !Files.exists(rootDir.resolve(".lost_host_recovery.json"));
    }

    /**
     * Acquires a temporary maintenance cloud lock (when no hosting session is active), sustains it
     * with a daemon heartbeat loop during {@code task}, and verifies release afterward.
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
        boolean maintenanceLockAcquired = false;
        boolean maintenanceLockReleased = true;
        String maintenanceLockId = null;
        ScheduledExecutorService maintenanceHeartbeat = null;
        AtomicBoolean maintenanceLeaseLost = new AtomicBoolean(false);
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
                    if (!renewHostingLease(rootDir, rclone, b2Target, host)) {
                        maintenanceLeaseLost.set(true);
                    }
                }, heartbeatSeconds, heartbeatSeconds, TimeUnit.SECONDS);
            }
            value = task.execute(new MaintenanceContext(maintenanceLeaseLost));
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
                if (!heartbeatStopped || maintenanceLeaseLost.get() || session == null
                        || session.getState() != LeaseState.ACTIVE
                        || !session.isLeaseValid()) {
                    maintenanceLockReleased = false;
                    if (log != null) {
                        log.accept("Maintenance lock was retained because heartbeat or ownership was not verified.");
                    }
                } else {
                    maintenanceLockReleased = releaseCloudLock(rootDir, rclone, b2Target, maintenanceLockId);
                    if (maintenanceLockReleased) {
                        clearCurrentSession();
                        if (onLockReleased != null) {
                            onLockReleased.run();
                        }
                    } else if (log != null) {
                        log.accept("Maintenance lock release could not be verified; the cluster may remain locked until lease expiry.");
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
        CommandResult lsRes = ProcessRunner.runCommand(10, rootDir, rclone, "lsf", b2Target, "--files-only", "--include", "/cluster.lock", "--retries", "1");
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
    // layer is therefore unavailable on this provider. The current protocol narrows
    // the race window using: (1) UUID candidate tokens with quiescence delay and
    // read-back verification on acquisition, and (2) lease-expiry precondition
    // and post-write read-back on release. These provide best-effort protection
    // but cannot guarantee exclusion against adversarial or high-latency concurrent
    // writes. Production-safe distributed locking on B2 would require a separate
    // coordination service (e.g., a lock server, database, or a provider that
    // implements conditional object writes).
    // ---------------------------------------------------------------------------
    public static boolean isCloudLocked(Path rootDir, String rclone, String b2Target, int staleMin) {
        lastEmergencyReservationHost = null;
        lastEmergencyReservationResetAt = null;
        String inspectionId = UUID.randomUUID().toString().substring(0, 8);
        CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
        if (catRes.exitCode() == 0) {
            String out = catRes.stdout() != null ? catRes.stdout().trim() : "";
            if (out.isEmpty()) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload is empty or blank. Failing closed: Treating cluster as locked.");
                return reportCloudLockDecision(rootDir, inspectionId, catRes, true, "empty_payload", null);
            }
            MiniJson.JsonObject obj;
            try {
                obj = MiniJson.parseObjectStrict(out);
            } catch (Exception e) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload is malformed or unparseable JSON: " + catRes.stdout());
                System.err.println("  Failing closed: Treating cluster as locked to prevent world corruption.");
                return reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                        "malformed_json", "parseError=" + e.getClass().getSimpleName());
            }
            if (!obj.has("released") || !obj.has("host") || !obj.has("timestamp")) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload lacks mandatory schema fields ('released', 'host', 'timestamp'): " + catRes.stdout());
                System.err.println("  Failing closed: Treating cluster as locked to prevent world corruption.");
                return reportCloudLockDecision(rootDir, inspectionId, catRes, true, "missing_required_fields", null);
            }
            boolean released;
            try {
                released = obj.getStrictBoolean("released");
            } catch (MiniJson.ParseException pe) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock 'released' field is not a strict JSON boolean. Failing closed.");
                return reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                        "invalid_released_boolean", "parseError=" + pe.getMessage());
            }
            String activeHost = obj.getString("host");
            if (released) {
                return reportCloudLockDecision(rootDir, inspectionId, catRes, false, "released_tombstone",
                        "host=" + RuntimeLogger.quoteRuntimeLogField(activeHost));
            }
            if (obj.has("emergency")) {
                try {
                    if (obj.getStrictBoolean("emergency")) {
                        lastEmergencyReservationHost = activeHost;
                        lastEmergencyReservationResetAt = obj.getString("quota_reset_at");
                        return reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                                "persistent_emergency_reservation",
                                "host=" + RuntimeLogger.quoteRuntimeLogField(activeHost)
                                        + ", quotaResetAt=" + RuntimeLogger.quoteRuntimeLogField(lastEmergencyReservationResetAt));
                    }
                } catch (MiniJson.ParseException pe) {
                    System.err.println("[SPLIT-BRAIN GUARD] Cloud lock 'emergency' field is malformed. Failing closed.");
                    return reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                            "invalid_emergency_boolean", "parseError=" + pe.getMessage());
                }
            }
            if (activeHost == null || activeHost.trim().isEmpty()) {
                System.err.println("[SPLIT-BRAIN GUARD] Active cloud lock payload lacks host identification: " + catRes.stdout());
                System.err.println("  Failing closed: Treating cluster as locked to prevent world corruption.");
                return reportCloudLockDecision(rootDir, inspectionId, catRes, true, "missing_active_host", null);
            }
            String timestampStr = obj.getString("timestamp");
            try {
                Instant lastBeat = Instant.parse(timestampStr);
                long elapsedMinutes = Duration.between(lastBeat, Instant.now()).toMinutes();
                if (elapsedMinutes < staleMin) {
                    System.err.printf("[ABORT] Cannot sync: Server is actively hosted by '%s'!%n", activeHost);
                    System.err.printf("Active heartbeat was pulsed %d minutes ago. Wait until they finish and exit.%n", elapsedMinutes);
                    return reportCloudLockDecision(rootDir, inspectionId, catRes, true, "active_lease",
                            "host=" + RuntimeLogger.quoteRuntimeLogField(activeHost)
                                    + ", timestamp=" + RuntimeLogger.quoteRuntimeLogField(timestampStr)
                                    + ", elapsedMinutes=" + elapsedMinutes
                                    + ", staleTimeoutMinutes=" + staleMin);
                } else {
                    // Heartbeat expired, lock is stale and therefore eligible for reclamation
                    return reportCloudLockDecision(rootDir, inspectionId, catRes, false, "stale_lease",
                            "host=" + RuntimeLogger.quoteRuntimeLogField(activeHost)
                                    + ", timestamp=" + RuntimeLogger.quoteRuntimeLogField(timestampStr)
                                    + ", elapsedMinutes=" + elapsedMinutes
                                    + ", staleTimeoutMinutes=" + staleMin);
                }
            } catch (Exception e) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock timestamp is malformed: " + timestampStr + ". Failing closed.");
                return reportCloudLockDecision(rootDir, inspectionId, catRes, true, "invalid_timestamp",
                        "host=" + RuntimeLogger.quoteRuntimeLogField(activeHost)
                                + ", timestamp=" + RuntimeLogger.quoteRuntimeLogField(timestampStr)
                                + ", parseError=" + e.getClass().getSimpleName());
            }
        }

        // Fail-Closed Guard: If reading the cloud lock failed due to network outage, quota exceeded,
        // or auth error (anything OTHER than an authentic 404/not found), we MUST fail closed and
        // treat the cluster as locked to prevent blind overwrites during cloud outages.
        if (!isExplicitNotFound(catRes)) {
            System.err.println("[SPLIT-BRAIN GUARD] Cannot verify cloud lock status due to network or quota error: "
                    + (catRes.stderr() != null && !catRes.stderr().isEmpty() ? catRes.stderr() : "Exit code " + catRes.exitCode()));
            System.err.println("  Failing closed: Treating cluster as locked to prevent world corruption.");
            return reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                    "cloud_read_error", "staleTimeoutMinutes=" + staleMin);
        }

        return reportCloudLockDecision(rootDir, inspectionId, catRes, false, "lock_not_found", null);
    }

    public static String readLockHost(Path rootDir, String rclone, String b2Target) {
        CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
        if (catRes.exitCode() == 0 && !catRes.stdout().isEmpty()) {
            MiniJson.JsonObject obj = MiniJson.parseObject(catRes.stdout());
            if (obj != null) {
                boolean released;
                try {
                    released = obj.getStrictBoolean("released");
                } catch (MiniJson.ParseException pe) {
                    System.err.println("[SPLIT-BRAIN GUARD] Cloud lock 'released' field is malformed. Sync blocked.");
                    return "Active Peer";
                }
                String activeHost = obj.getString("host");
                if (!released && activeHost != null && !activeHost.isEmpty()) {
                    return activeHost;
                }
            }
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
        CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
        if (catRes.exitCode() == 0) {
            String out = catRes.stdout() != null ? catRes.stdout().trim() : "";
            if (out.isEmpty()) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload is empty or blank. Acquisition aborted to prevent concurrent hosting.");
                return reportLockAcquireRefusal(rootDir, "initial_read", "empty_payload", catRes);
            }
            MiniJson.JsonObject obj;
            try {
                obj = MiniJson.parseObjectStrict(out);
            } catch (Exception e) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload is malformed or unparseable JSON: " + catRes.stdout());
                System.err.println("Lock acquisition aborted to prevent duplicate concurrent hosting!");
                return reportLockAcquireRefusal(rootDir, "initial_read",
                        "malformed_json:" + e.getClass().getSimpleName(), catRes);
            }
            if (!obj.has("released") || !obj.has("host") || !obj.has("timestamp")) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload lacks mandatory schema fields ('released', 'host', 'timestamp'): " + catRes.stdout());
                System.err.println("Lock acquisition aborted to prevent duplicate concurrent hosting!");
                return reportLockAcquireRefusal(rootDir, "initial_read", "missing_required_fields", catRes);
            }
            boolean released;
            try {
                released = obj.getStrictBoolean("released");
            } catch (MiniJson.ParseException pe) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock 'released' field is malformed. Read-locked to avoid split-brain.");
                return reportLockAcquireRefusal(rootDir, "initial_read", "invalid_released_boolean", catRes);
            }
            String activeHost = obj.getString("host");
            if (!released) {
                if (activeHost == null || activeHost.trim().isEmpty()) {
                    System.err.println("[SPLIT-BRAIN GUARD] Active cloud lock payload lacks host identification. Acquisition aborted.");
                    return reportLockAcquireRefusal(rootDir, "initial_read", "missing_active_host", catRes);
                }
                if (obj.has("emergency")) {
                    try {
                        if (obj.getStrictBoolean("emergency")) {
                            lastEmergencyReservationHost = activeHost;
                            lastEmergencyReservationResetAt = obj.getString("quota_reset_at");
                            System.err.printf("[EMERGENCY RESERVATION] Cluster is persistently reserved by '%s'.%n", activeHost);
                            return reportLockAcquireRefusal(rootDir, "initial_read",
                                    "persistent_emergency_reservation", catRes);
                        }
                    } catch (MiniJson.ParseException pe) {
                        System.err.println("[SPLIT-BRAIN GUARD] Cloud lock 'emergency' field is malformed. Acquisition aborted.");
                        return reportLockAcquireRefusal(rootDir, "initial_read", "invalid_emergency_boolean", catRes);
                    }
                }
                String timestampStr = obj.getString("timestamp");
                try {
                    Instant lastBeat = Instant.parse(timestampStr);
                    long elapsedMinutes = Duration.between(lastBeat, Instant.now()).toMinutes();
                    if (elapsedMinutes < staleMin) {
                        System.err.printf("[ABORT] Server actively hosted by: %s%n", activeHost);
                        System.err.printf("Active heartbeat was pulsed %d minutes ago.%n", elapsedMinutes);
                        return reportLockAcquireRefusal(rootDir, "initial_read",
                                "active_lease host=" + activeHost
                                        + " timestamp=" + timestampStr
                                        + " elapsedMinutes=" + elapsedMinutes
                                        + " staleTimeoutMinutes=" + staleMin,
                                catRes);
                    } else {
                        System.out.printf("[WARN] Host '%s' heartbeat expired (%d min elapsed). Reclaiming cloud lock...%n", activeHost, elapsedMinutes);
                    }
                } catch (Exception e) {
                    System.err.println("[SPLIT-BRAIN GUARD] Unparseable lock timestamp: " + timestampStr + ". Acquisition aborted.");
                    return reportLockAcquireRefusal(rootDir, "initial_read",
                            "invalid_timestamp:" + timestampStr, catRes);
                }
            }
        } else if (catRes.exitCode() != 0) {
            if (!isExplicitNotFound(catRes)) {
                System.err.println("[SPLIT-BRAIN GUARD] Cannot verify cloud lock status due to network or cloud error: " + (catRes.stderr().isEmpty() ? "Exit code " + catRes.exitCode() : catRes.stderr()));
                System.err.println("Lock acquisition aborted to prevent duplicate concurrent hosting!");
                return reportLockAcquireRefusal(rootDir, "initial_read", "cloud_read_error", catRes);
            }
        }
        // 2. Fenced Write: Generate unique cryptographic candidate token
        String candidateLockId = UUID.randomUUID().toString();
        System.out.println("[Split-Brain Guard] Publishing fenced lock candidate (ID: " + candidateLockId.substring(0, 8) + ")...");
        CommandResult writeRes = writeCloudHeartbeat(rootDir, rclone, b2Target, host, candidateLockId);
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
        } catch (InterruptedException ignored) {}

        // 4. Authoritative Read-Back Verification
        CommandResult verifyRes = readCloudLock(rootDir, rclone, b2Target);
        if (verifyRes.exitCode() != 0 || verifyRes.stdout() == null || verifyRes.stdout().isEmpty()) {
            System.err.println("[SPLIT-BRAIN GUARD] Verification read-back failed. Standing down to prevent split-brain.");
            return reportLockAcquireRefusal(rootDir, "readback", "verification_read_failed", verifyRes);
        }

        MiniJson.JsonObject vObj;
        try {
            vObj = MiniJson.parseObjectStrict(verifyRes.stdout());
        } catch (Exception e) {
            System.err.println("[SPLIT-BRAIN GUARD] Verification read-back returned unparseable JSON: " + verifyRes.stdout());
            return reportLockAcquireRefusal(rootDir, "readback",
                    "malformed_json:" + e.getClass().getSimpleName(), verifyRes);
        }

        if (!vObj.has("released") || !vObj.has("host") || !vObj.has("lock_id") || !vObj.has("timestamp")) {
            System.err.println("[SPLIT-BRAIN GUARD] Verification read-back lacks mandatory lock fields.");
            return reportLockAcquireRefusal(rootDir, "readback", "missing_required_fields", verifyRes);
        }
        boolean confirmedReleased;
        try {
            confirmedReleased = vObj.getStrictBoolean("released");
            Instant.parse(vObj.getString("timestamp"));
        } catch (Exception e) {
            System.err.println("[SPLIT-BRAIN GUARD] Verification read-back contains malformed lock fields.");
            return reportLockAcquireRefusal(rootDir, "readback",
                    "invalid_lock_fields:" + e.getClass().getSimpleName(), verifyRes);
        }

        String confirmedHost = vObj.getString("host");
        String confirmedLockId = vObj.getString("lock_id");

        boolean won = !confirmedReleased
                && candidateLockId.equals(confirmedLockId)
                && host.equals(confirmedHost);
        if (!won) {
            System.err.println("\n========================================================");
            System.err.println("[SPLIT-BRAIN GUARD] CONCURRENCY COLLISION DETECTED!");
            System.err.printf("  Our candidate lock (%s, ID: %s) was overwritten%n", host, candidateLockId.substring(0, 8));
            System.err.printf("  Authoritative cloud lock belongs to: %s (ID: %s)%n", confirmedHost, confirmedLockId != null ? confirmedLockId : "legacy");
            System.err.println("  Launch aborted cleanly to protect world integrity.");
            System.err.println("========================================================\n");
            return reportLockAcquireRefusal(rootDir, "readback",
                    "candidate_superseded expectedHost=" + host
                            + " expectedLockId=" + ClusterUtils.shortLockId(candidateLockId)
                            + " actualHost=" + confirmedHost
                            + " actualLockId=" + ClusterUtils.shortLockId(confirmedLockId)
                            + " released=" + confirmedReleased,
                    verifyRes);
        }

        activeLockId = candidateLockId;
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.acquire.quiescence.complete",
                "lockId=" + ClusterUtils.shortLockId(candidateLockId));
        // Instantiate and activate explicit hosting lease
        currentSession = new CloudLockLease(candidateLockId, host, staleMin, heartbeatSeconds);
        System.out.println("Cloud lock successfully acquired and verified by: " + host + " (ID: " + activeLockId.substring(0, 8) + ")");
        return true;
    }

    public static boolean releaseCloudLock(Path rootDir, String rclone, String b2Target) {
        return releaseCloudLock(rootDir, rclone, b2Target, activeLockId);
    }

    public static boolean releaseCloudLock(Path rootDir, String rclone, String b2Target, String expectedLockId) {
        return releaseCloudLock(rootDir, rclone, b2Target, expectedLockId, false);
    }

    public static boolean releaseCloudLock(Path rootDir, String rclone, String b2Target,
                                           String expectedLockId, boolean allowEmergencyRelease) {
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.release.begin",
                "lockId=" + ClusterUtils.shortLockId(expectedLockId) + ", emergency=" + allowEmergencyRelease);
        boolean released;
        synchronized (heartbeatExecutionLock) {
            released = releaseCloudLockInternal(rootDir, rclone, b2Target, expectedLockId, allowEmergencyRelease);
        }
        RuntimeLogger.logRuntimeEvent(rootDir, released ? "INFO" : "ERROR",
                released ? "lock.release.verified" : "lock.release.failed",
                "lockId=" + ClusterUtils.shortLockId(expectedLockId) + ", emergency=" + allowEmergencyRelease);
        return released;
    }

    private static boolean releaseCloudLockInternal(Path rootDir, String rclone, String b2Target,
                                                    String expectedLockId, boolean allowEmergencyRelease) {
        CloudLockLease session = currentSession;
        if (session != null && session.getState() == LeaseState.LOST) {
            System.err.println("[STALE-HOST GUARD] Refusing to release cloud lock: Session is permanently LOST. The remote lock may belong to a successor host.");
            return reportLockReleaseRefusal(rootDir, "ownership_check", "hosting_session_lost", null);
        }

        String currentHeldLock = activeLockId;
        String lockToCheck = (expectedLockId != null && !expectedLockId.isEmpty()) ? expectedLockId : currentHeldLock;

        int staleMin = 12;
        if (rootDir != null) {
            Path cfg = rootDir.resolve("config.json");
            if (Files.exists(cfg)) {
                try {
                    staleMin = ClusterUtils.extractJsonInt(Files.readString(cfg), "stale_timeout_minutes", 12);
                } catch (Exception ignored) {}
            }
        }

        CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
        if (catRes.exitCode() == 0) {
            String out = catRes.stdout() != null ? catRes.stdout().trim() : "";
            if (out.isEmpty()) {
                System.err.println("[SAFETY GUARD] Cloud lock payload is empty. Release aborted to prevent clobbering indeterminate state.");
                return reportLockReleaseRefusal(rootDir, "initial_read", "empty_payload", catRes);
            }

            MiniJson.JsonObject obj;
            try {
                obj = MiniJson.parseObjectStrict(out);
            } catch (Exception e) {
                System.err.println("[SAFETY GUARD] Cloud lock payload is malformed or unparseable JSON: " + out);
                return reportLockReleaseRefusal(rootDir, "initial_read",
                        "malformed_json:" + e.getClass().getSimpleName(), catRes);
            }

            if (!obj.has("released") || !obj.has("host") || !obj.has("timestamp")) {
                System.err.println("[SAFETY GUARD] Cloud lock payload lacks mandatory schema fields ('released', 'host', 'timestamp'): " + out);
                return reportLockReleaseRefusal(rootDir, "initial_read", "missing_required_fields", catRes);
            }

            boolean released;
            try {
                released = obj.getStrictBoolean("released");
            } catch (MiniJson.ParseException pe) {
                System.err.println("[SAFETY GUARD] Cloud lock 'released' field is malformed. Release aborted.");
                return reportLockReleaseRefusal(rootDir, "initial_read", "invalid_released_boolean", catRes);
            }
            if (released) {
                String releasedLockId = obj.getString("lock_id");
                String releasedHost = obj.getString("host");
                String releasedTimestamp = obj.getString("timestamp");
                boolean validReleasedTimestamp;
                try {
                    Instant.parse(releasedTimestamp);
                    validReleasedTimestamp = true;
                } catch (Exception e) {
                    validReleasedTimestamp = false;
                }
                if (lockToCheck != null && lockToCheck.equals(releasedLockId)
                        && "".equals(releasedHost) && validReleasedTimestamp) {
                    activeLockId = null;
                    clearCurrentSession();
                    return true;
                }
                System.err.println("[SAFETY GUARD] Remote tombstone is malformed or its identity does not match the requested release.");
                return reportLockReleaseRefusal(rootDir, "initial_read",
                        "existing_tombstone_identity_mismatch", catRes);
            }

            String cloudLockId = obj.getString("lock_id");
            String cloudHost = obj.getString("host");
            String cloudTimestamp = obj.getString("timestamp");
            boolean emergencyReservation = false;
            if (obj.has("emergency")) {
                try {
                    emergencyReservation = obj.getStrictBoolean("emergency");
                } catch (MiniJson.ParseException pe) {
                    System.err.println("[SAFETY GUARD] Cloud lock 'emergency' field is malformed. Release aborted.");
                    return reportLockReleaseRefusal(rootDir, "initial_read",
                            "invalid_emergency_boolean", catRes);
                }
            }
            if (emergencyReservation && !allowEmergencyRelease) {
                System.err.println("[EMERGENCY RESERVATION] Refusing to release persistent reservation before a verified final push.");
                return reportLockReleaseRefusal(rootDir, "ownership_check",
                        "emergency_release_not_authorized", catRes);
            }

            if (lockToCheck != null && !lockToCheck.isEmpty()) {
                if (cloudLockId != null && !cloudLockId.isEmpty()) {
                    if (!cloudLockId.equals(lockToCheck)) {
                        System.err.printf("[SAFETY GUARD] Refusing to release foreign cloud lock! (Our lock: %s, Cloud lock: %s)%n",
                                lockToCheck.length() > 8 ? lockToCheck.substring(0, 8) : lockToCheck,
                                cloudLockId.length() > 8 ? cloudLockId.substring(0, 8) : cloudLockId);
                        return reportLockReleaseRefusal(rootDir, "ownership_check",
                                "foreign_lock_id cloudHost=" + cloudHost
                                        + " cloudLockId=" + ClusterUtils.shortLockId(cloudLockId),
                                catRes);
                    }
                } else if (cloudHost != null && !cloudHost.trim().isEmpty()) {
                    if (!cloudHost.equalsIgnoreCase(ClusterUtils.getHostName())) {
                        System.err.printf("[SAFETY GUARD] Refusing to release legacy foreign cloud lock held by '%s'!%n", cloudHost);
                        return reportLockReleaseRefusal(rootDir, "ownership_check",
                                "foreign_legacy_host host=" + cloudHost, catRes);
                    }
                } else {
                    System.err.println("[SAFETY GUARD] Active cloud lock lacks ownership identification. Release aborted.");
                    return reportLockReleaseRefusal(rootDir, "ownership_check",
                            "active_lock_missing_owner_identity", catRes);
                }
            } else {
                System.err.println("[SAFETY GUARD] Refusing to release active cloud lock without holding a valid lock ID.");
                return reportLockReleaseRefusal(rootDir, "ownership_check",
                        "no_local_lock_id", catRes);
            }

            // Distributed Lease Expiration Precondition:
            // If the remote lock has expired (>= staleMin), another host may have reclaimed the lease.
            // Withhold tombstone write to prevent clobbering the successor host's lock.
            if (!emergencyReservation && cloudTimestamp != null && !cloudTimestamp.isEmpty()) {
                try {
                    Instant lockTime = Instant.parse(cloudTimestamp);
                    long elapsedMinutes = Duration.between(lockTime, Instant.now()).toMinutes();
                    if (elapsedMinutes >= staleMin) {
                        System.err.printf("[SAFETY GUARD] Local lease has expired (%d min >= %d min threshold). Withholding tombstone release to protect successor hosts.%n",
                                elapsedMinutes, staleMin);
                        return reportLockReleaseRefusal(rootDir, "lease_check",
                                "lease_expired elapsedMinutes=" + elapsedMinutes
                                        + " staleTimeoutMinutes=" + staleMin
                                        + " timestamp=" + cloudTimestamp,
                                catRes);
                    }
                } catch (Exception e) {
                    System.err.println("[SAFETY GUARD] Cloud lock timestamp unparseable: " + cloudTimestamp + ". Release aborted.");
                    return reportLockReleaseRefusal(rootDir, "lease_check",
                            "invalid_timestamp:" + cloudTimestamp, catRes);
                }
            }
        } else {
            if (!isExplicitNotFound(catRes)) {
                System.err.println("[SAFETY GUARD] Cannot verify cloud lock ownership due to cloud or network error: " +
                        (catRes.stderr() != null && !catRes.stderr().isEmpty() ? catRes.stderr() : "Exit code " + catRes.exitCode()));
                System.err.println("Lock release aborted to prevent overwriting an unknown remote state.");
                return reportLockReleaseRefusal(rootDir, "initial_read", "cloud_read_error", catRes);
            }
        }

        String tombstoneId = lockToCheck != null ? lockToCheck : "";
        String tombstone = String.format("{\"host\":\"\",\"lock_id\":\"%s\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}", tombstoneId);
        // NOTE: Backblaze B2 does not support conditional PutObject (If-Match / If-None-Match).
        // The tombstone is therefore written unconditionally. The race window is narrowed by the
        // ownership check and lease-expiry precondition above, plus post-write read-back below,
        // but cannot be fully closed at the storage layer. See PROVIDER LIMITATION comment above.
        CommandResult res = ProcessRunner.runCommandWithInput(15, tombstone, rootDir, rclone, "rcat", b2Target + "/cluster.lock",
                "--s3-no-head", "--s3-no-head-object");
        if (res.exitCode() != 0) {
            System.err.println("[SAFETY GUARD] Failed to write tombstone to Backblaze B2 (Exit code " + res.exitCode() + "): " + res.stderr());
            return reportLockReleaseRefusal(rootDir, "tombstone_write", "cloud_write_error", res);
        }
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.release.tombstone.written",
                "lockId=" + ClusterUtils.shortLockId(tombstoneId));

        // Post-Release Read-Back Verification: ensure tombstone write was observed and not clobbered
        CommandResult verifyRes = readCloudLock(rootDir, rclone, b2Target);
        if (verifyRes.exitCode() != 0) {
            System.err.println("[SAFETY GUARD] Post-release verification failed due to remote read error: " +
                    (verifyRes.stderr() != null && !verifyRes.stderr().isEmpty() ? verifyRes.stderr() : "Exit code " + verifyRes.exitCode()));
            return reportLockReleaseRefusal(rootDir, "readback", "verification_read_error", verifyRes);
        }
        if (verifyRes.stdout() == null || verifyRes.stdout().trim().isEmpty()) {
            System.err.println("[SAFETY GUARD] Post-release verification failed: remote lock payload is empty.");
            return reportLockReleaseRefusal(rootDir, "readback", "empty_verification_payload", verifyRes);
        }
        MiniJson.JsonObject vObj;
        try {
            vObj = MiniJson.parseObjectStrict(verifyRes.stdout());
        } catch (Exception e) {
            System.err.println("[SAFETY GUARD] Post-release verification failed: remote lock JSON is unparseable (" + e.getMessage() + ").");
            return reportLockReleaseRefusal(rootDir, "readback",
                    "malformed_json:" + e.getClass().getSimpleName(), verifyRes);
        }
        if (!vObj.has("released") || !vObj.has("host") || !vObj.has("lock_id") || !vObj.has("timestamp")) {
            System.err.println("[SAFETY GUARD] Post-release verification failed: remote lock lacks mandatory tombstone fields.");
            return reportLockReleaseRefusal(rootDir, "readback", "missing_required_fields", verifyRes);
        }
        boolean vReleased;
        try {
            vReleased = vObj.getStrictBoolean("released");
            Instant.parse(vObj.getString("timestamp"));
        } catch (MiniJson.ParseException pe) {
            System.err.println("[SAFETY GUARD] Post-release verification found malformed 'released' field.");
            return reportLockReleaseRefusal(rootDir, "readback", "invalid_released_boolean", verifyRes);
        } catch (Exception e) {
            System.err.println("[SAFETY GUARD] Post-release verification found malformed timestamp.");
            return reportLockReleaseRefusal(rootDir, "readback", "invalid_timestamp", verifyRes);
        }
        String vLockId = vObj.getString("lock_id");
        if (!vReleased || !"".equals(vObj.getString("host"))) {
            System.err.printf("[SAFETY GUARD] Post-release verification failed: remote lock is not released (held by: %s, ID: %s).%n",
                    vObj.getString("host"), vLockId);
            return reportLockReleaseRefusal(rootDir, "readback", "remote_lock_still_active", verifyRes);
        }
        if (!tombstoneId.equals(vLockId)) {
            System.err.printf("[SAFETY GUARD] Post-release verification failed: tombstone lock ID '%s' was overwritten by competing ID '%s'.%n",
                    tombstoneId, vLockId);
            return reportLockReleaseRefusal(rootDir, "readback",
                    "tombstone_superseded expectedLockId=" + ClusterUtils.shortLockId(tombstoneId)
                            + " actualLockId=" + ClusterUtils.shortLockId(vLockId),
                    verifyRes);
        }
        activeLockId = null;
        clearCurrentSession();
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "lock.release.readback.verified",
                "lockId=" + ClusterUtils.shortLockId(tombstoneId) + ", released=true");
        return true;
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
        String lockJson = String.format("{\"host\":\"%s\",\"lock_id\":\"%s\",\"released\":false,\"timestamp\":\"%s\"}",
                host, lockId, DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        return ProcessRunner.runCommandWithInput(15, lockJson, rootDir, rclone, "rcat", b2Target + "/cluster.lock", "--s3-no-head", "--s3-no-head-object");
    }

    /**
     * Executes a verified heartbeat cycle for the active hosting lease.
     * Enforces that:
     * 1. Lease is not already LOST.
     * 2. Remote lock is read and strictly verified to still match our active lock ID.
     * 3. An interleaved or foreign lock immediately transitions the lease to LOST and triggers fail-stop.
     * 4. Heartbeat write is executed and then verified via read-back.
     * 5. Only upon successful verification is the lease deadline refreshed.
     * 6. Transient network/read errors do NOT immediately mark LOST if within the lease safety window,
     *    but once the monotonic deadline elapses, fail-stop is triggered permanently.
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
            // If no lease object, check legacy activeLockId fallback
            if (activeLockId == null || activeLockId.isEmpty()) {
                System.err.println("[SAFETY GUARD] No active hosting session or lock ID to renew.");
                return false;
            }
            CommandResult res = writeCloudHeartbeat(rootDir, rclone, b2Target, host, activeLockId);
            return res.exitCode() == 0;
        }

        if (session.getState() == LeaseState.LOST) {
            System.err.println("[STALE-HOST GUARD] Cannot renew lease: Session is permanently LOST.");
            return false;
        }

        // Check if deadline already elapsed locally
        if (!session.isLeaseValid()) {
            triggerFailStop(rootDir, "Local lease deadline elapsed prior to heartbeat cycle.");
            return false;
        }

        String ourLockId = session.getLockId();

        // Step 1: Pre-renewal remote verification
        CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
        if (catRes.exitCode() == 0) {
            String out = catRes.stdout() != null ? catRes.stdout().trim() : "";
            if (out.isEmpty()) {
                triggerFailStop(rootDir, "Cloud lock object is empty during heartbeat check.");
                return false;
            }
            MiniJson.JsonObject obj;
            try {
                obj = MiniJson.parseObjectStrict(out);
            } catch (Exception e) {
                triggerFailStop(rootDir, "Cloud lock object is malformed JSON during heartbeat check.");
                return false;
            }

            if (!obj.has("lock_id") || !obj.has("released") || !obj.has("host") || !obj.has("timestamp")) {
                triggerFailStop(rootDir, "Cloud lock object missing mandatory schema fields during heartbeat check.");
                return false;
            }

            boolean released;
            try {
                released = obj.getStrictBoolean("released");
                Instant.parse(obj.getString("timestamp"));
            } catch (Exception pe) {
                triggerFailStop(rootDir, "Cloud lock 'released' or 'timestamp' field is malformed JSON.");
                return false;
            }
            String remoteLockId = obj.getString("lock_id");
            String remoteHost = obj.getString("host");

            if (released) {
                triggerFailStop(rootDir, "Cloud lock has been marked released by an external process.");
                return false;
            }

            // Strict ownership check: lock ID must match our lease
            if (remoteLockId == null || !ourLockId.equals(remoteLockId) || remoteHost == null || remoteHost.trim().isEmpty()) {
                triggerFailStop(rootDir, String.format("Cloud lock owned by foreign lock ID '%s' (ours: '%s', host: '%s')",
                        remoteLockId, ourLockId, remoteHost));
                return false;
            }
        } else {
            if (isExplicitNotFound(catRes)) {
                triggerFailStop(rootDir, "Cloud lock object was deleted/missing from cloud storage.");
                return false;
            }
            // Transient cloud/network error during read: do not renew deadline, check if deadline exceeded
            System.err.println("[WARN] Heartbeat pre-check read failed: " + catRes.stderr());
            if (!session.isLeaseValid()) {
                triggerFailStop(rootDir, "Lease deadline elapsed during cloud read failure: " + catRes.stderr());
                return false;
            }
            return false;
        }

        // Step 2: Write refreshed heartbeat
        CommandResult writeRes = writeCloudHeartbeat(rootDir, rclone, b2Target, host, ourLockId);
        if (writeRes.exitCode() != 0) {
            System.err.println("[WARN] Heartbeat write failed (Code " + writeRes.exitCode() + "): " + writeRes.stderr());
            if (!session.isLeaseValid()) {
                triggerFailStop(rootDir, "Lease deadline elapsed following heartbeat write failure.");
            }
            return false;
        }

        // Step 3: Authoritative read-back verification
        CommandResult verifyRes = readCloudLock(rootDir, rclone, b2Target);
        if (verifyRes.exitCode() != 0 || verifyRes.stdout() == null || verifyRes.stdout().trim().isEmpty()) {
            System.err.println("[WARN] Heartbeat read-back verification failed: " + verifyRes.stderr());
            if (!session.isLeaseValid()) {
                triggerFailStop(rootDir, "Lease deadline elapsed during read-back verification failure.");
            }
            return false;
        }

        MiniJson.JsonObject vObj;
        try {
            vObj = MiniJson.parseObjectStrict(verifyRes.stdout());
        } catch (Exception e) {
            triggerFailStop(rootDir, "Heartbeat read-back returned corrupt JSON.");
            return false;
        }

        if (!vObj.has("lock_id") || !vObj.has("host") || !vObj.has("timestamp") || !vObj.has("released")) {
            triggerFailStop(rootDir, "Heartbeat read-back lacks mandatory lock fields.");
            return false;
        }

        boolean vReleased;
        try {
            vReleased = vObj.getStrictBoolean("released");
            Instant.parse(vObj.getString("timestamp"));
        } catch (Exception pe) {
            triggerFailStop(rootDir, "Heartbeat read-back has malformed lock fields.");
            return false;
        }

        String vLockId = vObj.getString("lock_id");
        String vHost = vObj.getString("host");
        if (vReleased || !ourLockId.equals(vLockId) || vHost.trim().isEmpty()) {
            triggerFailStop(rootDir, String.format("Heartbeat was clobbered by competing write (remote ID: '%s', host: '%s', released: %b)",
                    vLockId, vHost, vReleased));
            return false;
        }

        // Successfully verified ownership
        boolean updated = session.updateVerifiedHeartbeat();
        if (updated) {
            System.out.println("[Heartbeat] Verified ownership & extended lease for lock ID: " + ourLockId.substring(0, Math.min(8, ourLockId.length())));
            return true;
        } else {
            triggerFailStop(rootDir, "Lease deadline expired before verified heartbeat could be recorded.");
            return false;
        }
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
