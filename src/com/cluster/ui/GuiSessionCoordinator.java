package com.cluster.ui;

import com.cluster.app.CleanupResult;
import com.cluster.app.LauncherApp;
import com.cluster.app.RecoveryCoordinator;
import com.cluster.app.ServerKiller;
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
import com.cluster.ui.component.ClusterTheme;
import com.cluster.ui.panel.DashboardPanel;
import com.cluster.util.ClusterUtils;
import com.cluster.util.ProcessRunner;
import com.cluster.util.RuntimeLogger;
import com.cluster.util.ToolDownloader;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Orchestrates GUI-triggered server hosting sessions: preflight collision/recovery checks,
 * distributed lock acquisition, Playit/Paper process spawning, lease fail-stop wiring, and shutdown cleanup.
 */
public final class GuiSessionCoordinator {

    private final GuiContext ctx;
    private final DashboardPanel dashboard;
    private final ClusterStatusPoller poller;

    public GuiSessionCoordinator(GuiContext ctx, DashboardPanel dashboard, ClusterStatusPoller poller) {
        this.ctx = ctx;
        this.dashboard = dashboard;
        this.poller = poller;
    }

    public void launchServerSession() {
        Path activeRoot = ctx.rootDir;
        RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "application.start.requested",
                "source=gui, localServerRunning=" + ctx.isServerRunning
                        + ", coreUpdateInProgress=" + ctx.coreUpdateInProgress.get()
                        + ", emergencyPushInProgress=" + ctx.emergencyPushInProgress.get());
        if (ctx.coreUpdateInProgress.get()) {
            RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "application.start.blocked",
                    "source=gui, reason=core_update_in_progress");
            JOptionPane.showMessageDialog(ctx.frame,
                    "Wait for the server core update to finish before starting the cluster.",
                    "Core Update In Progress", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (ctx.emergencyPushInProgress.get()) {
            RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "application.start.blocked",
                    "source=gui, reason=emergency_push_in_progress");
            JOptionPane.showMessageDialog(ctx.frame,
                    "Wait for Push & Unlock to finish before starting the server.",
                    "Push In Progress", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (ctx.isServerRunning || !ctx.launchWorkerActive.compareAndSet(false, true)) {
            RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "application.start.blocked",
                    "source=gui, reason=server_already_running");
            return;
        }
        if (!ClusterUtils.isPortAvailable(25565)) {
            ctx.launchWorkerActive.set(false);
            dashboard.appendConsoleLog("[ERROR] Port 25565 is currently occupied.");
            JOptionPane.showMessageDialog(ctx.frame,
                    "Port 25565 is already bound by an active application or server.",
                    "Port 25565 Occupied", JOptionPane.WARNING_MESSAGE);
            return;
        }
        ServerKiller.prepareNewLaunchSession(activeRoot);
        if (PlayitService.reapOrphanedPlayitProcess(activeRoot) == PlayitService.ReapResult.BLOCKED_UNVERIFIED) {
            ctx.launchWorkerActive.set(false);
            JOptionPane.showMessageDialog(ctx.frame,
                    "The saved Playit process could not be safely identified. Close the old process or resolve its saved process record before starting another tunnel.",
                    "Playit Cleanup Required", JOptionPane.WARNING_MESSAGE);
            return;
        }
        ctx.isServerRunning = true;
        ctx.isServerStopping = false;
        ctx.closeWindowAfterShutdown.set(false);
        ctx.launchLeaseLost.set(false);
        ctx.launchAborted.set(false);
        ServerKiller.registerFailStopListener(reason -> {
            ctx.launchLeaseLost.set(true);
            SwingUtilities.invokeLater(() -> {
                ctx.isServerStopping = true;
                RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "shutdown.requested",
                        "source=gui, emergency=" + EmergencyModeFileState.isMarkerActive(activeRoot));
                dashboard.setPrimaryActionLeaseLost();
                if (ctx.heartbeatScheduler != null && !ctx.heartbeatScheduler.isShutdown()) {
                    ctx.heartbeatScheduler.shutdownNow();
                }
                poller.showServerStoppingRadarStatus();
                dashboard.appendConsoleLog("[FAIL-STOP] Cloud ownership lost or superseded: " + reason);
                dashboard.appendConsoleLog("[FAIL-STOP] Halting Playit tunnel & Minecraft server; local world and recovery state will be reported after shutdown.");
            });
        });
        dashboard.setClusterSelectorEnabled(false);

        dashboard.setPrimaryActionStarting();
        dashboard.resetMilestones();

        ctx.activeLaunchTask = ctx.workerPool.submit(() -> {
            try {
                Path cfg = activeRoot.resolve("config.json");
                String json = Files.readString(cfg);

                String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
                String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
                String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
                String duckDomain = ClusterUtils.extractJsonString(json, "domain");
                String duckToken = ClusterUtils.extractJsonString(json, "token");
                String javaMemory = ClusterUtils.extractJsonString(json, "java_memory");
                if (javaMemory == null || javaMemory.isEmpty()) javaMemory = "6G";

                int staleMin = ClusterUtils.extractJsonInt(json, "stale_timeout_minutes", 12);
                int configuredHeartbeatSec = ClusterUtils.extractJsonInt(json, "heartbeat_seconds", 300);
                int heartbeatSec = CloudLockManager.getEffectiveHeartbeatSeconds(staleMin, configuredHeartbeatSec);
                if (heartbeatSec != configuredHeartbeatSec) {
                    dashboard.appendConsoleLog("[CONFIG] heartbeat_seconds=" + configuredHeartbeatSec
                            + " exceeds the safe lease interval; using " + heartbeatSec + " seconds.");
                }
                int saveIntervalMin = ClusterUtils.extractJsonInt(json, "save_interval_minutes", 60);
                String bwLimit = ClusterUtils.extractJsonString(json, "b2_bandwidth_limit");
                if (bwLimit == null || bwLimit.isEmpty()) bwLimit = "10M";
                RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "session.config.loaded",
                        "staleTimeoutMinutes=" + staleMin
                                + ", heartbeatSeconds=" + heartbeatSec
                                + ", saveIntervalMinutes=" + saveIntervalMin
                                + ", bwLimit=" + bwLimit);

                ToolDownloader.ProvisionResult toolRes = ToolDownloader.ensureToolsInstalled(
                        activeRoot, msg -> SwingUtilities.invokeLater(() -> dashboard.appendConsoleLog(msg)));
                RuntimeLogger.logRuntimeEvent(activeRoot, toolRes.rcloneAvailable() ? "INFO" : "ERROR",
                        "preflight.tools.checked", "rcloneAvailable=" + toolRes.rcloneAvailable());
                if (!toolRes.rcloneAvailable()) {
                    dashboard.appendConsoleLog("[ABORT] Missing required cloud sync binary (rclone).");
                    abortLaunch("SYNC TOOL UNAVAILABLE (LAUNCH BLOCKED)\n\n" +
                            "Could not locate or download a verified rclone binary.\n" +
                            (toolRes.errorMessage() != null ? toolRes.errorMessage() : "Check internet access and retry."));
                    return;
                }
                String rclone = ClusterUtils.findRclone(activeRoot);
                String endpoint = ClusterUtils.extractJsonString(json, "b2_endpoint");
                String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, endpoint);
                String localHost = ClusterUtils.getHostName();
                Path lockPath = activeRoot.resolve(".server_active.lock");
                Path coreDat = activeRoot.resolve("bin").resolve("core.dat");

                // Milestone 1: Version Compatibility Check & Initial Cloud Manifest Read
                dashboard.updateMilestoneStep(0, "1. Version Check...", ClusterTheme.COLOR_AMBER, 15);
                dashboard.appendConsoleLog("[Step 1/5] Verifying cluster orchestrator compatibility...");
                boolean emergencyMarkerActiveAtStart = EmergencyModeFileState.isMarkerActive(activeRoot);
                CloudGenerationResult initialCloudCheck = ClusterManifest.checkCloudGeneration(activeRoot, rclone, b2Target);
                if (initialCloudCheck != null) {
                    ctx.lastCloudGenerationResult = initialCloudCheck;
                }
                boolean allowPreResetEmergencyBypass = emergencyMarkerActiveAtStart
                        && initialCloudCheck != null
                        && initialCloudCheck.status() == CloudGenerationResult.Status.QUOTA_EXCEEDED
                        && EmergencyHosting.canResumeEmergencyOfflineBeforeReset(activeRoot);
                String minCloudVer = (initialCloudCheck != null
                        && (initialCloudCheck.status() == CloudGenerationResult.Status.OK
                                || initialCloudCheck.status() == CloudGenerationResult.Status.FRESH_BUCKET))
                        ? initialCloudCheck.minOrchestratorVersion()
                        : null;
                boolean versionCompatible = (minCloudVer == null || minCloudVer.isEmpty()
                        || ClusterUtils.compareVersions(ClusterUtils.APP_VERSION, minCloudVer) >= 0);
                RuntimeLogger.logRuntimeEvent(activeRoot, versionCompatible ? "INFO" : "WARN",
                        "preflight.version.check",
                        "localVersion=" + ClusterUtils.APP_VERSION
                                + ", minCloudVersion=" + (minCloudVer != null && !minCloudVer.isEmpty() ? minCloudVer : "none")
                                + ", compatible=" + versionCompatible
                                + ", preResetEmergencyBypass=" + allowPreResetEmergencyBypass);
                if (!versionCompatible) {
                    dashboard.appendConsoleLog("[ABORT] Outdated orchestrator! Cluster requires v" + minCloudVer + " (Local is v" + ClusterUtils.APP_VERSION + ").");
                    abortLaunch("Cluster requires orchestrator v" + minCloudVer + ".\nYour local version is v" + ClusterUtils.APP_VERSION + ".\nPlease update your launcher before hosting to ensure world integrity.");
                    return;
                }
                dashboard.updateMilestoneStep(0, "1. Up to Date", ClusterTheme.COLOR_EMERALD, 20);

                // Port Check
                boolean portAvailable = ClusterUtils.isPortAvailable(25565);
                RuntimeLogger.logRuntimeEvent(activeRoot, portAvailable ? "INFO" : "ERROR",
                        "preflight.port.check", "port=25565, available=" + portAvailable);
                if (!portAvailable) {
                    dashboard.appendConsoleLog("[ERROR] Port 25565 is currently occupied.");
                    abortLaunch("Port 25565 is bound by another application.");
                    return;
                }

                // Active Host Priority Gate: only when clean locally (no recovery state) and cloud positively confirms a foreign lock
                boolean worldEmpty = ClusterUtils.isWorldEmpty(activeRoot);
                boolean divergentMarker = ServerKiller.hasDivergentMarker(activeRoot);
                boolean emergencyMarkerActive = EmergencyModeFileState.isMarkerActive(activeRoot);
                ClusterSessionState.RecoveryInspection localInsp = ClusterSessionState.inspect(activeRoot);
                RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "preflight.world.state",
                        "worldEmpty=" + worldEmpty
                                + ", localGeneration=" + ClusterManifest.readLocalGeneration(activeRoot)
                                + ", divergentMarker=" + divergentMarker
                                + ", emergencyMarker=" + emergencyMarkerActive);
                if (worldEmpty && !localInsp.requiresRecoveryOrDirtyPrompt() && b2Target != null && !b2Target.isEmpty()) {
                    CloudLockInspection lockInsp = CloudLockManager.inspectCloudLock(activeRoot, rclone, b2Target);
                    if (lockInsp.isActiveLock()) {
                        String lockHost = !lockInsp.host().isBlank() ? lockInsp.host() : "Active Peer";
                        RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "preflight.active_host_gate",
                                "triggered=true, lockHost=" + lockHost
                                        + ", status=" + lockInsp.status());
                        if (lockInsp.status() == CloudLockInspection.Status.ACTIVE_EMERGENCY) {
                            String reason = ctx.buildEmergencyReservationBlockedReason(lockHost);
                            dashboard.appendConsoleLog("[EMERGENCY LOCK] " + lockHost + " must push their local world before another host can start.");
                            abortLaunch(reason);
                            return;
                        }
                        dashboard.appendConsoleLog("[Active Host Priority Gate] Cluster is actively hosted by '" + lockHost + "'!");
                        String activeAddr = poller.resolveDynamicServerAddress();
                        if (activeAddr == null || activeAddr.isEmpty()) {
                            activeAddr = (duckDomain != null && !duckDomain.isEmpty())
                                    ? (duckDomain.contains(".") ? duckDomain : duckDomain + ".duckdns.org")
                                    : "the active cluster address";
                        }
                        abortLaunch("ACTIVE HOST PRIORITY GATE\n\n" +
                                "This cluster is actively hosted live by: " + lockHost + "\n\n" +
                                "Initial cloud downloads are paused to guarantee live gameplay backup bandwidth.\n" +
                                "Please connect directly to the active session at:\n" +
                                activeAddr);
                        return;
                    }
                    if (lockInsp.status() == CloudLockInspection.Status.TRANSIENT_ERROR
                            || lockInsp.status() == CloudLockInspection.Status.CORRUPT_OR_INVALID) {
                        RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "preflight.active_host_gate",
                                "triggered=false, blockedReason=" + lockInsp.status());
                        dashboard.appendConsoleLog("[SPLIT-BRAIN GUARD] Cloud lock verification failed: " + lockInsp.detailMessage());
                        abortLaunch("CLOUD LOCK VERIFICATION FAILED (LAUNCH BLOCKED)\n\n"
                                + lockInsp.detailMessage()
                                + "\n\nLaunch halted (fail-closed) to protect world integrity.");
                        return;
                    }
                }

                // Dual-Layer Tunnel Ping Guard: Prevent collisions if a peer is already live on the tunnel
                String sAddr = poller.resolveDynamicServerAddress();
                PingResult pingRes = MinecraftServerPinger.pingMinecraftServer(sAddr);
                RuntimeLogger.logRuntimeEvent(activeRoot, pingRes.isOnline ? "WARN" : "INFO", "preflight.tunnel.ping",
                        "endpoint=" + (sAddr != null && !sAddr.isBlank() ? sAddr : "unresolved")
                                + ", online=" + pingRes.isOnline
                                + ", players=" + pingRes.onlinePlayers + "/" + pingRes.maxPlayers
                                + ", latencyMs=" + pingRes.latencyMs);
                if (pingRes.isOnline) {
                    dashboard.appendConsoleLog(String.format("[COLLISION GUARD] Active Minecraft session detected on tunnel '%s' (%d players online, %dms)!", sAddr, pingRes.onlinePlayers, pingRes.latencyMs));
                    abortLaunch(String.format("ACTIVE MINECRAFT SESSION DETECTED ON TUNNEL!\n\n" +
                            "Endpoint: %s\nPlayers Online: %d/%d (%dms)\nMOTD: %s\n\n" +
                            "Launch blocked to prevent session conflict and world corruption.\n" +
                            "Please connect directly to the active server!", sAddr, pingRes.onlinePlayers, pingRes.maxPlayers, pingRes.latencyMs, pingRes.motd));
                    return;
                }

                // Milestone 2: Persistent Lock & Unpushed/Recovery State Resolution
                dashboard.updateMilestoneStep(1, "2. Cloud Lock...", ClusterTheme.COLOR_AMBER, 35);
                dashboard.appendConsoleLog("[Step 2/5] Inspecting local session state & acquiring cloud lock...");
                localInsp = ClusterSessionState.inspect(activeRoot);
                boolean isEmergency = EmergencyModeFileState.isMarkerActive(activeRoot);
                boolean skipWorldPull = false;
                boolean resumedLocalSave = false;
                String priorLockHolderHint = (initialCloudCheck != null && initialCloudCheck.lastHost() != null)
                        ? initialCloudCheck.lastHost()
                        : "";

                if (localInsp.requiresRecoveryOrDirtyPrompt()) {
                    RecoveryCoordinator.RecoveryProbe probe = RecoveryCoordinator.probe(
                            activeRoot, rclone, b2Target, initialCloudCheck);
                    if (probe.cloudLock() != null && probe.cloudLock().host() != null && !probe.cloudLock().host().isBlank()) {
                        priorLockHolderHint = probe.cloudLock().host();
                    }
                    switch (probe.recoveryCase()) {
                        case VERSION_GATE_BLOCKED -> {
                            dashboard.appendConsoleLog("[VERSION GATE] " + probe.summaryMessage());
                            abortLaunch(probe.summaryMessage());
                            return;
                        }
                        case CASE_B_EMERGENCY_PRE_RESET -> {
                            dashboard.appendConsoleLog("[EMERGENCY MODE] " + probe.summaryMessage());
                            RecoveryCoordinator.RecoveryActionOutcome outcome = RecoveryCoordinator.executeCaseAResumeHosting(
                                    activeRoot, rclone, b2Target, localHost, staleMin, heartbeatSec, probe);
                            if (!outcome.success()) {
                                abortLaunch(outcome.message());
                                return;
                            }
                            isEmergency = true;
                            skipWorldPull = outcome.shouldSkipWorldPull();
                            resumedLocalSave = true;
                        }
                        case CASE_B_CLOUD_UNREACHABLE_HOLD, CASE_C_BLOCKED_FOREIGN_HOST, CASE_D_FAIL_CLOSED -> {
                            dashboard.appendConsoleLog("[RECOVERY HOLD] " + probe.summaryMessage());
                            abortLaunch(probe.summaryMessage());
                            return;
                        }
                        case CASE_A_OWNED_NORMAL, CASE_A_OWNED_EMERGENCY -> {
                            String dirtyAge = LauncherApp.formatRelativeAge(localInsp.session().dirtySince());
                            String ageText = (dirtyAge == null || "unknown age".equals(dirtyAge) || "unknown".equals(dirtyAge))
                                    ? "" : "\nUnpushed state age: " + dirtyAge;
                            RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "ui.prompt.shown",
                                    "dialog=recovery_case_a, emergency=" + (probe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_A_OWNED_EMERGENCY));
                            Object[] options = {
                                    "Push Unpushed Save & Release Lock",
                                    "Resume Hosting Local Save",
                                    "Cancel"
                            };
                            int[] choiceHolder = new int[] { 2 };
                            try {
                                SwingUtilities.invokeAndWait(() -> choiceHolder[0] = JOptionPane.showOptionDialog(
                                        ctx.frame,
                                        probe.summaryMessage() + ageText + "\n\n"
                                                + "Choose whether to push your unpushed local save to Backblaze B2 and release the lock,\n"
                                                + "or resume hosting directly from this local save (skipping cloud pull).",
                                        "Unpushed Local Changes (Lock Held)",
                                        JOptionPane.DEFAULT_OPTION,
                                        JOptionPane.WARNING_MESSAGE,
                                        null,
                                        options,
                                        options[0]));
                            } catch (Exception ignored) {}
                            int choice = choiceHolder[0];
                            RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "ui.prompt.choice",
                                    "dialog=recovery_case_a, choice=" + choice);
                            if (choice == 0) {
                                RecoveryCoordinator.RecoveryActionOutcome outcome = RecoveryCoordinator.executeCaseAPushAndUnlock(
                                        activeRoot, rclone, b2Target, localHost, staleMin, bwLimit, probe, dashboard::appendConsoleLog);
                                dashboard.appendConsoleLog((outcome.success() ? "[SUCCESS] " : "[ERROR] ") + outcome.message());
                                finishPreBootWithoutLaunch(
                                        true,
                                        outcome.success() ? "Push & Unlock Complete" : "Push & Unlock Incomplete",
                                        outcome.message(),
                                        outcome.success() ? JOptionPane.INFORMATION_MESSAGE : JOptionPane.WARNING_MESSAGE);
                                if (outcome.success()) {
                                    SwingUtilities.invokeLater(() -> ctx.showPostPushExportPrompt(ClusterManifest.readLocalGeneration(activeRoot)));
                                }
                                return;
                            } else if (choice == 1) {
                                RecoveryCoordinator.RecoveryActionOutcome outcome = RecoveryCoordinator.executeCaseAResumeHosting(
                                        activeRoot, rclone, b2Target, localHost, staleMin, heartbeatSec, probe);
                                if (!outcome.success()) {
                                    finishPreBootWithoutLaunch(true, "Resume Blocked", outcome.message(), JOptionPane.WARNING_MESSAGE);
                                    return;
                                }
                                isEmergency = EmergencyModeFileState.isMarkerActive(activeRoot);
                                skipWorldPull = outcome.shouldSkipWorldPull();
                                resumedLocalSave = true;
                            } else {
                                dashboard.appendConsoleLog("[CANCELLED] Launch cancelled; unpushed local save and cloud lock preserved.");
                                finishPreBootWithoutLaunch(false, null, null, JOptionPane.PLAIN_MESSAGE);
                                return;
                            }
                        }
                        case CASE_C_MATCHING_TUPLE -> {
                            String dirtyAge = LauncherApp.formatRelativeAge(localInsp.session().dirtySince());
                            String ageText = (dirtyAge == null || "unknown age".equals(dirtyAge) || "unknown".equals(dirtyAge))
                                    ? "" : "\nLocal save age: " + dirtyAge;
                            RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "ui.prompt.shown",
                                    "dialog=recovery_case_c_matching");
                            Object[] options = {
                                    "Resume This Local Save",
                                    "Push Local & Unlock",
                                    "Stash Local & Pull Cloud",
                                    "Cancel"
                            };
                            int[] choiceHolder = new int[] { 3 };
                            try {
                                SwingUtilities.invokeAndWait(() -> choiceHolder[0] = JOptionPane.showOptionDialog(
                                        ctx.frame,
                                        probe.summaryMessage() + ageText + "\n\n"
                                                + "• Resume This Local Save: Safely archives a backup in backups/, acquires a fresh cloud lock,\n"
                                                + "  keeps your local progress intact, and boots without pulling.\n"
                                                + "• Push Local & Unlock: Archives a backup in backups/, acquires a fresh lock, pushes your local\n"
                                                + "  save, and releases the lock without starting the server.\n"
                                                + "• Stash Local & Pull Cloud: Archives your local world in backups/ and syncs the cloud copy instead.",
                                        "Local Recovery Available",
                                        JOptionPane.DEFAULT_OPTION,
                                        JOptionPane.WARNING_MESSAGE,
                                        null,
                                        options,
                                        options[0]));
                            } catch (Exception ignored) {}
                            int choice = choiceHolder[0];
                            RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "ui.prompt.choice",
                                    "dialog=recovery_case_c_matching, choice=" + choice);
                            if (choice == 0) {
                                RecoveryCoordinator.RecoveryActionOutcome outcome = RecoveryCoordinator.executeCaseCLocalResume(
                                        activeRoot, rclone, b2Target, localHost, staleMin, heartbeatSec, probe);
                                if (!outcome.success()) {
                                    finishPreBootWithoutLaunch(true, "Local Resume Blocked", outcome.message(), JOptionPane.WARNING_MESSAGE);
                                    return;
                                }
                                isEmergency = false;
                                skipWorldPull = outcome.shouldSkipWorldPull();
                                resumedLocalSave = true;
                            } else if (choice == 1) {
                                RecoveryCoordinator.RecoveryActionOutcome outcome = RecoveryCoordinator.executeCaseCPushAndUnlock(
                                        activeRoot, rclone, b2Target, localHost, staleMin, heartbeatSec, bwLimit, probe, dashboard::appendConsoleLog);
                                dashboard.appendConsoleLog((outcome.success() ? "[SUCCESS] " : "[ERROR] ") + outcome.message());
                                finishPreBootWithoutLaunch(
                                        true,
                                        outcome.success() ? "Push & Unlock Complete" : "Push & Unlock Incomplete",
                                        outcome.message(),
                                        outcome.success() ? JOptionPane.INFORMATION_MESSAGE : JOptionPane.WARNING_MESSAGE);
                                if (outcome.success()) {
                                    SwingUtilities.invokeLater(() -> ctx.showPostPushExportPrompt(ClusterManifest.readLocalGeneration(activeRoot)));
                                }
                                return;
                            } else if (choice == 2) {
                                RecoveryCoordinator.RecoveryActionOutcome outcome = RecoveryCoordinator.executeCaseCStashAndPull(
                                        activeRoot, rclone, b2Target, localHost, staleMin, heartbeatSec, probe);
                                if (!outcome.success()) {
                                    finishPreBootWithoutLaunch(true, "Stash & Pull Incomplete", outcome.message(), JOptionPane.WARNING_MESSAGE);
                                    return;
                                }
                                isEmergency = false;
                                skipWorldPull = outcome.shouldSkipWorldPull();
                            } else {
                                dashboard.appendConsoleLog("[CANCELLED] Launch cancelled; local save preserved.");
                                finishPreBootWithoutLaunch(false, null, null, JOptionPane.PLAIN_MESSAGE);
                                return;
                            }
                        }
                        case CASE_C_STASH_ONLY -> {
                            RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "ui.prompt.shown",
                                    "dialog=recovery_case_c_stash");
                            Object[] options = {
                                    "Stash Local & Pull Cloud",
                                    "Cancel"
                            };
                            int[] choiceHolder = new int[] { 1 };
                            try {
                                SwingUtilities.invokeAndWait(() -> choiceHolder[0] = JOptionPane.showOptionDialog(
                                        ctx.frame,
                                        probe.summaryMessage() + "\n\n"
                                                + "Local resume is blocked because the cloud world advanced or local base metadata is unreliable.\n"
                                                + "Stash your local save safely into backups/ and pull cloud Gen #"
                                                + probe.cloudManifest().worldTuple().format() + "?",
                                        "Cloud Sync Recovery Required",
                                        JOptionPane.DEFAULT_OPTION,
                                        JOptionPane.WARNING_MESSAGE,
                                        null,
                                        options,
                                        options[0]));
                            } catch (Exception ignored) {}
                            int choice = choiceHolder[0];
                            RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "ui.prompt.choice",
                                    "dialog=recovery_case_c_stash, choice=" + choice);
                            if (choice == 0) {
                                RecoveryCoordinator.RecoveryActionOutcome outcome = RecoveryCoordinator.executeCaseCStashAndPull(
                                        activeRoot, rclone, b2Target, localHost, staleMin, heartbeatSec, probe);
                                if (!outcome.success()) {
                                    finishPreBootWithoutLaunch(true, "Stash & Pull Incomplete", outcome.message(), JOptionPane.WARNING_MESSAGE);
                                    return;
                                }
                                isEmergency = false;
                                skipWorldPull = outcome.shouldSkipWorldPull();
                            } else {
                                dashboard.appendConsoleLog("[CANCELLED] Launch cancelled; local save preserved.");
                                finishPreBootWithoutLaunch(false, null, null, JOptionPane.PLAIN_MESSAGE);
                                return;
                            }
                        }
                        case NONE -> {
                            if (!CloudLockManager.acquireCloudLock(activeRoot, rclone, b2Target, localHost, staleMin, heartbeatSec)) {
                                abortLaunch("Could not acquire cloud lock.");
                                return;
                            }
                        }
                    }
                    if (isEmergency) {
                        dashboard.appendConsoleLog("[EMERGENCY MODE] Persistent cloud reservation verified. No heartbeat is required. "
                                + EmergencyHosting.getEmergencyQuotaResetInstructions(activeRoot));
                    }
                } else if (!CloudLockManager.acquireCloudLock(activeRoot, rclone, b2Target, localHost, staleMin, heartbeatSec)) {
                    String emergencyHost = CloudLockManager.getLastEmergencyReservationHost();
                    if (emergencyHost != null && !emergencyHost.isBlank()) {
                        String reason = ctx.buildEmergencyReservationBlockedReason(emergencyHost);
                        dashboard.appendConsoleLog("[EMERGENCY LOCK] " + emergencyHost + " must push their local world before another host can start.");
                        abortLaunch(reason);
                        return;
                    }
                    if (initialCloudCheck != null &&
                        initialCloudCheck.status() == CloudGenerationResult.Status.QUOTA_EXCEEDED &&
                        !ClusterUtils.isWorldEmpty(activeRoot)) {
                        int localGenForOffer = ClusterManifest.readLocalGeneration(activeRoot);
                        RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "ui.prompt.shown",
                                "dialog=emergency_mode_offer, cachedCloudStatus=" + initialCloudCheck.status()
                                        + ", localGeneration=" + localGenForOffer);
                        final int[] emChoice = new int[]{ JOptionPane.NO_OPTION };
                        try {
                            SwingUtilities.invokeAndWait(() -> emChoice[0] = JOptionPane.showConfirmDialog(ctx.frame,
                                    "Backblaze B2 Daily Quota Exceeded.\n\n" +
                                    "You have an existing local world save (Generation #" + localGenForOffer + ").\n" +
                                    "Would you like to start in Emergency Local Mode?\n\n" +
                                    "• The server will run locally with Playit tunnel enabled for friends.\n" +
                                    "• A persistent cloud reservation will block other hosts; no heartbeat is required.\n" +
                                    "• World progress remains local until a final push succeeds and releases the reservation.\n" +
                                    "• " + EmergencyHosting.getEmergencyQuotaResetInstructions(activeRoot) + "\n" +
                                    "• At/after that reset, stop safely and push your save; the lock does not clear automatically.\n" +
                                    "• If the host is lost before pushing, an administrator must force-unlock the cluster.",
                                    "Activate Emergency Local Mode?", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE));
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        } catch (Exception ignored) {}
                        boolean acceptedEmergency = emChoice[0] == JOptionPane.YES_OPTION;
                        RuntimeLogger.logRuntimeEvent(activeRoot, acceptedEmergency ? "INFO" : "WARN",
                                "ui.prompt.choice",
                                "dialog=emergency_mode_offer, choice=" + (acceptedEmergency ? "YES" : "NO"));
                        if (acceptedEmergency) {
                            String emergencyLockId = EmergencyHosting.acquireEmergencyCloudLock(
                                    activeRoot, rclone, b2Target, localHost, staleMin);
                            if (emergencyLockId == null) {
                                String existingReservationHost = CloudLockManager.getLastEmergencyReservationHost();
                                if (existingReservationHost != null && !existingReservationHost.isBlank()) {
                                    String reason = ctx.buildEmergencyReservationBlockedReason(existingReservationHost);
                                    dashboard.appendConsoleLog("[EMERGENCY LOCK] " + existingReservationHost + " has not pushed and released their reservation.");
                                    abortLaunch(reason);
                                    return;
                                }
                                abortLaunch("EMERGENCY RESERVATION FAILED\n\n" +
                                        "The cloud lock could not be written and verified. Emergency hosting is blocked to prevent split-brain.");
                                return;
                            }
                            if (!EmergencyHosting.activateEmergencyMode(activeRoot, localHost,
                                    localGenForOffer, "QUOTA_EXCEEDED", emergencyLockId)) {
                                abortLaunch("EMERGENCY MARKER FAILED\n\n" +
                                        "The persistent cloud reservation was acquired, but its local owner marker could not be written.\n" +
                                        "Hosting is blocked. Use Emergency Force Unlock only after confirming no server is running.");
                                return;
                            }
                            isEmergency = true;
                            dashboard.appendConsoleLog("[EMERGENCY MODE] Persistent cloud reservation verified; normal heartbeat is disabled. "
                                    + EmergencyHosting.getEmergencyQuotaResetInstructions(activeRoot)
                                    + " Stop safely and push your local world to release the lock.");
                        } else {
                            abortLaunch("CLOUD QUOTA EXCEEDED (LAUNCH BLOCKED)\n\n" +
                                    "Backblaze B2 daily download/transaction quota exceeded.\n" +
                                    "Free quota resets automatically at 00:00 UTC (in " + CloudSyncService.getTimeUntilUtcMidnightFormatted() + ").");
                            return;
                        }
                    } else {
                        RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "emergency.offer.skipped",
                                "cachedCloudStatus=" + (initialCloudCheck != null ? initialCloudCheck.status() : "none")
                                        + ", worldEmpty=" + worldEmpty);
                        dashboard.appendConsoleLog("[ABORT] Lock acquisition refused (Cluster is active on another host or cloud unreachable).");
                        abortLaunch("CLOUD LOCK REFUSED (LAUNCH BLOCKED)\n\n" +
                                "The orchestrator cannot secure exclusive hosting rights on Backblaze B2:\n" +
                                "• Either another host is actively hosting this cluster, or\n" +
                                "• Network / credential errors prevented cloud lock verification.\n\n" +
                                "Launch has been safely halted to prevent split-brain conflicts.");
                        return;
                    }
                }
                if (!isEmergency && !allowPreResetEmergencyBypass) {
                    RemoteStopService.cancelRemoteStop(activeRoot, rclone, b2Target);
                }
                CloudLockManager.writeLockFile(lockPath, localHost);
                dashboard.updateMilestoneStep(1, isEmergency ? "2. Lock Acquired (Emergency)" : "2. Lock Acquired", ClusterTheme.COLOR_EMERALD, 40);

                // Start heartbeat scheduler immediately to protect lease during inbound sync
                if (b2Target != null && !b2Target.isEmpty() && !isEmergency) {
                    if (ctx.heartbeatScheduler != null && !ctx.heartbeatScheduler.isShutdown()) {
                        ctx.heartbeatScheduler.shutdownNow();
                    }
                    ctx.heartbeatScheduler = Executors.newScheduledThreadPool(2);
                    ServerKiller.registerHeartbeatScheduler(ctx.heartbeatScheduler);
                    final String finalB2 = b2Target;
                    final String finalRclone = rclone;
                    ctx.heartbeatScheduler.scheduleAtFixedRate(() -> {
                        try {
                            CloudLockManager.writeLockFile(lockPath, localHost);
                            CloudLockManager.renewHostingLease(activeRoot, finalRclone, finalB2, localHost);
                        } catch (Exception ignored) {}
                    }, heartbeatSec, heartbeatSec, TimeUnit.SECONDS);
                }
                final String hookRclone = rclone;
                final String hookB2Target = b2Target;
                final String hookHost = localHost;
                final int hookStaleMin = staleMin;
                final String hookBwLimit = bwLimit;
                ServerKiller.registerShutdownHook(new Thread(() ->
                        ServerKiller.cleanup(activeRoot, lockPath, hookRclone, hookB2Target, hookHost, hookStaleMin, hookBwLimit,
                                ServerKiller.getActiveMcProcess(), ServerKiller.getActiveMcStdin(), true),
                        "gui-cluster-shutdown-hook"));

                // Milestone 3: World Sync, Admin Distribution & Mandatory Core Binary Verification
                dashboard.updateMilestoneStep(2, "3. Verifying Cloud...", ClusterTheme.COLOR_AMBER, 55);
                dashboard.appendConsoleLog("[Step 3/5] Verifying cloud generation & assessing bandwidth...");
                CloudGenerationResult cloudCheck = initialCloudCheck;
                if (isEmergency) {
                    int emergencyBaseGen = ClusterManifest.readLocalGeneration(activeRoot);
                    RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "sync.pull.emergency_bypass",
                            "localGeneration=" + emergencyBaseGen);
                    dashboard.appendConsoleLog(String.format("[EMERGENCY MODE] Active: Bypassing cloud pull. Hosting locally on Base Generation #%d.", emergencyBaseGen));
                    dashboard.updateMilestoneStep(2, "3. Emergency Base (#" + emergencyBaseGen + ")", ClusterTheme.COLOR_AMBER, 65);
                } else {
                    if (cloudCheck == null || (cloudCheck.status() != CloudGenerationResult.Status.OK
                            && cloudCheck.status() != CloudGenerationResult.Status.FRESH_BUCKET)) {
                        cloudCheck = ClusterManifest.checkCloudGeneration(activeRoot, rclone, b2Target);
                    }
                    if (cloudCheck.status() != CloudGenerationResult.Status.OK && cloudCheck.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
                        dashboard.appendConsoleLog("[SPLIT-BRAIN GUARD] Cloud check failed: " + cloudCheck.detailMessage());
                        abortLaunch("CLOUD STATE INDETERMINATE (LAUNCH BLOCKED)\n\n" +
                                "The orchestrator cannot verify the remote cloud state:\n" +
                                "Reason: " + cloudCheck.detailMessage() + "\n\n" +
                                "Launch has been safely blocked to prevent split-brain collisions.\n" +
                                "Please check your internet connection, VM clock, or B2 keys in Settings.");
                        return;
                    }

                    int cloudGen = cloudCheck.generation();
                    ClusterManifest.WorldTuple cloudTuple = cloudCheck.worldTuple();
                    ClusterManifest.WorldTuple localTuple = ClusterManifest.readLocalTuple(activeRoot);

                    if (skipWorldPull) {
                        if (resumedLocalSave) {
                            CloudSyncService.syncAdminDistribution(activeRoot, rclone, b2Target);
                            dashboard.appendConsoleLog("[B2 Sync] Resuming local world state (#" + localTuple.format() + "); admin distribution synced, world pull skipped.");
                            dashboard.updateMilestoneStep(2, "3. Local Resumed (#" + localTuple.format() + ")", ClusterTheme.COLOR_EMERALD, 65);
                        } else {
                            dashboard.appendConsoleLog("[B2 Sync] Recovery cloud state (#" + cloudTuple.format() + ") synchronized cleanly.");
                            dashboard.updateMilestoneStep(2, "3. Synchronized (#" + cloudTuple.format() + ")", ClusterTheme.COLOR_EMERALD, 65);
                        }
                    } else if (!ServerKiller.hasDivergentMarker(activeRoot)
                            && cloudTuple.generation() > 0 && localTuple.equals(cloudTuple)
                            && !ClusterUtils.isWorldEmpty(activeRoot)) {
                        CloudSyncService.syncAdminDistribution(activeRoot, rclone, b2Target);
                        RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "sync.pull.zero_egress",
                                "cloudTuple=" + cloudTuple.format() + ", localTuple=" + localTuple.format());
                        dashboard.appendConsoleLog(String.format("[B2 Sync] Local base matches Cloud Generation #%s. Zero-egress bypass active (0 MB downloaded).", cloudTuple.format()));
                        dashboard.updateMilestoneStep(2, "3. Synchronized (0 MB)", ClusterTheme.COLOR_EMERALD, 65);
                    } else {
                        double estMb = CloudSyncService.estimateEgressMb(activeRoot, rclone, b2Target, cloudGen);
                        dashboard.appendConsoleLog(String.format("[B2 Sync] Cloud sync volume: %.1f MB estimated.", estMb));
                        String egressBlockReason = CloudSyncService.getBlockedEgressReason(activeRoot, estMb);
                        if (egressBlockReason != null) {
                            abortLaunch(egressBlockReason);
                            return;
                        } else if (estMb >= 350.0) {
                            final double finalEst = estMb;
                            final int[] userChoice = new int[]{ JOptionPane.NO_OPTION };
                            try {
                                SwingUtilities.invokeAndWait(() -> userChoice[0] = JOptionPane.showConfirmDialog(ctx.frame,
                                        String.format("Large Cloud Sync Advisory:\n\n" +
                                                "Approximately %.1f MB of chunk diffs will be downloaded (~%.0f%% of daily quota).\n" +
                                                "Do you want to proceed with cloud download, or cancel to import a co-host sync pack?",
                                                finalEst, (finalEst / 1000.0) * 100),
                                        "Cloud Bandwidth Advisory", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE));
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            } catch (Exception ignored) {}
                            if (userChoice[0] != JOptionPane.YES_OPTION) {
                                abortLaunch("Launch cancelled by user to preserve cloud download bandwidth.");
                                return;
                            }
                        }

                        CloudSyncService.syncAdminDistribution(activeRoot, rclone, b2Target);
                        boolean syncOk = CloudSyncService.pullFromB2(
                                activeRoot, rclone, b2Target, staleMin, true,
                                cloudGen, cloudCheck.incrementalGen(), estMb, false, false);
                        if (!syncOk) {
                            dashboard.appendConsoleLog("[ABORT] World synchronization failed.");
                            abortLaunch("WORLD SYNCHRONIZATION FAILED (LAUNCH BLOCKED)\n\n" +
                                    "Could not complete incremental sync with Backblaze B2.\n" +
                                    "Launch has been halted to prevent hosting an out-of-sync local world.");
                            return;
                        }
                        dashboard.appendConsoleLog(String.format("[B2 Sync] Inbound synchronization completed (%.1f MB).", estMb));
                        dashboard.updateMilestoneStep(2, "3. Synchronized", ClusterTheme.COLOR_EMERALD, 65);
                    }

                    // Mandatory Server Core Verification / Forced Update (runs even on 0 MB world bypass)
                    dashboard.updateMilestoneStep(2, "3. Verifying Core JAR...", ClusterTheme.COLOR_AMBER, 70);
                    boolean coreSynced = CloudSyncService.ensureCoreBinarySynchronized(activeRoot, rclone, b2Target, cloudCheck, dashboard::appendConsoleLog);
                    if (!coreSynced) {
                        abortLaunch("SERVER CORE SYNCHRONIZATION FAILED (LAUNCH BLOCKED)\n\n" +
                                "Could not acquire or SHA-256 verify bin/core.dat matching the cluster manifest.\n" +
                                "Launch has been halted so this node does not run an incompatible or outdated Minecraft core.");
                        return;
                    }
                    if (abortLaunchIfLeaseLost("after server core sync")) return;
                    dashboard.updateMilestoneStep(2, "3. Core Verified", ClusterTheme.COLOR_EMERALD, 75);
                }

                // Playit Sidecar Daemon
                if (!Files.isRegularFile(activeRoot.resolve("bin").resolve("core.dat"))) {
                    abortLaunch("SERVER CORE MISSING (LAUNCH BLOCKED)\n\n" +
                            "No bin/core.dat is available after cloud synchronization. Emergency and standalone launches require a locally installed server JAR.");
                    return;
                }
                WorldStructureValidationResult structCheck = CloudSyncService.validateWorldStructureForSync(activeRoot);
                if (!structCheck.valid()) {
                    dashboard.appendConsoleLog("[STRUCTURE GUARD] " + structCheck.detailedMessage());
                    abortLaunch("UNSYNCED DIRECTORY OR DIMENSION STRUCTURE (LAUNCH BLOCKED)\n\n" + structCheck.detailedMessage());
                    return;
                }
                if (abortLaunchIfLeaseLost("before Playit startup")) return;
                ClusterGuardUpdater.ensureClusterGuardForServerStart(activeRoot, dashboard::appendConsoleLog);
                PlayitService.purgeLegacyPlayitPlugin(activeRoot);
                String playitBin = PlayitService.findPlayit(activeRoot);
                if (playitBin != null) {
                    dashboard.appendConsoleLog("[Playit Sidecar] Launching Anycast tunnel agent...");
                    try {
                        Path clusterSecret = PlayitService.prepareClusterSecretPath(activeRoot, playitBin);
                        ProcessBuilder pb = new ProcessBuilder(PlayitService.buildPlayitStartCommand(playitBin, clusterSecret));
                        pb.directory(activeRoot.toFile());
                        pb.redirectErrorStream(true);
                        ctx.activePlayitProcess = pb.start();
                        ServerKiller.registerActivePlayitProcess(ctx.activePlayitProcess);
                        PlayitService.recordStartedPlayitProcess(activeRoot, ctx.activePlayitProcess);
                        RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "playit.process.started",
                                "pid=" + ctx.activePlayitProcess.pid());
                        if (!CloudLockManager.isHostingSessionValidForLaunch(activeRoot) || ctx.launchLeaseLost.get()) {
                            ServerKiller.failStopActiveHosting(activeRoot, "Lease lost while Playit was starting.");
                        }
                        Process startedPlayitProcess = ctx.activePlayitProcess;
                        final String conflictHolderHint = priorLockHolderHint;
                        final AtomicBoolean conflictDialogShown = new AtomicBoolean(false);
                        ctx.workerPool.submit(() -> {
                            PlayitOutputFilter outputFilter = new PlayitOutputFilter();
                            PlayitOutputFilter logFilter = new PlayitOutputFilter();
                            boolean claimNoticeLogged = false;
                            try (BufferedReader pr = new BufferedReader(new InputStreamReader(startedPlayitProcess.getInputStream(), StandardCharsets.UTF_8))) {
                                String pline;
                                while ((pline = pr.readLine()) != null) {
                                    String cleanLine = PlayitService.stripAnsi(pline);
                                    poller.checkLineForServerAddress(cleanLine);
                                    PlayitService.logPlayitOutputLine(activeRoot, logFilter, pline);
                                    if (outputFilter.checkForTunnelConflict(cleanLine)) {
                                        RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "playit.conflict.detected",
                                                "line=" + RuntimeLogger.quoteRuntimeLogField(cleanLine));
                                        String conflictMsg = "Duplicate Playit tunnel session or takeover detected: " + cleanLine
                                                + (conflictHolderHint.isBlank() ? "" : "\nLast observed cloud lock holder: " + conflictHolderHint)
                                                + "\nVerify whether another host still has Playit open.";
                                        dashboard.appendConsoleLog("[PLAYIT CONFLICT] " + conflictMsg.replace('\n', ' '));
                                        if (!conflictDialogShown.getAndSet(true) && !GraphicsEnvironment.isHeadless()) {
                                            SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                                                    ctx.frame, conflictMsg, "Playit Tunnel Conflict", JOptionPane.WARNING_MESSAGE));
                                        }
                                    }
                                    if (!cleanLine.isEmpty() && outputFilter.shouldLog(cleanLine)) {
                                        dashboard.appendConsoleLog("[PlayIt] " + cleanLine);
                                    }
                                    String claimUrl = PlayitService.extractPlayitClaimUrl(cleanLine);
                                    if (!claimNoticeLogged && (claimUrl != null || PlayitService.isPlayitClaimPromptLine(cleanLine))) {
                                        claimNoticeLogged = true;
                                        dashboard.appendConsoleLog("[Playit Sidecar] Claim link ready for this server (" + clusterSecret.getFileName() + ")"
                                                + (claimUrl != null ? ": " + claimUrl : "."));
                                        if (claimUrl != null && !GraphicsEnvironment.isHeadless()) {
                                            SwingUtilities.invokeLater(() -> showPlayitClaimPromptDialog(claimUrl, clusterSecret));
                                        }
                                    }
                                }
                            } catch (IOException e) {
                                if (startedPlayitProcess.isAlive()) {
                                    dashboard.appendConsoleLog("[WARN] PlayIt output reader failed: " + e.getMessage());
                                }
                            } finally {
                                PlayitService.logPlayitProcessExit(activeRoot, startedPlayitProcess, ctx.isServerStopping);
                                if (!ctx.isServerStopping) {
                                    PlayitService.reapOrphanedPlayitProcess(activeRoot);
                                }
                            }
                        });
                    } catch (Exception e) {
                        RuntimeLogger.logRuntimeEvent(activeRoot, "ERROR", "playit.process.failed",
                                "reason=" + RuntimeLogger.quoteRuntimeLogField(e.getMessage()));
                        dashboard.appendConsoleLog("[WARN] PlayIt daemon launch warning: " + e.getMessage());
                    }
                } else {
                    RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "playit.process.skipped", "reason=binary_not_found");
                    dashboard.appendConsoleLog("[Playit Sidecar] Notice: playit binary not found in bin/ or folder. Standalone tunnel skipped.");
                }

                // Dynamic DNS
                if (duckToken != null && !duckToken.isEmpty() && !duckToken.startsWith("YOUR_")) {
                    String ip = ClusterUtils.getTailscaleIp();
                    if (ip == null || ip.isEmpty()) ip = "127.0.0.1";
                    ClusterUtils.updateDuckDns(duckDomain, duckToken, ip);
                }

                // Heartbeat and Autosave Scheduler
                final String finalB2 = b2Target;
                final String finalRclone = rclone;
                final String finalBw = bwLimit;
                final boolean finalEmergency = isEmergency;

                if (ctx.heartbeatScheduler == null || ctx.heartbeatScheduler.isShutdown()) {
                    ctx.heartbeatScheduler = Executors.newScheduledThreadPool(2);
                    ServerKiller.registerHeartbeatScheduler(ctx.heartbeatScheduler);
                    ctx.heartbeatScheduler.scheduleAtFixedRate(() -> {
                        try {
                            CloudLockManager.writeLockFile(lockPath, localHost);
                            if (!finalEmergency && finalB2 != null && !finalB2.isEmpty()) {
                                CloudLockManager.renewHostingLease(activeRoot, finalRclone, finalB2, localHost);
                            }
                        } catch (Exception ignored) {}
                    }, heartbeatSec, heartbeatSec, TimeUnit.SECONDS);
                }

                if (finalB2 != null && !finalB2.isEmpty()) {
                    ctx.heartbeatScheduler.scheduleAtFixedRate(() -> {
                        try {
                            RemoteStopService.checkRemoteStopSignal(activeRoot, finalRclone, finalB2, ctx.activeMcStdin);
                        } catch (Exception ignored) {}
                    }, 60, 60, TimeUnit.SECONDS);
                }

                if (finalB2 != null && !finalB2.isEmpty() && saveIntervalMin > 0) {
                    ctx.heartbeatScheduler.scheduleAtFixedRate(() -> {
                        CloudSyncService.triggerIncrementalPush(activeRoot, finalRclone, finalB2, finalBw, ctx.activeMcStdin);
                    }, saveIntervalMin, saveIntervalMin, TimeUnit.MINUTES);
                }

                // Milestone 4: Paper Boot
                dashboard.updateMilestoneStep(3, "4. Booting Paper...", ClusterTheme.COLOR_AMBER, 80);
                dashboard.appendConsoleLog("[Step 4/5] Executing PaperMC engine (" + javaMemory + " heap)...");

                if (!Files.exists(coreDat)) {
                    abortLaunch("Server binary missing: bin/core.dat");
                    return;
                }

                // Check Java 25 requirement for PaperMC 26.3
                String java25Bin = ClusterUtils.resolveJava25Binary();
                if (java25Bin == null) {
                    dashboard.appendConsoleLog("[ERROR] PaperMC 26.3 requires Java 25 LTS or above! Current runtime is Java " + Runtime.version().feature() + ".");
                    SwingUtilities.invokeLater(ctx::showJava25SetupDialog);
                    abortLaunch("JAVA 25 RUNTIME REQUIRED (LAUNCH BLOCKED)\n\n" +
                            "PaperMC 26.3 requires Java 25 LTS or higher to host.\n" +
                            "Please install Eclipse Adoptium Temurin 25 LTS via the setup dialog.");
                    return;
                }
                ctx.cachedJava25Bin = java25Bin;

                // Ensure Mojang EULA is accepted
                Path eulaFile = activeRoot.resolve("eula.txt");
                try {
                    if (!Files.exists(eulaFile) || Files.readString(eulaFile).contains("eula=false")) {
                        Files.writeString(eulaFile, "# Accepted automatically by Minecraft Cluster Orchestrator\neula=true\n");
                        dashboard.appendConsoleLog("[EULA] Mojang EULA automatically accepted.");
                    }
                } catch (Exception ignored) {}

                ProcessBuilder mcPb = new ProcessBuilder(
                        java25Bin,
                        "-Dcluster.safe_launch=true",
                        "-Xms" + javaMemory,
                        "-Xmx" + javaMemory,
                        "-jar", coreDat.toString(),
                        "nogui"
                );
                mcPb.directory(activeRoot.toFile());
                mcPb.redirectErrorStream(true);

                if (abortLaunchIfLeaseLost("before Minecraft startup")) return;
                PaperFlushMonitor flushMonitor = new PaperFlushMonitor();
                PaperFlushMonitor.registerForWorkspace(activeRoot, flushMonitor);
                ClusterSessionState.RecoveryInspection preBootInsp = ClusterSessionState.inspect(activeRoot);
                ClusterSessionState preBootSession = preBootInsp.session();
                int dirtyBaseGen = resumedLocalSave && preBootSession.baseGeneration() > 0
                        ? preBootSession.baseGeneration()
                        : (preBootSession.baseGeneration() > 0
                                ? preBootSession.baseGeneration()
                                : (cloudCheck != null && cloudCheck.generation() > 0
                                        ? cloudCheck.generation()
                                        : ClusterManifest.readLocalGeneration(activeRoot)));
                int dirtyBaseInc = resumedLocalSave && preBootSession.baseIncrementalGen() >= 0
                        ? preBootSession.baseIncrementalGen()
                        : (preBootSession.baseIncrementalGen() >= 0
                                ? preBootSession.baseIncrementalGen()
                                : (cloudCheck != null ? Math.max(0, cloudCheck.incrementalGen()) : 0));
                boolean wasDirtyBeforeStart = preBootSession.unpushedChanges();
                String lockedIdForLaunch = CloudLockManager.getActiveLockId();
                if (!ClusterSessionState.markHostingDirtyBeforeMcStart(
                        activeRoot,
                        lockedIdForLaunch,
                        dirtyBaseGen,
                        dirtyBaseInc,
                        isEmergency,
                        preBootSession.emergencyHost(),
                        preBootSession.quotaResetAt()
                )) {
                    PaperFlushMonitor.clearForWorkspace(activeRoot);
                    abortLaunch("Session could not be initialized cleanly for launch (superseded or session write error).");
                    return;
                }

                HostMotd.applyHosterMotd(activeRoot, localHost);
                try {
                    ctx.activeMcProcess = mcPb.start();
                } catch (IOException startErr) {
                    PaperFlushMonitor.clearForWorkspace(activeRoot);
                    try {
                        HostMotd.restoreHosterMotdAfterServerExit(activeRoot);
                    } catch (IOException restoreErr) {
                        startErr.addSuppressed(restoreErr);
                    }
                    if (!wasDirtyBeforeStart) {
                        ClusterSessionState.rollbackUnstartedPreBootDirtyFlag(activeRoot, lockedIdForLaunch);
                    }
                    throw startErr;
                }
                ctx.activeMcStdin = new BufferedWriter(new OutputStreamWriter(ctx.activeMcProcess.getOutputStream(), StandardCharsets.UTF_8));
                ServerKiller.registerActiveMcProcess(ctx.activeMcProcess, ctx.activeMcStdin);
                RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "mc.process.started",
                        "pid=" + ctx.activeMcProcess.pid() + ", memory=" + javaMemory);
                if (!CloudLockManager.isHostingSessionValidForLaunch(activeRoot) || ctx.launchLeaseLost.get()) {
                    ServerKiller.failStopActiveHosting(activeRoot, "Lease lost while Minecraft was starting.");
                }

                SwingUtilities.invokeLater(dashboard::setPrimaryActionBootingSession);

                // Stream stdout/stderr to GUI console and flush monitor
                try (BufferedReader r = new BufferedReader(new InputStreamReader(ctx.activeMcProcess.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        dashboard.appendConsoleLog(line);
                        flushMonitor.observeConsoleLine(line);
                        poller.checkLineForServerAddress(line);
                        if (PaperFlushMonitor.isServerReadyLine(PlayitService.stripAnsi(line).trim())) {
                            SwingUtilities.invokeLater(dashboard::setPrimaryActionOnlineSession);
                            IOException motdErr = null;
                            for (int attempt = 0; attempt < 3; attempt++) {
                                try {
                                    HostMotd.restoreHosterMotdAfterServerReady(activeRoot);
                                    motdErr = null;
                                    break;
                                } catch (IOException e) {
                                    motdErr = e;
                                    try { Thread.sleep(100L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                                }
                            }
                            if (motdErr == null) {
                                dashboard.appendConsoleLog("[HOSTER MOTD] Server loaded the host-specific MOTD; original server.properties restored locally.");
                            } else {
                                dashboard.appendConsoleLog("[HOSTER MOTD GUARD] Could not restore server.properties yet: " + motdErr.getMessage());
                            }
                            dashboard.updateMilestoneStep(3, "4. Boot Complete", ClusterTheme.COLOR_EMERALD, 90);
                            dashboard.updateMilestoneStep(4, "5. SERVER ONLINE", ClusterTheme.COLOR_EMERALD, 100);
                            RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "hosting.session.live",
                                    "host=" + localHost + ", emergency=" + finalEmergency);
                            poller.refreshLiveRadarAsync();
                        }
                    }
                }

                // Normal Process Exit
                int mcExitCode = ctx.activeMcProcess.waitFor();
                PaperFlushMonitor.clearForWorkspace(activeRoot);
                if (mcExitCode != 0) {
                    PlayitService.reapOrphanedPlayitProcess(activeRoot);
                }
                cleanupPostShutdown(activeRoot, lockPath, rclone, b2Target, localHost, staleMin, bwLimit);

            } catch (Throwable t) {
                if (!ctx.launchAborted.get() && (ctx.isServerRunning || ctx.isServerStopping)) {
                    String detail = t.getClass().getSimpleName()
                            + (t.getMessage() != null && !t.getMessage().isBlank() ? ": " + t.getMessage() : "");
                    boolean showErrDialog = !ctx.isServerStopping;
                    dashboard.appendConsoleLog("[ERROR] Engine failure: " + detail);
                    abortLaunch(detail, showErrDialog, true);
                } else {
                    ctx.isServerRunning = false;
                    ctx.isServerStopping = false;
                    ctx.emergencyPushInProgress.set(false);
                    ctx.closeWindowAfterShutdown.set(false);
                    SwingUtilities.invokeLater(() -> {
                        dashboard.setClusterSelectorEnabled(true);
                        dashboard.updatePrimaryButtonState();
                        dashboard.updateEmergencyPushBanner(ctx.emergencyPushAvailable);
                    });
                }
            } finally {
                ctx.activeLaunchTask = null;
                ctx.launchWorkerActive.set(false);
            }
        });
    }

    private boolean abortLaunchIfLeaseLost(String stage) {
        if (ctx.launchAborted.get() || Thread.currentThread().isInterrupted()) return true;
        Path activeRoot = ctx.rootDir;
        boolean sessionValid = CloudLockManager.isHostingSessionValidForLaunch(activeRoot);
        if (sessionValid && !ctx.launchLeaseLost.get()) return false;

        boolean worldEmpty = ClusterUtils.isWorldEmpty(activeRoot);
        Path recoveryCopy = worldEmpty ? null : ServerKiller.preserveLocalWorldAsRecovery(activeRoot);
        String recoveryStatus = worldEmpty
                ? "No non-empty world was present to quarantine."
                : recoveryCopy != null
                        ? "A recovery copy was saved to " + recoveryCopy.toAbsolutePath() + "."
                        : "The recovery copy could not be created; the original world remains in world/. Do not delete it.";
        String reason = "CLOUD LEASE LOST DURING STARTUP\n\n" +
                "The hosting lease was lost " + stage + ". Minecraft will not be allowed to continue starting.\n\n" +
                recoveryStatus + "\n\nCloud upload and lock release were skipped to protect the cluster.";
        dashboard.appendConsoleLog("[FAIL-STOP] Launch cancelled at " + stage + ". " + recoveryStatus);
        abortLaunch(reason);
        return true;
    }

    public void terminateServerSession() {
        if (!ctx.isServerRunning || ctx.isServerStopping) return;
        Process mcProc = ctx.activeMcProcess;
        BufferedWriter mcStdin = ctx.activeMcStdin;
        if (mcProc == null || !mcProc.isAlive() || mcStdin == null) {
            ctx.isServerStopping = true;
            dashboard.setPrimaryActionShuttingDown();
            dashboard.appendConsoleLog("[GUI] PaperMC is not active yet; aborting startup...");
            Future<?> pendingLaunch = ctx.activeLaunchTask;
            if (pendingLaunch != null) {
                pendingLaunch.cancel(true);
            }
            ProcessRunner.killTrackedProcesses();
            ctx.workerPool.submit(() -> {
                if (pendingLaunch != null) {
                    try {
                        pendingLaunch.get(5, TimeUnit.SECONDS);
                    } catch (Exception ignored) {}
                }
                abortLaunch("Launch cancelled before PaperMC started.", false, true);
            });
            return;
        }
        ctx.isServerStopping = true;
        RuntimeLogger.logRuntimeEvent(ctx.rootDir, "INFO", "shutdown.requested",
                "source=gui, emergency=" + EmergencyModeFileState.isMarkerActive(ctx.rootDir));
        dashboard.setPrimaryActionShuttingDown();
        dashboard.updateEmergencyPushBanner(ctx.emergencyPushAvailable);
        poller.showServerStoppingRadarStatus();
        dashboard.appendConsoleLog("[GUI] Initiating graceful server shutdown and world save...");

        ctx.workerPool.submit(() -> ServerKiller.requestGracefulStop(ctx.rootDir, mcProc, mcStdin));
    }

    private void cleanupPostShutdown(Path activeRoot, Path lockPath, String rclone, String b2Target, String localHost, int staleMin, String bwLimit) {
        boolean alreadyStopping = ctx.isServerStopping;
        ctx.isServerStopping = true;
        if (!alreadyStopping) {
            RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "shutdown.requested",
                    "source=gui, emergency=" + EmergencyModeFileState.isMarkerActive(activeRoot));
        }
        poller.showServerStoppingRadarStatus();
        dashboard.appendConsoleLog("[Step 5/5] Backing up final world state and releasing cloud lock...");
        boolean emergencySession = EmergencyModeFileState.isMarkerActive(activeRoot);
        dashboard.appendConsoleLog("[B2 Sync] Pushing and verifying the final world snapshot...");
        if (ctx.heartbeatScheduler != null) {
            ctx.heartbeatScheduler.shutdownNow();
            try { ctx.heartbeatScheduler.awaitTermination(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }

        if (ctx.activePlayitProcess != null && ctx.activePlayitProcess.isAlive()) {
            try {
                ctx.activePlayitProcess.destroy();
                if (!ctx.activePlayitProcess.waitFor(5, TimeUnit.SECONDS)) {
                    ctx.activePlayitProcess.destroyForcibly();
                    ctx.activePlayitProcess.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {}
        }

        boolean preLostSessionStop = ServerKiller.hasDivergentMarker(activeRoot);
        boolean preLostWorldNeedsBackup = preLostSessionStop && !ClusterUtils.isWorldEmpty(activeRoot);
        Process finishedMcProcess = ctx.activeMcProcess;
        BufferedWriter finishedMcStdin = ctx.activeMcStdin;
        CleanupResult cleanupResult = ServerKiller.cleanup(activeRoot, lockPath, rclone, b2Target, localHost, staleMin, bwLimit,
                finishedMcProcess, finishedMcStdin, true);
        boolean lostSessionStop = preLostSessionStop || ServerKiller.hasDivergentMarker(activeRoot);
        boolean lostWorldNeedsBackup = preLostWorldNeedsBackup || (lostSessionStop && !ClusterUtils.isWorldEmpty(activeRoot));
        PaperFlushMonitor.clearForWorkspace(activeRoot);
        ctx.activeMcProcess = null;
        ctx.activePlayitProcess = null;
        ctx.activeMcStdin = null;
        ServerKiller.clearActiveRuntimeProcesses();

        ctx.isServerRunning = false;
        ctx.isServerStopping = false;
        ctx.emergencyPushInProgress.set(false);
        ctx.closeWindowAfterShutdown.set(false);
        ServerKiller.registerShutdownHook(null);
        SwingUtilities.invokeLater(() -> {
            ctx.emergencyPushInProgress.set(false);
            dashboard.setClusterSelectorEnabled(true);
            dashboard.updatePrimaryButtonState();
            dashboard.resetMilestones();
            poller.invalidateCloudCache();
            poller.refreshCloudLockStatus(true);
            poller.refreshLiveRadarAsync();
            if (cleanupResult == CleanupResult.CLOUD_SYNCED) {
                dashboard.appendConsoleLog("[SUCCESS] Server stopped cleanly. Progress preserved in cloud.");
                if (emergencySession) {
                    dashboard.appendConsoleLog("[SUCCESS] Emergency reservation released and local emergency marker cleared.");
                    dashboard.updateEmergencyPushBanner(false);
                }

                int newGen = ClusterManifest.readLocalGeneration(activeRoot);
                ctx.showPostPushExportPrompt(newGen);
            } else if (cleanupResult == CleanupResult.LOCAL_ONLY) {
                dashboard.appendConsoleLog("[SUCCESS] Server stopped cleanly. Progress remains on this device; no cloud sync was configured.");
            } else if (cleanupResult == CleanupResult.CLOUD_RELEASED_WITHOUT_PUSH) {
                dashboard.appendConsoleLog("[WARN] Server stopped and cloud lock released, but world progress was not pushed.");
            } else if (cleanupResult == CleanupResult.FAILED_RECOVERY_BACKUP) {
                dashboard.appendConsoleLog("[FAIL-STOP] Cloud upload/release was skipped, and the recovery backup failed. The original world remains in world/; do not delete it.");
                JOptionPane.showMessageDialog(ctx.frame,
                        "Your hosting session lost cloud lease ownership and was fail-stopped.\n\n" +
                        "• Cloud upload and lock release were skipped to protect the cluster.\n" +
                        "• The recovery backup could not be created.\n" +
                        "• The original world remains in world/. Do not delete it; make a manual copy before recovery.",
                        "Recovery Backup Failed", JOptionPane.ERROR_MESSAGE);
            } else if (lostSessionStop) {
                dashboard.appendConsoleLog(lostWorldNeedsBackup
                        ? "[FAIL-STOP] Session stopped due to lost cloud lease. Divergent world was quarantined into backups/ and NOT pushed."
                        : "[FAIL-STOP] Session stopped due to lost cloud lease. No non-empty divergent world needed backup; cloud push/release was skipped.");
                JOptionPane.showMessageDialog(ctx.frame,
                        "Your hosting session lost cloud ownership and was fail-stopped to prevent split-brain.\n\n" +
                        "• Cloud upload and lock release were skipped to protect the cluster.\n" +
                        (lostWorldNeedsBackup
                                ? "• Your local world copy was quarantined safely inside backups/.\n"
                                : "• No non-empty local world required quarantine.\n") +
                        "• On your next Start, you can Resume Local Save (if the cloud did not advance and lock is free) or Stash & Pull cleanly from Backblaze B2.",
                        "Session Ownership Lost (Fail-Stop)", JOptionPane.WARNING_MESSAGE);
            } else {
                dashboard.appendConsoleLog("[WARN] Server stopped, but cloud synchronization or lock release failed or was skipped.");
                ClusterSessionState.RecoveryInspection postInsp = ClusterSessionState.inspect(activeRoot);
                if (postInsp.session().unpushedChanges() || !postInsp.session().activeLockId().isBlank()) {
                    dashboard.appendConsoleLog(postInsp.session().unpushedChanges()
                            ? "[LOCAL SAFE] Your unpushed world progress remains preserved locally; use Push & Unlock or Start to recover."
                            : "[LOCAL SAFE] Your cloud lock remains held; use Push & Unlock or Force Unlock to clear it.");
                }
                if (emergencySession || postInsp.session().unpushedChanges() || !postInsp.session().activeLockId().isBlank()) {
                    poller.pollEmergencyReservationReachability();
                }
            }
            if (ctx.closeWindowAfterShutdown.compareAndSet(true, false)) {
                boolean cleanExit = cleanupResult == CleanupResult.CLOUD_SYNCED
                        || cleanupResult == CleanupResult.LOCAL_ONLY
                        || cleanupResult == CleanupResult.CLOUD_RELEASED_WITHOUT_PUSH;
                if (cleanExit && !lostSessionStop) {
                    RuntimeLogger.endTestLog(activeRoot);
                    LauncherApp.releaseSingleInstanceLock();
                    ctx.frame.dispose();
                    System.exit(0);
                } else {
                    dashboard.appendConsoleLog("[WINDOW CLOSE] Shutdown did not finish cleanly; keeping window open so you can review recovery options.");
                }
            }
        });
    }

    private void finishPreBootWithoutLaunch(boolean showDialog, String title, String message, int msgType) {
        ctx.launchWorkerActive.set(false);
        ctx.isServerRunning = false;
        ctx.isServerStopping = false;
        ctx.emergencyPushInProgress.set(false);
        ctx.closeWindowAfterShutdown.set(false);
        ServerKiller.registerShutdownHook(null);
        ServerKiller.clearActiveRuntimeProcesses();
        SwingUtilities.invokeLater(() -> {
            dashboard.setClusterSelectorEnabled(true);
            dashboard.updatePrimaryButtonState();
            dashboard.updateEmergencyPushBanner(ctx.emergencyPushAvailable);
            dashboard.resetMilestones();
            poller.invalidateCloudCache();
            poller.refreshCloudLockStatus(true);
            dashboard.updateEmergencyPushBanner(ctx.emergencyPushAvailable);
            if (showDialog && message != null && !message.isBlank()) {
                JOptionPane.showMessageDialog(ctx.frame, message, title, msgType);
            }
        });
    }

    private void abortLaunch(String reason) {
        abortLaunch(reason, true, false);
    }

    private void abortLaunch(String reason, boolean showDialog, boolean waitForLockRelease) {
        if (!ctx.launchAborted.compareAndSet(false, true)) return;
        Path activeRoot = ctx.rootDir;
        RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "application.start.aborted",
                "source=gui, reason=" + reason
                        + ", showDialog=" + showDialog
                        + ", waitForLockRelease=" + waitForLockRelease
                        + ", cloudLockOwned=" + (CloudLockManager.getActiveLockId() != null));
        ctx.isServerRunning = false;
        ctx.isServerStopping = false;
        ctx.emergencyPushInProgress.set(false);
        ctx.closeWindowAfterShutdown.set(false);
        ServerKiller.registerShutdownHook(null);
        ProcessRunner.killTrackedProcesses();
        if (ctx.heartbeatScheduler != null && !ctx.heartbeatScheduler.isShutdown()) {
            ctx.heartbeatScheduler.shutdownNow();
            try { ctx.heartbeatScheduler.awaitTermination(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        if (ctx.activePlayitProcess != null && ctx.activePlayitProcess.isAlive()) {
            try {
                ctx.activePlayitProcess.destroyForcibly();
                ctx.activePlayitProcess.waitFor(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {}
        }
        if (ctx.activeMcProcess != null && ctx.activeMcProcess.isAlive()) {
            try {
                if (ctx.activeMcStdin != null) {
                    ctx.activeMcStdin.write("stop\n");
                    ctx.activeMcStdin.flush();
                }
                if (!ctx.activeMcProcess.waitFor(60, TimeUnit.SECONDS)) {
                    ctx.activeMcProcess.destroyForcibly();
                    ctx.activeMcProcess.waitFor();
                }
            } catch (Exception e) {
                dashboard.appendConsoleLog("[ERROR] Failed to stop server after launch abort: " + e.getMessage());
            }
        }
        try {
            HostMotd.restoreHosterMotdAfterServerReady(activeRoot);
        } catch (IOException e) {
            dashboard.appendConsoleLog("[HOSTER MOTD GUARD] Could not restore server.properties after launch abort: " + e.getMessage());
        }
        PaperFlushMonitor.clearForWorkspace(activeRoot);
        ctx.activeMcProcess = null;
        ctx.activePlayitProcess = null;
        ctx.activeMcStdin = null;
        ServerKiller.clearActiveRuntimeProcesses();
        PlayitService.reapOrphanedPlayitProcess(activeRoot);
        String lockIdToRelease = CloudLockManager.getActiveLockId();
        boolean holdEmergency = EmergencyModeFileState.isMarkerActive(activeRoot);
        ClusterSessionState.RecoveryInspection curInsp = ClusterSessionState.inspect(activeRoot);
        boolean retainProtectedLock = holdEmergency
                || ctx.launchLeaseLost.get()
                || curInsp.session().unpushedChanges()
                || !curInsp.session().activeLockId().isBlank()
                || curInsp.session().supersededByForceUnlock()
                || curInsp.legacyDivergentMarkerPresent()
                || curInsp.sessionCorrupt();
        if (lockIdToRelease != null && !lockIdToRelease.isEmpty() && !retainProtectedLock) {
            if (!SwingUtilities.isEventDispatchThread()) {
                releaseActiveCloudLockSync(activeRoot, lockIdToRelease);
            } else {
                Future<?> releaseFuture = ctx.workerPool.submit(() -> releaseActiveCloudLockSync(activeRoot, lockIdToRelease));
                if (waitForLockRelease) {
                    try {
                        releaseFuture.get(8, TimeUnit.SECONDS);
                    } catch (Exception ignored) {}
                }
            }
        } else {
            try {
                Files.deleteIfExists(activeRoot.resolve(".server_active.lock"));
            } catch (Exception ignored) {}
        }
        SwingUtilities.invokeLater(() -> {
            dashboard.setClusterSelectorEnabled(true);
            dashboard.updatePrimaryButtonState();
            dashboard.updateEmergencyPushBanner(ctx.emergencyPushAvailable);
            dashboard.resetMilestones();
            poller.invalidateCloudCache();
            poller.refreshCloudLockStatus(true);
            if (showDialog) {
                JOptionPane.showMessageDialog(ctx.frame, "Could not start server:\n" + reason,
                        "Launch Aborted", JOptionPane.WARNING_MESSAGE);
            }
        });
    }

    private void releaseActiveCloudLockSync(Path activeRoot, String lockIdToRelease) {
        try {
            Files.deleteIfExists(activeRoot.resolve(".server_active.lock"));
            Path cfg = activeRoot.resolve("config.json");
            if (Files.exists(cfg)) {
                String json = Files.readString(cfg);
                String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
                String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
                String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
                if (bucket != null && keyId != null && appKey != null) {
                    String endpoint = ClusterUtils.extractJsonString(json, "b2_endpoint");
                    String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, endpoint);
                    String rclone = ctx.ensureAndFindRclone(activeRoot);
                    CloudLockManager.releaseCloudLock(activeRoot, rclone, b2Target, lockIdToRelease);
                }
            }
        } catch (Exception ignored) {}
    }

    private void showPlayitClaimPromptDialog(String claimUrl, Path clusterSecret) {
        String[] options = {"Open Claim Link", "Copy Link", "Dismiss"};
        int choice = JOptionPane.showOptionDialog(
                ctx.frame,
                "This cluster needs a first-time Playit tunnel setup (saved to " + clusterSecret.getFileName() + ").\n\n"
                        + "Claim URL:\n" + claimUrl + "\n\n"
                        + "Open this link in your browser and claim the agent to assign a dedicated server address.\n"
                        + "Minecraft will continue booting in the background.",
                "Playit Tunnel Setup",
                JOptionPane.DEFAULT_OPTION,
                JOptionPane.INFORMATION_MESSAGE,
                null,
                options,
                options[0]
        );
        if (choice == 0) {
            try {
                if (Desktop.isDesktopSupported()) {
                    Desktop.getDesktop().browse(URI.create(claimUrl));
                }
            } catch (Exception ex) {
                ClusterTheme.copyToClipboard(claimUrl);
                JOptionPane.showMessageDialog(ctx.frame,
                        "Could not launch your browser automatically. Claim URL copied to clipboard:\n" + claimUrl,
                        "Playit Claim Link", JOptionPane.INFORMATION_MESSAGE);
            }
        } else if (choice == 1) {
            ClusterTheme.copyToClipboard(claimUrl);
        }
    }

    public void handleWindowClose() {
        Path activeRoot = ctx.rootDir;
        if (!ctx.isServerRunning) {
            RuntimeLogger.endTestLog(activeRoot);
            poller.stopLiveRadarTimer();
            ctx.frame.dispose();
            System.exit(0);
            return;
        }
        Process mcProc = ctx.activeMcProcess;
        if (mcProc == null || !mcProc.isAlive() || ctx.activeMcStdin == null) {
            int confirm = JOptionPane.showConfirmDialog(ctx.frame,
                    "PaperMC is not actively running yet (startup is still in progress or stalled).\n"
                    + "Closing now will abort startup (retaining any unpushed local save lock, or releasing an unused pre-boot lock) and exit.\n\nExit now?",
                    "Cancel Launch & Exit", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (confirm == JOptionPane.YES_OPTION) {
                poller.stopLiveRadarTimer();
                Future<?> pendingLaunch = ctx.activeLaunchTask;
                if (pendingLaunch != null) {
                    pendingLaunch.cancel(true);
                }
                ProcessRunner.killTrackedProcesses();
                ctx.workerPool.submit(() -> {
                    if (pendingLaunch != null) {
                        try {
                            pendingLaunch.get(5, TimeUnit.SECONDS);
                        } catch (Exception ignored) {}
                    }
                    abortLaunch("Launch cancelled via window close before PaperMC started.", false, true);
                    RuntimeLogger.endTestLog(activeRoot);
                    LauncherApp.releaseSingleInstanceLock();
                    SwingUtilities.invokeLater(() -> {
                        ctx.frame.dispose();
                        System.exit(0);
                    });
                });
            }
            return;
        }
        int confirm = JOptionPane.showConfirmDialog(ctx.frame,
                "Minecraft server is actively running!\nClosing the window will shut down the server and sync your world to the cloud.\n\nExit now?",
                "Server Active", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        if (confirm == JOptionPane.YES_OPTION) {
            poller.stopLiveRadarTimer();
            ctx.closeWindowAfterShutdown.set(true);
            terminateServerSession();
        }
    }
}
