package com.cluster.app;

import com.cluster.cloud.lock.CloudLockLease;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.lock.EmergencyModeFileState;
import com.cluster.cloud.lock.LeaseState;
import com.cluster.cloud.lock.RemoteStopService;
import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.server.HostMotd;
import com.cluster.server.PaperFlushMonitor;
import com.cluster.server.PlayitService;
import com.cluster.util.ClusterUtils;
import com.cluster.util.ProcessRunner;
import com.cluster.util.RuntimeLogger;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Coordinates idempotent hosting-session termination, stale-host fail-stop shutdowns,
 * local divergent-world recovery quarantining, and final world push / lock release cleanup.
 */
public final class ServerKiller {

    public static final String DIVERGENT_MARKER_FILE = ".lost_host_recovery.json";

    private static ScheduledExecutorService heartbeatScheduler;
    private static volatile boolean isShuttingDown = false;
    private static final AtomicBoolean cleanupExecuted = new AtomicBoolean(false);
    private static final AtomicBoolean failStopDispatched = new AtomicBoolean(false);
    private static final AtomicBoolean gracefulStopRequested = new AtomicBoolean(false);
    private static Thread shutdownHookThread = null;
    private static Process activeMcProcess = null;
    private static Process activePlayitProcess = null;
    private static BufferedWriter activeMcStdin = null;
    private static volatile Instant finalFlushConfirmedAt = null;
    private static volatile Consumer<String> activeFailStopListener = null;

    static {
        CloudLockManager.registerFailStopHandler(ServerKiller::failStopActiveHosting);
        CloudLockManager.registerDivergentMarkerChecker(ServerKiller::hasDivergentMarker);
    }

    private ServerKiller() {}

    public static void prepareNewLaunchSession() {
        CloudLockManager.registerFailStopHandler(ServerKiller::failStopActiveHosting);
        CloudLockManager.registerDivergentMarkerChecker(ServerKiller::hasDivergentMarker);
        CloudLockManager.clearCurrentSession();
        CloudLockManager.setActiveLockId(null);
        cleanupExecuted.set(false);
        isShuttingDown = false;
        CloudSyncService.setShuttingDown(false);
        failStopDispatched.set(false);
        gracefulStopRequested.set(false);
        finalFlushConfirmedAt = null;
        RemoteStopService.resetSessionState();
        clearActiveRuntimeProcesses();
    }

    public static void prepareNewLaunchSession(Path rootDir) {
        prepareNewLaunchSession();
        PaperFlushMonitor.clearForWorkspace(rootDir);
    }

    public static boolean isShuttingDown() {
        return isShuttingDown;
    }

    public static void registerHeartbeatScheduler(ScheduledExecutorService scheduler) {
        heartbeatScheduler = scheduler;
    }

    public static void registerShutdownHook(Thread hook) {
        shutdownHookThread = hook;
        if (hook != null) {
            Runtime.getRuntime().addShutdownHook(hook);
        }
    }

    public static Process getActiveMcProcess() {
        return activeMcProcess;
    }

    public static BufferedWriter getActiveMcStdin() {
        return activeMcStdin;
    }

    public static boolean requestGracefulStop(Path rootDir, Process mcProcess, BufferedWriter mcStdin) {
        if (mcProcess == null || !mcProcess.isAlive() || mcStdin == null
                || !gracefulStopRequested.compareAndSet(false, true)) {
            return false;
        }

        PaperFlushMonitor monitor = PaperFlushMonitor.getForWorkspace(rootDir);
        try {
            if (monitor != null && !monitor.isServerReady()) {
                RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "shutdown.flush.skipped",
                        "reason=server_still_booting");
                System.out.println("[Shutdown] PaperMC is still booting; issuing stop directly without save-all flush.");
                return true;
            }
            if (monitor != null) {
                monitor.beginFlushAttempt();
            }
            synchronized (mcStdin) {
                mcStdin.write("save-all flush\n");
                mcStdin.flush();
            }

            if (monitor != null) {
                PaperFlushMonitor.FlushResult result = monitor.awaitCompletion(PaperFlushMonitor.DEFAULT_FLUSH_TIMEOUT_MS);
                if (result.confirmed() && result.confirmedAt() != null) {
                    finalFlushConfirmedAt = result.confirmedAt();
                    RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "shutdown.flush.confirmed",
                            "timestamp=" + DateTimeFormatter.ISO_INSTANT.format(result.confirmedAt()));
                } else {
                    RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "shutdown.flush.unconfirmed",
                            "detail=" + RuntimeLogger.quoteRuntimeLogField(result.detail()));
                    System.err.println("[Shutdown] Paper did not confirm the final save; the upload will use an unconfirmed/offline timestamp.");
                }
            } else {
                RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "shutdown.flush.unconfirmed",
                        "reason=no_flush_monitor");
            }
        } catch (Exception e) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "shutdown.flush.exception",
                    "detail=" + RuntimeLogger.quoteRuntimeLogField(e.getMessage()));
            System.err.println("[Shutdown] Could not confirm the final Paper save: " + e.getMessage());
        } finally {
            if (monitor != null) {
                monitor.clearPending();
            }
            try {
                synchronized (mcStdin) {
                    mcStdin.write("stop\n");
                    mcStdin.flush();
                }
            } catch (IOException e) {
                RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "shutdown.stop.command_failed",
                        "detail=" + RuntimeLogger.quoteRuntimeLogField(e.getMessage()));
            }
        }
        return true;
    }

    public static void registerActivePlayitProcess(Process playitProcess) {
        activePlayitProcess = playitProcess;
    }

    public static void registerActiveMcProcess(Process mcProcess, BufferedWriter mcStdin) {
        activeMcProcess = mcProcess;
        activeMcStdin = mcStdin;
    }

    public static void registerFailStopListener(Consumer<String> listener) {
        activeFailStopListener = listener;
        failStopDispatched.set(false);
    }

    public static void clearActiveRuntimeProcesses() {
        activeMcProcess = null;
        activePlayitProcess = null;
        activeMcStdin = null;
        activeFailStopListener = null;
    }

    public static boolean hasDivergentMarker(Path rootDir) {
        if (rootDir == null) return false;
        if (Files.exists(rootDir.resolve(DIVERGENT_MARKER_FILE))) return true;
        return ClusterSessionState.inspect(rootDir).session().supersededByForceUnlock();
    }

    public static void markLocalWorldDivergent(Path rootDir, String reason, String lockId) {
        if (rootDir == null) return;
        try {
            Path marker = rootDir.resolve(DIVERGENT_MARKER_FILE);
            String json = String.format("{\"lost_at\":\"%s\",\"reason\":\"%s\",\"lock_id\":\"%s\",\"base_generation\":%d}",
                    DateTimeFormatter.ISO_INSTANT.format(Instant.now()),
                    ClusterUtils.escapeJsonString(reason != null ? reason : "Lease expired or superseded"),
                    ClusterUtils.escapeJsonString(lockId != null ? lockId : ""),
                    ClusterManifest.readLocalGeneration(rootDir));
            Files.writeString(marker, json, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            System.err.println("[RECOVERY] Marked local world as non-authoritative divergent copy in " + DIVERGENT_MARKER_FILE);
        } catch (Exception e) {
            System.err.println("[WARN] Failed to write divergent marker: " + e.getMessage());
        }
    }

    public static void clearDivergentMarker(Path rootDir) {
        if (rootDir == null) return;
        try {
            Files.deleteIfExists(rootDir.resolve(DIVERGENT_MARKER_FILE));
        } catch (Exception ignored) {}
    }

    public static Path preserveLocalWorldAsRecovery(Path rootDir) {
        if (rootDir == null) return null;
        if (ClusterUtils.isWorldEmpty(rootDir)) return null;

        List<String> worldDims = new ArrayList<>(CloudSyncService.resolveSyncableWorldDirectories(rootDir));
        Path worldDir = rootDir.resolve("world");
        if (Files.isDirectory(worldDir) && !worldDims.contains("world")) {
            worldDims.add(0, "world");
        }
        if (worldDims.isEmpty()) return null;

        String timestamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS").withZone(ZoneOffset.UTC).format(Instant.now());
        Path backupsDir = rootDir.resolve("backups");
        Path recoveryDir = backupsDir.resolve("recovery-world-" + timestamp + "-" + UUID.randomUUID().toString().substring(0, 8));
        try {
            Files.createDirectories(recoveryDir);
            for (String dim : worldDims) {
                Path srcDim = rootDir.resolve(dim);
                if (Files.isDirectory(srcDim)) {
                    copyDirectoryRecursively(srcDim, recoveryDir.resolve(dim));
                }
            }
            System.out.println("[RECOVERY] Preserved local divergent world copy (" + String.join(", ", worldDims)
                    + ") to: " + recoveryDir.toAbsolutePath());
            return recoveryDir;
        } catch (Exception e) {
            System.err.println("[WARN] Failed to preserve local recovery world copy: " + e.getMessage());
            return null;
        }
    }

    public static void copyDirectoryRecursively(Path source, Path target) throws IOException {
        Files.walk(source).forEach(src -> {
            try {
                Path dest = target.resolve(source.relativize(src));
                if (Files.isDirectory(src)) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(src, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    public static void failStopActiveHosting(Path rootDir, String reason) {
        CloudLockLease session = CloudLockManager.getCurrentSession();
        String lockId = (session != null) ? session.getLockId() : CloudLockManager.getActiveLockId();
        RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "hosting.fail_stop",
                "reason=" + reason + ", lockId=" + ClusterUtils.shortLockId(lockId));
        if (session != null) {
            session.transitionToLost(reason);
        }
        if (rootDir != null) {
            ClusterSessionState.markSupersededByForceUnlock(rootDir);
        }

        // Terminate external rclone processes as well as canceling the Java futures.
        // A cancelled future does not stop an already-running child process.
        ProcessRunner.killTrackedProcesses();

        // Cancel any in-flight cloud autosave push and stop scheduler immediately
        CloudSyncService.cancelIncrementalPush();
        if (heartbeatScheduler != null && !heartbeatScheduler.isShutdown()) {
            heartbeatScheduler.shutdownNow();
        }

        // Promptly stop Playit sidecar to disconnect players immediately
        if (activePlayitProcess != null && activePlayitProcess.isAlive()) {
            try {
                System.err.println("[FAIL-STOP] Terminating Playit sidecar tunnel agent to cut inbound player traffic...");
                activePlayitProcess.destroyForcibly();
            } catch (Exception ignored) {}
        }
        PlayitService.reapOrphanedPlayitProcess(rootDir);

        // Stop Minecraft server cleanly if possible, otherwise forcibly
        BufferedWriter mcWriter = activeMcStdin;
        if (mcWriter != null) {
            try {
                synchronized (mcWriter) {
                    mcWriter.write("kick @a [Cluster] Server lease lost. Shutting down safely to prevent world corruption.\n");
                    mcWriter.write("stop\n");
                    mcWriter.flush();
                }
            } catch (Exception ignored) {}
        }

        // Schedule forceful destruction if MC server fails to exit within 15 seconds
        Process mcProc = activeMcProcess;
        if (mcProc != null && mcProc.isAlive()) {
            CompletableFuture.runAsync(() -> {
                try {
                    boolean finished = mcProc.waitFor(15, TimeUnit.SECONDS);
                    if (!finished && mcProc.isAlive()) {
                        System.err.println("[FAIL-STOP] Minecraft process did not exit in 15s; forcibly terminating...");
                        mcProc.destroyForcibly();
                    }
                } catch (Exception ignored) {}
            });
        }

        Consumer<String> listener = activeFailStopListener;
        if (listener != null && failStopDispatched.compareAndSet(false, true)) {
            CompletableFuture.runAsync(() -> {
                try {
                    listener.accept(reason);
                } catch (Exception ignored) {}
            });
        }
    }

    public static void resetCleanupStateForTesting() {
        prepareNewLaunchSession();
    }

    public static synchronized CleanupResult cleanup(Path rootDir, Path lockPath, String rclone, String b2Target,
                                                     String host, int staleMin, String bwLimit,
                                                     Process mcProcess, BufferedWriter mcStdin) {
        return cleanup(rootDir, lockPath, rclone, b2Target, host, staleMin, bwLimit, mcProcess, mcStdin, mcProcess != null);
    }

    public static synchronized CleanupResult cleanup(Path rootDir, Path lockPath, String rclone, String b2Target,
                                                     String host, int staleMin, String bwLimit,
                                                     Process mcProcess, BufferedWriter mcStdin,
                                                     boolean shouldPushWorld) {
        if (!cleanupExecuted.compareAndSet(false, true)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "shutdown.cleanup.skipped",
                    "reason=cleanup_already_executed");
            return CleanupResult.FAILED;
        }
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "shutdown.cleanup.begin",
                "shouldPushWorld=" + shouldPushWorld + ", cloudConfigured="
                        + (b2Target != null && !b2Target.isEmpty()));
        isShuttingDown = true;
        CloudSyncService.setShuttingDown(true);
        if (shutdownHookThread != null && Thread.currentThread() != shutdownHookThread) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHookThread);
            } catch (IllegalStateException ignored) {}
        }

        System.out.println("\n[6/6] Runtime terminated. Stopping background services...");
        if (heartbeatScheduler != null && !heartbeatScheduler.isShutdown()) {
            heartbeatScheduler.shutdownNow();
            try {
                heartbeatScheduler.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        if (activePlayitProcess != null && activePlayitProcess.isAlive()) {
            System.out.println("[Playit Sidecar] Stopping standalone Playit tunnel agent...");
            try {
                activePlayitProcess.destroy();
                if (!activePlayitProcess.waitFor(5, TimeUnit.SECONDS)) {
                    activePlayitProcess.destroyForcibly();
                    activePlayitProcess.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {}
        }
        if (rootDir != null && (activePlayitProcess == null || !activePlayitProcess.isAlive())) {
            ClusterSessionState.clearPlayitProcessInfo(rootDir);
        }

        boolean paperExitUnclean = false;
        if (mcProcess != null && mcProcess.isAlive()) {
            System.out.println("[Shutdown] Gracefully stopping Minecraft server...");
            requestGracefulStop(rootDir, mcProcess, mcStdin);
            try {
                boolean finished = mcProcess.waitFor(60, TimeUnit.SECONDS);
                if (!finished) {
                    mcProcess.destroyForcibly();
                    mcProcess.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {}
        }
        if (mcProcess != null) {
            paperExitUnclean = mcProcess.isAlive() || mcProcess.exitValue() != 0;
        }

        // Concurrency Guard: Await (or force-cancel on timeout) any in-flight cloud autosave before final shutdown push
        boolean incrementalDrained = CloudSyncService.cancelAndAwaitIncrementalPush(30);

        boolean hosterMotdRestored = true;
        try {
            HostMotd.restoreHosterMotdAfterServerExit(rootDir);
        } catch (IOException e) {
            hosterMotdRestored = false;
            System.err.println("[HOSTER MOTD GUARD] Could not restore server.properties before shutdown sync: " + e.getMessage());
        }

        CleanupResult cleanupResult = CleanupResult.FAILED;
        // Push final world state to Backblaze B2 with generation progression
        if (b2Target != null && !b2Target.isEmpty()) {
            CloudLockLease session = CloudLockManager.getCurrentSession();
            boolean sessionLost = (session != null && session.getState() == LeaseState.LOST) || hasDivergentMarker(rootDir);
            if (sessionLost) {
                System.err.println("\n========================================================");
                System.err.println("[STALE-HOST FAIL-STOP] Session was marked LOST during execution.");
                System.err.println("  Cloud world push and lock tombstone are SKIPPED to protect successor hosts.");
                System.err.println("  Local world is preserved non-authoritatively for administrative recovery.");
                System.err.println("========================================================\n");
                boolean recoverySaved = ClusterUtils.isWorldEmpty(rootDir) || preserveLocalWorldAsRecovery(rootDir) != null;
                cleanupResult = recoverySaved
                        ? CleanupResult.FAILED
                        : CleanupResult.FAILED_RECOVERY_BACKUP;
            } else if (shouldPushWorld && !incrementalDrained) {
                System.err.println("[Shutdown] In-flight incremental autosave could not be confirmed stopped; final cloud push and lock release are withheld.");
                cleanupResult = CleanupResult.FAILED;
            } else if (shouldPushWorld && paperExitUnclean) {
                System.err.println("[Shutdown] Paper did not exit cleanly; final cloud push and lock release are withheld.");
                cleanupResult = CleanupResult.FAILED;
            } else if (shouldPushWorld && !hosterMotdRestored) {
                System.err.println("[HOSTER MOTD GUARD] Final cloud push skipped; lock retained because server.properties could not be restored.");
                cleanupResult = CleanupResult.FAILED;
            } else if (shouldPushWorld) {
                System.out.println("[B2 Sync] Pushing final world and server state to Backblaze B2...");
                Instant confirmedFlushAt = finalFlushConfirmedAt;
                String saveTs = confirmedFlushAt != null
                        ? DateTimeFormatter.ISO_INSTANT.format(confirmedFlushAt)
                        : null;
                String saveSrc = confirmedFlushAt != null
                        ? ClusterManifest.SAVE_SOURCE_FLUSH_CONFIRMED
                        : null;
                boolean pushed = CloudSyncService.pushToB2(rootDir, rclone, b2Target, host, staleMin, bwLimit, true, saveTs, saveSrc);
                if (pushed) {
                    boolean emergencyReservation = EmergencyModeFileState.isMarkerActive(rootDir);
                    boolean stopSignalCleared = !emergencyReservation || RemoteStopService.cancelRemoteStop(rootDir, rclone, b2Target);
                    boolean released = stopSignalCleared
                            && CloudLockManager.releaseCloudLock(rootDir, rclone, b2Target, CloudLockManager.getActiveLockId(), emergencyReservation);
                    if (released) {
                        if (!emergencyReservation) RemoteStopService.cancelRemoteStop(rootDir, rclone, b2Target);
                        if (EmergencyHosting.clearEmergencyMode(rootDir)) {
                            System.out.println("[Cluster] Cluster cleanly released. Ready for next host.");
                            cleanupResult = CleanupResult.CLOUD_SYNCED;
                        } else {
                            System.err.println("[EMERGENCY MODE] Cloud reservation was released, but the local emergency marker could not be removed.");
                            cleanupResult = CleanupResult.FAILED;
                        }
                    } else {
                        System.err.println("\n========================================================");
                        System.err.println("[WARN] World pushed, but cloud lock release could not be verified (or emergency stop-signal cleanup failed).");
                        System.err.println(emergencyReservation
                                ? "  Persistent emergency reservation remains; retry Push & Unlock or use Force Unlock."
                                : "  Persistent cloud lock remains active; retry Push & Unlock or use Force Unlock.");
                        System.err.println("========================================================\n");
                        cleanupResult = CleanupResult.FAILED;
                    }
                } else if ((session != null && session.getState() == LeaseState.LOST) || hasDivergentMarker(rootDir)) {
                    System.err.println("\n========================================================");
                    System.err.println("[LOCK SUPERSEDED] Cloud lock was Force-Unlocked or lost during final push.");
                    System.err.println("  Local unpushed world remains preserved for Case C recovery.");
                    System.err.println("========================================================\n");
                    boolean recoverySaved = ClusterUtils.isWorldEmpty(rootDir) || preserveLocalWorldAsRecovery(rootDir) != null;
                    cleanupResult = recoverySaved
                            ? CleanupResult.FAILED
                            : CleanupResult.FAILED_RECOVERY_BACKUP;
                } else {
                    System.err.println("\n========================================================");
                    System.err.println("[SAFETY GUARD] Outbound push failed or could not be verified.");
                    System.err.println("  Cloud lock RETAINED on Backblaze B2 to protect local world progress and prevent split-brain.");
                    System.err.println("  Your latest world progress is safely saved on your local disk.");
                    if (EmergencyModeFileState.isMarkerActive(rootDir)) {
                        System.out.println("  Emergency reservation remains locked until a verified push and release succeed.");
                    }
                    System.err.println("========================================================\n");
                    cleanupResult = CleanupResult.FAILED;
                }
            } else {
                ClusterSessionState.RecoveryInspection localInsp = ClusterSessionState.inspect(rootDir);
                if (EmergencyModeFileState.isMarkerActive(rootDir)
                        || localInsp.session().unpushedChanges()
                        || localInsp.session().supersededByForceUnlock()
                        || localInsp.legacyDivergentMarkerPresent()
                        || localInsp.sessionCorrupt()) {
                    System.err.println("[SAFETY GUARD] Cloud lock retained because local state is unpushed, emergency, or requires recovery.");
                    cleanupResult = CleanupResult.FAILED;
                } else {
                    System.out.println("[Shutdown] Server was not started. Releasing cloud lock without pushing world state...");
                    boolean released = CloudLockManager.releaseCloudLock(rootDir, rclone, b2Target);
                    if (released) RemoteStopService.cancelRemoteStop(rootDir, rclone, b2Target);
                    cleanupResult = released ? CleanupResult.CLOUD_RELEASED_WITHOUT_PUSH : CleanupResult.FAILED;
                }
            }
        } else {
            cleanupResult = hosterMotdRestored ? CleanupResult.LOCAL_ONLY : CleanupResult.FAILED;
        }

        try {
            Files.deleteIfExists(lockPath);
        } catch (IOException ignored) {}

        PaperFlushMonitor.clearForWorkspace(rootDir);
        clearActiveRuntimeProcesses();
        RuntimeLogger.logRuntimeEvent(rootDir,
                cleanupResult == CleanupResult.CLOUD_SYNCED
                        || cleanupResult == CleanupResult.LOCAL_ONLY
                        || cleanupResult == CleanupResult.CLOUD_RELEASED_WITHOUT_PUSH
                        ? "INFO" : "ERROR",
                "shutdown.cleanup.complete",
                "result=" + cleanupResult + ", shouldPushWorld=" + shouldPushWorld);
        return cleanupResult;
    }
}
