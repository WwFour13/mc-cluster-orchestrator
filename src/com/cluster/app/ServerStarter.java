package com.cluster.app;

import com.cluster.cloud.lock.CloudLockInspection;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.lock.EmergencyModeFileState;
import com.cluster.cloud.lock.RemoteStopService;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.cloud.sync.WorldStructureValidationResult;
import com.cluster.server.ClusterGuardUpdater;
import com.cluster.server.HostMotd;
import com.cluster.server.MinecraftServerPinger;
import com.cluster.server.PaperFlushMonitor;
import com.cluster.server.PingResult;
import com.cluster.server.PlayitOutputFilter;
import com.cluster.server.PlayitService;
import com.cluster.util.ClusterUtils;
import com.cluster.util.RuntimeLogger;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Executes a single headless server hosting session: collision guards, lock acquisition,
 * pre-boot cloud convergence, Playit tunnel startup, Paper launch, and teardown delegation.
 */
public final class ServerStarter {

    private ServerStarter() {}

    public static void startHeadlessSession(
            Path rootDir,
            String configJson,
            String localHost,
            boolean hasB2,
            String rclone,
            String b2Target,
            int staleMin,
            int heartbeatSec,
            int saveIntervalMin,
            String b2BandwidthLimit,
            String duckDomain,
            String duckToken,
            String javaMemory
    ) throws Exception {
        Path lockPath = rootDir.resolve(".server_active.lock");
        Path coreBinaryPath = rootDir.resolve("bin").resolve("core.dat");
        ServerKiller.prepareNewLaunchSession(rootDir);

        // 1. Port Verification before touching any local Playit daemon or cloud checks
        System.out.println("[1/6] Verifying port 25565 availability...");
        if (!ClusterUtils.isPortAvailable(25565)) {
            System.err.println("[ERROR] Port 25565 is already bound by an active process.");
            return;
        }
        if (PlayitService.reapOrphanedPlayitProcess(rootDir) == PlayitService.ReapResult.BLOCKED_UNVERIFIED) {
            System.err.println("[ABORT] Could not safely verify the recorded Playit process. Resolve it before starting another tunnel.");
            return;
        }

        // Dual-Layer Tunnel Ping Guard: check if a server is actively running on the public address
        String targetServerAddr = PlayitService.sanitizeConfiguredServerAddress(
                ClusterUtils.extractJsonString(configJson, "server_address"));
        if (targetServerAddr == null) {
            targetServerAddr = PlayitService.resolvePlayitAddressFromToml(rootDir);
            if (targetServerAddr != null && !targetServerAddr.isEmpty()) {
                ClusterUtils.saveServerAddressToConfig(rootDir, targetServerAddr);
            }
        }
        if (targetServerAddr == null || targetServerAddr.isEmpty()) {
            targetServerAddr = ClusterUtils.extractJsonString(configJson, "domain");
            if (targetServerAddr != null && !targetServerAddr.isEmpty() && !targetServerAddr.contains(".")) {
                targetServerAddr += ".duckdns.org";
            }
        }
        if (targetServerAddr != null && !targetServerAddr.isEmpty()) {
            PingResult pr = MinecraftServerPinger.pingMinecraftServer(targetServerAddr);
            if (pr.isOnline) {
                System.out.println("\n========================================================");
                System.out.printf("[COLLISION GUARD] Active Minecraft session detected on tunnel '%s'!%n", targetServerAddr);
                System.out.printf("  Online Players: %d/%d (%dms) | MOTD: %s%n", pr.onlinePlayers, pr.maxPlayers, pr.latencyMs, pr.motd);
                if (!pr.playerSample.isEmpty()) {
                    System.out.println("  Players: " + String.join(", ", pr.playerSample));
                }
                System.out.println("  Launch aborted to prevent split-brain session conflict and data corruption.");
                System.out.println("  Please join the active session directly!");
                System.out.println("========================================================\n");
                return;
            }
        }

        ClusterSessionState.RecoveryInspection initialLocalInsp = ClusterSessionState.inspect(rootDir);
        // Active Host Priority Gate: only when clean locally (no recovery state) and cloud positively confirms a foreign lock
        if (hasB2 && !initialLocalInsp.requiresRecoveryOrDirtyPrompt() && ClusterUtils.isWorldEmpty(rootDir)) {
            CloudLockInspection lockInsp = CloudLockManager.inspectCloudLock(rootDir, rclone, b2Target);
            if (lockInsp.isActiveLock()) {
                String lockHost = !lockInsp.host().isBlank() ? lockInsp.host() : "Active Peer";
                RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "application.start.blocked",
                        "source=cli, reason=active_host_priority_gate, host=" + lockHost);
                System.out.println("\n========================================================");
                if (lockInsp.status() == CloudLockInspection.Status.ACTIVE_EMERGENCY) {
                    System.out.printf("[EMERGENCY LOCK] Cluster holds a persistent emergency reservation by '%s'.%n", lockHost);
                    System.out.println("  " + EmergencyHosting.getEmergencyQuotaResetInstructions(rootDir));
                } else {
                    System.out.printf("[ACTIVE HOST PRIORITY GATE] Cluster is actively hosted by '%s'!%n", lockHost);
                    System.out.println("Initial cloud sync is paused to guarantee live gameplay backup bandwidth.");
                    String liveAddr = (duckDomain != null && !duckDomain.isEmpty())
                            ? (duckDomain.contains(".") ? duckDomain : duckDomain + ".duckdns.org")
                            : PlayitService.resolvePlayitAddressFromToml(rootDir);
                    if (liveAddr == null || liveAddr.isEmpty()) liveAddr = "the active cluster address";
                    System.out.println("You can connect directly to the live session at: " + liveAddr);
                }
                System.out.println("========================================================\n");
                return;
            }
            if (lockInsp.status() == CloudLockInspection.Status.TRANSIENT_ERROR
                    || lockInsp.status() == CloudLockInspection.Status.CORRUPT_OR_INVALID) {
                RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "application.start.blocked",
                        "source=cli, reason=lock_inspection_failed_" + lockInsp.status());
                System.err.println("\n========================================================");
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock could not be verified: " + lockInsp.detailMessage());
                System.err.println("  Launch aborted (fail-closed) until cloud state is readable.");
                System.err.println("========================================================\n");
                return;
            }
        }

        // 2. Lock State Verification & Acquisition
        System.out.println("[2/6] Evaluating cluster lock state...");

        CloudGenerationResult cCheck = null;
        boolean skipWorldPull = false;
        boolean resumedLocalSave = false;
        String priorLockHolder = "";
        if (hasB2) {
            boolean emergencyMode = EmergencyModeFileState.isMarkerActive(rootDir);
            cCheck = ClusterManifest.checkCloudGeneration(rootDir, rclone, b2Target);
            if (cCheck != null && cCheck.lastHost() != null && !cCheck.lastHost().isBlank()) {
                priorLockHolder = cCheck.lastHost();
            }

            ClusterSessionState.RecoveryInspection localInsp = ClusterSessionState.inspect(rootDir);
            boolean allowPreResetEmergencyBypass = emergencyMode
                    && cCheck.status() == CloudGenerationResult.Status.QUOTA_EXCEEDED
                    && EmergencyHosting.canResumeEmergencyOfflineBeforeReset(rootDir);

            if ((cCheck.status() == CloudGenerationResult.Status.OK
                    || cCheck.status() == CloudGenerationResult.Status.FRESH_BUCKET)
                    && !ClusterManifest.isVersionCompatible(cCheck.minOrchestratorVersion())) {
                System.err.println("\n========================================================");
                System.err.println("[VERSION GATE] Client update required!");
                System.err.println("  Cluster requires orchestrator v" + cCheck.minOrchestratorVersion()
                        + " (Local is v" + ClusterUtils.APP_VERSION + ").");
                System.err.println("  Update before starting or resolving cluster state.");
                System.err.println("========================================================\n");
                return;
            }

            if (localInsp.requiresRecoveryOrDirtyPrompt()) {
                RecoveryCoordinator.RecoveryProbe probe = RecoveryCoordinator.probe(rootDir, rclone, b2Target, cCheck);
                if (probe.cloudLock() != null && probe.cloudLock().host() != null && !probe.cloudLock().host().isBlank()) {
                    priorLockHolder = probe.cloudLock().host();
                }
                RecoveryCoordinator.RecoveryActionOutcome outcome;
                switch (probe.recoveryCase()) {
                    case VERSION_GATE_BLOCKED -> {
                        System.err.println("\n[VERSION GATE] " + probe.summaryMessage());
                        return;
                    }
                    case CASE_B_EMERGENCY_PRE_RESET -> {
                        System.out.println("[EMERGENCY MODE] " + probe.summaryMessage());
                        outcome = RecoveryCoordinator.executeCaseAResumeHosting(
                                rootDir, rclone, b2Target, localHost, staleMin, heartbeatSec, probe);
                        if (!outcome.success()) {
                            System.err.println("[ABORT] " + outcome.message());
                            return;
                        }
                        skipWorldPull = outcome.shouldSkipWorldPull();
                        resumedLocalSave = true;
                    }
                    case CASE_B_CLOUD_UNREACHABLE_HOLD, CASE_C_BLOCKED_FOREIGN_HOST, CASE_D_FAIL_CLOSED -> {
                        System.err.println("\n========================================================");
                        System.err.println("[RECOVERY HOLD] Cannot start server automatically.");
                        System.err.println("  " + probe.summaryMessage());
                        System.err.println("========================================================\n");
                        return;
                    }
                    case CASE_A_OWNED_NORMAL, CASE_A_OWNED_EMERGENCY -> {
                        String age = LauncherApp.formatRelativeAge(localInsp.session().dirtySince());
                        System.out.println("\n========================================================");
                        System.out.println("[RECOVERY - ACTIVE LOCK HELD] " + probe.summaryMessage());
                        if (!"unknown age".equals(age) && !"unknown".equals(age)) {
                            System.out.println("  Dirty session age: " + age);
                        }
                        System.out.println("  [P] Push unpushed local save & release lock (exit without starting)");
                        System.out.println("  [R] Resume hosting from this unpushed local save");
                        System.out.println("  [C] Cancel (default)");
                        System.out.print("Select option [P/R/C]: ");
                        String choice = readCliLine().trim().toUpperCase();
                        if ("P".equals(choice)) {
                            outcome = RecoveryCoordinator.executeCaseAPushAndUnlock(
                                    rootDir, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, probe, System.out::println);
                            System.out.println((outcome.success() ? "[OK] " : "[ERROR] ") + outcome.message());
                            return;
                        } else if ("R".equals(choice)) {
                            outcome = RecoveryCoordinator.executeCaseAResumeHosting(
                                    rootDir, rclone, b2Target, localHost, staleMin, heartbeatSec, probe);
                            if (!outcome.success()) {
                                System.err.println("[ABORT] " + outcome.message());
                                return;
                            }
                            skipWorldPull = outcome.shouldSkipWorldPull();
                            resumedLocalSave = true;
                        } else {
                            System.out.println("[CANCELLED] Unpushed local world and cloud lock preserved.");
                            return;
                        }
                    }
                    case CASE_C_MATCHING_TUPLE -> {
                        String age = LauncherApp.formatRelativeAge(localInsp.session().dirtySince());
                        System.out.println("\n========================================================");
                        System.out.println("[RECOVERY - LOCAL SAVE AVAILABLE] " + probe.summaryMessage());
                        if (!"unknown age".equals(age) && !"unknown".equals(age)) {
                            System.out.println("  Local save age: " + age);
                        }
                        System.out.println("  [R] Resume This Local Save (acquires cloud lock & keeps local world)");
                        System.out.println("  [S] Stash Local Save to backups/ & Pull Cloud State");
                        System.out.println("  [C] Cancel (default)");
                        System.out.print("Select option [R/S/C]: ");
                        String choice = readCliLine().trim().toUpperCase();
                        if ("R".equals(choice)) {
                            outcome = RecoveryCoordinator.executeCaseCLocalResume(
                                    rootDir, rclone, b2Target, localHost, staleMin, heartbeatSec, probe);
                            if (!outcome.success()) {
                                System.err.println("[ABORT] " + outcome.message());
                                return;
                            }
                            skipWorldPull = outcome.shouldSkipWorldPull();
                            resumedLocalSave = true;
                        } else if ("S".equals(choice)) {
                            outcome = RecoveryCoordinator.executeCaseCStashAndPull(
                                    rootDir, rclone, b2Target, localHost, staleMin, heartbeatSec, probe);
                            if (!outcome.success()) {
                                System.err.println("[ABORT] " + outcome.message());
                                return;
                            }
                            skipWorldPull = outcome.shouldSkipWorldPull();
                        } else {
                            System.out.println("[CANCELLED] Local save preserved.");
                            return;
                        }
                    }
                    case CASE_C_STASH_ONLY -> {
                        System.out.println("\n========================================================");
                        System.out.println("[RECOVERY REQUIRED] " + probe.summaryMessage());
                        System.out.println("  [S] Stash Local Save to backups/ & Pull Cloud State");
                        System.out.println("  [C] Cancel (default)");
                        System.out.print("Select option [S/C]: ");
                        String choice = readCliLine().trim().toUpperCase();
                        if ("S".equals(choice)) {
                            outcome = RecoveryCoordinator.executeCaseCStashAndPull(
                                    rootDir, rclone, b2Target, localHost, staleMin, heartbeatSec, probe);
                            if (!outcome.success()) {
                                System.err.println("[ABORT] " + outcome.message());
                                return;
                            }
                            skipWorldPull = outcome.shouldSkipWorldPull();
                        } else {
                            System.out.println("[CANCELLED] Local save preserved.");
                            return;
                        }
                    }
                    case NONE -> {
                        if (!CloudLockManager.acquireCloudLock(rootDir, rclone, b2Target, localHost, staleMin, heartbeatSec)) {
                            return;
                        }
                    }
                }
            } else {
                if ((cCheck.status() != CloudGenerationResult.Status.OK
                        && cCheck.status() != CloudGenerationResult.Status.FRESH_BUCKET)
                        && !allowPreResetEmergencyBypass) {
                    System.err.println("\n========================================================");
                    System.err.println("[SPLIT-BRAIN GUARD] Cloud state check failed!");
                    System.err.println("  Reason: " + cCheck.detailMessage());
                    System.err.println("  Launch aborted to prevent split-brain conflicts & world corruption.");
                    System.err.println("========================================================\n");
                    return;
                }
                if (!CloudLockManager.acquireCloudLock(rootDir, rclone, b2Target, localHost, staleMin, heartbeatSec)) {
                    return;
                }
            }

            if (!EmergencyModeFileState.isMarkerActive(rootDir) && !allowPreResetEmergencyBypass) {
                RemoteStopService.cancelRemoteStop(rootDir, rclone, b2Target);
            }
        } else {
            if (Files.exists(lockPath)) {
                String lockContent = Files.readString(lockPath);
                String activeHost = ClusterUtils.extractJsonString(lockContent, "host");
                String timestampStr = ClusterUtils.extractJsonString(lockContent, "timestamp");
                boolean released = ClusterUtils.extractJsonBoolean(lockContent, "released", false);
                if (!released && activeHost != null && !activeHost.isBlank()) {
                    System.err.printf("[ABORT] Server actively hosted locally by: %s (timestamp: %s)%n",
                            activeHost, timestampStr != null && !timestampStr.isBlank() ? timestampStr : "unknown");
                    System.err.println("Wait for the active session to stop or clear .server_active.lock only after verifying no server is running.");
                    return;
                }
                Files.deleteIfExists(lockPath);
            }
        }

        // Write local lock file
        System.out.println("[3/6] Confirming local cluster lock...");
        CloudLockManager.writeLockFile(lockPath, localHost);

        // Register Graceful Shutdown Hook
        final String finalB2Target = b2Target;
        final String finalRclone = rclone;
        final String finalLocalHost = localHost;
        final int finalStaleMin = staleMin;
        final String finalBwLimit = b2BandwidthLimit;

        ServerKiller.registerShutdownHook(new Thread(() ->
                ServerKiller.cleanup(rootDir, lockPath, finalRclone, finalB2Target, finalLocalHost, finalStaleMin, finalBwLimit,
                        ServerKiller.getActiveMcProcess(), ServerKiller.getActiveMcStdin())
        ));

        // Dynamic DNS (if DuckDNS configured)
        if (duckToken != null && !duckToken.isEmpty() && !duckToken.startsWith("YOUR_")) {
            String tailscaleIp = ClusterUtils.getTailscaleIp();
            if (tailscaleIp == null || tailscaleIp.isEmpty()) tailscaleIp = "127.0.0.1";
            ClusterUtils.updateDuckDns(duckDomain, duckToken, tailscaleIp);
        }

        // Start heartbeat scheduler immediately to protect lease during pre-boot state convergence
        ScheduledExecutorService heartbeatScheduler = null;
        if (hasB2) {
            heartbeatScheduler = Executors.newScheduledThreadPool(2);
            ServerKiller.registerHeartbeatScheduler(heartbeatScheduler);
            heartbeatScheduler.scheduleAtFixedRate(() -> {
                try {
                    CloudLockManager.writeLockFile(lockPath, localHost);
                    if (!EmergencyModeFileState.isMarkerActive(rootDir)) {
                        CloudLockManager.renewHostingLease(rootDir, rclone, b2Target, localHost);
                    }
                } catch (Exception e) {
                    RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "heartbeat.scheduler.exception",
                            e.getClass().getSimpleName() + ": " + e.getMessage());
                }
            }, heartbeatSec, heartbeatSec, TimeUnit.SECONDS);
        }

        // 4. Pre-Boot State Convergence
        if (hasB2) {
            if (EmergencyModeFileState.isMarkerActive(rootDir)) {
                System.out.println("[4/6] Emergency Mode Active: Skipping cloud pull. Booting directly from local world.");
            } else if (skipWorldPull) {
                System.out.println("[4/6] Resuming local world state: Synchronizing administrative distribution (skipping cloud world pull)...");
                CloudSyncService.syncAdminDistribution(rootDir, rclone, b2Target);
            } else {
                System.out.println("[4/6] Synchronizing administrative distribution & latest world state...");
                CloudSyncService.syncAdminDistribution(rootDir, rclone, b2Target);
                boolean pullOk = CloudSyncService.pullFromB2(
                        rootDir, rclone, b2Target, staleMin, true,
                        cCheck != null ? cCheck.generation() : -1,
                        cCheck != null ? cCheck.incrementalGen() : -1,
                        -1.0, false, false);
                if (!pullOk) {
                    System.err.println("\n========================================================");
                    System.err.println("[FATAL] Inbound world synchronization failed or was blocked.");
                    System.err.println("  Aborting launch to prevent hosting on stale or desynchronized data.");
                    System.err.println("========================================================\n");
                    ServerKiller.cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
                    return;
                }
            }
            if (!EmergencyModeFileState.isMarkerActive(rootDir)) {
                boolean coreOk = CloudSyncService.ensureCoreBinarySynchronized(rootDir, rclone, b2Target, cCheck, System.out::println);
                if (!coreOk) {
                    System.err.println("\n========================================================");
                    System.err.println("[FATAL] Authoritative server core synchronization (bin/core.dat) failed.");
                    System.err.println("  Aborting launch so this node does not boot with a mismatched or missing core.");
                    System.err.println("========================================================\n");
                    ServerKiller.cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
                    return;
                }
            }
        } else {
            System.out.println("[4/6] No cloud sync provider configured. Running in local standalone mode.");
        }

        if (!Files.isRegularFile(coreBinaryPath)) {
            System.err.println("[ERROR] Server core is missing after synchronization. Expected at: " + coreBinaryPath);
            System.err.println("Configure a cluster core pin or install a server JAR as bin/core.dat before launching standalone.");
            ServerKiller.cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
            return;
        }

        WorldStructureValidationResult structureCheck = CloudSyncService.validateWorldStructureForSync(rootDir);
        if (!structureCheck.valid()) {
            System.err.println("\n========================================================");
            System.err.println("[STRUCTURE GUARD] UNSYNCED WORLD / DIRECTORY LAYOUT DETECTED!");
            System.err.println(structureCheck.detailedMessage());
            System.err.println("========================================================\n");
            ServerKiller.cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
            return;
        }

        // 5. Verify hosting lease remained valid across Step 4 convergence before scheduling daemons or launching Paper
        if (hasB2 && !CloudLockManager.isHostingSessionValidForLaunch(rootDir)) {
            System.err.println("\n[FAIL-STOP] Cloud hosting lease was lost during pre-boot synchronization. Aborting launch.");
            if (!ClusterUtils.isWorldEmpty(rootDir)) {
                ServerKiller.preserveLocalWorldAsRecovery(rootDir);
            }
            ServerKiller.cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
            return;
        }

        // Asynchronous Heartbeat (standalone only), Remote Stop Poller, & In-Game Autosave Dispatcher
        if (!hasB2 && heartbeatScheduler == null) {
            heartbeatScheduler = Executors.newScheduledThreadPool(1);
            ServerKiller.registerHeartbeatScheduler(heartbeatScheduler);
            heartbeatScheduler.scheduleAtFixedRate(() -> {
                try {
                    CloudLockManager.writeLockFile(lockPath, localHost);
                } catch (Exception e) {
                    RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "heartbeat.scheduler.exception",
                            e.getClass().getSimpleName() + ": " + e.getMessage());
                }
            }, heartbeatSec, heartbeatSec, TimeUnit.SECONDS);
        }

        // In-Flight Signaling: check every 60 seconds (1 minute cadence, suppressed in emergency mode)
        if (hasB2 && heartbeatScheduler != null && !heartbeatScheduler.isShutdown()) {
            heartbeatScheduler.scheduleAtFixedRate(() -> {
                try {
                    RemoteStopService.checkRemoteStopSignal(rootDir, rclone, b2Target, ServerKiller.getActiveMcStdin());
                } catch (Exception ignored) {}
            }, 60, 60, TimeUnit.SECONDS);
        }

        // In-Game Autosave & Incremental Cloud Push (every saveIntervalMin)
        if (hasB2 && saveIntervalMin > 0 && heartbeatScheduler != null && !heartbeatScheduler.isShutdown()) {
            heartbeatScheduler.scheduleAtFixedRate(() -> {
                CloudSyncService.triggerIncrementalPush(rootDir, rclone, b2Target, finalBwLimit, ServerKiller.getActiveMcStdin());
            }, saveIntervalMin, saveIntervalMin, TimeUnit.MINUTES);
        }

        ClusterGuardUpdater.ensureClusterGuardForServerStart(rootDir, System.out::println);

        // Standalone Playit Sidecar Tunnel Daemon
        PlayitService.purgeLegacyPlayitPlugin(rootDir);
        String playitBin = PlayitService.findPlayit(rootDir);
        if (playitBin != null) {
            System.out.println("[Playit Sidecar] Starting standalone Playit tunnel agent (" + playitBin + ")...");
            try {
                Path clusterSecret = PlayitService.prepareClusterSecretPath(rootDir, playitBin);
                ProcessBuilder playitPb = new ProcessBuilder(PlayitService.buildPlayitStartCommand(playitBin, clusterSecret));
                playitPb.directory(rootDir.toFile());
                playitPb.redirectErrorStream(true);
                Process startedPlayitProcess = playitPb.start();
                ServerKiller.registerActivePlayitProcess(startedPlayitProcess);
                PlayitService.recordStartedPlayitProcess(rootDir, startedPlayitProcess);
                RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "playit.process.started",
                        "pid=" + startedPlayitProcess.pid());
                final String conflictHolderHint = priorLockHolder;
                Thread playitOutputReader = new Thread(() -> {
                    PlayitOutputFilter outputFilter = new PlayitOutputFilter();
                    PlayitOutputFilter logFilter = new PlayitOutputFilter();
                    boolean claimNoticePrinted = false;
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                            startedPlayitProcess.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            String cleanLine = PlayitService.stripAnsi(line);
                            PlayitService.logPlayitOutputLine(rootDir, logFilter, line);
                            if (outputFilter.checkForTunnelConflict(cleanLine)) {
                                RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "playit.conflict.detected",
                                        "line=" + RuntimeLogger.quoteRuntimeLogField(cleanLine));
                                System.err.println("\n[PLAYIT CONFLICT] Duplicate tunnel session or takeover detected: " + cleanLine);
                                if (!conflictHolderHint.isBlank()) {
                                    System.err.println("[PLAYIT CONFLICT] Last observed lock holder: " + conflictHolderHint);
                                }
                            }
                            if (!cleanLine.isEmpty() && outputFilter.shouldLog(cleanLine)) {
                                System.out.println("[PlayIt] " + cleanLine);
                            }
                            String claimUrl = PlayitService.extractPlayitClaimUrl(cleanLine);
                            if (!claimNoticePrinted && (claimUrl != null || PlayitService.isPlayitClaimPromptLine(cleanLine))) {
                                claimNoticePrinted = true;
                                System.out.println("[Playit Sidecar] Open "
                                        + (claimUrl != null ? claimUrl : "the claim link above")
                                        + " to bind a unique tunnel for this cluster (" + clusterSecret + ").");
                            }
                        }
                    } catch (IOException e) {
                        if (startedPlayitProcess.isAlive()) {
                            System.err.println("[WARN] PlayIt output reader failed: " + e.getMessage());
                        }
                    } finally {
                        PlayitService.logPlayitProcessExit(rootDir, startedPlayitProcess, ServerKiller.isShuttingDown());
                    }
                }, "playit-output-reader");
                playitOutputReader.setDaemon(true);
                playitOutputReader.start();
                System.out.println("[Playit Sidecar] Standalone tunnel agent active.");
            } catch (Exception e) {
                RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "playit.process.failed",
                        "reason=" + RuntimeLogger.quoteRuntimeLogField(e.getMessage()));
                System.err.println("[WARN] Failed to launch Playit sidecar: " + e.getMessage());
            }
        } else {
            RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "playit.process.skipped", "reason=binary_not_found");
            System.out.println("[Playit Sidecar] Notice: Standalone binary not found in bin/. Anycast tunnel skipped.");
        }

        // Check Java 25 requirement for PaperMC 26.3
        String java25Bin = ClusterUtils.resolveJava25Binary();
        if (java25Bin == null) {
            System.err.println("\n========================================================");
            System.err.printf("[JAVA ERROR] PaperMC 26.3 requires Java 25 or above! Current runtime: Java %d%n", Runtime.version().feature());
            System.err.println("  Please install Eclipse Adoptium Temurin 25 LTS:");
            System.err.println("  https://adoptium.net/temurin/releases/?version=25");
            System.err.println("========================================================\n");
            ServerKiller.cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
            return;
        }

        // 6. Launch Server Process with Piped Console Forwarding
        System.out.printf("[5/6] Executing server runtime (%s heap allocation, engine: %s)...%n", javaMemory, java25Bin);
        // Ensure Mojang EULA is accepted
        Path eulaFile = rootDir.resolve("eula.txt");
        try {
            if (!Files.exists(eulaFile) || Files.readString(eulaFile).contains("eula=false")) {
                Files.writeString(eulaFile, "# Accepted automatically by Minecraft Cluster Orchestrator\neula=true\n");
                System.out.println("[EULA] Mojang EULA automatically accepted.");
            }
        } catch (Exception ignored) {}

        ProcessBuilder pb = new ProcessBuilder(
                java25Bin,
                "-Dcluster.safe_launch=true",
                "-Xms" + javaMemory,
                "-Xmx" + javaMemory,
                "-jar", coreBinaryPath.toString(),
                "nogui"
        );
        pb.directory(rootDir.toFile());
        pb.redirectErrorStream(true);

        if (hasB2 && !CloudLockManager.isHostingSessionValidForLaunch(rootDir)) {
            System.err.println("\n[FAIL-STOP] Cloud hosting lease was lost before PaperMC boot. Aborting launch.");
            if (!ClusterUtils.isWorldEmpty(rootDir)) {
                ServerKiller.preserveLocalWorldAsRecovery(rootDir);
            }
            ServerKiller.cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
            return;
        }

        PaperFlushMonitor flushMonitor = new PaperFlushMonitor();
        PaperFlushMonitor.registerForWorkspace(rootDir, flushMonitor);

        ClusterSessionState.RecoveryInspection preBootInsp = ClusterSessionState.inspect(rootDir);
        ClusterSessionState preBootSession = preBootInsp.session();
        int dirtyBaseGen = resumedLocalSave && preBootSession.baseGeneration() > 0
                ? preBootSession.baseGeneration()
                : (preBootSession.baseGeneration() > 0
                        ? preBootSession.baseGeneration()
                        : (cCheck != null && cCheck.generation() > 0 ? cCheck.generation() : ClusterManifest.readLocalGeneration(rootDir)));
        int dirtyBaseInc = resumedLocalSave && preBootSession.baseIncrementalGen() >= 0
                ? preBootSession.baseIncrementalGen()
                : (preBootSession.baseIncrementalGen() >= 0
                        ? preBootSession.baseIncrementalGen()
                        : (cCheck != null ? Math.max(0, cCheck.incrementalGen()) : 0));
        boolean wasDirtyBeforeStart = preBootSession.unpushedChanges();
        String lockedIdForLaunch = CloudLockManager.getActiveLockId();
        if (!ClusterSessionState.markHostingDirtyBeforeMcStart(
                rootDir,
                lockedIdForLaunch,
                dirtyBaseGen,
                dirtyBaseInc,
                EmergencyModeFileState.isMarkerActive(rootDir),
                preBootSession.emergencyHost(),
                preBootSession.quotaResetAt()
        )) {
            PaperFlushMonitor.clearForWorkspace(rootDir);
            System.err.println("\n[FAIL-STOP] Session could not be marked active for launch (superseded or session write error).");
            ServerKiller.cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
            return;
        }

        HostMotd.applyHosterMotd(rootDir, localHost);
        Process launchedMcProcess;
        try {
            launchedMcProcess = pb.start();
        } catch (IOException startError) {
            PaperFlushMonitor.clearForWorkspace(rootDir);
            try {
                HostMotd.restoreHosterMotdAfterServerExit(rootDir);
            } catch (IOException restoreError) {
                startError.addSuppressed(restoreError);
            }
            if (!wasDirtyBeforeStart) {
                ClusterSessionState.rollbackUnstartedPreBootDirtyFlag(rootDir, lockedIdForLaunch);
            }
            ServerKiller.cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
            throw startError;
        }
        BufferedWriter processWriter = new BufferedWriter(new OutputStreamWriter(launchedMcProcess.getOutputStream(), StandardCharsets.UTF_8));
        ServerKiller.registerActiveMcProcess(launchedMcProcess, processWriter);

        Thread mcOutputTee = new Thread(() -> {
            try (BufferedReader mcReader = new BufferedReader(new InputStreamReader(
                    launchedMcProcess.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = mcReader.readLine()) != null) {
                    System.out.println(line);
                    flushMonitor.observeConsoleLine(line);
                }
            } catch (IOException ignored) {}
        }, "mc-console-tee");
        mcOutputTee.setDaemon(true);
        mcOutputTee.start();

        // Forward user keyboard input to Minecraft console
        Thread consoleForwarder = new Thread(() -> {
            try (BufferedReader consoleReader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = consoleReader.readLine()) != null) {
                    if ("stop".equalsIgnoreCase(line.trim())) {
                        ServerKiller.requestGracefulStop(rootDir, launchedMcProcess, processWriter);
                        break;
                    }
                    synchronized (processWriter) {
                        processWriter.write(line + "\n");
                        processWriter.flush();
                    }
                }
            } catch (IOException ignored) {}
        });
        consoleForwarder.setDaemon(true);
        consoleForwarder.start();

        awaitLocalServerReadyAndRestoreHosterMotd(launchedMcProcess, rootDir);
        int mcExitCode = launchedMcProcess.waitFor();
        try {
            mcOutputTee.join(2_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // 7. Normal Teardown
        ServerKiller.cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit,
                launchedMcProcess, processWriter);
        PaperFlushMonitor.clearForWorkspace(rootDir);
        if (mcExitCode != 0) {
            PlayitService.reapOrphanedPlayitProcess(rootDir);
        }
    }

    private static String readCliLine() {
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String line = reader.readLine();
            return line != null ? line : "";
        } catch (IOException e) {
            return "";
        }
    }

    private static void awaitLocalServerReadyAndRestoreHosterMotd(Process mcProcess, Path rootDir)
            throws InterruptedException {
        int port = 25565;
        if (rootDir != null) {
            try {
                Properties properties = HostMotd.loadServerProperties(rootDir.resolve("server.properties"));
                String portStr = properties.getProperty("server-port");
                if (portStr != null && !portStr.trim().isEmpty()) {
                    int parsed = Integer.parseInt(portStr.trim());
                    if (parsed > 0 && parsed <= 65535) {
                        port = parsed;
                    }
                }
            } catch (Exception ignored) {}
        }
        String targetAddr = "127.0.0.1:" + port;

        while (mcProcess.isAlive()) {
            if (MinecraftServerPinger.pingMinecraftServer(targetAddr).isOnline) {
                try {
                    HostMotd.restoreHosterMotdAfterServerReady(rootDir);
                    System.out.println("[HOSTER MOTD] Server loaded the host-specific MOTD; original server.properties restored locally.");
                    return;
                } catch (IOException e) {
                    System.err.println("[HOSTER MOTD GUARD] Could not restore server.properties yet: " + e.getMessage());
                }
            }
            Thread.sleep(1000);
        }
    }
}
